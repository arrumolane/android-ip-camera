package com.github.digitallyrefined.androidipcamera.helpers

import org.json.JSONObject
import java.util.Locale

/**
 * Live speed, assist mode and brake, decoded from the two serial lines the ESP32 sniffer
 * reports (CH1 = controller to display, CH2 = display to controller).
 */
internal object BikeState {
    /** Estimated from a test ride on a stand; measure the tyre to make the speed exact. */
    private const val WHEEL_CIRCUMFERENCE_M = 1.79
    private const val STOPPED_PERIOD_MS = 20000
    private const val STALE_MS = 2000L

    private val LINE = Regex("^\\d+\\.\\d+ (CH[12]): ((?:[0-9A-F]{2} )+)\\|")

    private var speedKmh = 0.0
    private var brake = false
    private var mode = -1
    private var controllerMs = 0L
    private var displayMs = 0L

    @Synchronized
    fun update(line: String, now: Long) {
        val match = LINE.find(line) ?: return
        val bytes = match.groupValues[2].trim().split(' ').map { it.toInt(16) }
        if (match.groupValues[1] == "CH1") {
            if (bytes.size != 14 || bytes[0] != 0x02 || bytes[1] != 0x0E) return
            if (bytes.fold(0) { a, b -> a xor b } != 0) return
            val period = bytes[8] * 256 + bytes[9]
            speedKmh = if (period <= 0 || period >= STOPPED_PERIOD_MS) 0.0 else WHEEL_CIRCUMFERENCE_M * 3600 / period
            brake = bytes[4] and 0x20 != 0
            controllerMs = now
        } else {
            // The sniffer splits this 20-byte packet; the mode is in the first part.
            if (bytes.size < 16 || bytes[0] != 0x01 || bytes[1] != 0x14) return
            mode = when (bytes[4]) {
                0x00 -> 0
                0x05 -> 1
                0x0A -> 2
                0x0F -> 3
                else -> -1
            }
            displayMs = now
        }
    }

    /** Values that have not been refreshed recently are left out, so a silent bike shows as unknown. */
    @Synchronized
    fun json(now: Long): JSONObject {
        val out = JSONObject()
        if (now - controllerMs < STALE_MS) {
            out.put("speed", String.format(Locale.US, "%.1f", speedKmh))
            out.put("brake", brake)
        }
        if (now - displayMs < STALE_MS && mode >= 0) out.put("mode", mode)
        return out
    }

    fun summary(now: Long): String {
        val state = json(now)
        if (state.length() == 0) return "Bike: no data"
        val speed = if (state.has("speed")) state.getString("speed") else "--"
        val gear = if (state.has("mode")) state.getInt("mode").toString() else "--"
        val braking = if (state.optBoolean("brake")) "   BRAKE" else ""
        return "$speed km/h   mode $gear$braking"
    }
}
