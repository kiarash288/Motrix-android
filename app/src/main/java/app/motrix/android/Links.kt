package app.motrix.android

import android.net.Uri

/** Something another app sent to Motrix. */
sealed interface Incoming {
    data class Navigate(val path: String) : Incoming
    data class Links(val text: String) : Incoming
    data object NewTorrent : Incoming
    data class Torrent(val uri: Uri) : Incoming
}

object Links {
    private val address = Regex("""(?:https?|ftp|sftp)://[^\s<>"']+|magnet:\?[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /** The download links in a shared text, one per line; null when there are none. */
    fun find(text: String): String? =
        address.findAll(text).map { it.value.trimEnd('.', ',', ';', ')', ']', '،', '؛') }.distinct().toList()
            .ifEmpty { null }?.joinToString("\n")

    /** The `motrix://` links that the desktop app documents in app-links.md. */
    fun parseDeepLink(uri: Uri): Incoming? {
        val segments = uri.pathSegments.filter { it.isNotEmpty() }
        val id = segments.firstOrNull()?.let(Uri::encode)
        return when (uri.host.orEmpty().lowercase()) {
            "" -> null
            "downloads" -> Incoming.Navigate("/downloads/" + (id?.lowercase()?.takeIf { it in FILTERS } ?: "all"))
            "task-list" -> Incoming.Navigate(
                "/downloads/" + when (val status = uri.getQueryParameter("status")?.lowercase()) {
                    null, "waiting" -> "active"
                    in FILTERS -> status
                    else -> "all"
                },
            )
            "settings", "preferences" -> Incoming.Navigate("/settings")
            "about" -> Incoming.Navigate("/settings/about")
            "new-task" -> Incoming.Links(uri.getQueryParameter("uri")?.let(::find).orEmpty())
            "new-bt-task" -> Incoming.NewTorrent
            "plugins" -> Incoming.Navigate(if (id == null) "/plugins" else "/plugins/$id")
            "tasks" -> Incoming.Navigate(if (id == null) "/downloads/all" else "/downloads/all?task=$id")
            else -> null
        }
    }

    private val FILTERS = setOf("all", "active", "completed", "error")
}
