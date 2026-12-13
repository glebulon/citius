package com.citius

import java.io.File
import kotlinx.serialization.json.Json

/**
 * Persists the generated report in the session folder so it survives app
 * restarts, plus the chat history. Cache validation is signature-based:
 * any change in facts, candidates, tier, or prompt version regenerates.
 */
object CoachStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun reportFile(sessionFolder: File) = File(sessionFolder, "coach-report.json")
    fun chatFile(sessionFolder: File) = File(sessionFolder, "coach-chat.json")

    fun readReport(sessionFolder: File): CoachOrchestrator.Report? = runCatching {
        json.decodeFromString(CoachOrchestrator.Report.serializer(), reportFile(sessionFolder).readText())
    }.getOrNull()

    fun writeReport(sessionFolder: File, report: CoachOrchestrator.Report) {
        reportFile(sessionFolder).writeText(
            json.encodeToString(CoachOrchestrator.Report.serializer(), report))
    }

    /** A cached report is fresh when everything that shapes it is unchanged. */
    fun fresh(report: CoachOrchestrator.Report?, input: CoachOrchestrator.Input): Boolean {
        if (report == null) return false
        if (report.promptVersion != CoachPrompts.REPORT_VERSION) return false
        if (report.tier != input.tier.name) return false
        if (report.runsIncluded != input.facts.runs.size) return false
        return report.signature == CoachOrchestrator.signature(input)
    }

    @kotlinx.serialization.Serializable
    data class ChatTurn(val question: String, val answer: String, val ms: Long,
                        val model: Boolean = true)

    fun readChat(sessionFolder: File): List<ChatTurn> = runCatching {
        val text = chatFile(sessionFolder).readText()
        json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(ChatTurn.serializer()), text)
    }.getOrNull() ?: emptyList()

    fun appendChat(sessionFolder: File, turn: ChatTurn) {
        val turns = readChat(sessionFolder) + turn
        chatFile(sessionFolder).writeText(json.encodeToString(
            kotlinx.serialization.builtins.ListSerializer(ChatTurn.serializer()), turns))
    }

    fun clear(sessionFolder: File) {
        reportFile(sessionFolder).delete()
        chatFile(sessionFolder).delete()
    }
}
