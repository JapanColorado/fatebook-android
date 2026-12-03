package dev.russell.fatebook.data.sync

import com.google.common.truth.Truth.assertThat
import com.squareup.moshi.Moshi
import dev.russell.fatebook.data.local.PendingMutationEntity
import dev.russell.fatebook.data.local.Transactor
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.repository.QuestionRepository
import dev.russell.fatebook.testutil.FakeCommentDao
import dev.russell.fatebook.testutil.FakeFatebookApi
import dev.russell.fatebook.testutil.FakeForecastDao
import dev.russell.fatebook.testutil.FakeOptionDao
import dev.russell.fatebook.testutil.FakePendingMutationDao
import dev.russell.fatebook.testutil.FakeQuestionDao
import dev.russell.fatebook.testutil.NoDueNotifications
import dev.russell.fatebook.testutil.TestData
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.time.Instant
import java.time.LocalDate

class SyncRunnerTest {

    private lateinit var api: FakeFatebookApi
    private lateinit var questionDao: FakeQuestionDao
    private lateinit var forecastDao: FakeForecastDao
    private lateinit var commentDao: FakeCommentDao
    private lateinit var pendingDao: FakePendingMutationDao
    private lateinit var prefs: UserPreferences
    private lateinit var enqueuer: MutationEnqueuer
    private lateinit var repository: QuestionRepository
    private lateinit var runner: SyncRunner
    private var widgetRefreshCount = 0

    @Before
    fun setup() {
        api = FakeFatebookApi()
        questionDao = FakeQuestionDao()
        forecastDao = FakeForecastDao()
        commentDao = FakeCommentDao()
        pendingDao = FakePendingMutationDao()
        prefs = mockk(relaxed = true)
        every { prefs.apiKey } returns "test-api-key"
        every { prefs.fullHistorySynced } returns flowOf(false)
        enqueuer = MutationEnqueuer(pendingDao, Moshi.Builder().build())
        val transactor = Transactor { block -> block() }
        val noopScheduler = SyncScheduler { /* tests drive the runner directly */ }
        repository = QuestionRepository(
            api = api,
            dao = questionDao,
            forecastDao = forecastDao,
            commentDao = commentDao,
            optionDao = FakeOptionDao(),
            pendingDao = pendingDao,
            prefs = prefs,
            transactor = transactor,
            enqueuer = enqueuer,
            syncScheduler = noopScheduler,
            dueNotifications = NoDueNotifications,
            moshi = Moshi.Builder().build(),
            defaultDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )
        widgetRefreshCount = 0
        runner = SyncRunner(
            api = api,
            dao = pendingDao,
            questionDao = questionDao,
            repository = repository,
            transactor = transactor,
            enqueuer = enqueuer,
            prefs = prefs,
            widgetRefresher = { widgetRefreshCount++ },
        )
    }

    @Test
    fun `run returns SUCCESS when queue is empty`() = runTest {
        val outcome = runner.run()
        assertThat(outcome).isEqualTo(SyncRunner.Outcome.SUCCESS)
    }

    @Test
    fun `run returns SUCCESS when no api key is configured`() = runTest {
        every { prefs.apiKey } returns null
        enqueuer.enqueueAddForecast("q1", AddForecastPayload(0.7))

        val outcome = runner.run()

        assertThat(outcome).isEqualTo(SyncRunner.Outcome.SUCCESS)
        // Without an API key we don't drain — the row stays for later.
        assertThat(pendingDao.stored).hasSize(1)
        assertThat(api.addForecastCalls).isEmpty()
    }

    @Test
    fun `addForecast drains successfully and removes the row`() = runTest {
        enqueuer.enqueueAddForecast("q1", AddForecastPayload(0.7))

        runner.run()

        assertThat(api.addForecastCalls).hasSize(1)
        assertThat(api.addForecastCalls[0].questionId).isEqualTo("q1")
        assertThat(api.addForecastCalls[0].forecast).isEqualTo(0.7)
        assertThat(pendingDao.stored).isEmpty()
        // A successful drain refreshes the widget.
        assertThat(widgetRefreshCount).isEqualTo(1)
    }

