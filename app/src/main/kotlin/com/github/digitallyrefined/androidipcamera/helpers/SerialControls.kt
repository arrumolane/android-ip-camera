package com.github.digitallyrefined.androidipcamera.helpers

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Serial controls: preset buttons that send a configurable message to a USB serial device
 * (for example an ESP32 on the phone's USB port), and named readouts fed by what it sends back.
 *
 * Wire protocol, kept readable in any serial terminal:
 *  - Phone to device: exactly the bytes configured on the button, plus an optional line ending.
 *  - Device to phone: text lines. Each token made of one letter followed by a number, such as
 *    `J512` or `T-3.5`, updates the readout whose key is that letter. Tokens are separated by
 *    spaces or commas, so one line can carry several values: `J512 T23`.
 */
internal object SerialProtocol {
    const val MAX_BUTTONS = 20
    const val MAX_READOUTS = 10
    const val MAX_NAME_LENGTH = 24
    const val MAX_DATA_LENGTH = 200
    const val MAX_LINE_LENGTH = 512

    private val NUMBER = Regex("^-?[0-9]+(\\.[0-9]+)?$")

    /** Turns a button's message into bytes, or null when it is empty or malformed. */
    fun encodePayload(type: String, data: String, eol: String): ByteArray? {
        val body: ByteArray = when (type) {
            "text" -> data.toByteArray(StandardCharsets.UTF_8)
            "dec" -> {
                val parts = data.split(' ', ',', ';', '\t').filter { it.isNotBlank() }
                if (parts.isEmpty()) return null
                val out = ByteArray(parts.size)
                for (i in parts.indices) {
                    val value = parts[i].trim().toIntOrNull() ?: return null
                    if (value < 0 || value > 255) return null
                    out[i] = value.toByte()
                }
                out
            }
            "hex" -> {
                val clean = data.replace("0x", "", ignoreCase = true)
                    .filter { !it.isWhitespace() && it != ',' }
                if (clean.isEmpty() || clean.length % 2 != 0) return null
                val out = ByteArray(clean.length / 2)
                for (i in out.indices) {
                    val value = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                    out[i] = value.toByte()
                }
                out
            }
            else -> return null
        }
        val tail: ByteArray = when (eol) {
            "lf" -> byteArrayOf(10)
            "crlf" -> byteArrayOf(13, 10)
            "cr" -> byteArrayOf(13)
            else -> ByteArray(0)
        }
        if (body.isEmpty() && tail.isEmpty()) return null
        return body + tail
    }

    /** Printable form of sent bytes for the log: ASCII as is, everything else as `<0A>`. */
    fun describe(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if (c in 32..126) {
                sb.append(c.toChar())
            } else {
                sb.append('<').append(String.format(Locale.US, "%02X", c)).append('>')
            }
        }
        return sb.toString()
    }

    /** Extracts `letter + number` tokens from a received line as key/value pairs. */
    fun parseReadings(line: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for (token in line.split(' ', ',', ';', '\t')) {
            if (token.length < 2) continue
            val key = token[0]
            val isLetter = (key in 'A'..'Z') || (key in 'a'..'z')
            if (!isLetter) continue
            val value = token.substring(1)
            if (NUMBER.matches(value)) out.add(key.toString() to value)
        }
        return out
    }

    fun defaultConfig(): JSONObject {
        val buttons = JSONArray()
        buttons.put(button("Left", "dec", "42", "none"))
        buttons.put(button("Right", "dec", "43", "none"))
        buttons.put(button("Alarm", "text", "A", "lf"))
        buttons.put(button("Show 20", "text", "SPD 20", "lf"))
        buttons.put(button("Show 45", "text", "SPD 45", "lf"))
        buttons.put(button("Fake brake", "text", "BRK", "lf"))
        buttons.put(button("Real", "text", "REAL", "lf"))
        while (buttons.length() < MAX_BUTTONS) buttons.put(button("", "text", "", "none"))
        val readouts = JSONArray()
        readouts.put(readout("Homing sensor", "J"))
        while (readouts.length() < MAX_READOUTS) readouts.put(readout("", ""))
        return JSONObject().put("buttons", buttons).put("readouts", readouts)
    }

    /** Rebuilds a config from untrusted JSON, keeping only known fields within their limits. */
    fun sanitizeConfig(raw: JSONObject): JSONObject {
        val buttons = JSONArray()
        val rawButtons = raw.optJSONArray("buttons") ?: JSONArray()
        for (i in 0 until MAX_BUTTONS) {
            val item = rawButtons.optJSONObject(i)
            if (item == null) {
                buttons.put(button("", "text", "", "none"))
                continue
            }
            val type = item.optString("type", "text").let { if (it in TYPES) it else "text" }
            val eol = item.optString("eol", "none").let { if (it in EOLS) it else "none" }
            buttons.put(
                button(
                    clean(item.optString("name", ""), MAX_NAME_LENGTH),
                    type,
                    clean(item.optString("data", ""), MAX_DATA_LENGTH),
                    eol
                )
            )
        }
        val readouts = JSONArray()
        val rawReadouts = raw.optJSONArray("readouts") ?: JSONArray()
        for (i in 0 until MAX_READOUTS) {
            val item = rawReadouts.optJSONObject(i)
            if (item == null) {
                readouts.put(readout("", ""))
                continue
            }
            val key = item.optString("key", "").trim().take(1)
            val validKey = key.isNotEmpty() && ((key[0] in 'A'..'Z') || (key[0] in 'a'..'z'))
            readouts.put(
                readout(clean(item.optString("name", ""), MAX_NAME_LENGTH), if (validKey) key else "")
            )
        }
        return JSONObject().put("buttons", buttons).put("readouts", readouts)
    }

    private val TYPES = setOf("text", "dec", "hex")
    private val EOLS = setOf("none", "lf", "crlf", "cr")

    private fun clean(value: String, max: Int): String =
        value.filter { it.code >= 32 && it.code != 127 }.take(max)

    private fun button(name: String, type: String, data: String, eol: String): JSONObject =
        JSONObject().put("name", name).put("type", type).put("data", data).put("eol", eol)

    private fun readout(name: String, key: String): JSONObject =
        JSONObject().put("name", name).put("key", key)
}

