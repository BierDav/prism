package at.quickme.prism.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.provider.CallLog.Calls
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.PhoneNumbers
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.assistant.core.formatDuration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Looks up specific calls in Android's log on demand. */
internal fun callHistoryTool(c: Context, contacts: Contacts): AssistantTool = object : AssistantTool(
    Tools.CALL_HISTORY,
    "Read the phone's recent cellular calls with one person, newest first. For when the owner last called them, use direction outgoing and limit 1. This only reads history.",
    required = listOf(stringParam("contact", "A Google contact's name, nickname, ID, or a phone number")),
    optional = listOf(
        stringParam("direction", "outgoing, incoming (answered), missed, or all (default)"),
        intParam("limit", "Number of matching calls, default 5, at most 20"),
    ),
) {
    override suspend fun run(args: Args): ToolOutput = withContext(Dispatchers.IO) {
        val direction = args.optChoice("direction", listOf("all", "outgoing", "incoming", "missed")) ?: "all"
        val limit = (args.optInt("limit") ?: 5).coerceIn(1, 20)
        val query = args.string("contact").trim()
        val type = when (direction) {
            "outgoing" -> Calls.OUTGOING_TYPE
            "incoming" -> Calls.INCOMING_TYPE
            "missed" -> Calls.MISSED_TYPE
            else -> null
        }
        try {
            Grants.require(c, Manifest.permission.READ_CALL_LOG)
        } catch (_: IllegalStateException) {
            throw IllegalStateException("Android hasn't allowed Prism to read call history. Allow Call logs in Prism's Android app permissions.")
        }
        val (name, numbers) = contacts.callHistoryTarget(query)
        val rows = readCalls(c, numbers, type, limit)
        if (rows.isEmpty()) return@withContext ToolOutput("No ${direction.takeUnless { it == "all" }?.plus(" ").orEmpty()}calls with $name in this phone's call log.")
        val zone = ZoneId.systemDefault()
        return@withContext ToolOutput("Phone call log for $name (newest first, $zone):\n" + rows.joinToString("\n") { call ->
            val time = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(call.at).atZone(zone))
            "$time · ${call.label} · ${formatDuration(call.duration)}"
        })
    }
}

private data class LoggedCall(val at: Long, val duration: Int, val type: Int) {
    val label: String get() = when (type) {
        Calls.OUTGOING_TYPE -> if (duration == 0) "Outgoing attempt" else "Outgoing"
        Calls.INCOMING_TYPE -> "Incoming"
        Calls.MISSED_TYPE -> "Missed"
        Calls.REJECTED_TYPE -> "Declined"
        Calls.BLOCKED_TYPE -> "Blocked"
        Calls.VOICEMAIL_TYPE -> "Voicemail"
        Calls.ANSWERED_EXTERNALLY_TYPE -> "Answered on another device"
        else -> "Call"
    }
}

@SuppressLint("MissingPermission")
private fun readCalls(c: Context, numbers: List<String>, type: Int?, limit: Int): List<LoggedCall> {
    val country = c.getSystemService(TelephonyManager::class.java)?.simCountryIso.orEmpty()
        .ifBlank { Locale.getDefault().country }.uppercase(Locale.ROOT)
    val cursor = c.contentResolver.query(
        Calls.CONTENT_URI,
        arrayOf(Calls.NUMBER, Calls.DATE, Calls.DURATION, Calls.TYPE),
        type?.let { "${Calls.TYPE} = ?" },
        type?.let { arrayOf(it.toString()) },
        "${Calls.DATE} DESC, ${Calls._ID} DESC",
    ) ?: throw IllegalStateException("Android couldn't read this phone's call log.")
    return cursor.use {
        buildList {
            while (size < limit && cursor.moveToNext()) {
                val caller = cursor.getString(0)?.let(PhoneNumbers::normalize) ?: continue
                if (numbers.any { it == caller || country.isNotEmpty() && PhoneNumberUtils.areSamePhoneNumber(caller, it, country) }) {
                    add(LoggedCall(cursor.getLong(1), cursor.getInt(2), cursor.getInt(3)))
                }
            }
        }
    }
}
