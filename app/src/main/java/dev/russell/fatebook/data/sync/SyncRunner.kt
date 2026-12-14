package dev.russell.fatebook.data.sync

import dev.russell.fatebook.data.local.PendingMutationDao
import dev.russell.fatebook.data.local.PendingMutationEntity
import dev.russell.fatebook.data.local.QuestionDao
import dev.russell.fatebook.data.local.QuestionEntity
import dev.russell.fatebook.data.local.Transactor
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.remote.FatebookApi
import dev.russell.fatebook.data.repository.QuestionRepository
import dev.russell.fatebook.widget.WidgetRefresher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pure-Kotlin core of [SyncWorker] — extracted so it's testable on JVM without
 * a WorkManager runtime. Worker's [doWork] just delegates here.
 */
@Singleton
class SyncRunner @Inject constructor(
    private val api: FatebookApi,
    private val dao: PendingMutationDao,
    private val questionDao: QuestionDao,
    private val repository: QuestionRepository,
    private val transactor: Transactor,
    private val enqueuer: MutationEnqueuer,
    private val prefs: UserPreferences,
    private val widgetRefresher: WidgetRefresher,
) {
    enum class Outcome { SUCCESS, RETRY }

    /** Map populated when a CREATE_QUESTION resolves to its server id. */
    private val tempIdToRealId = mutableMapOf<String, String>()

    suspend fun run(): Outcome {
        val apiKey = prefs.apiKey ?: return Outcome.SUCCESS
        dao.resetInFlight()
        tempIdToRealId.clear()

        // Drain, refresh, then look again: a mutation queued while the refresh is
        // on the wire is sent now rather than by the run appended behind this one
        // (see SyncWorker), and the cache is refreshed after it too.
        while (true) {
            val drainedAny = drainQueue(apiKey) ?: return Outcome.RETRY
            if (!drainedAny) break
            // Refresh once per drain so the local cache reflects any side effects
            // of the API calls (server-canonical forecasts, comments, etc.).
            // Best-effort: a refresh failure shouldn't fail the worker.
            runCatching { repository.refresh() }
            // Synced mutations may have changed the ready-to-resolve count.
            runCatching { widgetRefresher.refresh() }
        }
        return Outcome.SUCCESS
    }

    /**
     * Replay queued mutations in order until none are left. Returns whether any
     * was processed, or null when the run should stop and be retried later.
     */
    private suspend fun drainQueue(apiKey: String): Boolean? {
        var drainedAny = false

        while (true) {
            // A stopping worker leaves between mutations, never halfway through one.
            currentCoroutineContext().ensureActive()
            val next = dao.nextPending() ?: break
            dao.markInFlight(next.id)

            val questionId = remap(next.questionLocalId)
            try {
                when (next.type) {
                    PendingMutationEntity.TYPE_CREATE_QUESTION ->
                        syncCreate(next)
                    PendingMutationEntity.TYPE_ADD_FORECAST -> {
                        val payload = enqueuer.decodeForecast(next.payloadJson)
                        sendThenRemove(next.id) {
                            api.addForecast(questionId, payload.forecast, apiKey, payload.optionId)
                        }
                    }
                    PendingMutationEntity.TYPE_RESOLVE -> {
                        val payload = enqueuer.decodeResolve(next.payloadJson)
                        sendThenRemove(next.id) {
                            api.resolveQuestion(
                                questionId = questionId,
                                resolution = payload.resolution,
                                apiKey = apiKey,
                                questionType = payload.questionType,
                                optionId = payload.optionId,
                            )
                        }
                    }
                    PendingMutationEntity.TYPE_EDIT -> {
                        val payload = enqueuer.decodeEdit(next.payloadJson)
                        sendThenRemove(next.id) {
                            api.editQuestion(
                                questionId = questionId,
                                title = payload.title,
                                resolveBy = payload.resolveByEpochMs?.toIsoLocalDate(),
                                notes = payload.notes,
                                apiKey = apiKey,
                            )
                        }
                    }
                    PendingMutationEntity.TYPE_DELETE -> {
                        sendThenRemove(next.id) { api.deleteQuestion(questionId) }
                    }
                    PendingMutationEntity.TYPE_SET_SHARED -> {
                        val payload = enqueuer.decodeSetShared(next.payloadJson)
                        sendThenRemove(next.id) {
                            api.setSharedPublicly(
                                questionId = questionId,
                                sharedPublicly = payload.sharedPublicly,
                                unlisted = payload.unlisted,
                                apiKey = apiKey,
                            )
                        }
                    }
                    PendingMutationEntity.TYPE_ADD_COMMENT -> {
                        val payload = enqueuer.decodeAddComment(next.payloadJson)
                        sendThenRemove(next.id) { api.addComment(questionId, payload.comment, apiKey) }
                    }
                    else -> {
                        dao.markErrored(next.id, "Unknown type: ${next.type}")
                    }
                }
                drainedAny = true
            } catch (e: CancellationException) {
                // A stopped sync is not a failed mutation. The row stays IN_FLIGHT
                // and the next run resets it.
                throw e
            } catch (e: IOException) {
                dao.markPending(next.id)
                return null
            } catch (e: HttpException) {
                val nextAttempt = next.attemptCount + 1
                if (nextAttempt >= MAX_HTTP_ATTEMPTS) {
                    dao.markErrored(next.id, "HTTP ${e.code()}: ${e.message()}")
                } else {
                    dao.markPendingAfterAttempt(next.id, "HTTP ${e.code()}: ${e.message()}")
                    return null
                }
            } catch (e: Exception) {
                dao.markErrored(next.id, e.message)
            }
        }
        return drainedAny
    }

    /**
     * Make [call] and then take the mutation off the queue, as one step that
     * cancellation cannot split. WorkManager stops the worker when the network
     * drops or the system needs the slot; if that landed between the server
     * accepting the request and the row being removed, the next run would send
     * the same mutation again (a comment posted twice, a second "resolve" or
     * "delete" that the server rejects and that then shows as a sync issue).
     * The request itself is bounded by the HTTP client's timeouts.
     */
    private suspend fun sendThenRemove(mutationId: Long, call: suspend () -> Unit) =
        withContext(NonCancellable) {
            call()
            dao.delete(mutationId)
        }

    /**
     * Send a queued create, then swap the local row for the server's.
     *
     * A create must reach the server exactly once, but a send can succeed
     * without us ever seeing the reply, and the step after a successful send
     * (finding the new row) can fail on its own. So progress is written back
     * into the queued row as it happens (see [CreateQuestionPayload]) and a retry
     * picks up from there instead of sending again.
     *
     * What does NOT count as "already sent" is another question that merely has
     * the same title: two predictions the user entered separately must both
     * exist.
     */
    private suspend fun syncCreate(mutation: PendingMutationEntity) {
        var payload = enqueuer.decodeCreate(mutation.payloadJson)
        // Server rows other creates in this run have already been matched to.
        val claimed = tempIdToRealId.values.toSet()
        var realRow: QuestionEntity? = null

        if (payload.serverUrl == null) {
            val known = payload.knownSameTitleIds
            if (known != null) {
                // Sent before, outcome unknown. If that send landed, the server
                // now has a question with this title that wasn't there before.
                repository.refresh()
                realRow = questionDao.findNonLocalByTitle(payload.title)
                    .firstOrNull { it.id !in known && it.id !in claimed }
            } else if (mutation.attemptCount > 0) {
                // Queued and tried by a version that kept no record of the send:
                // fall back to its title-and-time match.
                realRow = questionDao.findCreatedNear(
                    title = payload.title,
                    aroundEpochMs = mutation.createdAtEpochMs,
                    windowMs = CREATE_MATCH_WINDOW_MS,
                )
            }
            if (realRow == null) {
                if (known == null) {
                    payload = payload.copy(
                        knownSameTitleIds = questionDao.findNonLocalByTitle(payload.title).map { it.id },
                    )
                    dao.updatePayload(mutation.id, enqueuer.encodeCreate(payload))
                }
                // Send and record as one step: once the server has the question,
                // the row must say so even if the worker is being stopped.
                payload = withContext(NonCancellable) {
                    val url = api.createQuestion(
                        payload.title,
                        payload.resolveByEpochMs.toIsoLocalDate(),
                        payload.forecast,
                        payload.tags.takeIf { it.isNotEmpty() },
                    )
                    payload.copy(serverUrl = url).also {
                        dao.updatePayload(mutation.id, enqueuer.encodeCreate(it))
                    }
                }
            }
        }

        if (realRow == null) {
            val url = payload.serverUrl!!
            repository.refresh()

            // Find the server row through tiered fallbacks. Url-id parsing is the
            // most reliable; everything below it is a defensive backup in case the
            // URL format ever changes.
            val parsedId = extractServerIdFromUrl(url)
            val known = payload.knownSameTitleIds.orEmpty()
            realRow = (parsedId?.let { questionDao.getById(it) })
                ?: questionDao.findByUrl(url.trim().removeSuffix("/"))
                ?: questionDao.findNonLocalByTitle(payload.title)
                    .firstOrNull { it.id !in known && it.id !in claimed }
                ?: questionDao.findMostRecentNonLocalNear(
                    aroundEpochMs = mutation.createdAtEpochMs,
                    windowMs = CREATE_MATCH_WINDOW_MS,
                )?.takeIf { it.id !in claimed }
                ?: run {
                    val recent = questionDao.recentNonLocal(5).joinToString { "${it.id}|${it.url}" }
                    throw IllegalStateException(
                        "createQuestion succeeded (url=$url, parsedId=$parsedId) but no server row matched. " +
                            "Recent cache: [$recent]",
                    )
                }
        }
        val serverId = realRow.id

        // The server row is already in the cache from refresh(). Drop the local-id
        // row (FK CASCADE removes its child forecasts/comments) and remap any
        // queued follow-up mutations to point at the server id.
        //
        // We deliberately DON'T try to rename the local-id row to the server id
        // here — the server row already exists at that PK and renaming would
        // hit a UNIQUE constraint. Any locally-added forecasts on the local id
        // already have their own ADD_FORECAST mutations queued; those will run
        // next (now retargeted to the server id) and push the data server-side.
        transactor.transact {
            questionDao.deleteById(mutation.questionLocalId)
            dao.rewriteQuestionId(mutation.questionLocalId, serverId)
            dao.delete(mutation.id)
        }
        tempIdToRealId[mutation.questionLocalId] = serverId
        // Screens still holding the temp id keep working through the repository.
        repository.noteCreated(mutation.questionLocalId, serverId)
    }

    private fun remap(questionLocalId: String): String =
        tempIdToRealId[questionLocalId] ?: questionLocalId

    private fun Long.toIsoLocalDate(): String =
        java.time.Instant.ofEpochMilli(this)
            .atZone(ZoneOffset.UTC)
            .toLocalDate()
            .format(DateTimeFormatter.ISO_LOCAL_DATE)

    companion object {
        const val MAX_HTTP_ATTEMPTS = 5
        const val CREATE_MATCH_WINDOW_MS = 5L * 60 * 1000

        /**
         * Extract the question id from a Fatebook URL. URLs look like
         * `https://fatebook.io/q/<slug>--<cuid>`. Returns null if no `--`
         * separator is present or the trailing portion doesn't look like an id.
         */
        internal fun extractServerIdFromUrl(url: String): String? {
            val trimmed = url.trim().removeSuffix("/")
            val tail = trimmed.substringAfterLast("--", missingDelimiterValue = "")
            return tail.takeIf {
                it.isNotBlank() &&
                    !it.contains('/') &&
                    !it.contains(' ') &&
                    it.length in 8..40 &&
                    it.all { c -> c.isLetterOrDigit() }
            }
        }
    }
}
