package dev.veridroid.llama

import dev.veridroid.core.AgentController
import dev.veridroid.core.InferenceClient
import dev.veridroid.core.InferenceOutput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable

/**
 * Kotlin coroutine wrapper over `libveridroid_llama.so` (custom llama.cpp v1.1.1 JNI).
 * Supports per-step GBNF constrained decoding, KV-prefix caching, and chunked cancellation.
 */
class LlamaEngine(
    private val appendEmptyThinkBlock: Boolean = true
) : InferenceClient, Closeable {

    @Volatile
    private var nativeHandle: Long = 0L

    val isLoaded: Boolean
        get() = nativeHandle != 0L

    fun loadModel(
        modelPath: String,
        nativeLibDir: String = "",
        contextSize: Int = 4096,
        threads: Int = 4
    ): Boolean {
        close()
        nativeHandle = nativeLoadModel(modelPath, nativeLibDir, contextSize, threads)
        return nativeHandle != 0L
    }

    fun updateThreads(threads: Int) {
        val h = nativeHandle
        if (h != 0L) nativeSetThreads(h, threads)
    }

    override suspend fun complete(
        prompt: String,
        gbnfGrammar: String,
        maxTokens: Int
    ): InferenceOutput = withContext(Dispatchers.Default) {
        val h = nativeHandle
        if (h == 0L) {
            return@withContext InferenceOutput(
                rawText = """{"t":"model not loaded","a":"done","ok":false,"msg":"load a gguf first","risk":"low"}"""
            )
        }
        val chatPrompt = wrapChatMl(prompt, appendEmptyThinkBlock)
        val wire = nativeComplete(h, chatPrompt, gbnfGrammar, maxTokens)
        parseWireResult(wire)
    }

    override fun cancelActive() {
        val h = nativeHandle
        if (h != 0L) nativeCancel(h)
    }

    override fun close() {
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) nativeFree(h)
    }

    private external fun nativeLoadModel(
        modelPath: String,
        nativeLibDir: String,
        nCtx: Int,
        nThreads: Int
    ): Long
    private external fun nativeSetThreads(handle: Long, nThreads: Int)
    private external fun nativeCancel(handle: Long)
    private external fun nativeComplete(handle: Long, prompt: String, grammar: String, maxTokens: Int): String
    private external fun nativeFree(handle: Long)

    companion object {
        init {
            runCatching { System.loadLibrary("veridroid_llama") }
        }

        /**
         * Formats AgentController's prompt into Qwen3.5 ChatML.
         * Putting `<think>\n\n</think>\n\n` at the assistant turn suppresses hidden thinking
         * tokens on stock Qwen3.5-2B/4B so the GBNF grammar starts cleanly at `{`.
         */
        internal fun wrapChatMl(rawPrompt: String, emptyThinkBlock: Boolean): String {
            val sysPrefix = AgentController.STATIC_SYSTEM_PREFIX
            val userBody = rawPrompt.removePrefix(sysPrefix).trimStart()
            val assistantStart = if (emptyThinkBlock) {
                "<|im_start|>assistant\n<think>\n\n</think>\n\n"
            } else {
                "<|im_start|>assistant\n"
            }
            return "<|im_start|>system\n$sysPrefix<|im_end|>\n" +
                "<|im_start|>user\n$userBody<|im_end|>\n" +
                assistantStart
        }

        internal fun parseWireResult(wire: String): InferenceOutput {
            val parts = wire.split("|", limit = 6)
            if (parts.size < 6) return InferenceOutput(rawText = wire)
            return InferenceOutput(
                rawText = parts[5].trim(),
                prefillMs = parts[0].toLongOrNull() ?: 0L,
                decodeMs = parts[1].toLongOrNull() ?: 0L,
                promptTokens = parts[2].toIntOrNull() ?: 0,
                cachedPrefixTokens = parts[3].toIntOrNull() ?: 0,
                generatedTokens = parts[4].toIntOrNull() ?: 0
            )
        }
    }
}

/**
 * Deterministic scripted inference client for M0 pipeline verification without a GGUF file.
 */
class ScriptedMockInferenceClient(responses: List<String>) : InferenceClient {
    private val queue = ArrayDeque(responses)

    override suspend fun complete(prompt: String, gbnfGrammar: String, maxTokens: Int): InferenceOutput {
        val next = if (queue.isNotEmpty()) {
            queue.removeFirst()
        } else {
            """{"t":"script complete","a":"done","ok":true,"msg":"done","risk":"low"}"""
        }
        return InferenceOutput(rawText = next, prefillMs = 1L, decodeMs = 1L)
    }

    override fun cancelActive() {}
}
