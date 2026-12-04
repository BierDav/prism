// Email tools for the Prism assistant, backed by the Rocky-synced MailAccount
// settings (Phone tab -> Mail). Sends via BierDav/Kotlinmailer (SMTP & JMAP)
// and reads IMAP inboxes directly over TLS/STARTTLS. Accounts with auth
// "quickme" (Gmail, Microsoft) sign in with XOAUTH2 and a token QuickMe's
// Account API gives right before (docs/quickme.md), not a password.

package at.quickme.prism.assistant

import android.content.Context
import at.quickme.kotlinmailer.email.emailBuilder
import at.quickme.kotlinmailer.jmap.jmapMailer
import at.quickme.kotlinmailer.smtp.SmtpSecurity
import at.quickme.kotlinmailer.smtp.smtpMailer
import at.quickme.prism.PrismApi
import at.quickme.prism.QuickMe
import at.quickme.prism.assistant.core.Args
import at.quickme.prism.assistant.core.ToolArgumentException
import at.quickme.prism.assistant.core.Tools
import at.quickme.prism.core.Xoauth2
import at.quickme.prism.shared.MailAccount
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** The owner's mail accounts that are on (Rocky's mail settings). */
internal suspend fun enabledMailAccounts(app: Context): List<MailAccount> {
    if (!PrismApi.enrolled(app)) {
        throw IllegalStateException("Prism isn't connected to Rocky yet, so mail accounts aren't available.")
    }
    return PrismApi.call(app) { mailSettings() }.accounts.filter { it.enabled }
}

/** The account [query] names (ID, label or address), or the only one. */
internal suspend fun pickMailAccount(app: Context, query: String?): MailAccount {
    val accounts = enabledMailAccounts(app)
    if (accounts.isEmpty()) {
        throw IllegalStateException("No mail accounts are configured. Add one in Prism -> Phone -> Mail.")
    }
    val q = query?.trim().orEmpty()
    if (q.isEmpty()) {
        return accounts.singleOrNull()
            ?: throw ToolArgumentException(
                "Multiple mail accounts are configured: ${accounts.joinToString(", ") { "${it.displayName} (${it.email})" }}. Which one?"
            )
    }
    val exact = accounts.filter {
        it.id.equals(q, true) || it.label.equals(q, true) || it.email.equals(q, true)
    }
    val found = exact.ifEmpty {
        accounts.filter { it.label.contains(q, true) || it.email.contains(q, true) }
    }
    return when {
        found.isEmpty() -> throw ToolArgumentException("No mail account matches \"$q\". Configured: ${accounts.joinToString(", ") { "${it.displayName} (${it.email})" }}.")
        found.size > 1 -> throw ToolArgumentException("Several mail accounts match \"$q\": ${found.joinToString(", ") { "${it.displayName} (${it.email})" }}. Which one?")
        else -> found.single()
    }
}

/** How an account signs in to IMAP: its password, or XOAUTH2 with a token from QuickMe. */
internal sealed class MailLogin(val user: String) {
    class Password(user: String, val password: String) : MailLogin(user)
    class XOAuth2(user: String, val token: String) : MailLogin(user)

    override fun toString(): String = "${javaClass.simpleName}($user)"
}

/** The account's sign-in now: for a QuickMe account, a fresh token from the Account API. */
internal suspend fun mailLogin(app: Context, account: MailAccount): MailLogin {
    val user = account.username.ifBlank { account.email }
    return if (account.usesQuickMe) MailLogin.XOAuth2(user, quickMeMailToken(app, account)) else MailLogin.Password(user, account.password)
}

/** The access token of the provider account a QuickMe mail account is linked as. */
internal suspend fun quickMeMailToken(app: Context, account: MailAccount): String {
    val target = account.quickmeTarget.ifBlank {
        throw IllegalStateException("${account.displayName} signs in via QuickMe but doesn't say which linked account (quickmeTarget).")
    }
    return QuickMe.providerToken(app, target)
}

