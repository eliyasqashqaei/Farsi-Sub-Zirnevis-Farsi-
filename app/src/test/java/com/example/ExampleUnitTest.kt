package com.example

import com.example.audio.WavEncoder
import com.example.data.ModelManager
import com.example.model.CaptureMode
import com.example.model.PipelineStatus
import com.example.model.SpeechConfig
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import com.example.service.ServiceStateBus
import com.example.speech.EnglishNormalizer
import com.example.speech.SentenceSegmenter
import com.example.speech.TextDeduplicator
import com.example.translation.PersianPostProcessor
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {

    @Test
    fun defaultConfigIsOfflineAndSentenceBased() {
        val translation = TranslationConfig()
        assertEquals(TranslationMode.OFFLINE_MLKIT, translation.mode)
        assertFalse(translation.mode.sendsDataOnline)
        assertTrue(TranslationMode.ONLINE_FREE_WEB.sendsDataOnline)
        assertTrue(TranslationMode.ONLINE_GEMINI.sendsDataOnline)

        val speech = SpeechConfig()
        assertFalse(speech.partialResultsEnabled)
        assertTrue(speech.sentenceModeEnabled)
    }

    @Test
    fun englishNormalizer_restoresContractionsCapitalizationAndQuestionMark() {
        val statement = EnglishNormalizer.normalizeSentence("im gonna show you how i dont miss")
        assertEquals("I'm going to show you how I don't miss.", statement)

        val question = EnglishNormalizer.normalizeSentence("uh how are you doing today")
        assertEquals("How are you doing today?", question)
        assertTrue(EnglishNormalizer.isQuestion(question))
    }

    @Test
    fun sentenceSegmenter_splitsLongMonologueAndFlushesOnSilence() {
        val segmenter = SentenceSegmenter(
            minWordsToEmitOnClause = 5,
            maxWordsPerSentence = 10,
            silenceFlushMs = 750L
        )

        val first = segmenter.addUtterance("hello everyone welcome back to the channel", nowMs = 1000L)
        assertTrue(first.isEmpty())

        val second = segmenter.addUtterance("and today we are building something really awesome together", nowMs = 1300L)
        assertEquals(1, second.size)
        assertEquals("Hello everyone welcome back to the channel.", second.first())

        assertNull(segmenter.onAudioTick(isSilent = true, nowMs = 1600L))
        val flushed = segmenter.onAudioTick(isSilent = true, nowMs = 2100L)
        assertEquals("And today we are building something really awesome together.", flushed)
    }

    @Test
    fun persianPostProcessor_normalizesArabicLettersAndQuestionMark() {
        val cleaned = PersianPostProcessor.clean("«سلام علي كتاب كجا است ?»", isEnglishQuestion = true)
        assertEquals("سلام علی کتاب کجا است؟", cleaned)
    }

    @Test
    fun voskModelStructureValidationRequiresAmFinalMdlConfAndGraph() {
        val tempRoot = createTempDirectory("vosk_test").toFile()
        try {
            assertFalse(ModelManager.isValidVoskModelStructure(tempRoot))

            File(tempRoot, "conf").mkdirs()
            File(tempRoot, "graph").mkdirs()
            File(tempRoot, "am").mkdirs()
            assertFalse(ModelManager.isValidVoskModelStructure(tempRoot))

            File(tempRoot, "am/final.mdl").writeText("model-data")
            assertTrue(ModelManager.isValidVoskModelStructure(tempRoot))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun textDeduplicator_filtersRepeatedPartialsAndWords() {
        val dedup = TextDeduplicator()

        val firstPartial = dedup.shouldEmitPartial("hello   world", antiRepeatEnabled = true)
        assertEquals("hello world", firstPartial)

        assertNull(dedup.shouldEmitPartial("hello world", antiRepeatEnabled = true))

        val finalClean = dedup.shouldEmitFinal("hello hello world world", antiRepeatEnabled = true)
        assertEquals("hello world", finalClean)

        assertNull(dedup.shouldEmitFinal("hello world", antiRepeatEnabled = true))
    }

    @Test
    fun wavEncoder_writesValidRiffWaveHeader() {
        val pcm = ByteArray(3200) { 0x12 }
        val wav = WavEncoder.encodePcm16ToWav(pcm, sampleRate = 16000, channels = 1)

        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val sampleRate = ByteBuffer.wrap(wav, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val dataSize = ByteBuffer.wrap(wav, 40, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(16000, sampleRate)
        assertEquals(3200, dataSize)
    }

    @Test
    fun serviceStateBus_updatesAndClearsHistory() {
        ServiceStateBus.clearHistory()
        ServiceStateBus.setRunning(
            running = true,
            mode = CaptureMode.MICROPHONE,
            status = PipelineStatus.CAPTURING_AUDIO,
            detail = "در حال دریافت صدا"
        )
        assertTrue(ServiceStateBus.state.value.isRunning)

        ServiceStateBus.pushSubtitle(
            englishText = "Good morning",
            persianText = "صبح بخیر",
            isPartial = false,
            engineLabel = "Test",
            latencyMs = 45L
        )
        val state = ServiceStateBus.state.value
        assertEquals("صبح بخیر", state.currentPersian)
        assertEquals(1, state.recentEntries.size)
        assertNotNull(state.recentEntries.firstOrNull())

        ServiceStateBus.clearHistory()
        assertEquals(0, ServiceStateBus.state.value.recentEntries.size)
        ServiceStateBus.setRunning(false, null, PipelineStatus.READY, "آماده به کار")
    }

    @Test
    fun offlineNeuralTranslationAndSpeechModesAreConfigured() {
        assertFalse(TranslationMode.OFFLINE_NLLB_ONNX.sendsDataOnline)
        assertTrue(com.example.model.SpeechEngineType.MOONSHINE_ONNX.supportsInternalAudio)

        val tempMoonshineDir = createTempDirectory("moonshine_v1_test").toFile()
        val tempNllbDir = createTempDirectory("nllb_onnx_test").toFile()
        try {
            assertFalse(com.example.speech.MoonshineSpeechProcessor.isValidModelDir(tempMoonshineDir))
            assertFalse(com.example.translation.NllbOnnxTranslator.isValidModelDir(tempNllbDir))

            val payload = ByteArray(2048) { 0x01 }
            File(tempMoonshineDir, "tokens.txt").writeBytes(payload)
            File(tempMoonshineDir, "preprocess.onnx").writeBytes(payload)
            File(tempMoonshineDir, "encode.onnx").writeBytes(payload)
            File(tempMoonshineDir, "uncached_decode.onnx").writeBytes(payload)
            File(tempMoonshineDir, "cached_decode.onnx").writeBytes(payload)
            assertTrue(com.example.speech.MoonshineSpeechProcessor.isValidModelDir(tempMoonshineDir))

            File(tempNllbDir, "tokenizer.json").writeBytes(payload)
            File(tempNllbDir, "encoder.onnx").writeBytes(payload)
            File(tempNllbDir, "decoder.onnx").writeBytes(payload)
            assertTrue(com.example.translation.NllbOnnxTranslator.isValidModelDir(tempNllbDir))
        } finally {
            tempMoonshineDir.deleteRecursively()
            tempNllbDir.deleteRecursively()
        }
    }

    @Test
    fun moonshineTokensDecoder_decodesBase64AndPlainTokens() {
        // Base64: "<unk>" = PHVuaz4=, "<s>" = PHM+, "</s>" = PC9zPg==, "▁hello" = 4paBaGVsbG8=, "▁world!" = 4paBd29ybGQh
        val base64Content = """
            PHVuaz4= 0
            PHM+ 1
            PC9zPg== 2
            4paBaGVsbG8= 10
            4paBd29ybGQh 11
        """.trimIndent()
        val base64Decoder = com.example.speech.MoonshineTokensDecoder.fromText(base64Content)
        assertEquals(1L, base64Decoder.bosTokenId)
        assertEquals(2L, base64Decoder.eosTokenId)
        assertEquals("hello world!", base64Decoder.decode(listOf(1L, 10L, 11L, 2L)))

        val plainContent = """
            <unk> 0
            <s> 1
            </s> 2
            ▁good 5
            ▁morning 6
        """.trimIndent()
        val plainDecoder = com.example.speech.MoonshineTokensDecoder.fromText(plainContent)
        assertEquals("good morning", plainDecoder.decode(listOf(5L, 6L)))
    }

    @Test
    fun audioPcmResampler_downsamples48kStereoAnd44kStereoTo16kMono() {
        // Build 6 stereo frames @ 48kHz (constant sample 12000 on L and 8000 on R -> mono average 10000)
        val frames48k = 6
        val stereo48k = ByteArray(frames48k * 4)
        for (f in 0 until frames48k) {
            val base = f * 4
            stereo48k[base] = (12000 and 0xFF).toByte()
            stereo48k[base + 1] = ((12000 shr 8) and 0xFF).toByte()
            stereo48k[base + 2] = (8000 and 0xFF).toByte()
            stereo48k[base + 3] = ((8000 shr 8) and 0xFF).toByte()
        }
        val out16kFrom48k = com.example.audio.AudioPcmResampler.resampleTo16kMono(
            pcmBytes = stereo48k,
            bytesRead = stereo48k.size,
            sourceSampleRate = 48_000,
            channelCount = 2
        )
        // 6 frames / 3 = 2 mono frames * 2 bytes = 4 bytes
        assertEquals(4, out16kFrom48k.size)
        val sample0 = (((out16kFrom48k[1].toInt()) shl 8) or (out16kFrom48k[0].toInt() and 0xFF)).toShort().toInt()
        assertEquals(10000, sample0)

        // Check 44.1kHz stereo -> ~16kHz mono count
        val frames44k = 441
        val stereo44k = ByteArray(frames44k * 4)
        val out16kFrom44k = com.example.audio.AudioPcmResampler.resampleTo16kMono(
            pcmBytes = stereo44k,
            bytesRead = stereo44k.size,
            sourceSampleRate = 44_100,
            channelCount = 2
        )
        assertEquals(160 * 2, out16kFrom44k.size)
    }

    @Test
    fun geminiRestClient_ranksCurrentFlashModelsAndFiltersDeprecatedOnes() {
        val raw = listOf(
            "models/gemini-2.5-flash",
            "models/gemini-2.0-flash",
            "models/gemini-1.5-pro",
            "models/gemini-3.5-flash-lite",
            "models/gemini-3.8-flash",
            "models/gemini-4-hydrogen",
            "models/gemini-3.1-flash-tts-preview",
            "models/gemini-nano-banana-2.1-image"
        )
        val ranked = com.example.translation.GeminiRestClient.rankFlashModelIds(raw)
        assertEquals("gemini-3.5-flash-lite", ranked.first())
        assertTrue(ranked.contains("gemini-3.8-flash"))
        assertTrue(ranked.contains("gemini-4-hydrogen"))
        assertFalse(ranked.contains("gemini-2.5-flash"))
        assertFalse(ranked.contains("gemini-2.0-flash"))
        assertFalse(ranked.contains("gemini-1.5-pro"))
        assertFalse(ranked.contains("gemini-3.1-flash-tts-preview"))
    }

    @Test
    fun subtitleLatencyGuards_skipStaleQueuedFinalsAndFlushFast() {
        assertFalse(com.example.service.SubtitleForegroundService.shouldSkipStaleFinal(5L, 5L))
        assertFalse(com.example.service.SubtitleForegroundService.shouldSkipStaleFinal(5L, 6L))
        assertTrue(com.example.service.SubtitleForegroundService.shouldSkipStaleFinal(5L, 7L))

        val segmenter = SentenceSegmenter()
        segmenter.addUtterance("hello there", nowMs = 1000L)
        assertNull(segmenter.onAudioTick(isSilent = true, nowMs = 1300L))
        assertEquals("Hello there.", segmenter.onAudioTick(isSilent = true, nowMs = 1480L))
    }

    @Test
    fun freeTranslationMirrors_rotatesOn429CooldownAndParsesAllProviders() {
        com.example.translation.FreeTranslationMirrors.clearCooldowns()
        val now = 1_000_000L
        val initialOrder = com.example.translation.FreeTranslationMirrors.orderedMirrors(now)
        assertEquals(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_GTX,
            initialOrder.first()
        )

        com.example.translation.FreeTranslationMirrors.markRateLimited(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_GTX.id,
            now
        )
        val rotated = com.example.translation.FreeTranslationMirrors.orderedMirrors(now + 1000L)
        assertEquals(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_CLIENTS5,
            rotated.first()
        )
        assertEquals(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_GTX,
            rotated.last()
        )

        val gtxParsed = com.example.translation.FreeTranslationMirrors.parseResponse(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_GTX,
            """[[["سلام ","Hello ",null,null,1],["دنیا","world",null,null,1]],null,"en"]"""
        )
        assertEquals("سلام دنیا", gtxParsed)

        val lingvaParsed = com.example.translation.FreeTranslationMirrors.parseResponse(
            com.example.translation.FreeTranslationMirrors.MirrorKind.LINGVA_ML,
            """{"translation":"صبح بخیر"}"""
        )
        assertEquals("صبح بخیر", lingvaParsed)

        val myMemoryParsed = com.example.translation.FreeTranslationMirrors.parseResponse(
            com.example.translation.FreeTranslationMirrors.MirrorKind.MYMEMORY,
            """{"responseData":{"translatedText":"شب بخیر"},"responseStatus":200}"""
        )
        assertEquals("شب بخیر", myMemoryParsed)
        com.example.translation.FreeTranslationMirrors.clearCooldowns()
    }

    @Test
    fun serviceStateBus_formatsCornerModeBadgesAccurately() {
        assertEquals(
            "آنلاین • Gemini (با کلید)",
            ServiceStateBus.formatModeBadge(
                speechEngine = com.example.model.SpeechEngineType.GEMINI_AUDIO_ONLINE,
                translationMode = TranslationMode.ONLINE_GEMINI,
                hasGeminiKey = true
            )
        )
        assertEquals(
            "آنلاین • Gemini (بی‌کلید)",
            ServiceStateBus.formatModeBadge(
                speechEngine = com.example.model.SpeechEngineType.GEMINI_AUDIO_ONLINE,
                translationMode = TranslationMode.ONLINE_GEMINI,
                hasGeminiKey = false
            )
        )
        assertEquals(
            "آفلاین • Vosk+MLKit",
            ServiceStateBus.formatModeBadge(
                speechEngine = com.example.model.SpeechEngineType.VOSK_OFFLINE,
                translationMode = TranslationMode.OFFLINE_MLKIT,
                hasGeminiKey = false
            )
        )
    }

    @Test
    fun videoAudioSubtitleProcessor_groupsWordsAndFormatsPersianOnlySrt() {
        val words = listOf(
            com.example.video.WordTiming("hello", 400L, 800L),
            com.example.video.WordTiming("everyone", 850L, 1300L),
            com.example.video.WordTiming("welcome", 2200L, 2600L),
            com.example.video.WordTiming("back", 2650L, 3050L)
        )
        val rawCues = com.example.video.VideoAudioSubtitleProcessor.groupVoskWordsToCues(words)
        assertEquals(2, rawCues.size)
        assertEquals(400L, rawCues[0].startMs)
        assertEquals(2200L, rawCues[1].startMs)

        val finalized = com.example.video.VideoAudioSubtitleProcessor.finalizeCueTimings(
            cues = listOf(
                com.example.video.VideoSubtitleCue(1, 400L, 2500L, "سلام به همه"),
                com.example.video.VideoSubtitleCue(2, 2200L, 3600L, "خوش برگشتید")
            ),
            videoDurationMs = 5000L
        )
        assertEquals(2, finalized.size)
        assertTrue(finalized[0].endMs < finalized[1].startMs)

        val srt = com.example.video.VideoAudioSubtitleProcessor.buildPersianSrt(finalized)
        assertTrue(srt.contains("00:00:00,400 --> "))
        assertTrue(srt.contains("سلام به همه"))
        assertFalse(srt.contains("hello"))
    }
}
