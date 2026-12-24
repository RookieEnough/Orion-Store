package com.orion.store

import com.orion.store.platform.AiProvider
import com.orion.store.platform.OrionAi
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class MartLlmProviderTest {
    @Test fun martllmEntry() {
        val p = OrionAi.provider("martllm")
        assertEquals(AiProvider.MARTLLM, p)
        assertEquals("MartLLM", p.label)
        assertEquals("deepseek/deepseek-v4-flash", p.model)
        assertEquals("https://martllm.com/signup?ref=agent:orion-store&next=/dashboard/keys", p.keyUrl)
        // The server address field only applies to Custom: the key can't be pointed at another host
        assertEquals("https://api.martllm.com/v1", OrionAi.root(p, "https://evil.example/v1"))
        // New installs keep their current default, and nobody who saved another provider is moved
        assertNotEquals("martllm", com.orion.store.data.Settings().aiProvider)
        listOf("aimlapi", "gemini", "openai", "claude", "openrouter", "worldrouter", "groq", "deepseek", "mistral", "custom", "local").forEach { assertNotEquals(AiProvider.MARTLLM, OrionAi.provider(it)) }
    }

    @Test fun martllmHeaders() {
        val r = OrionAi.authed(AiProvider.MARTLLM, "k-123", Request.Builder().url("${OrionAi.root(AiProvider.MARTLLM, "")}/models")).build()
        assertEquals("api.martllm.com", r.url.host)
        assertEquals("https", r.url.scheme)
        assertEquals("Bearer k-123", r.header("Authorization"))
        // OpenRouter's attribution headers stay OpenRouter's
        assertNull(r.header("HTTP-Referer")); assertNull(r.header("X-Title"))
    }
}
