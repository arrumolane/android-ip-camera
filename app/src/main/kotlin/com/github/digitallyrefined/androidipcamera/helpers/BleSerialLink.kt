package com.github.digitallyrefined.androidipcamera.helpers

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.UUID

/**
 * The ESP32 link over Bluetooth LE (Nordic UART Service), used when no USB serial device is
 * attached. The first contact is a scan; Android then asks once for the passkey. The address is
 * remembered and later connections use autoConnect, so the system reconnects on its own.
 * All GATT work runs on the main thread.
 */
@SuppressLint("MissingPermission")
internal object BleSerialLink {
    private val SERVICE: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
    private val WRITE: UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
    private val NOTIFY: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private const val PREFS = "serial_controls"
    private const val KEY_ADDRESS = "ble_address"
    private const val SCAN_MS = 10_000L
    private const val SCAN_GAP_MS = 30_000L
    private const val CHUNK = 20
    private const val MAX_QUEUE = 32

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<ByteArray>()
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var writing = false
    private var scanning = false
    private var lastScanMs = 0L

    @Volatile
    var connected = false
        private set

    /** Receives every notification from the ESP32. */
    @Volatile
    var onData: ((ByteArray) -> Unit)? = null

    fun ensureConnected(context: Context) {
        val app = context.applicationContext
        main.post { try { connect(app) } catch (_: SecurityException) {} }
    }

    /** Queues [bytes] for the ESP32. Returns false when there is no ready link. */
    fun send(bytes: ByteArray): Boolean {
        if (!connected) return false
        main.post {
            var i = 0
            while (i < bytes.size) {
                if (queue.size >= MAX_QUEUE) queue.removeFirst()
                queue.addLast(bytes.copyOfRange(i, minOf(i + CHUNK, bytes.size)))
                i += CHUNK
            }
            writeNext()
        }
        return true
    }

    private fun allowed(context: Context): Boolean {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return needed.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun connect(context: Context) {
        if (gatt != null || scanning || !allowed(context)) return
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter ?: return
        if (!adapter.isEnabled) return
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ADDRESS, null)
        if (saved != null) {
            val device = adapter.getRemoteDevice(saved)
            if (device.bondState == BluetoothDevice.BOND_BONDED) {
                open(context, device, true)
                return
            }
        }
        val scanner = adapter.bluetoothLeScanner ?: return
        val now = System.currentTimeMillis()
        if (now - lastScanMs < SCAN_GAP_MS) return
        lastScanMs = now
        scanning = true
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                main.post {
                    if (!scanning) return@post
                    scanning = false
                    try {
                        scanner.stopScan(this)
                        if (gatt == null) open(context, result.device, false)
                    } catch (_: Exception) {}
                }
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().build(), callback)
        main.postDelayed({
            if (scanning) {
                scanning = false
                try { scanner.stopScan(callback) } catch (_: Exception) {}
            }
        }, SCAN_MS)
    }

    private fun open(context: Context, device: BluetoothDevice, auto: Boolean) {
        gatt = device.connectGatt(context, auto, callback(context), BluetoothDevice.TRANSPORT_LE)
    }

    private fun drop(context: Context) {
        connected = false
        writing = false
        writeChar = null
        queue.clear()
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        main.postDelayed({ try { connect(context) } catch (_: SecurityException) {} }, 2000)
    }

    private fun writeNext() {
        val g = gatt ?: return
        val c = writeChar ?: return
        if (writing) return
        val next = queue.removeFirstOrNull() ?: return
        @Suppress("DEPRECATION")
        run {
            c.value = next
            writing = g.writeCharacteristic(c)
        }
        if (!writing) {
            queue.addFirst(next)
            main.postDelayed({ writeNext() }, 100)
        }
    }

    private fun callback(context: Context) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (g !== gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (!g.requestMtu(247)) g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    drop(context)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post { if (g === gatt) g.discoverServices() }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post {
                if (g !== gatt) return@post
                val service = g.getService(SERVICE)
                val notify = service?.getCharacteristic(NOTIFY)
                val cccd = notify?.getDescriptor(CCCD)
                if (service == null || notify == null || cccd == null) {
                    g.disconnect()
                    return@post
                }
                writeChar = service.getCharacteristic(WRITE)
                g.setCharacteristicNotification(notify, true)
                @Suppress("DEPRECATION")
                run {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(cccd)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            main.post {
                if (g !== gatt || status != BluetoothGatt.GATT_SUCCESS) return@post
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(KEY_ADDRESS, g.device.address).apply()
                connected = true
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post {
                if (g !== gatt) return@post
                writing = false
                writeNext()
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val value = c.value?.copyOf() ?: return
            onData?.invoke(value)
        }
    }
}
