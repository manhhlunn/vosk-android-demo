package com.example.aitranslator.translation

import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SubtitleSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GeminiLiveTranslateClientTest {

    private class FakeSocket(
        val apiKey: String,
        val callbacks: LiveTranslateSocketCallbacks
    ) : LiveTranslateSocket {
        val sentMessages = mutableListOf<String>()
        var closedCode: Int? = null
        var closedReason: String? = null
        var cancelled: Boolean = false

        override fun sendText(text: String): Boolean {
            sentMessages.add(text)
            return true
        }

        override fun close(code: Int, reason: String) {
            closedCode = code
            closedReason = reason
        }

        override fun cancel() {
            cancelled = true
        }
    }

    @Before
    fun setUp() {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                geminiApiKey = "AIzaKeyPrimary0001",
                geminiApiKeys = listOf("AIzaKeyPrimary0001", "AIzaKeyBackup00002"),
                movieGenreCode = MovieGenre.ACTION_CRIME.code,
                movieMode = true
            )
        )
    }

    @After
    fun tearDown() {
        SettingsRepository.resetForTest()
    }

    @Test
    fun `buildSetupMessageJson contains gemini-4-live-translate, vi target, AUDIO modality and movie genre`() {
        val raw = GeminiLiveTranslateClient.buildSetupMessageJson(
            movieGenre = MovieGenre.HISTORICAL,
            targetLanguageCode = "vi"
        )
        val setup = JSONObject(raw).getJSONObject("setup")
        assertEquals("models/gemini-4-live-translate", setup.getString("model"))
        assertTrue(setup.has("outputAudioTranscription"))
        val genCfg = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", genCfg.getJSONArray("responseModalities").getString(0))
        val transCfg = genCfg.getJSONObject("translationConfig")
        assertEquals("vi", transCfg.getString("targetLanguageCode"))
        assertEquals(false, transCfg.getBoolean("echoTargetLanguage"))

        val instructionText = setup.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        assertTrue(instructionText.contains("ta/ngươi"))
    }

    @Test
    fun `pcmShortsToLittleEndianBytes and buildAudioInputJson encode 16kHz PCM accurately`() {
        val samples = shortArrayOf(0x0102.toShort(), (-1).toShort())
        val bytes = GeminiLiveTranslateClient.pcmShortsToLittleEndianBytes(samples, 2)
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0xFF.toByte(), 0xFF.toByte()), bytes)

        val audioJson = JSONObject(GeminiLiveTranslateClient.buildAudioInputJson(bytes))
        val audio = audioJson.getJSONObject("realtimeInput").getJSONObject("audio")
        assertEquals("audio/pcm;rate=16000", audio.getString("mimeType"))
        assertEquals("AgH//w==", audio.getString("data"))
    }

    @Test
    fun `computePcmRms distinguishes silence from speech`() {
        val silence = ShortArray(1600) { 0 }
        val loudSpeech = ShortArray(1600) { 1200 }
        assertEquals(0.0, GeminiLiveTranslateClient.computePcmRms(silence, silence.size), 0.01)
        assertEquals(1200.0, GeminiLiveTranslateClient.computePcmRms(loudSpeech, loudSpeech.size), 0.01)
    }

    @Test
    fun `isRateLimitFailure matches HTTP 429 and quota errors without matching unrelated numbers`() {
        assertTrue(GeminiLiveTranslateClient.isRateLimitFailure(429, "Too many requests"))
        assertTrue(GeminiLiveTranslateClient.isRateLimitFailure(null, "HTTP 429 rate exceeded"))
        assertTrue(GeminiLiveTranslateClient.isRateLimitFailure(null, "RESOURCE_EXHAUSTED"))
        assertFalse(GeminiLiveTranslateClient.isRateLimitFailure(500, "internal error request_id=14290"))
    }

    @Test
    fun `parseServerMessage handles setupComplete, goAway, transcript chunks and ignores raw audio`() {
        assertEquals(
            LiveTranslateServerEvent.SetupComplete,
            GeminiLiveTranslateClient.parseServerMessage("""{"setupComplete":{}}""")
        )
        assertEquals(
            LiveTranslateServerEvent.GoAway("50s"),
            GeminiLiveTranslateClient.parseServerMessage("""{"goAway":{"timeLeft":"50s"}}""")
        )
        assertEquals(
            LiveTranslateServerEvent.Transcript(
                text = "Chúng ta phải đi ngay!",
                turnComplete = true,
                generationComplete = false,
                interrupted = false
            ),
            GeminiLiveTranslateClient.parseServerMessage(
                """{"serverContent":{"outputTranscription":{"text":"Chúng ta phải đi ngay!"},"turnComplete":true}}"""
            )
        )
        assertEquals(
            LiveTranslateServerEvent.Ignored,
            GeminiLiveTranslateClient.parseServerMessage(
                """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAAA"}}]}}}"""
            )
        )
    }

    @Test
    fun `empty turnComplete following generationComplete does not replay or extend subtitles`() = runTest {
        lateinit var socket: FakeSocket
        val states = mutableListOf<String>()
        val client = GeminiLiveTranslateClient(
            scope = backgroundScope,
            onSubtitleUpdate = { state, _ -> states.add(state.translatedText) },
            socketFactory = { _, key, callbacks ->
                socket = FakeSocket(key, callbacks)
                callbacks.onOpen(socket)
                socket
            },
            clockMs = { testScheduler.currentTime + 1_000L },
            subtitleSilenceClearMs = 8_000L
        )
        client.start()
        socket.callbacks.onMessage("""{"setupComplete":{}}""")
        socket.callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Xin chào."},"generationComplete":true}}"""
        )
        advanceTimeBy(7_000)
        socket.callbacks.onMessage("""{"serverContent":{"turnComplete":true}}""")
        assertEquals(listOf("Xin chào."), states)
        advanceTimeBy(1_100)
        assertEquals(listOf("Xin chào.", ""), states)
        client.close()
    }

    @Test
    fun `LiveTranslateTranscriptAssembler streams deltas cleanly and keeps all segments settled`() {
        val assembler = LiveTranslateTranscriptAssembler(maxHistoryTurns = 3, autoSplitCharThreshold = 60)

        val s1 = assembler.appendDelta("Xin")!!
        assertEquals("Xin", s1.translatedText)
        assertTrue(s1.segments.all { it.isSettled })

        val s2 = assembler.appendDelta(" chào các bạn.")!!
        assertEquals("Xin chào các bạn.", s2.translatedText)

        assembler.commitTurn()
        val s3 = assembler.appendDelta("Chúng ta bắt đầu nhé!")!!
        assertEquals("Xin chào các bạn. Chúng ta bắt đầu nhé!", s3.translatedText)
        assertEquals(2, s3.segments.size)
        assertTrue(s3.segments.all { it.isSettled })

        // Long monologue auto-splits at sentence boundary
        assembler.appendDelta(" Đây là một câu rất dài để kiểm tra tự động tách câu khi nói liên tục.")
        val s4 = assembler.appendDelta(" Phần tiếp theo")!!
        assertTrue(s4.segments.size >= 2)
        assertTrue(s4.translatedText.contains("Phần tiếp theo"))
    }

    @Test
    fun `client flushes pre-roll on setupComplete, emits once per complete turn, sleeps on silence, and wakes on speech`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        var nowMs = 1_000L
        val sockets = mutableListOf<FakeSocket>()
        val emitted = mutableListOf<Pair<SubtitleState, String>>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { state, reason -> emitted.add(state to reason) },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            },
            clockMs = { nowMs },
            silenceSleepMs = 5_000L,
            subtitleSilenceClearMs = 8_000L
        )

        client.start()
        assertEquals(1, sockets.size)
        val firstSocket = sockets[0]
        assertEquals(1, firstSocket.sentMessages.size)
        assertTrue(firstSocket.sentMessages[0].contains("gemini-4-live-translate"))

        // Chunk arriving before setupComplete is buffered in pre-roll
        val speechChunk = ShortArray(160) { 1000 }
        client.onAudioChunk(speechChunk, speechChunk.size)
        assertEquals(1, firstSocket.sentMessages.size)

        // Setup completes -> pre-roll chunk is flushed & state becomes Active
        firstSocket.callbacks.onMessage("""{"setupComplete":{}}""")
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Active)
        assertEquals(2, firstSocket.sentMessages.size)
        assertTrue(firstSocket.sentMessages[1].contains("realtimeInput"))

        // Transcript with turnComplete=true emits exactly once (no duplicate emission)
        firstSocket.callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Chạy đi!"},"turnComplete":true}}"""
        )
        assertEquals(1, emitted.size)
        assertEquals("Chạy đi!", emitted[0].first.translatedText)
        assertEquals("LIVE_TRANSLATE_TURN", emitted[0].second)

        // Silence past silenceSleepMs -> sends audioStreamEnd, closes socket, enters Sleeping
        nowMs += 6_000L
        val silentChunk = ShortArray(160) { 0 }
        client.onAudioChunk(silentChunk, silentChunk.size)
        assertEquals(LiveTranslateConnectionState.Sleeping, client.connectionState.value)
        assertEquals(1000, firstSocket.closedCode)
        assertTrue(firstSocket.sentMessages.last().contains("audioStreamEnd"))

        // Speech returns -> wakes up and opens a fresh socket
        nowMs += 1_000L
        client.onAudioChunk(speechChunk, speechChunk.size)
        assertEquals(2, sockets.size)
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Connecting)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `client commits uncommitted turn across GoAway so next transcript does not glue words together`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()
        val emitted = mutableListOf<SubtitleState>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { state, _ -> emitted.add(state) },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            }
        )

        client.start()
        sockets[0].callbacks.onMessage("""{"setupComplete":{}}""")
        // Unfinished turn (no turnComplete)
        sockets[0].callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Được rồi"}}}"""
        )
        assertEquals("Được rồi", emitted.last().translatedText)

        // GoAway rollover before turnComplete
        sockets[0].callbacks.onMessage("""{"goAway":{"timeLeft":"45s"}}""")
        assertEquals(2, sockets.size)
        sockets[1].callbacks.onMessage("""{"setupComplete":{}}""")

        // New session sends next sentence without leading space -> must be separated cleanly
        sockets[1].callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Chúng ta đi thôi!"},"turnComplete":true}}"""
        )
        assertEquals("Được rồi Chúng ta đi thôi!", emitted.last().translatedText)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `client rolls over cleanly on GoAway and rotates API key on 429`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            }
        )

        client.start()
        assertEquals(1, sockets.size)
        sockets[0].callbacks.onMessage("""{"setupComplete":{}}""")

        // GoAway triggers seamless new socket rollover
        sockets[0].callbacks.onMessage("""{"goAway":{"timeLeft":"45s"}}""")
        assertEquals(2, sockets.size)
        assertEquals(1000, sockets[0].closedCode)
        sockets[1].callbacks.onMessage("""{"setupComplete":{}}""")
        val secondKey = sockets[1].apiKey

        // 429 on active key immediately rotates to the other key
        sockets[1].callbacks.onFailure(429, "RESOURCE_EXHAUSTED quota exceeded")
        assertEquals(3, sockets.size)
        assertTrue(sockets[2].apiKey != secondKey)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `auth error on sole key reports invalid key error and fresh session uses newly added key`() {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                geminiApiKey = "AIzaInvalidKey0001",
                geminiApiKeys = listOf("AIzaInvalidKey0001"),
                movieGenreCode = MovieGenre.CASUAL.code,
                movieMode = true
            )
        )
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            }
        )

        client.start()
        assertEquals(1, sockets.size)
        sockets[0].callbacks.onFailure(401, "UNAUTHENTICATED: API_KEY_INVALID")

        val state = client.connectionState.value
        assertTrue(state is LiveTranslateConnectionState.Error)
        val msg = (state as LiveTranslateConnectionState.Error).message
        assertTrue("Expected auth error message, got: $msg", msg.contains("không hợp lệ"))
        assertFalse("Should not report quota message for auth error", msg.contains("Hết hạn mức"))

        // Stopping, adding a new valid key, and starting again connects with the new key
        client.stop()
        SettingsRepository.update(persist = false) {
            it.copy(
                geminiApiKey = "AIzaFreshValid0002",
                geminiApiKeys = listOf("AIzaInvalidKey0001", "AIzaFreshValid0002")
            )
        }
        client.start()
        assertEquals(2, sockets.size)
        assertEquals("AIzaFreshValid0002", sockets[1].apiKey)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `invalid argument 1007 enters Error state without infinite reconnect`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            }
        )

        client.start()
        assertEquals(1, sockets.size)
        sockets[0].callbacks.onClosed(1007, "INVALID_ARGUMENT: bad setup")

        val state = client.connectionState.value
        assertTrue(state is LiveTranslateConnectionState.Error)
        assertTrue((state as LiveTranslateConnectionState.Error).message.contains("1007"))

        testScope.advanceTimeBy(30_000L)
        testScope.runCurrent()
        assertEquals(1, sockets.size)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `subtitleSilenceClearMs clears subtitle after silence and resets when new transcript arrives`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()
        val emitted = mutableListOf<Pair<SubtitleState, String>>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { state, reason -> emitted.add(state to reason) },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            },
            subtitleSilenceClearMs = 4_000L
        )

        client.start()
        sockets[0].callbacks.onMessage("""{"setupComplete":{}}""")
        sockets[0].callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Câu một."},"turnComplete":true}}"""
        )

        // Advance 3s (< 4s) and receive a second transcript -> timer must reset
        testScope.advanceTimeBy(3_000L)
        testScope.runCurrent()
        sockets[0].callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Câu hai."},"turnComplete":true}}"""
        )

        // Advance 2s (total 5s since first, 2s since second) -> must NOT clear yet
        testScope.advanceTimeBy(2_000L)
        testScope.runCurrent()
        assertEquals("Câu một. Câu hai.", emitted.last().first.translatedText)

        // Advance another 2.5s (4.5s since second) -> must clear now
        testScope.advanceTimeBy(2_500L)
        testScope.runCurrent()
        assertEquals("", emitted.last().first.translatedText)
        assertEquals("LIVE_TRANSLATE_SILENCE_CLEAR", emitted.last().second)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `async open lifecycle sends setup when onOpen arrives later and ignores late onOpen after stop`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                // Do NOT call callbacks.onOpen synchronously (mirrors real OkHttp async WebSocket)
                FakeSocket(key, callbacks).also { sockets.add(it) }
            }
        )

        client.start()
        assertEquals(1, sockets.size)
        assertEquals(0, sockets[0].sentMessages.size)
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Connecting)

        // Late onOpen arrives -> setup JSON sent
        sockets[0].callbacks.onOpen(sockets[0])
        assertEquals(1, sockets[0].sentMessages.size)
        assertTrue(sockets[0].sentMessages[0].contains("gemini-4-live-translate"))

        // Stop before a second socket opens -> late onOpen must be ignored
        client.stop()
        client.start()
        assertEquals(2, sockets.size)
        client.stop()
        assertEquals(1000, sockets[1].closedCode)
        sockets[1].callbacks.onOpen(sockets[1])
        assertEquals(0, sockets[1].sentMessages.size)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `all keys 429 cooldown auto-reconnects once cooldown expires`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        var nowMs = 1_000L
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            },
            clockMs = { nowMs }
        )

        client.start()
        assertEquals(1, sockets.size)
        sockets[0].callbacks.onFailure(429, "RESOURCE_EXHAUSTED")
        assertEquals(2, sockets.size)
        sockets[1].callbacks.onFailure(429, "RESOURCE_EXHAUSTED")

        val state = client.connectionState.value
        assertTrue(state is LiveTranslateConnectionState.Error)
        assertTrue((state as LiveTranslateConnectionState.Error).message.contains("Hết hạn mức"))

        // Advance past 120s cooldown -> auto reconnects
        nowMs += GeminiLiveTranslateClient.RATE_LIMIT_COOLDOWN_MS + 1_000L
        testScope.advanceTimeBy(GeminiLiveTranslateClient.RATE_LIMIT_COOLDOWN_MS + 1_000L)
        testScope.runCurrent()
        assertEquals(3, sockets.size)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `transient disconnect backs off and sleeps when silent then wakes on 2 soft-RMS chunks`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        var nowMs = 1_000L
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            },
            clockMs = { nowMs },
            silenceSleepMs = 5_000L
        )

        client.start()
        sockets[0].callbacks.onMessage("""{"setupComplete":{}}""")

        // Active speech disconnect -> Reconnecting with 1s backoff
        sockets[0].callbacks.onFailure(null, "Connection reset")
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Reconnecting)
        assertEquals(1, sockets.size)

        testScope.advanceTimeBy(1_000L)
        testScope.runCurrent()
        assertEquals(2, sockets.size)

        // Disconnect while silent past silenceSleepMs -> Sleeping instead of reconnecting
        nowMs += 6_000L
        sockets[1].callbacks.onFailure(null, "Connection reset")
        assertEquals(LiveTranslateConnectionState.Sleeping, client.connectionState.value)

        // Single soft-RMS chunk (~200, between 160 and 280) should NOT wake yet
        val softChunk = ShortArray(160) { 200 }
        client.onAudioChunk(softChunk, softChunk.size)
        assertEquals(LiveTranslateConnectionState.Sleeping, client.connectionState.value)
        assertEquals(2, sockets.size)

        // Second consecutive soft-RMS chunk wakes up the socket
        client.onAudioChunk(softChunk, softChunk.size)
        assertEquals(3, sockets.size)
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Connecting)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `404 model not found and pre-setup 1008 policy rejection enter terminal Error without reconnecting`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            }
        )

        client.start()
        sockets[0].callbacks.onFailure(404, "Model not found")
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Error)
        assertTrue((client.connectionState.value as LiveTranslateConnectionState.Error).message.contains("404"))
        testScope.advanceTimeBy(30_000L)
        testScope.runCurrent()
        assertEquals(1, sockets.size)

        // Restart and hit pre-setup 1008 rejection -> terminal Error, not idle-timeout reconnect
        client.stop()
        client.start()
        assertEquals(2, sockets.size)
        sockets[1].callbacks.onClosed(1008, "Operation is not implemented, or supported, or enabled.")
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Error)
        assertTrue((client.connectionState.value as LiveTranslateConnectionState.Error).message.contains("1008"))
        testScope.advanceTimeBy(30_000L)
        testScope.runCurrent()
        assertEquals(2, sockets.size)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `setup handshake timeout cancels stalled socket and triggers reconnect`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        var nowMs = 1_000L
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            },
            clockMs = { nowMs },
            setupTimeoutMs = 5_000L
        )

        client.start()
        assertEquals(1, sockets.size)
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Connecting)

        // Server never replies with setupComplete -> timeout fires at 5s, cancels socket and schedules backoff reconnect
        nowMs += 5_000L
        testScope.advanceTimeBy(5_000L)
        testScope.runCurrent()
        assertTrue(sockets[0].cancelled)
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Reconnecting)

        // After 1s backoff -> opens a fresh socket
        nowMs += 1_000L
        testScope.advanceTimeBy(1_000L)
        testScope.runCurrent()
        assertEquals(2, sockets.size)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `stop and restart clears transcriptAssembler so previous session text never bleeds into new session`() {
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        val sockets = mutableListOf<FakeSocket>()
        val emitted = mutableListOf<SubtitleState>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { state, _ -> emitted.add(state) },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            }
        )

        client.start()
        sockets[0].callbacks.onMessage("""{"setupComplete":{}}""")
        sockets[0].callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Câu từ phiên cũ."},"turnComplete":true}}"""
        )
        assertEquals("Câu từ phiên cũ.", emitted.last().translatedText)

        client.stop()
        client.start()
        sockets[1].callbacks.onMessage("""{"setupComplete":{}}""")
        sockets[1].callbacks.onMessage(
            """{"serverContent":{"outputTranscription":{"text":"Câu phiên mới."},"turnComplete":true}}"""
        )
        assertEquals("Câu phiên mới.", emitted.last().translatedText)
        assertFalse(emitted.last().translatedText.contains("phiên cũ"))

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `long Google error body past 200 chars still triggers RPD daily cooldown and API_KEY_INVALID detection`() {
        val padding = "x".repeat(300)
        val longRpdBody = """{"error":{"code":429,"message":"$padding","details":[{"violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel"}]}]}}"""
        assertTrue(GeminiQuotaChecker.isDailyRateLimitBody(longRpdBody))
        assertTrue(GeminiLiveTranslateClient.isRateLimitFailure(429, longRpdBody))

        val longInvalidKeyBody = """{"error":{"code":400,"message":"$padding","details":[{"reason":"API_KEY_INVALID"}]}}"""
        assertTrue(GeminiLiveTranslateClient.isAuthFailure(400, longInvalidKeyBody))
    }

    @Test
    fun `adding a new valid API key while previous keys are in cooldown wakes client on next audio chunk`() {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                geminiApiKey = "AIzaBlockedKey0001",
                geminiApiKeys = listOf("AIzaBlockedKey0001"),
                movieGenreCode = MovieGenre.CASUAL.code,
                movieMode = true
            )
        )
        val dispatcher = StandardTestDispatcher()
        val testScope = TestScope(dispatcher)
        var nowMs = 1_000L
        val sockets = mutableListOf<FakeSocket>()

        val client = GeminiLiveTranslateClient(
            scope = testScope,
            onSubtitleUpdate = { _, _ -> },
            socketFactory = { _, key, callbacks ->
                FakeSocket(key, callbacks).also {
                    sockets.add(it)
                    callbacks.onOpen(it)
                }
            },
            clockMs = { nowMs }
        )

        client.start()
        assertEquals(1, sockets.size)
        sockets[0].callbacks.onFailure(429, "RESOURCE_EXHAUSTED")
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Error)

        // Người dùng thêm key mới hợp lệ trong lúc key cũ đang cooldown 120s -> chunk âm thanh kế tiếp phải đánh thức ngay
        SettingsRepository.update(persist = false) {
            it.copy(
                geminiApiKey = "AIzaBrandNewKey002",
                geminiApiKeys = listOf("AIzaBlockedKey0001", "AIzaBrandNewKey002")
            )
        }
        nowMs += 500L
        val speechChunk = ShortArray(160) { 600 }
        client.onAudioChunk(speechChunk, speechChunk.size)

        assertEquals(2, sockets.size)
        assertEquals("AIzaBrandNewKey002", sockets[1].apiKey)
        assertTrue(client.connectionState.value is LiveTranslateConnectionState.Connecting)

        client.close()
        testScope.runCurrent()
    }

    @Test
    fun `LiveTranslateTranscriptAssembler hard-caps unpunctuated monologue at whitespace boundary`() {
        val assembler = LiveTranslateTranscriptAssembler(
            maxHistoryTurns = 4,
            autoSplitCharThreshold = 40,
            hardSplitCharThreshold = 60
        )
        val longUnpunctuated = "chúng ta cần nhanh chóng di chuyển ra khỏi khu vực này ngay lập tức trước khi trời tối hẳn"
        val state = assembler.appendDelta(longUnpunctuated)!!
        assertTrue("Phải tự cắt thành ít nhất 2 segment dù không có dấu câu", state.segments.size >= 2)
        assertEquals(longUnpunctuated, state.translatedText)
    }
}
