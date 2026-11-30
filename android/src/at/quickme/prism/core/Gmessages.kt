// The phone's side of the Google Messages bridge (docs/gmessages-bridge.md
// has the contract), the part that needs no Android: the messages' JSON,
// phone numbers in E.164 and their hashes, the SIM key, the provider's
// message rows as `sms` events, and what Prism does on the bridge's
// `state`. Gmessages.kt (the app) feeds it from the telephony provider,
// SubscriptionManager and the relay; tests/GmessagesTest.kt checks it.

package at.quickme.prism.core

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

object GmNumbers {
    /**
     * Country calling codes for national numbers with the trunk prefix 0,
     * when Android's own formatter (libphonenumber, PhoneNumberUtils) gives
     * none: the owner's countries and their neighbours whose trunk prefix is
     * a single 0 that E.164 drops. Not Hungary (trunk prefix 06), Italy (the
     * 0 stays), Liechtenstein and Czechia (no trunk prefix): libphonenumber
     * handles those.
     */
    private val TRUNK_ZERO = mapOf(
        "at" to "43", "de" to "49", "ch" to "41", "si" to "386", "hr" to "385",
        "sk" to "421", "gb" to "44", "fr" to "33", "nl" to "31", "be" to "32",
    )

    /** `(0)` between the country code and the number (`+43 (0)664 …`): the trunk prefix, which E.164 drops. */
    private val TRUNK_IN_PARENS = Regex("""\(\s*0\s*\)""")

    private fun Char.ascii() = this in '0'..'9'

    /**
     * [raw] in E.164 (`+4366…`), or null if it can't be normalised (short
     * codes, alphanumeric senders). [iso] is the country of the SIM the
     * message went through ("at"); [national] is the platform's formatter for
     * a national number (number, ISO country upper-case) and is asked only
     * for numbers without + or 00.
     */
    fun e164(raw: String, iso: String?, national: ((String, String) -> String?)? = null): String? {
        var t = raw.trim()
        if (t.isEmpty()) return null
        // ASCII digits only: other scripts' digits aren't dialled as such.
        if (t.any { !(it.ascii() || it in " +-()./\u00a0") }) return null
        val international = t.startsWith("+") || t.filter { it.ascii() }.startsWith("00")
        if (international) t = t.replace(TRUNK_IN_PARENS, "")
        val plus = t.startsWith("+")
        val digits = t.filter { it.ascii() }
        if (international) {
            val d = if (plus) digits else digits.drop(2)
            return if (d.length in 8..15 && !d.startsWith("0")) "+$d" else null
        }
        // Short codes stay as they are.
        if (digits.length <= 6) return null
        val country = iso?.trim()?.lowercase()?.takeIf { it.length == 2 } ?: return null
        national?.let { f ->
            val v = try {
                f(digits, country.uppercase())
            } catch (e: RuntimeException) {
                null
            }
            if (v != null && v.startsWith("+") && v.drop(1).all { it.ascii() } && v.length in 9..16) return v
        }
        val cc = TRUNK_ZERO[country] ?: return null
        if (!digits.startsWith("0") || digits.startsWith("00")) return null
        val full = cc + digits.drop(1)
        return if (full.length in 8..15) "+$full" else null
    }

    /** What `h` hashes: the number in E.164, else as given, lower-cased, without spaces. */
    fun hashInput(raw: String, iso: String?, national: ((String, String) -> String?)? = null): String =
        e164(raw, iso, national) ?: raw.lowercase().filterNot { it.isWhitespace() }

    /** `h(number)`: the first 16 hex digits of SHA-256 over [hashInput]. */
    fun h(raw: String, iso: String?, national: ((String, String) -> String?)? = null): String =
        sha16(hashInput(raw, iso, national))

    fun sha16(s: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))).take(16)

    /** The SIM's `key`: HMAC-SHA-256 of the ICCID (trimmed, upper-case) with the phone's secret, 16 hex digits; null without an ICCID. */
    fun simKey(secret: ByteArray, iccid: String?): String? {
        val id = iccid?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return hex(mac.doFinal(id.toByteArray(Charsets.UTF_8))).take(16)
    }

    /** Whether [a] is one of [own] (the SIMs' numbers): the same E.164, or the same last nine digits. */
    fun isOwn(a: String, own: Collection<String>): Boolean {
        val x = a.filter { it.isDigit() }
        if (x.length < 7) return false
        return own.any { o ->
            val y = o.filter { it.isDigit() }
            y.length >= 7 && x.takeLast(minOf(9, x.length, y.length)) == y.takeLast(minOf(9, x.length, y.length))
        }
    }

    internal fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** One subscription in `sims`. */
