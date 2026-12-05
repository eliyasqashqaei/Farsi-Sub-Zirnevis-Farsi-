package com.example

import com.example.audio.WavEncoder
import com.example.data.ModelManager
import com.example.model.CaptureMode
import com.example.model.PipelineStatus
import com.example.model.TranslationConfig
import com.example.model.TranslationMode
import com.example.service.ServiceStateBus
import com.example.speech.TextDeduplicator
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
    fun defaultTranslationConfigIsOfflineFirst() {
        val config = TranslationConfig()
        assertEquals(TranslationMode.OFFLINE_MLKIT, config.mode)
        assertFalse(config.mode.sendsDataOnline)
        assertTrue(TranslationMode.ONLINE_GEMINI.sendsDataOnline)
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
}