internal fun mailTools(app: Context): List<AssistantTool> {
    suspend fun enabledAccounts() = enabledMailAccounts(app)
    suspend fun pickAccount(query: String?) = pickMailAccount(app, query)

    return listOf(
        object : AssistantTool(
            Tools.MAIL_ACCOUNTS,
            "List the owner's configured email accounts (synced via Rocky).",
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val accounts = enabledAccounts()
                if (accounts.isEmpty()) return ToolOutput("No mail accounts are configured yet (Prism -> Phone -> Mail).")
                return ToolOutput(
                    accounts.joinToString("\n") { "${it.displayName} <${it.email}> (${it.protocol})" },
                )
            }
        },
        object : AssistantTool(
            Tools.MAIL_LIST,
            "List recent emails in an IMAP inbox, newest first. Optional `query` filters by subject/sender/text.",
            optional = listOf(
                stringParam("account", "Account label or email address (optional if only one is configured)"),
                stringParam("query", "Optional search text (matches subject, sender, or body)"),
                stringParam("from", "Optional sender filter (SDK-compatible alias for query)"),
                stringParam("subject", "Optional subject filter (SDK-compatible alias for query)"),
                stringParam("text", "Optional body text filter (SDK-compatible alias for query)"),
                intParam("limit", "How many emails to list (default 10, max 25)"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val account = pickAccount(args.optString("account"))
                if (account.protocol != MailAccount.PROTOCOL_IMAP_SMTP || account.imapHost.isBlank()) {
                    throw ToolArgumentException("${account.displayName} doesn't have an IMAP server configured for reading.")
                }
                val limit = (args.optInt("limit") ?: 10).coerceIn(1, 25)
                val query = args.optString("query")?.trim()?.ifEmpty { null }
                val from = args.optString("from")?.trim()?.ifEmpty { null }
                val subject = args.optString("subject")?.trim()?.ifEmpty { null }
                val text = args.optString("text")?.trim()?.ifEmpty { null }
                val login = mailLogin(app, account)
                val items = withContext(Dispatchers.IO) {
                    ImapReader.list(account, login, query, from, subject, text, limit)
                }
                if (items.isEmpty()) return ToolOutput("No matching emails in ${account.displayName}.")
                return ToolOutput(
                    "${account.displayName} (${account.email}), newest first:\n" + items.joinToString("\n") {
                        "UID ${it.uid} | ${it.date} | From: ${it.from} | Subject: ${it.subject}"
                    },
                )
            }
        },
        object : AssistantTool(
            Tools.MAIL_READ,
            "Read the full text of an email by its UID (from mail_list).",
            required = listOf(intParam("uid", "The email UID from mail_list")),
            optional = listOf(stringParam("account", "Account label or email address (optional if only one is configured)")),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val account = pickAccount(args.optString("account"))
                if (account.protocol != MailAccount.PROTOCOL_IMAP_SMTP || account.imapHost.isBlank()) {
                    throw ToolArgumentException("${account.displayName} doesn't have an IMAP server configured for reading.")
                }
                val uid = args.int("uid")
                val login = mailLogin(app, account)
                val body = withContext(Dispatchers.IO) { ImapReader.read(account, login, uid) }
                return ToolOutput(body.take(8000))
            }
        },
        object : AssistantTool(
            Tools.MAIL_SEND,
            "Send an email right away using the owner's configured mail account (via Kotlinmailer SMTP or JMAP).",
            required = listOf(
                stringParam("to", "Recipient email address"),
                stringParam("subject", "Email subject"),
            ),
            optional = listOf(
                stringParam("body", "Plain-text email body (alias: text)"),
                stringParam("text", "Plain-text email body (SDK-compatible alias for body)"),
                stringParam("account", "Account label or email address to send from (optional if only one is configured)"),
            ),
        ) {
            override suspend fun run(args: Args): ToolOutput {
                val account = pickAccount(args.optString("account"))
                val to = args.string("to")
                val subject = args.string("subject")
                val body = args.optString("body")?.takeIf { it.isNotBlank() }
                    ?: args.optString("text")?.takeIf { it.isNotBlank() }
                    ?: throw ToolArgumentException("mail.send requires `body` or `text`.")
                sendMail(app, account, to, subject, body)
                return ToolOutput("Sent email from ${account.email} to $to (Subject: $subject).")
            }
        },
    )
}

