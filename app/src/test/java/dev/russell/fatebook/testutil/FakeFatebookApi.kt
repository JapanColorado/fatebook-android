package dev.russell.fatebook.testutil

import dev.russell.fatebook.data.remote.FatebookApi
import dev.russell.fatebook.data.remote.dto.QuestionDto
import dev.russell.fatebook.data.remote.dto.QuestionsResponseDto

class FakeFatebookApi : FatebookApi {

    var getQuestionsResponse: (cursor: Int?) -> QuestionsResponseDto = {
        TestData.questionsResponse()
    }
    var createQuestionResult: String = "https://fatebook.io/q/new"
    /** Runs once the server has "accepted" a comment, before the call returns. */
    var onAddComment: (() -> Unit)? = null
    /** Thrown after the call is recorded: the request "arrived" but the reply didn't. */
    var createQuestionError: Exception? = null
    var resolveQuestionError: Exception? = null
    var addForecastError: Exception? = null
    var validateApiKeyError: Exception? = null
    var editQuestionError: Exception? = null
    var deleteQuestionError: Exception? = null
    var addCommentError: Exception? = null
    var setSharedPubliclyError: Exception? = null

    val getQuestionsCalls = mutableListOf<Int?>()
    val createQuestionCalls = mutableListOf<CreateQuestionCall>()

    data class CreateQuestionCall(
        val title: String,
        val resolveBy: String,
        val forecast: Double,
        val tags: List<String>?,
    )
    val resolveQuestionCalls = mutableListOf<ResolveQuestionCall>()
    val addForecastCalls = mutableListOf<AddForecastCall>()
    val editQuestionCalls = mutableListOf<EditQuestionCall>()
    val deleteQuestionCalls = mutableListOf<String>()
    val addCommentCalls = mutableListOf<Pair<String, String>>()
    val setSharedPubliclyCalls = mutableListOf<SetSharedPubliclyCall>()

    data class ResolveQuestionCall(
        val questionId: String,
        val resolution: String,
        val apiKey: String,
        val questionType: String,
        val optionId: String?,
    )

    data class AddForecastCall(
        val questionId: String,
        val forecast: Double,
        val apiKey: String,
        val optionId: String?,
    )

    data class EditQuestionCall(
        val questionId: String,
        val title: String?,
        val resolveBy: String?,
        val notes: String?,
    )

    data class SetSharedPubliclyCall(
        val questionId: String,
        val sharedPublicly: Boolean,
        val unlisted: Boolean,
    )

    override suspend fun getQuestions(
        limit: Int,
        cursor: Int?,
        resolved: Boolean?,
        unresolved: Boolean?,
        readyToResolve: Boolean?,
        resolvingSoon: Boolean?,
        searchString: String?,
        sortEarliestFirst: Boolean?,
    ): QuestionsResponseDto {
        getQuestionsCalls.add(cursor)
        return getQuestionsResponse(cursor)
    }

    override suspend fun createQuestion(
        title: String,
        resolveBy: String,
        forecast: Double,
        tags: List<String>?,
    ): String {
        createQuestionCalls.add(CreateQuestionCall(title, resolveBy, forecast, tags))
        createQuestionError?.let { throw it }
        return createQuestionResult
    }

    override suspend fun resolveQuestion(
        questionId: String,
        resolution: String,
        apiKey: String,
        questionType: String,
        optionId: String?,
    ) {
        resolveQuestionError?.let { throw it }
        resolveQuestionCalls.add(
            ResolveQuestionCall(questionId, resolution, apiKey, questionType, optionId),
        )
    }

    override suspend fun addForecast(
        questionId: String,
        forecast: Double,
        apiKey: String,
        optionId: String?,
    ) {
        addForecastError?.let { throw it }
        addForecastCalls.add(AddForecastCall(questionId, forecast, apiKey, optionId))
    }

    override suspend fun validateApiKey(limit: Int): QuestionsResponseDto {
        validateApiKeyError?.let { throw it }
        return TestData.questionsResponse()
    }

    override suspend fun editQuestion(
        questionId: String,
        title: String?,
        resolveBy: String?,
        notes: String?,
        apiKey: String,
    ) {
        editQuestionError?.let { throw it }
        editQuestionCalls.add(EditQuestionCall(questionId, title, resolveBy, notes))
    }

    override suspend fun deleteQuestion(questionId: String) {
        deleteQuestionError?.let { throw it }
        deleteQuestionCalls.add(questionId)
    }

    override suspend fun addComment(
        questionId: String,
        comment: String,
        apiKey: String,
    ) {
        addCommentError?.let { throw it }
        addCommentCalls.add(questionId to comment)
        onAddComment?.invoke()
    }

    override suspend fun setSharedPublicly(
        questionId: String,
        sharedPublicly: Boolean,
        unlisted: Boolean,
        apiKey: String,
    ) {
        setSharedPubliclyError?.let { throw it }
        setSharedPubliclyCalls.add(SetSharedPubliclyCall(questionId, sharedPublicly, unlisted))
    }
}