data class GmSim(
    val sub: Int,
    val key: String?,
    val active: Boolean,
    val slot: Int?,
    val port: Int?,
    val number: String?,
    val carrier: String?,
    val name: String?,
    val carrierId: Int?,
    val color: String?,
) {
    fun json(): JsonObject = JsonObject(
        linkedMapOf(
            "sub" to JsonPrimitive(sub),
            "key" to str(key),
            "active" to JsonPrimitive(active),
            "slot" to num(if (active) slot else null),
            "port" to num(if (active) port else null),
            "number" to str(number),
            "carrier" to str(carrier),
            "name" to str(name),
            "carrier_id" to num(carrierId),
            "color" to str(color),
        ),
    )

    companion object {
        /** An icon tint (ARGB) as `#rrggbb`. */
        fun color(argb: Int): String = "#%06x".format(argb and 0xffffff)
    }
}

/** One `sms` event: a new row in the telephony provider. */
data class GmSms(
    val kind: String,
    val dir: String,
    val sub: Int,
    val key: String?,
    val at: Long,
    val addrs: List<String>,
    val status: String,
) {
    val pending: Boolean get() = status == GmProvider.PENDING
}

/** The telephony provider's rows (android.provider.Telephony) as `dir` and `status`. */
object GmProvider {
    const val COMPLETE = "complete"
    const val PENDING = "pending"
    const val FAILED = "failed"

    /** An SMS's `type`: (dir, status), or null for a draft (not a message). */
    fun sms(type: Int): Pair<String, String>? = when (type) {
        1 -> "in" to COMPLETE // inbox
        2 -> "out" to COMPLETE // sent
        4, 6 -> "out" to PENDING // outbox, queued
        5 -> "out" to FAILED
        else -> null // 3 draft, 0 all
    }

    /** An MMS's `msg_box` and `m_type`: (dir, status), or null for a draft. A notification not yet downloaded (m_type 130) is pending. */
    fun mms(box: Int, mType: Int): Pair<String, String>? = when (box) {
        1 -> "in" to if (mType == 130) PENDING else COMPLETE
        2 -> "out" to COMPLETE
        4 -> "out" to PENDING
        5 -> "out" to FAILED
        else -> null // 3 drafts
    }

    /** MMS address types (PduHeaders): from, to, cc, bcc. */
    const val FROM = 137
    const val TO = 151
    const val CC = 130
    const val BCC = 129

    /**
     * The other participants of an MMS from its `addr` rows (address,
     * type): the sender and the other recipients when it came in, the
     * recipients when it went out; never the SIMs' own numbers ([own]).
     */
    fun participants(addrs: List<Pair<String, Int>>, incoming: Boolean, own: Collection<String>): List<String> {
        val types = if (incoming) setOf(FROM, TO, CC) else setOf(TO, CC, BCC)
        return addrs.asSequence()
            .filter { it.second in types }
            .map { it.first.trim() }
            .filter { it.isNotEmpty() && it != "insert-address-token" && !GmNumbers.isOwn(it, own) }
            .distinct().toList()
    }
}

/**
 * Which provider rows become `sms` events: each new row once (its id above
 * the last seen of its kind), a pending one (an SMS in the outbox, an MMS
 * not yet downloaded) held for up to [holdMs] so it goes out with its final
 * status, or as pending after that. Rows of the past are never sent: the
 * first scan only notes where the provider is.
 */
class GmMessageWatch(var lastSms: Long, var lastMms: Long, private val holdMs: Long = 60_000) {
    /** Row: its kind ("sms", "mms"), id and event, null for a draft. */
    data class Row(val kind: String, val id: Long, val event: GmSms?)

    private val held = LinkedHashMap<Pair<String, Long>, Long>()

    fun last(kind: String): Long = if (kind == "sms") lastSms else lastMms

    /** The held rows of [kind], to look up again with the new ones. */
    fun heldIds(kind: String): List<Long> = held.keys.filter { it.first == kind }.map { it.second }

    /**
     * The rows of [kind] above [last] and the held ones that still exist,
     * read just now: the events to send, in order.
     */
    fun update(kind: String, rows: List<Row>, now: Long): List<GmSms> {
        val out = ArrayList<GmSms>()
        val present = rows.map { it.id }.toSet()
        held.keys.removeAll { it.first == kind && it.second !in present }
        for (row in rows.sortedBy { it.id }) {
            val key = kind to row.id
            val isNew = row.id > last(kind)
            if (isNew) {
                if (kind == "sms") lastSms = row.id else lastMms = row.id
            } else if (key !in held) {
                continue
            }
            val e = row.event
            if (e == null) {
                held.remove(key)
                continue
            }
            if (e.pending) {
                val since = held.getOrPut(key) { now }
                if (now - since < holdMs) continue
            }
            held.remove(key)
            out.add(e)
        }
        return out
    }

