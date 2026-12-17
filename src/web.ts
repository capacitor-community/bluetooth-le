import { WebPlugin } from '@capacitor/core';

import { hexStringToDataView, mapToObject, toArrayBufferDataView, webUUIDToString } from './conversion';
import type {
  BleCharacteristic,
  BleCharacteristicProperties,
  BleDescriptor,
  BleService,
  ConnectOptions,
  BleDevice,
  BleServices,
  BluetoothLePlugin,
  BooleanResult,
  DeviceIdOptions,
  GetConnectedDevicesOptions,
  GetDevicesOptions,
  GetDevicesResult,
  ReadDescriptorOptions,
  ReadOptions,
  ReadResult,
  ReadRssiResult,
  RequestBleDeviceOptions,
  ScanResultInternal,
  WriteOptions,
  WriteDescriptorOptions,
  GetMtuResult,
  RequestConnectionPriorityOptions,
} from './definitions';
import { runWithTimeout } from './timeout';

export class BluetoothLeWeb extends WebPlugin implements BluetoothLePlugin {
  private deviceMap = new Map<string, BluetoothDevice>();
  private discoveredDevices = new Map<string, boolean>();
  private scan: BluetoothLEScan | null = null;
  private requestBleDeviceOptions: RequestBleDeviceOptions | undefined;
  private DEFAULT_CONNECTION_TIMEOUT = 10000;

  async initialize(): Promise<void> {
    if (typeof navigator === 'undefined' || !navigator.bluetooth) {
      throw this.unavailable('Web Bluetooth API not available in this browser.');
    }
    const isAvailable = await navigator.bluetooth.getAvailability();
    if (!isAvailable) {
      throw this.unavailable('No Bluetooth radio available.');
    }
  }

  async isEnabled(): Promise<BooleanResult> {
    // not available on web
    return { value: true };
  }

  async requestEnable(): Promise<void> {
    throw this.unavailable('requestEnable is not available on web.');
  }

  async enable(): Promise<void> {
    throw this.unavailable('enable is not available on web.');
  }

  async disable(): Promise<void> {
    throw this.unavailable('disable is not available on web.');
  }

  async startEnabledNotifications(): Promise<void> {
    // not available on web
  }

  async stopEnabledNotifications(): Promise<void> {
    // not available on web
  }

  async isLocationEnabled(): Promise<BooleanResult> {
    throw this.unavailable('isLocationEnabled is not available on web.');
  }

  async openLocationSettings(): Promise<void> {
    throw this.unavailable('openLocationSettings is not available on web.');
  }

  async openBluetoothSettings(): Promise<void> {
    throw this.unavailable('openBluetoothSettings is not available on web.');
  }

  async openAppSettings(): Promise<void> {
    throw this.unavailable('openAppSettings is not available on web.');
  }

  async setDisplayStrings(): Promise<void> {
    // not available on web
  }

  async requestDevice(options?: RequestBleDeviceOptions): Promise<BleDevice> {
    const filters = this.getFilters(options);
    const device = await navigator.bluetooth.requestDevice({
      filters: filters.length ? filters : undefined,
      optionalServices: options?.optionalServices,
      acceptAllDevices: filters.length === 0,
    });
    this.deviceMap.set(device.id, device);
    const bleDevice = this.getBleDevice(device);
    return bleDevice;
  }

  async requestLEScan(options?: RequestBleDeviceOptions): Promise<void> {
    this.requestBleDeviceOptions = options;
    const filters = this.getFilters(options);
    await this.stopLEScan();
    this.discoveredDevices = new Map<string, boolean>();
    navigator.bluetooth.removeEventListener(
      'advertisementreceived',
      this.onAdvertisementReceivedCallback as EventListener,
    );
    navigator.bluetooth.addEventListener('advertisementreceived', this.onAdvertisementReceivedCallback);
    this.scan = await navigator.bluetooth.requestLEScan({
      filters: filters.length ? filters : undefined,
      acceptAllAdvertisements: filters.length === 0,
      keepRepeatedDevices: options?.allowDuplicates,
    });
  }

  private onAdvertisementReceivedCallback = this.onAdvertisementReceived.bind(this);

