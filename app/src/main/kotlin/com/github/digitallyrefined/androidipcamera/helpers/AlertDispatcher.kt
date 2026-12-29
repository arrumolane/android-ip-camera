package com.github.digitallyrefined.androidipcamera.helpers

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import kotlin.concurrent.thread

/**
 * Sends the theft/duress alerts: an SMS with a link to each contact, then rings them in order
 * (the owner first, several times, then the rest). An Android app cannot play a recorded
 * message into a cellular call, so the calls just ring — the detail is in the SMS.
 */
internal object AlertDispatcher {
    @Volatile private var running = false

    private data class Contact(val name: String, val number: String, val duress: Boolean)

    private fun parse(contacts: JSONArray): List<Contact> {
        val out = ArrayList<Contact>()
        for (i in 0 until contacts.length()) {
            val c = contacts.optJSONObject(i) ?: continue
            val number = c.optString("number", "").trim()
            if (number.isNotEmpty()) out.add(Contact(c.optString("name", ""), number, c.optBoolean("duress", false)))
        }
        return out
    }

    private fun message(ownerName: String, body: String, link: String): String {
        val who = ownerName.ifBlank { "The owner" }
        val base = who + body
        return if (link.isBlank()) base else "$base $link"
    }

    fun fireTheft(
        context: Context, ownerName: String, body: String, link: String,
        contacts: JSONArray, ringSeconds: Int, ownerAttempts: Int
    ) {
        val list = parse(contacts)
        if (list.isEmpty()) return
        val ctx = context.applicationContext
        sendSms(ctx, list.map { it.number }, message(ownerName, body, link))
        startCalls(ctx, list, ringSeconds, ownerAttempts)
    }

    /** Panic button: message the duress sub-list only (people likely to be away from the owner). */
    fun fireDuress(context: Context, ownerName: String, body: String, link: String, contacts: JSONArray) {
        val sub = parse(contacts).filter { it.duress }.ifEmpty { parse(contacts) }
        if (sub.isEmpty()) return
        sendSms(context.applicationContext, sub.map { it.number }, message(ownerName, body, link))
    }

    fun stop() { running = false }

    private fun sendSms(context: Context, numbers: List<String>, msg: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) return
        try {
            @Suppress("DEPRECATION")
            val sms = if (Build.VERSION.SDK_INT >= 31) context.getSystemService(SmsManager::class.java)
            else SmsManager.getDefault()
            for (n in numbers) {
                try {
                    val parts = sms.divideMessage(msg)
                    sms.sendMultipartTextMessage(n, null, parts, null, null)
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    private fun startCalls(context: Context, list: List<Contact>, ringSeconds: Int, ownerAttempts: Int) {
        if (running) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return
        running = true
        thread(name = "park-caller", isDaemon = true) {
            try {
                list.forEachIndexed { index, c ->
                    val attempts = if (index == 0) ownerAttempts else 1
                    repeat(attempts) {
                        if (!running) return@thread
                        placeCall(context, c.number)
                        var waited = 0
                        while (running && waited < ringSeconds) { Thread.sleep(1000); waited++ }
                        endCall(context)
                        Thread.sleep(1500)
                    }
                }
            } catch (_: Exception) {} finally { running = false }
        }
    }

    private fun placeCall(context: Context, number: String) {
        try {
            val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(number)))
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    private fun endCall(context: Context) {
        try {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED) return
            val tm = context.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
            @Suppress("DEPRECATION")
            tm.endCall()
        } catch (_: Exception) {}
    }
}
