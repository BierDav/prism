// Click'n'Load for Ferry, the owner's downloader, on the phone
// (docs/click-n-load.md; Prism for macOS: macos/src/macosMain/kotlin/ferry/ClickNLoad.kt). Link
// sites with a Click'n'Load button post their links to JDownloader's port
// 9666 on the device the browser runs on; Prism listens there, on 127.0.0.1
// only, and answers like JDownloader (core/ClickNLoadHttp.kt). The form of
// /flash/add and /flash/addcrypted2 goes unchanged to Ferry's POST /api/cnl
// with Ferry's token; Ferry decrypts it, checks the links and adds the
// package. The site gets "success" at once; the notification says what
// Ferry made of it, and a tap opens Ferry.
//
// The settings ferry_url and ferry_token turn it on (Settings.kt); without
// them nothing listens. The phone only: not the watch or a TV. It listens as
// long as Prism's process runs (PushService keeps it), and follows new
// settings.

package at.quickme.prism

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import at.quickme.prism.core.ClickNLoadHttp
import at.quickme.prism.watch.Watch
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object ClickNLoad {
    private const val TAG = "PrismClickNLoad"
    private const val CHANNEL = "ferry"
    private const val RETRY_MS = 30_000L

    /** A request's bytes must arrive within this, or the connection is dropped. */
    private const val READ_TIMEOUT_MS = 15_000

    /** Connections and Ferry's answers (which take up to minutes: Real-Debrid checks every link). */
    private val pool = ThreadPoolExecutor(
        8,
        8,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(32),
        { r -> Thread(r, "click-n-load").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }
    private val notificationIds = AtomicInteger()

    @Volatile private var server: ServerSocket? = null
    @Volatile private var listening: Thread? = null

    /** The phone only: the watch and a TV have no browser to click in. */
    @JvmStatic
    fun supported(c: Context): Boolean =
        !Watch.on(c) && !c.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

    /** Both settings, so Prism can hand the links on. */
    @JvmStatic
    fun configured(c: Context): Boolean = Settings.ferryUrl(c).isNotEmpty() && Settings.ferryToken(c).isNotEmpty()

    /** Listens if this phone is set up for it, else stops; again after new settings. */
    @JvmStatic
    @Synchronized
    fun apply(c: Context) {
        val app = c.applicationContext
        val want = supported(app) && configured(app)
        val running = listening
        if (want && running == null) {
            val thread = Thread({ listen(app) }, "click-n-load-listen").apply { isDaemon = true }
            listening = thread
            thread.start()
        } else if (!want && running != null) {
            listening = null
            running.interrupt()
            try {
                server?.close()
            } catch (e: IOException) {
                // closing anyway
            }
            Log.i(TAG, "click'n'load: off (no ferry_url or ferry_token)")
        }
    }

    private fun listen(app: Context) {
        val me = Thread.currentThread()
        while (listening === me) {
            val socket = try {
                ServerSocket().also { s ->
                    try {
                        s.reuseAddress = true
                        s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), ClickNLoadHttp.PORT), 50)
                    } catch (e: IOException) {
                        try {
                            s.close()
                        } catch (_: IOException) {
                            // closing anyway
                        }
                        throw e
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "click'n'load: not listening on port ${ClickNLoadHttp.PORT}: ${e.message}; retrying in 30 s")
                try {
                    Thread.sleep(RETRY_MS)
                } catch (i: InterruptedException) {
                    return
                }
                continue
            }
            server = socket
            Log.i(TAG, "click'n'load: listening on 127.0.0.1:${ClickNLoadHttp.PORT}")
            try {
                while (listening === me) {
                    val connection = socket.accept()
                    try {
                        pool.execute {
                            // An uncaught exception here would end Prism's process.
                            try {
                                serve(app, connection)
                            } catch (e: RuntimeException) {
                                Log.e(TAG, "click'n'load: serving a request", e)
                            }
                        }
                    } catch (e: RejectedExecutionException) {
                        Log.w(TAG, "click'n'load: busy; dropping a connection")
                        try {
                            connection.close()
                        } catch (_: IOException) {
                            // closing anyway
                        }
                    }
                }
            } catch (e: IOException) {
                if (listening === me) Log.w(TAG, "click'n'load: accepting: ${e.message}")
            } finally {
                try {
                    socket.close()
                } catch (e: IOException) {
                    // closed
                }
                if (server === socket) server = null
            }
        }
    }

    private fun serve(app: Context, connection: Socket) {
        var then: ClickNLoadHttp.Then = ClickNLoadHttp.Then.Nothing
        connection.use { s ->
            try {
                s.soTimeout = READ_TIMEOUT_MS
                val input = s.getInputStream()
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(65536)
                var parsed: ClickNLoadHttp.Parse = ClickNLoadHttp.Parse.Incomplete
                while (parsed is ClickNLoadHttp.Parse.Incomplete) {
                    val n = input.read(chunk)
                    if (n < 0) return // closed before a whole request
                    buffer.write(chunk, 0, n)
                    if (buffer.size() > ClickNLoadHttp.MAX_REQUEST) return
                    parsed = ClickNLoadHttp.parse(buffer.toByteArray())
                }
                val response = when (parsed) {
                    is ClickNLoadHttp.Parse.Complete -> ClickNLoadHttp.answer(parsed.request).also { then = it.then }.response
                    else -> ClickNLoadHttp.BAD_REQUEST
                }
                s.getOutputStream().apply {
                    write(response.bytes())
                    flush()
                }
            } catch (e: IOException) {
                Log.w(TAG, "click'n'load: a connection failed: ${e.message}")
                return
            }
        }
        when (val t = then) {
            is ClickNLoadHttp.Then.Forward -> forward(app, t.form)
            ClickNLoadHttp.Then.Dlc -> notify(app, ClickNLoadHttp.DLC, null)
            ClickNLoadHttp.Then.Nothing -> Unit
        }
    }

    private fun forward(app: Context, form: ByteArray) {
        val base = Settings.ferryUrl(app).trimEnd('/')
        val token = Settings.ferryToken(app)
        if (base.isEmpty() || token.isEmpty()) return
        Log.i(TAG, "click'n'load: forwarding ${form.size} bytes to Ferry")
        val outcome = try {
            val http = URL("$base/api/cnl").openConnection() as HttpURLConnection
            try {
                http.requestMethod = "POST"
                http.connectTimeout = 30_000
                http.readTimeout = 180_000
                http.doOutput = true
                http.setRequestProperty("Authorization", "Bearer $token")
                http.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                http.setFixedLengthStreamingMode(form.size)
                http.outputStream.use { it.write(form) }
                val status = http.responseCode
                val body = (if (status in 200..299) http.inputStream else http.errorStream)
                    ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                ClickNLoadHttp.outcome(status, body)
            } finally {
                http.disconnect()
            }
        } catch (e: Exception) {
            // IOException, or a URL HttpURLConnection refuses (IllegalArgumentException).
            Log.w(TAG, "click'n'load: Ferry unreachable: ${e.message}")
            ClickNLoadHttp.Outcome("Ferry: links not added", "Ferry is unreachable: ${e.message}", added = false)
        }
        if (outcome.added) {
            Log.i(TAG, "click'n'load: ${outcome.title}: ${outcome.text}")
        } else {
            Log.w(TAG, "click'n'load: ${outcome.title}: ${outcome.text}")
        }
        notify(app, outcome, base)
    }

    private fun notify(app: Context, outcome: ClickNLoadHttp.Outcome, link: String?) {
        val nm = app.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL, "Ferry", NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = "What Ferry made of the links a site's Click'n'Load button sent"
        nm.createNotificationChannel(channel)
        val id = notificationIds.incrementAndGet()
        val b = Notification.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.ic_prism)
            .setContentTitle(outcome.title)
            .setContentText(outcome.text)
            .setStyle(Notification.BigTextStyle().bigText(outcome.text))
            .setAutoCancel(true)
            .setCategory(if (outcome.added) Notification.CATEGORY_STATUS else Notification.CATEGORY_ERROR)
        if (link != null) {
            val open = Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            b.setContentIntent(PendingIntent.getActivity(app, id, open, PendingIntent.FLAG_IMMUTABLE))
        }
        try {
            nm.notify("ferry", id, b.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "click'n'load: no notification: ${e.message}")
        }
    }
}
