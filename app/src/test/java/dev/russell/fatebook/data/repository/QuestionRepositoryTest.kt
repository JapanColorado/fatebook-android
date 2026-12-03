package dev.russell.fatebook.data.repository

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.squareup.moshi.Moshi
import dev.russell.fatebook.data.local.ForecastEntity
import dev.russell.fatebook.data.local.PendingMutationEntity
import dev.russell.fatebook.data.local.Transactor
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.remote.dto.ForecastDto
import dev.russell.fatebook.data.remote.dto.QuestionsResponseDto
import dev.russell.fatebook.data.remote.dto.TagDto
import dev.russell.fatebook.data.remote.dto.UserDto
import dev.russell.fatebook.data.sync.MutationEnqueuer
import dev.russell.fatebook.data.sync.SyncScheduler
import dev.russell.fatebook.domain.model.McResolution
import dev.russell.fatebook.domain.model.QuestionType
import dev.russell.fatebook.domain.model.Resolution
import dev.russell.fatebook.testutil.FakeCommentDao
import dev.russell.fatebook.testutil.FakeDueNotifications
import dev.russell.fatebook.testutil.FakeFatebookApi
import dev.russell.fatebook.testutil.FakeForecastDao
import dev.russell.fatebook.testutil.FakeOptionDao
import dev.russell.fatebook.testutil.FakePendingMutationDao
import dev.russell.fatebook.testutil.FakeQuestionDao
import dev.russell.fatebook.testutil.TestData
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class QuestionRepositoryTest {

    private lateinit var api: FakeFatebookApi
    private lateinit var dao: FakeQuestionDao
    private lateinit var forecastDao: FakeForecastDao
    private lateinit var commentDao: FakeCommentDao
    private lateinit var optionDao: FakeOptionDao
    private lateinit var pendingDao: FakePendingMutationDao
    private lateinit var dueNotifications: FakeDueNotifications
    private lateinit var prefs: UserPreferences
    private lateinit var enqueuer: MutationEnqueuer
    private var scheduleCallCount = 0
    private lateinit var repository: QuestionRepository

    @Before
    fun setup() {
        api = FakeFatebookApi()
        dao = FakeQuestionDao()
        forecastDao = FakeForecastDao()
        commentDao = FakeCommentDao()
        optionDao = FakeOptionDao()
        pendingDao = FakePendingMutationDao()
        dueNotifications = FakeDueNotifications()
        prefs = mockk(relaxed = true)
        every { prefs.apiKey } returns "test-api-key"
        every { prefs.fullHistorySynced } returns flowOf(false)
        enqueuer = MutationEnqueuer(pendingDao, Moshi.Builder().build())
        scheduleCallCount = 0
        val syncScheduler = SyncScheduler { scheduleCallCount++ }
        val transactor = Transactor { block -> block() }
        repository = QuestionRepository(
            api = api,
            dao = dao,
            forecastDao = forecastDao,
            commentDao = commentDao,
            optionDao = optionDao,
            pendingDao = pendingDao,
            prefs = prefs,
            transactor = transactor,
            enqueuer = enqueuer,
            syncScheduler = syncScheduler,
            dueNotifications = dueNotifications,
            moshi = Moshi.Builder().build(),
            defaultDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
    }

    // --- current-user inference ---

    @Test
    fun `refresh infers the current user as the forecaster on the most questions`() = runTest {
        every { prefs.userId } returns null
        every { prefs.displayName } returns null
        fun fc(user: String, name: String) =
            ForecastDto(user, 0.5, "2020-01-02T00:00:00Z", null, user = UserDto(name = name))
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(
                    // "friend" forecasts many times on one shared question; "me" is on three.
                    TestData.questionDto(id = "q1", forecasts = listOf(fc("me", "Me"), fc("friend", "F"), fc("friend", "F"), fc("friend", "F"))),
                    TestData.questionDto(id = "q2", forecasts = listOf(fc("me", "Me"))),
                    TestData.questionDto(id = "q3", forecasts = listOf(fc("me", "Me"))),
                ),
            )
        }

        repository.refresh()

        verify { prefs.userId = "me" }
        verify { prefs.displayName = "Me" }
    }

    @Test
    fun `refresh does not re-infer the user once known`() = runTest {
        every { prefs.userId } returns "already"

        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(TestData.questionDto())) }
        repository.refresh()

        verify(exactly = 0) { prefs.userId = any() }
    }

    // --- resolving soon ---

    private fun utcMidnight(date: LocalDate): Long =
        date.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()

    @Test
    fun `observeResolvingSoon covers tomorrow through today plus N, excluding today and beyond`() = runTest {
        val today = LocalDate.now()
        dao.upsertAll(
            listOf(
                TestData.questionEntity(id = "today", resolveByEpochMs = utcMidnight(today)),
                TestData.questionEntity(id = "tomorrow", resolveByEpochMs = utcMidnight(today.plusDays(1))),
                TestData.questionEntity(id = "edge", resolveByEpochMs = utcMidnight(today.plusDays(3))),
                TestData.questionEntity(id = "beyond", resolveByEpochMs = utcMidnight(today.plusDays(4))),
                TestData.questionEntity(
                    id = "resolvedSoon",
                    resolveByEpochMs = utcMidnight(today.plusDays(2)),
                    resolved = true,
                ),
            ),
        )

        val soon = repository.observeResolvingSoon(withinDays = 3).first()

        assertThat(soon.map { it.id }).containsExactly("tomorrow", "edge").inOrder()
    }

    // --- refresh ---

    @Test
    fun `refresh upserts response items into local cache`() = runTest {
        val dto1 = TestData.questionDto(id = "q1")
        val dto2 = TestData.questionDto(id = "q2")
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto1, dto2)) }

        repository.refresh()

        assertThat(dao.storedQuestions).hasSize(2)
        assertThat(dao.storedQuestions.map { it.id }).containsExactly("q1", "q2")
        assertThat(dao.deleteAllCallCount).isEqualTo(0)
    }

    @Test
    fun `refresh prunes questions absent from response`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "stale"), TestData.questionEntity(id = "keep")))
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "keep")))
        }

        repository.refresh()

        assertThat(dao.storedQuestions.map { it.id }).containsExactly("keep")
    }

    @Test
    fun `refresh preserves locally-created questions`() = runTest {
        // A locally-created question that hasn't synced yet
        dao.upsertAll(listOf(TestData.questionEntity(id = "local-abc")))
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "server-1")))
        }

        repository.refresh()

        // Both rows survive: server one is inserted, local one is NOT pruned
        assertThat(dao.storedQuestions.map { it.id })
            .containsExactly("local-abc", "server-1")
    }

    @Test
    fun `refresh does not undo an optimistic change that is still queued`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", resolved = false)))
        repository.resolveQuestion("q1", Resolution.YES)
        // The server hasn't seen the resolution yet.
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "q1", resolved = false)))
        }

        repository.refresh()

        assertThat(dao.storedQuestions.single().resolved).isTrue()
        assertThat(dao.storedQuestions.single().resolution).isEqualTo("YES")
    }

    @Test
    fun `refresh does not bring back a question whose delete is still queued`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1"), TestData.questionEntity(id = "q2")))
        repository.deleteQuestion("q1")
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(TestData.questionDto(id = "q1"), TestData.questionDto(id = "q2")),
            )
        }

        repository.refresh()

        assertThat(dao.storedQuestions.map { it.id }).containsExactly("q2")
        assertThat(forecastDao.storedForecasts.map { it.questionId }).containsExactly("q2")
    }

    @Test
    fun `refresh keeps a queued forecast that the server does not have yet`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1")))
        repository.addForecast("q1", 0.9)
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "q1")))
        }

        repository.refresh()

        assertThat(dao.storedQuestions.single().latestForecast).isEqualTo(0.9)
        assertThat(forecastDao.storedForecasts.map { it.forecast }).containsExactly(0.9)
    }

    @Test
    fun `refresh takes the server copy once the queued change has given up`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", title = "Local edit")))
        pendingDao.insert(
            PendingMutationEntity(
                type = PendingMutationEntity.TYPE_EDIT,
                questionLocalId = "q1",
                payloadJson = "{\"title\":\"Local edit\"}",
                createdAtEpochMs = 0,
                status = PendingMutationEntity.STATUS_ERRORED,
                attemptCount = 5,
                lastError = "HTTP 400",
            ),
        )
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "q1", title = "Server title")))
        }

        repository.refresh()

        assertThat(dao.storedQuestions.single().title).isEqualTo("Server title")
    }

    @Test
    fun `refresh sets nextCursor from response`() = runTest {
        api.getQuestionsResponse = { TestData.questionsResponse(nextCursor = 42) }

        repository.refresh()

        assertThat(repository.hasMore()).isTrue()
    }

    @Test
    fun `refresh propagates API exception`() = runTest {
        api.getQuestionsResponse = { throw RuntimeException("Network error") }

        val result = runCatching { repository.refresh() }

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()!!.message).isEqualTo("Network error")
    }

    @Test
    fun `refresh makes domain questions observable`() = runTest {
        val dto = TestData.questionDto(id = "q1", title = "Test?")
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        val result = repository.observeAll().first()
        assertThat(result).hasSize(1)
        assertThat(result[0].id).isEqualTo("q1")
        assertThat(result[0].title).isEqualTo("Test?")
    }

    private fun forecastDto(forecast: Double, createdAt: String = "2020-01-02T00:00:00Z") =
        ForecastDto(
            userId = "user1",
            forecast = forecast,
            createdAt = createdAt,
            hideForecastsUntil = null,
        )

    @Test
    fun `refresh with identical payload writes nothing`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            forecasts = listOf(forecastDto(forecast = 0.6)),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }
        repository.refresh()
        val questionWrites = dao.upsertAllCallCount
        val forecastWrites = forecastDao.upsertAllCallCount

        repository.refresh()

        assertThat(dao.upsertAllCallCount).isEqualTo(questionWrites)
        assertThat(forecastDao.upsertAllCallCount).isEqualTo(forecastWrites)
    }

    @Test
    fun `refresh with a changed forecast rewrites only that question's children`() = runTest {
        val q1 = TestData.questionDto(
            id = "q1",
            forecasts = listOf(forecastDto(forecast = 0.6)),
        )
        val q2 = TestData.questionDto(
            id = "q2",
            forecasts = listOf(forecastDto(forecast = 0.3)),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(q1, q2)) }
        repository.refresh()

        // q1 gains a forecast; q2 is untouched.
        val q1Updated = TestData.questionDto(
            id = "q1",
            forecasts = listOf(
                forecastDto(forecast = 0.6),
                forecastDto(forecast = 0.8, createdAt = "2020-01-03T00:00:00Z"),
            ),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(q1Updated, q2)) }
        val forecastWrites = forecastDao.upsertAllCallCount

        repository.refresh()

        assertThat(forecastDao.upsertAllCallCount).isEqualTo(forecastWrites + 1)
        assertThat(forecastDao.storedForecasts.filter { it.questionId == "q1" }).hasSize(2)
        assertThat(forecastDao.storedForecasts.filter { it.questionId == "q2" }).hasSize(1)
    }

    @Test
    fun `refresh maps resolvedAt into the cache`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            resolved = true,
            resolution = "YES",
            resolvedAt = "2024-03-15T12:00:00Z",
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        val expected = java.time.Instant.parse("2024-03-15T12:00:00Z").toEpochMilli()
        assertThat(dao.storedQuestions.single().resolvedAtEpochMs).isEqualTo(expected)
    }

    // --- loadMore ---

    @Test
    fun `loadMore appends to cache without pruning`() = runTest {
        api.getQuestionsResponse = { cursor ->
            if (cursor == null) TestData.questionsResponse(
                items = listOf(TestData.questionDto(id = "q1")),
                nextCursor = 2,
            )
            else TestData.questionsResponse(
                items = listOf(TestData.questionDto(id = "q2")),
            )
        }
        repository.refresh()
        val pruneCountAfterRefresh = dao.deleteByIdsCallCount

        repository.loadMore()

        assertThat(dao.deleteByIdsCallCount).isEqualTo(pruneCountAfterRefresh)
        assertThat(dao.storedQuestions.map { it.id }).containsExactly("q1", "q2")
    }

    @Test
    fun `loadMore returns false when no cursor`() = runTest {
        api.getQuestionsResponse = { TestData.questionsResponse(nextCursor = null) }
        repository.refresh()

        val result = repository.loadMore()

        assertThat(result).isFalse()
        assertThat(api.getQuestionsCalls).hasSize(1)
    }

    @Test
    fun `loadMore updates nextCursor`() = runTest {
        api.getQuestionsResponse = { cursor ->
            when (cursor) {
                null -> TestData.questionsResponse(nextCursor = 2)
                2 -> TestData.questionsResponse(nextCursor = 3)
                else -> TestData.questionsResponse()
            }
        }
        repository.refresh()

        repository.loadMore()
        assertThat(repository.hasMore()).isTrue()

        repository.loadMore()
        assertThat(repository.hasMore()).isFalse()
    }

    // --- questionType filtering ---

    @Test
    fun `refresh keeps multiple-choice and quantity questions`() = runTest {
        val binary = TestData.questionDto(id = "q1", questionType = "BINARY")
        val multi = TestData.questionDto(id = "q2", questionType = "MULTIPLE_CHOICE")
        val quantity = TestData.questionDto(id = "q3", questionType = "QUANTITY")
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(binary, multi, quantity))
        }

        repository.refresh()

        assertThat(dao.storedQuestions.map { it.id }).containsExactly("q1", "q2", "q3")
    }

    @Test
    fun `refresh treats null questionType as binary`() = runTest {
        val nullType = TestData.questionDto(id = "q1", questionType = null)
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(nullType)) }

        repository.refresh()

        val result = repository.observeAll().first()
        assertThat(dao.storedQuestions).hasSize(1)
        assertThat(result).hasSize(1)
        assertThat(result[0].id).isEqualTo("q1")
        assertThat(result[0].type).isEqualTo(QuestionType.BINARY)
    }

    // --- createQuestion (optimistic) ---

    @Test
    fun `createQuestion inserts a local-id row without hitting the API`() = runTest {
        val returnedId = repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)

        assertThat(returnedId).startsWith(PendingMutationEntity.LOCAL_ID_PREFIX)
        assertThat(dao.storedQuestions.map { it.id }).containsExactly(returnedId)
        assertThat(dao.storedQuestions[0].title).isEqualTo("Test?")
        assertThat(dao.storedQuestions[0].latestForecast).isEqualTo(0.7)
        assertThat(api.createQuestionCalls).isEmpty()
        assertThat(api.getQuestionsCalls).isEmpty()
    }

    @Test
    fun `createQuestion enqueues a CREATE_QUESTION mutation and schedules sync`() = runTest {
        repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)

        assertThat(pendingDao.stored).hasSize(1)
        assertThat(pendingDao.stored[0].type).isEqualTo(PendingMutationEntity.TYPE_CREATE_QUESTION)
        assertThat(scheduleCallCount).isEqualTo(1)
    }

    @Test
    fun `createQuestion seeds an initial forecast row`() = runTest {
        repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)

        assertThat(forecastDao.storedForecasts).hasSize(1)
        assertThat(forecastDao.storedForecasts[0].forecast).isEqualTo(0.7)
    }

    @Test
    fun `createQuestion sets lastPredictionDate`() = runTest {
        repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)

        coVerify { prefs.setLastPredictionDate(any()) }
    }

    // --- addForecast (optimistic) ---

    @Test
    fun `addForecast applies local update and enqueues without an API key`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", latestForecast = 0.5)))
        every { prefs.apiKey } returns null

        repository.addForecast("q1", 0.8)

        assertThat(dao.storedQuestions.first { it.id == "q1" }.latestForecast).isEqualTo(0.8)
        assertThat(pendingDao.stored.single().type).isEqualTo(PendingMutationEntity.TYPE_ADD_FORECAST)
        assertThat(api.addForecastCalls).isEmpty()
    }

    @Test
    fun `addForecast triggers sync and inserts a forecast row`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1")))

        repository.addForecast("q1", 0.8)

        assertThat(scheduleCallCount).isEqualTo(1)
        assertThat(forecastDao.storedForecasts.map { it.forecast }).contains(0.8)
    }

    @Test
    fun `addForecast sets lastPredictionDate`() = runTest {
        repository.addForecast("q1", 0.8)

        coVerify { prefs.setLastPredictionDate(any()) }
    }

    // --- resolveQuestion (optimistic) ---

    @Test
    fun `resolveQuestion applies local update and enqueues`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", resolved = false)))

        repository.resolveQuestion("q1", Resolution.YES)

        assertThat(dao.storedQuestions[0].resolved).isTrue()
        assertThat(dao.storedQuestions[0].resolution).isEqualTo("YES")
        assertThat(dao.storedQuestions[0].resolvedAtEpochMs).isNotNull()
        assertThat(pendingDao.stored.single().type).isEqualTo(PendingMutationEntity.TYPE_RESOLVE)
        assertThat(api.resolveQuestionCalls).isEmpty()
        assertThat(scheduleCallCount).isEqualTo(1)
    }

    // --- a temp id that has since become a server id ---

    /** What the sync does when a queued create lands: server row in, temp row out. */
    private suspend fun createdOnServerAs(serverId: String, localId: String) {
        dao.upsertAll(listOf(TestData.questionEntity(id = serverId)))
        dao.deleteById(localId)
        pendingDao.deleteByQuestion(localId)
        repository.noteCreated(localId, serverId)
    }

    @Test
    fun `a change made through a temp id after the create synced lands on the server row`() = runTest {
        val localId = repository.createQuestion("Opened before sync", LocalDate.now().plusDays(3), 0.5)
        createdOnServerAs("srv1", localId)

        // The detail sheet was opened on the temp id and is still showing.
        repository.addForecast(localId, 0.8)
        repository.addComment(localId, "still here")

        assertThat(dao.storedQuestions.single().id).isEqualTo("srv1")
        assertThat(dao.storedQuestions.single().latestForecast).isEqualTo(0.8)
        assertThat(forecastDao.storedForecasts.last().questionId).isEqualTo("srv1")
        assertThat(commentDao.storedComments.single().questionId).isEqualTo("srv1")
        assertThat(pendingDao.stored.map { it.questionLocalId }).containsExactly("srv1", "srv1")
    }

    @Test
    fun `a question is still found by its temp id after the create synced`() = runTest {
        val localId = repository.createQuestion("Opened before sync", LocalDate.now().plusDays(3), 0.5)
        createdOnServerAs("srv1", localId)

        assertThat(repository.getQuestion(localId)?.id).isEqualTo("srv1")
    }

    @Test
    fun `deleting through a temp id after the create synced deletes the server question`() = runTest {
        val localId = repository.createQuestion("Opened before sync", LocalDate.now().plusDays(3), 0.5)
        createdOnServerAs("srv1", localId)

        repository.deleteQuestion(localId)

        assertThat(dao.storedQuestions).isEmpty()
        // Not the "never reached the server" shortcut: the server has it now.
        val queued = pendingDao.stored.single()
        assertThat(queued.type).isEqualTo(PendingMutationEntity.TYPE_DELETE)
        assertThat(queued.questionLocalId).isEqualTo("srv1")
    }

    // --- adoptApiKey (a different key was accepted) ---

    /** A cache and a queue left behind by [user], whose id is in prefs. */
    private suspend fun cachedAccount(user: String): () -> String? {
        var stored: String? = user
        every { prefs.userId } answers { stored }
        every { prefs.userId = any() } answers { stored = firstArg() }
        dao.upsertAll(listOf(TestData.questionEntity(id = "old-q")))
        forecastDao.upsertAll(
            listOf(ForecastEntity(questionId = "old-q", forecast = 0.3, createdAtEpochMs = 1, userId = user)),
        )
        repository.addForecast("old-q", 0.4)
        repository.createQuestion("Queued offline", LocalDate.now().plusDays(3), 0.5)
        return { stored }
    }

    private fun feedOf(user: String, vararg ids: String) = TestData.questionsResponse(
        items = ids.map {
            TestData.questionDto(id = it, forecasts = listOf(ForecastDto(user, 0.5, "2020-01-02T00:00:00Z", null)))
        },
    )

    @Test
    fun `a key for another account replaces the cache and drops the old account's queue`() = runTest {
        val storedUser = cachedAccount("alice")
        api.getQuestionsResponse = { feedOf("bob", "bob-q1", "bob-q2") }

        val cleared = repository.adoptApiKey()

        assertThat(cleared).isTrue()
        // Nothing of alice's is left: not her synced question, not her unsynced
        // one, and no queued change that would now be sent as bob.
        assertThat(dao.storedQuestions.map { it.id }).containsExactly("bob-q1", "bob-q2")
        assertThat(forecastDao.storedForecasts.map { it.questionId }.toSet()).containsExactly("bob-q1", "bob-q2")
        assertThat(pendingDao.stored).isEmpty()
        assertThat(storedUser()).isEqualTo("bob")
        assertThat(dueNotifications.dismissAllCount).isEqualTo(1)
    }

    @Test
    fun `a new key for the same account keeps the cache and the queue`() = runTest {
        val storedUser = cachedAccount("alice")
        val queuedBefore = pendingDao.stored
        scheduleCallCount = 0
        // old-q is beyond what this page shows; it must not be pruned by the check.
        api.getQuestionsResponse = { feedOf("alice", "other-q") }

        val cleared = repository.adoptApiKey()

        assertThat(cleared).isFalse()
        assertThat(dao.storedQuestions.map { it.id }).contains("old-q")
        assertThat(pendingDao.stored).isEqualTo(queuedBefore)
        assertThat(storedUser()).isEqualTo("alice")
        // The waiting changes get sent with the new key.
        assertThat(scheduleCallCount).isEqualTo(1)
        assertThat(dueNotifications.dismissAllCount).isEqualTo(0)
    }

    @Test
    fun `an account that can't be identified is treated as a different one`() = runTest {
        cachedAccount("alice")
        // The new key's feed has no forecasts to recognise anyone by.
        api.getQuestionsResponse = { TestData.questionsResponse(items = emptyList()) }

        assertThat(repository.adoptApiKey()).isTrue()

        assertThat(dao.storedQuestions).isEmpty()
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `nothing is cleared when the new key's feed can't be fetched`() = runTest {
        val storedUser = cachedAccount("alice")
        val queuedBefore = pendingDao.stored
        api.getQuestionsResponse = { throw java.io.IOException("timeout") }

        val failure = runCatching { repository.adoptApiKey() }.exceptionOrNull()

        assertThat(failure).isInstanceOf(java.io.IOException::class.java)
        assertThat(dao.storedQuestions.map { it.id }).contains("old-q")
        assertThat(pendingDao.stored).isEqualTo(queuedBefore)
        assertThat(storedUser()).isEqualTo("alice")
    }

    // --- ready-to-resolve notifications ---

    private val overdue = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli()

    @Test
    fun `resolving a question retires its notification and reports how many are still due`() = runTest {
        dao.upsertAll(
            listOf(
                TestData.questionEntity(id = "q1", resolveByEpochMs = overdue),
                TestData.questionEntity(id = "q2", resolveByEpochMs = overdue),
            ),
        )

        repository.resolveQuestion("q1", Resolution.YES)
        repository.resolveQuestion("q2", Resolution.NO)

        // The second count of 0 is what takes the group summary down too.
        assertThat(dueNotifications.dismissed).containsExactly("q1" to 1, "q2" to 0).inOrder()
    }

    @Test
    fun `pushing the resolve date past today retires the notification, other edits do not`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", resolveByEpochMs = overdue)))

        repository.editQuestion("q1", title = "Reworded")
        assertThat(dueNotifications.dismissed).isEmpty()

        repository.editQuestion("q1", resolveBy = LocalDate.now().plusWeeks(1))
        assertThat(dueNotifications.dismissed).containsExactly("q1" to 0)
    }

    @Test
    fun `moving the resolve date to a day that is still due keeps the notification`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", resolveByEpochMs = overdue)))

        repository.editQuestion("q1", resolveBy = LocalDate.now())

        assertThat(dueNotifications.dismissed).isEmpty()
    }

    @Test
    fun `deleting a question retires its notification`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", resolveByEpochMs = overdue)))

        repository.deleteQuestion("q1")

        assertThat(dueNotifications.dismissed).containsExactly("q1" to 0)
    }

    @Test
    fun `a non-exclusive multiple-choice question retires its notification once every option is resolved`() = runTest {
        dao.upsertAll(
            listOf(TestData.questionEntity(id = "mc", questionType = "MULTIPLE_CHOICE", resolveByEpochMs = overdue)),
        )
        optionDao.upsertAll(
            listOf(
                TestData.optionEntity(id = "a", questionId = "mc"),
                TestData.optionEntity(id = "b", questionId = "mc"),
            ),
        )

        repository.resolveOption("mc", "a", resolvedYes = true)
        assertThat(dueNotifications.dismissed).isEmpty()

        repository.resolveOption("mc", "b", resolvedYes = false)
        assertThat(dueNotifications.dismissed).containsExactly("mc" to 0)
    }

    // --- editQuestion (optimistic) ---

    @Test
    fun `editQuestion applies local update and enqueues`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", title = "Old")))

        repository.editQuestion("q1", title = "New")

        assertThat(dao.storedQuestions[0].title).isEqualTo("New")
        assertThat(pendingDao.stored.single().type).isEqualTo(PendingMutationEntity.TYPE_EDIT)
        assertThat(api.editQuestionCalls).isEmpty()
    }

    // --- deleteQuestion (optimistic) ---

    @Test
    fun `deleteQuestion of a server-id row removes it locally and enqueues DELETE`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1")))

        repository.deleteQuestion("q1")

        assertThat(dao.storedQuestions).isEmpty()
        assertThat(pendingDao.stored.single().type).isEqualTo(PendingMutationEntity.TYPE_DELETE)
        assertThat(api.deleteQuestionCalls).isEmpty()
    }

    @Test
    fun `deleteQuestion of a local-id row collapses the queued CREATE`() = runTest {
        // Simulate offline create
        val localId = repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)
        assertThat(pendingDao.stored).hasSize(1) // CREATE is queued

        // Now delete it before it syncs — should collapse to a noop
        repository.deleteQuestion(localId)

        assertThat(dao.storedQuestions).isEmpty()
        assertThat(pendingDao.stored).isEmpty()
    }

    // --- setSharedPublicly (optimistic) ---

    @Test
    fun `setSharedPublicly applies local update and enqueues`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1").copy(sharedPublicly = false)))

        repository.setSharedPublicly("q1", sharedPublicly = true, unlisted = false)

        assertThat(dao.storedQuestions[0].sharedPublicly).isTrue()
        assertThat(pendingDao.stored.single().type).isEqualTo(PendingMutationEntity.TYPE_SET_SHARED)
    }

    // --- addComment (optimistic) ---

    @Test
    fun `addComment inserts local comment and enqueues without calling API`() = runTest {
        val result = repository.addComment("q1", "Nice!")

        assertThat(result.comment).isEqualTo("Nice!")
        assertThat(commentDao.storedComments.single().comment).isEqualTo("Nice!")
        assertThat(pendingDao.stored.single().type).isEqualTo(PendingMutationEntity.TYPE_ADD_COMMENT)
        assertThat(api.addCommentCalls).isEmpty()
    }

    // --- sync-issue helpers ---

    @Test
    fun `discardErroredMutation of CREATE also deletes local duplicate if server has it`() = runTest {
        // Simulate the bug state: local-id row + server-id row both present,
        // CREATE mutation in ERRORED status.
        val localId = repository.createQuestion("Dup?", LocalDate.of(2030, 1, 1), 0.5)
        // Pretend a refresh has put a server copy in the cache.
        dao.upsertAll(
            listOf(
                TestData.questionEntity(
                    id = "server-id-real",
                    title = "Dup?",
                    createdAtEpochMs = System.currentTimeMillis(),
                )
            )
        )
        // Mark the CREATE mutation as errored to mimic a failed reconciliation.
        val mutationId = pendingDao.stored.single().id
        pendingDao.markErrored(mutationId, "no matching server row appeared")

        repository.discardErroredMutation(mutationId)

        // Mutation gone, AND local duplicate cleaned up, server row stays.
        assertThat(pendingDao.stored).isEmpty()
        assertThat(dao.storedQuestions.map { it.id }).containsExactly("server-id-real")
        assertThat(dao.storedQuestions.map { it.id }).doesNotContain(localId)
    }

    @Test
    fun `discardErroredMutation of CREATE keeps local row when server has no copy`() = runTest {
        val localId = repository.createQuestion("Solo?", LocalDate.of(2030, 1, 1), 0.5)
        val mutationId = pendingDao.stored.single().id
        pendingDao.markErrored(mutationId, "HTTP 500")

        repository.discardErroredMutation(mutationId)

        // Mutation gone, but local row stays (no server copy to assume).
        assertThat(pendingDao.stored).isEmpty()
        assertThat(dao.storedQuestions.map { it.id }).containsExactly(localId)
    }

    @Test
    fun `discardErroredMutation of CREATE keeps the local row when only an older same-titled question exists`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "older", title = "Again?")))
        val localId = repository.createQuestion("Again?", LocalDate.of(2030, 1, 1), 0.5)
        val mutation = pendingDao.stored.single()
        // The create was sent once; "older" already existed then.
        pendingDao.updatePayload(
            mutation.id,
            enqueuer.encodeCreate(
                enqueuer.decodeCreate(mutation.payloadJson).copy(knownSameTitleIds = listOf("older")),
            ),
        )
        pendingDao.markErrored(mutation.id, "HTTP 500")

        repository.discardErroredMutation(mutation.id)

        assertThat(dao.storedQuestions.map { it.id }).containsExactly("older", localId)
    }

    @Test
    fun `discardErroredMutation of CREATE drops the local row once the send is known to have worked`() = runTest {
        val localId = repository.createQuestion("Sent?", LocalDate.of(2030, 1, 1), 0.5)
        val mutation = pendingDao.stored.single()
        pendingDao.updatePayload(
            mutation.id,
            enqueuer.encodeCreate(
                enqueuer.decodeCreate(mutation.payloadJson)
                    .copy(knownSameTitleIds = emptyList(), serverUrl = "https://fatebook.io/q/sent--cmsent000001"),
            ),
        )
        pendingDao.markErrored(mutation.id, "no server row matched")

        repository.discardErroredMutation(mutation.id)

        assertThat(dao.storedQuestions.map { it.id }).doesNotContain(localId)
    }

    @Test
    fun `retryAllErroredMutations clears errored rows and schedules sync`() = runTest {
        // Manually insert an errored mutation
        pendingDao.insert(
            PendingMutationEntity(
                type = PendingMutationEntity.TYPE_ADD_FORECAST,
                questionLocalId = "q1",
                payloadJson = "{\"forecast\":0.7}",
                createdAtEpochMs = 0,
                status = PendingMutationEntity.STATUS_ERRORED,
                attemptCount = 5,
                lastError = "HTTP 500",
            )
        )

        repository.retryAllErroredMutations()

        assertThat(pendingDao.stored.single().status).isEqualTo(PendingMutationEntity.STATUS_PENDING)
        assertThat(scheduleCallCount).isEqualTo(1)
    }

    // --- validateApiKey ---

    @Test
    fun `checkApiKey accepts a key the API answers for`() = runTest {
        assertThat(repository.checkApiKey()).isEqualTo(ApiKeyCheck.Valid)
    }

    @Test
    fun `checkApiKey reports a network failure as no connection`() = runTest {
        api.validateApiKeyError = java.io.IOException("Unable to resolve host")

        assertThat(repository.checkApiKey()).isEqualTo(ApiKeyCheck.NoConnection)
    }

    @Test
    fun `checkApiKey reports an unauthorized answer as a rejected key`() = runTest {
        api.validateApiKeyError = retrofit2.HttpException(
            retrofit2.Response.error<Any>(401, "".toResponseBody()),
        )

        assertThat(repository.checkApiKey()).isEqualTo(ApiKeyCheck.Rejected)
    }

    @Test
    fun `checkApiKey reports an outage or rate limit as a server error`() = runTest {
        api.validateApiKeyError = retrofit2.HttpException(
            retrofit2.Response.error<Any>(503, "".toResponseBody()),
        )

        assertThat(repository.checkApiKey()).isEqualTo(ApiKeyCheck.ServerError(503))
    }

    @Test
    fun `checkApiKey treats an unreadable answer as a rejected key`() = runTest {
        api.validateApiKeyError = RuntimeException("Unauthorized")

        assertThat(repository.checkApiKey()).isEqualTo(ApiKeyCheck.Rejected)
    }

    // --- forecast storage during refresh ---

    @Test
    fun `refresh stores forecasts alongside questions`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            forecasts = listOf(
                ForecastDto("u1", 0.3, "2020-01-01T00:00:00Z", null),
                ForecastDto("u1", 0.7, "2020-02-01T00:00:00Z", null),
            ),
        )
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(forecastDao.storedForecasts).hasSize(2)
        assertThat(forecastDao.storedForecasts.map { it.forecast }).containsExactly(0.3, 0.7)
    }

    // --- loadAllQuestions ---

    @Test
    fun `loadAllQuestions fetches all pages`() = runTest {
        api.getQuestionsResponse = { cursor ->
            when (cursor) {
                null -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q1")),
                    nextCursor = 2,
                )
                2 -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q2")),
                    nextCursor = 3,
                )
                3 -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q3")),
                )
                else -> TestData.questionsResponse()
            }
        }

        repository.loadAllQuestions()

        assertThat(dao.storedQuestions.map { it.id }).containsExactly("q1", "q2", "q3")
        assertThat(repository.hasMore()).isFalse()
    }

    // --- observe flows ---

    @Test
    fun `observeActive maps entities to domain models`() = runTest {
        val entity = TestData.questionEntity(
            id = "q1",
            title = "Test?",
            resolved = false,
            resolution = null,
            latestForecast = 0.75,
        )
        dao.upsertAll(listOf(entity))

        repository.observeActive().test {
            val questions = awaitItem()
            assertThat(questions).hasSize(1)
            assertThat(questions[0].id).isEqualTo("q1")
            assertThat(questions[0].title).isEqualTo("Test?")
            assertThat(questions[0].yourLatestForecast).isEqualTo(0.75)
            assertThat(questions[0].resolved).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    // --- mapper edge cases ---

    @Test
    fun `toEntity extracts latest forecast by createdAt`() = runTest {
        val dto = TestData.questionDto(
            forecasts = listOf(
                ForecastDto("u1", 0.3, "2020-01-01T00:00:00Z", null),
                ForecastDto("u1", 0.9, "2020-06-01T00:00:00Z", null),
                ForecastDto("u1", 0.5, "2020-03-01T00:00:00Z", null),
            )
        )
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(dao.storedQuestions[0].latestForecast).isEqualTo(0.9)
    }

    @Test
    fun `latest forecast on a shared question is the signed-in user's, not the last forecaster's`() = runTest {
        every { prefs.userId } returns "me"
        val dto = TestData.questionDto(
            forecasts = listOf(
                ForecastDto("me", 0.3, "2020-01-01T00:00:00Z", null),
                ForecastDto("friend", 0.9, "2020-06-01T00:00:00Z", null),
            ),
        )
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(dao.storedQuestions[0].latestForecast).isEqualTo(0.3)
        // Everyone's forecasts are still cached for the shared history view.
        assertThat(forecastDao.storedForecasts).hasSize(2)
    }

    @Test
    fun `a shared question the user has not forecast on has no latest forecast`() = runTest {
        every { prefs.userId } returns "me"
        val dto = TestData.questionDto(
            forecasts = listOf(ForecastDto("friend", 0.9, "2020-06-01T00:00:00Z", "2099-01-01T00:00:00Z")),
        )
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(dao.storedQuestions[0].latestForecast).isNull()
        // The question still hides forecasts, whoever made the last one.
        assertThat(dao.storedQuestions[0].forecastHiddenUntilEpochMs)
            .isEqualTo(Instant.parse("2099-01-01T00:00:00Z").toEpochMilli())
    }

    @Test
    fun `option latest forecast is the signed-in user's`() = runTest {
        every { prefs.userId } returns "me"
        val dto = TestData.questionDto(
            questionType = "MULTIPLE_CHOICE",
            options = listOf(TestData.optionDto(id = "a")),
            forecasts = listOf(
                ForecastDto("me", 0.2, "2020-01-01T00:00:00Z", null, optionId = "a"),
                ForecastDto("friend", 0.8, "2020-06-01T00:00:00Z", null, optionId = "a"),
            ),
        )
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(optionDao.storedOptions.single().latestForecast).isEqualTo(0.2)
    }

    @Test
    fun `the first refresh already knows whose forecasts are yours`() = runTest {
        // Nothing stored yet: the id is inferred from this very response.
        var stored: String? = null
        every { prefs.userId } answers { stored }
        every { prefs.userId = any() } answers { stored = firstArg() }
        fun fc(user: String, p: Double, at: String) = ForecastDto(user, p, at, null)
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(
                    TestData.questionDto(
                        id = "shared",
                        forecasts = listOf(fc("me", 0.3, "2020-01-01T00:00:00Z"), fc("friend", 0.9, "2020-06-01T00:00:00Z")),
                    ),
                    TestData.questionDto(id = "mine", forecasts = listOf(fc("me", 0.6, "2020-01-01T00:00:00Z"))),
                ),
            )
        }

        repository.refresh()

        assertThat(dao.storedQuestions.first { it.id == "shared" }.latestForecast).isEqualTo(0.3)
    }

    @Test
    fun `observeOwnForecasts drops other people's forecasts and keeps unsynced local ones`() = runTest {
        every { prefs.userId } returns "me"
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1")))
        forecastDao.upsertAll(
            listOf(
                ForecastEntity(questionId = "q1", forecast = 0.3, createdAtEpochMs = 1, userId = "me"),
                ForecastEntity(questionId = "q1", forecast = 0.9, createdAtEpochMs = 2, userId = "friend"),
                ForecastEntity(questionId = "q1", forecast = 0.5, createdAtEpochMs = 3, userId = null),
            ),
        )

        val own = repository.observeOwnForecasts().first()

        assertThat(own.map { it.forecast }).containsExactly(0.3, 0.5)
    }

    @Test
    fun `observeOwnForecasts keeps everything while the user id is unknown`() = runTest {
        every { prefs.userId } returns null
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1")))
        forecastDao.upsertAll(
            listOf(
                ForecastEntity(questionId = "q1", forecast = 0.3, createdAtEpochMs = 1, userId = "a"),
                ForecastEntity(questionId = "q1", forecast = 0.9, createdAtEpochMs = 2, userId = "b"),
            ),
        )

        assertThat(repository.observeOwnForecasts().first()).hasSize(2)
    }

    @Test
    fun `parseInstant handles ISO 8601 format`() = runTest {
        val dto = TestData.questionDto(resolveBy = "2030-06-01T12:30:00Z")
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(dao.storedQuestions[0].resolveByEpochMs)
            .isEqualTo(Instant.parse("2030-06-01T12:30:00Z").toEpochMilli())
    }

    @Test
    fun `parseInstant handles date-only format`() = runTest {
        val dto = TestData.questionDto(resolveBy = "2030-06-01")
        api.getQuestionsResponse = { QuestionsResponseDto(listOf(dto), null) }

        repository.refresh()

        assertThat(dao.storedQuestions[0].resolveByEpochMs)
            .isEqualTo(Instant.parse("2030-06-01T00:00:00Z").toEpochMilli())
    }

    // --- countReadyToResolve ---

    @Test
    fun `countReadyToResolve returns count of unresolved past-due questions`() = runTest {
        val pastDue = TestData.questionEntity(
            id = "q1",
            resolved = false,
            resolveByEpochMs = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli(),
        )
        val futureDue = TestData.questionEntity(
            id = "q2",
            resolved = false,
            resolveByEpochMs = Instant.parse("2099-01-01T00:00:00Z").toEpochMilli(),
        )
        val resolvedPastDue = TestData.questionEntity(
            id = "q3",
            resolved = true,
            resolveByEpochMs = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli(),
        )
        dao.upsertAll(listOf(pastDue, futureDue, resolvedPastDue))

        val count = repository.countReadyToResolve()

        assertThat(count).isEqualTo(1)
    }

    @Test
    fun `count flows follow the cache without loading the rows`() = runTest {
        val pastDue = Instant.parse("2020-01-01T00:00:00Z").toEpochMilli()
        val future = Instant.parse("2099-01-01T00:00:00Z").toEpochMilli()
        dao.upsertAll(
            listOf(
                TestData.questionEntity(id = "due", resolved = false, resolveByEpochMs = pastDue),
                TestData.questionEntity(id = "open", resolved = false, resolveByEpochMs = future),
                TestData.questionEntity(id = "done", resolved = true, resolveByEpochMs = pastDue),
            ),
        )

        assertThat(repository.observeReadyToResolveCount().first()).isEqualTo(1)
        assertThat(repository.observeActiveCount().first()).isEqualTo(2)

        repository.resolveQuestion("due", Resolution.NO)

        assertThat(repository.observeReadyToResolveCount().first()).isEqualTo(0)
        assertThat(repository.observeActiveCount().first()).isEqualTo(1)
    }

    // --- options, tags, forecast metadata (schema v11) ---

    @Test
    fun `refresh stores question type and tags in the cache`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            questionType = "BINARY",
            tags = listOf(TagDto(id = "t1", name = "work"), TagDto(id = "t2", name = "health")),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        val entity = dao.storedQuestions.single()
        assertThat(entity.questionType).isEqualTo("BINARY")
        assertThat(entity.tagsJson).isEqualTo("""["work","health"]""")
    }

    @Test
    fun `tags round-trip from cache to domain model`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            tags = listOf(TagDto(id = "t1", name = "work")),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }
        repository.refresh()

        repository.observeActive().test {
            assertThat(awaitItem().single().tags).containsExactly("work")
        }
    }

    @Test
    fun `refresh stores forecast user metadata and optionId`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            forecasts = listOf(
                ForecastDto(
                    userId = "user1",
                    forecast = 0.7,
                    createdAt = "2020-01-02T00:00:00Z",
                    hideForecastsUntil = null,
                    user = UserDto(name = "Alice", id = "user1"),
                    optionId = "opt1",
                ),
            ),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        val forecast = forecastDao.storedForecasts.single()
        assertThat(forecast.userId).isEqualTo("user1")
        assertThat(forecast.userName).isEqualTo("Alice")
        assertThat(forecast.optionId).isEqualTo("opt1")
    }

    @Test
    fun `option latest forecast is derived from question-level forecasts by optionId`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            questionType = "MULTIPLE_CHOICE",
            options = listOf(
                TestData.optionDto(id = "optA", text = "A"),
                TestData.optionDto(id = "optB", text = "B"),
            ),
            forecasts = listOf(
                ForecastDto("u1", 0.2, "2020-01-02T00:00:00Z", null, null, "optA"),
                ForecastDto("u1", 0.6, "2020-01-03T00:00:00Z", null, null, "optA"),
                ForecastDto("u1", 0.9, "2020-01-04T00:00:00Z", null, null, "optB"),
            ),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        val optionA = optionDao.storedOptions.single { it.id == "optA" }
        val optionB = optionDao.storedOptions.single { it.id == "optB" }
        assertThat(optionA.latestForecast).isEqualTo(0.6)
        assertThat(optionB.latestForecast).isEqualTo(0.9)
    }

    @Test
    fun `option-only forecasts do not become the question-level latest forecast`() = runTest {
        val dto = TestData.questionDto(
            id = "q1",
            questionType = "MULTIPLE_CHOICE",
            forecasts = listOf(
                ForecastDto("u1", 0.7, "2020-01-02T00:00:00Z", null, null, null),
                ForecastDto("u1", 0.99, "2020-01-05T00:00:00Z", null, null, "optA"),
            ),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        assertThat(dao.storedQuestions.single().latestForecast).isEqualTo(0.7)
    }

    @Test
    fun `observeActive joins options onto their question`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")))
        optionDao.upsertAll(
            listOf(
                TestData.optionEntity(id = "optA", questionId = "q1", text = "A"),
                TestData.optionEntity(id = "optB", questionId = "q1", text = "B"),
            ),
        )

        repository.observeActive().test {
            val question = awaitItem().single()
            assertThat(question.type).isEqualTo(QuestionType.MULTIPLE_CHOICE)
            assertThat(question.options.map { it.text }).containsExactly("A", "B")
        }
    }

    @Test
    fun `refresh replaces stale option rows`() = runTest {
        optionDao.upsertAll(listOf(TestData.optionEntity(id = "stale", questionId = "q1")))
        val dto = TestData.questionDto(
            id = "q1",
            questionType = "MULTIPLE_CHOICE",
            options = listOf(TestData.optionDto(id = "fresh", text = "Fresh")),
        )
        api.getQuestionsResponse = { TestData.questionsResponse(items = listOf(dto)) }

        repository.refresh()

        assertThat(optionDao.storedOptions.map { it.id }).containsExactly("fresh")
    }

    @Test
    fun `refresh fetches all pages once full-history mode is on`() = runTest {
        every { prefs.fullHistorySynced } returns flowOf(true)
        api.getQuestionsResponse = { cursor ->
            when (cursor) {
                null -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q1")),
                    nextCursor = 1,
                )
                else -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q2")),
                    nextCursor = null,
                )
            }
        }

        repository.refresh()

        assertThat(api.getQuestionsCalls).containsExactly(null, 1).inOrder()
        assertThat(dao.storedQuestions.map { it.id }).containsExactly("q1", "q2")
        assertThat(repository.hasMore()).isFalse()
    }

    @Test
    fun `full-history refresh prunes questions missing from the complete fetch`() = runTest {
        every { prefs.fullHistorySynced } returns flowOf(true)
        dao.upsertAll(listOf(TestData.questionEntity(id = "stale")))
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "keep")))
        }

        repository.refresh()

        assertThat(dao.storedQuestions.map { it.id }).containsExactly("keep")
    }

    @Test
    fun `loadAllQuestions reports progress per page`() = runTest {
        api.getQuestionsResponse = { cursor ->
            when (cursor) {
                null -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q1"), TestData.questionDto(id = "q2")),
                    nextCursor = 2,
                )
                else -> TestData.questionsResponse(
                    items = listOf(TestData.questionDto(id = "q3")),
                    nextCursor = null,
                )
            }
        }

        val progress = mutableListOf<Int>()
        repository.loadAllQuestions { progress.add(it) }

        assertThat(progress).containsExactly(2, 3).inOrder()
    }

    @Test
    fun `createQuestion stores tags optimistically and in the payload`() = runTest {
        repository.createQuestion(
            title = "Tagged?",
            resolveBy = LocalDate.of(2030, 1, 1),
            forecast = 0.5,
            tags = listOf("work", "health"),
        )

        assertThat(dao.storedQuestions.single().tagsJson).isEqualTo("""["work","health"]""")
        val payload = enqueuer.decodeCreate(pendingDao.stored.single().payloadJson)
        assertThat(payload.tags).containsExactly("work", "health").inOrder()
    }

    @Test
    fun `getQuestion joins options for a single cached question`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")))
        optionDao.upsertAll(listOf(TestData.optionEntity(id = "optA", questionId = "q1")))

        val question = repository.getQuestion("q1")

        assertThat(question?.type).isEqualTo(QuestionType.MULTIPLE_CHOICE)
        assertThat(question?.options?.map { it.id }).containsExactly("optA")
        assertThat(repository.getQuestion("missing")).isNull()
    }

    @Test
    fun `getForecastsForQuestion returns domain forecasts with user metadata`() = runTest {
        forecastDao.upsertAll(
            listOf(
                dev.russell.fatebook.data.local.ForecastEntity(
                    questionId = "q1",
                    forecast = 0.6,
                    createdAtEpochMs = 1000L,
                    userId = "u1",
                    userName = "Alice",
                    optionId = "optA",
                ),
                dev.russell.fatebook.data.local.ForecastEntity(
                    questionId = "other",
                    forecast = 0.9,
                    createdAtEpochMs = 2000L,
                ),
            ),
        )

        val forecasts = repository.getForecastsForQuestion("q1")

        val forecast = forecasts.single()
        assertThat(forecast.userName).isEqualTo("Alice")
        assertThat(forecast.userId).isEqualTo("u1")
        assertThat(forecast.optionId).isEqualTo("optA")
        assertThat(forecast.forecast).isEqualTo(0.6)
    }

    // --- multiple-choice mutations ---

    @Test
    fun `addForecast with optionId updates the option, not the question`() = runTest {
        dao.upsertAll(
            listOf(
                TestData.questionEntity(
                    id = "q1",
                    questionType = "MULTIPLE_CHOICE",
                    latestForecast = null,
                    latestForecastAtEpochMs = null,
                ),
            ),
        )
        optionDao.upsertAll(
            listOf(TestData.optionEntity(id = "optA", questionId = "q1", latestForecast = 0.4)),
        )

        repository.addForecast("q1", 0.8, optionId = "optA")

        assertThat(optionDao.storedOptions.single().latestForecast).isEqualTo(0.8)
        assertThat(dao.storedQuestions.single().latestForecast).isNull()
        val forecast = forecastDao.storedForecasts.single()
        assertThat(forecast.optionId).isEqualTo("optA")
        val mutation = pendingDao.stored.single()
        assertThat(mutation.type).isEqualTo(PendingMutationEntity.TYPE_ADD_FORECAST)
        assertThat(enqueuer.decodeForecast(mutation.payloadJson).optionId).isEqualTo("optA")
    }

    @Test
    fun `resolveMultipleChoice to an option marks winner YES and others NO`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")))
        optionDao.upsertAll(
            listOf(
                TestData.optionEntity(id = "optA", questionId = "q1", text = "Alpha"),
                TestData.optionEntity(id = "optB", questionId = "q1", text = "Beta"),
            ),
        )

        repository.resolveMultipleChoice("q1", "Beta")

        val optionA = optionDao.storedOptions.single { it.id == "optA" }
        val optionB = optionDao.storedOptions.single { it.id == "optB" }
        assertThat(optionA.resolution).isEqualTo("NO")
        assertThat(optionB.resolution).isEqualTo("YES")
        val question = dao.storedQuestions.single()
        assertThat(question.resolved).isTrue()
        assertThat(question.resolution).isEqualTo("YES")
        val payload = enqueuer.decodeResolve(pendingDao.stored.single().payloadJson)
        assertThat(payload.resolution).isEqualTo("Beta")
        assertThat(payload.questionType).isEqualTo("MULTIPLE_CHOICE")
        assertThat(payload.optionId).isNull()
    }

    @Test
    fun `resolveMultipleChoice OTHER marks all options NO and question NO`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")))
        optionDao.upsertAll(
            listOf(
                TestData.optionEntity(id = "optA", questionId = "q1", text = "Alpha"),
                TestData.optionEntity(id = "optB", questionId = "q1", text = "Beta"),
            ),
        )

        repository.resolveMultipleChoice("q1", McResolution.OTHER)

        assertThat(optionDao.storedOptions.map { it.resolution }).containsExactly("NO", "NO")
        assertThat(dao.storedQuestions.single().resolution).isEqualTo("NO")
    }

    @Test
    fun `resolveMultipleChoice AMBIGUOUS leaves options unresolved`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")))
        optionDao.upsertAll(
            listOf(TestData.optionEntity(id = "optA", questionId = "q1", text = "Alpha")),
        )

        repository.resolveMultipleChoice("q1", McResolution.AMBIGUOUS)

        assertThat(optionDao.storedOptions.single().resolution).isNull()
        assertThat(dao.storedQuestions.single().resolution).isEqualTo("AMBIGUOUS")
    }

    @Test
    fun `resolveOption resolves the parent once all options are resolved`() = runTest {
        dao.upsertAll(listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")))
        optionDao.upsertAll(
            listOf(
                TestData.optionEntity(id = "optA", questionId = "q1"),
                TestData.optionEntity(id = "optB", questionId = "q1"),
            ),
        )

        repository.resolveOption("q1", "optA", resolvedYes = true)
        // Only one option resolved so far — parent must stay open.
        assertThat(dao.storedQuestions.single().resolved).isFalse()

        repository.resolveOption("q1", "optB", resolvedYes = false)

        val question = dao.storedQuestions.single()
        assertThat(question.resolved).isTrue()
        assertThat(question.resolution).isEqualTo("YES")
        val payloads = pendingDao.stored.map { enqueuer.decodeResolve(it.payloadJson) }
        assertThat(payloads.map { it.optionId }).containsExactly("optA", "optB")
        assertThat(payloads.map { it.resolution }).containsExactly("YES", "NO")
    }
}
