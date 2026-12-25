package app.motrix.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Keeps the Motrix server running while downloads continue in the background. */
class MotrixService : Service() {
    sealed interface State {
        data object Stopped : State
        data object Starting : State
        data class Ready(val api: Api) : State
        data class Failed(val log: String) : State
    }

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val ports = Executors.newSingleThreadExecutor()
    private val mapper = PortMapper()
    private lateinit var prefs: Prefs
    private lateinit var texts: Texts
    private lateinit var runtime: Runtime
    private lateinit var network: NetworkMonitor
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private lateinit var multicastLock: WifiManager.MulticastLock

    private var supervisor: Thread? = null
    @Volatile private var stopping = false
    @Volatile private var restarting = false
    @Volatile private var process: Process? = null
    @Volatile private var events: Socket? = null
    private var stats: JSONObject? = null
    private var lastStatus = 0L
    private var statusPending = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        texts = Texts(this)
        runtime = Runtime(this)
        network = NetworkMonitor(this, runtime.networkFile) { onNetworkChange() }
        wakeLock = system<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motrix:downloads").apply { setReferenceCounted(false) }
        val wifi = applicationContext.system<WifiManager>()
        @Suppress("DEPRECATION")
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "motrix:downloads").apply { setReferenceCounted(false) }
        multicastLock = wifi.createMulticastLock("motrix:peers").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(STATUS_ID, statusNotification())
        when (intent?.action) {
            ACTION_QUIT -> {
                quit()
                return START_NOT_STICKY
            }
            ACTION_PAUSE_ALL -> command("pauseAllTasks")
            ACTION_RESUME_ALL -> command("resumeAllTasks")
            ACTION_RESTART -> if (supervisor != null) {
                restarting = true
                process?.destroy()
            }
            ACTION_PORTS -> refreshPorts(forget = false)
        }
        if (supervisor == null) {
            stopping = false
            supervisor = Thread(::supervise, "motrix-server").also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        quit()
        super.onDestroy()
    }

    private fun quit() {
        if (stopping) return
        stopping = true
        val running = process
        if (running == null) finish()
        else running.destroy()
        // The server saves the session first; do not wait for ever.
        Thread {
            if (running?.waitFor(12, TimeUnit.SECONDS) == false) running.destroyForcibly()
        }.start()
    }

    private fun finish() {
        main.post {
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun command(name: String) {
        val ready = state as? State.Ready ?: return
        work.execute { runCatching { ready.api.command(name) }.onFailure { Log.w(TAG, name, it) } }
    }

    // ── Server process ──────────────────────────────────────────────────────

    private fun supervise() {
        val dns = DnsForwarder { network.dnsServers }
        dns.start()
        network.start()
        var failures = 0
        try {
            while (!stopping) {
                publish(State.Starting)
                val started = SystemClock.elapsedRealtime()
                val problem = runCatching { runServer(dns.port) }.exceptionOrNull()
                if (problem != null) Log.e(TAG, "server", problem)
                process?.destroyForcibly()
                process = null
                if (stopping) break
                if (restarting) {
                    restarting = false
                    continue
                }
                failures = if (SystemClock.elapsedRealtime() - started > 120_000) 1 else failures + 1
                if (failures >= 4) {
                    val tail = runCatching { runtime.log.readLines().takeLast(30).joinToString("\n") }.getOrDefault("")
                    publish(State.Failed(listOfNotNull(problem?.toString(), tail).joinToString("\n")))
                    break
                }
                Thread.sleep(1_500L * failures)
            }
        } finally {
            network.stop()
            dns.stop()
            runCatching { ports.submit { mapper.unmap() }.get(6, TimeUnit.SECONDS) }
            if (stopping) publish(State.Stopped)
            main.post { supervisor = null }
            finish()
        }
    }

    private fun runServer(dnsPort: Int) {
        runtime.prepare()
        val port = freePort()
        val server = runtime.start(port, dnsPort, prefs)
        process = server
        if (stopping) server.destroy()
        val api = Api(port, prefs.token)
        val deadline = SystemClock.elapsedRealtime() + 90_000
        while (!api.isUp()) {
            check(server.isAlive) { "server ended with code ${server.exitValue()}" }
            check(SystemClock.elapsedRealtime() < deadline) { "server did not answer" }
            Thread.sleep(250)
        }
        configure(api)
        publish(State.Ready(api))
        refreshPorts(forget = true)
        val listener = Thread({ listen(api, server) }, "motrix-events").also { it.start() }
        val code = server.waitFor()
        runCatching { events?.close() }
        listener.join(2_000)
        if (!stopping && !restarting) error("server ended with code $code")
    }

    /** The first free port, starting at the one the user may have bookmarked. */
    private fun freePort(): Int = (FIRST_PORT until FIRST_PORT + 20).first { port ->
        runCatching {
            ServerSocket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), port))
            }
        }.isSuccess
    }

    /** Settings that must differ from the defaults for a computer. */
    private fun configure(api: Api) = runCatching {
        val settings = api.query("getSettings") as JSONObject
        val change = JSONObject()
        // Android has no system resolver that the engine could use instead.
        if (settings.getJSONObject("engine").optString("dnsMode") != "engine") {
            change.put("engine", JSONObject().put("dnsMode", "engine"))
        }
        if (!prefs.store.getBoolean("configured", false)) {
            // Those updates are for the server edition, not for this app.
            change.put("app", JSONObject().put("checkForUpdatesOnLaunch", false))
        }
        if (change.length() > 0) api.command("updateSettings", change)
        prefs.store.edit().putBoolean("configured", true).apply()
        if (prefs.noticeAccepted) api.command("acceptDisclaimer")
    }.onFailure { Log.w(TAG, "configure", it) }

    // ── Events ──────────────────────────────────────────────────────────────

    private fun listen(api: Api, server: Process) {
        while (server.isAlive && !stopping) {
            try {
                (api.query("getStats") as? JSONObject)?.let { onStats(it) }
                api.listen({ events = it }) { channel, args -> onEvent(api, channel, args) }
            } catch (error: Exception) {
                if (server.isAlive && !stopping) Log.w(TAG, "events", error)
            }
            runCatching { Thread.sleep(1_000) }
        }
    }

    private fun onEvent(api: Api, channel: String, args: JSONArray) {
        when (channel) {
            "event:statsUpdated" -> args.optJSONObject(0)?.let(::onStats)
            "event:notificationAdded" -> args.optJSONObject(0)?.let { notice ->
                work.execute { runCatching { onNotification(api, notice) }.onFailure { Log.w(TAG, "notification", it) } }
            }
            "event:settingsChanged" -> refreshPorts(forget = false)
        }
    }

    private fun onStats(next: JSONObject) {
        main.post {
            stats = next
            if (next.optInt("activeTasks") > 0) holdLocks() else releaseLocks()
            val wait = lastStatus + STATUS_INTERVAL - SystemClock.elapsedRealtime()
            if (statusPending) return@post
            statusPending = true
            main.postDelayed(::showStatus, wait.coerceAtLeast(0))
        }
    }

    private fun showStatus() {
        statusPending = false
        lastStatus = SystemClock.elapsedRealtime()
        if (state is State.Ready) system<NotificationManager>().notify(STATUS_ID, statusNotification())
        MotrixTile.refresh(this)
    }

    @Suppress("WakelockTimeout")
    private fun holdLocks() {
        wakeLock.acquire()
        wifiLock.acquire()
        multicastLock.acquire()
    }

    private fun releaseLocks() {
        for (release in listOf({ wakeLock.release() }, { wifiLock.release() }, { multicastLock.release() })) runCatching { release() }
    }

    private fun onNotification(api: Api, notice: JSONObject) {
        val title = texts.get(notice.optString("titleKey"), notice.optJSONObject("titleParams")) ?: return
        val body = if (notice.isNull("bodyKey")) null else texts.get(notice.optString("bodyKey"), notice.optJSONObject("bodyParams"))
        val taskId = if (notice.isNull("taskId")) null else notice.optString("taskId")
        val done = notice.optString("kind") == "task-complete"
        val builder = Notification.Builder(this, if (done) MotrixApp.CHANNEL_DONE else MotrixApp.CHANNEL_ERROR)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.accent))
            .setContentTitle(title)
            .setAutoCancel(true)
            .setContentIntent(open(if (taskId == null) "/notifications" else "/downloads/all?task=$taskId"))
        if (body != null) builder.setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
        if (done && taskId != null) {
            val task = api.query("getTaskDetail", taskId) as? JSONObject
            val path = task?.optString("finalPath").orEmpty()
            if (path.isNotEmpty()) {
                // Lets the gallery and music apps see the file.
                MediaScannerConnection.scanFile(this, arrayOf(path), null, null)
                Files.viewIntent(this, path)?.let { view ->
                    val open = PendingIntent.getActivity(this, taskId.hashCode(), view, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    builder.addAction(Notification.Action.Builder(null, getString(R.string.open_file), open).build())
                }
            }
        }
        system<NotificationManager>().notify(notice.optString("id"), NOTICE_ID, builder.build())
    }

    // ── Router ports ────────────────────────────────────────────────────────

    private fun onNetworkChange() {
        if (state is State.Ready) refreshPorts(forget = true)
    }

    private val renewPorts = Runnable { refreshPorts(forget = false) }

    private fun refreshPorts(forget: Boolean) {
        val api = (state as? State.Ready)?.api ?: return
        if (ports.isShutdown) return
        ports.execute {
            runCatching {
                if (forget) mapper.reset()
                val settings = api.query("getSettings") as JSONObject
                val phone = network.lanAddress
                val wanted = prefs.portMapping && settings.optJSONObject("nat")?.optBoolean("enabled", true) != false
                if (phone == null || !wanted) {
                    if (!forget) mapper.unmap()
                    return@runCatching
                }
                val engine = settings.getJSONObject("engine")
                val list = mutableListOf(PortMapper.Port(engine.getInt("listenPort"), udp = false))
                if (engine.optBoolean("dhtEnabled", true)) list += PortMapper.Port(engine.getInt("dhtListenPort"), udp = true)
                multicastLock.acquire()
                portsOpen = mapper.map(phone, network.gateway, list)
                main.removeCallbacks(renewPorts)
                main.postDelayed(renewPorts, PortMapper.LEASE_SECONDS * 500L)
            }.onFailure { Log.w(TAG, "ports", it) }
        }
    }

    // ── Notification ────────────────────────────────────────────────────────

    private fun open(path: String?): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_NAVIGATE).putExtra(MainActivity.EXTRA_PATH, path)
        return PendingIntent.getActivity(this, path.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun action(name: String, label: Int): Notification.Action {
        val intent = Intent(this, MotrixService::class.java).setAction(name)
        val pending = PendingIntent.getService(this, name.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, getString(label), pending).build()
    }

    private fun statusNotification(): Notification {
        val current = stats
        val active = current?.optInt("activeTasks") ?: 0
        val waiting = current?.optInt("waitingTasks") ?: 0
        val builder = Notification.Builder(this, MotrixApp.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.accent))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open(null))
        if (current == null || state !is State.Ready) {
            builder.setContentTitle(getString(if (state is State.Ready) R.string.status_idle else R.string.status_starting))
        } else {
            val down = Formatter.formatShortFileSize(this, current.optLong("totalDownloadSpeed"))
            val up = Formatter.formatShortFileSize(this, current.optLong("totalUploadSpeed"))
            builder.setContentTitle(if (active > 0) getString(R.string.status_speed, down, up) else getString(R.string.status_idle))
            if (active + waiting > 0) builder.setContentText(getString(R.string.status_tasks, active, waiting))
            builder.addAction(if (active > 0) action(ACTION_PAUSE_ALL, R.string.pause_all) else action(ACTION_RESUME_ALL, R.string.resume_all))
        }
        return builder.addAction(action(ACTION_QUIT, R.string.quit)).build()
    }

    companion object {
        private const val TAG = "Motrix"
        private const val STATUS_ID = 1
        private const val NOTICE_ID = 2
        private const val STATUS_INTERVAL = 2_000L
        private const val FIRST_PORT = 18700
        const val ACTION_QUIT = "app.motrix.android.QUIT"
        const val ACTION_RESTART = "app.motrix.android.RESTART"
        const val ACTION_PORTS = "app.motrix.android.PORTS"
        const val ACTION_PAUSE_ALL = "app.motrix.android.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "app.motrix.android.RESUME_ALL"

        @Volatile var state: State = State.Stopped
            private set

        /** Whether the router opened the BitTorrent ports at the last attempt. */
        @Volatile var portsOpen = false
            private set

        private val listeners = CopyOnWriteArraySet<(State) -> Unit>()

        private fun publish(next: State) {
            state = next
            for (listener in listeners) listener(next)
        }

        /** Calls back on any thread. */
        fun observe(listener: (State) -> Unit) {
            listeners += listener
            listener(state)
        }

        fun forget(listener: (State) -> Unit) {
            listeners -= listener
        }

        fun send(context: Context, action: String? = null) {
            context.startForegroundService(Intent(context, MotrixService::class.java).setAction(action))
        }
    }
}
