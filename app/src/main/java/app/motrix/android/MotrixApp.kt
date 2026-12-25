package app.motrix.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

class MotrixApp : Application() {
    override fun onCreate() {
        super.onCreate()
        system<NotificationManager>().createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_STATUS, getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) },
                NotificationChannel(CHANNEL_DONE, getString(R.string.channel_done), NotificationManager.IMPORTANCE_DEFAULT),
                NotificationChannel(CHANNEL_ERROR, getString(R.string.channel_error), NotificationManager.IMPORTANCE_DEFAULT),
            ),
        )
    }

    companion object {
        const val CHANNEL_STATUS = "status"
        const val CHANNEL_DONE = "done"
        const val CHANNEL_ERROR = "error"
    }
}

/** A system service that every phone has. */
inline fun <reified T : Any> Context.system(): T = getSystemService(T::class.java) as T