/**
 * Owns the connection to one USB CDC-ACM serial device through Android's USB host API. No root
 * and no driver library: CDC-ACM needs two bulk endpoints and two class requests.
 *
 * The reader blocks in an untimed bulk read, so an idle link wakes nothing and costs no polling.
 */
internal object UsbSerialBridge {
    private const val ACTION_USB_PERMISSION =
        "com.github.digitallyrefined.androidipcamera.USB_SERIAL_PERMISSION"
    private const val PREFS = "serial_controls"
    private const val KEY_CONFIG = "config"
    private const val LOG_CAPACITY = 200
    private const val RETRY_INTERVAL_MS = 2000L
    private const val BAUD_RATE = 115200

    private class Link(
        val device: UsbDevice,
        val connection: UsbDeviceConnection,
        val control: UsbInterface?,
        val data: UsbInterface,
        val epIn: UsbEndpoint,
        val epOut: UsbEndpoint
    )

    private class Candidate(
        val device: UsbDevice,
        val control: UsbInterface?,
        val data: UsbInterface,
        val epIn: UsbEndpoint,
        val epOut: UsbEndpoint
    )

    private class LogEntry(val seq: Long, val timeMs: Long, val dir: String, val text: String)
    private class Reading(val value: String, val timeMs: Long)

    /** Told about every received line; used by the guided bike test to record it. */
    @Volatile
    var lineListener: ((Long, String) -> Unit)? = null

    private val lock = Any()
    private val bleLine = StringBuilder()
    private val writeLock = Any()

    @Volatile
    private var link: Link? = null

    @Volatile
    private var status: String = "idle"

    private var lastAttemptMs = 0L
    private var permissionAskedFor: String? = null
    private val log = ArrayDeque<LogEntry>()
    private var nextSeq = 1L
    private val readings = HashMap<String, Reading>()

    // ---- Configuration ----

    fun loadConfig(context: Context): JSONObject {
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
        if (stored.isNullOrEmpty()) return SerialProtocol.defaultConfig()
        return try {
            SerialProtocol.sanitizeConfig(JSONObject(stored))
        } catch (_: Exception) {
            SerialProtocol.defaultConfig()
        }
    }