    @Test
    fun `a mutation queued during the post-drain refresh is synced in the same run`() = runTest {
        enqueuer.enqueueAddForecast("q1", AddForecastPayload(0.7))
        // The user resolves another question while the refresh is on the wire. Its
        // own sync request is dropped (the unique work is still running), so this
        // run is the only thing that can pick it up.
        var queuedLate = false
        api.getQuestionsResponse = {
            if (!queuedLate) {
                queuedLate = true
                runBlocking { enqueuer.enqueueResolve("q2", ResolvePayload("YES")) }
            }
            TestData.questionsResponse()
        }

        val outcome = runner.run()

        assertThat(outcome).isEqualTo(SyncRunner.Outcome.SUCCESS)
        assertThat(api.resolveQuestionCalls.map { it.questionId }).containsExactly("q2")
        assertThat(pendingDao.stored).isEmpty()
        // One refresh per drain, so the cache also reflects the late mutation.
        assertThat(api.getQuestionsCalls).hasSize(2)
    }

    @Test
    fun `a sync stopped while a mutation is on the wire does not send it again`() = runTest {
        enqueuer.enqueueAddComment("q1", AddCommentPayload("first"))
        enqueuer.enqueueAddComment("q1", AddCommentPayload("second"))
        // The worker is stopped after the server has taken the first comment
        // but before the app has recorded that.
        lateinit var sync: Job
        api.onAddComment = { sync.cancel() }

        sync = launch { runner.run() }
        sync.join()

        assertThat(api.addCommentCalls.map { it.second }).containsExactly("first")
        // "first" is off the queue, so the next run can't post it twice;
        // "second" was never started and is still waiting.
        val left = pendingDao.stored.single()
        assertThat(enqueuer.decodeAddComment(left.payloadJson).comment).isEqualTo("second")
        assertThat(left.status).isEqualTo(PendingMutationEntity.STATUS_PENDING)
    }

    @Test
    fun `empty queue does not touch the widget`() = runTest {
        runner.run()

        assertThat(widgetRefreshCount).isEqualTo(0)
    }

    @Test
    fun `IOException returns RETRY and leaves the row PENDING`() = runTest {
        api.addForecastError = IOException("no network")
        enqueuer.enqueueAddForecast("q1", AddForecastPayload(0.7))

        val outcome = runner.run()

        assertThat(outcome).isEqualTo(SyncRunner.Outcome.RETRY)
        assertThat(pendingDao.stored).hasSize(1)
        assertThat(pendingDao.stored[0].status).isEqualTo(PendingMutationEntity.STATUS_PENDING)
    }

    @Test
    fun `5 consecutive HttpExceptions mark the row ERRORED`() = runTest {
        api.addForecastError = HttpException(Response.error<Any>(500, "".toResponseBody()))
        enqueuer.enqueueAddForecast("q1", AddForecastPayload(0.7))

        // 5 retries — each call returns RETRY and bumps attemptCount
        repeat(SyncRunner.MAX_HTTP_ATTEMPTS) { runner.run() }

        val row = pendingDao.stored.single()
        assertThat(row.status).isEqualTo(PendingMutationEntity.STATUS_ERRORED)
        assertThat(row.attemptCount).isEqualTo(SyncRunner.MAX_HTTP_ATTEMPTS)
        assertThat(row.lastError).contains("HTTP 500")
    }

    @Test
    fun `resetInFlight recovers a row left IN_FLIGHT by a crashed worker`() = runTest {
        pendingDao.insert(
            PendingMutationEntity(
                type = PendingMutationEntity.TYPE_ADD_FORECAST,
                questionLocalId = "q1",
                payloadJson = "{\"forecast\":0.7}",
                createdAtEpochMs = 0,
                status = PendingMutationEntity.STATUS_IN_FLIGHT,
            )
        )

        runner.run()

        // Row was reset to PENDING by run(), then drained
        assertThat(pendingDao.stored).isEmpty()
        assertThat(api.addForecastCalls).hasSize(1)
    }

    @Test
    fun `CREATE_QUESTION resolves temp id via URL parsing and rewrites follow-up mutations`() = runTest {
        // Simulate the user creating a question offline, then forecasting on it.
        val localId = repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)
        repository.addForecast(localId, 0.9)
        assertThat(pendingDao.stored).hasSize(2) // CREATE + ADD_FORECAST

