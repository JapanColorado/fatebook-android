package dev.russell.fatebook.ui.feed

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import dev.russell.fatebook.data.network.NetworkMonitor
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.repository.QuestionRepository
import dev.russell.fatebook.domain.model.QuestionType
import dev.russell.fatebook.domain.model.Resolution
import dev.russell.fatebook.domain.model.Visibility
import dev.russell.fatebook.testutil.TestData
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class FeedViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<QuestionRepository>(relaxed = true)
    private val networkMonitor = mockk<NetworkMonitor>(relaxed = true)
    private val prefs = mockk<UserPreferences>(relaxed = true)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        coEvery { repository.observeActive() } returns flowOf(emptyList())
        coEvery { repository.observeResolved() } returns flowOf(emptyList())
        coEvery { repository.observeReadyToResolve() } returns flowOf(emptyList())
        every { repository.observeReadyToResolveCount() } returns flowOf(0)
        every { repository.observeActiveCount() } returns flowOf(0)
        coEvery { repository.observeResolvingSoon(any()) } returns flowOf(emptyList())
        coEvery { repository.observeAllTags() } returns flowOf(emptyList())
        coEvery { repository.observeCommentSearchIndex() } returns flowOf(emptyMap())
        coEvery { repository.observeErroredMutations() } returns flowOf(emptyList())
        coEvery { repository.refresh() } just Runs
        every { repository.hasMore() } returns false
        every { networkMonitor.isOnline } returns MutableStateFlow(true)
        every { prefs.feedSort } returns flowOf("RESOLVE_BY")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(savedStateHandle: SavedStateHandle = SavedStateHandle()): FeedViewModel {
        return FeedViewModel(repository, networkMonitor, prefs, testDispatcher, savedStateHandle)
    }

    // --- detail sheet across process death ---

    @Test
    fun `an edit in progress is restored after the process is killed`() = runTest {
        val question = TestData.question(id = "q1", title = "Original")
        coEvery { repository.getQuestion("q1") } returns question
        val saved = SavedStateHandle()
        val vm = createViewModel(saved)
        vm.showDetailSheet(question)
        vm.enterEditMode()
        vm.setEditTitle("Original, reworded")
        vm.setEditNotes("because")
        vm.setEditResolveBy(LocalDate.of(2031, 2, 3))
        vm.setCommentText("half a comment")
        advanceUntilIdle()

        // What Android hands back to a recreated ViewModel is the saved handle.
        val restored = createViewModel(saved)
        advanceUntilIdle()

        val detail = restored.detail.value
        assertThat(detail.question).isEqualTo(question)
        assertThat(detail.isEditing).isTrue()
        assertThat(detail.editTitle).isEqualTo("Original, reworded")
        assertThat(detail.editNotes).isEqualTo("because")
        assertThat(detail.editResolveBy).isEqualTo(LocalDate.of(2031, 2, 3))
        assertThat(detail.commentText).isEqualTo("half a comment")
    }

    @Test
    fun `a closed sheet stays closed after the process is killed`() = runTest {
        val question = TestData.question(id = "q1")
        coEvery { repository.getQuestion("q1") } returns question
        val saved = SavedStateHandle()
        val vm = createViewModel(saved)
        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.dismissDetailSheet()
        advanceUntilIdle()

        val restored = createViewModel(saved)
        advanceUntilIdle()

        assertThat(restored.detail.value.question).isNull()
    }

    @Test
    fun `a saved sheet for a question that no longer exists is dropped`() = runTest {
        val question = TestData.question(id = "gone")
        val saved = SavedStateHandle()
        val vm = createViewModel(saved)
        vm.showDetailSheet(question)
        advanceUntilIdle()
        coEvery { repository.getQuestion("gone") } returns null

        val restored = createViewModel(saved)
        advanceUntilIdle()

        assertThat(restored.detail.value.question).isNull()
        assertThat(saved.get<Any>("detail_draft")).isNull()
    }

    @Test
    fun `init calls refresh`() = runTest {
        createViewModel()
        advanceUntilIdle()

        coVerify { repository.refresh() }
    }

    @Test
    fun `init sets isInitialLoad to false after refresh`() = runTest {
        val vm = createViewModel()
        // Keep a subscriber on uiState so WhileSubscribed starts the upstream
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        assertThat(vm.uiState.value.isInitialLoad).isFalse()
    }

    @Test
    fun `setFilter switches to resolved flow`() = runTest {
        val resolvedQuestion = TestData.question(id = "r1", resolved = true, resolution = Resolution.YES)
        coEvery { repository.observeResolved() } returns flowOf(listOf(resolvedQuestion))

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.setFilter(FeedFilter.RESOLVED)
        advanceUntilIdle()

        assertThat(vm.uiState.value.filter).isEqualTo(FeedFilter.RESOLVED)
        assertThat(vm.uiState.value.questions).hasSize(1)
        assertThat(vm.uiState.value.questions[0].id).isEqualTo("r1")
    }

    @Test
    fun `setSearchQuery matches notes and comments too`() = runTest {
        val byNotes = TestData.question(id = "notes", title = "Alpha").copy(notes = "remember the umbrella")
        val byComment = TestData.question(id = "comment", title = "Beta")
        val neither = TestData.question(id = "none", title = "Gamma")
        coEvery { repository.observeActive() } returns flowOf(listOf(byNotes, byComment, neither))
        coEvery { repository.observeCommentSearchIndex() } returns
            flowOf(mapOf("comment" to "bring an umbrella just in case"))

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.setSearchQuery("Umbrella")
        advanceUntilIdle()

        assertThat(vm.uiState.value.questions.map { it.id }).containsExactly("notes", "comment")
    }

    @Test
    fun `setSearchQuery filters questions by title`() = runTest {
        val q1 = TestData.question(id = "q1", title = "Will it rain?")
        val q2 = TestData.question(id = "q2", title = "Will GPT-5 launch?")
        coEvery { repository.observeActive() } returns flowOf(listOf(q1, q2))

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.setSearchQuery("rain")
        advanceUntilIdle()

        assertThat(vm.uiState.value.questions).hasSize(1)
        assertThat(vm.uiState.value.questions[0].id).isEqualTo("q1")
    }

    @Test
    fun `refresh sets Other error on RuntimeException`() = runTest {
        coEvery { repository.refresh() } throws RuntimeException("Server error")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Other::class.java)
        assertThat(error?.message).isEqualTo("Server error")
    }

    @Test
    fun `refresh sets Network error on IOException`() = runTest {
        coEvery { repository.refresh() } throws java.io.IOException("No internet")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Network::class.java)
        assertThat(error?.message).isEqualTo("No internet")
    }

    @Test
    fun `refresh clears error on retry`() = runTest {
        coEvery { repository.refresh() } throws RuntimeException("Error")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        // Now make refresh succeed
        coEvery { repository.refresh() } just Runs
        vm.refresh()
        advanceUntilIdle()

        assertThat(vm.uiState.value.error).isNull()
    }

    @Test
    fun `retry shows the refresh indicator while it waits out the backoff`() = runTest {
        coEvery { repository.refresh() } throws RuntimeException("Error")
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()
        assertThat(vm.uiState.value.isRefreshing).isFalse()

        coEvery { repository.refresh() } just Runs
        vm.refresh()
        runCurrent()

        // Still inside the one-second backoff: nothing fetched yet, but visibly busy.
        assertThat(vm.uiState.value.isRefreshing).isTrue()
        coVerify(exactly = 1) { repository.refresh() }

        advanceUntilIdle()
        assertThat(vm.uiState.value.isRefreshing).isFalse()
        coVerify(exactly = 2) { repository.refresh() }
    }

    @Test
    fun `refresh requests while one is pending do not stack up`() = runTest {
        coEvery { repository.refresh() } throws RuntimeException("Error")
        val vm = createViewModel()
        advanceUntilIdle()

        coEvery { repository.refresh() } just Runs
        vm.refresh()
        vm.refresh()
        vm.refresh()
        advanceUntilIdle()

        // The failed initial load plus one retry, not three.
        coVerify(exactly = 2) { repository.refresh() }
    }

    @Test
    fun `loadMore updates hasMore from repository`() = runTest {
        every { repository.hasMore() } returns true
        coEvery { repository.refresh() } just Runs
        coEvery { repository.loadMore() } returns false // no more pages

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.loadMore()
        advanceUntilIdle()

        assertThat(vm.uiState.value.hasMore).isFalse()
        assertThat(vm.uiState.value.isLoadingMore).isFalse()
    }

    @Test
    fun `loadMore is noop when hasMore is false`() = runTest {
        every { repository.hasMore() } returns false

        val vm = createViewModel()
        advanceUntilIdle()

        vm.loadMore()
        advanceUntilIdle()

        coVerify(exactly = 0) { repository.loadMore() }
    }

    @Test
    fun `showDetailSheet sets target and initializes slider`() = runTest {
        val question = TestData.question(yourLatestForecast = 0.8)
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()

        assertThat(vm.detail.value.question?.id).isEqualTo(question.id)
        assertThat(vm.detail.value.forecastSliderValue).isEqualTo(0.8f)
    }

    @Test
    fun `showDetailSheet defaults slider to 0_5 when no forecast`() = runTest {
        val question = TestData.question(yourLatestForecast = null)
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()

        assertThat(vm.detail.value.forecastSliderValue).isEqualTo(0.5f)
    }

    @Test
    fun `dismissDetailSheet clears target`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(TestData.question())
        advanceUntilIdle()
        vm.dismissDetailSheet()
        advanceUntilIdle()

        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `updateForecast calls repository and closes sheet`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        vm.setForecastSliderValue(0.9f)
        vm.updateForecast()
        advanceUntilIdle()

        coVerify { repository.addForecast("q1", any()) }
        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `updateForecast sets error on failure`() = runTest {
        val question = TestData.question(id = "q1")
        coEvery { repository.addForecast(any(), any()) } throws RuntimeException("Forbidden")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        vm.updateForecast()
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Other::class.java)
        assertThat(error?.message).isEqualTo("Forbidden")
    }

    @Test
    fun `resolveQuestion calls repository and closes sheet`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.resolveQuestion(Resolution.YES)
        advanceUntilIdle()

        coVerify { repository.resolveQuestion("q1", Resolution.YES) }
        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `resolveQuestion sets error on failure`() = runTest {
        val question = TestData.question(id = "q1")
        coEvery { repository.resolveQuestion(any(), any()) } throws RuntimeException("Failed")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.resolveQuestion(Resolution.NO)
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Other::class.java)
        assertThat(error?.message).isEqualTo("Failed")
    }

    @Test
    fun `dismissError clears the error`() = runTest {
        coEvery { repository.refresh() } throws RuntimeException("Error")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        assertThat(vm.uiState.value.error).isNotNull()

        vm.dismissError()
        advanceUntilIdle()

        assertThat(vm.uiState.value.error).isNull()
    }

    // --- New feature tests ---

    @Test
    fun `confirmDelete calls repository and closes sheet`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.confirmDelete()
        advanceUntilIdle()

        coVerify { repository.deleteQuestion("q1") }
        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `confirmDelete sets error on failure`() = runTest {
        val question = TestData.question(id = "q1")
        coEvery { repository.deleteQuestion(any()) } throws RuntimeException("Forbidden")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.confirmDelete()
        advanceUntilIdle()

        assertThat(vm.uiState.value.error).isNotNull()
        assertThat(vm.detail.value.isDeleting).isFalse()
    }

    @Test
    fun `requestDelete shows confirmation dialog`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.requestDelete()
        advanceUntilIdle()

        assertThat(vm.detail.value.showDeleteConfirmation).isTrue()
    }

    @Test
    fun `enterEditMode populates edit fields`() = runTest {
        val question = TestData.question(id = "q1", title = "Test question")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.enterEditMode()
        advanceUntilIdle()

        assertThat(vm.detail.value.isEditing).isTrue()
        assertThat(vm.detail.value.editTitle).isEqualTo("Test question")
    }

    @Test
    fun `saveEdit calls repository and closes sheet`() = runTest {
        val question = TestData.question(id = "q1", title = "Old title")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.enterEditMode()
        vm.setEditTitle("New title")
        vm.saveEdit()
        advanceUntilIdle()

        coVerify { repository.editQuestion(questionId = "q1", title = "New title", resolveBy = any(), notes = any()) }
        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `saveEdit with a blank title saves nothing and stays in edit mode`() = runTest {
        val question = TestData.question(id = "q1", title = "Old title")

        val vm = createViewModel()
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.enterEditMode()
        vm.setEditTitle("   ")
        vm.saveEdit()
        advanceUntilIdle()

        coVerify(exactly = 0) { repository.editQuestion(any(), any(), any(), any()) }
        assertThat(vm.detail.value.isEditing).isTrue()
    }

    @Test
    fun `addComment calls repository and clears text`() = runTest {
        val question = TestData.question(id = "q1")
        val newComment = dev.russell.fatebook.domain.model.Comment(
            id = "local_1", userId = "", userName = null,
            comment = "Great prediction!",
            createdAt = java.time.Instant.now(),
        )
        coEvery { repository.addComment(any(), any()) } returns newComment

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.setCommentText("Great prediction!")
        vm.addComment()
        advanceUntilIdle()

        coVerify { repository.addComment(eq("q1"), eq("Great prediction!")) }
        assertThat(vm.detail.value.commentText).isEmpty()
        assertThat(vm.detail.value.comments).hasSize(1)
        assertThat(vm.detail.value.comments[0].comment).isEqualTo("Great prediction!")
    }

    @Test
    fun `setVisibility PUBLIC shares without unlisted`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.setVisibility(Visibility.PUBLIC)
        advanceUntilIdle()

        coVerify { repository.setSharedPublicly("q1", true, false) }
        assertThat(vm.detail.value.question?.visibility).isEqualTo(Visibility.PUBLIC)
    }

    @Test
    fun `setVisibility UNLISTED shares with unlisted`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.setVisibility(Visibility.UNLISTED)
        advanceUntilIdle()

        coVerify { repository.setSharedPublicly("q1", true, true) }
        assertThat(vm.detail.value.question?.visibility).isEqualTo(Visibility.UNLISTED)
    }

    @Test
    fun `setVisibility to the current value is a no-op`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.setVisibility(Visibility.PRIVATE)
        advanceUntilIdle()

        coVerify(exactly = 0) { repository.setSharedPublicly(any(), any(), any()) }
    }

    @Test
    fun `setFilter RESOLVING_SOON observes the resolving-soon flow`() = runTest {
        val soon = TestData.question(id = "soon")
        coEvery { repository.observeResolvingSoon(FeedFilter.RESOLVING_SOON_DAYS) } returns flowOf(listOf(soon))

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.setFilter(FeedFilter.RESOLVING_SOON)
        advanceUntilIdle()

        assertThat(vm.uiState.value.filter).isEqualTo(FeedFilter.RESOLVING_SOON)
        assertThat(vm.uiState.value.questions.map { it.id }).containsExactly("soon")
    }

    // --- HTTP error classification ---

    @Test
    fun `refresh sets Auth error on HttpException 401`() = runTest {
        coEvery { repository.refresh() } throws HttpException(
            Response.error<Any>(401, "".toResponseBody())
        )

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Auth::class.java)
    }

    @Test
    fun `refresh sets Auth error on HttpException 403`() = runTest {
        coEvery { repository.refresh() } throws HttpException(
            Response.error<Any>(403, "".toResponseBody())
        )

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Auth::class.java)
    }

    @Test
    fun `refresh sets RateLimited error on HttpException 429`() = runTest {
        coEvery { repository.refresh() } throws HttpException(
            Response.error<Any>(429, "".toResponseBody())
        )

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.RateLimited::class.java)
    }

    @Test
    fun `refresh sets Other error on HttpException 500`() = runTest {
        coEvery { repository.refresh() } throws HttpException(
            Response.error<Any>(500, "".toResponseBody())
        )

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val error = vm.uiState.value.error
        assertThat(error).isInstanceOf(FeedError.Other::class.java)
        assertThat(error?.message).contains("500")
    }

    // --- tags ---

    @Test
    fun `setSelectedTag filters questions and availableTags lists all cache tags`() = runTest {
        val tagged = TestData.question(id = "q1", tags = listOf("work"))
        val untagged = TestData.question(id = "q2")
        coEvery { repository.observeActive() } returns flowOf(listOf(tagged, untagged))
        // Tags come from the whole cache (incl. resolved questions), via the
        // repository's lightweight projection.
        coEvery { repository.observeAllTags() } returns flowOf(listOf("work", "health"))

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        assertThat(vm.uiState.value.availableTags).containsExactly("health", "work").inOrder()

        vm.setSelectedTag("work")
        advanceUntilIdle()
        assertThat(vm.uiState.value.questions.map { it.id }).containsExactly("q1")

        vm.setSelectedTag(null)
        advanceUntilIdle()
        assertThat(vm.uiState.value.questions.map { it.id }).containsExactly("q1", "q2")
    }

    @Test
    fun `openQuestionById opens the detail sheet for a cached question`() = runTest {
        val question = TestData.question(id = "q1")
        coEvery { repository.getQuestion("q1") } returns question

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.openQuestionById("q1")
        advanceUntilIdle()

        assertThat(vm.detail.value.question?.id).isEqualTo("q1")
    }

    @Test
    fun `openQuestionById is a no-op for unknown ids`() = runTest {
        coEvery { repository.getQuestion("nope") } returns null

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.openQuestionById("nope")
        advanceUntilIdle()

        assertThat(vm.detail.value.question).isNull()
    }

    // --- forecast history + push resolve date ---

    @Test
    fun `showDetailSheet loads forecast history`() = runTest {
        val question = TestData.question(id = "q1")
        val history = listOf(
            dev.russell.fatebook.domain.model.Forecast(
                userId = "u1",
                forecast = 0.6,
                createdAt = java.time.Instant.parse("2024-01-01T00:00:00Z"),
                userName = "Alice",
            ),
        )
        coEvery { repository.getForecastsForQuestion("q1") } returns history

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()

        assertThat(vm.detail.value.forecastHistory).isEqualTo(history)
    }

    @Test
    fun `pushResolveBy edits the resolve date forward from today`() = runTest {
        val question = TestData.question(id = "q1")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.pushResolveBy(java.time.Period.ofWeeks(1))
        advanceUntilIdle()

        coVerify {
            repository.editQuestion(
                questionId = "q1",
                resolveBy = java.time.LocalDate.now().plusWeeks(1),
            )
        }
        assertThat(vm.detail.value.question).isNull()
    }

    // --- sort ---

    @Test
    fun `CREATED_NEWEST sort orders questions by creation date descending`() = runTest {
        val older = TestData.question(
            id = "old",
            createdAt = java.time.Instant.parse("2020-01-01T00:00:00Z"),
            resolveBy = java.time.Instant.parse("2030-01-01T00:00:00Z"),
        )
        val newer = TestData.question(
            id = "new",
            createdAt = java.time.Instant.parse("2023-01-01T00:00:00Z"),
            resolveBy = java.time.Instant.parse("2031-01-01T00:00:00Z"),
        )
        // DAO order: by resolveBy ascending -> old, new
        coEvery { repository.observeActive() } returns flowOf(listOf(older, newer))
        every { prefs.feedSort } returns flowOf("CREATED_NEWEST")

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        assertThat(vm.uiState.value.sort).isEqualTo(FeedSort.CREATED_NEWEST)
        assertThat(vm.uiState.value.questions.map { it.id }).containsExactly("new", "old").inOrder()
    }

    @Test
    fun `setSort persists the choice`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.setSort(FeedSort.CREATED_NEWEST)
        advanceUntilIdle()

        coVerify { prefs.setFeedSort("CREATED_NEWEST") }
    }

    // --- multiple choice ---

    private fun mcQuestion() = TestData.question(
        id = "mc1",
        type = QuestionType.MULTIPLE_CHOICE,
        yourLatestForecast = null,
        options = listOf(
            TestData.questionOption(id = "optA", text = "Alpha", latestForecast = 0.4),
            TestData.questionOption(id = "optB", text = "Beta", latestForecast = null),
        ),
    )

    @Test
    fun `showDetailSheet seeds drafts only for options that have a forecast`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        // optA has a 0.4 forecast; optB has none and stays unset.
        vm.showDetailSheet(mcQuestion())
        advanceUntilIdle()

        assertThat(vm.detail.value.optionDrafts).containsExactly("optA", 40)
    }

    @Test
    fun `showDetailSheet seeds drafts for non-exclusive MC too`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(mcQuestion().copy(exclusiveAnswers = false))
        advanceUntilIdle()

        assertThat(vm.detail.value.optionDrafts).containsExactly("optA", 40)
    }

    @Test
    fun `updateOptionForecasts submits only options whose percent changed`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        val question = mcQuestion().copy(
            options = listOf(
                TestData.questionOption(id = "optA", text = "Alpha", latestForecast = 0.4),
                TestData.questionOption(id = "optB", text = "Beta", latestForecast = 0.3),
                TestData.questionOption(id = "optC", text = "Gamma", latestForecast = null),
            ),
        )
        vm.showDetailSheet(question)
        advanceUntilIdle()
        vm.setOptionDraft("optB", 45)
        vm.updateOptionForecasts()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.addForecast("mc1", 0.45, "optB") }
        // optA is untouched and optC was never set, so neither gets a forecast.
        coVerify(exactly = 1) { repository.addForecast(any(), any(), any()) }
        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `updateOptionForecasts skips an over-allocated exclusive question until balanced`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(mcQuestion())
        advanceUntilIdle()
        vm.setOptionDraft("optA", 70)
        vm.setOptionDraft("optB", 70)

        vm.updateOptionForecasts()
        advanceUntilIdle()

        coVerify(exactly = 0) { repository.addForecast(any(), any(), any()) }
        assertThat(vm.detail.value.question).isNotNull()

        vm.balanceOptionDrafts()
        vm.updateOptionForecasts()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.addForecast("mc1", 0.5, "optA") }
        coVerify(exactly = 1) { repository.addForecast("mc1", 0.5, "optB") }
    }

    @Test
    fun `updateOptionForecasts lets non-exclusive options exceed 100 percent`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(mcQuestion().copy(exclusiveAnswers = false))
        advanceUntilIdle()
        vm.setOptionDraft("optA", 70)
        vm.setOptionDraft("optB", 70)
        vm.updateOptionForecasts()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.addForecast("mc1", 0.7, "optA") }
        coVerify(exactly = 1) { repository.addForecast("mc1", 0.7, "optB") }
    }

    @Test
    fun `resolveMcExclusive forwards the resolution text`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(mcQuestion())
        advanceUntilIdle()
        vm.resolveMcExclusive("Beta")
        advanceUntilIdle()

        coVerify { repository.resolveMultipleChoice("mc1", "Beta") }
        assertThat(vm.detail.value.question).isNull()
    }

    @Test
    fun `resolveMcOption forwards option and verdict`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect {}
        }
        advanceUntilIdle()

        vm.showDetailSheet(mcQuestion())
        advanceUntilIdle()
        vm.resolveMcOption("optA", resolvedYes = false)
        advanceUntilIdle()

        coVerify { repository.resolveOption("mc1", "optA", false) }
    }
}
