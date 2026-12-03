package dev.russell.fatebook.testutil

import dev.russell.fatebook.notification.DueNotifications

/** Records which question notifications were retired. */
class FakeDueNotifications : DueNotifications {
    /** questionId to the remaining-due count passed with it. */
    val dismissed = mutableListOf<Pair<String, Int>>()
    var dismissAllCount = 0
        private set

    override fun dismiss(questionId: String, remainingDue: Int) {
        dismissed += questionId to remainingDue
    }

    override fun dismissAll() {
        dismissAllCount++
    }
}

object NoDueNotifications : DueNotifications {
    override fun dismiss(questionId: String, remainingDue: Int) = Unit
    override fun dismissAll() = Unit
}
