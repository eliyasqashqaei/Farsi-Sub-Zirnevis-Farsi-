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

        val tempDir = createTempDirectory("onnx_model_test").toFile()
        try {
            assertFalse(com.example.speech.MoonshineSpeechProcessor.isValidModelDir(tempDir))
            assertFalse(com.example.translation.NllbOnnxTranslator.isValidModelDir(tempDir))

            val payload = ByteArray(2048) { 0x01 }
            File(tempDir, "tokenizer.json").writeBytes(payload)
            File(tempDir, "encoder.onnx").writeBytes(payload)
            File(tempDir, "decoder.onnx").writeBytes(payload)

            assertTrue(com.example.speech.MoonshineSpeechProcessor.isValidModelDir(tempDir))
            assertTrue(com.example.translation.NllbOnnxTranslator.isValidModelDir(tempDir))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
