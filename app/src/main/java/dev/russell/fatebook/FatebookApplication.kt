package dev.russell.fatebook

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.sync.SyncWorker
import dev.russell.fatebook.notification.ReminderScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class FatebookApplication : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var reminderScheduler: ReminderScheduler

    @Inject
    lateinit var userPreferences: UserPreferences

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        // First thing: the main thread will want the API key within a few
        // frames, and opening the encrypted store is the slow part of that.
        CoroutineScope(Dispatchers.IO).launch { runCatching { userPreferences.warmUp() } }
        createNotificationChannels()
        // Drain any mutations queued in a previous session. The worker has a
        // NetworkType.CONNECTED constraint, so it'll just wait if offline.
        SyncWorker.enqueue(this)
        CoroutineScope(Dispatchers.IO).launch { reminderScheduler.ensureArmed() }
    }

    private fun createNotificationChannels() {
        val reminderChannel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.notification_channel_description)
        }
        val resolveChannel = NotificationChannel(
            RESOLVE_CHANNEL_ID,
            getString(R.string.resolve_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.resolve_channel_description)
        }
        val soonChannel = NotificationChannel(
            SOON_CHANNEL_ID,
            getString(R.string.soon_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = getString(R.string.soon_channel_description)
        }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannels(listOf(reminderChannel, resolveChannel, soonChannel))
    }

    companion object {
        const val CHANNEL_ID = "daily_reminder"
        const val RESOLVE_CHANNEL_ID = "ready_to_resolve"
        const val SOON_CHANNEL_ID = "resolving_soon"
    }
}