    fun saveConfig(context: Context, raw: JSONObject): JSONObject {
        val config = SerialProtocol.sanitizeConfig(raw)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CONFIG, config.toString())
            .apply()
        return config
    }

    // ---- Connection ----

    /** Opens the serial device if one is attached and permitted. Safe to call on every request. */
    fun ensureConnected(context: Context) {
        if (link != null) return
        // No USB link yet: keep the Bluetooth one going as well.
        BleSerialLink.onData = { bytes -> synchronized(bleLine) { feed(bytes, bytes.size, bleLine) } }
        BleSerialLink.ensureConnected(context)
        synchronized(lock) {
            if (link != null) return
            val now = System.currentTimeMillis()
            if (now - lastAttemptMs < RETRY_INTERVAL_MS) return
            lastAttemptMs = now

            val appContext = context.applicationContext
            val usbManager = appContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            if (usbManager == null) {
                status = "unsupported"
                return
            }
            val candidate = findCandidate(usbManager)
            if (candidate == null) {
                status = "no_device"
                permissionAskedFor = null
                return
            }
            if (!usbManager.hasPermission(candidate.device)) {
                status = "no_permission"
                // Ask once per attachment: the system shows its own dialog on the phone.
                if (permissionAskedFor != candidate.device.deviceName) {
                    permissionAskedFor = candidate.device.deviceName
                    requestPermission(appContext, usbManager, candidate.device)
                }
                return
            }
            open(appContext, usbManager, candidate)
        }
    }

    private fun requestPermission(context: Context, usbManager: UsbManager, device: UsbDevice) {
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val pending = PendingIntent.getBroadcast(context, 0, intent, flags)
            usbManager.requestPermission(device, pending)
        } catch (e: Exception) {
            addLog("info", "USB permission request failed: ${e.message}")
        }
    }

    private fun findCandidate(usbManager: UsbManager): Candidate? {
        for (device in usbManager.deviceList.values) {
            var control: UsbInterface? = null
            var data: UsbInterface? = null
            var epIn: UsbEndpoint? = null
            var epOut: UsbEndpoint? = null
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM && control == null) {
                    control = iface
                }
                if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && data == null) {
                    var foundIn: UsbEndpoint? = null
                    var foundOut: UsbEndpoint? = null
                    for (e in 0 until iface.endpointCount) {
                        val ep = iface.getEndpoint(e)
                        if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                        if (ep.direction == UsbConstants.USB_DIR_IN) {
                            if (foundIn == null) foundIn = ep
                        } else {
                            if (foundOut == null) foundOut = ep
                        }
                    }
                    if (foundIn != null && foundOut != null) {
                        data = iface
                        epIn = foundIn
                        epOut = foundOut
                    }
                }
            }
            val dataIface = data
            val inEndpoint = epIn
            val outEndpoint = epOut
            if (dataIface != null && inEndpoint != null && outEndpoint != null) {
                return Candidate(device, control, dataIface, inEndpoint, outEndpoint)
            }
        }
        return null
    }

    private fun open(context: Context, usbManager: UsbManager, candidate: Candidate) {
        val connection = try {
            usbManager.openDevice(candidate.device)
        } catch (_: Exception) {
            null
        }
        if (connection == null) {
            status = "open_failed"
            return
        }
        try {
            if (candidate.control != null) connection.claimInterface(candidate.control, true)
            if (!connection.claimInterface(candidate.data, true)) {
                connection.close()
                status = "open_failed"
                return
            }
            val controlId = candidate.control?.id ?: 0
            // SET_LINE_CODING: baud rate (little-endian), 1 stop bit, no parity, 8 data bits.
            val coding = byteArrayOf(
                (BAUD_RATE and 0xFF).toByte(),
                ((BAUD_RATE shr 8) and 0xFF).toByte(),
                ((BAUD_RATE shr 16) and 0xFF).toByte(),
                ((BAUD_RATE shr 24) and 0xFF).toByte(),
                0, 0, 8
            )
            connection.controlTransfer(0x21, 0x20, 0, controlId, coding, coding.size, 1000)
            // SET_CONTROL_LINE_STATE: DTR on, RTS off. RTS is left low on purpose: on Espressif's
            // USB-Serial-JTAG it drives the chip's reset line.
            connection.controlTransfer(0x21, 0x22, 0x01, controlId, null, 0, 1000)
        } catch (e: Exception) {
            try { connection.close() } catch (_: Exception) {}
            status = "open_failed"
            addLog("info", "USB open failed: ${e.message}")
            return
        }

        val opened = Link(
            candidate.device, connection, candidate.control, candidate.data, candidate.epIn, candidate.epOut
        )
        link = opened
        status = "connected"
        addLog("info", "Connected: ${deviceLabel(candidate.device)}")
        val reader = Thread({ readLoop(context, opened) }, "UsbSerialReader")
        reader.isDaemon = true
        reader.start()
    }

    private fun readLoop(context: Context, current: Link) {
        val buffer = ByteArray(1024)
        val lineBuffer = StringBuilder()
        var failures = 0
        while (link === current) {
            val count = try {
                // Timeout 0 blocks until data arrives or the device goes away.
                current.connection.bulkTransfer(current.epIn, buffer, buffer.size, 0)
            } catch (_: Exception) {
                -1
            }
            if (count > 0) {
                failures = 0
                feed(buffer, count, lineBuffer)
            } else if (count < 0) {
                if (!isAttached(context, current.device)) break
                failures++
                if (failures >= 5) break
                try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        closeLink(current, "disconnected")
    }

    private fun isAttached(context: Context, device: UsbDevice): Boolean {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        return try {
            usbManager.deviceList.values.any { it.deviceName == device.deviceName }
        } catch (_: Exception) {
            false
        }
    }

    private fun closeLink(current: Link, newStatus: String) {
        var closed = false
        synchronized(lock) {
            if (link === current) {
                link = null
                status = newStatus
                lastAttemptMs = 0L
                closed = true
            }
        }
        if (!closed) return
        try { current.connection.releaseInterface(current.data) } catch (_: Exception) {}
        if (current.control != null) {
            try { current.connection.releaseInterface(current.control) } catch (_: Exception) {}
        }
        try { current.connection.close() } catch (_: Exception) {}
        addLog("info", "Disconnected")
    }

    private fun feed(buffer: ByteArray, count: Int, lineBuffer: StringBuilder) {
        for (i in 0 until count) {
            val c = buffer[i].toInt() and 0xFF
            if (c == 10) {
                emitLine(lineBuffer)
            } else if (c != 13) {
                lineBuffer.append(if (c in 32..126) c.toChar() else '?')
                if (lineBuffer.length >= SerialProtocol.MAX_LINE_LENGTH) emitLine(lineBuffer)
            }
        }
    }

    private fun emitLine(lineBuffer: StringBuilder) {
        val line = lineBuffer.toString()
        lineBuffer.setLength(0)
        if (line.isEmpty()) return
        val now = System.currentTimeMillis()
        BikeState.update(line, now)
        if (line.startsWith("PANIC")) ParkGuard.onPanic()
        lineListener?.invoke(now, line)
        val parsed = SerialProtocol.parseReadings(line)
        synchronized(log) {
            appendLogLocked("rx", line, now)
            for ((key, value) in parsed) readings[key] = Reading(value, now)
        }
    }

    // ---- Sending ----

    /** Sends [bytes]. Returns the number of bytes written, or -1 when there is no usable link. */
    fun send(context: Context, bytes: ByteArray): Int {
        ensureConnected(context)
        val current = link
        if (current == null) {
            if (!BleSerialLink.send(bytes)) return -1
            addLog("tx", SerialProtocol.describe(bytes))
            return bytes.size
        }
        val written = synchronized(writeLock) {
            try {
                current.connection.bulkTransfer(current.epOut, bytes, bytes.size, 1000)
            } catch (_: Exception) {
                -1
            }
        }
        if (written < 0) {
            closeLink(current, "disconnected")
            return -1
        }
        addLog("tx", SerialProtocol.describe(bytes))
        return written
    }

    // ---- State for the web page ----

    fun stateJson(context: Context, afterSeq: Long): JSONObject {
        ensureConnected(context)
        val current = link
        val now = System.currentTimeMillis()
        val out = JSONObject()
        out.put("connected", current != null || BleSerialLink.connected)
        out.put("status", if (current == null && BleSerialLink.connected) "connected" else status)
        out.put(
            "device",
            when {
                current != null -> deviceLabel(current.device)
                BleSerialLink.connected -> "Bluetooth"
                else -> ""
            }
        )
        out.put("now", now)
        val lines = JSONArray()
        val values = JSONObject()
        var lastSeq = 0L
        synchronized(log) {
            for (entry in log) {
                lastSeq = entry.seq
                if (entry.seq > afterSeq) {
                    lines.put(
                        JSONObject()
                            .put("n", entry.seq)
                            .put("t", entry.timeMs)
                            .put("d", entry.dir)
                            .put("s", entry.text)
                    )
                }
            }
            for ((key, reading) in readings) {
                values.put(key, JSONObject().put("v", reading.value).put("t", reading.timeMs))
            }
        }
        out.put("seq", lastSeq)
        out.put("log", lines)
        out.put("values", values)
        out.put("bike", BikeState.json(now))
        out.put("config", loadConfig(context))
        return out
    }

    private fun deviceLabel(device: UsbDevice): String {
        val name = try {
            device.productName
        } catch (_: Exception) {
            null
        }
        val ids = String.format(Locale.US, "%04X:%04X", device.vendorId, device.productId)
        return if (name.isNullOrBlank()) ids else "$name ($ids)"
    }

    private fun addLog(dir: String, text: String) {
        synchronized(log) { appendLogLocked(dir, text, System.currentTimeMillis()) }
    }

    private fun appendLogLocked(dir: String, text: String, timeMs: Long) {
        log.addLast(LogEntry(nextSeq++, timeMs, dir, text))
        while (log.size > LOG_CAPACITY) log.removeFirst()
    }
}
