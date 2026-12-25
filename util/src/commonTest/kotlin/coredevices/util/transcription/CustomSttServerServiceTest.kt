package coredevices.util.transcription

import com.russhwolf.settings.MapSettings
import coredevices.analytics.CoreAnalytics
import coredevices.util.CoreConfig
import coredevices.util.CoreConfigHolder
import coredevices.util.CustomSttServer
import coredevices.util.STTConfig
import coredevices.util.integrations.IntegrationTokenStorage
import coredevices.util.models.CactusSTTMode
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val SPANISH = Regex("""name="?language"?[\s\S]*?\r\n\r\nes\r\n""")

class CustomSttServerServiceTest {
    private val server = CustomSttServer("http://192.168.1.5:8000/v1/audio/transcriptions", "whisper-large-v3", "es")
    private val keys = FakeKeyStorage()
    private val analytics = FakeAnalytics()
    private val requests = mutableListOf<HttpRequestData>()
    private val config = CoreConfigHolder(CoreConfig(), MapSettings(), Json)

    private fun service(
        reply: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = { respond("""{"text":" Hello there. "}""") },
    ) = CustomSttServerService(
        config, keys, analytics,
        lazyOf(MockEngine { request ->
            requests += request
            reply(request)
        }),
    )

    private fun useServer(apiKey: String? = null) {
        config.update(
            CoreConfig(sttConfig = STTConfig(mode = CactusSTTMode.CustomServer, customServer = server))
        )
        apiKey?.let { keys.tokens["custom_stt_server"] = it }
    }

    private suspend fun CustomSttServerService.transcribeClip() = transcribe(byteArrayOf(1, 2, 3, 4), 16_000)

    private suspend fun HttpRequestData.bodyText() = body.toByteArray().decodeToString()

    @Test
    fun sendsTheClipAsWavAndReturnsTheTrimmedText() = runTest {
        useServer(apiKey = "secret")

        val text = service().transcribeClip()

        assertEquals("Hello there.", text)
        val request = requests.single()
        assertEquals(server.url, request.url.toString())
        assertEquals("Bearer secret", request.headers[HttpHeaders.Authorization])
        val body = request.bodyText()
        assertContains(body, "whisper-large-v3")
        assertContains(body, "filename=\"audio.wav\"")
        assertContains(body, "RIFF")
        assertTrue(SPANISH.containsMatchIn(body))
        assertEquals(listOf("transcription.success"), analytics.events.map { it.first })
    }

    @Test
    fun leavesOutWhatTheUserDidNotSet() = runTest {
        config.update(CoreConfig(sttConfig = STTConfig(customServer = CustomSttServer(server.url))))

        service().transcribeClip()

        val request = requests.single()
        assertNull(request.headers[HttpHeaders.Authorization])
        val body = request.bodyText()
        assertFalse(body.contains(Regex("""name="?(model|language)""")))
    }

