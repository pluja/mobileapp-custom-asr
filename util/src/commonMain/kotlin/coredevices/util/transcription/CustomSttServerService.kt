package coredevices.util.transcription

import coredevices.analytics.CoreAnalytics
import coredevices.util.CoreConfigHolder
import coredevices.util.CustomSttServer
import coredevices.util.integrations.IntegrationTokenStorage
import coredevices.util.models.CactusSTTMode
import coredevices.util.writeWavHeader
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.formData
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.http.parseUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

const val CUSTOM_STT_MODEL_NAME = "custom-server"

private const val TRANSCRIPTIONS_PATH = "/audio/transcriptions"
private val WEB_ADDRESS = Regex("https?://[^/\\s]\\S*", RegexOption.IGNORE_CASE)

/**
 * Why the user's server gave no transcription. The message is safe to log; [detail] can name the
 * server or quote its reply, so only show it to the user.
 */
sealed class CustomSttServerError(message: String, val detail: String? = null) : Exception(message) {
    abstract val isTransient: Boolean

    class Unreachable(detail: String?) : CustomSttServerError("server unreachable", detail) {
        override val isTransient = true
    }

    class HttpError(val status: Int, detail: String?) : CustomSttServerError("HTTP $status", detail) {
        override val isTransient = status in setOf(408, 429, 502, 503, 504)
    }

    class NotATranscription : CustomSttServerError("response is not a transcription") {
        override val isTransient = false
    }

    /** The server answers, but none of the addresses tried is a transcription API. */
    class ApiNotFound(val attempts: List<Attempt>) : CustomSttServerError("no transcription API found") {
        override val isTransient = false

        class Attempt(val url: String, val error: CustomSttServerError)
    }

    internal val meansWrongAddress: Boolean
        get() = this is NotATranscription || (this is HttpError && (status == 404 || status == 405))
}

/** Speech recognition on a server the user set up, through the OpenAI transcription API. */
class CustomSttServerService(
    private val configHolder: CoreConfigHolder,
    private val tokenStorage: IntegrationTokenStorage,
    private val analytics: CoreAnalytics,
    engine: Lazy<HttpClientEngine>,
) {
    companion object {
        /** Below the ring's own limit, so a stalled server counts as a network error and is retried. */
        val REQUEST_TIMEOUT = 60.seconds

        private const val API_KEY = "custom_stt_server"
        private const val TEST_SAMPLE_RATE = 16_000
        private const val MAX_DETAIL_LENGTH = 300
        private val json = Json { ignoreUnknownKeys = true }
    }

    @Serializable
    private data class TranscriptionResponse(val text: String)

    private val client by lazy { HttpClient(engine.value) }

    suspend fun savedApiKey(): String = tokenStorage.getToken(API_KEY).orEmpty()

    suspend fun transcribe(audio: ByteArray, sampleRate: Int, language: STTLanguage): String {
        val server = configHolder.config.value.sttConfig.customServer
            ?: throw TranscriptionException.TranscriptionServiceUnavailable(CUSTOM_STT_MODEL_NAME)
        return try {
            request(server, savedApiKey(), audio, sampleRate, language)
                .also { analytics.logTranscriptionSuccess(CUSTOM_STT_MODEL_NAME) }
        } catch (e: CustomSttServerError) {
            val failure = if (e.isTransient) {
                TranscriptionException.TranscriptionNetworkError(e, CUSTOM_STT_MODEL_NAME)
            } else {
                TranscriptionException.TranscriptionServiceError(
                    "Custom server error: ${e.message}", e, CUSTOM_STT_MODEL_NAME,
                )
            }
            analytics.logTranscriptionFailure(
                CUSTOM_STT_MODEL_NAME, transcriptionFailureReason(failure), e.message,
            )
            throw failure
        }
    }

    /**
     * Looks for a transcription API at [address] and, only if one answers a test request, saves it
     * and switches speech recognition to it. Returns how long it took to answer.
     */
    suspend fun testAndUse(address: String, model: String, apiKey: String): Duration {
        val (server, elapsed) = findServer(address, model, apiKey)
        // Cancelling between the two writes would leave the new key paired with the old server.
        withContext(NonCancellable) {
            saveApiKey(apiKey)
            val config = configHolder.config.value
            configHolder.update(
                config.copy(
                    sttConfig = config.sttConfig.copy(mode = CactusSTTMode.CustomServer, customServer = server)
                )
            )
        }
        return elapsed
    }

    private suspend fun saveApiKey(apiKey: String) {
        if (apiKey.isEmpty()) {
            tokenStorage.deleteToken(API_KEY)
        } else {
            tokenStorage.saveToken(API_KEY, apiKey)
        }
    }

    private suspend fun findServer(address: String, model: String, apiKey: String): Pair<CustomSttServer, Duration> {
        val silence = ByteArray(TEST_SAMPLE_RATE * Short.SIZE_BYTES)
        val attempts = transcriptionUrls(address).map { url ->
            val server = CustomSttServer(url, model)
            try {
                val elapsed = measureTime {
                    request(server, apiKey, silence, TEST_SAMPLE_RATE, STTLanguage.Automatic)
                }
                return server to elapsed
            } catch (e: CustomSttServerError) {
                if (!e.meansWrongAddress) throw e
                CustomSttServerError.ApiNotFound.Attempt(url, e)
            }
        }
        throw CustomSttServerError.ApiNotFound(attempts)
    }

    private suspend fun request(
        server: CustomSttServer,
        apiKey: String,
        audio: ByteArray,
        sampleRate: Int,
        language: STTLanguage,
    ): String {
        val wav = Buffer().apply {
            writeWavHeader(sampleRate, audio.size)
            write(audio)
        }.readByteArray()
        val form = formData {
            if (server.model.isNotEmpty()) append("model", server.model)
            append("response_format", "json")
            (language as? STTLanguage.Specific)?.languageCodes?.firstOrNull()?.let { append("language", it) }
            append("file", wav, Headers.build {
                append(HttpHeaders.ContentType, "audio/wav")
                append(HttpHeaders.ContentDisposition, "filename=\"audio.wav\"")
            })
        }
        val (status, body) = try {
            val response = client.submitFormWithBinaryData(server.url, form) {
                if (apiKey.isNotEmpty()) bearerAuth(apiKey)
            }
            response.status to response.bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw CustomSttServerError.Unreachable(e.message)
        }
        if (!status.isSuccess()) {
            throw CustomSttServerError.HttpError(status.value, body.take(MAX_DETAIL_LENGTH).ifBlank { null })
        }
        return try {
            json.decodeFromString<TranscriptionResponse>(body).text.trim()
        } catch (_: IllegalArgumentException) {
            throw CustomSttServerError.NotATranscription()
        }
    }
}

/** Where [address], usually an OpenAI-style base URL, can have its transcription API. */
internal fun transcriptionUrls(address: String): List<String> {
    val base = address.trimEnd('/')
    return when {
        base.endsWith(TRANSCRIPTIONS_PATH) -> listOf(base)
        base.endsWith("/v1") -> listOf(base + TRANSCRIPTIONS_PATH)
        else -> listOf("$base/v1$TRANSCRIPTIONS_PATH", base + TRANSCRIPTIONS_PATH)
    }
}

fun isValidSttServerUrl(url: String): Boolean =
    WEB_ADDRESS.matches(url) && !parseUrl(url)?.host.isNullOrBlank()
