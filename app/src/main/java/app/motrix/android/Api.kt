package app.motrix.android

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.DataInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import android.util.Base64

/** Talks to the bundled server with the same requests as the web interface. */
class Api(private val port: Int, private val token: String) {
    val origin = "http://127.0.0.1:$port"

    private fun request(path: String, body: String?): HttpURLConnection =
        (URL(origin + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Origin", origin)
                outputStream.use { it.write(body.toByteArray()) }
            }
        }

    /** True once the server answers, also when the engine reported a problem. */
    fun isUp(): Boolean = try {
        val connection = request("/healthz", null)
        connection.responseCode
        connection.disconnect()
        true
    } catch (_: IOException) {
        false
    }

    private fun rpc(kind: String, name: String, args: List<Any?>): Any? {
        val channel = URLEncoder.encode(if (':' in name) name else "$kind:$name", "UTF-8")
        val connection = request("/rpc/$kind/$channel", JSONObject().put("args", JSONArray(args)).toString())
        try {
            if (connection.responseCode != 200) {
                val detail = connection.errorStream?.bufferedReader()?.readText().orEmpty()
                throw IOException("$name: HTTP ${connection.responseCode} ${detail.take(300)}")
            }
            val text = connection.inputStream.bufferedReader().readText()
            return if (text.isBlank()) null else JSONTokener(text).nextValue().takeUnless { it == JSONObject.NULL }
        } finally {
            connection.disconnect()
        }
    }

    fun query(name: String, vararg args: Any?) = rpc("query", name, args.toList())
    fun command(name: String, vararg args: Any?) = rpc("command", name, args.toList())

    /** Signs in and returns the session cookie for the web view. */
    fun signIn(): String {
        val connection = request("/rpc/auth/login", JSONObject().put("token", token).toString())
        try {
            if (connection.responseCode != 200) throw IOException("sign-in: HTTP ${connection.responseCode}")
            return connection.getHeaderField("Set-Cookie") ?: throw IOException("sign-in returned no session")
        } finally {
            connection.disconnect()
        }
    }

    /** Reads server events until the connection ends. */
    fun listen(onSocket: (Socket) -> Unit, onEvent: (channel: String, args: JSONArray) -> Unit) {
        Socket().use { socket ->
            onSocket(socket)
            socket.connect(InetSocketAddress("127.0.0.1", port), 3_000)
            // The server sends a heartbeat every 15 seconds.
            socket.soTimeout = 50_000
            val key = Base64.encodeToString(ByteArray(16).also(SecureRandom()::nextBytes), Base64.NO_WRAP)
            socket.getOutputStream().write(
                (
                    "GET /rpc/events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                        "Origin: $origin\r\nAuthorization: Bearer $token\r\n" +
                        "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: $key\r\n\r\n"
                    ).toByteArray(),
            )
            val input = DataInputStream(socket.getInputStream().buffered())
            var status: String? = null
            while (true) {
                val line = readLine(input)
                if (status == null) status = line
                if (line.isEmpty()) break
            }
            if (status?.contains(" 101 ") != true) throw IOException("events: $status")

            val message = java.io.ByteArrayOutputStream()
            while (true) {
                val head = input.readUnsignedByte()
                val second = input.readUnsignedByte()
                val length = when (val short = second and 0x7f) {
                    126 -> input.readUnsignedShort().toLong()
                    127 -> input.readLong()
                    else -> short.toLong()
                }
                if (length > MAX_FRAME) throw IOException("event of $length bytes")
                val payload = ByteArray(length.toInt()).also(input::readFully)
                when (head and 0x0f) {
                    8 -> return
                    9 -> socket.getOutputStream().write(clientFrame(10, payload))
                    0, 1 -> {
                        message.write(payload)
                        if (head and 0x80 != 0) {
                            val text = message.toString("UTF-8")
                            message.reset()
                            val frame = runCatching { JSONObject(text) }.getOrNull()
                            val args = frame?.optJSONArray("args")
                            if (args != null) onEvent(frame.optString("channel"), args)
                        }
                    }
                }
            }
        }
    }

    private fun readLine(input: DataInputStream): String {
        val line = StringBuilder()
        while (true) {
            val c = input.readUnsignedByte()
            if (c == '\n'.code) return line.toString().trimEnd('\r')
            if (line.length > 8192) throw IOException("header too long")
            line.append(c.toChar())
        }
    }

    private fun clientFrame(opcode: Int, payload: ByteArray): ByteArray {
        val mask = ByteArray(4).also(SecureRandom()::nextBytes)
        val masked = ByteArray(payload.size) { (payload[it].toInt() xor mask[it % 4].toInt()).toByte() }
        return byteArrayOf((0x80 or opcode).toByte(), (0x80 or payload.size).toByte()) + mask + masked
    }

    private companion object {
        const val MAX_FRAME = 32L shl 20
    }
}
