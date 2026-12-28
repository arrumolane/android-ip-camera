package com.github.digitallyrefined.androidipcamera.activities

import android.graphics.Color
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.github.digitallyrefined.androidipcamera.helpers.UsbSerialBridge
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Walks the rider through a fixed list of actions and records, on one clock, when each was
 * asked for and every serial line received, so the two can be matched afterwards.
 */
class BikeTestActivity : AppCompatActivity() {
    private class Step(val text: String, val seconds: Int)

    private val steps = listOf(
        Step("Bike ON. Touch nothing", 10),
        Step("Set speed mode 1", 8),
        Step("Throttle: accelerate to 10 km/h and hold", 8),
        Step("Throttle: accelerate to 12 km/h and hold", 8),
        Step("Release the throttle", 8),
        Step("Set speed mode 2", 8),
        Step("Throttle: accelerate to 15 km/h and hold", 8),
        Step("Release the throttle", 8),
        Step("Set speed mode 3", 8),
        Step("Throttle: accelerate to 10 km/h and hold", 8),
        Step("Throttle: accelerate to 20 km/h and hold", 8),
        Step("Throttle: accelerate to 30 km/h and hold", 8),
        Step("Release the throttle and let the wheel slow down", 12),
        Step("Accelerate to 20 km/h, then release and press the RIGHT brake", 12),
        Step("Release the right brake", 5),
        Step("Accelerate to 20 km/h, then release and press the LEFT brake", 12),
        Step("Release the left brake", 5),
        Step("Hold the RIGHT brake for 3 seconds, then release", 8),
        Step("Hold the LEFT brake for 3 seconds, then release", 8),
        Step("Hold BOTH brakes for 3 seconds, then release", 8),
        Step("Pedal slowly forward. Do not touch the throttle", 10),
        Step("Pedal fast forward", 10),
        Step("Pedal backwards", 8),
        Step("Stop pedalling", 8),
        Step("Turn the headlight ON", 6),
        Step("Turn the headlight OFF", 6),
        Step("Press the horn once, short", 6),
        Step("Hold the horn for 2 seconds", 6),
        Step("Left turn signal ON", 8),
        Step("Left turn signal OFF", 6),
        Step("Right turn signal ON", 8),
        Step("Right turn signal OFF", 6),
        Step("Press the OFF button on the remote control", 12),
        Step("Hold the NFC tag to the reader to turn the bike on", 15),
        Step("Turn the bike OFF the usual way", 12),
        Step("Turn the bike ON the usual way", 15),
        Step("Touch nothing", 10)
    )

    private val handler = Handler(Looper.getMainLooper())
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 100) }
    private var tts: TextToSpeech? = null
    private val fileLock = Any()
    private var out: PrintWriter? = null
    private var startMs = 0L
    private var index = 0
    private var left = 0
    private var preparing = true
    private var running = false
    private var ch1 = 0
    private var ch2 = 0
    private var lastLine = ""

    private lateinit var progress: TextView
    private lateinit var instruction: TextView
    private lateinit var count: TextView
    private lateinit var serial: TextView
    private lateinit var startButton: Button

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            if (left > 0) {
                count.text = left.toString()
                left--
            } else if (preparing) {
                preparing = false
                left = steps[index].seconds
                log("GO", steps[index].text)
                tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 300)
                instruction.setTextColor(Color.GREEN)
            } else {
                log("END", steps[index].text)
                index++
                if (index >= steps.size) {
                    finishRun("Test finished")
                    return
                }
                showStep()
            }
            handler.postDelayed(this, 1000)
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            // Off the main thread: opening the USB device can block.
            Thread { UsbSerialBridge.ensureConnected(applicationContext) }.start()
            val usb = UsbSerialBridge.stateJson(applicationContext, Long.MAX_VALUE)
            val link = if (usb.optBoolean("connected")) "ESP connected" else "ESP NOT connected"
            serial.text = "$link\nCH1 lines: $ch1   CH2 lines: $ch2\n$lastLine"
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tts = TextToSpeech(this) { status -> if (status == TextToSpeech.SUCCESS) tts?.language = Locale.US }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.BLACK)
            setPadding(32, 32, 32, 32)
        }
        fun text(size: Float) = TextView(this).apply {
            textSize = size
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            textSize = 20f
            setOnClickListener { action() }
        }
        progress = text(18f)
        instruction = text(34f).apply { text = "Lift the rear wheel off the ground, then press Start" }
        count = text(72f)
        serial = text(14f)
        startButton = button("Start") { confirmStart() }
        root.addView(progress)
        root.addView(instruction, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(count)
        root.addView(startButton, LinearLayout.LayoutParams(-1, -2))
        root.addView(button("Repeat this step") { if (running) { log("REPEAT", steps[index].text); restartStep() } }, LinearLayout.LayoutParams(-1, -2))
        root.addView(button("Skip this step") { skip() }, LinearLayout.LayoutParams(-1, -2))
        root.addView(button("Stop") { if (running) finishRun("Stopped") }, LinearLayout.LayoutParams(-1, -2))
        root.addView(serial)
        setContentView(root)

        UsbSerialBridge.lineListener = { time, line ->
            log("RX", line, time)
            runOnUiThread {
                if (line.contains(" CH1:")) ch1++
                if (line.contains(" CH2:")) ch2++
                lastLine = line
            }
        }
        handler.post(poll)
    }

    private fun confirmStart() {
        if (running) return
        AlertDialog.Builder(this)
            .setTitle("Is the rear wheel off the ground?")
            .setMessage("Do this test on a stand, not while riding.")
            .setPositiveButton("Yes, start") { _, _ -> start() }
            .setNegativeButton("Not yet", null)
            .show()
    }

    private fun start() {
        val dir = File(getExternalFilesDir(null), "biketest").apply { mkdirs() }
        val name = "biketest_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".tsv"
        synchronized(fileLock) {
            startMs = System.currentTimeMillis()
            out = PrintWriter(File(dir, name)).apply { println("ms\ttype\ttext") }
        }
        log("START", Date().toString())
        index = 0
        ch1 = 0
        ch2 = 0
        running = true
        startButton.isEnabled = false
        restartStep()
    }

    private fun restartStep() {
        handler.removeCallbacks(tick)
        showStep()
        handler.post(tick)
    }

    private fun showStep() {
        val step = steps[index]
        preparing = true
        left = 5
        progress.text = "Step ${index + 1} of ${steps.size}: get ready, act on the beep"
        instruction.text = step.text
        instruction.setTextColor(Color.YELLOW)
        log("ASK", step.text)
        tts?.speak(step.text, TextToSpeech.QUEUE_FLUSH, null, "step")
    }

    private fun skip() {
        if (!running) return
        log("SKIP", steps[index].text)
        index++
        if (index >= steps.size) finishRun("Test finished") else restartStep()
    }

    private fun finishRun(message: String) {
        running = false
        handler.removeCallbacks(tick)
        log("STOP", message)
        synchronized(fileLock) {
            out?.close()
            out = null
        }
        startButton.isEnabled = true
        instruction.text = "$message. File saved."
        instruction.setTextColor(Color.WHITE)
        count.text = ""
        tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "end")
    }

    private fun log(type: String, text: String, time: Long = System.currentTimeMillis()) {
        synchronized(fileLock) {
            out?.println("${time - startMs}\t$type\t$text")
            out?.flush()
        }
    }

    override fun onDestroy() {
        if (running) finishRun("Closed")
        UsbSerialBridge.lineListener = null
        handler.removeCallbacksAndMessages(null)
        tts?.shutdown()
        super.onDestroy()
    }
}
