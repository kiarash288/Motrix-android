package app.motrix.android

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.system.Os
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipInputStream

/** The bundled Motrix server: its files, its environment and its command line. */
class Runtime(private val context: Context) {
    private val libs = File(context.applicationInfo.nativeLibraryDir)
    private val app = File(context.filesDir, "runtime")
    private val libraryPath = File(context.filesDir, "lib")
    private val home = File(context.filesDir, "home")
    private val bin = File(home, "bin")
    private val data = File(context.filesDir, "data")
    private val temp = File(context.cacheDir, "motrix")
    private val arm = libs.name.startsWith("arm")

    val networkFile = File(context.filesDir, "network.json")
    val log = File(context.filesDir, "server.log")

    private val loader = File(libraryPath, if (arm) "ld-musl-aarch64.so.1" else "ld-musl-x86_64.so.1")

    /** Unpacks the server after an install or update, and renews the links. */
    fun prepare() {
        for (dir in listOf(libraryPath, bin, data, temp)) dir.mkdirs()
        val wanted = context.assets.open("runtime.id").bufferedReader().readText().trim()
        val stamp = File(app, ".id")
        if (!stamp.exists() || stamp.readText() != wanted) {
            app.deleteRecursively()
            unzip()
            stamp.writeText(wanted)
        }
        // The library directory moves with every update of the app.
        link("libstdcxx.so", File(libraryPath, "libstdc++.so.6"))
        link("libgcc.so", File(libraryPath, "libgcc_s.so.1"))
        link("libzlib.so", File(libraryPath, "libz.so.1"))
        link("liblauncher.so", File(bin, "node"))
        val addon = if (arm) "linuxmusl-arm64.node" else "linuxmusl-x64.node"
        link("libbettersqlite3.so", File(app, "node_modules/better-sqlite3/prebuilds/$addon"))
        // yt-dlp only accepts a loader whose own file name starts with "ld-".
        val bundled = File(libs, "libmusl.so")
        if (!loader.exists() || !loader.readBytes().contentEquals(bundled.readBytes())) {
            loader.delete()
            bundled.copyTo(loader)
        }
        loader.setExecutable(true)
    }

    private fun unzip() {
        val root = app.canonicalPath + File.separator
        ZipInputStream(context.assets.open("runtime.zip").buffered(1 shl 16)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = File(app, entry.name)
                check(file.canonicalPath.startsWith(root) || entry.isDirectory) { "bad entry ${entry.name}" }
                if (entry.isDirectory) {
                    file.mkdirs()
                } else {
                    file.parentFile!!.mkdirs()
                    file.outputStream().use { zip.copyTo(it, 1 shl 16) }
                }
            }
        }
    }

    private fun link(library: String, at: File) {
        val target = File(libs, library).path
        if (runCatching { Os.readlink(at.path) }.getOrNull() == target) return
        at.delete()
        Os.symlink(target, at.path)
    }

    fun start(port: Int, dnsPort: Int, prefs: Prefs): Process {
        val saveFolder = saveFolder(context)
        val lan = prefs.lanAccess
        if (log.length() > 0) log.renameTo(File(log.path + ".old"))
        val builder = ProcessBuilder(
            File(libs, "libmusl.so").path,
            "--library-path", libraryPath.path,
            "--preload", File(libs, "libshim.so").path,
            File(libs, "libnode.so").path,
            // Phones have less memory to spare than a computer.
            "--max-old-space-size=384",
            "--require", File(app, "preload.cjs").path,
            File(app, "dist/server/index.mjs").path,
        )
        builder.directory(data)
        builder.redirectErrorStream(true)
        builder.redirectOutput(log)
        builder.environment().apply {
            clear()
            put("HOME", home.path)
            put("PATH", "${bin.path}:/system/bin")
            put("TMPDIR", temp.path)
            put("TZ", TimeZone.getDefault().id)
            put("LANG", context.resources.configuration.locales[0].toLanguageTag())
            put("NODE_ENV", "production")
            put("LOG_LEVEL", "info")
            put("UV_USE_IO_URING", "0")
            put("PORT", port.toString())
            put("MOTRIX_DATA_DIR", data.path)
            put("MOTRIX_TEMP_DIR", temp.path)
            put("MOTRIX_PLUGIN_DIR", File(data, "plugins").path)
            put("MOTRIX_EXTRA_DIR", File(app, "extra").path)
            put("MOTRIX_ARIA2_BIN", File(libs, "libaria2c.so").path)
            put("MOTRIX_FINALIZE_FS_BIN", File(libs, "libfinalizefs.so").path)
            put("MOTRIX_DEFAULT_SAVE_DIR", saveFolder)
            put("MOTRIX_ALLOWED_SAVE_DIRS", allowedRoots(context).joinToString(":"))
            put("MOTRIX_RENDERER_DIR", File(app, "dist/renderer-web").path)
            put("MOTRIX_BUILTIN_PLUGIN_DIR", File(app, "builtin-plugins").path)
            put("MOTRIX_HOST_LANGUAGE", context.resources.configuration.locales[0].toLanguageTag())
            put("MOTRIX_OPERATOR_TOKEN", prefs.token)
            // For the Motrix extension in a browser on this phone, or on a computer when "lan" is on.
            put("MOTRIX_MDXP_PORT", EXTENSION_PORT.toString())
            put("MOTRIX_REMOTE_EXTENSION_ENABLED", "true")
            put("MOTRIX_REMOTE_EXTENSION_PUBLIC_URL", "ws://127.0.0.1:$EXTENSION_PORT")
            put("MOTRIX_ALLOW_INSECURE_OPERATOR_HTTP", "true")
            put("MOTRIX_ANDROID_DNS", "127.0.0.1:$dnsPort")
            put("MOTRIX_ANDROID_NETWORK_FILE", networkFile.path)
            put("MOTRIX_ANDROID_LOADER", loader.path)
            put("MOTRIX_ANDROID_LIBRARY_PATH", libraryPath.path)
            put("MOTRIX_ANDROID_SHIM", File(libs, "libshim.so").path)
            put("MOTRIX_ANDROID_NODE", File(bin, "node").path)
            put("MOTRIX_ANDROID_NODE_BINARY", File(libs, "libnode.so").path)
            put("MOTRIX_ANDROID_WATCH_STDIN", "1")
            if (Build.VERSION.SDK_INT >= 31) {
                // The colour of the wallpaper, for the "System" accent colour.
                val accent = context.getColor(android.R.color.system_accent1_500) and 0xffffff
                put("MOTRIX_ANDROID_ACCENT", String.format(Locale.ROOT, "#%06x", accent))
            }
            if (lan) {
                put("MOTRIX_ANDROID_LAN", "1")
                put("MOTRIX_MDXP_HOST", "0.0.0.0")
            }
        }
        return builder.start()
    }

    companion object {
        const val EXTENSION_PORT = 16801

        fun hasStorageAccess(context: Context) =
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

        /** Everywhere the user may save. Memory cards only allow the app's own folder. */
        @Suppress("DEPRECATION")
        fun allowedRoots(context: Context): List<String> {
            val own = context.getExternalFilesDirs(null).filterNotNull().map { it.path }
            return if (hasStorageAccess(context)) listOf(Environment.getExternalStorageDirectory().path) + own.drop(1)
            else own.ifEmpty { listOf(context.filesDir.path + "/downloads") }
        }

        @Suppress("DEPRECATION")
        fun saveFolder(context: Context): String {
            val folder = if (hasStorageAccess(context)) {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Motrix")
            } else {
                File(allowedRoots(context).first())
            }
            folder.mkdirs()
            return folder.path
        }
    }
}
