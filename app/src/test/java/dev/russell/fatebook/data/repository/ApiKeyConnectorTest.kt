package dev.russell.fatebook.data.repository

import com.google.common.truth.Truth.assertThat
import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.widget.WidgetRefresher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException

class ApiKeyConnectorTest {

    private val prefs = mockk<UserPreferences>(relaxed = true)
    private val repository = mockk<QuestionRepository>(relaxed = true)
    private val widgetRefresher = mockk<WidgetRefresher>(relaxed = true)
    private val connector = ApiKeyConnector(prefs, repository, widgetRefresher)

    @Test
    fun `valid key is trimmed and kept`() = runTest {
        every { prefs.apiKey } returns null
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.Valid

        val result = connector.connect("  abc  ")

        assertThat(result).isEqualTo(ConnectResult.Success)
        verify { prefs.apiKey = "abc" }
    }

    @Test
    fun `invalid key restores the previous key`() = runTest {
        every { prefs.apiKey } returns "old"
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.Rejected

        val result = connector.connect("new")

        assertThat(result).isEqualTo(ConnectResult.Invalid)
        verifyOrder {
            prefs.apiKey = "new"
            prefs.apiKey = "old"
        }
    }

    @Test
    fun `being offline is reported as no connection, not as a bad key`() = runTest {
        every { prefs.apiKey } returns "old"
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.NoConnection

        val result = connector.connect("new")

        assertThat(result).isEqualTo(ConnectResult.NoConnection)
        assertThat(result.errorMessage).contains("connection")
        // The untested key is not kept.
        verifyOrder {
            prefs.apiKey = "new"
            prefs.apiKey = "old"
        }
    }

    @Test
    fun `a Fatebook outage is reported as such and keeps the previous key`() = runTest {
        every { prefs.apiKey } returns "old"
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.ServerError(503)

        val result = connector.connect("new")

        assertThat(result).isEqualTo(ConnectResult.ServerError(503))
        assertThat(result.errorMessage).contains("503")
        verify { prefs.apiKey = "old" }
    }

    @Test
    fun `a different key is handed to the repository to sort out whose data is cached`() = runTest {
        every { prefs.apiKey } returns "old"
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.Valid
        coEvery { repository.adoptApiKey() } returns true

        val result = connector.connect("new")

        assertThat(result).isEqualTo(ConnectResult.Success)
        coVerify(exactly = 1) { repository.adoptApiKey() }
        coVerify { widgetRefresher.refresh() }
    }

    @Test
    fun `the first key ever entered goes through the same path`() = runTest {
        every { prefs.apiKey } returns null
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.Valid

        connector.connect("first")

        coVerify(exactly = 1) { repository.adoptApiKey() }
    }

    @Test
    fun `re-entering the same key leaves the cache alone`() = runTest {
        every { prefs.apiKey } returns "same"
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.Valid

        val result = connector.connect("same")

        assertThat(result).isEqualTo(ConnectResult.Success)
        coVerify(exactly = 0) { repository.adoptApiKey() }
    }

    @Test
    fun `if the new account's feed can't be fetched the previous key and cache stay`() = runTest {
        every { prefs.apiKey } returns "old"
        coEvery { repository.checkApiKey() } returns ApiKeyCheck.Valid
        coEvery { repository.adoptApiKey() } throws IOException("connection reset")

        val result = connector.connect("new")

        assertThat(result).isEqualTo(ConnectResult.NoConnection)
        verifyOrder {
            prefs.apiKey = "new"
            prefs.apiKey = "old"
        }
    }
}
