package dev.locus.core.datastore

import androidx.datastore.core.DataStoreFactory
import dev.locus.core.model.AppSettings
import dev.locus.core.model.PickerChange
import dev.locus.core.model.PickerChoice
import dev.locus.core.model.PickerModels
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** "Your models" (docs/design/model-picker.md) on a real settings file, as the previous release wrote it. */
class PickerModelsStoreTest {
    private val router = """{"id":"r","name":"OpenRouter","format":"OPENAI_CHAT","baseUrl":"https://openrouter.ai/api/v1","model":"openai/gpt-5"}"""

    private fun legacyFile() = Files.createTempDirectory("settings").toFile().resolve("settings.json").apply {
        writeText("""{"providers":[$router],"defaultProviderId":"r","favoriteModels":[{"providerId":"r","model":"google/gemini-3-pro"}],"policySeal":"","endpointSeal":"e1:abc"}""")
    }

    @Test
    fun `settings without the field read as no choices, and a stored choice is written beside the old fields`() = runTest {
        val file = legacyFile()
        val before = file.readText()
        val store = DataStoreFactory.create(
            serializer = JsonSerializer(AppSettings.serializer(), AppSettings()),
            scope = backgroundScope,
            produceFile = { file },
        )
        val read = store.data.first()
        assertEquals(emptyMap(), read.pickerModels)
        // Reading alone writes nothing: the old file is untouched until something changes.
        assertEquals(before, file.readText())
        // Long list, nothing stored: the sheet shows the models in use.
        val listed = (1..600).map { "vendor/m$it" }
        assertEquals(listOf("openai/gpt-5", "google/gemini-3-pro"), PickerModels.view(read, read.providers.single(), listed).chosen)

        store.updateData { PickerModels.apply(it, "r", listed, PickerChange.Add("vendor/m42")) }
        val stored = PickerChoice(chosen = listOf("openai/gpt-5", "google/gemini-3-pro", "vendor/m42"))
        assertEquals(stored, store.data.first().pickerModels["r"])
        assertTrue("\"pickerModels\"" in file.readText())
        // The seals are left as they were: neither covers the choice.
        assertEquals("e1:abc", store.data.first().endpointSeal)
    }
}