    /** When a held row is due to go out as pending, or null. */
    fun nextDue(): Long? = held.values.minOrNull()?.plus(holdMs)

    /**
     * The held rows as text, to keep with [lastSms] and [lastMms] across a
     * restart (`sms:13:1795000000000,mms:6:…`: kind, id, held since): a row
     * counted as seen but not yet sent would otherwise be lost.
     */
    fun heldState(): String = held.entries.joinToString(",") { "${it.key.first}:${it.key.second}:${it.value}" }

    /** Takes back what [heldState] gave; entries it can't read are skipped, [MAX_HELD] at most. */
    fun restoreHeld(state: String) {
        for (part in state.split(',')) {
            val f = part.split(':')
            if (f.size != 3 || (f[0] != "sms" && f[0] != "mms")) continue
            val id = f[1].toLongOrNull() ?: continue
            val since = f[2].toLongOrNull() ?: continue
            if (held.size >= MAX_HELD) break
            if (id <= last(f[0])) held[f[0] to id] = since
        }
    }

    companion object {
        /** Held rows kept across a restart: more can't be pending at once in practice. */
        const val MAX_HELD = 200
    }
}

/** The health of Google Messages as `health` reports it; null: unknown. */
data class GmHealth(
    val versionCode: Long?,
    val smsRole: Boolean?,
    val dozeExempt: Boolean?,
    val bucket: Int?,
    val runAnyInBackground: String?,
    val exempt: Boolean?,
    val running: Boolean?,
    val shell: Boolean,
    val network: String?,
) {
    fun fields(): Map<String, JsonElement> = linkedMapOf(
        "messages" to JsonObject(
            linkedMapOf(
                "version_code" to num(versionCode),
                "sms_role" to bool(smsRole),
                "doze_exempt" to bool(dozeExempt),
                "bucket" to num(bucket),
                "run_any_in_background" to str(runAnyInBackground),
                "exempt" to bool(exempt),
                "running" to bool(running),
            ),
        ),
        "shell" to JsonPrimitive(shell),
        "network" to str(network),
    )

    companion object {
        /**
         * An app op's mode from `cmd appops get <pkg> <op>`: "allow",
         * "ignore", "deny", "default", "foreground"; the default mode when
         * the app has none of its own; null if it can't be read.
         */
        fun appopsMode(output: String, op: String): String? {
            // The package's own line, else the uid's ("Uid mode: OP: mode"), else the default.
            val own = Regex("""(?m)^\s*${Regex.escape(op)}:\s*([a-z_]+)""").find(output)?.groupValues?.get(1)
            if (own != null) return own
            val uid = Regex("""(?m)^\s*Uid mode:\s*${Regex.escape(op)}:\s*([a-z_]+)""").find(output)?.groupValues?.get(1)
            if (uid != null) return uid
            return Regex("""(?m)^\s*Default mode:\s*([a-z_]+)""").find(output)?.groupValues?.get(1)
        }

        /** `am get-standby-bucket <pkg>`'s number (5 exempted, 10 active, … 45 restricted), or null. */
        fun bucket(output: String): Int? = output.trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull()
    }
}

/** The messages on the relay: `prism-gmessages` out, `gmessages-phone` in. */
object GmMessages {
    const val OUT_TOPIC = "prism-gmessages"
    const val IN_TOPIC = "gmessages-phone"

    /** A message for `prism-gmessages`: the envelope, then [fields]. */
    fun envelope(phone: String, type: String, time: Long, fields: Map<String, JsonElement>): String =
        JsonObject(
            linkedMapOf<String, JsonElement>(
                "v" to JsonPrimitive(1),
                "phone" to JsonPrimitive(phone),
                "type" to JsonPrimitive(type),
                "time" to JsonPrimitive(time),
            ) + fields,
        ).toString()

    fun simsFields(defaultSmsSub: Int?, sims: List<GmSim>): Map<String, JsonElement> = linkedMapOf(
        "default_sms_sub" to num(defaultSmsSub),
        "sims" to JsonArray(sims.sortedBy { it.sub }.map { it.json() }),
    )

    fun smsFields(e: GmSms): Map<String, JsonElement> = linkedMapOf(
        "kind" to JsonPrimitive(e.kind),
        "dir" to JsonPrimitive(e.dir),
        "sub" to JsonPrimitive(e.sub),
        "key" to str(e.key),
        "at" to JsonPrimitive(e.at),
        "addrs" to JsonArray(e.addrs.map { JsonPrimitive(it) }),
        "status" to JsonPrimitive(e.status),
    )

    fun pongFields(id: String): Map<String, JsonElement> = linkedMapOf("id" to JsonPrimitive(id))

