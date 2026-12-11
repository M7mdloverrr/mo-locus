package dev.locus.core.ondevice

import dev.locus.core.llm.ChatRequest
import dev.locus.core.model.ToolSpec
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import kotlin.test.assertEquals

class OnDeviceTextTest {
    private fun tool(name: String) = ToolSpec(name, name, JsonObject(emptyMap()))

    @Test
    fun `declares image and delivery tools once even if deferred`() {
        val request = ChatRequest("", emptyList(), listOf(tool("list_files"), tool("send_file")), deferredTools = listOf(tool("generate_image"), tool("send_file")))
        assertEquals(listOf("list_files", "send_file", "generate_image"), OnDeviceText.tools(request).map { it.name })
    }

    @Test
    fun `does not declare unavailable tools`() {
        assertEquals(emptyList(), OnDeviceText.tools(ChatRequest("", emptyList(), emptyList())))
    }
}
