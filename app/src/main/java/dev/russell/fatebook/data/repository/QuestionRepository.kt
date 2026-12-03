package dev.russell.fatebook.data.repository

import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import dev.russell.fatebook.data.local.CommentDao
import dev.russell.fatebook.data.local.CommentEntity
import dev.russell.fatebook.data.local.ForecastDao
import dev.russell.fatebook.data.local.ForecastEntity
import dev.russell.fatebook.data.local.OptionDao
import dev.russell.fatebook.data.local.OptionEntity
import dev.russell.fatebook.data.local.PendingMutationDao
import dev.russell.fatebook.data.local.PendingMutationEntity
import dev.russell.fatebook.data.local.QuestionDao
import dev.russell.fatebook.data.local.QuestionEntity
import dev.russell.fatebook.data.local.Transactor
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.remote.FatebookApi
import dev.russell.fatebook.data.remote.dto.CommentDto
import dev.russell.fatebook.data.remote.dto.ForecastDto
import dev.russell.fatebook.data.remote.dto.QuestionDto
import dev.russell.fatebook.data.sync.AddCommentPayload
import dev.russell.fatebook.data.sync.AddForecastPayload
import dev.russell.fatebook.data.sync.CreateQuestionPayload
import dev.russell.fatebook.data.sync.EditPayload
import dev.russell.fatebook.data.sync.MutationEnqueuer
import dev.russell.fatebook.data.sync.ResolvePayload
import dev.russell.fatebook.data.sync.SetSharedPayload
import dev.russell.fatebook.data.sync.SyncScheduler
import dev.russell.fatebook.domain.model.Comment
import dev.russell.fatebook.domain.model.Forecast
import dev.russell.fatebook.domain.model.McResolution
import dev.russell.fatebook.domain.model.Question
import dev.russell.fatebook.domain.model.QuestionOption
import dev.russell.fatebook.domain.model.QuestionType
import dev.russell.fatebook.domain.model.Resolution
import dev.russell.fatebook.notification.DueNotifications
import dev.russell.fatebook.di.DefaultDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * SQLite binds one host parameter per element of an `IN (:ids)` list, and the
 * limit is 999 on Android < 14 — chunk every id list below it.
 */
private const val SQLITE_MAX_BIND_ARGS = 900

/** Outcome of [QuestionRepository.checkApiKey]. */
sealed interface ApiKeyCheck {
    data object Valid : ApiKeyCheck

    /** Fatebook answered and did not accept the key. */
    data object Rejected : ApiKeyCheck

    /** No answer at all: offline, DNS failure, timeout. */
    data object NoConnection : ApiKeyCheck

    /** Fatebook answered, but with a rate limit or an outage rather than a verdict. */
    data class ServerError(val code: Int) : ApiKeyCheck
}

