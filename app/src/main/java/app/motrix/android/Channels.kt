package app.motrix.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/** The kinds of notifications. The user can switch each of them off in the settings of Android. */
object Channels {
    const val STATUS = "status"
    const val DONE = "done"
    const val ERROR = "error"
    const val PAIRING = "pairing"

    /**
     * Android 13 and later ask whether the app may show notifications when it makes its first channel. They
     * only ask while the app is on the screen, so the service calls this, not an Application object before it.
     */
    fun create(context: Context) = context.system<NotificationManager>().createNotificationChannels(
        listOf(
            NotificationChannel(STATUS, context.getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
            NotificationChannel(DONE, context.getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(ERROR, context.getString(R.string.channel_error), NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(PAIRING, context.getString(R.string.channel_pairing), NotificationManager.IMPORTANCE_HIGH),
        ),
    )
}

/** A system service that every phone has. */
inline fun <reified T : Any> Context.system(): T = getSystemService(T::class.java) as T