  private onAdvertisementReceived(event: BluetoothAdvertisingEvent): void {
    const deviceId = event.device.id;
    this.deviceMap.set(deviceId, event.device);
    const isNew = !this.discoveredDevices.has(deviceId);

    // Apply service data filtering client-side (Web Bluetooth API doesn't support it in scan filters)
    if (this.requestBleDeviceOptions?.serviceData && !this.matchesServiceDataFilter(event)) {
      return;
    }

    if (isNew || this.requestBleDeviceOptions?.allowDuplicates) {
      this.discoveredDevices.set(deviceId, true);
      const device = this.getBleDevice(event.device);
      const result: ScanResultInternal = {
        device,
        localName: device.name,
        rssi: event.rssi,
        txPower: event.txPower,
        manufacturerData: mapToObject(event.manufacturerData),
        serviceData: mapToObject(event.serviceData),
        uuids: event.uuids?.map(webUUIDToString),
      };
      this.notifyListeners('onScanResult', result);
    }
  }

  async stopLEScan(): Promise<void> {
    if (this.scan?.active) {
      this.scan.stop();
    }
    this.scan = null;
  }

  async getDevices(options: GetDevicesOptions): Promise<GetDevicesResult> {
    const devices = await navigator.bluetooth.getDevices();
    const bleDevices = devices
      .filter((device) => options.deviceIds.includes(device.id))
      .map((device) => {
        this.deviceMap.set(device.id, device);
        const bleDevice = this.getBleDevice(device);
        return bleDevice;
      });
    return { devices: bleDevices };
  }

  async getConnectedDevices(_options: GetConnectedDevicesOptions): Promise<GetDevicesResult> {
    const devices = await navigator.bluetooth.getDevices();
    const bleDevices = devices
      .filter((device) => {
        return device.gatt?.connected;
      })
      .map((device) => {
        this.deviceMap.set(device.id, device);
        const bleDevice = this.getBleDevice(device);
        return bleDevice;
      });
    return { devices: bleDevices };
  }

  async getBondedDevices(): Promise<GetDevicesResult> {
    return {} as Promise<GetDevicesResult>;
  }

  async connect(options: ConnectOptions): Promise<void> {
    const device = this.getDeviceFromMap(options.deviceId);
    device.removeEventListener('gattserverdisconnected', this.onDisconnectedCallback);
    device.addEventListener('gattserverdisconnected', this.onDisconnectedCallback);
    const timeoutError = Symbol();
    if (device.gatt === undefined) {
      throw new Error('No gatt server available.');
    }
    try {
      const timeout = options.timeout ?? this.DEFAULT_CONNECTION_TIMEOUT;
      await runWithTimeout(device.gatt.connect(), timeout, timeoutError);
    } catch (error) {
      // cancel pending connect call, does not work yet in chromium because of a bug:
      // https://bugs.chromium.org/p/chromium/issues/detail?id=684073
      await device.gatt?.disconnect();
      if (error === timeoutError) {
        throw new Error('Connection timeout');
      } else {
        throw error;
      }
    }
  }

  private onDisconnectedCallback = this.onDisconnected.bind(this);

  private onDisconnected(event: Event): void {
    const deviceId = (event.target as BluetoothDevice).id;
    const key = `disconnected|${deviceId}`;
    this.notifyListeners(key, null);
  }

  async createBond(_options: DeviceIdOptions): Promise<void> {
    throw this.unavailable('createBond is not available on web.');
  }

  async isBonded(_options: DeviceIdOptions): Promise<BooleanResult> {
    throw this.unavailable('isBonded is not available on web.');
  }

  async disconnect(options: DeviceIdOptions): Promise<void> {
    this.getDeviceFromMap(options.deviceId).gatt?.disconnect();
  }

