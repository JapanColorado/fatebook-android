package dev.russell.fatebook.notification

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/**
 * The posted ready-to-resolve notifications, as far as the data layer needs
 * them: QuestionRepository retires a question's notification when the question
 * stops being due, without taking an Android dependency. Tests pass a recorder.
 */
interface DueNotifications {
    /**
     * [questionId] is no longer due (resolved, deleted or pushed back).
     * [remainingDue] is how many questions still are.
     */
    fun dismiss(questionId: String, remainingDue: Int)

    /** Remove every question notification, e.g. when the account changes. */
    fun dismissAll()
}

class PostedDueNotifications(private val context: Context) : DueNotifications {

    override fun dismiss(questionId: String, remainingDue: Int) {
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(NotificationHelper.notificationIdFor(questionId))
        // Last one gone? Drop the group summary too.
        if (remainingDue == 0) manager.cancel(NotificationHelper.RESOLVE_NOTIFICATION_ID)
    }

    override fun dismissAll() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications
            .filter { it.notification.group == NotificationHelper.GROUP_READY_TO_RESOLVE }
            .forEach { manager.cancel(it.id) }
        manager.cancel(NotificationHelper.RESOLVE_NOTIFICATION_ID)
        manager.cancel(NotificationHelper.SOON_NOTIFICATION_ID)
    }
}

@Module
@InstallIn(SingletonComponent::class)
object DueNotificationsModule {
    @Provides
    @Singleton
    fun provideDueNotifications(@ApplicationContext context: Context): DueNotifications =
        PostedDueNotifications(context)
}
