package com.apdt.remote.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Talks to the APDT firmware's existing BLE Serial (Nordic UART Service) API.
 * Same NUS UUIDs the firmware's BLE_API/BLESerialService already advertises
 * (see core/settings.cpp::enableBLEAPI() and modules/ble_api/services/BLESerialService.h
 * in the APDT/Bruce source) - no custom protocol was invented here, this app is just
 * a client of the serial command console (nav/display/...) that already exists.
 */
enum class ConnectionState {
    DISCONNECTED, SCANNING, CONNECTING, DISCOVERING, CONNECTED
}

class ApdtBleManager(private val context: Context) {

    companion object {
        private const val TAG = "ApdtBleManager"
        const val DEVICE_NAME = "APDT"

        val NUS_SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NUS_RX_CHAR_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // app -> device
        val NUS_TX_CHAR_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // device -> app
        val CCC_DESCRIPTOR_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager.adapter

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _statusText = MutableStateFlow("Not connected")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    // Raw bytes received from the TX characteristic, in order. ScreenProtocol consumes this.
    private val _incomingBytes = MutableSharedFlow<ByteArray>(extraBufferCapacity = 256)
    val incomingBytes = _incomingBytes.asSharedFlow()

    private var writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false

    @SuppressLint("MissingPermission")
    fun startScanAndConnect() {
        val adapter = adapter
        if (adapter == null || !adapter.isEnabled) {
            _statusText.value = "Bluetooth is off"
            return
        }
        disconnect()
        _state.value = ConnectionState.SCANNING
        _statusText.value = "Scanning for \"$DEVICE_NAME\"..."

        val scanner = adapter.bluetoothLeScanner ?: run {
            _statusText.value = "BLE scanner unavailable"
            _state.value = ConnectionState.DISCONNECTED
            return
        }
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        scanner.startScan(null, settings, object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = try {
                    result.scanRecord?.deviceName ?: result.device.name
                } catch (se: SecurityException) {
                    null
                }
                if (name == DEVICE_NAME) {
                    scanner.stopScan(this)
                    connectTo(result.device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                _statusText.value = "Scan failed ($errorCode)"
                _state.value = ConnectionState.DISCONNECTED
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun connectTo(device: BluetoothDevice) {
        _state.value = ConnectionState.CONNECTING
        _statusText.value = "Connecting..."
        gatt = device.connectGatt(context, false, gattCallback)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        rxChar = null
        txChar = null
        writeQueue.clear()
        writeInFlight = false
        _state.value = ConnectionState.DISCONNECTED
        _statusText.value = "Not connected"
    }

    /** Sends one serial-console command line, e.g. "nav select". A trailing '\n' is added. */
    fun sendCommand(command: String) {
        enqueueWrite((command + "\n").toByteArray(Charsets.US_ASCII))
    }

    @SuppressLint("MissingPermission")
    private fun enqueueWrite(bytes: ByteArray) {
        val rx = rxChar ?: return
        val g = gatt ?: return
        writeQueue.addLast(bytes)
        pumpWriteQueue(g, rx)
    }

    @SuppressLint("MissingPermission")
    private fun pumpWriteQueue(g: BluetoothGatt, rx: BluetoothGattCharacteristic) {
        if (writeInFlight) return
        val next = writeQueue.removeFirstOrNull() ?: return
        writeInFlight = true
        rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        rx.value = next
        val ok = g.writeCharacteristic(rx)
        if (!ok) {
            writeInFlight = false
            Log.w(TAG, "writeCharacteristic failed to start")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _state.value = ConnectionState.DISCOVERING
                _statusText.value = "Discovering services..."
                g.requestMtu(247)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                _state.value = ConnectionState.DISCONNECTED
                _statusText.value = "Disconnected"
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(NUS_SERVICE_UUID)
            if (service == null) {
                _statusText.value = "APDT's Remote service not found - open \"Remote (phone)\" in the Bluetooth menu on the device first"
                disconnect()
                return
            }
            rxChar = service.getCharacteristic(NUS_RX_CHAR_UUID)
            txChar = service.getCharacteristic(NUS_TX_CHAR_UUID)
            val tx = txChar
            if (tx != null) {
                g.setCharacteristicNotification(tx, true)
                val cccd = tx.getDescriptor(CCC_DESCRIPTOR_UUID)
                if (cccd != null) {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                }
            }
            _state.value = ConnectionState.CONNECTED
            _statusText.value = "Connected"
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            writeInFlight = false
            val rx = rxChar
            if (rx != null) pumpWriteQueue(g, rx)
        }

        // API 33+ path.
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == NUS_TX_CHAR_UUID) {
                _incomingBytes.tryEmit(value)
            }
        }

        // Pre-API 33 path (deprecated, but still the only one called on those OS versions).
        @Suppress("DEPRECATION")
        @SuppressLint("MissingPermission")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == NUS_TX_CHAR_UUID) {
                characteristic.value?.let { _incomingBytes.tryEmit(it) }
            }
        }
    }
}