  async getServices(options: DeviceIdOptions): Promise<BleServices> {
    const services = (await this.getDeviceFromMap(options.deviceId).gatt?.getPrimaryServices()) ?? [];
    const bleServices: BleService[] = [];
    for (const service of services) {
      const characteristics = await service.getCharacteristics();
      const bleCharacteristics: BleCharacteristic[] = [];
      for (const characteristic of characteristics) {
        bleCharacteristics.push({
          uuid: characteristic.uuid,
          properties: this.getProperties(characteristic),
          descriptors: await this.getDescriptors(characteristic),
        });
      }
      bleServices.push({ uuid: service.uuid, characteristics: bleCharacteristics });
    }
    return { services: bleServices };
  }

  private async getDescriptors(characteristic: BluetoothRemoteGATTCharacteristic): Promise<BleDescriptor[]> {
    try {
      const descriptors = await characteristic.getDescriptors();
      return descriptors.map((descriptor) => ({
        uuid: descriptor.uuid,
      }));
    } catch {
      return [];
    }
  }

  private getProperties(characteristic: BluetoothRemoteGATTCharacteristic): BleCharacteristicProperties {
    return {
      broadcast: characteristic.properties.broadcast,
      read: characteristic.properties.read,
      writeWithoutResponse: characteristic.properties.writeWithoutResponse,
      write: characteristic.properties.write,
      notify: characteristic.properties.notify,
      indicate: characteristic.properties.indicate,
      authenticatedSignedWrites: characteristic.properties.authenticatedSignedWrites,
      reliableWrite: characteristic.properties.reliableWrite,
      writableAuxiliaries: characteristic.properties.writableAuxiliaries,
    };
  }

  private async getCharacteristic(
    options: ReadOptions | WriteOptions,
  ): Promise<BluetoothRemoteGATTCharacteristic | undefined> {
    const service = await this.getDeviceFromMap(options.deviceId).gatt?.getPrimaryService(options?.service);
    return service?.getCharacteristic(options?.characteristic);
  }

  private async getDescriptor(
    options: ReadDescriptorOptions | WriteDescriptorOptions,
  ): Promise<BluetoothRemoteGATTDescriptor | undefined> {
    const characteristic = await this.getCharacteristic(options);
    return characteristic?.getDescriptor(options?.descriptor);
  }

  async discoverServices(_options: DeviceIdOptions): Promise<void> {
    throw this.unavailable('discoverServices is not available on web.');
  }

  async getMtu(_options: DeviceIdOptions): Promise<GetMtuResult> {
    throw this.unavailable('getMtu is not available on web.');
  }

  async requestConnectionPriority(_options: RequestConnectionPriorityOptions): Promise<void> {
    throw this.unavailable('requestConnectionPriority is not available on web.');
  }

  async readRssi(_options: DeviceIdOptions): Promise<ReadRssiResult> {
    throw this.unavailable('readRssi is not available on web.');
  }

  async read(options: ReadOptions): Promise<ReadResult> {
    const characteristic = await this.getCharacteristic(options);
    const value = await characteristic?.readValue();
    return { value };
  }

  async write(options: WriteOptions): Promise<void> {
    const characteristic = await this.getCharacteristic(options);
    let dataView: DataView;
    if (typeof options.value === 'string') {
      dataView = hexStringToDataView(options.value);
    } else {
      dataView = options.value;
    }
    await characteristic?.writeValueWithResponse(toArrayBufferDataView(dataView));
  }

  async writeWithoutResponse(options: WriteOptions): Promise<void> {
    const characteristic = await this.getCharacteristic(options);
    let dataView: DataView;
    if (typeof options.value === 'string') {
      dataView = hexStringToDataView(options.value);
    } else {
      dataView = options.value;
    }
    await characteristic?.writeValueWithoutResponse(toArrayBufferDataView(dataView));
  }

  async readDescriptor(options: ReadDescriptorOptions): Promise<ReadResult> {
    const descriptor = await this.getDescriptor(options);
    const value = await descriptor?.readValue();
    return { value };
  }

  async writeDescriptor(options: WriteDescriptorOptions): Promise<void> {
    const descriptor = await this.getDescriptor(options);
    let dataView: DataView;
    if (typeof options.value === 'string') {
      dataView = hexStringToDataView(options.value);
    } else {
      dataView = options.value;
    }
    await descriptor?.writeValue(toArrayBufferDataView(dataView));
  }

