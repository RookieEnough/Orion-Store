package com.orion.store

import com.orion.store.platform.AiProvider
import com.orion.store.platform.OrionAi
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class WorldRouterProviderTest {
    @Test fun worldrouterEntry() {
        val p = OrionAi.provider("worldrouter")
        assertEquals(AiProvider.WORLDROUTER, p)
        assertEquals("WorldRouter", p.label)
        assertEquals("claude-sonnet-4-6:value-lite", p.model)
        assertEquals("https://router.worldclaw.ai", p.keyUrl)
        // The server address field only applies to Custom: the key can't be pointed at another host
        assertEquals("https://inference-api.worldrouter.ai/v1", OrionAi.root(p, "https://evil.example/v1"))
        // New installs keep their current default, and nobody who saved another provider is moved
        assertNotEquals("worldrouter", com.orion.store.data.Settings().aiProvider)
        listOf("aimlapi", "gemini", "openai", "claude", "openrouter", "groq", "deepseek", "mistral", "custom", "local").forEach { assertNotEquals(AiProvider.WORLDROUTER, OrionAi.provider(it)) }
    }

    @Test fun worldrouterHeaders() {
        val r = OrionAi.authed(AiProvider.WORLDROUTER, "k-123", Request.Builder().url("${OrionAi.root(AiProvider.WORLDROUTER, "")}/models")).build()
        assertEquals("inference-api.worldrouter.ai", r.url.host)
        assertEquals("https", r.url.scheme)
        assertEquals("Bearer k-123", r.header("Authorization"))
        // OpenRouter's attribution headers stay OpenRouter's
        assertNull(r.header("HTTP-Referer")); assertNull(r.header("X-Title"))
    }
}