    @Test
    fun withoutAServerItIsUnavailable() = runTest {
        assertFailsWith<TranscriptionException.TranscriptionServiceUnavailable> { service().transcribeClip() }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun temporaryFailuresAreNetworkErrorsSoRecordingsAreRetried() = runTest {
        useServer()
        listOf(408, 429, 502, 503, 504).forEach { status ->
            assertFailsWith<TranscriptionException.TranscriptionNetworkError>("HTTP $status") {
                service { respond("busy", HttpStatusCode.fromValue(status)) }.transcribeClip()
            }
        }
        assertFailsWith<TranscriptionException.TranscriptionNetworkError> {
            service { throw IOException("Connection refused") }.transcribeClip()
        }
    }

    @Test
    fun permanentFailuresAreNotRetried() = runTest {
        useServer()
        listOf(400, 401, 404, 500).forEach { status ->
            assertFailsWith<TranscriptionException.TranscriptionServiceError>("HTTP $status") {
                service { respond("no", HttpStatusCode.fromValue(status)) }.transcribeClip()
            }
        }
        listOf("<html>Sign in</html>", "{}", "").forEach { body ->
            val error = assertFailsWith<TranscriptionException.TranscriptionServiceError>(body) {
                service { respond(body) }.transcribeClip()
            }
            assertIs<CustomSttServerError.NotATranscription>(error.cause)
        }
    }

    @Test
    fun theKeyIsNotForwardedToAnotherAddress() = runTest {
        useServer(apiKey = "secret")

        val error = assertFailsWith<TranscriptionException.TranscriptionServiceError> {
            service {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://elsewhere.example/"))
            }.transcribeClip()
        }

        assertEquals(302, assertIs<CustomSttServerError.HttpError>(error.cause).status)
        assertEquals(1, requests.size)
    }

    @Test
    fun logsAndAnalyticsGetNeitherTheAddressNorTheServerReply() = runTest {
        useServer(apiKey = "secret")

        val rejected = assertFailsWith<TranscriptionException> {
            service { respond("bad key: secret", HttpStatusCode.Unauthorized) }.transcribeClip()
        }
        val unreachable = assertFailsWith<TranscriptionException> {
            service { throw IOException("Failed to connect to 192.168.1.5 with secret") }.transcribeClip()
        }

        val logged = rejected.stackTraceToString() + unreachable.stackTraceToString() +
            analytics.events + config.config.value.sttConfig
        assertFalse(logged.contains("secret"), logged)
        assertFalse(logged.contains("192.168.1.5"), logged)
    }

    @Test
    fun aWorkingServerIsSavedAndUsed() = runTest {
        service().testAndUse(server, "secret")

        assertEquals(CactusSTTMode.CustomServer, config.config.value.sttConfig.mode)
        assertEquals(server, config.config.value.sttConfig.customServer)
        assertEquals("secret", service().savedApiKey())
        assertTrue(analytics.events.isEmpty())
    }

    @Test
    fun theTestSendsTheLanguageSoARejectedOneIsNotSaved() = runTest {
        assertFailsWith<CustomSttServerError.HttpError> {
            service { request ->
                if (SPANISH.containsMatchIn(request.bodyText())) respond("unknown language", HttpStatusCode.BadRequest)
                else respond("""{"text":""}""")
            }.testAndUse(server, "")
        }

        assertEquals(CoreConfig().sttConfig, config.config.value.sttConfig)
    }

    @Test
    fun aServerThatFailsTheTestChangesNothing() = runTest {
        keys.tokens["custom_stt_server"] = "old"

        val error = assertFailsWith<CustomSttServerError.HttpError> {
            service { respond("wrong key", HttpStatusCode.Unauthorized) }
                .testAndUse(server.copy(url = "http://192.168.1.5:8000"), "new")
        }

        assertEquals(401, error.status)
        assertEquals("wrong key", error.detail)
        assertEquals(1, requests.size)
        assertEquals(CoreConfig().sttConfig, config.config.value.sttConfig)
        assertEquals("old", service().savedApiKey())
    }

    @Test
    fun leavingWhileSavingNeverPairsTheNewKeyWithTheOldServer() = runTest {
        useServer(apiKey = "old")
        val keySaved = CompletableDeferred<Unit>()
        keys.afterSave = {
            keySaved.complete(Unit)
            delay(1.seconds)
        }

        val job = launch { service().testAndUse(CustomSttServer("http://nas.local/v1"), "new") }
        keySaved.await()
        job.cancelAndJoin()

        assertEquals("new", service().savedApiKey())
        assertEquals("http://nas.local/v1/audio/transcriptions", config.config.value.sttConfig.customServer?.url)
    }

    @Test
    fun anEmptyKeyRemovesTheSavedOne() = runTest {
        keys.tokens["custom_stt_server"] = "old"

        service().testAndUse(server, "")

        assertNull(requests.single().headers[HttpHeaders.Authorization])
        assertTrue(keys.tokens.isEmpty())
    }

    @Test
    fun savesTheAddressWhereTheApiWasFound() = runTest {
        val withoutVersion = "http://nas.local/audio/transcriptions"

        service { request ->
            if (request.url.toString() == withoutVersion) respond("""{"text":""}""")
            else respond("Not Found", HttpStatusCode.NotFound)
        }.testAndUse(CustomSttServer("http://nas.local/"), "")

        assertEquals(withoutVersion, config.config.value.sttConfig.customServer?.url)
        assertEquals(
            listOf("http://nas.local/v1/audio/transcriptions", withoutVersion),
            requests.map { it.url.toString() },
        )
    }

    @Test
    fun whenNoApiIsFoundTheErrorSaysWhatWasTried() = runTest {
        val error = assertFailsWith<CustomSttServerError.ApiNotFound> {
            service { request ->
                if ("/v1/" in request.url.toString()) respond("no such model", HttpStatusCode.NotFound)
                else respond("<html>Welcome</html>")
            }.testAndUse(CustomSttServer("http://nas.local"), "")
        }

        val (versioned, unversioned) = error.attempts
        assertEquals("http://nas.local/v1/audio/transcriptions", versioned.url)
        assertEquals(404, assertIs<CustomSttServerError.HttpError>(versioned.error).status)
        assertEquals("no such model", versioned.error.detail)
        assertEquals("http://nas.local/audio/transcriptions", unversioned.url)
        assertIs<CustomSttServerError.NotATranscription>(unversioned.error)
        assertEquals(CoreConfig().sttConfig, config.config.value.sttConfig)
    }

    @Test
    fun anUnreachableServerIsOnlyTriedOnce() = runTest {
        assertFailsWith<CustomSttServerError.Unreachable> {
            service { throw IOException("Connection refused") }.testAndUse(CustomSttServer("http://nas.local"), "")
        }
        assertEquals(1, requests.size)
    }

    @Test
    fun commonAddressStylesLeadToTheTranscriptionApi() {
        val openAi = listOf("https://api.openai.com/v1/audio/transcriptions")
        assertEquals(openAi, transcriptionUrls("https://api.openai.com/v1"))
        assertEquals(openAi, transcriptionUrls("https://api.openai.com/v1/"))
        assertEquals(openAi, transcriptionUrls("https://api.openai.com/v1/audio/transcriptions"))
        assertEquals(
            openAi + "https://api.openai.com/audio/transcriptions",
            transcriptionUrls("https://api.openai.com"),
        )
    }

    @Test
    fun theServerSurvivesARestart() {
        val settings = MapSettings()
        val sttConfig = STTConfig(mode = CactusSTTMode.CustomServer, customServer = server)
        CoreConfigHolder(CoreConfig(), settings, Json).update(CoreConfig(sttConfig = sttConfig))

        assertEquals(sttConfig, CoreConfigHolder(CoreConfig(), settings, Json).config.value.sttConfig)
    }

    @Test
    fun onlyFullWebAddressesAreValid() {
        listOf("http://192.168.1.5:8000/inference", "https://api.openai.com/v1/audio/transcriptions", "HTTP://nas.local/stt")
            .forEach { assertTrue(isValidSttServerUrl(it), it) }
        listOf("", "http://", "https:///path", "192.168.1.5:8000", "ftp://nas.local", "http://nas.local/a b", "file:///etc")
            .forEach { assertFalse(isValidSttServerUrl(it), it) }
    }

    private class FakeKeyStorage : IntegrationTokenStorage {
        val tokens = mutableMapOf<String, String>()
        var afterSave: suspend () -> Unit = {}
        override suspend fun saveToken(key: String, token: String) {
            tokens[key] = token
            afterSave()
        }
        override suspend fun getToken(key: String) = tokens[key]
        override suspend fun deleteToken(key: String) { tokens.remove(key) }
    }

    private class FakeAnalytics : CoreAnalytics {
        val events = mutableListOf<Pair<String, Map<String, Any>?>>()
        override fun logEvent(name: String, parameters: Map<String, Any>?) { events += name to parameters }
        override suspend fun logHeartbeatState(name: String, value: Boolean, timestamp: Instant) = Unit
        override suspend fun processHeartbeat() = Unit
        override fun updateLastConnectedSerial(serial: String?) = Unit
        override fun updateRingTransferDurationMetric(duration: Duration) = Unit
        override fun updateRingLifetimeCollectionCount(serial: String, count: Int) = Unit
        override fun updateRingBatteryVoltage(voltageMilliV: Int) = Unit
        override fun incrementHeartbeatCounter(name: String) = Unit
        override fun recordHeartbeatDuration(name: String, duration: Duration) = Unit
    }
}
