package dev.russell.fatebook.ui.create

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import dev.russell.fatebook.data.repository.QuestionRepository
import dev.russell.fatebook.data.repository.TemplateRepository
import dev.russell.fatebook.domain.model.QuestionTemplate
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class CreateViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val repository = mockk<QuestionRepository>(relaxed = true)
    private val templateRepository = mockk<TemplateRepository>(relaxed = true)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        every { templateRepository.observeTemplates() } returns flowOf(emptyList())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel(savedStateHandle: SavedStateHandle = SavedStateHandle()) =
        CreateViewModel(repository, templateRepository, savedStateHandle)

    @Test
    fun `prefill from SavedStateHandle seeds the title`() {
        val vm = createViewModel(SavedStateHandle(mapOf("prefill" to "Will shared text work?")))

        assertThat(vm.state.value.title).isEqualTo("Will shared text work?")
    }

    @Test
    fun `blank prefill is ignored`() {
        val vm = createViewModel(SavedStateHandle(mapOf("prefill" to "   ")))

        assertThat(vm.state.value.title).isEmpty()
    }

    @Test
    fun `a form in progress is restored after the process is killed`() = runTest {
        val saved = SavedStateHandle()
        val vm = createViewModel(saved)
        vm.setTitle("Will the draft survive?")
        vm.setResolveBy(LocalDate.of(2031, 5, 4))
        vm.setForecast(0.82f)
        vm.setTagInput("work")
        vm.addTag()
        vm.setTagInput("half-typ")
        advanceUntilIdle()

        // What Android hands back to a recreated ViewModel is the saved handle.
        val restored = createViewModel(saved).state.value

        assertThat(restored.title).isEqualTo("Will the draft survive?")
        assertThat(restored.resolveBy).isEqualTo(LocalDate.of(2031, 5, 4))
        assertThat(restored.forecast).isEqualTo(0.82f)
        assertThat(restored.tags).containsExactly("work")
        assertThat(restored.tagInput).isEqualTo("half-typ")
        assertThat(restored.isSubmitting).isFalse()
    }

    @Test
    fun `a restored draft wins over the shared text that opened the screen`() = runTest {
        val saved = SavedStateHandle(mapOf("prefill" to "Shared headline"))
        val vm = createViewModel(saved)
        vm.setTitle("Shared headline, reworded")
        advanceUntilIdle()

        assertThat(createViewModel(saved).state.value.title).isEqualTo("Shared headline, reworded")
    }

    @Test
    fun `an untouched form saves nothing, so it reopens with fresh defaults`() = runTest {
        val saved = SavedStateHandle()
        createViewModel(saved)
        advanceUntilIdle()

        assertThat(saved.keys()).isEmpty()
    }

    @Test
    fun `initial state has correct defaults`() {
        val vm = createViewModel()
        val state = vm.state.value
        assertThat(state.title).isEmpty()
        assertThat(state.forecast).isEqualTo(0.5f)
        assertThat(state.isSubmitting).isFalse()
        assertThat(state.error).isNull()
        assertThat(state.success).isFalse()
    }

    @Test
    fun `setTitle updates state`() {
        val vm = createViewModel()
        vm.setTitle("Will it rain?")
        assertThat(vm.state.value.title).isEqualTo("Will it rain?")
    }

    @Test
    fun `setResolveBy updates state`() {
        val vm = createViewModel()
        val date = LocalDate.of(2030, 6, 15)
        vm.setResolveBy(date)
        assertThat(vm.state.value.resolveBy).isEqualTo(date)
    }

    @Test
    fun `setForecast updates state`() {
        val vm = createViewModel()
        vm.setForecast(0.75f)
        assertThat(vm.state.value.forecast).isEqualTo(0.75f)
    }

    @Test
    fun `submit with blank title sets error`() = runTest {
        val vm = createViewModel()
        vm.setTitle("   ")

        vm.submit()
        advanceUntilIdle()

        assertThat(vm.state.value.error).isEqualTo("Title is required")
        coVerify(exactly = 0) { repository.createQuestion(any(), any(), any(), any()) }
    }

    @Test
    fun `submit sets success on completion`() = runTest {
        coEvery { repository.createQuestion(any(), any(), any(), any()) } returns "https://fatebook.io/q/new"

        val vm = createViewModel()
        vm.setTitle("Will it rain?")

        vm.submit()
        advanceUntilIdle()

        assertThat(vm.state.value.success).isTrue()
        assertThat(vm.state.value.isSubmitting).isFalse()
    }

    @Test
    fun `a second submit while the first is running creates one question`() = runTest {
        val vm = createViewModel()
        vm.setTitle("Will it rain?")

        vm.submit()
        vm.submit()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.createQuestion(any(), any(), any(), any()) }
    }

    @Test
    fun `submit after success does not create the question again`() = runTest {
        val vm = createViewModel()
        vm.setTitle("Will it rain?")
        vm.submit()
        advanceUntilIdle()
        assertThat(vm.state.value.success).isTrue()

        // The button is live again while the screen animates away.
        vm.submit()
        advanceUntilIdle()

        coVerify(exactly = 1) { repository.createQuestion(any(), any(), any(), any()) }
    }

    @Test
    fun `submit sets error on failure`() = runTest {
        coEvery { repository.createQuestion(any(), any(), any(), any()) } throws RuntimeException("API error")

        val vm = createViewModel()
        vm.setTitle("Will it rain?")

        vm.submit()
        advanceUntilIdle()

        assertThat(vm.state.value.error).isEqualTo("API error")
        assertThat(vm.state.value.success).isFalse()
        assertThat(vm.state.value.isSubmitting).isFalse()
    }

    @Test
    fun `submit rounds forecast to two decimals`() = runTest {
        coEvery { repository.createQuestion(any(), any(), any(), any()) } returns "url"

        val vm = createViewModel()
        vm.setTitle("Test?")
        vm.setForecast(0.756f)

        vm.submit()
        advanceUntilIdle()

        coVerify {
            repository.createQuestion(
                title = "Test?",
                resolveBy = any(),
                forecast = 0.76, // (0.756 * 100).roundToInt() / 100.0 = 76/100 = 0.76
                tags = any(),
            )
        }
    }

    @Test
    fun `submit trims title`() = runTest {
        coEvery { repository.createQuestion(any(), any(), any(), any()) } returns "url"

        val vm = createViewModel()
        vm.setTitle("  Will it rain?  ")

        vm.submit()
        advanceUntilIdle()

        coVerify {
            repository.createQuestion(
                title = "Will it rain?",
                resolveBy = any(),
                forecast = any(),
                tags = any(),
            )
        }
    }

    // --- tags ---

    @Test
    fun `addTag turns input into a chip and clears the field`() {
        val vm = createViewModel()
        vm.setTagInput("work")
        vm.addTag()

        assertThat(vm.state.value.tags).containsExactly("work")
        assertThat(vm.state.value.tagInput).isEmpty()
    }

    @Test
    fun `addTag ignores blanks and duplicates`() {
        val vm = createViewModel()
        vm.setTagInput("   ")
        vm.addTag()
        assertThat(vm.state.value.tags).isEmpty()

        vm.setTagInput("work")
        vm.addTag()
        vm.setTagInput("work")
        vm.addTag()
        assertThat(vm.state.value.tags).containsExactly("work")
    }

    @Test
    fun `removeTag drops the chip`() {
        val vm = createViewModel()
        vm.setTagInput("work")
        vm.addTag()
        vm.setTagInput("health")
        vm.addTag()

        vm.removeTag("work")

        assertThat(vm.state.value.tags).containsExactly("health")
    }

    @Test
    fun `submit sends chips plus any tag still in the input field`() = runTest {
        coEvery { repository.createQuestion(any(), any(), any(), any()) } returns "url"

        val vm = createViewModel()
        vm.setTitle("Test?")
        vm.setTagInput("work")
        vm.addTag()
        vm.setTagInput("health") // not chipped — should still be sent

        vm.submit()
        advanceUntilIdle()

        coVerify {
            repository.createQuestion(
                title = any(),
                resolveBy = any(),
                forecast = any(),
                tags = listOf("work", "health"),
            )
        }
    }

    // --- Templates ---

    private val gymTemplate = QuestionTemplate(
        id = 7,
        title = "Gym 3x this week?",
        defaultProbability = 0.7,
        tags = listOf("health"),
        resolveOffsetDays = 7,
    )

    @Test
    fun `templates from the repository reach state`() = runTest {
        every { templateRepository.observeTemplates() } returns flowOf(listOf(gymTemplate))

        val vm = createViewModel()
        advanceUntilIdle()

        assertThat(vm.state.value.templates).containsExactly(gymTemplate)
    }

    @Test
    fun `applyTemplate fills the form with the date offset from today`() {
        val vm = createViewModel()
        vm.setTagInput("stale")

        vm.applyTemplate(gymTemplate)

        val state = vm.state.value
        assertThat(state.title).isEqualTo("Gym 3x this week?")
        assertThat(state.forecast).isEqualTo(0.7f)
        assertThat(state.tags).containsExactly("health")
        assertThat(state.tagInput).isEmpty()
        assertThat(state.resolveBy).isEqualTo(LocalDate.now().plusDays(7))
    }

    @Test
    fun `saveCurrentAsTemplate stores the form with a day offset and pending tag`() = runTest {
        val vm = createViewModel()
        vm.setTitle("Ship the release?")
        vm.setForecast(0.6f)
        vm.setResolveBy(LocalDate.now().plusDays(10))
        vm.addTag()
        vm.setTagInput("work")

        vm.saveCurrentAsTemplate()
        advanceUntilIdle()

        coVerify { templateRepository.save("Ship the release?", 0.6, listOf("work"), 10) }
        assertThat(vm.state.value.templateMessage).isEqualTo("Template saved")
    }

    @Test
    fun `saveCurrentAsTemplate rejects a blank title`() = runTest {
        val vm = createViewModel()

        vm.saveCurrentAsTemplate()
        advanceUntilIdle()

        coVerify(exactly = 0) { templateRepository.save(any(), any(), any(), any()) }
        assertThat(vm.state.value.error).isNotNull()
    }

    @Test
    fun `deleteTemplate delegates to the repository`() = runTest {
        val vm = createViewModel()

        vm.deleteTemplate(7)
        advanceUntilIdle()

        coVerify { templateRepository.delete(7) }
    }
}
