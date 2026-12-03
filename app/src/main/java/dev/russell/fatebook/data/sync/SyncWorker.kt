package dev.russell.fatebook.data.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * WorkManager wrapper around [SyncRunner]. Triggered after every enqueue and on
 * app start; the [Constraints] make sure it only runs when the device has
 * connectivity, so the inner runner usually only sees real network blips.
 *
 * A request made while a run is in progress must not be dropped: that run may
 * already have looked at the queue for the last time. So a new mutation appends
 * a run behind the current one ([ExistingWorkPolicy.APPEND_OR_REPLACE]), and
 * [SyncRequestGate] keeps that to one waiting run however many mutations arrive.
 */
@HiltWorker
class SyncWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val runner: SyncRunner,
    private val gate: SyncRequestGate,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Before the queue is read: anything queued from here on asks for its own run.
        gate.onRunStarted()
        return try {
            when (runner.run()) {
                SyncRunner.Outcome.SUCCESS -> Result.success()
                SyncRunner.Outcome.RETRY -> Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // An exception out of doWork is a FAILURE, and a failed run cancels
            // the runs appended behind it, taking with them the sync a later
            // change is counting on. Nothing here is beyond retrying (the runner
            // already parks mutations the server rejects), so back off instead.
            Result.retry()
        }
    }

    companion object {
        const val WORK_NAME = "fatebook_sync"

        /**
         * [policy]: KEEP for "make sure a sync is on its way" (app start), where
         * any existing run will do. A new mutation passes APPEND_OR_REPLACE.
         */
        fun enqueue(context: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                policy,
                request,
            )
        }
    }
}
