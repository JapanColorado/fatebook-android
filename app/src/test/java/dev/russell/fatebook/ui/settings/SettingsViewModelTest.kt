package dev.russell.fatebook.ui.settings

import com.google.common.truth.Truth.assertThat
import dev.russell.fatebook.data.preferences.NotificationToggles
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.data.repository.ApiKeyConnector
import dev.russell.fatebook.data.repository.ConnectResult
import dev.russell.fatebook.notification.ReminderScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private val prefs = mockk<UserPreferences>(relaxed = true)
    private val connector = mockk<ApiKeyConnector>()
    private val reminderScheduler = mockk<ReminderScheduler>(relaxed = true)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        every { prefs.apiKey } returns "existing-key"
        every { prefs.notificationsEnabled } returns flowOf(false)
        every { prefs.reminderHour } returns flowOf(9)
        every { prefs.reminderMinute } returns flowOf(0)
        every { prefs.lastPredictionDateEpochMs } returns flowOf(0L)
        every { prefs.notificationToggles } returns flowOf(NotificationToggles())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun createViewModel() = SettingsViewModel(prefs, connector, reminderScheduler)

    @Test
    fun `initial state loads existing API key`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        assertThat(vm.state.value.apiKey).isEqualTo("existing-key")
    }

    @Test
    fun `setApiKey updates state`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.setApiKey("new-key")
        advanceUntilIdle()

        assertThat(vm.state.value.apiKey).isEqualTo("new-key")
    }

    @Test
    fun `validateAndSave sets validationResult true on success`() = runTest {
        coEvery { connector.connect("existing-key") } returns ConnectResult.Success

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.validateAndSave()
        advanceUntilIdle()

        assertThat(vm.state.value.validationResult).isTrue()
        assertThat(vm.state.value.isValidating).isFalse()
    }

    @Test
    fun `validateAndSave while offline reports the connection, not the key`() = runTest {
        coEvery { connector.connect(any()) } returns ConnectResult.NoConnection

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.validateAndSave()
        advanceUntilIdle()

        assertThat(vm.state.value.validationResult).isFalse()
        assertThat(vm.state.value.validationError).isEqualTo(ConnectResult.NoConnection.errorMessage)
    }

    @Test
    fun `validateAndSave sets error on failure`() = runTest {
        coEvery { connector.connect(any()) } returns ConnectResult.Invalid

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.validateAndSave()
        advanceUntilIdle()

        assertThat(vm.state.value.validationResult).isFalse()
        assertThat(vm.state.value.validationError).isNotNull()
    }

    @Test
    fun `setNotificationsEnabled true requests permission`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.setNotificationsEnabled(true)
        advanceUntilIdle()

        assertThat(vm.state.value.shouldRequestNotificationPermission).isTrue()
    }

    @Test
    fun `setNotificationsEnabled false cancels reminder`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.setNotificationsEnabled(false)
        advanceUntilIdle()

        coVerify { prefs.setNotificationsEnabled(false) }
        verify { reminderScheduler.cancel() }
    }

    @Test
    fun `onNotificationPermissionResult granted enables and schedules`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.setNotificationsEnabled(true)
        vm.onNotificationPermissionResult(granted = true)
        advanceUntilIdle()

        coVerify { prefs.setNotificationsEnabled(true) }
        verify { reminderScheduler.schedule(any(), any()) }
    }

    @Test
    fun `onNotificationPermissionResult denied does not enable`() = runTest {
        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.setNotificationsEnabled(true)
        vm.onNotificationPermissionResult(granted = false)
        advanceUntilIdle()

        coVerify(exactly = 0) { prefs.setNotificationsEnabled(true) }
        assertThat(vm.state.value.shouldRequestNotificationPermission).isFalse()
    }

    @Test
    fun `setReminderTime updates prefs and reschedules when enabled`() = runTest {
        every { prefs.notificationsEnabled } returns flowOf(true)

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.setReminderTime(14, 30)
        advanceUntilIdle()

        coVerify { prefs.setReminderTime(14, 30) }
        verify { reminderScheduler.schedule(14, 30) }
    }

    @Test
    fun `setReminderTime does not reschedule when disabled`() = runTest {
        every { prefs.notificationsEnabled } returns flowOf(false)

        val vm = createViewModel()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.state.collect {}
        }
        advanceUntilIdle()

        vm.setReminderTime(14, 30)
        advanceUntilIdle()

        coVerify { prefs.setReminderTime(14, 30) }
        verify(exactly = 0) { reminderScheduler.schedule(any(), any()) }
    }

    @Test
    fun `per-kind toggles write through to prefs`() = runTest {
        val vm = createViewModel()
        advanceUntilIdle()

        vm.setDailyReminderEnabled(false)
        vm.setReadyToResolveEnabled(false)
        vm.setResolvingSoonEnabled(true)
        advanceUntilIdle()

        coVerify { prefs.setDailyReminderEnabled(false) }
        coVerify { prefs.setReadyToResolveEnabled(false) }
        coVerify { prefs.setResolvingSoonEnabled(true) }
    }
}
