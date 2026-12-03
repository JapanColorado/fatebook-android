package dev.russell.fatebook.data.sync

import android.content.Context
import androidx.work.ExistingWorkPolicy
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Indirection over [SyncWorker.enqueue] so the repository can request a sync
 * without depending on WorkManager directly. Tests substitute a no-op or
 * recording fake; production schedules a one-time worker.
 */
fun interface SyncScheduler {
    fun schedule()
}

/**
 * Keeps the number of sync runs waiting behind the current one at one.
 *
 * A request is only worth enqueueing if no run has been requested since the
 * last one started: a run that hasn't started yet will read the queue after
 * this mutation was written, so it covers it. Once a run starts, the next
 * mutation needs a run of its own, because the running one may already have
 * finished with the queue.
 */
@Singleton
class SyncRequestGate @Inject constructor() {
    private val runRequested = AtomicBoolean(false)

    /** True when the caller should enqueue a run; false when one is already waiting. */
    fun shouldEnqueue(): Boolean = runRequested.compareAndSet(false, true)

    /** Called by the worker before it first reads the queue. */
    fun onRunStarted() {
        runRequested.set(false)
    }
}

@Singleton
class WorkManagerSyncScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val gate: SyncRequestGate,
) : SyncScheduler {
    override fun schedule() {
        if (gate.shouldEnqueue()) {
            SyncWorker.enqueue(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
object SyncSchedulerModule {
    @Provides
    @Singleton
    fun provideSyncScheduler(impl: WorkManagerSyncScheduler): SyncScheduler = impl
}
