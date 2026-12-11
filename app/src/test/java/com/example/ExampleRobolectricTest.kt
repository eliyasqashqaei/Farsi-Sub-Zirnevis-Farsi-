package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun appNameMatchesFarsiSub() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("FarsiSub", context.getString(R.string.app_name))
    }

    @Test
    fun deviceCapabilitiesArePopulated() {
        val app = ApplicationProvider.getApplicationContext<FarsiSubApp>()
        val caps = app.modelManager.getDeviceCapabilities()
        assertTrue(caps.apiLevel > 0)
        assertTrue(caps.freeStorageMb >= 0)
    }

    @Test
    fun mainActivityDisplaysModeCardsAndStartButton() {
        composeRule.waitForIdle()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("mode_internal_card"))
        composeRule.onNodeWithTag("mode_internal_card").assertIsDisplayed()
        composeRule.onNodeWithTag("mode_mic_card").assertIsDisplayed()
        composeRule.onNode(hasScrollAction()).performScrollToNode(hasTestTag("primary_toggle_button"))
        composeRule.onNodeWithTag("primary_toggle_button").assertIsDisplayed()
    }

    @Test
    fun catalogIncludesMoonshineVoskLargeAndGigaSpeech() {
        val app = ApplicationProvider.getApplicationContext<FarsiSubApp>()
        val catalog = app.modelManager.getCatalog()
        val ids = catalog.map { it.id }.toSet()
        assertTrue("moonshine-tiny-en" in ids)
        assertTrue("moonshine-base-en" in ids)
        assertTrue("vosk-model-small-en-us-0.15" in ids)
        assertTrue("vosk-model-en-us-0.22-lgraph" in ids)
        assertTrue("vosk-model-en-us-0.22" in ids)
        assertTrue("vosk-model-en-us-0.42-gigaspeech" in ids)

        assertTrue(catalog.all { it.directLinks.isNotEmpty() })
        assertEquals(3, com.example.data.ModelManager.NLLB_DIRECT_LINKS.size)

        val importDir = app.modelManager.getModelImportDir("vosk-model-small-en-us-0.15")
        assertTrue(importDir.exists() && importDir.isDirectory)
        assertTrue(
            app.modelManager.getImportFolderDisplayPath("vosk-model-small-en-us-0.15")
                .contains("import_models/vosk-model-small-en-us-0.15")
        )
    }

    @Test
    fun huggingFaceTokenizersEncodeAndDecodeSyntheticJson() {
        val tempDir = kotlin.io.path.createTempDirectory("tok_test").toFile()
        try {
            val unigramFile = java.io.File(tempDir, "nllb_tokenizer.json")
            unigramFile.writeText(
                """
                {
                  "added_tokens": [
                    {"id": 2, "content": "</s>", "special": true},
                    {"id": 10, "content": "eng_Latn", "special": true},
                    {"id": 11, "content": "pes_Arab", "special": true}
                  ],
                  "model": {
                    "type": "Unigram",
                    "unk_id": 3,
                    "vocab": [
                      ["<s>", 0.0],
                      ["<pad>", 0.0],
                      ["</s>", 0.0],
                      ["<unk>", 0.0],
                      ["▁hello", -1.2],
                      ["▁world", -1.5],
                      ["▁سلام", -1.1],
                      ["▁دنیا", -1.3],
                      ["h", -5.0],
                      ["e", -5.0],
                      ["l", -5.0],
                      ["o", -5.0],
                      ["w", -5.0],
                      ["r", -5.0],
                      ["d", -5.0]
                    ]
                  }
                }
                """.trimIndent()
            )
            val nllbTok = com.example.onnx.HuggingFaceUnigramTokenizer.fromFile(unigramFile)
            assertEquals(11, nllbTok.tokenId("pes_Arab"))
            val encoded = nllbTok.encode("hello world", srcLangToken = "eng_Latn", eosToken = "</s>")
            assertEquals(listOf(10L, 4L, 5L, 2L), encoded.toList())
            val decoded = nllbTok.decode(listOf(11L, 6L, 7L, 2L))
            assertEquals("سلام دنیا", decoded)

            val bpeFile = java.io.File(tempDir, "moonshine_tokenizer.json")
            bpeFile.writeText(
                """
                {
                  "added_tokens": [
                    {"id": 1, "content": "<s>", "special": true},
                    {"id": 2, "content": "</s>", "special": true}
                  ],
                  "decoder": {"type": "ByteLevel"},
                  "model": {
                    "vocab": {
                      "Hello": 10,
                      "Ġworld": 11,
                      "!": 12
                    }
                  }
                }
                """.trimIndent()
            )
            val bpe = com.example.onnx.HuggingFaceBpeDecoder.fromFile(bpeFile)
            assertEquals("Hello world!", bpe.decode(listOf(1L, 10L, 11L, 12L, 2L)))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun freeTranslationMirrors_parsesAllProvidersJson() {
        val gtxParsed = com.example.translation.FreeTranslationMirrors.parseResponse(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_GTX,
            """[[["سلام ","Hello ",null,null,1],["دنیا","world",null,null,1]],null,"en"]"""
        )
        assertEquals("سلام دنیا", gtxParsed)

        val clients5ObjParsed = com.example.translation.FreeTranslationMirrors.parseResponse(
            com.example.translation.FreeTranslationMirrors.MirrorKind.GOOGLE_CLIENTS5,
            """{"sentences":[{"trans":"سلام "},{"trans":"دوست من"}]}"""
        )
        assertEquals("سلام دوست من", clients5ObjParsed)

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
    }
}
