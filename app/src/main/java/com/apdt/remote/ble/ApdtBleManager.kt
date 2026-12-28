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
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

/**
 * Everything here runs on the main thread: GATT callbacks are delivered there through
 * [handler], so no state needs locking and [onBytes] sees chunks strictly in order.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class ApdtBleManager(private val context: Context) {

    companion object {
        private const val TAG = "ApdtBleManager"
        const val DEVICE_NAME = "APDT"
        private const val SCAN_TIMEOUT_MS = 15_000L
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val MAX_WRITE_RETRIES = 20

        val NUS_SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
        val NUS_RX_CHAR_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // app -> device
        val NUS_TX_CHAR_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // device -> app
        val CCC_DESCRIPTOR_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    /** A new connection is about to deliver data: drop leftovers of the previous one. */
    var onSessionStart: () -> Unit = {}

    /** Raw bytes from the device, in order and without drops. */
    var onBytes: (ByteArray) -> Unit = {}

    private val handler = Handler(Looper.getMainLooper())
    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var scanCallback: ScanCallback? = null
    private var discoveryStarted = false

    /** Usable ATT payload after the 3-byte write header. Updated once MTU is negotiated. */
    @Volatile var negotiatedMtu = 23
        private set

    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var writeRetries = 0

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _statusText = MutableStateFlow("Not connected")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val timeout = Runnable {
        close(
            if (_state.value == ConnectionState.SCANNING)
                "APDT not found - turn on \"Remote (phone)\" on the device"
            else "Connection timed out, try again"
        )
    }

    fun startScanAndConnect() {
        close("Not connected")
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            _statusText.value = "Bluetooth is off"
            return
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                // Results already queued when the scan was stopped still arrive here.
                if (scanCallback !== this) return
                val name = result.scanRecord?.deviceName ?: result.device.name
                if (name == DEVICE_NAME) {
                    stopScan()
                    connectTo(result.device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (scanCallback === this) close("Scan failed ($errorCode)")
            }
        }
        scanCallback = callback
        _state.value = ConnectionState.SCANNING
        _statusText.value = "Scanning for \"$DEVICE_NAME\"..."
        handler.postDelayed(timeout, SCAN_TIMEOUT_MS)
        scanner.startScan(
            null,
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            callback
        )
    }

    fun disconnect() = close("Not connected")

    fun showStatus(text: String) {
        _statusText.value = text
    }

    private fun stopScan() {
        val callback = scanCallback ?: return
        scanCallback = null
        // Null when Bluetooth was switched off meanwhile; the scan is gone then anyway.
        adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner?.stopScan(callback)
    }

    private fun connectTo(device: BluetoothDevice) {
        _state.value = ConnectionState.CONNECTING
        _statusText.value = "Connecting..."
        discoveryStarted = false
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, CONNECT_TIMEOUT_MS)
        gatt = device.connectGatt(
            context, false, gattCallback,
            BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler
        )
    }

    /** Releases everything. Android only has a few GATT slots, so every path must end here. */
    private fun close(reason: String) {
        handler.removeCallbacksAndMessages(null)
        stopScan()
        val old = gatt
        gatt = null
        rxChar = null
        negotiatedMtu = 23
        writeQueue.clear()
        writeInFlight = false
        writeRetries = 0
        old?.disconnect()
        old?.close()
        _state.value = ConnectionState.DISCONNECTED
        _statusText.value = reason
    }

    /** Sends one serial-console command line, e.g. "nav select". A trailing '\n' is added. */
    fun sendCommand(command: String) {
        if (_state.value != ConnectionState.CONNECTED) return
        writeQueue.addLast((command + "\n").toByteArray(Charsets.US_ASCII))
        pumpWriteQueue()
    }

    /** Largest single BLE write payload; a longer line is split across several writes. */
    fun maxLinePayload(): Int = (negotiatedMtu - 3).coerceAtLeast(20)

    /**
     * Sends one newline-terminated line of any length, fragmenting it into MTU-sized
     * writes. The device accumulates fragments until the '\n', so the line arrives whole.
     * Posted to the BLE handler so the write queue is only ever touched on one thread.
     */
    fun sendLine(line: String) {
        val bytes = (line + "\n").toByteArray(Charsets.US_ASCII)
        val frag = maxLinePayload()
        handler.post {
            if (_state.value != ConnectionState.CONNECTED) return@post
            var off = 0
            while (off < bytes.size) {
                val n = minOf(frag, bytes.size - off)
                writeQueue.addLast(bytes.copyOfRange(off, off + n))
                off += n
            }
            pumpWriteQueue()
        }
    }

    private fun pumpWriteQueue() {
        val g = gatt ?: return
        val rx = rxChar ?: return
        if (writeInFlight) return
        val next = writeQueue.firstOrNull() ?: return
        rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        rx.value = next
        if (g.writeCharacteristic(rx)) {
            writeInFlight = true
            writeRetries = 0
            writeQueue.removeFirst()
        } else if (writeRetries++ < MAX_WRITE_RETRIES) {
            handler.postDelayed({ pumpWriteQueue() }, 25) // stack busy, keep the command
        } else {
            Log.w(TAG, "Dropping a command, the stack stays busy")
            writeRetries = 0
            writeQueue.removeFirst()
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                _state.value = ConnectionState.DISCOVERING
                _statusText.value = "Discovering services..."
                if (!g.requestMtu(247)) discover(g)
            } else {
                close(
                    if (_state.value == ConnectionState.CONNECTED) "Connection lost"
                    else "Couldn't connect ($status), try again"
                )
            }
        }

        // Can fire more than once: either side may start the MTU exchange.
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) negotiatedMtu = mtu
            discover(g)
        }

        private fun discover(g: BluetoothGatt) {
            if (discoveryStarted) return
            discoveryStarted = true
            if (!g.discoverServices()) close("Couldn't read the device's services")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val service = g.getService(NUS_SERVICE_UUID)
            val rx = service?.getCharacteristic(NUS_RX_CHAR_UUID)
            val tx = service?.getCharacteristic(NUS_TX_CHAR_UUID)
            val cccd = tx?.getDescriptor(CCC_DESCRIPTOR_UUID)
            if (rx == null || tx == null || cccd == null) {
                close("Remote service not found - restart \"Remote (phone)\" on the device")
                return
            }
            rxChar = rx
            onSessionStart()
            g.setCharacteristicNotification(tx, true)
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (!g.writeDescriptor(cccd)) close("Couldn't subscribe to the screen stream")
        }

        // Only now is the link usable: GATT runs one operation at a time, a command sent
        // before this would have been refused.
        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt || descriptor.uuid != CCC_DESCRIPTOR_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                close("Couldn't subscribe to the screen stream ($status)")
                return
            }
            handler.removeCallbacks(timeout)
            _state.value = ConnectionState.CONNECTED
            _statusText.value = "Connected"
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            writeInFlight = false
            pumpWriteQueue()
        }

        // API 33+
        override fun onCharacteristicChanged(
            g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray
        ) {
            if (g === gatt && characteristic.uuid == NUS_TX_CHAR_UUID) onBytes(value)
        }

        // Older versions only call this one.
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val value = characteristic.value ?: return
            if (g === gatt && characteristic.uuid == NUS_TX_CHAR_UUID) onBytes(value.copyOf())
        }
    }
}