  async startNotifications(options: ReadOptions): Promise<void> {
    const characteristic = await this.getCharacteristic(options);
    characteristic?.removeEventListener('characteristicvaluechanged', this.onCharacteristicValueChangedCallback);
    characteristic?.addEventListener('characteristicvaluechanged', this.onCharacteristicValueChangedCallback);
    await characteristic?.startNotifications();
  }

  private onCharacteristicValueChangedCallback = this.onCharacteristicValueChanged.bind(this);

  private onCharacteristicValueChanged(event: Event): void {
    const characteristic = event.target as BluetoothRemoteGATTCharacteristic;
    const key = `notification|${characteristic.service?.device.id}|${characteristic.service?.uuid}|${characteristic.uuid}`;
    this.notifyListeners(key, {
      value: characteristic.value,
    });
  }

  async stopNotifications(options: ReadOptions): Promise<void> {
    const characteristic = await this.getCharacteristic(options);
    await characteristic?.stopNotifications();
  }

  private getFilters(options?: RequestBleDeviceOptions): BluetoothLEScanFilter[] {
    const filters: BluetoothLEScanFilter[] = [];
    for (const service of options?.services ?? []) {
      filters.push({
        services: [service],
        name: options?.name,
        namePrefix: options?.namePrefix,
      });
    }
    for (const manufacturerData of options?.manufacturerData ?? []) {
      // Cast to any to avoid type incompatibility - conversion is handled in bleClient.ts
      filters.push({
        manufacturerData: [manufacturerData as any],
        name: options?.name,
        namePrefix: options?.namePrefix,
      });
    }
    if ((options?.name || options?.namePrefix) && filters.length === 0) {
      filters.push({
        name: options.name,
        namePrefix: options.namePrefix,
      });
    }
    // Note: Web Bluetooth API does not support service data in scan filters.
    // Service data filtering will be done client-side in onAdvertisementReceived.
    // We still accept serviceData in options for API consistency across platforms.
    return filters;
  }

  private matchesServiceDataFilter(event: BluetoothAdvertisingEvent): boolean {
    const filters = this.requestBleDeviceOptions?.serviceData;
    if (!filters || filters.length === 0) {
      return true; // No filters, accept all
    }

    if (!event.serviceData) {
      return false; // No service data in advertisement
    }

    // Check if any filter matches (OR logic)
    for (const filter of filters) {
      const serviceData = event.serviceData.get(filter.serviceUuid);
      if (!serviceData) {
        continue; // This filter doesn't match, try next
      }

      // If we have service data for this UUID
      if (!filter.dataPrefix) {
        return true; // Filter matched by service UUID alone
      }

      // Check data prefix (DataView on web)
      const data = new Uint8Array(serviceData.buffer);
      const prefixView = filter.dataPrefix as DataView;

      if (data.length < prefixView.byteLength) {
        continue; // Data too short
      }

      // Apply mask if provided
      if (filter.mask) {
        const maskView = filter.mask as DataView;
        let matches = true;
        for (let i = 0; i < prefixView.byteLength; i++) {
          if ((data[i] & maskView.getUint8(i)) !== (prefixView.getUint8(i) & maskView.getUint8(i))) {
            matches = false;
            break;
          }
        }
        if (matches) {
          return true;
        }
      } else {
        // Check if data starts with prefix
        let matches = true;
        for (let i = 0; i < prefixView.byteLength; i++) {
          if (data[i] !== prefixView.getUint8(i)) {
            matches = false;
            break;
          }
        }
        if (matches) {
          return true;
        }
      }
    }

    return false; // No filter matched
  }

  private getDeviceFromMap(deviceId: string): BluetoothDevice {
    const device = this.deviceMap.get(deviceId);
    if (device === undefined) {
      throw new Error('Device not found. Call "requestDevice", "requestLEScan" or "getDevices" first.');
    }
    return device;
  }

  private getBleDevice(device: BluetoothDevice): BleDevice {
    const bleDevice: BleDevice = {
      deviceId: device.id,
      // use undefined instead of null if name is not available
      name: device.name ?? undefined,
    };
    return bleDevice;
  }
}
