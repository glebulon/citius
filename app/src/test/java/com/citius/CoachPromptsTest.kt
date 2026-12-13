package com.citius

import org.junit.Assert.*
import org.junit.Test

/**
 * Golden prompt tests: the exact size envelope and the safety rules every
 * prompt version must keep. Any deliberate prompt edit updates these.
 */
class CoachPromptsTest {

    @Test fun `report prompt fits the token budget`() {
        val prompt = CoachPrompts.reportSystem(4)
        // Plan section 11: instructions around 350 tokens; never over 500.
        val tokens = CoachPack.estimateTokens(prompt)
        assertTrue("report prompt is $tokens tokens, expected under 500", tokens < 500)
    }

    @Test fun `report prompt keeps every safety rule`() {
        val prompt = CoachPrompts.reportSystem(4).lowercase().replace(Regex("\\s+"), " ")
        // The small model must never invent measured numbers.
        assertTrue(prompt.contains("never write measured numbers"))
        // Placeholder syntax is the only sanctioned way to cite values.
        assertTrue(prompt.contains("{f3}"))
        // No brake-pressure or steering claims: braking is GPS-derived.
        assertTrue(prompt.contains("never mention brake pressure or steering angle"))
        // Setup advice is one change at a time, framed as an experiment.
        assertTrue(prompt.contains("exactly that one change"))
        // JSON-only replies keep parsing deterministic.
        assertTrue(prompt.contains("json only"))
        // Low-confidence language rule.
        assertTrue(prompt.contains("conf"))
    }

    @Test fun `report prompt embeds the card limit`() {
        assertTrue(CoachPrompts.reportSystem(4).contains("up to 4"))
        assertTrue(CoachPrompts.reportSystem(3).contains("up to 3"))
    }

    @Test fun `chat prompt keeps its rules`() {
        // Collapse line wraps so wrapped phrases still match.
        val prompt = CoachPrompts.chatSystem.lowercase().replace(Regex("\\s+"), " ")
        assertTrue(prompt.contains("80 words"))
        assertTrue(prompt.contains("never write measured numbers"))
        assertTrue(prompt.contains("i can't tell that from this session's data"))
        assertTrue(prompt.contains("brake pressure"))
    }

    @Test fun `qwen user prompt disables thinking`() {
        assertTrue(CoachPrompts.reportUser("{}", qwen = true).endsWith("/no_think"))
        assertFalse(CoachPrompts.reportUser("{}", qwen = false).contains("/no_think"))
    }

    @Test fun `thinking blocks are stripped`() {
        val messy = "<think>some internal monologue</think>{\"summary\":\"x\"}"
        assertEquals("{\"summary\":\"x\"}", CoachPrompts.stripThinking(messy))
        assertEquals("clean", CoachPrompts.stripThinking("clean"))
    }

    @Test fun `retry message lists errors and demands json`() {
        val retry = CoachPrompts.retryMessage(listOf("err one", "err two"))
        assertTrue(retry.contains("err one"))
        assertTrue(retry.contains("not accepted"))
        assertTrue(retry.contains("JSON only"))
    }

    @Test fun `prompt versions are stable cache keys`() {
        // Bumping a version invalidates cached reports; these strings are the key.
        assertEquals("report-v1", CoachPrompts.REPORT_VERSION)
        assertEquals("chat-v1", CoachPrompts.CHAT_VERSION)
    }
}
