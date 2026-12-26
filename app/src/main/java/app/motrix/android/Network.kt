package app.motrix.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/** Follows the active network and writes down what the server has to know about it. */
class NetworkMonitor(context: Context, private val file: File, private val prefs: Prefs, private val onChange: () -> Unit) {
    private val manager = context.system<ConnectivityManager>()
    private var network: Network? = null
    private var type: NetworkCapabilities? = null
    private var properties: LinkProperties? = null
    private var blocked = false
    /** Android reached the internet through this network before. */
    private var reached = false
    private var written: String? = null
    private var checkedAt = 0L

    @Volatile var dnsServers: List<InetAddress> = emptyList()
        private set

    /** Whether downloads that wait for the network can go on. */
    @Volatile var isReady = false
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = update {
            this@NetworkMonitor.network = network
            type = null
            properties = null
            blocked = false
            reached = false
            // A new network is news, even if it looks like the last one.
            written = null
        }

        override fun onCapabilitiesChanged(network: Network, type: NetworkCapabilities) = update { this@NetworkMonitor.type = type }

        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) =
            update { this@NetworkMonitor.properties = properties }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = update { this@NetworkMonitor.blocked = blocked }

        override fun onLost(network: Network) = update { if (this@NetworkMonitor.network == network) this@NetworkMonitor.network = null }
    }

    fun start() {
        // Android tells about the active network at once, if there is one.
        if (manager.activeNetwork == null) update { network = null }
        manager.registerDefaultNetworkCallback(callback)
    }

    fun stop() {
        runCatching { manager.unregisterNetworkCallback(callback) }
    }

    /** Also after a change of the settings. */
    fun refresh() = update {}

    /** A download lost its connection. Android then tries whether this network still leads to the internet. */
    @Synchronized
    fun check() {
        val now = SystemClock.elapsedRealtime()
        if (checkedAt > 0 && now - checkedAt < CHECK_INTERVAL) return
        checkedAt = now
        network?.let { manager.reportNetworkConnectivity(it, false) }
    }

    @Synchronized
    private fun update(change: () -> Unit) {
        change()
        if (network == null || blocked) {
            dnsServers = emptyList()
            write(JSONObject())
        } else {
            // Android tells about a new network piece by piece.
            describe(type ?: return, properties ?: return)
        }
    }

    private fun describe(type: NetworkCapabilities, properties: LinkProperties) {
        dnsServers = properties.dnsServers
        val addresses = JSONArray()
        for (link in properties.linkAddresses) {
            val host = link.address.hostAddress?.substringBefore('%') ?: continue
            val v4 = link.address is Inet4Address
            addresses.put(
                JSONObject().put("address", host).put("cidr", "$host/${link.prefixLength}")
                    .put("family", if (v4) "IPv4" else "IPv6").put("internal", false)
                    .put("mac", "00:00:00:00:00:00").put("netmask", if (v4) "255.255.255.0" else "ffff:ffff:ffff:ffff::"),
            )
        }
        val name = properties.interfaceName ?: "net0"
        val state = JSONObject().put("interfaces", JSONObject().put(name, addresses))
        val reaches = type.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        if (reaches) reached = true
        // Some networks never let Android find out, and still carry downloads.
        if (reached) state.put("internet", if (reaches) "yes" else "no")
        if (prefs.wifiOnly && !isOnWifi(type)) state.put("hold", true)
        // Port mapping needs the home router, which mobile data does not have.
        val gateway = properties.routes.mapNotNull { route -> route.gateway.takeIf { route.isDefaultRoute } }
            .firstOrNull { it is Inet4Address && !it.isAnyLocalAddress }
        val phone = network?.let { Lan.address(manager, it) }
        if (gateway != null && phone != null) {
            state.put("route", JSONObject().put("gateway", gateway.hostAddress).put("address", phone))
        }
        // From the Wi-Fi settings or a VPN app, for "Import from system".
        val proxy = properties.httpProxy
        if (proxy != null && proxy.port > 0 && !proxy.host.isNullOrEmpty()) {
            state.put(
                "proxy",
                JSONObject().put("protocol", "http").put("host", proxy.host).put("port", proxy.port)
                    .put("bypass", JSONArray(proxy.exclusionList.toList())),
            )
        }
        write(state)
    }

    @Suppress("DEPRECATION")
    private fun isOnWifi(type: NetworkCapabilities): Boolean {
        // Old versions of Android do not tell what a VPN runs on.
        val hidden = type.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && !type.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        return Lan.isWifi(type) || hidden && manager.allNetworks.any { manager.getNetworkCapabilities(it)?.let(Lan::isWifi) == true }
    }

    private fun write(state: JSONObject) {
        isReady = state.has("interfaces") && !state.has("hold") && state.optString("internet") != "no"
        val text = state.toString()
        if (text == written) return
        written = text
        runCatching {
            val next = File(file.path + ".new")
            next.writeText(text)
            next.renameTo(file)
        }
        onChange()
    }

    private companion object {
        const val CHECK_INTERVAL = 30_000L
    }
}

