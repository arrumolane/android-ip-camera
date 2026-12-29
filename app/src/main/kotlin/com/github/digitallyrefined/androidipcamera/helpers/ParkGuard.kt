package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.location.Location
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Anti-theft guard. Runs on the phone's own GPS so it works even when the bike is off, and
 * uses the ESP link (when present) to flash a countdown on the bike's display and to read the
 * owner's secret disarm combo from the speed-mode and brake controls.
 *
 * ACTIVE -> (idle) -> PARKED -> (moves) -> COUNTDOWN -> (reaches 0 / times out) -> ALARM
 * The combo, or a disarm from the app, drops it back to ACTIVE at any time.
 */
internal object ParkGuard {
    private const val PREFS_KEY = "park_guard_config"

    enum class State { ACTIVE, PARKED, COUNTDOWN, ALARM }

    // --- config (persisted) ---
    @Volatile var enabled = false
    @Volatile var idleMinutes = 3
    @Volatile var ringSeconds = 30
    @Volatile var ownerAttempts = 3
    @Volatile var link = ""
    @Volatile var theftMessage = "'s bike has been stolen."
    @Volatile var duressMessage = "'s bike has been stolen and he could be in trouble."
    @Volatile var ownerName = ""
    @Volatile private var contacts = JSONArray()   // [{name, number, duress}]
    @Volatile private var combo: List<String> = emptyList()   // e.g. [up, down, up, up, down, down, brake]

    // --- tuning ---
    private const val MOVE_START_M = 5.0      // leaving this ring while parked starts the countdown
    private const val START_SUSTAIN_MS = 5000L
    private const val MOVE_ACTIVITY_M = 10.0  // GPS jump this big counts as the rider moving
    private const val COUNTDOWN_MAX_MS = 120000L
    private const val COMBO_GAP_MS = 6000L
    private const val FLASH_MS = 450L

    // --- runtime ---
    @Volatile var state = State.ACTIVE
    private var anchorLat = 0.0
    private var anchorLon = 0.0
    private var lastLat = Double.NaN
    private var lastLon = Double.NaN
    private var lastActivity = 0L
    private var movedSince = 0L
    private var countdownStart = 0L
    @Volatile private var countdownNumber = 99
    private var alarmSince = 0L
    private var loaded = false
    private var appContext: Context? = null

    private val comboBuffer = ArrayList<Pair<String, Long>>()
    @Volatile private var flashing = false

    // callbacks the service sets (siren on/off run on the main thread there)
    @Volatile var onAlarm: (() -> Unit)? = null
    @Volatile var onClear: (() -> Unit)? = null

    @Synchronized
    fun load(context: Context) {
        appContext = context.applicationContext
        if (loaded) return
        val raw = PreferenceManager.getDefaultSharedPreferences(context).getString(PREFS_KEY, null)
        if (raw != null) applyJson(JSONObject(raw))
        loaded = true
    }

    private fun applyJson(o: JSONObject) {
        enabled = o.optBoolean("enabled", enabled)
        idleMinutes = o.optInt("idleMinutes", idleMinutes).coerceIn(1, 60)
        ringSeconds = o.optInt("ringSeconds", ringSeconds).coerceIn(10, 120)
        ownerAttempts = o.optInt("ownerAttempts", ownerAttempts).coerceIn(1, 10)
        link = o.optString("link", link)
        ownerName = o.optString("ownerName", ownerName)
        theftMessage = o.optString("theftMessage", theftMessage)
        duressMessage = o.optString("duressMessage", duressMessage)
        o.optJSONArray("contacts")?.let { contacts = it }
        o.optJSONArray("combo")?.let {
            val list = ArrayList<String>()
            for (i in 0 until it.length()) list.add(it.optString(i))
            combo = list
        }
    }

    @Synchronized
    fun saveConfig(context: Context, o: JSONObject) {
        applyJson(o)
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(PREFS_KEY, configJson().toString()).apply()
        loaded = true
        appContext = context.applicationContext
    }

    private fun configJson(): JSONObject = JSONObject()
        .put("enabled", enabled).put("idleMinutes", idleMinutes)
        .put("ringSeconds", ringSeconds).put("ownerAttempts", ownerAttempts)
        .put("link", link).put("ownerName", ownerName)
        .put("theftMessage", theftMessage).put("duressMessage", duressMessage)
        .put("contacts", contacts).put("combo", JSONArray(combo))

    // --- manual controls from the app ---
    @Synchronized fun arm() { if (state == State.ACTIVE && !lastLat.isNaN()) { anchorLat = lastLat; anchorLon = lastLon; state = State.PARKED } }

    @Synchronized
    fun disarm() {
        val wasAlarm = state == State.ALARM
        state = State.ACTIVE
        movedSince = 0; countdownStart = 0; alarmSince = 0
        comboBuffer.clear()
        lastActivity = System.currentTimeMillis()
        stopFlash()
        if (wasAlarm) { AlertDispatcher.stop(); onClear?.invoke() }
    }

