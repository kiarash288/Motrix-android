package app.motrix.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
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
    private var idleSince = SystemClock.elapsedRealtime()
    /** Progress of "Close Motrix after all downloads finish". */
    private var closing: JSONObject? = null
    private var askingToQuit = false
    private var lastStatus = 0L
    private var statusPending = false
    /** What the notification of this service shows. */
    private var shown: List<Any?> = emptyList()
    private val onSetting = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == Prefs.WIFI_ONLY) network.refresh() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Channels.create(this)
        prefs = Prefs(this)
        texts = Texts(this)
        runtime = Runtime(this)
        network = NetworkMonitor(this, runtime.networkFile, prefs) { main.post(::updateLocks) }
        prefs.store.registerOnSharedPreferenceChangeListener(onSetting)
        wakeLock = system<PowerManager>()
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "motrix:downloads").apply { setReferenceCounted(false) }
        val wifi = applicationContext.system<WifiManager>()
        @Suppress("DEPRECATION")
        wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "motrix:downloads").apply { setReferenceCounted(false) }
        multicastLock = wifi.createMulticastLock("motrix:peers").apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(STATUS_ID, statusNotification().also(::looksNew))
        when (intent?.action) {
            ACTION_QUIT -> requestQuit()
            ACTION_KEEP_OPEN -> {
                askingToQuit = false
                showStatus()
                command("setCompletionShutdown", JSONObject().put("enabled", false))
            }
            ACTION_ANSWER_PAIRING -> {
                system<NotificationManager>().cancel(intent.getStringExtra(EXTRA_KEY), NOTICE_ID)
                command("bridge:resolvePair", JSONObject(intent.getStringExtra(EXTRA_VALUE)!!))
            }
            ACTION_COPY -> {
                system<ClipboardManager>().setPrimaryClip(ClipData.newPlainText("Motrix", intent.getStringExtra(EXTRA_VALUE)))
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            ACTION_PAUSE_ALL -> command("pauseAllTasks")
            ACTION_RESUME_ALL -> command("resumeAllTasks")
            ACTION_RESTART -> process?.let {
                restarting = true
                stop(it)
            }
        }
        if (supervisor == null) {
            stopping = false
            supervisor = Thread(::supervise, "motrix-server").also { it.start() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        prefs.store.unregisterOnSharedPreferenceChangeListener(onSetting)
        quit()
        super.onDestroy()
    }

    /** Asks first when downloads are running, unless the user turned that off. */
    private fun requestQuit() {
        val ready = state as? State.Ready
        if (ready == null || askingToQuit || busyTasks() == 0) return quit()
        work.execute {
            val ask = runCatching {
                (ready.api.query("getSettings") as JSONObject).getJSONObject("app").getBoolean("warnBeforeQuit")
            }.getOrDefault(false)
            main.post {
                askingToQuit = ask
                if (ask) showStatus() else quit()
            }
        }
    }

    private fun quit() {
        if (stopping) return
        stopping = true
        process?.let(::stop) ?: finish()
    }

    /** The server saves the session first; do not wait for ever. */
    private fun stop(server: Process) {
        server.destroy()
        Thread {
            if (!server.waitFor(12, TimeUnit.SECONDS)) server.destroyForcibly()
        }.start()
    }

    private fun finish() {
        main.post {
            stats = null
            closing = null
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun command(name: String, vararg args: Any?) {
        val ready = state as? State.Ready ?: return
        work.execute { runCatching { ready.api.command(name, *args) }.onFailure { Log.w(TAG, name, it) } }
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
        val listener = Thread({ listen(api, server) }, "motrix-events").also { it.start() }
        val code = server.waitFor()
        runCatching { events?.close() }
        listener.join(2_000)
        // The server only ends by itself without an error to close Motrix after the last download.
        if (code == 0 && !restarting) stopping = true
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
                (api.query("getStats") as? JSONObject)?.let(::onStats)
                (api.query("getCompletionShutdown") as? JSONObject)?.let(::onClosing)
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
            "event:completionShutdownChanged" -> args.optJSONObject(0)?.let(::onClosing)
            "event:androidConnectionLost" -> network.check()
            "event:androidNotification" -> args.optJSONObject(0)?.let { notice ->
                work.execute { runCatching { onNotification(api, notice) }.onFailure { Log.w(TAG, "notification", it) } }
            }
            "bridge:pairRequested" -> args.optJSONObject(0)?.let(::onPairRequest)
            "bridge:pairRequestSettled", "bridge:pairRequestExpired" ->
                system<NotificationManager>().cancel(args.optJSONObject(0)?.optString("key"), NOTICE_ID)
        }
    }

    private fun onStats(next: JSONObject) {
        main.post {
            stats = next
            // The downloads that "Quit" asked about are done.
            if (askingToQuit && busyTasks() == 0) return@post quit()
            updateLocks()
            closeWhenIdle()
            val wait = lastStatus + STATUS_INTERVAL - SystemClock.elapsedRealtime()
            if (statusPending) return@post
            statusPending = true
            main.postDelayed(::showStatus, wait.coerceAtLeast(0))
        }
    }

    private fun onClosing(next: JSONObject) {
        main.post {
            closing = next
            updateLocks()
            showStatus()
        }
    }

    private fun activeTasks() = stats?.optInt("activeTasks") ?: 0

    /** Also counts work after the last byte, such as joining a video with its sound. */
    private fun busyTasks() = stats?.optInt("busyTasks", activeTasks()) ?: 0

    /** Downloads that go on by themselves as soon as the phone is online. */
    private fun offlineTasks() = stats?.optJSONArray("offlineTasks")?.length() ?: 0

    private fun closingSoon() = closing?.optString("phase") in setOf("countdown", "preparing")

    /** The phone may sleep while downloads wait. Android wakes it for the next network, and then they need it. */
    private fun updateLocks() {
        val goesOn = offlineTasks() > 0 && network.isReady
        if (busyTasks() > 0 || goesOn || closingSoon()) holdLocks() else releaseLocks()
    }

    /** Motrix does not stay in the background for nothing. Runs at least every ten seconds. */
    private fun closeWhenIdle() {
        val idle = busyTasks() == 0 && offlineTasks() == 0 && !MainActivity.visible && prefs.closeWhenIdle && !prefs.lanAccess
        val now = SystemClock.elapsedRealtime()
        if (!idle) idleSince = now
        else if (now - idleSince > IDLE_TIME) quit()
    }

    private fun showStatus() {
        statusPending = false
        lastStatus = SystemClock.elapsedRealtime()
        val next = statusNotification()
        if (state is State.Ready && looksNew(next)) system<NotificationManager>().notify(STATUS_ID, next)
    }

    /** Showing the same notification again would only cost power. */
    private fun looksNew(next: Notification): Boolean {
        val look = listOf(
            next.extras.getCharSequence(Notification.EXTRA_TITLE), next.extras.getCharSequence(Notification.EXTRA_TEXT),
            next.actions?.map { it.title }, closing?.opt("deadline"), system<NotificationManager>().areNotificationsEnabled(),
        )
        return (look != shown).also { shown = look }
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
        val taskId = if (notice.isNull("taskId")) null else notice.optString("taskId")
        val kind = notice.optString("kind")
        val done = kind == "task-complete"
        val path = if (done && taskId != null) (api.query("getTaskDetail", taskId) as? JSONObject)?.optString("finalPath").orEmpty() else ""
        // Lets the gallery and music apps see the file.
        if (path.isNotEmpty()) MediaScannerConnection.scanFile(this, arrayOf(path), null, null)
        // The page itself shows problems of the app while it is open.
        if (!notice.optBoolean("show", true) || (!done && kind != "task-error" && MainActivity.visible)) return

        val title = texts.get(notice.optString("titleKey"), notice.optJSONObject("titleParams")) ?: return
        val body = if (notice.isNull("bodyKey")) null else texts.get(notice.optString("bodyKey"), notice.optJSONObject("bodyParams"))
        val channel = if (done) Channels.DONE else Channels.ERROR
        val builder = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.accent))
            .setContentTitle(title)
            .setGroup(NOTICES)
            .setAutoCancel(true)
            .setContentIntent(open(if (taskId == null) "/notifications" else "/downloads/all?task=$taskId"))
        if (body != null) builder.setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
        if (path.isNotEmpty()) {
            Files.viewIntent(this, path)?.let { view ->
                val open = PendingIntent.getActivity(this, path.hashCode(), view, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                builder.addAction(Notification.Action.Builder(null, getString(R.string.open_file), open).build())
            }
        }
        // Without a group of their own, Android would also put the notification with the speed and its buttons among them.
        val group = Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.accent))
            .setGroup(NOTICES)
            .setGroupSummary(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setAutoCancel(true)
            .setContentIntent(open("/notifications"))
        system<NotificationManager>().run {
            notify(notice.optString("id"), NOTICE_ID, builder.build())
            notify(NOTICES, NOTICE_ID, group.build())
        }
    }

    /** A browser extension or another program asks to connect. The page shows this itself while it is open. */
    private fun onPairRequest(request: JSONObject) {
        if (MainActivity.visible) return
        main.post { idleSince = SystemClock.elapsedRealtime() }
        val answer = JSONObject().put("kind", request.getString("kind"))
        val builder = Notification.Builder(this, Channels.PAIRING)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.accent))
            .setAutoCancel(true)
            .setTimeoutAfter(PAIRING_TIME)
            .setContentIntent(open(null))
        val key: String
        val body: String
        if (request.getString("kind") == "cli") {
            val id = request.getString("requestId")
            key = "cli:$id"
            answer.put("requestId", id)
            body = texts.get("pairing.cli.code", JSONObject().put("code", request.getString("userCode"))).orEmpty()
            builder.setContentTitle(texts.get("pairing.cli.title", JSONObject().put("name", request.getString("clientName"))))
                .addAction(answerPairing(key, answer.put("decision", "allow"), "pairing.cli.allow"))
                .addAction(answerPairing(key, answer.put("decision", "deny"), "pairing.cli.deny"))
        } else {
            val browser = request.getString("browser")
            for (name in listOf("browser", "extensionId", "pairingNonce")) answer.put(name, request.getString(name))
            key = "$browser:${request.getString("extensionId")}:${request.getString("pairingNonce")}"
            val code = request.getString("code")
            val identity = request.getString("identity").removeSuffix("-non-official")
            val name = when (browser) {
                "firefox" -> "Firefox"
                "safari" -> "Safari"
                else -> "Chrome / Edge"
            }
            body = listOf("title", "identityLabel.$identity", "pairCodeHint")
                .mapNotNull { texts.get("pairing.browser.$it", JSONObject().put("browser", name)) }.joinToString("\n")
            builder.setContentTitle("${texts.get("pairing.browser.pairCode")}: $code")
                .addAction(action(ACTION_COPY, texts.get("pairing.browser.copyCode").orEmpty(), key, code))
                .addAction(answerPairing(key, answer, "pairing.browser.deny"))
        }
        builder.setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
        system<NotificationManager>().notify(key, NOTICE_ID, builder.build())
    }

    private fun answerPairing(key: String, answer: JSONObject, label: String) =
        action(ACTION_ANSWER_PAIRING, texts.get(label).orEmpty(), key, answer.toString())

    // ── Notification ────────────────────────────────────────────────────────

    private fun open(path: String?): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_NAVIGATE).putExtra(MainActivity.EXTRA_PATH, path)
        return PendingIntent.getActivity(this, path.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun action(name: String, label: String, key: String? = null, value: String? = null): Notification.Action {
        val intent = Intent(this, MotrixService::class.java).setAction(name).putExtra(EXTRA_KEY, key).putExtra(EXTRA_VALUE, value)
        val request = listOf(name, key, value).hashCode()
        val pending = PendingIntent.getService(this, request, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Action.Builder(null, label, pending).build()
    }

    private fun statusNotification(): Notification {
        val current = stats
        val active = activeTasks()
        val waiting = current?.optInt("queuedTasks") ?: 0
        val offline = offlineTasks()
        val builder = Notification.Builder(this, Channels.STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(getColor(R.color.accent))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open(null))
        val quitAction = action(ACTION_QUIT, getString(R.string.quit))
        val stayAction = action(ACTION_KEEP_OPEN, getString(R.string.cancel))
        if (askingToQuit) {
            return builder.setContentTitle(texts.count("quit.confirm.message", busyTasks()))
                .setContentText(texts.get("quit.confirm.detail"))
                .addAction(quitAction).addAction(stayAction).build()
        }
        if (closingSoon()) {
            // Android counts the seconds down to the time in "when".
            return builder.setContentTitle(getString(R.string.closing))
                .setShowWhen(true).setWhen(closing?.optLong("deadline") ?: 0).setUsesChronometer(true).setChronometerCountDown(true)
                .addAction(stayAction).addAction(quitAction).build()
        }
        if (current == null || state !is State.Ready) {
            builder.setContentTitle(getString(if (state is State.Ready) R.string.status_idle else R.string.status_starting))
        } else if (active == 0 && offline > 0) {
            val wifi = current.optString("waitsFor") == "wifi"
            builder.setContentTitle(getString(if (wifi) R.string.status_no_wifi else R.string.status_offline))
                .setContentText(resources.getQuantityString(R.plurals.status_goes_on, offline, offline))
                .addAction(action(ACTION_PAUSE_ALL, getString(R.string.pause_all)))
        } else {
            val down = Formatter.formatShortFileSize(this, current.optLong("totalDownloadSpeed"))
            val up = Formatter.formatShortFileSize(this, current.optLong("totalUploadSpeed"))
            builder.setContentTitle(if (active > 0) getString(R.string.status_speed, down, up) else getString(R.string.status_idle))
            if (active + waiting > 0) builder.setContentText(getString(R.string.status_tasks, active, waiting))
            builder.addAction(if (active > 0) action(ACTION_PAUSE_ALL, getString(R.string.pause_all)) else action(ACTION_RESUME_ALL, getString(R.string.resume_all)))
        }
        return builder.addAction(quitAction).build()
    }

    companion object {
        private const val TAG = "Motrix"
        private const val STATUS_ID = 1
        private const val NOTICE_ID = 2
        private const val NOTICES = "notices"
        private const val STATUS_INTERVAL = 2_000L
        private const val PAIRING_TIME = 10 * 60_000L

        /** app/test/device.mjs does not wait for minutes. */
        private val IDLE_TIME = if (BuildConfig.DEBUG) 30_000L else 5 * 60_000L
        private const val FIRST_PORT = 18700
        private const val EXTRA_KEY = "key"
        private const val EXTRA_VALUE = "value"
        const val ACTION_QUIT = "app.motrix.android.QUIT"
        const val ACTION_KEEP_OPEN = "app.motrix.android.KEEP_OPEN"
        const val ACTION_RESTART = "app.motrix.android.RESTART"
        const val ACTION_ANSWER_PAIRING = "app.motrix.android.ANSWER_PAIRING"
        const val ACTION_COPY = "app.motrix.android.COPY"
        const val ACTION_PAUSE_ALL = "app.motrix.android.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "app.motrix.android.RESUME_ALL"

        @Volatile var state: State = State.Stopped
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