    /** One message from the bridge on `gmessages-phone`. */
    data class Incoming(val type: String, val time: Long, val state: String, val detail: String, val id: String)

    /** [text] if it is a version 1 message for [phone], else null. */
    fun parse(text: String, phone: String): Incoming? {
        val o = try {
            Json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            return null
        }
        fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull ?: ""
        if ((o["v"] as? JsonPrimitive)?.intOrNull != 1) return null
        if (s("phone") != phone) return null
        val type = s("type").ifEmpty { return null }
        return Incoming(type, (o["time"] as? JsonPrimitive)?.longOrNull ?: 0L, s("state"), s("detail"), s("id"))
    }
}

/**
 * What Prism does on the bridge's `state` (docs/gmessages-bridge.md): one
 * notification for the bridge, replaced by each state's; the error's only
 * once it has lasted [errorAfter] seconds. Times are Unix seconds. [state],
 * [since], [detail] and [shown] (the error's notification went out) are kept
 * across restarts by the app, which calls [check] after restoring them.
 */
class GmBridgeState(
    var state: String = "",
    var since: Long = 0,
    var detail: String = "",
    var shown: Boolean = false,
    private val errorAfter: Long = 15 * 60,
) {
    enum class Notice { UNPAIRED, OTHER_BROWSER, ERROR }

    /**
     * [notice] to show (null: none); [clear] the shown one; [revive]: re-apply
     * the exemptions, wake Messages and send `health`; check again at
     * [checkAt] (Unix seconds) for an error that may last long enough.
     */
    data class Reaction(
        val notice: Notice? = null,
        val clear: Boolean = false,
        val revive: Boolean = false,
        val checkAt: Long? = null,
    )

    /**
     * A `state` message sent at [time] arrived at [now]; one of the past
     * (catch-up) changes the notification but doesn't revive. Null for a
     * state Prism doesn't know: nothing changes, not even a pending check.
     */
    fun on(state: String, detail: String, time: Long, now: Long): Reaction? {
        val at = if (time > 0) time else now
        val fresh = now - at < 10 * 60
        when (state) {
            "connected", "phone-not-responding", "unpaired", "other-browser", "error" -> {}
            else -> return null // a newer bridge's: nothing to do
        }
        if (state != this.state) {
            since = at
            shown = false
        }
        this.state = state
        this.detail = detail
        return when (state) {
            "connected" -> Reaction(clear = true)
            "phone-not-responding" -> Reaction(clear = true, revive = fresh)
            "unpaired" -> Reaction(notice = Notice.UNPAIRED)
            "other-browser" -> Reaction(notice = Notice.OTHER_BROWSER)
            else -> errorReaction(now)
        }
    }

    /**
     * The check [Reaction.checkAt] asked for, and the one after a restart:
     * the error's notification once it is due, unless it went out already.
     */
    fun check(now: Long): Reaction = when {
        state != "error" || shown -> Reaction()
        else -> errorReaction(now)
    }

    private fun errorReaction(now: Long): Reaction =
        if (now - since >= errorAfter) {
            shown = true
            Reaction(notice = Notice.ERROR)
        } else {
            Reaction(checkAt = since + errorAfter)
        }
}

/**
 * When Prism tries `prism-gmessages` again after the relay didn't take a
 * message: a minute for a relay it can't reach or that fails; for a lasting
 * 401/403 (a missing ACL entry, a wrong token) twice as long each time, up
 * to an hour, so a misconfiguration doesn't cost a request a minute.
 */
class GmRetry(private val baseMs: Long = 60_000, private val maxMs: Long = 3600_000) {
    private var refused = 0

    /** The relay answered [code] (-1: not reached); the wait before the next try, or null after a success. */
    fun after(code: Int): Long? = when {
        code / 100 == 2 -> {
            refused = 0
            null
        }
        code == 401 || code == 403 -> {
            refused++
            minOf(maxMs, baseMs shl minOf(refused - 1, 20))
        }
        else -> baseMs
    }
}

/** At most one in [everyS] seconds: the fresh `health` a `ping` asks for. */
class GmRateLimit(private val everyS: Long) {
    private var last = Long.MIN_VALUE / 2

    /** Whether it may happen at [now] (seconds); if so, it counts as happened. */
    fun take(now: Long): Boolean {
        if (now - last < everyS) return false
        last = now
        return true
    }
}

private fun str(s: String?): JsonElement = if (s == null) JsonNull else JsonPrimitive(s)
private fun num(n: Number?): JsonElement = if (n == null) JsonNull else JsonPrimitive(n)
private fun bool(b: Boolean?): JsonElement = if (b == null) JsonNull else JsonPrimitive(b)
