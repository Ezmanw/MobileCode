package dev.mobilecode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Owns the opencode server. It is a foreground service holding a wake lock
 * while a session is working, so leaving the app, swiping it away or locking
 * the phone does not interrupt the agent.
 */
class AgentService : Service() {
    sealed interface State {
        data object Stopped : State
        data class Starting(val message: String) : State
        data class Ready(val port: Int, val password: String) : State
        data class Failed(val message: String) : State
    }

    private val linux by lazy { Linux(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobilecode:agent")
            .apply { setReferenceCounted(false) }
    }
    private val busy = mutableSetOf<String>()
    private var worker: Thread? = null
    @Volatile private var process: Process? = null
    @Volatile private var stopping = false

    private val onNetwork = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = linux.writeDns()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(
            NotificationChannel(RUNNING, "Running in the background", NotificationManager.IMPORTANCE_LOW),
        )
        notifications.createNotificationChannel(
            NotificationChannel(ALERTS, "Finished or needs you", NotificationManager.IMPORTANCE_HIGH),
        )
        connectivity.registerDefaultNetworkCallback(onNetwork)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(1, statusNotification())
        if (intent?.action == ACTION_STOP) {
            stopping = true
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (worker?.isAlive != true) worker = thread(name = "opencode") { work() }
        // If Android kills the app for memory, it brings the service back.
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        connectivity.unregisterNetworkCallback(onNetwork)
        worker?.interrupt()
        process?.let { p ->
            p.destroy()
            thread { if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly() }
        }
        wakeLock.release()
        publish(State.Stopped)
        super.onDestroy()
    }

    private fun work() {
        try {
            if (!linux.isInstalled) {
                wakeLock.acquire()
                linux.install { set(State.Starting(it)) }
            }
            var crashes = 0
            while (!stopping) {
                val started = System.currentTimeMillis()
                val output = serve()
                if (stopping) return
                // opencode exiting is always a crash: start it again.
                crashes = if (System.currentTimeMillis() - started > 60_000) 0 else crashes + 1
                if (crashes >= 5) throw IOException("opencode keeps crashing:\n$output")
                set(State.Starting("opencode stopped, restarting…"))
                Thread.sleep(1000L shl crashes)
            }
        } catch (e: InterruptedException) {
            // Stopped by the user.
        } catch (e: Exception) {
            if (stopping) return
            Log.e(TAG, "failed", e)
            set(State.Failed(e.message ?: e.toString()))
        } finally {
            if (!stopping) setBusy { clear() }
        }
    }

    /** Runs the server until it exits and returns its last output. */
    private fun serve(): String {
        set(State.Starting("Starting opencode…"))
        wakeLock.acquire()
        val prefs = getSharedPreferences("server", Context.MODE_PRIVATE)
        // Any app on the phone can reach localhost, so the server needs a password.
        val password = prefs.getString("password", null) ?: newPassword()
        // Kept stable because the web UI stores its settings per origin.
        val port = freePort(prefs.getInt("port", 0))
        prefs.edit().putString("password", password).putInt("port", port).apply()

        note("Starting opencode on port $port")
        val running = linux.start(
            "exec opencode serve --hostname 127.0.0.1 --port $port --print-logs",
            mapOf(
                "OPENCODE_SERVER_PASSWORD" to password,
                "OPENCODE_DISABLE_AUTOUPDATE" to "1",
            ),
        )
        process = running
        if (stopping) running.destroy()
        val watcher = thread(name = "events") { watch(running, port, password) }
        val tail = ArrayDeque<String>()
        try {
            running.inputStream.bufferedReader().forEachLine {
                note(it)
                tail.addLast(it)
                if (tail.size > 20) tail.removeFirst()
            }
        } catch (e: IOException) {
            // The pipe closes under us when the process is destroyed.
        }
        note("opencode exited with code ${running.waitFor()}")
        watcher.interrupt()
        setBusy { clear() }
        return tail.joinToString("\n")
    }

    /** Waits for the server, then follows its events until it exits. */
    private fun watch(running: Process, port: Int, password: String) {
        var announced = false
        var problem = ""
        while (running.isAlive && !stopping) {
            try {
                request(port, password, "/global/event").apply { readTimeout = 60_000 }.inputStream.bufferedReader().use { events ->
                    // Work that ended while disconnected must not hold the wake lock.
                    setBusy { clear() }
                    if (!announced) {
                        announced = true
                        set(State.Ready(port, password))
                    }
                    while (true) {
                        val line = events.readLine() ?: break
                        if (line.startsWith("data:")) onEvent(JSONObject(line.substring(5)), port, password)
                    }
                }
            } catch (e: Exception) {
                // Refused connections are normal while it starts, so each problem is noted once.
                if (e.toString() != problem) note("Connecting to opencode: $e")
                problem = e.toString()
            }
            try {
                Thread.sleep(500)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    private fun onEvent(event: JSONObject, port: Int, password: String) {
        val payload = event.optJSONObject("payload") ?: return
        val properties = payload.optJSONObject("properties") ?: return
        val id = properties.optString("sessionID").ifEmpty { return }
        when (payload.optString("type")) {
            "session.status" -> {
                val idle = properties.optJSONObject("status")?.optString("type") == "idle"
                val wasBusy = synchronized(busy) { id in busy }
                if (idle && wasBusy) alert(id, event, port, password, "Finished")
                setBusy { if (idle) remove(id) else add(id) }
            }
            "permission.asked" -> alert(id, event, port, password, "Needs your permission")
            "question.asked" -> alert(id, event, port, password, "Has a question for you")
        }
    }

    private fun alert(id: String, event: JSONObject, port: Int, password: String, text: String) {
        if (visible) return
        val directory = URLEncoder.encode(event.optString("directory"), "UTF-8")
        val session = try {
            JSONObject(request(port, password, "/session/$id?directory=$directory").inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) {
            JSONObject()
        }
        // Subagents finishing is not news, but them being blocked is.
        if (text == "Finished" && session.has("parentID")) return
        val notification = Notification.Builder(this, ALERTS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle(session.optString("title").ifEmpty { "MobileCode" })
            .setContentText(text)
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .build()
        notifications.notify(id, 2, notification)
    }

    private fun setBusy(change: MutableSet<String>.() -> Unit) {
        synchronized(busy) {
            busy.change()
            if (busy.isEmpty()) {
                if (state is State.Ready) wakeLock.release()
            } else {
                wakeLock.acquire()
            }
        }
        if (!stopping) notifications.notify(1, statusNotification())
    }

    private fun set(next: State) {
        if (stopping) return
        publish(next)
        synchronized(busy) { if (next !is State.Starting && busy.isEmpty()) wakeLock.release() }
        notifications.notify(1, statusNotification())
    }

    private fun statusNotification(): Notification {
        val working = synchronized(busy) { busy.size }
        val text = when (val now = state) {
            is State.Failed -> "Could not start. Tap for details."
            is State.Starting -> now.message
            else -> if (working > 0) "Working…" else "Ready"
        }
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AgentService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, RUNNING)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("MobileCode")
            .setContentText(text)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    private fun openApp() = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun request(port: Int, password: String, path: String) =
        (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 10_000
            setRequestProperty("Authorization", "Basic ${credentials(password)}")
        }

    private fun newPassword() = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private fun freePort(preferred: Int): Int {
        val local = InetAddress.getByName("127.0.0.1")
        return try {
            ServerSocket(preferred, 1, local).use { it.localPort }
        } catch (e: IOException) {
            ServerSocket(0, 1, local).use { it.localPort }
        }
    }

    companion object {
        const val USER = "opencode"
        private const val TAG = "MobileCode"
        private const val RUNNING = "running"
        private const val ALERTS = "alerts"
        private const val ACTION_STOP = "stop"
        private val main = Handler(Looper.getMainLooper())

        @Volatile var state: State = State.Stopped
            private set

        /** Whether the user is looking at the app, in which case alerts are noise. */
        @Volatile var visible = false

        /** Called on the main thread whenever [state] changes. */
        var listener: ((State) -> Unit)? = null

        private val recent = ArrayDeque<String>()

        /** The last lines of output, shown when starting takes too long. */
        val log: String get() = synchronized(recent) { recent.joinToString("\n") }

        private fun note(line: String) {
            Log.i(TAG, line)
            synchronized(recent) {
                recent.addLast(line)
                if (recent.size > 200) recent.removeFirst()
            }
        }

        private fun publish(next: State) {
            state = next
            main.post { listener?.invoke(state) }
        }

        fun credentials(password: String): String =
            Base64.encodeToString("$USER:$password".toByteArray(), Base64.NO_WRAP)

        fun start(context: Context) {
            context.startForegroundService(Intent(context, AgentService::class.java))
        }
    }
}
