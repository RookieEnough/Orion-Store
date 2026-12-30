package com.orion.store

import com.orion.store.data.Settings
import com.orion.store.data.json
import com.orion.store.platform.AiProvider
import com.orion.store.platform.OrionAi
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class AiProviderTest {
    @Test fun geminiIsDefaultAndRemovedProvidersFallBackSafely() {
        assertEquals("gemini", Settings().aiProvider)
        assertEquals(AiProvider.GEMINI, AiProvider.entries.first())
        val ids = AiProvider.entries.map { it.id }
        assertFalse("aimlapi" in ids)
        assertFalse("worldrouter" in ids)
        // Existing saved setups referencing removed providers fall back cleanly to Gemini.
        assertEquals(AiProvider.GEMINI, OrionAi.provider("aimlapi"))
        assertEquals(AiProvider.GEMINI, OrionAi.provider("worldrouter"))
        val saved = json.encodeToString(Settings.serializer(), Settings(aiProvider = "openai", aiKeys = mapOf("openai" to "k")))
        assertTrue("\"aiProvider\":\"openai\"" in saved)
        assertEquals("openai", json.decodeFromString(Settings.serializer(), saved).aiProvider)
    }

    @Test fun chatModelsFiltersNonChatEndpoints() {
        val plain = json.parseToJsonElement("""{"data":[{"id":"llama-3.3-70b-versatile"},{"id":"whisper-large-v3"},{"id":"text-embedding-3-small"},{"id":"dall-e-3"}]}""").jsonObject
        assertEquals(listOf("llama-3.3-70b-versatile"), OrionAi.chatModels(plain))
    }
}