private suspend fun sendMail(app: Context, account: MailAccount, to: String, subject: String, body: String) {
    val email = emailBuilder {
        from(account.email)
        to(to)
        this.subject = subject
        text = body
    }
    if (account.protocol == MailAccount.PROTOCOL_JMAP) {
        if (account.jmapUrl.isBlank()) throw ToolArgumentException("${account.displayName} has no JMAP URL configured.")
        val http = HttpClient(OkHttp)
        val mailer = jmapMailer(account.jmapUrl) {
            httpClient = http
            if (account.password.isNotBlank()) {
                bearer(account.password)
            }
        }
        try {
            mailer.send(email)
        } finally {
            mailer.close()
            http.close()
        }
    } else {
        if (account.smtpHost.isBlank()) throw ToolArgumentException("${account.displayName} has no SMTP host configured.")
        val user = account.username.ifBlank { account.email }
        val mailer = smtpMailer(account.smtpHost) {
            port = account.smtpPort
            security = when (account.smtpTls) {
                MailAccount.TLS_IMPLICIT -> SmtpSecurity.TLS
                MailAccount.TLS_NONE -> SmtpSecurity.NONE
                else -> SmtpSecurity.STARTTLS
            }
            if (account.usesQuickMe) {
                // XOAUTH2 with the linked account's token, asked for when the mailer signs in.
                oauth2(user) { quickMeMailToken(app, account) }
            } else if (user.isNotBlank() && account.password.isNotBlank()) {
                credentials(user, account.password)
            }
        }
        try {
            mailer.send(email)
        } finally {
            mailer.close()
        }
    }
}

internal data class ImapSummary(val uid: Int, val from: String, val subject: String, val date: String)

/** Minimal IMAP4rev1 reader over implicit TLS or STARTTLS for INBOX listing and reading. */
internal object ImapReader {
    private const val TIMEOUT_MS = 15_000

    internal fun buildSearchCommand(
        query: String? = null,
        from: String? = null,
        subject: String? = null,
        text: String? = null,
    ): String {
        val clauses = mutableListOf<String>()
        from?.trim()?.takeIf { it.isNotEmpty() }?.let { clauses += "FROM ${quote(it)}" }
        subject?.trim()?.takeIf { it.isNotEmpty() }?.let { clauses += "SUBJECT ${quote(it)}" }
        text?.trim()?.takeIf { it.isNotEmpty() }?.let { clauses += "TEXT ${quote(it)}" }
        query?.trim()?.takeIf { it.isNotEmpty() }?.let {
            val q = quote(it)
            clauses += "OR OR SUBJECT $q FROM $q TEXT $q"
        }
        return if (clauses.isEmpty()) "UID SEARCH ALL" else "UID SEARCH ${clauses.joinToString(" ")}"
    }

    fun list(
        account: MailAccount,
        login: MailLogin,
        query: String?,
        from: String? = null,
        subject: String? = null,
        text: String? = null,
        limit: Int,
    ): List<ImapSummary> = connect(account, login) { conn ->
        conn.cmd("SELECT INBOX")
        val searchCmd = buildSearchCommand(query = query, from = from, subject = subject, text = text)
        val searchLines = conn.cmd(searchCmd)
        val uids = searchLines
            .filter { it.startsWith("* SEARCH") }
            .flatMap { it.removePrefix("* SEARCH").trim().split(Regex("\\s+")) }
            .mapNotNull { it.toIntOrNull() }
            .sortedDescending()
            .take(limit)
        if (uids.isEmpty()) return@connect emptyList()

        uids.map { uid ->
            val lines = conn.cmd("UID FETCH $uid (BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE)])")
            var from = ""
            var subject = ""
            var date = ""
            for (line in lines) {
                when {
                    line.startsWith("From:", true) -> from = line.substringAfter(':').trim()
                    line.startsWith("Subject:", true) -> subject = line.substringAfter(':').trim()
                    line.startsWith("Date:", true) -> date = line.substringAfter(':').trim()
                }
            }
            ImapSummary(uid, from.ifEmpty { "(unknown)" }, subject.ifEmpty { "(no subject)" }, date)
        }
    }

    fun read(account: MailAccount, login: MailLogin, uid: Int): String = connect(account, login) { conn ->
        conn.cmd("SELECT INBOX")
        val lines = conn.cmd("UID FETCH $uid (BODY.PEEK[HEADER.FIELDS (FROM TO SUBJECT DATE)] BODY.PEEK[TEXT])")
        lines
            .filterNot { it.startsWith("* $uid FETCH") || it.startsWith("* ") && "FETCH" in it || it == ")" }
            .joinToString("\n")
            .trim()
            .ifEmpty { "(empty message)" }
    }

