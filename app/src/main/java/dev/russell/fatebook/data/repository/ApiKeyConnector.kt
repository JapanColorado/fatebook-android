package dev.russell.fatebook.data.repository

import dev.russell.fatebook.data.preferences.UserPreferences
import dev.russell.fatebook.widget.WidgetRefresher
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

sealed interface ConnectResult {
    data object Success : ConnectResult

    /** Fatebook did not accept the key. */
    data object Invalid : ConnectResult

    /** Fatebook could not be reached, so the key was never judged. */
    data object NoConnection : ConnectResult

    /** Fatebook answered with a rate limit, an outage or something unreadable instead of a verdict. */
    data class ServerError(val code: Int?) : ConnectResult

    /** What to tell the user, or null on success. */
    val errorMessage: String?
        get() = when (this) {
            Success -> null
            Invalid -> "Fatebook didn't accept this API key. Check it and try again."
            NoConnection -> "Couldn't reach Fatebook. Check your connection and try again."
            is ServerError ->
                "Fatebook isn't responding properly right now" +
                    (code?.let { " (HTTP $it)" } ?: "") + ". Try again in a moment."
        }
}

/**
 * Validates an API key against Fatebook and persists it on success.
 *
 * The key is written to prefs *before* the request so [dev.russell.fatebook.data.remote.ApiKeyInterceptor]
 * picks it up; on failure the previous key is restored rather than wiped, so a
 * typo while re-entering a key never logs the user out. Shared by Settings and
 * Onboarding.
 *
 * A key for a different account replaces the cached data: see
 * [QuestionRepository.adoptApiKey].
 */
@Singleton
class ApiKeyConnector @Inject constructor(
    private val prefs: UserPreferences,
    private val repository: QuestionRepository,
    private val widgetRefresher: WidgetRefresher,
) {
    suspend fun connect(rawKey: String): ConnectResult {
        val key = rawKey.trim()
        val previous = prefs.apiKey
        prefs.apiKey = key
        val failure = when (val check = repository.checkApiKey()) {
            ApiKeyCheck.Valid -> null
            ApiKeyCheck.Rejected -> ConnectResult.Invalid
            ApiKeyCheck.NoConnection -> ConnectResult.NoConnection
            is ApiKeyCheck.ServerError -> ConnectResult.ServerError(check.code)
        }
        if (failure != null) {
            prefs.apiKey = previous
            return failure
        }
        if (previous != key) {
            // A different account may be behind the new key. The repository
            // works that out and, if so, clears what belonged to the old one.
            // If it can't even fetch the feed, nothing has changed yet: put the
            // previous key back so the cache and the key never disagree.
            try {
                repository.adoptApiKey()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                prefs.apiKey = previous
                return when (e) {
                    is IOException -> ConnectResult.NoConnection
                    is HttpException -> ConnectResult.ServerError(e.code())
                    else -> ConnectResult.ServerError(null)
                }
            }
            runCatching { widgetRefresher.refresh() }
        }
        return ConnectResult.Success
    }
}
