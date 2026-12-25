package app.motrix.android

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Installs yt-dlp from its official releases, checked against their digests. */
class YtDlp(private val runtime: Runtime) {
    val installed get() = runtime.ytDlp.exists()

    fun install(onProgress: (percent: Int) -> Unit) {
        val sums = open("SHA2-256SUMS").run {
            try {
                inputStream.bufferedReader().readText()
            } finally {
                disconnect()
            }
        }
        val expected = sums.lines().map { it.split(Regex("\\s+")) }.firstOrNull { it.size == 2 && it[1] == runtime.ytDlpAsset }?.get(0)
            ?: throw IOException("no digest for ${runtime.ytDlpAsset}")
        val part = File(runtime.ytDlp.path + ".part")
        part.parentFile!!.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val connection = open(runtime.ytDlpAsset)
        try {
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(1 shl 16)
                    var count = 0L
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        digest.update(buffer, 0, n)
                        count += n
                        if (total > 0) onProgress((count * 100 / total).toInt())
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expected, ignoreCase = true)) throw IOException("digest mismatch")
            if (!part.setExecutable(true) || !part.renameTo(runtime.ytDlp)) throw IOException("cannot save ${runtime.ytDlp}")
        } finally {
            connection.disconnect()
            part.delete()
        }
    }

    /** Turns on web video downloads in Motrix. */
    fun enable(api: Api) {
        api.command("updateSettings", JSONObject().put("media", JSONObject().put("ytdlpEnabled", true)))
    }

    private fun open(asset: String): HttpURLConnection {
        val connection = URL("https://github.com/yt-dlp/yt-dlp/releases/latest/download/$asset").openConnection() as HttpURLConnection
        connection.connectTimeout = 15_000
        connection.readTimeout = 30_000
        if (connection.responseCode != 200) throw IOException("$asset: HTTP ${connection.responseCode}")
        return connection
    }
}