    /** INBOX's UIDVALIDITY and UIDNEXT now: a wait for mail (Waiter) takes only what comes after. */
    fun mark(account: MailAccount, login: MailLogin): Pair<Long, Long> = connect(account, login) { conn ->
        val lines = conn.cmd("STATUS INBOX (UIDVALIDITY UIDNEXT)")
        val status = lines.firstOrNull { it.startsWith("* STATUS", true) }.orEmpty()
        fun num(key: String) = Regex("$key\\s+(\\d+)", RegexOption.IGNORE_CASE).find(status)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        num("UIDVALIDITY") to num("UIDNEXT")
    }

    /**
     * Mail in INBOX from UID [from] on, from a sender and with a subject
     * containing [sender] and [subject] (empty: any), oldest first, and
     * INBOX's UIDVALIDITY now.
     */
    fun since(account: MailAccount, login: MailLogin, from: Long, sender: String, subject: String): Pair<Long, List<Long>> = connect(account, login) { conn ->
        val select = conn.cmd("SELECT INBOX")
        val validity = select.firstNotNullOfOrNull { Regex("UIDVALIDITY\\s+(\\d+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
        val criteria = buildString {
            append("UID ").append(from.coerceAtLeast(1)).append(":*")
            if (sender.isNotBlank()) append(" FROM ").append(quote(sender.trim()))
            if (subject.isNotBlank()) append(" SUBJECT ").append(quote(subject.trim()))
        }
        val uids = conn.cmd("UID SEARCH $criteria")
            .filter { it.startsWith("* SEARCH") }
            .flatMap { it.removePrefix("* SEARCH").trim().split(Regex("\\s+")) }
            .mapNotNull { it.toLongOrNull() }
        validity to uids
    }

    private fun <T> connect(account: MailAccount, login: MailLogin, block: (Conn) -> T): T {
        val raw = Socket()
        raw.connect(InetSocketAddress(account.imapHost, account.imapPort), TIMEOUT_MS)
        raw.soTimeout = TIMEOUT_MS
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var socket: Socket = if (account.imapTls == MailAccount.TLS_IMPLICIT) {
            (sslFactory.createSocket(raw, account.imapHost, account.imapPort, true) as SSLSocket).apply {
                startHandshake()
            }
        } else {
            raw
        }
        var conn = Conn(socket)
        try {
            conn.readLine() // server greeting
            if (account.imapTls == MailAccount.TLS_STARTTLS) {
                conn.cmd("STARTTLS")
                socket = (sslFactory.createSocket(socket, account.imapHost, account.imapPort, true) as SSLSocket).apply {
                    startHandshake()
                }
                conn = Conn(socket)
            }
            when (login) {
                is MailLogin.Password -> conn.cmd("LOGIN ${quote(login.user)} ${quote(login.password)}")
                is MailLogin.XOAuth2 -> try {
                    conn.cmd("AUTHENTICATE XOAUTH2 " + Xoauth2.initialResponse(login.user, login.token), continuation = "")
                } catch (e: IllegalStateException) {
                    throw IllegalStateException("${account.displayName} refused QuickMe's token for ${login.user} (${e.message}). Check the account linked at QuickMe.")
                }
            }
            val result = block(conn)
            runCatching { conn.cmd("LOGOUT") }
            return result
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun quote(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private class Conn(socket: Socket) {
        private val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
        private var tag = 0

        fun readLine(): String = reader.readLine() ?: throw IllegalStateException("IMAP server closed the connection")

        /**
         * [command] and its untagged answers. With a [continuation], a
         * continuation request ("+ …", as XOAUTH2's error challenge) is
         * answered with it; without, such lines are answers like any other (a
         * message's text can start with "+").
         */
        fun cmd(command: String, continuation: String? = null): List<String> {
            val t = "A${++tag}"
            writer.write("$t $command\r\n")
            writer.flush()
            val out = ArrayList<String>()
            while (true) {
                val line = readLine()
                if (continuation != null && line.startsWith("+")) {
                    writer.write("$continuation\r\n")
                    writer.flush()
                    continue
                }
                if (line.startsWith("$t ")) {
                    if (!line.startsWith("$t OK", ignoreCase = true)) {
                        throw IllegalStateException("IMAP error: ${line.removePrefix("$t ").trim()}")
                    }
                    return out
                }
                out.add(line)
            }
        }
    }
}