/**
 * A DNS server on loopback for the bundled programs, which cannot ask Android
 * for the servers of the current network. Android 10 and newer resolve the
 * question themselves, so private DNS and VPNs keep working.
 */
class DnsForwarder(private val servers: () -> List<InetAddress>) {
    private val socket = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    private val pool = Executors.newCachedThreadPool()
    val port get() = socket.localPort

    fun start() {
        Thread({
            val buffer = ByteArray(4096)
            while (!socket.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val question = packet.data.copyOf(packet.length)
                    val from = packet.socketAddress
                    pool.execute { answer(question, from) }
                } catch (error: Exception) {
                    if (!socket.isClosed) Log.w(TAG, "receive", error)
                }
            }
        }, "dns").start()
    }

    fun stop() {
        socket.close()
        pool.shutdownNow()
    }

    private fun reply(answer: ByteArray, to: java.net.SocketAddress) {
        runCatching { socket.send(DatagramPacket(answer, answer.size, to)) }
    }

    private fun answer(question: ByteArray, from: java.net.SocketAddress) {
        if (question.size < 12) return
        if (Build.VERSION.SDK_INT < 29) {
            forward(question)?.let { reply(it, from) }
            return
        }
        DnsResolver.getInstance().rawQuery(
            null, question, DnsResolver.FLAG_EMPTY, pool, CancellationSignal(),
            object : DnsResolver.Callback<ByteArray> {
                override fun onAnswer(answer: ByteArray, code: Int) {
                    if (answer.size < 12) return
                    answer[0] = question[0]
                    answer[1] = question[1]
                    reply(answer, from)
                }

                override fun onError(error: DnsResolver.DnsException) {
                    pool.execute { forward(question)?.let { reply(it, from) } }
                }
            },
        )
    }

    private fun forward(question: ByteArray): ByteArray? {
        val asked = servers().ifEmpty { FALLBACK }
        val started = SystemClock.elapsedRealtime()
        val answer = runCatching { ask(question, asked) }.getOrNull()
        val time = SystemClock.elapsedRealtime() - started
        if (time > 1_000) Log.w(TAG, "${if (answer == null) "no answer" else "answer"} from $asked after $time ms")
        return answer
    }

    /** Asks all servers at once, because the first one may be slow or out of order. */
    private fun ask(question: ByteArray, asked: List<InetAddress>): ByteArray? = DatagramSocket().use { upstream ->
        for (server in asked) runCatching { upstream.send(DatagramPacket(question, question.size, server, 53)) }
        upstream.soTimeout = 5_000
        var refusal: ByteArray? = null
        repeat(asked.size) {
            val packet = DatagramPacket(ByteArray(4096), 4096)
            if (runCatching { upstream.receive(packet) }.isFailure) return refusal
            val answer = packet.data.copyOf(packet.length)
            val fits = answer.size >= 12 && answer[0] == question[0] && answer[1] == question[1]
            if (!fits || packet.address !in asked) return@repeat
            val cut = answer[2].toInt() and 2 != 0
            if (cut) return askForLong(question, packet.address)
            // The server failed (2) or refused (5). Another one may know.
            if (answer[3].toInt() and 15 !in setOf(2, 5)) return answer
            refusal = answer
        }
        refusal
    }

    /** Asks again over TCP, because the answer did not fit into one packet. */
    private fun askForLong(question: ByteArray, server: InetAddress): ByteArray = Socket().use { upstream ->
        upstream.soTimeout = 2_500
        upstream.connect(InetSocketAddress(server, 53), 2_500)
        upstream.getOutputStream().write(byteArrayOf((question.size shr 8).toByte(), question.size.toByte()) + question)
        DataInputStream(upstream.getInputStream()).run { ByteArray(readUnsignedShort()).also(::readFully) }
    }

    private companion object {
        const val TAG = "MotrixDns"
        val FALLBACK: List<InetAddress> = listOf("1.1.1.1", "8.8.8.8").map(InetAddress::getByName)
    }
}

object Lan {
    /** The address that other devices on the same network can use. */
    @Suppress("DEPRECATION")
    fun address(context: Context): String? {
        val manager = context.system<ConnectivityManager>()
        return manager.allNetworks.firstNotNullOfOrNull { address(manager, it) }
    }

    /** Also for a VPN on top of it. */
    fun isWifi(type: NetworkCapabilities) =
        type.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || type.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    /** Null for mobile data and VPNs. */
    fun address(manager: ConnectivityManager, network: Network): String? {
        val type = manager.getNetworkCapabilities(network) ?: return null
        if (!isWifi(type) || type.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        return manager.getLinkProperties(network)?.linkAddresses?.map { it.address }?.filterIsInstance<Inet4Address>()?.firstOrNull()?.hostAddress
    }
}
