package dev.russell.fatebook.testutil

import dev.russell.fatebook.data.local.PendingMutationDao
import dev.russell.fatebook.data.local.PendingMutationEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

class FakePendingMutationDao : PendingMutationDao {

    private val _rows = MutableStateFlow<List<PendingMutationEntity>>(emptyList())
    private var nextId = 1L

    val stored: List<PendingMutationEntity>
        get() = _rows.value

    override suspend fun insert(mutation: PendingMutationEntity): Long {
        val id = nextId++
        val withId = mutation.copy(id = id)
        _rows.value = _rows.value + withId
        return id
    }

    override suspend fun nextPending(): PendingMutationEntity? =
        _rows.value.firstOrNull { it.status != PendingMutationEntity.STATUS_ERRORED }

    override suspend fun questionIdsWithQueuedMutations(): List<String> =
        _rows.value
            .filter { it.status != PendingMutationEntity.STATUS_ERRORED }
            .map { it.questionLocalId }
            .distinct()

    override fun observeErrored(): Flow<List<PendingMutationEntity>> =
        _rows.map { list -> list.filter { it.status == PendingMutationEntity.STATUS_ERRORED } }

    override suspend fun markInFlight(id: Long) {
        _rows.value = _rows.value.map {
            if (it.id == id) it.copy(status = PendingMutationEntity.STATUS_IN_FLIGHT) else it
        }
    }

    override suspend fun markPending(id: Long) {
        _rows.value = _rows.value.map {
            if (it.id == id) it.copy(status = PendingMutationEntity.STATUS_PENDING) else it
        }
    }

    override suspend fun markErrored(id: Long, error: String?) {
        _rows.value = _rows.value.map {
            if (it.id == id) it.copy(
                status = PendingMutationEntity.STATUS_ERRORED,
                attemptCount = it.attemptCount + 1,
                lastError = error,
            ) else it
        }
    }

    override suspend fun markPendingAfterAttempt(id: Long, error: String?) {
        _rows.value = _rows.value.map {
            if (it.id == id) it.copy(
                status = PendingMutationEntity.STATUS_PENDING,
                attemptCount = it.attemptCount + 1,
                lastError = error,
            ) else it
        }
    }

    override suspend fun retryAllErrored() {
        _rows.value = _rows.value.map {
            if (it.status == PendingMutationEntity.STATUS_ERRORED) {
                it.copy(status = PendingMutationEntity.STATUS_PENDING, lastError = null)
            } else it
        }
    }

    override suspend fun resetInFlight() {
        _rows.value = _rows.value.map {
            if (it.status == PendingMutationEntity.STATUS_IN_FLIGHT) {
                it.copy(status = PendingMutationEntity.STATUS_PENDING)
            } else it
        }
    }

    override suspend fun updatePayload(id: Long, payloadJson: String) {
        _rows.value = _rows.value.map {
            if (it.id == id) it.copy(payloadJson = payloadJson) else it
        }
    }

    override suspend fun delete(id: Long) {
        // Room's suspend calls fail in a cancelled coroutine; so does this one.
        currentCoroutineContext().ensureActive()
        _rows.value = _rows.value.filter { it.id != id }
    }

    override suspend fun deleteAll() {
        _rows.value = emptyList()
    }

    override suspend fun deleteByQuestion(questionLocalId: String) {
        _rows.value = _rows.value.filter { it.questionLocalId != questionLocalId }
    }

    override suspend fun rewriteQuestionId(oldId: String, newId: String) {
        _rows.value = _rows.value.map {
            if (it.questionLocalId == oldId) it.copy(questionLocalId = newId) else it
        }
    }

    override suspend fun getById(id: Long): PendingMutationEntity? =
        _rows.value.firstOrNull { it.id == id }
}
