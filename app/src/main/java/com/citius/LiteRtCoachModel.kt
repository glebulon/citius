package com.citius

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * LiteRT-LM on-device model. One single-thread executor owns the engine;
 * initialization blocks for seconds and happens on that executor, never the
 * main thread. A fresh Conversation per generation keeps reports independent.
 * Closed exactly once; callers must never use it while a session records.
 */
class LiteRtCoachModel(
    private val modelFile: File,
    private val gpu: Boolean,
    private val qwen: Boolean,
    private val maxNumTokens: Int = 4096
) : CoachModel {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "litert-coach").apply { priority = Thread.MIN_PRIORITY }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val closed = AtomicBoolean(false)
    private var engine: Engine? = null
    private var initError: String? = null

    override val availability: String
        get() = when {
            closed.get() -> "model closed"
            initError != null -> initError!!
            !modelFile.isFile -> "model file missing"
            else -> ""
        }

    /** Blocking engine load on the owner thread; seconds for a 2.6 GB file. */
    private fun engine(): Engine {
        engine?.let { return it }
        initError?.let { throw IllegalStateException(it) }
        try {
            val backend = if (gpu) Backend.GPU() else Backend.CPU()
            val e = Engine(EngineConfig(modelFile.absolutePath, backend, maxNumTokens = maxNumTokens,
                cacheDir = modelFile.parent))
            e.initialize()
            engine = e
            return e
        } catch (t: Throwable) {
            initError = "model failed to load: ${t.message ?: t.javaClass.simpleName}"
            throw IllegalStateException(initError)
        }
    }

    override suspend fun generate(system: String, user: String, temperature: Double,
                                  maxOutputTokens: Int): String {
        if (closed.get()) throw IllegalStateException("model closed")
        return withContext(dispatcher) {
            val conversation = engine().createConversation(
                ConversationConfig(
                    systemInstruction = Contents.of(system),
                    samplerConfig = SamplerConfig(40, 0.9, temperature, 0),
                    maxOutputToken = maxOutputTokens,
                    thinkingConfig = ThinkingConfig(false)
                )
            )
            try {
                val reply = conversation.sendMessage(user)
                val text = reply.contents.contents
                    .filterIsInstance<Content.Text>()
                    .joinToString("") { it.text }
                if (qwen) CoachPrompts.stripThinking(text) else text
            } finally {
                runCatching { conversation.close() }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            executor.execute {
                runCatching { engine?.close() }
                engine = null
                executor.shutdown()
            }
        }
    }
}
