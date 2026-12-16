package com.capacitorjs.community.plugins.bluetoothle

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.annotation.RequiresApi
import com.getcapacitor.Logger
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class CallbackResponse(
    val success: Boolean,
    val value: String,
)

internal class TimeoutHandler(
    val key: String,
    private val timeoutMap: ConcurrentHashMap<String, TimeoutHandler>,
    private val onTimeout: () -> Unit,
) : Runnable {
    override fun run() {
        // Fire only while this handler is still the active timeout for its
        // key. A handler that was settled or replaced after the looper
        // dequeued it must not run against a newer operation.
        if (timeoutMap.remove(key, this)) {
            onTimeout()
        }
    }
}

/**
 * Emits the disconnect event at most once per connection. close() and the GATT callback can
 * report the same disconnect, and they arrive on different threads, so the order isn't
 * guaranteed.
 */
internal class DisconnectNotifier {
    private val notified = AtomicBoolean(false)

    fun notify(action: () -> Unit) {
        if (notified.compareAndSet(false, true)) {
            action()
        }
    }

    /** Arms the notifier for the next connection. */
    fun reset() {
        notified.set(false)
    }

    /** Stops the disconnect event for this connection without emitting one. */
    fun suppress() {
        notified.set(true)
    }
}

/**
 * Counts the retries of a service discovery that reported success without any services.
 * The delay grows with each retry, to give the link time to settle.
 */
internal class EmptyDiscoveryRetry(
    private val maxRetries: Int = 3,
    private val baseDelayMs: Long = 300L
) {
    private var retries = 0

    /** Returns the delay before the next retry, or null when the retries are used up. */
    @Synchronized
    fun nextDelay(): Long? {
        if (retries >= maxRetries) {
            return null
        }
        retries++
        return baseDelayMs * retries
    }

    /** Starts counting again for a new connection. */
    @Synchronized
    fun reset() {
        retries = 0
    }
}

/** Names the common GATT statuses reported by onConnectionStateChange. */
internal fun gattStatusName(status: Int): String {
    return when (status) {
        BluetoothGatt.GATT_SUCCESS -> "GATT_SUCCESS"
        8 -> "GATT_CONN_TIMEOUT"
        19 -> "GATT_CONN_TERMINATE_PEER_USER"
        22 -> "GATT_CONN_TERMINATE_LOCAL_HOST"
        34 -> "GATT_CONN_LMP_TIMEOUT"
        62 -> "GATT_CONN_FAIL_ESTABLISH"
        133 -> "GATT_ERROR"
        BluetoothGatt.GATT_FAILURE -> "GATT_FAILURE"
        else -> "unnamed"
    }
}

/**
 * The status of a failed read or write, for its error message. For an error the remote device
 * returned, it is the ATT error code (e.g. 0x80-0x9F for application errors), which callers need
 * to tell the device's own error responses apart.
 */
internal fun gattErrorStatus(status: Int): String = "status 0x%02x (%d)".format(status and 0xff, status)

/**
 * The message for a failed GATT operation: the original message, kept exactly as it was so
 * existing string matches keep working, followed by the status of the failure.
 */
internal fun gattFailureMessage(message: String, status: Int): String = "$message ${gattErrorStatus(status)}."