        // Real Fatebook URLs end with `--<cuid>`. The runner parses the id from there.
        api.createQuestionResult = "https://fatebook.io/q/test-question--cm123abc456def"
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(
                    TestData.questionDto(
                        id = "cm123abc456def",
                        title = "Test?",
                        resolveBy = "2030-01-01",
                    ),
                ),
            )
        }

        runner.run()

        // Queue drained entirely
        assertThat(pendingDao.stored).isEmpty()
        // Question was rewritten to the server id (FakeQuestionDao doesn't model
        // FK cascade, so we just check the row swapped ids)
        assertThat(questionDao.storedQuestions.map { it.id })
            .doesNotContain(localId)
        assertThat(questionDao.storedQuestions.map { it.id }).contains("cm123abc456def")
        // Follow-up forecast went to the *real* id, not the temp id
        assertThat(api.addForecastCalls).hasSize(1)
        assertThat(api.addForecastCalls[0].questionId).isEqualTo("cm123abc456def")
    }

    @Test
    fun `a screen still holding the temp id reaches the server question after the create syncs`() = runTest {
        val localId = repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)
        api.createQuestionResult = "https://fatebook.io/q/test-question--cm123abc456def"
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(TestData.questionDto(id = "cm123abc456def", title = "Test?", resolveBy = "2030-01-01")),
            )
        }
        runner.run()

        // E.g. the detail sheet opened before the sync, now updating the forecast.
        repository.addForecast(localId, 0.4)

        assertThat(repository.getQuestion(localId)?.id).isEqualTo("cm123abc456def")
        assertThat(pendingDao.stored.single().questionLocalId).isEqualTo("cm123abc456def")
    }

    @Test
    fun `CREATE_QUESTION falls back to title+createdAt match when URL has no id suffix`() = runTest {
        repository.createQuestion("Test?", LocalDate.of(2030, 1, 1), 0.7)
        api.createQuestionResult = "https://fatebook.io/q/test-question"  // no --id suffix
        val nowIso = Instant.now().toString()
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(
                    TestData.questionDto(
                        id = "server-fallback-id",
                        title = "Test?",
                        // Server returns a different resolveBy (timezone shift) — fallback ignores it.
                        resolveBy = "2030-01-02",
                        createdAt = nowIso,
                    ),
                ),
            )
        }

        runner.run()

        assertThat(pendingDao.stored).isEmpty()
        assertThat(questionDao.storedQuestions.map { it.id }).contains("server-fallback-id")
    }

    /** Rewrite the queued create's bookkeeping, as an earlier attempt would have left it. */
    private suspend fun markCreate(change: (CreateQuestionPayload) -> CreateQuestionPayload) {
        val row = pendingDao.stored.first { it.type == PendingMutationEntity.TYPE_CREATE_QUESTION }
        pendingDao.updatePayload(row.id, enqueuer.encodeCreate(change(enqueuer.decodeCreate(row.payloadJson))))
    }

    @Test
    fun `a second question with the same title is created, not merged into the first`() = runTest {
        // The user already has "Same?" on the server and deliberately enters it again.
        questionDao.upsertAll(
            listOf(
                TestData.questionEntity(
                    id = "first",
                    title = "Same?",
                    createdAtEpochMs = System.currentTimeMillis(),
                ),
            ),
        )
        val localId = repository.createQuestion("Same?", LocalDate.of(2030, 1, 1), 0.5)
        api.createQuestionResult = "https://fatebook.io/q/same--cmsecond0001"
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(
                    TestData.questionDto(id = "first", title = "Same?"),
                    TestData.questionDto(id = "cmsecond0001", title = "Same?"),
                ),
            )
        }

        runner.run()

        assertThat(api.createQuestionCalls).hasSize(1)
        assertThat(questionDao.storedQuestions.map { it.id }).containsExactly("first", "cmsecond0001")
        assertThat(questionDao.storedQuestions.map { it.id }).doesNotContain(localId)
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `two same-titled questions queued together are both created`() = runTest {
        repository.createQuestion("Twice?", LocalDate.of(2030, 1, 1), 0.5)
        repository.createQuestion("Twice?", LocalDate.of(2030, 1, 1), 0.6)
        // No id in the URL, so each create has to be matched to its row by title.
        api.createQuestionResult = "https://fatebook.io/q/twice"
        api.getQuestionsResponse = {
            val made = api.createQuestionCalls.size
            TestData.questionsResponse(
                items = (1..made).map {
                    TestData.questionDto(id = "server-$it", title = "Twice?", url = "https://fatebook.io/q/s$it")
                },
            )
        }

        runner.run()

        assertThat(api.createQuestionCalls).hasSize(2)
        assertThat(questionDao.storedQuestions.map { it.id }).containsExactly("server-1", "server-2")
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `a create whose reply was lost is not sent again`() = runTest {
        val localId = repository.createQuestion("Lost reply?", LocalDate.of(2030, 1, 1), 0.5)
        // First run: the request reaches the server, the reply does not come back.
        api.createQuestionError = IOException("connection reset")
        assertThat(runner.run()).isEqualTo(SyncRunner.Outcome.RETRY)
        assertThat(api.createQuestionCalls).hasSize(1)

        // Second run: the server has the question from that first send.
        api.createQuestionError = null
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "made-first-time", title = "Lost reply?")))
        }
        assertThat(runner.run()).isEqualTo(SyncRunner.Outcome.SUCCESS)

        assertThat(api.createQuestionCalls).hasSize(1)
        assertThat(questionDao.storedQuestions.map { it.id }).containsExactly("made-first-time")
        assertThat(questionDao.storedQuestions.map { it.id }).doesNotContain(localId)
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `a create that never reached the server is sent on the retry`() = runTest {
        repository.createQuestion("Never arrived?", LocalDate.of(2030, 1, 1), 0.5)
        // An earlier attempt started, but nothing with this title exists on the server.
        markCreate { it.copy(knownSameTitleIds = emptyList()) }
        api.createQuestionResult = "https://fatebook.io/q/never-arrived--cmarrived0001"
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = if (api.createQuestionCalls.isEmpty()) emptyList()
                else listOf(TestData.questionDto(id = "cmarrived0001", title = "Never arrived?")),
            )
        }

        runner.run()

        assertThat(api.createQuestionCalls).hasSize(1)
        assertThat(questionDao.storedQuestions.map { it.id }).containsExactly("cmarrived0001")
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `retrying a create that was sent but never matched does not send it again`() = runTest {
        repository.createQuestion("Lonely?", LocalDate.of(2030, 1, 1), 0.5)
        // The send works, but the refresh that should show the new row comes back empty.
        api.createQuestionResult = "https://fatebook.io/q/lonely--cmlonely00001"
        api.getQuestionsResponse = { TestData.questionsResponse(items = emptyList()) }
        runner.run()
        assertThat(pendingDao.stored.single().status).isEqualTo(PendingMutationEntity.STATUS_ERRORED)

        // The user taps Retry; this time the row is there.
        pendingDao.retryAllErrored()
        api.getQuestionsResponse = {
            TestData.questionsResponse(items = listOf(TestData.questionDto(id = "cmlonely00001", title = "Lonely?")))
        }
        runner.run()

        assertThat(api.createQuestionCalls).hasSize(1)
        assertThat(questionDao.storedQuestions.map { it.id }).containsExactly("cmlonely00001")
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `a create queued and tried by an older version still matches by title and time`() = runTest {
        val localId = repository.createQuestion("Already there?", LocalDate.of(2030, 1, 1), 0.5)
        // An older version tried this once (attemptCount) and recorded nothing in the payload.
        val row = pendingDao.stored.single()
        pendingDao.markPendingAfterAttempt(row.id, "HTTP 500")
        questionDao.upsertAll(
            listOf(
                TestData.questionEntity(
                    id = "previously-created-server-id",
                    title = "Already there?",
                    createdAtEpochMs = System.currentTimeMillis(),
                ),
            ),
        )
        // The post-drain refresh would otherwise prune the cache; make the API
        // echo the same row back so it survives.
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(
                    TestData.questionDto(id = "previously-created-server-id", title = "Already there?"),
                ),
            )
        }

        runner.run()

        assertThat(api.createQuestionCalls).isEmpty()
        assertThat(questionDao.storedQuestions.map { it.id })
            .containsExactly("previously-created-server-id")
        assertThat(questionDao.storedQuestions.map { it.id }).doesNotContain(localId)
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `extractServerIdFromUrl parses canonical Fatebook URL`() {
        val id = SyncRunner.extractServerIdFromUrl("https://fatebook.io/q/will-it-rain--cm123abc456def")
        assertThat(id).isEqualTo("cm123abc456def")
    }

    @Test
    fun `extractServerIdFromUrl handles slugs containing double dashes`() {
        // The slug itself can contain `--`. We take the part after the LAST `--`.
        val id = SyncRunner.extractServerIdFromUrl("https://fatebook.io/q/why--really--cm123abc456def")
        assertThat(id).isEqualTo("cm123abc456def")
    }

    @Test
    fun `extractServerIdFromUrl returns null when URL has no double-dash`() {
        assertThat(SyncRunner.extractServerIdFromUrl("https://fatebook.io/q/no-id")).isNull()
    }

    @Test
    fun `extractServerIdFromUrl returns null when tail is not a clean id`() {
        // Trailing slash, query string, etc.
        assertThat(SyncRunner.extractServerIdFromUrl("https://fatebook.io/q/x--cm/path")).isNull()
        assertThat(SyncRunner.extractServerIdFromUrl("https://fatebook.io/q/x--has space")).isNull()
    }

    @Test
    fun `CREATE_QUESTION marks ERRORED if refresh finds no matching row`() = runTest {
        repository.createQuestion("Lonely?", LocalDate.of(2030, 1, 1), 0.5)

        // URL has no parseable id AND refresh returns nothing — no match possible.
        api.createQuestionResult = "https://fatebook.io/q/no-id"
        api.getQuestionsResponse = { TestData.questionsResponse(items = emptyList()) }

        runner.run()

        val row = pendingDao.stored.single()
        assertThat(row.status).isEqualTo(PendingMutationEntity.STATUS_ERRORED)
        assertThat(row.lastError).contains("no server row matched")
    }

    @Test
    fun `DELETE drains and removes the row`() = runTest {
        questionDao.upsertAll(listOf(TestData.questionEntity(id = "q1")))
        repository.deleteQuestion("q1")
        // Repository's deleteQuestion enqueued a DELETE
        assertThat(pendingDao.stored).hasSize(1)

        runner.run()

        assertThat(api.deleteQuestionCalls).containsExactly("q1")
        assertThat(pendingDao.stored).isEmpty()
    }

    @Test
    fun `RESOLVE drains with the right payload`() = runTest {
        questionDao.upsertAll(listOf(TestData.questionEntity(id = "q1")))
        repository.resolveQuestion("q1", dev.russell.fatebook.domain.model.Resolution.YES)

        runner.run()

        assertThat(api.resolveQuestionCalls).hasSize(1)
        assertThat(api.resolveQuestionCalls[0].resolution).isEqualTo("YES")
        assertThat(api.resolveQuestionCalls[0].questionType).isEqualTo("BINARY")
        assertThat(api.resolveQuestionCalls[0].optionId).isNull()
    }

    @Test
    fun `MC RESOLVE sends questionType and resolution text to the API`() = runTest {
        questionDao.upsertAll(
            listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")),
        )
        repository.resolveMultipleChoice("q1", "Beta")

        runner.run()

        val call = api.resolveQuestionCalls.single()
        assertThat(call.resolution).isEqualTo("Beta")
        assertThat(call.questionType).isEqualTo("MULTIPLE_CHOICE")
        assertThat(call.optionId).isNull()
    }

    @Test
    fun `MC ADD_FORECAST sends optionId to the API`() = runTest {
        questionDao.upsertAll(
            listOf(TestData.questionEntity(id = "q1", questionType = "MULTIPLE_CHOICE")),
        )
        repository.addForecast("q1", 0.6, optionId = "optA")

        runner.run()

        val call = api.addForecastCalls.single()
        assertThat(call.forecast).isEqualTo(0.6)
        assertThat(call.optionId).isEqualTo("optA")
    }

    @Test
    fun `CREATE_QUESTION passes tags through to the API`() = runTest {
        repository.createQuestion(
            title = "Tagged?",
            resolveBy = LocalDate.of(2030, 1, 1),
            forecast = 0.5,
            tags = listOf("work"),
        )
        api.createQuestionResult = "https://fatebook.io/q/tagged--cm999abc888def"
        api.getQuestionsResponse = {
            TestData.questionsResponse(
                items = listOf(TestData.questionDto(id = "cm999abc888def", title = "Tagged?")),
            )
        }

        runner.run()

        assertThat(api.createQuestionCalls.single().tags).containsExactly("work")
    }

    @Test
    fun `pre-v11 queued payload JSON without new fields still decodes and drains`() = runTest {
        // Rows enqueued before questionType/optionId existed must keep working.
        pendingDao.insert(
            PendingMutationEntity(
                type = PendingMutationEntity.TYPE_RESOLVE,
                questionLocalId = "q1",
                payloadJson = "{\"resolution\":\"NO\"}",
                createdAtEpochMs = 0,
            ),
        )

        runner.run()

        val call = api.resolveQuestionCalls.single()
        assertThat(call.resolution).isEqualTo("NO")
        assertThat(call.questionType).isEqualTo("BINARY")
        assertThat(call.optionId).isNull()
        assertThat(pendingDao.stored).isEmpty()
    }
}