    /** Duress: panic button on the ESP, or a test from the app. Messages the sub-list only. */
    @Synchronized
    fun panic(context: Context) {
        load(context)
        AlertDispatcher.fireDuress(context, ownerName, duressMessage, link, contacts)
    }

    /** Panic line "PANIC" arriving from the ESP (the wired button, held 2 s). */
    @Synchronized
    fun onPanic() { appContext?.let { AlertDispatcher.fireDuress(it, ownerName, duressMessage, link, contacts) } }

    // --- the secret disarm combo, fed from BikeState as the rider presses controls ---
    @Synchronized
    fun onControlEvent(token: String, now: Long) {
        if (state != State.PARKED && state != State.COUNTDOWN) return
        if (combo.isEmpty()) return
        if (comboBuffer.isNotEmpty() && now - comboBuffer.last().second > COMBO_GAP_MS) comboBuffer.clear()
        comboBuffer.add(token to now)
        while (comboBuffer.size > combo.size) comboBuffer.removeAt(0)
        if (comboBuffer.size == combo.size && comboBuffer.map { it.first } == combo) disarm()
    }

    @Synchronized
    fun onLocation(context: Context, loc: Location, now: Long) {
        load(context)
        val lat = loc.latitude; val lon = loc.longitude
        val bikeActive = BikeState.lastActiveMs > 0 && now - BikeState.lastActiveMs < 3000
        val moved = !lastLat.isNaN() && distance(lastLat, lastLon, lat, lon) > MOVE_ACTIVITY_M
        if (bikeActive || moved) lastActivity = now
        lastLat = lat; lastLon = lon
        if (lastActivity == 0L) lastActivity = now

        if (!enabled) { if (state != State.ACTIVE) disarm(); return }

        when (state) {
            State.ACTIVE ->
                if (now - lastActivity >= idleMinutes * 60_000L) { anchorLat = lat; anchorLon = lon; state = State.PARKED }
            State.PARKED -> {
                val d = distance(anchorLat, anchorLon, lat, lon)
                if (d > MOVE_START_M) {
                    if (movedSince == 0L) movedSince = now
                    if (now - movedSince >= START_SUSTAIN_MS) { state = State.COUNTDOWN; countdownStart = now; startFlash() }
                } else movedSince = 0L
            }
            State.COUNTDOWN -> {
                val d = distance(anchorLat, anchorLon, lat, lon)
                countdownNumber = (99 - Math.round(d).toInt()).coerceIn(0, 99)
                if (countdownNumber <= 0 || now - countdownStart >= COUNTDOWN_MAX_MS) trigger(context)
            }
            State.ALARM -> {}
        }
    }

    private fun trigger(context: Context) {
        state = State.ALARM
        alarmSince = System.currentTimeMillis()
        stopFlash()
        onAlarm?.invoke()
        AlertDispatcher.fireTheft(context, ownerName, theftMessage, link, contacts, ringSeconds, ownerAttempts)
    }

    // --- flash the countdown number on the bike display via the ESP (SPD n / SPD 0) ---
    private fun startFlash() {
        if (flashing) return
        flashing = true
        thread(name = "park-flash", isDaemon = true) {
            var on = true
            while (flashing) {
                val n = if (on) countdownNumber else 0
                sendEsp("SPD $n")
                on = !on
                try { Thread.sleep(FLASH_MS) } catch (_: InterruptedException) { break }
            }
            sendEsp("REAL")
        }
    }

    private fun stopFlash() { flashing = false }

    private fun sendEsp(cmd: String) {
        val ctx = appContext ?: return
        try { UsbSerialBridge.send(ctx, (cmd + "\n").toByteArray()) } catch (_: Exception) {}
    }

    @Synchronized
    fun json(now: Long): String {
        val o = JSONObject()
        o.put("enabled", enabled)
        o.put("state", state.name.lowercase())
        o.put("idleMinutes", idleMinutes)
        o.put("ringSeconds", ringSeconds)
        o.put("ownerAttempts", ownerAttempts)
        o.put("ownerName", ownerName)
        o.put("link", link)
        o.put("theftMessage", theftMessage)
        o.put("duressMessage", duressMessage)
        o.put("contacts", contacts)
        o.put("combo", JSONArray(combo))
        o.put("comboProgress", comboBuffer.size)
        if (state != State.ACTIVE && !lastLat.isNaN()) {
            o.put("anchorLat", anchorLat); o.put("anchorLon", anchorLon)
            o.put("distance", Math.round(distance(anchorLat, anchorLon, lastLat, lastLon)))
        }
        if (state == State.COUNTDOWN) o.put("countdown", countdownNumber)
        if (state == State.ACTIVE) {
            o.put("idleSeconds", (now - lastActivity) / 1000)
            o.put("idleTarget", idleMinutes * 60)
        }
        return o.toString()
    }

    private fun distance(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val r = 6371000.0
        val p1 = Math.toRadians(la1); val p2 = Math.toRadians(la2)
        val dp = Math.toRadians(la2 - la1); val dl = Math.toRadians(lo2 - lo1)
        val a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2)
        return r * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a))
    }
}
