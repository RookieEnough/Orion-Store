package com.orion.store

import com.orion.store.platform.AiProvider
import com.orion.store.platform.OrionAi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class AigrowProviderTest {
    @Test fun aigrowEntry() {
        val p = OrionAi.provider("aigrow")
        assertEquals(AiProvider.AIGROW, p)
        assertEquals("AIGROW", p.label)
        assertEquals("claude-haiku-5.5", p.model)
        assertEquals("https://aigrow.gg/dashboard/api", p.keyUrl)
        // The server address field only applies to Custom: the key can't be pointed at another host
        assertEquals("https://aigrow.gg/v1", OrionAi.root(p, "https://evil.example/v1"))
        // New installs keep their current default, and nobody who saved another provider is moved
        assertNotEquals("aigrow", com.orion.store.data.Settings().aiProvider)
        AiProvider.entries.filter { it != AiProvider.AIGROW }.forEach { assertEquals(it, OrionAi.provider(it.id)) }
    }

    @Test fun aigrowHeaders() {
        val r = OrionAi.authed(AiProvider.AIGROW, "k-123", Request.Builder().url("${OrionAi.root(AiProvider.AIGROW, "")}/models")).build()
        assertEquals("aigrow.gg", r.url.host)
        assertEquals("https", r.url.scheme)
        assertEquals("Bearer k-123", r.header("Authorization"))
        // OpenRouter's attribution headers stay OpenRouter's
        assertNull(r.header("HTTP-Referer")); assertNull(r.header("X-Title"))
    }

    @Test fun aigrowPickerListsChatModelsOnly() {
        val list = Json.parseToJsonElement("""{"object":"list","data":[{"id":"claude-haiku-5.5"},{"id":"gemini-3.8-flash"},{"id":"gpt-image-2.6-flare"}]}""").jsonObject
        assertEquals(listOf("claude-haiku-5.5", "gemini-3.8-flash"), OrionAi.chatModels(AiProvider.AIGROW, list))
    }
}