@SuppressLint("MissingPermission")
class Device(
    private val context: Context,
    bluetoothAdapter: BluetoothAdapter,
    private val address: String,
    private val onDisconnect: () -> Unit
) {
    companion object {
        private val TAG = Device::class.java.simpleName
        private const val STATE_DISCONNECTED = 0
        private const val STATE_CONNECTING = 1
        private const val STATE_CONNECTED = 2
        private const val CLIENT_CHARACTERISTIC_CONFIG = "00002902-0000-1000-8000-00805f9b34fb"
        private const val REQUEST_MTU = 512
    }

    private var connectionState = STATE_DISCONNECTED
    private var device: BluetoothDevice = bluetoothAdapter.getRemoteDevice(address)
    private var bluetoothGatt: BluetoothGatt? = null
    // Accessed from the main thread, the callbacks handler thread and binder
    // threads, so both maps must be thread safe.
    private val callbackMap = ConcurrentHashMap<String, ((CallbackResponse) -> Unit)>()
    private val timeoutMap = ConcurrentHashMap<String, TimeoutHandler>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var bondStateReceiver: BroadcastReceiver? = null
    private val pendingBondKeys = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private var currentMtu = -1
    private var skipDescriptorDiscovery = false
    // True once service discovery of the current connection returned services.
    @Volatile
    private var servicesDiscovered = false
    private var requireServices = true
    private val emptyDiscoveryRetry = EmptyDiscoveryRetry()
    // The scheduled retry of an empty service discovery, kept so it can be cancelled.
    @Volatile
    private var emptyDiscoveryRetryRunnable: Runnable? = null
    // Armed while a connection is live, so the disconnect event fires once per connection.
    private val disconnectNotifier = DisconnectNotifier()

    private lateinit var callbacksHandlerThread: HandlerThread
    private lateinit var callbacksHandler: Handler

    private fun initializeCallbacksHandlerThread() {
        synchronized(this) {
            callbacksHandlerThread = HandlerThread("Callbacks thread")
            callbacksHandlerThread.start()
            callbacksHandler = Handler(callbacksHandlerThread.looper)
        }
    }

    private fun cleanupCallbacksHandlerThread() {
        synchronized(this) {
            if (::callbacksHandlerThread.isInitialized) {
                callbacksHandlerThread.quitSafely()
            }
        }
    }

    fun cleanup() {
        synchronized(this) {
            bondStateReceiver?.let { receiver ->
                try {
                    context.unregisterReceiver(receiver)
                } catch (e: IllegalArgumentException) {
                    Logger.debug(TAG, "Bond state receiver already unregistered")
                }
                bondStateReceiver = null
            }

            pendingBondKeys.clear()
            cleanupCallbacksHandlerThread()
        }
    }

    private fun notifyDisconnect() {
        disconnectNotifier.notify { onDisconnect() }
    }

    /**
     * Drops the connection without waiting for the Bluetooth stack to confirm it. Use it when the
     * stack can't answer: when Bluetooth turns off, its restart included, the stack forgets the
     * connection without calling onConnectionStateChange, and every call on the old
     * BluetoothGatt fails with a DeadObjectException. Without this, isConnected() stays true and
     * connect() keeps resolving "Already connected." until the app restarts.
     */
    fun close(reason: String) {
        val gatt = bluetoothGatt
        // A device whose connect call is still pending was never reported as connected, so it
        // has no disconnect to report. That includes a link that is up while its services are
        // still being discovered. The pending connect call is rejected below.
        val wasConnected = connectionState == STATE_CONNECTED && !connectCallOngoing()
        cancelEmptyDiscoveryRetry()
        bluetoothGatt = null
        connectionState = STATE_DISCONNECTED
        try {
            gatt?.close()
        } catch (e: Exception) {
            Logger.debug(TAG, "close: ${e.localizedMessage}")
        }
        cleanup()
        resolve("disconnect", "Disconnected.")
        // Settle every pending operation now rather than leaving it to its timeout. Notification
        // listeners share the map but aren't operations.
        for (key in callbackMap.keys.toList()) {
            if (!key.startsWith("notification|")) {
                reject(key, reason)
            }
        }
        if (wasConnected) {
            notifyDisconnect()
        }
    }

    private val gattCallback: BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            gatt: BluetoothGatt, status: Int, newState: Int
        ) {
            val statusText = "status $status (${gattStatusName(status)})"
            Logger.debug(TAG, "onConnectionStateChange: newState $newState, $statusText")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectionState = STATE_CONNECTED
                // service discovery is required to use services
                Logger.debug(TAG, "Connected to GATT server. Starting service discovery.")
                val result = bluetoothGatt?.discoverServices()
                if (result != true) {
                    reject("connect", "Starting service discovery failed.")
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectionState = STATE_DISCONNECTED
                notifyDisconnect()
                bluetoothGatt?.close()
                bluetoothGatt = null
                Logger.debug(TAG, "Disconnected from GATT server.")
                cleanup()
                // A connect still in flight has failed. Reject it with the
                // platform status instead of waiting for its timeout. Other
                // in-flight operations are still left to their own timeouts.
                reject("connect", "Connection failed with $statusText.")
                resolve("disconnect", "Disconnected with $statusText.")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt?, status: Int) {
            super.onServicesDiscovered(gatt, status)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                // Some stacks report a successful discovery with no services right after
                // connecting. Resolving connect then leaves getServices() empty for good.
                if (requireServices && connectCallOngoing() && gatt?.services.isNullOrEmpty()) {
                    retryEmptyDiscovery(gatt)
                    return
                }
                servicesDiscovered = true
                resolve("discoverServices", "Services discovered.")
                if (connectCallOngoing()) {
                    // Try requesting a larger MTU. Maximally supported MTU will be selected.
                    requestMtu(REQUEST_MTU)
                }
            } else {
                reject("discoverServices", gattFailureMessage("Service discovery failed.", status))
                reject("connect", gattFailureMessage("Service discovery failed.", status))
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt?, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)
            if (status == BluetoothGatt.GATT_SUCCESS) {
                currentMtu = mtu
                Logger.debug(TAG, "MTU changed: $mtu")
            } else {
                Logger.debug(TAG, "MTU change failed: $mtu, ${gattErrorStatus(status)}")
            }
            // An MTU exchange the peer or the stack started can finish before service
            // discovery does. Connect must not resolve until the services are known.
            if (servicesDiscovered || !requireServices) {
                resolve("connect", "Connected.")
            } else {
                Logger.debug(TAG, "MTU changed before services were discovered, connect stays pending.")
            }
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt?, rssi: Int, status: Int) {
            super.onReadRemoteRssi(gatt, rssi, status)
            val key = "readRssi"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                resolve(key, rssi.toString())
            } else {
                reject(key, gattFailureMessage("Reading RSSI failed.", status))
            }
        }

        @TargetApi(Build.VERSION_CODES.S_V2)
        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // handled by new callback below
                return
            }
            Logger.verbose(TAG, "Using deprecated onCharacteristicRead.")
            super.onCharacteristicRead(gatt, characteristic, status)
            val key = "read|${characteristic.service.uuid}|${characteristic.uuid}"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val data = characteristic.value
                if (data != null) {
                    val value = bytesToString(data)
                    resolve(key, value)
                } else {
                    reject(key, "No data received while reading characteristic.")
                }
            } else {
                reject(key, gattFailureMessage("Reading characteristic failed.", status))
            }
        }

        @RequiresApi(api = Build.VERSION_CODES.TIRAMISU)
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            data: ByteArray,
            status: Int
        ) {
            Logger.verbose(TAG, "Using onCharacteristicRead from API level 33.")
            super.onCharacteristicRead(gatt, characteristic, data, status)
            val key = "read|${characteristic.service.uuid}|${characteristic.uuid}"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val value = bytesToString(data)
                resolve(key, value)
            } else {
                reject(key, gattFailureMessage("Reading characteristic failed.", status))
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int
        ) {
            super.onCharacteristicWrite(gatt, characteristic, status)
            val key = "write|${characteristic.service.uuid}|${characteristic.uuid}"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                resolve(key, "Characteristic successfully written.")
            } else {
                reject(key, gattFailureMessage("Writing characteristic failed.", status))
            }

        }

        @TargetApi(Build.VERSION_CODES.S_V2)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // handled by new callback below
                return
            }
            Logger.verbose(TAG, "Using deprecated onCharacteristicChanged.")
            super.onCharacteristicChanged(gatt, characteristic)
            val notifyKey = "notification|${characteristic.service.uuid}|${characteristic.uuid}"
            val data = characteristic.value
            if (data != null) {
                val value = bytesToString(data)
                callbackMap[notifyKey]?.invoke(CallbackResponse(true, value))
            }
        }

        @RequiresApi(api = Build.VERSION_CODES.TIRAMISU)
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, data: ByteArray
        ) {
            Logger.verbose(TAG, "Using onCharacteristicChanged from API level 33.")
            super.onCharacteristicChanged(gatt, characteristic, data)
            val notifyKey = "notification|${characteristic.service.uuid}|${characteristic.uuid}"
            val value = bytesToString(data)
            callbackMap[notifyKey]?.invoke(CallbackResponse(true, value))
        }

        @TargetApi(Build.VERSION_CODES.S_V2)
        override fun onDescriptorRead(
            gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // handled by new callback below
                return
            }
            Logger.verbose(TAG, "Using deprecated onDescriptorRead.")
            super.onDescriptorRead(gatt, descriptor, status)
            val key =
                "readDescriptor|${descriptor.characteristic.service.uuid}|${descriptor.characteristic.uuid}|${descriptor.uuid}"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val data = descriptor.value
                if (data != null) {
                    val value = bytesToString(data)
                    resolve(key, value)
                } else {
                    reject(key, "No data received while reading descriptor.")
                }
            } else {
                reject(key, gattFailureMessage("Reading descriptor failed.", status))
            }
        }

        @RequiresApi(api = Build.VERSION_CODES.TIRAMISU)
        override fun onDescriptorRead(
            gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int, data: ByteArray
        ) {
            Logger.verbose(TAG, "Using onDescriptorRead from API level 33.")
            super.onDescriptorRead(gatt, descriptor, status, data)
            val key =
                "readDescriptor|${descriptor.characteristic.service.uuid}|${descriptor.characteristic.uuid}|${descriptor.uuid}"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                val value = bytesToString(data)
                resolve(key, value)
            } else {
                reject(key, gattFailureMessage("Reading descriptor failed.", status))
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int
        ) {
            super.onDescriptorWrite(gatt, descriptor, status)
            val key =
                "writeDescriptor|${descriptor.characteristic.service.uuid}|${descriptor.characteristic.uuid}|${descriptor.uuid}"
            if (status == BluetoothGatt.GATT_SUCCESS) {
                resolve(key, "Descriptor successfully written.")
            } else {
                reject(key, gattFailureMessage("Writing descriptor failed.", status))
            }
        }
    }

    fun getId(): String {
        return address
    }

    /**
     * Actions that will be executed (see gattCallback)
     * - connect to gatt server
     * - discover services
     * - request MTU
     */
    fun connect(
        timeout: Long,
        skipDescriptorDiscovery: Boolean,
        requireServices: Boolean,
        callback: (CallbackResponse) -> Unit
    ) {
        val key = "connect"
        this.skipDescriptorDiscovery = skipDescriptorDiscovery
        this.requireServices = requireServices
        callbackMap[key] = callback
        // A link that is up while its services are still being discovered isn't usable yet.
        if (isConnected() && (servicesDiscovered || !requireServices)) {
            resolve(key, "Already connected.")
            return
        }
        cancelEmptyDiscoveryRetry()
        servicesDiscovered = false
        emptyDiscoveryRetry.reset()
        // A new connection attempt: allow one disconnect event for it.
        disconnectNotifier.reset()
        bluetoothGatt?.close()
        connectionState = STATE_CONNECTING
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            initializeCallbacksHandlerThread()
            bluetoothGatt = device.connectGatt(
                context,
                false,
                gattCallback,
                BluetoothDevice.TRANSPORT_LE,
                BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                callbacksHandler
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            bluetoothGatt = device.connectGatt(
                context, false, gattCallback, BluetoothDevice.TRANSPORT_LE
            )
        } else {
            bluetoothGatt = device.connectGatt(
                context, false, gattCallback
            )
        }
        setConnectionTimeout(key, "Connection timeout.", bluetoothGatt, timeout)
    }

    /**
     * Runs service discovery again after clearing the GATT cache, with a growing delay. When
     * the services stay empty the connection is dropped, so the next connect starts clean
     * instead of resolving "Already connected." with the same empty list.
     */
    private fun retryEmptyDiscovery(gatt: BluetoothGatt?) {
        val delay = emptyDiscoveryRetry.nextDelay()
        if (delay == null) {
            Logger.debug(TAG, "Service discovery returned no services, giving up.")
            // The connection never completed: the caller gets the rejection only.
            disconnectNotifier.suppress()
            gatt?.disconnect()
            close("Service discovery returned no services.")
            return
        }
        Logger.debug(TAG, "Service discovery returned no services, retrying in $delay ms.")
        val retry = Runnable {
            if (gatt != null && bluetoothGatt === gatt && connectCallOngoing()) {
                refreshDeviceCache(gatt)
                if (!gatt.discoverServices()) {
                    disconnectNotifier.suppress()
                    gatt.disconnect()
                    close("Starting service discovery failed.")
                }
            }
        }
        emptyDiscoveryRetryRunnable = retry
        emptyDiscoveryRetryHandler().postDelayed(retry, delay)
    }

    /**
     * From API 26 the retry runs on the callbacks thread, which orders it with the GATT
     * callbacks and drops it when the thread quits. Older versions have no such thread.
     */
    private fun emptyDiscoveryRetryHandler(): Handler {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) callbacksHandler else mainHandler
    }

    private fun cancelEmptyDiscoveryRetry() {
        emptyDiscoveryRetryRunnable?.let { retry ->
            emptyDiscoveryRetryHandler().removeCallbacks(retry)
        }
        emptyDiscoveryRetryRunnable = null
    }

    private fun connectCallOngoing(): Boolean {
        return callbackMap.containsKey("connect")
    }

    fun isConnected(): Boolean {
        return bluetoothGatt != null && connectionState == STATE_CONNECTED
    }

    private fun requestMtu(mtu: Int) {
        Logger.debug(TAG, "requestMtu $mtu")
        val result = bluetoothGatt?.requestMtu(mtu)
        if (result != true) {
            reject("connect", "Starting requestMtu failed.")
        }
    }

    fun getMtu(): Int {
        return currentMtu
    }

    fun requestConnectionPriority(connectionPriority: Int): Boolean {
        return bluetoothGatt?.requestConnectionPriority(connectionPriority) ?: false
    }

    fun createBond(timeout: Long, callback: (CallbackResponse) -> Unit) {
        val key = "createBond"
        callbackMap[key] = callback

        // Check if already bonded first to avoid race condition
        if (isBonded()) {
            resolve(key, "Creating bond succeeded.")
            return
        }

        try {
            ensureBondStateReceiverRegistered()
        } catch (e: Exception) {
            Logger.error(TAG, "Error while registering bondStateReceiver: ${e.localizedMessage}", e)
            reject(key, "Creating bond failed.")
            return
        }
        val result = device.createBond()
        if (!result) {
            reject(key, "Creating bond failed.")
            return
        }
        // Wait for bond state change
        setTimeout(key, "Bonding timeout.", timeout)
    }

    private fun ensureBondStateReceiverRegistered() {
        synchronized(this) {
            if (bondStateReceiver != null) return

            bondStateReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                        val updatedDevice =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                intent.getParcelableExtra(
                                    BluetoothDevice.EXTRA_DEVICE,
                                    BluetoothDevice::class.java
                                )
                            } else {
                                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                            }

                        // BroadcastReceiver receives bond state updates from all devices, need to filter by device
                        if (device.address == updatedDevice?.address) {
                            val prev = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                            Logger.debug(TAG, "Bond state transition $prev -> $state")

                            // Handle createBond callback
                            if (callbackMap.containsKey("createBond")) {
                                if (state == BluetoothDevice.BOND_BONDED) {
                                    resolve("createBond", "Creating bond succeeded.")
                                } else if (prev == BluetoothDevice.BOND_BONDING && state == BluetoothDevice.BOND_NONE) {
                                    reject("createBond", "Creating bond failed.")
                                } else if (state == -1) {
                                    reject("createBond", "Creating bond failed.")
                                }
                            }

                            // Handle setNotifications callbacks (only for operations waiting on bonding)
                            if (prev == BluetoothDevice.BOND_BONDING && state == BluetoothDevice.BOND_NONE) {
                                val keysToReject = pendingBondKeys.toList()
                                pendingBondKeys.clear()
                                keysToReject.forEach { key ->
                                    reject(key, "Pairing request was cancelled by the user.")
                                }
                            }
                        }
                    }
                }
            }
            try {
                val intentFilter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                context.registerReceiver(bondStateReceiver, intentFilter)
            } catch (e: Exception) {
                Logger.error(TAG, "Error registering bond state receiver: ${e.localizedMessage}", e)
                bondStateReceiver = null
                throw e
            }
        }
    }

    fun isBonded(): Boolean {
        return device.bondState == BluetoothDevice.BOND_BONDED
    }

    fun disconnect(
        timeout: Long, callback: (CallbackResponse) -> Unit
    ) {
        val key = "disconnect"
        callbackMap[key] = callback
        if (bluetoothGatt == null) {
            resolve(key, "Disconnected.")
            return
        }
        bluetoothGatt?.disconnect()
        setTimeout(key, "Disconnection timeout.", timeout)
    }

    fun getServices(): MutableList<BluetoothGattService> {
        return bluetoothGatt?.services ?: mutableListOf()
    }

    fun getSkipDescriptorDiscovery(): Boolean {
        return skipDescriptorDiscovery
    }

    fun discoverServices(
        timeout: Long, callback: (CallbackResponse) -> Unit
    ) {
        val key = "discoverServices"
        callbackMap[key] = callback
        refreshDeviceCache()
        val result = bluetoothGatt?.discoverServices()
        if (result != true) {
            reject(key, "Service discovery failed.")
            return
        }
        setTimeout(key, "Service discovery timeout.", timeout)
    }

    private fun refreshDeviceCache(gatt: BluetoothGatt? = bluetoothGatt): Boolean {
        var result = false

        try {
            if (gatt != null) {
                val refresh = gatt.javaClass.getMethod("refresh")
                result = (refresh.invoke(gatt) as Boolean)
            }
        } catch (e: Exception) {
            Logger.error(TAG, "Error while refreshing device cache: ${e.localizedMessage}", e)
        }

        Logger.debug(TAG, "Device cache refresh $result")
        return result
    }

    fun readRssi(
        timeout: Long, callback: (CallbackResponse) -> Unit
    ) {
        val key = "readRssi"
        callbackMap[key] = callback
        val result = bluetoothGatt?.readRemoteRssi()
        if (result != true) {
            reject(key, "Reading RSSI failed.")
            return
        }
        setTimeout(key, "Reading RSSI timeout.", timeout)
    }

    fun read(
        serviceUUID: UUID,
        characteristicUUID: UUID,
        timeout: Long,
        callback: (CallbackResponse) -> Unit
    ) {
        val key = "read|$serviceUUID|$characteristicUUID"
        callbackMap[key] = callback
        val service = bluetoothGatt?.getService(serviceUUID)
        val characteristic = service?.getCharacteristic(characteristicUUID)
        if (characteristic == null) {
            reject(key, "Characteristic not found.")
            return
        }
        val result = bluetoothGatt?.readCharacteristic(characteristic)
        if (result != true) {
            reject(key, "Reading characteristic failed.")
            return
        }
        setTimeout(key, "Read timeout.", timeout)
    }

    fun write(
        serviceUUID: UUID,
        characteristicUUID: UUID,
        value: String,
        writeType: Int,
        timeout: Long,
        callback: (CallbackResponse) -> Unit
    ) {
        val key = "write|$serviceUUID|$characteristicUUID"
        callbackMap[key] = callback
        val service = bluetoothGatt?.getService(serviceUUID)
        val characteristic = service?.getCharacteristic(characteristicUUID)
        if (characteristic == null) {
            reject(key, "Characteristic not found.")
            return
        }
        val bytes = stringToBytes(value)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusCode = bluetoothGatt?.writeCharacteristic(characteristic, bytes, writeType)
            if (statusCode != BluetoothStatusCodes.SUCCESS) {
                reject(key, "Writing characteristic failed with status code $statusCode.")
                return
            }
        } else {
            characteristic.value = bytes
            characteristic.writeType = writeType
            val result = bluetoothGatt?.writeCharacteristic(characteristic)
            if (result != true) {
                reject(key, "Writing characteristic failed.")
                return
            }
        }
        setTimeout(key, "Write timeout.", timeout)
    }

    fun setNotifications(
        serviceUUID: UUID,
        characteristicUUID: UUID,
        enable: Boolean,
        notifyCallback: ((CallbackResponse) -> Unit)?,
        timeout: Long,
        callback: (CallbackResponse) -> Unit,
    ) {
        val key = "writeDescriptor|$serviceUUID|$characteristicUUID|$CLIENT_CHARACTERISTIC_CONFIG"
        val notifyKey = "notification|$serviceUUID|$characteristicUUID"
        callbackMap[key] = callback
        if (notifyCallback != null) {
            callbackMap[notifyKey] = notifyCallback
        }
        val service = bluetoothGatt?.getService(serviceUUID)
        val characteristic = service?.getCharacteristic(characteristicUUID)
        if (characteristic == null) {
            reject(key, "Characteristic not found.")
            return
        }

        val result = bluetoothGatt?.setCharacteristicNotification(characteristic, enable)
        if (result != true) {
            reject(key, "Setting notification failed.")
            return
        }

        val descriptor = characteristic.getDescriptor(UUID.fromString(CLIENT_CHARACTERISTIC_CONFIG))
        if (descriptor == null) {
            reject(key, "Setting notification failed.")
            return
        }

        val value = if (enable) {
            if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            } else if ((characteristic.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            }
        } else {
            BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        }

        // Track this operation as potentially needing bonding
        if (!isBonded()) {
            try {
                ensureBondStateReceiverRegistered()
                pendingBondKeys.add(key)
            } catch (e: Exception) {
                // Don't fail the notification attempt just because bonding
                // can't be tracked. The call will still timeout if bonding is
                // required for some reason
                Logger.warn(TAG, "Error while registering bondStateReceiver: ${e.localizedMessage}")
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusCode = bluetoothGatt?.writeDescriptor(descriptor, value)
            if (statusCode != BluetoothStatusCodes.SUCCESS) {
                reject(key, "Setting notification failed with status code $statusCode.")
                return
            }
        } else {
            descriptor.value = value
            val resultDesc = bluetoothGatt?.writeDescriptor(descriptor)
            if (resultDesc != true) {
                reject(key, "Setting notification failed.")
                return
            }

        }
        setTimeout(key, "Setting notification timeout.", timeout)
        // wait for onDescriptorWrite
    }

    fun readDescriptor(
        serviceUUID: UUID,
        characteristicUUID: UUID,
        descriptorUUID: UUID,
        timeout: Long,
        callback: (CallbackResponse) -> Unit
    ) {
        val key = "readDescriptor|$serviceUUID|$characteristicUUID|$descriptorUUID"
        callbackMap[key] = callback
        val service = bluetoothGatt?.getService(serviceUUID)
        val characteristic = service?.getCharacteristic(characteristicUUID)
        if (characteristic == null) {
            reject(key, "Characteristic not found.")
            return
        }
        val descriptor = characteristic.getDescriptor(descriptorUUID)
        if (descriptor == null) {
            reject(key, "Descriptor not found.")
            return
        }
        val result = bluetoothGatt?.readDescriptor(descriptor)
        if (result != true) {
            reject(key, "Reading descriptor failed.")
            return
        }
        setTimeout(key, "Read descriptor timeout.", timeout)
    }

    fun writeDescriptor(
        serviceUUID: UUID,
        characteristicUUID: UUID,
        descriptorUUID: UUID,
        value: String,
        timeout: Long,
        callback: (CallbackResponse) -> Unit
    ) {
        val key = "writeDescriptor|$serviceUUID|$characteristicUUID|$descriptorUUID"
        callbackMap[key] = callback
        val service = bluetoothGatt?.getService(serviceUUID)
        val characteristic = service?.getCharacteristic(characteristicUUID)
        if (characteristic == null) {
            reject(key, "Characteristic not found.")
            return
        }
        val descriptor = characteristic.getDescriptor(descriptorUUID)
        if (descriptor == null) {
            reject(key, "Descriptor not found.")
            return
        }
        val bytes = stringToBytes(value)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val statusCode = bluetoothGatt?.writeDescriptor(descriptor, bytes)
            if (statusCode != BluetoothStatusCodes.SUCCESS) {
                reject(key, "Writing descriptor failed with status code $statusCode.")
                return
            }
        } else {
            descriptor.value = bytes
            val result = bluetoothGatt?.writeDescriptor(descriptor)
            if (result != true) {
                reject(key, "Writing descriptor failed.")
                return
            }
        }
        setTimeout(key, "Write timeout.", timeout)
    }

    private fun resolve(key: String, value: String) {
        pendingBondKeys.remove(key)
        callbackMap.remove(key)?.let { callback ->
            Logger.debug(TAG, "resolve: $key $value")
            timeoutMap.remove(key)?.let { mainHandler.removeCallbacks(it) }
            callback.invoke(CallbackResponse(true, value))
        }
    }

    private fun reject(key: String, value: String) {
        pendingBondKeys.remove(key)
        callbackMap.remove(key)?.let { callback ->
            Logger.debug(TAG, "reject: $key $value")
            timeoutMap.remove(key)?.let { mainHandler.removeCallbacks(it) }
            callback.invoke(CallbackResponse(false, value))
        }
    }

    // Each operation owns at most one entry in timeoutMap: settling removes
    // its own handler, and a repeated operation with the same key unschedules
    // the handler it replaces.
    private fun startTimeout(key: String, timeout: Long, onTimeout: () -> Unit) {
        val timeoutHandler = TimeoutHandler(key, timeoutMap, onTimeout)
        timeoutMap.put(key, timeoutHandler)?.let { mainHandler.removeCallbacks(it) }
        mainHandler.postDelayed(timeoutHandler, timeout)
    }

    private fun setTimeout(
        key: String, message: String, timeout: Long
    ) {
        startTimeout(key, timeout) {
            reject(key, message)
        }
    }

    private fun setConnectionTimeout(
        key: String,
        message: String,
        gatt: BluetoothGatt?,
        timeout: Long,
    ) {
        startTimeout(key, timeout) {
            cancelEmptyDiscoveryRetry()
            connectionState = STATE_DISCONNECTED
            gatt?.disconnect()
            gatt?.close()
            cleanup()
            reject(key, message)
        }
    }
}