@Singleton
class QuestionRepository @Inject constructor(
    private val api: FatebookApi,
    private val dao: QuestionDao,
    private val forecastDao: ForecastDao,
    private val commentDao: CommentDao,
    private val pendingDao: PendingMutationDao,
    private val prefs: UserPreferences,
    private val optionDao: OptionDao,
    private val transactor: Transactor,
    private val enqueuer: MutationEnqueuer,
    private val syncScheduler: SyncScheduler,
    private val dueNotifications: DueNotifications,
    moshi: Moshi,
    @DefaultDispatcher private val defaultDispatcher: CoroutineDispatcher,
) {
    // Written by whichever thread finishes a fetch (the feed on Main, SyncWorker
    // on a worker thread) and read from Main by hasMore()/loadMore().
    @Volatile
    private var nextCursor: Int? = null

    /**
     * Temp ids (`local-…`) of questions this process has seen created on the
     * server, mapped to their server ids. When the create syncs, the temp row is
     * replaced by the server's, but a screen opened before that (the detail
     * sheet, a notification) still holds the temp id; without this its next
     * change would be written against a row that no longer exists and fail.
     * In memory only: such a screen doesn't outlive the process either.
     */
    private val createdIds = ConcurrentHashMap<String, String>()

    /** [SyncRunner] reports that the question known as [localId] is now [serverId]. */
    fun noteCreated(localId: String, serverId: String) {
        createdIds[localId] = serverId
    }

    /** The id [questionId] goes by now. */
    private fun liveId(questionId: String): String = createdIds[questionId] ?: questionId

    private val tagsAdapter = moshi.adapter<List<String>>(
        Types.newParameterizedType(List::class.java, String::class.java),
    )

    /**
     * Join question entities with their options. Binary questions have no option
     * rows, so for a binary-only cache the joined output is identical on both
     * source emissions — distinctUntilChanged collapses those.
     */
    private fun Flow<List<QuestionEntity>>.joinOptions(): Flow<List<Question>> =
        combine(optionDao.observeAll()) { entities, options ->
            val optionsByQuestion = options.groupBy { it.questionId }
            entities.map { it.toDomain(optionsByQuestion[it.id].orEmpty()) }
        }.distinctUntilChanged()
            // The groupBy + per-entity mapping + deep list equality above must not
            // run on the collector's (Main) dispatcher.
            .flowOn(defaultDispatcher)

    /** Observe cached questions, mapped to domain models. */
    fun observeActive(): Flow<List<Question>> =
        dao.observeActive().joinOptions()

    /**
     * Today's date (device zone) as the UTC-midnight instant the API stores
     * resolve-by dates as — the cut-off for "ready to resolve".
     */
    private fun todayUtcMs(): Long =
        LocalDate.now().atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    fun observeReadyToResolve(): Flow<List<Question>> =
        dao.observeReadyToResolve(todayUtcMs()).joinOptions()

    /**
     * How many questions are ready to resolve. "Today" is read when collection
     * starts, not when this is called, so a long-lived holder (a ViewModel that
     * outlives midnight) gets the right day each time it resubscribes.
     */
    fun observeReadyToResolveCount(): Flow<Int> = flow {
        emitAll(dao.observeReadyToResolveCount(todayUtcMs()))
    }.distinctUntilChanged()

    /** How many questions are unresolved. */
    fun observeActiveCount(): Flow<Int> = dao.observeActiveCount().distinctUntilChanged()

    suspend fun countReadyToResolve(): Int = dao.countReadyToResolve(todayUtcMs())

    suspend fun getReadyToResolve(): List<Question> =
        observeReadyToResolve().first()

    /**
     * Unresolved questions whose resolve-by date is within the next [withinDays]
     * days (exclusive of today, inclusive of today + [withinDays]).
     */
    fun observeResolvingSoon(withinDays: Int): Flow<List<Question>> {
        val today = LocalDate.now()
        val todayUtcMs = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val untilUtcMs = today.plusDays(withinDays.toLong())
            .atStartOfDay(ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli()
        return dao.observeResolvingSoon(todayUtcMs, untilUtcMs).joinOptions()
    }

    suspend fun getResolvingSoon(withinDays: Int): List<Question> =
        observeResolvingSoon(withinDays).first()

    /** One question by id, with its options joined — null if not cached. */
    suspend fun getQuestion(questionId: String): Question? {
        val id = liveId(questionId)
        val entity = dao.getById(id) ?: return null
        return entity.toDomain(optionDao.getByQuestionId(id))
    }

    fun observeResolved(): Flow<List<Question>> =
        dao.observeResolved().joinOptions()

    fun observeAll(): Flow<List<Question>> =
        dao.observeAll().joinOptions()

    /**
     * The signed-in user's forecasts: synced rows carrying their user id, plus
     * local rows that haven't synced yet (no user id). Shared questions also
     * cache other people's forecasts, which must not count towards the user's
     * own scores. Nothing is filtered until the user id has been inferred.
     */
    fun observeOwnForecasts(): Flow<List<ForecastEntity>> =
        forecastDao.observeAll()
            .map { all ->
                val me = currentUserId() ?: return@map all
                all.filter { it.userId == null || it.userId == me }
            }
            .flowOn(defaultDispatcher)

    /**
     * questionId → lower-cased concatenation of that question's comments, for
     * feed search. Only collected while a query is active.
     */
    fun observeCommentSearchIndex(): Flow<Map<String, String>> =
        commentDao.observeSearchIndex()
            .map { rows ->
                rows.groupBy({ it.questionId }, { it.comment })
                    .mapValues { (_, comments) -> comments.joinToString("\n").lowercase() }
            }
            .distinctUntilChanged()
            .flowOn(defaultDispatcher)

    /** All tag names across the cache — a lightweight projection, no domain mapping. */
    fun observeAllTags(): Flow<List<String>> =
        dao.observeAllTagsJson()
            .map { rows -> rows.flatMap { parseTags(it) }.distinct() }
            .distinctUntilChanged()
            .flowOn(defaultDispatcher)

    /**
     * Fetch first page from API and merge into local cache as a single transaction.
     * Questions not present in the response are pruned, EXCEPT locally-created ones
     * (id prefixed `local-`) that haven't synced yet.
     */
    suspend fun refresh() {
        // In full-history mode a page-1-only refresh would prune every question
        // beyond the first page, so refresh must re-fetch everything.
        if (prefs.fullHistorySynced.first()) {
            loadAllQuestions()
            return
        }
        val response = api.getQuestions()
        nextCursor = response.nextCursor
        // Before the commit: mapping needs to know whose forecasts are "yours".
        captureCurrentUser(response.items)
        commitDtos(response.items, prune = true)
    }

    /** Load the next page and append to cache. Returns true if more pages exist. */
    suspend fun loadMore(): Boolean {
        val cursor = nextCursor ?: return false
        val response = api.getQuestions(cursor = cursor)
        nextCursor = response.nextCursor
        commitDtos(response.items, prune = false)
        return response.nextCursor != null
    }

    fun hasMore(): Boolean = nextCursor != null

    suspend fun loadAllQuestions(onProgress: (loadedCount: Int) -> Unit = {}) {
        val collected = mutableListOf<QuestionDto>()
        var cursor: Int? = null
        do {
            val response = api.getQuestions(cursor = cursor)
            collected += response.items
            onProgress(collected.size)
            cursor = response.nextCursor
            nextCursor = cursor
        } while (cursor != null)
        captureCurrentUser(collected)
        commitDtos(collected, prune = true)
    }

    private class DtoChildren(
        val forecasts: List<ForecastEntity>,
        val comments: List<CommentEntity>,
        val options: List<OptionEntity>,
    )

    /**
     * Commit a page of DTOs, writing only rows that actually changed. Room's
     * invalidation is table-granular, so a blind delete-and-reinsert of every
     * row would re-emit every observed Flow (and re-run all the mapping and
     * scoring pipelines downstream) on every refresh — including the no-change
     * refreshes that run after each synced mutation.
     *
     * A question with a mutation still waiting in the sync queue is left exactly
     * as it is locally: the server hasn't seen that change yet, so its copy would
     * undo the optimistic write (a resolved row turns unresolved again, a deleted
     * one comes back). [SyncRunner] refreshes once the queue has drained, which
     * is when the server copy lands.
     */
    private suspend fun commitDtos(fetched: List<QuestionDto>, prune: Boolean) {
        // DTO→entity mapping (date parsing, tags serialization) is CPU work that
        // must not run on the caller's (often Main) dispatcher.
        val (entityById, childrenById) = withContext(defaultDispatcher) {
            val me = currentUserId()
            fetched.associateBy({ it.id }, { it.toEntity(me) }) to fetched.associateBy(
                { it.id },
                { DtoChildren(it.toForecastEntities(), it.toCommentEntities(), it.toOptionEntities(me)) },
            )
        }
        transactor.transact {
            val queuedIds = pendingDao.questionIdsWithQueuedMutations().toSet()
            val dtos = fetched.filterNot { it.id in queuedIds }
            val questionEntities = dtos.map { entityById.getValue(it.id) }
            val existingById = dtos.map { it.id }
                .chunked(SQLITE_MAX_BIND_ARGS)
                .flatMap { dao.getByIds(it) }
                .associateBy { it.id }
            // lastSyncedEpochMs is stamped at mapping time and never matches the
            // cached row — ignore it when deciding whether anything changed.
            val changedIds = questionEntities.filter { new ->
                val old = existingById[new.id] ?: return@filter true
                old.copy(lastSyncedEpochMs = new.lastSyncedEpochMs) != new
            }.map { it.id }.toSet()
            if (changedIds.isNotEmpty()) {
                dao.upsertAll(questionEntities.filter { it.id in changedIds })
            }
            if (prune) {
                // Keep server ids from the response + any local-only ids that
                // haven't synced. Deletions are computed here rather than with
                // `NOT IN (:keepIds)` so the id list can be chunked.
                val serverIds = fetched.mapTo(HashSet()) { it.id }
                dao.getAllIds()
                    .filter { it !in serverIds && !it.startsWith(PendingMutationEntity.LOCAL_ID_PREFIX) }
                    .chunked(SQLITE_MAX_BIND_ARGS)
                    .forEach { dao.deleteByIds(it) }
            }
            for (dto in dtos) {
                val children = childrenById.getValue(dto.id)
                // REPLACE on the parent cascade-deletes its children, so a
                // rewritten parent always needs them re-inserted; otherwise
                // rewrite only when the fetched children differ from the cache.
                val parentReplaced = dto.id in changedIds
                if (parentReplaced ||
                    forecastDao.getByQuestionId(dto.id).normalized() != children.forecasts.normalized()
                ) {
                    forecastDao.deleteByQuestionId(dto.id)
                    forecastDao.upsertAll(children.forecasts)
                }
                if (parentReplaced ||
                    commentDao.getByQuestionId(dto.id).sortedBy { it.id } != children.comments.sortedBy { it.id }
                ) {
                    commentDao.deleteByQuestionId(dto.id)
                    commentDao.upsertAll(children.comments)
                }
                if (parentReplaced ||
                    optionDao.getByQuestionId(dto.id).sortedBy { it.id } != children.options.sortedBy { it.id }
                ) {
                    optionDao.deleteByQuestionId(dto.id)
                    optionDao.upsertAll(children.options)
                }
            }
        }
    }

    /** Comparable shape for forecast diffing: the autogenerated PK never matches. */
    private fun List<ForecastEntity>.normalized(): List<ForecastEntity> =
        map { it.copy(id = 0) }
            .sortedWith(
                compareBy({ it.createdAtEpochMs }, { it.optionId ?: "" }, { it.forecast }),
            )

    /** The inferred id of the signed-in user, or null while it isn't known. */
    private fun currentUserId(): String? = prefs.userId?.takeIf { it.isNotBlank() }

    /**
     * The public API never says which user an API key belongs to. On a
     * personal feed the caller is the forecaster present on the most
     * questions, so infer that once and remember it (see [UserPreferences.userId]).
     * Shared questions the caller hasn't forecast on don't skew this because
     * each user is counted at most once per question.
     */
    private fun captureCurrentUser(dtos: List<QuestionDto>) {
        if (prefs.userId != null) return
        val (userId, name) = inferUser(dtos) ?: return
        prefs.userId = userId
        if (prefs.displayName == null) name?.let { prefs.displayName = it }
    }

    /** The forecaster present on the most of [dtos], with their display name if seen. */
    private fun inferUser(dtos: List<QuestionDto>): Pair<String, String?>? {
        val questionCounts = HashMap<String, Int>()
        val names = HashMap<String, String>()
        for (dto in dtos) {
            val forecasts = dto.forecasts.orEmpty()
            for (userId in forecasts.mapNotNull { it.userId }.toSet()) {
                questionCounts[userId] = (questionCounts[userId] ?: 0) + 1
            }
            for (f in forecasts) {
                val id = f.userId ?: continue
                val name = f.user?.name ?: continue
                names.putIfAbsent(id, name)
            }
        }
        val userId = questionCounts.maxByOrNull { it.value }?.key ?: return null
        return userId to names[userId]
    }

    /**
     * A different API key has just been accepted (it is already in prefs).
     * Everything cached, and everything waiting to sync, belongs to whoever the
     * previous key was for, so work out whether that is still the same person.
     *
     * The API never names the key's owner; the same inference as
     * [captureCurrentUser] is run on the new key's feed and compared with the
     * stored id.
     *
     * - Same person (a regenerated key): keep the cache and the queue. Waiting
     *   changes are sent with the new key; ones that already failed stay in the
     *   sync-issues list for the user to retry or discard.
     * - Someone else, or no way to tell: drop the cache, the stored identity and
     *   the whole queue. Queued changes can't be delivered any more: sent with
     *   the new key they would be applied to the wrong account or refused.
     *
     * Throws what the API throws, before anything has been changed.
     *
     * @return true if the previous account's data was cleared.
     */
    suspend fun adoptApiKey(): Boolean {
        val previousUser = currentUserId()
        val firstPage = api.getQuestions()
        if (previousUser != null && inferUser(firstPage.items)?.first == previousUser) {
            syncScheduler.schedule()
            return false
        }

        transactor.transact {
            pendingDao.deleteAll()
            optionDao.deleteAll()
            commentDao.deleteAll()
            forecastDao.deleteAll()
            dao.deleteAll()
        }
        runCatching { dueNotifications.dismissAll() }
        createdIds.clear()
        prefs.userId = null
        prefs.displayName = null

        // Show the new account straight away from the page already in hand.
        nextCursor = firstPage.nextCursor
        captureCurrentUser(firstPage.items)
        commitDtos(firstPage.items, prune = true)
        if (firstPage.nextCursor != null && prefs.fullHistorySynced.first()) {
            // Full-history mode covers every page. Best effort: the key is good
            // and the next refresh fetches them all anyway.
            try {
                loadAllQuestions()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return true
    }

    // ---------- Optimistic mutations ----------
    //
    // Every mutation: apply the change to Room AND insert a PendingMutationEntity in
    // the same transaction. Then trigger SyncWorker. The caller's coroutine never
    // awaits the network — the queue does that later.

    suspend fun createQuestion(
        title: String,
        resolveBy: LocalDate,
        forecast: Double,
        tags: List<String> = emptyList(),
    ): String {
        val localId = PendingMutationEntity.LOCAL_ID_PREFIX + UUID.randomUUID()
        val resolveByMs = resolveBy.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val nowMs = System.currentTimeMillis()
        val question = QuestionEntity(
            id = localId,
            title = title,
            resolveByEpochMs = resolveByMs,
            createdAtEpochMs = nowMs,
            resolution = null,
            resolved = false,
            latestForecast = forecast,
            latestForecastAtEpochMs = nowMs,
            url = "",
            forecastHiddenUntilEpochMs = null,
            notes = null,
            sharedPublicly = false,
            unlisted = false,
            tagsJson = tagsAdapter.toJson(tags),
        )
        transactor.transact {
            dao.upsertAll(listOf(question))
            forecastDao.upsertAll(
                listOf(
                    ForecastEntity(
                        questionId = localId,
                        forecast = forecast,
                        createdAtEpochMs = nowMs,
                    ),
                ),
            )
            enqueuer.enqueueCreate(
                questionLocalId = localId,
                payload = CreateQuestionPayload(
                    title = title,
                    resolveByEpochMs = resolveByMs,
                    forecast = forecast,
                    notes = null,
                    tags = tags,
                ),
                createdAtEpochMs = nowMs,
            )
        }
        prefs.setLastPredictionDate(nowMs)
        syncScheduler.schedule()
        return localId
    }

    /**
     * Add a forecast. For multiple-choice questions pass [optionId]; the
     * forecast then belongs to that option and never touches the question-level
     * latest forecast.
     */
    suspend fun addForecast(questionId: String, forecast: Double, optionId: String? = null) {
        val id = liveId(questionId)
        val nowMs = System.currentTimeMillis()
        transactor.transact {
            if (optionId == null) {
                dao.updateLatestForecast(id, forecast, nowMs)
            } else {
                optionDao.updateLatestForecast(optionId, forecast, nowMs)
            }
            forecastDao.upsertAll(
                listOf(
                    ForecastEntity(
                        questionId = id,
                        forecast = forecast,
                        createdAtEpochMs = nowMs,
                        optionId = optionId,
                    ),
                ),
            )
            enqueuer.enqueueAddForecast(id, AddForecastPayload(forecast, optionId))
        }
        prefs.setLastPredictionDate(nowMs)
        syncScheduler.schedule()
    }

    suspend fun resolveQuestion(questionId: String, resolution: Resolution) {
        val id = liveId(questionId)
        transactor.transact {
            dao.updateResolution(id, resolution.apiValue, System.currentTimeMillis())
            enqueuer.enqueueResolve(id, ResolvePayload(resolution.apiValue))
        }
        retireDueNotification(id)
        syncScheduler.schedule()
    }

    /**
     * [questionId] has just stopped being due. Take down its "ready to resolve"
     * notification, which would otherwise keep offering YES/NO for a question
     * that is already dealt with until the user swipes it away.
     */
    private suspend fun retireDueNotification(questionId: String) {
        val remainingDue = countReadyToResolve()
        runCatching { dueNotifications.dismiss(questionId, remainingDue) }
    }

    /**
     * Resolve an exclusive multiple-choice question. [resolution] is the winning
     * option's TEXT (server matches options by text), or "OTHER" (no listed
     * option was right — all resolve NO), or "AMBIGUOUS". Locally mirrors the
     * server: options are marked YES/NO by id, the parent question resolves to
     * YES (an option won), NO (OTHER), or AMBIGUOUS.
     */
    suspend fun resolveMultipleChoice(questionId: String, resolution: String) {
        val id = liveId(questionId)
        val nowMs = System.currentTimeMillis()
        val options = optionDao.getByQuestionId(id)
        val winner = options.firstOrNull { it.text == resolution }
        val parentResolution = when (resolution) {
            McResolution.AMBIGUOUS -> Resolution.AMBIGUOUS
            McResolution.OTHER -> Resolution.NO
            else -> Resolution.YES
        }
        transactor.transact {
            if (parentResolution != Resolution.AMBIGUOUS) {
                for (option in options) {
                    val optionResolution =
                        if (option.id == winner?.id) Resolution.YES else Resolution.NO
                    optionDao.updateResolution(option.id, optionResolution.apiValue, nowMs)
                }
            }
            dao.updateResolution(id, parentResolution.apiValue, nowMs)
            enqueuer.enqueueResolve(
                id,
                ResolvePayload(
                    resolution = resolution,
                    questionType = "MULTIPLE_CHOICE",
                ),
            )
        }
        retireDueNotification(id)
        syncScheduler.schedule()
    }

    /**
     * Resolve a single option of a non-exclusive multiple-choice question.
     * Mirrors the server: the parent question resolves once every option is
     * resolved (YES if any option resolved YES, else NO).
     */
    suspend fun resolveOption(questionId: String, optionId: String, resolvedYes: Boolean) {
        val id = liveId(questionId)
        val nowMs = System.currentTimeMillis()
        val resolution = if (resolvedYes) Resolution.YES else Resolution.NO
        val options = optionDao.getByQuestionId(id)
        val allResolvedAfter = options.all { it.id == optionId || it.resolution != null }
        val anyYesAfter = resolvedYes ||
            options.any { it.id != optionId && it.resolution == Resolution.YES.apiValue }
        transactor.transact {
            optionDao.updateResolution(optionId, resolution.apiValue, nowMs)
            if (allResolvedAfter) {
                val parent = if (anyYesAfter) Resolution.YES else Resolution.NO
                dao.updateResolution(id, parent.apiValue, nowMs)
            }
            enqueuer.enqueueResolve(
                id,
                ResolvePayload(
                    resolution = resolution.apiValue,
                    questionType = "MULTIPLE_CHOICE",
                    optionId = optionId,
                ),
            )
        }
        if (allResolvedAfter) retireDueNotification(id)
        syncScheduler.schedule()
    }

    /**
     * Ask Fatebook whether the key now in prefs works. Only an answer from
     * Fatebook about the key counts as a rejection: being offline, or the
     * service being down, says nothing about the key.
     */
    suspend fun checkApiKey(): ApiKeyCheck {
        return try {
            api.validateApiKey()
            ApiKeyCheck.Valid
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            ApiKeyCheck.NoConnection
        } catch (e: HttpException) {
            if (e.code() == 429 || e.code() >= 500) ApiKeyCheck.ServerError(e.code()) else ApiKeyCheck.Rejected
        } catch (_: Exception) {
            ApiKeyCheck.Rejected
        }
    }

    suspend fun editQuestion(
        questionId: String,
        title: String? = null,
        resolveBy: LocalDate? = null,
        notes: String? = null,
    ) {
        val id = liveId(questionId)
        val resolveByMs = resolveBy?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli()
        transactor.transact {
            dao.updateFields(
                questionId = id,
                title = title,
                resolveByEpochMs = resolveByMs,
                notes = notes,
                hasNotes = if (notes != null) 1 else 0,
            )
            enqueuer.enqueueEdit(
                id,
                EditPayload(title = title, resolveByEpochMs = resolveByMs, notes = notes),
            )
        }
        // Pushed past today: no longer due.
        if (resolveByMs != null && resolveByMs > todayUtcMs()) retireDueNotification(id)
        syncScheduler.schedule()
    }

    /**
     * Delete a question. If the question only exists locally (id prefixed `local-`)
     * AND its CREATE_QUESTION mutation hasn't synced yet, we collapse the whole
     * `[CREATE, …, DELETE]` chain — drop the local row, drop all queued mutations
     * for it, never bother the server.
     */
    suspend fun deleteQuestion(questionId: String) {
        val id = liveId(questionId)
        val isLocal = id.startsWith(PendingMutationEntity.LOCAL_ID_PREFIX)
        transactor.transact {
            dao.deleteById(id)
            if (isLocal) {
                pendingDao.deleteByQuestion(id)
            } else {
                enqueuer.enqueueDelete(id)
            }
        }
        retireDueNotification(id)
        if (!isLocal) {
            syncScheduler.schedule()
        }
    }

    suspend fun getCommentsForQuestion(questionId: String): List<Comment> {
        val id = liveId(questionId)
        return commentDao.getByQuestionId(id).map { it.toDomain() }
    }

    suspend fun getForecastsForQuestion(questionId: String): List<Forecast> {
        val id = liveId(questionId)
        return forecastDao.getByQuestionId(id).map {
            Forecast(
                userId = it.userId ?: "",
                forecast = it.forecast,
                createdAt = Instant.ofEpochMilli(it.createdAtEpochMs),
                userName = it.userName,
                optionId = it.optionId,
            )
        }
    }

    suspend fun addComment(questionId: String, comment: String): Comment {
        val id = liveId(questionId)
        val now = Instant.now()
        val nowMs = now.toEpochMilli()
        val userName = prefs.displayName
        val localCommentId = "local-comment-${UUID.randomUUID()}"
        val entity = CommentEntity(
            id = localCommentId,
            questionId = id,
            userId = "",
            userName = userName,
            comment = comment,
            createdAtEpochMs = nowMs,
        )
        transactor.transact {
            commentDao.insert(entity)
            enqueuer.enqueueAddComment(id, AddCommentPayload(comment))
        }
        syncScheduler.schedule()
        return Comment(
            id = localCommentId,
            userId = "",
            userName = userName,
            comment = comment,
            createdAt = now,
        )
    }

    suspend fun setSharedPublicly(
        questionId: String,
        sharedPublicly: Boolean,
        unlisted: Boolean,
    ) {
        val id = liveId(questionId)
        transactor.transact {
            dao.updateSharing(id, sharedPublicly, unlisted)
            enqueuer.enqueueSetShared(
                id,
                SetSharedPayload(sharedPublicly = sharedPublicly, unlisted = unlisted),
            )
        }
        syncScheduler.schedule()
    }

    // --- Sync-error UI helpers ---

    fun observeErroredMutations(): Flow<List<PendingMutationEntity>> =
        pendingDao.observeErrored()

    suspend fun retryAllErroredMutations() {
        pendingDao.retryAllErrored()
        syncScheduler.schedule()
    }

    /**
     * Drop an errored mutation from the queue. For an errored CREATE_QUESTION,
     * if the server appears to already have a copy of the question, also drop
     * the local-id duplicate so the feed isn't permanently double-listed.
     */
    suspend fun discardErroredMutation(id: Long) {
        val mutation = pendingDao.getById(id)
        pendingDao.delete(id)
        if (mutation == null) return
        if (mutation.type != PendingMutationEntity.TYPE_CREATE_QUESTION) return
        if (!mutation.questionLocalId.startsWith(PendingMutationEntity.LOCAL_ID_PREFIX)) return

        val payload = enqueuer.decodeCreate(mutation.payloadJson)
        val known = payload.knownSameTitleIds
        val serverHasCopy = when {
            // The send went through; only matching up the new row failed.
            payload.serverUrl != null -> true
            // Sent, outcome unknown: a same-titled question that wasn't there
            // before the send is this one. Older same-titled questions are not.
            known != null -> dao.findNonLocalByTitle(payload.title).any { it.id !in known }
            // Queued by a version that kept no record of the send. 24h window —
            // the user might be discarding hours after the failure.
            else -> dao.findCreatedNear(
                title = payload.title,
                aroundEpochMs = mutation.createdAtEpochMs,
                windowMs = 24L * 60 * 60 * 1000,
            ) != null
        }
        if (serverHasCopy) {
            dao.deleteById(mutation.questionLocalId)
        }
    }

    // --- Mappers ---

    /**
     * Latest forecast at the question level (null [optionId]) or on one option,
     * made by [userId] — everyone's when [userId] is null. A shared question
     * carries other people's forecasts too, and "your latest forecast" must not
     * be whichever of them forecast last.
     * Option-level forecasts live in the question's forecasts array keyed by
     * optionId — options[].forecasts is a duplicate view and is never read.
     */
    private fun List<ForecastDto>?.latestFor(optionId: String?, userId: String?): ForecastDto? =
        this?.filter {
            it.forecast != null && it.optionId == optionId &&
                (userId == null || it.userId == null || it.userId == userId)
        }?.maxByOrNull { it.createdAt ?: "" }

    /** [me] is the signed-in user's id, or null while it hasn't been inferred. */
    private fun QuestionDto.toEntity(me: String?): QuestionEntity {
        val latest = forecasts.latestFor(optionId = null, userId = me)
        // Hiding is a property of the question, so it holds whoever forecast last.
        val hiddenUntil = (latest ?: forecasts.latestFor(optionId = null, userId = null))
            ?.hideForecastsUntil

        return QuestionEntity(
            id = id,
            title = title,
            resolveByEpochMs = parseInstant(resolveBy).toEpochMilli(),
            createdAtEpochMs = parseInstant(createdAt).toEpochMilli(),
            resolution = resolution,
            resolved = resolved,
            resolvedAtEpochMs = resolvedAt?.let { parseInstant(it).toEpochMilli() },
            latestForecast = latest?.forecast,
            latestForecastAtEpochMs = latest?.createdAt?.let { parseInstant(it).toEpochMilli() },
            url = url ?: "https://fatebook.io/q/$id",
            forecastHiddenUntilEpochMs = hiddenUntil?.let {
                try { parseInstant(it).toEpochMilli() } catch (_: Exception) { null }
            },
            notes = notes,
            sharedPublicly = sharedPublicly ?: false,
            unlisted = unlisted ?: false,
            questionType = questionType ?: "BINARY",
            exclusiveAnswers = exclusiveAnswers != false,
            tagsJson = tagsAdapter.toJson(tags?.mapNotNull { it.name } ?: emptyList()),
        )
    }

    private fun QuestionDto.toForecastEntities(): List<ForecastEntity> =
        forecasts
            ?.filter { it.forecast != null && it.createdAt != null }
            ?.map { dto ->
                ForecastEntity(
                    questionId = id,
                    forecast = dto.forecast!!,
                    createdAtEpochMs = parseInstant(dto.createdAt!!).toEpochMilli(),
                    userId = dto.userId,
                    userName = dto.user?.name,
                    optionId = dto.optionId,
                )
            } ?: emptyList()

    private fun QuestionDto.toOptionEntities(me: String?): List<OptionEntity> =
        options?.map { option ->
            val latest = forecasts.latestFor(option.id, userId = me)
            OptionEntity(
                id = option.id,
                questionId = id,
                text = option.text,
                createdAtEpochMs = option.createdAt?.let { parseInstant(it).toEpochMilli() }
                    ?: parseInstant(createdAt).toEpochMilli(),
                resolution = option.resolution,
                resolvedAtEpochMs = option.resolvedAt?.let { parseInstant(it).toEpochMilli() },
                latestForecast = latest?.forecast,
                latestForecastAtEpochMs = latest?.createdAt?.let { parseInstant(it).toEpochMilli() },
            )
        } ?: emptyList()

    private fun CommentDto.toDomain(): Comment? {
        val body = comment ?: return null
        return Comment(
            id = id ?: "",
            userId = userId ?: "",
            userName = user?.name,
            comment = body,
            createdAt = createdAt?.let { parseInstant(it) } ?: Instant.EPOCH,
        )
    }

    private fun QuestionDto.toCommentEntities(): List<CommentEntity> =
        comments?.mapNotNull { dto ->
            val comment = dto.toDomain() ?: return@mapNotNull null
            val entityId = dto.id ?: return@mapNotNull null
            CommentEntity(
                id = entityId,
                questionId = id,
                userId = comment.userId,
                userName = comment.userName,
                comment = comment.comment,
                createdAtEpochMs = comment.createdAt.toEpochMilli(),
            )
        } ?: emptyList()

    private fun CommentEntity.toDomain(): Comment = Comment(
        id = id,
        userId = userId,
        userName = userName,
        comment = comment,
        createdAt = Instant.ofEpochMilli(createdAtEpochMs),
    )

    private fun OptionEntity.toDomain(): QuestionOption = QuestionOption(
        id = id,
        text = text,
        latestForecast = latestForecast,
        latestForecastAt = latestForecastAtEpochMs?.let { Instant.ofEpochMilli(it) },
        resolution = resolution?.let { Resolution.fromApi(it) },
        resolvedAt = resolvedAtEpochMs?.let { Instant.ofEpochMilli(it) },
    )

    private fun QuestionEntity.toDomain(options: List<OptionEntity> = emptyList()): Question {
        return Question(
            id = id,
            title = title,
            resolveBy = Instant.ofEpochMilli(resolveByEpochMs),
            createdAt = Instant.ofEpochMilli(createdAtEpochMs),
            resolution = resolution?.let { Resolution.fromApi(it) },
            resolved = resolved,
            resolvedAt = resolvedAtEpochMs?.let { Instant.ofEpochMilli(it) },
            yourLatestForecast = latestForecast,
            latestForecastAt = latestForecastAtEpochMs?.let { Instant.ofEpochMilli(it) },
            forecasts = emptyList(),
            url = url,
            forecastHiddenUntil = forecastHiddenUntilEpochMs?.let { Instant.ofEpochMilli(it) },
            notes = notes,
            sharedPublicly = sharedPublicly,
            unlisted = unlisted,
            type = QuestionType.fromApi(questionType),
            exclusiveAnswers = exclusiveAnswers,
            options = options.map { it.toDomain() },
            tags = parseTags(tagsJson),
        )
    }

    // Tags are immutable after creation, so a parsed tagsJson stays valid for
    // the row's lifetime — memoizing skips a Moshi parse per question on every
    // cache emission. Bounded by the number of distinct tag sets in the cache.
    private val tagsCache = ConcurrentHashMap<String, List<String>>()

    private fun parseTags(json: String): List<String> =
        tagsCache.getOrPut(json) {
            try {
                tagsAdapter.fromJson(json) ?: emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }

    private fun parseInstant(dateStr: String): Instant {
        return try {
            Instant.parse(dateStr)
        } catch (_: Exception) {
            try {
                LocalDate.parse(dateStr)
                    .atStartOfDay(ZoneId.of("UTC"))
                    .toInstant()
            } catch (_: Exception) {
                Instant.EPOCH
            }
        }
    }
}
