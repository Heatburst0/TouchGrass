package com.example.touchgrass.features.reading.quiz

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.example.touchgrass.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Response
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Quiz generation on the Gemini API free tier. Two paths, both provider-agnostic
 * behind [QuizGenerator]: a TEXT path (used after on-device OCR — cheap, few
 * tokens) and a multimodal IMAGE path (vision fallback for photos OCR couldn't
 * read). Key comes from local.properties → BuildConfig.
 */
@Singleton
class GeminiQuizGenerator @Inject constructor() : QuizGenerator {

    // Tight timeouts: on a flaky connection it's better to fail fast and let the
    // coordinator serve the offline quiz than to hang for minutes.
    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        // Per request: a stalled model must fail over to the next one in time.
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    /** Models that rejected the thinking setting (older generations); sent without it. */
    private val noThinkingModels = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    override fun isConfigured(): Boolean = BuildConfig.GEMINI_API_KEY.isNotBlank()

    override suspend fun generateQuiz(
        pageImages: List<File>,
        questionCount: Int
    ): List<QuizQuestion> = withContext(Dispatchers.IO) {
        ensureConfigured()
        if (pageImages.isEmpty()) throw QuizGenerationException("No page photos to quiz on.")

        val parts = JSONArray().put(JSONObject().put("text", buildImagePrompt(questionCount)))
        pageImages.forEach { file ->
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", encodeImage(file))
                )
            )
        }
        runGeneration(parts, questionCount)
    }

    override suspend fun generateQuizFromText(
        pageText: String,
        questionCount: Int
    ): List<QuizQuestion> = withContext(Dispatchers.IO) {
        ensureConfigured()
        if (pageText.isBlank()) throw QuizGenerationException("No readable text to quiz on.")

        val parts = JSONArray().put(JSONObject().put("text", buildTextPrompt(questionCount, pageText)))
        runGeneration(parts, questionCount)
    }

    private fun ensureConfigured() {
        if (!isConfigured()) {
            throw QuizGenerationException(
                "No AI key configured. Get a free key at aistudio.google.com and add " +
                        "GEMINI_API_KEY=... to local.properties, then rebuild."
            )
        }
    }

    /** Shared request path: wrap [parts] in a request body, walk the model
     *  fallback list, and parse the winning response. */
    private suspend fun runGeneration(parts: JSONArray, questionCount: Int): List<QuizQuestion> {
        val payloadFor = { thinking: Boolean ->
            val config = JSONObject()
                .put("response_mime_type", "application/json")
                .put("temperature", 0.4)
            // Writing 3 questions needs little reasoning; default "high" thinking is most
            // of the wait. "low" is accepted by every Gemini 3.x Flash.
            if (thinking) config.put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
            JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
                .put("generationConfig", config)
                .toString()
        }

        // Free-tier model availability shifts as Google deprecates models
        // (e.g. gemini-2.0-flash now has a free-tier limit of 0). Walk the
        // list until one answers instead of hard-coding a single model.
        var lastFailure: QuizGenerationException? = null
        val order = modelOrder()
        for ((index, model) in order.withIndex()) {
            when (val outcome = requestWithRetry(model, payloadFor, isLast = index == order.lastIndex)) {
                is Outcome.Success -> {
                    if (model != MODELS.first()) {
                        Timber.tag("Quiz").i("Quiz served by fallback model %s", model)
                    }
                    return parseQuestions(outcome.body, questionCount)
                }
                is Outcome.TryNextModel -> {
                    lastFailure = outcome.failure
                    busyUntil[model] = System.currentTimeMillis() + BUSY_COOLDOWN_MS
                }
                is Outcome.Fatal -> throw outcome.failure
            }
        }
        throw lastFailure ?: QuizGenerationException("Quiz service unavailable. Try again later.")
    }

    private sealed interface Outcome {
        data class Success(val body: String) : Outcome
        data class TryNextModel(val failure: QuizGenerationException) : Outcome
        data class Fatal(val failure: QuizGenerationException) : Outcome
    }

    /** Models that were busy or stalled recently go to the back of the line for a while. */
    private val busyUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun modelOrder(): List<String> {
        val now = System.currentTimeMillis()
        return MODELS.sortedBy { if ((busyUntil[it] ?: 0L) > now) 1 else 0 } // stable: keeps preference
    }

    /**
     * Calls one model. An overload (503/500) or a stall moves on to the next model
     * straight away — retrying a busy model is what made quizzes miss their deadline —
     * and only the last model gets one short retry. Quota/retired errors (429/404) fall
     * through to the next model; bad-key errors (400/401/403) are fatal.
     */
    private suspend fun requestWithRetry(model: String, payloadFor: (Boolean) -> String, isLast: Boolean): Outcome {
        var overloadFailure: QuizGenerationException? = null
        val attempts = if (isLast) LAST_MODEL_ATTEMPTS else 1
        repeat(attempts) { attempt ->
            val thinking = model !in noThinkingModels
            val payload = payloadFor(thinking)
            val request = Request.Builder()
                .url("$BASE_URL/models/$model:generateContent")
                .header("x-goog-api-key", BuildConfig.GEMINI_API_KEY)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()

            try {
                client.newCall(request).await().use { response ->
                    val text = response.body?.string().orEmpty()
                    when {
                        response.isSuccessful -> return Outcome.Success(text)

                        // Temporarily overloaded / server error → retry same model
                        response.code == 503 || response.code == 500 -> {
                            Timber.tag("Quiz").w(
                                "Model %s overloaded (HTTP %d), attempt %d/%d",
                                model, response.code, attempt + 1, attempts
                            )
                            overloadFailure = QuizGenerationException(
                                "The quiz service is busy right now. Please try again in a moment."
                            )
                        }

                        // Quota zeroed / model retired / rate limited → next model
                        response.code == 429 || response.code == 404 -> {
                            Timber.tag("Quiz").w(
                                "Model %s unavailable (HTTP %d): %s",
                                model, response.code, text.take(300)
                            )
                            return Outcome.TryNextModel(
                                QuizGenerationException(
                                    "Free-tier quota is unavailable right now (tried " +
                                            "${MODELS.joinToString()}). Check ai.dev/rate-limit " +
                                            "or try again later."
                                )
                            )
                        }

                        // A 400 that isn't about the key is most likely an older model
                        // rejecting thinkingLevel: retry the same model without it.
                        response.code == 400 && thinking && !isKeyError(text) -> {
                            Timber.tag("Quiz").w("Model %s rejected thinking config: %s", model, text.take(200))
                            noThinkingModels += model
                            return@repeat // retry immediately, no backoff
                        }

                        response.code == 400 && !isKeyError(text) -> return Outcome.TryNextModel(
                            QuizGenerationException("The quiz service rejected the request. Try again.")
                        )

                        response.code == 400 || response.code == 401 || response.code == 403 ->
                            return Outcome.Fatal(
                                QuizGenerationException(
                                    "The AI key was rejected. Check GEMINI_API_KEY in local.properties."
                                )
                            )

                        else -> return Outcome.Fatal(
                            QuizGenerationException("Quiz service failed (HTTP ${response.code}). Try again.")
                        )
                    }
                }
            } catch (e: java.io.InterruptedIOException) {
                // This model stalled (timeout) — another model may well answer.
                Timber.tag("Quiz").w("Model %s timed out", model)
                return Outcome.TryNextModel(QuizGenerationException("The quiz service is slow right now.", e))
            } catch (e: IOException) {
                // No connection at all won't fix itself in a second or two — fail fast so
                // the coordinator can serve the offline quiz instead of retrying.
                Timber.tag("Quiz").w(e, "Network error on %s", model)
                return Outcome.Fatal(
                    QuizGenerationException("No connection to the quiz service. Check your internet.", e)
                )
            }

            if (attempt < attempts - 1) delay(LAST_MODEL_BACKOFF_MS)
        }
        // Exhausted retries on this model — let the caller try the next one
        return Outcome.TryNextModel(
            overloadFailure ?: QuizGenerationException("Quiz service unavailable. Try again later.")
        )
    }

    private fun buildImagePrompt(questionCount: Int) = """
        You are verifying that someone actually read the book pages in the attached photos.
        Create exactly $questionCount multiple-choice questions that can ONLY be answered by
        someone who read the text on these pages. Base every question strictly on the visible
        text; do not use outside knowledge. Each question has exactly 4 options with one
        correct answer, and wrong options must be plausible.

        Respond with ONLY a JSON array in this exact shape:
        [{"question": "...", "options": ["...","...","...","..."], "correctIndex": 0}]

        If the images do not contain readable book text, respond with:
        {"error": "short reason"}
    """.trimIndent()

    private fun buildTextPrompt(questionCount: Int, pageText: String) = """
        You are verifying that someone actually read the following book text.
        Create exactly $questionCount multiple-choice questions that can ONLY be answered by
        someone who read THIS text. Base every question strictly on it; do not use outside
        knowledge. Each question has exactly 4 options with one correct answer, and wrong
        options must be plausible.

        Respond with ONLY a JSON array in this exact shape:
        [{"question": "...", "options": ["...","...","...","..."], "correctIndex": 0}]

        If the text is too short or unreadable to make questions, respond with:
        {"error": "short reason"}

        TEXT:
        ${pageText.take(MAX_TEXT_CHARS)}
    """.trimIndent()

    private fun parseQuestions(responseText: String, expected: Int): List<QuizQuestion> {
        try {
            val root = JSONObject(responseText)
            val content = root.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
                .trim()
                .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()

            if (content.startsWith("{")) {
                val error = JSONObject(content).optString("error")
                throw QuizGenerationException(
                    if (error.isNotBlank()) "Couldn't read those pages: $error"
                    else "The AI returned an unexpected answer. Retake the photos and try again."
                )
            }

            val array = JSONArray(content)
            val questions = (0 until array.length()).map { i ->
                val q = array.getJSONObject(i)
                val options = q.getJSONArray("options")
                QuizQuestion(
                    question = q.getString("question"),
                    options = (0 until options.length()).map(options::getString),
                    correctIndex = q.getInt("correctIndex")
                )
            }.filter { it.options.size >= 2 && it.correctIndex in it.options.indices }

            if (questions.isEmpty()) {
                throw QuizGenerationException("No usable questions came back. Try clearer photos.")
            }
            return questions.take(expected)
        } catch (e: QuizGenerationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("Quiz").e(e, "Failed to parse quiz response")
            throw QuizGenerationException("Couldn't understand the quiz service response. Try again.", e)
        }
    }

    /** Downscale + JPEG-compress so multi-page uploads stay small on free tier. */
    private fun encodeImage(file: File): String {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)

        var sampleSize = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= MAX_DIMENSION_PX) {
            sampleSize *= 2
        }

        val bitmap = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sampleSize }
        ) ?: throw QuizGenerationException("Couldn't read one of the page photos.")

        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            bitmap.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    }

    private fun isKeyError(body: String) =
        body.contains("API_KEY", ignoreCase = true) || body.contains("API key", ignoreCase = true)

    /** Async OkHttp call that is cancelled with the coroutine (so deadlines really abort it). */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) = cont.resume(response)
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isCancelled) cont.resumeWithException(e)
            }
        })
    }

    companion object {
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"

        /**
         * Tried in order; first model that answers wins. All multimodal.
         * We lead with the "-latest" ALIASES because pinned versions
         * (e.g. gemini-2.5-flash) get gated to "no longer available to new
         * users" 404s, while the aliases always resolve to a current model.
         */
        private val MODELS = listOf(
            "gemini-flash-latest",
            "gemini-flash-lite-latest"
        )
        private const val MAX_DIMENSION_PX = 1536
        private const val JPEG_QUALITY = 80
        private const val MAX_TEXT_CHARS = 8000    // cap OCR text sent to the model
        private const val LAST_MODEL_ATTEMPTS = 2       // only the last model retries an overload
        private const val LAST_MODEL_BACKOFF_MS = 1000L
        private const val BUSY_COOLDOWN_MS = 10 * 60_000L // a busy model waits its turn for 10 min
    }
}
