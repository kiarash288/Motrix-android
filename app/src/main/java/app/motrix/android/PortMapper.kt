package app.motrix.android

import android.util.Log
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.ByteBuffer

/**
 * Opens the BitTorrent ports on the home router with NAT-PMP or UPnP, as the
 * desktop app does. Call everything from one background thread.
 */
class PortMapper {
    data class Port(val number: Int, val udp: Boolean)

    private class Router(val control: URL, val service: String)

    private var router: Router? = null
    private var viaPmp: Inet4Address? = null
    private var mapped: List<Port> = emptyList()

    /** Returns true when the router accepted every port. */
    fun map(phone: Inet4Address, gateway: Inet4Address?, ports: List<Port>): Boolean {
        if (gateway != null && ports.all { pmp(gateway, it, LEASE_SECONDS) }) {
            viaPmp = gateway
            mapped = ports
            return true
        }
        val found = router ?: discover(phone)?.also { router = it } ?: return false
        // Some routers only know mappings without an end.
        val accepted = ports.filter { add(found, phone, it, LEASE_SECONDS) || add(found, phone, it, 0) }
        mapped = accepted
        if (accepted.isEmpty()) router = null
        return accepted.size == ports.size
    }

    private fun add(router: Router, phone: Inet4Address, port: Port, seconds: Int) = soap(
        router, "AddPortMapping",
        "NewRemoteHost" to "", "NewExternalPort" to port.number, "NewProtocol" to port.protocol,
        "NewInternalPort" to port.number, "NewInternalClient" to phone.hostAddress!!, "NewEnabled" to 1,
        "NewPortMappingDescription" to "Motrix", "NewLeaseDuration" to seconds,
    )

    fun unmap() {
        val gateway = viaPmp
        val found = router
        for (port in mapped) {
            if (gateway != null) pmp(gateway, port, 0)
            else if (found != null) {
                soap(found, "DeletePortMapping", "NewRemoteHost" to "", "NewExternalPort" to port.number, "NewProtocol" to port.protocol)
            }
        }
        reset()
    }

    /** Forgets the router, for a change of network. */
    fun reset() {
        router = null
        viaPmp = null
        mapped = emptyList()
    }

    private val Port.protocol get() = if (udp) "UDP" else "TCP"

    private fun pmp(gateway: Inet4Address, port: Port, seconds: Int): Boolean = try {
        DatagramSocket().use { socket ->
            socket.connect(gateway, 5351)
            socket.soTimeout = 400
            val operation = if (port.udp) 1 else 2
            val request = ByteBuffer.allocate(12).put(0).put(operation.toByte()).putShort(0)
                .putShort(port.number.toShort()).putShort(if (seconds == 0) 0 else port.number.toShort()).putInt(seconds).array()
            socket.send(DatagramPacket(request, request.size))
            val packet = DatagramPacket(ByteArray(32), 32)
            socket.receive(packet)
            val answer = ByteBuffer.wrap(packet.data, 0, packet.length)
            packet.length >= 16 && answer.get(1).toInt() and 0xff == 128 + operation && answer.getShort(2).toInt() == 0 &&
                (seconds == 0 || answer.getShort(10).toInt() and 0xffff == port.number)
        }
    } catch (_: Exception) {
        false
    }

    private fun discover(phone: Inet4Address): Router? {
        val group = InetSocketAddress(InetAddress.getByName("239.255.255.250"), 1900)
        try {
            DatagramSocket(InetSocketAddress(phone, 0)).use { socket ->
                for (type in listOf("urn:schemas-upnp-org:device:InternetGatewayDevice:1", "urn:schemas-upnp-org:device:InternetGatewayDevice:2")) {
                    val search = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $type\r\n\r\n".toByteArray()
                    repeat(2) { socket.send(DatagramPacket(search, search.size, group)) }
                }
                val end = System.currentTimeMillis() + 3_000
                while (System.currentTimeMillis() < end) {
                    socket.soTimeout = (end - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                    val packet = DatagramPacket(ByteArray(2048), 2048)
                    socket.receive(packet)
                    val location = String(packet.data, 0, packet.length).lines()
                        .firstOrNull { it.startsWith("location:", ignoreCase = true) }?.substringAfter(':')?.trim() ?: continue
                    val url = URL(location)
                    // Only the device that answered may describe itself.
                    if (url.protocol != "http" || InetAddress.getByName(url.host) != packet.address) continue
                    describe(url)?.let { return it }
                }
            }
        } catch (error: Exception) {
            Log.i(TAG, "no UPnP router: ${error.message}")
        }
        return null
    }

    private fun describe(url: URL): Router? {
        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        return try {
            connection.inputStream.use(::findService)?.let { (service, control) -> Router(URL(url, control), service) }
                ?.takeIf { it.control.host == url.host }
        } finally {
            connection.disconnect()
        }
    }

    private fun findService(input: InputStream): Pair<String, String>? {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(input, null)
        var tag = ""
        var type = ""
        while (true) {
            when (parser.next()) {
                XmlPullParser.END_DOCUMENT -> return null
                XmlPullParser.START_TAG -> tag = parser.name
                XmlPullParser.END_TAG -> tag = ""
                XmlPullParser.TEXT -> when (tag) {
                    "serviceType" -> type = parser.text.trim()
                    "controlURL" -> if (":WANIPConnection:" in type || ":WANPPPConnection:" in type) return type to parser.text.trim()
                }
            }
        }
    }

    private fun soap(router: Router, action: String, vararg fields: Pair<String, Any>): Boolean = try {
        val body = fields.joinToString("") { (name, value) -> "<$name>$value</$name>" }
        val envelope = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"${router.service}\">" +
            "$body</u:$action></s:Body></s:Envelope>"
        val connection = router.control.openConnection() as HttpURLConnection
        connection.connectTimeout = 3_000
        connection.readTimeout = 5_000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        connection.setRequestProperty("SOAPAction", "\"${router.service}#$action\"")
        connection.outputStream.use { it.write(envelope.toByteArray()) }
        val ok = connection.responseCode == 200
        connection.disconnect()
        ok
    } catch (_: Exception) {
        false
    }

    companion object {
        private const val TAG = "MotrixPorts"
        const val LEASE_SECONDS = 7200
    }
}
