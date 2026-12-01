package app.den

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** On-device Gemma 4 via LiteRT-LM. One request at a time; each request is a fresh conversation. */
class LlmEngine(private val ctx: Context) {

    private var engine: Engine? = null
    private val mutex = Mutex()

    @Volatile var loadedKey: String? = null
        private set
    @Volatile var loading = false
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var backendName = "gpu"
        private set

    private fun create(path: String, gpu: Boolean): Engine {
        val e = Engine(
            EngineConfig(
                modelPath = path,
                backend = if (gpu) Backend.GPU() else Backend.CPU(),
                cacheDir = ctx.cacheDir.path,
            )
        )
        e.initialize()
        return e
    }

    suspend fun load(path: String, backend: String, key: String) = withContext(Dispatchers.Default) {
        mutex.withLock {
            loading = true
            lastError = null
            try {
                engine?.close()
                engine = null
                loadedKey = null
                val wantGpu = backend != "cpu"
                engine = try {
                    create(path, wantGpu).also { backendName = if (wantGpu) "gpu" else "cpu" }
                } catch (t: Throwable) {
                    if (!wantGpu) throw t
                    // GPU not supported on this phone: fall back to CPU.
                    create(path, false).also { backendName = "cpu" }
                }
                loadedKey = key
            } catch (t: Throwable) {
                lastError = t.message ?: t.toString()
                throw t
            } finally {
                loading = false
            }
        }
    }

    suspend fun generate(prompt: String, temperature: Double): String = withContext(Dispatchers.Default) {
        mutex.withLock {
            val e = engine ?: throw IllegalStateException("model_not_loaded")
            val config = ConversationConfig(
                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = temperature),
                thinkingConfig = ThinkingConfig(false), // faster replies; the tutor prompt does not need thinking
                maxOutputToken = 1024,
            )
            e.createConversation(config).use { conversation ->
                val reply = conversation.sendMessage(prompt)
                // Join the text parts of the reply; fall back to toString() for any other content type.
                val text = reply.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                text.ifBlank { reply.toString() }
            }
        }
    }

    fun close() {
        runCatching { engine?.close() }
        engine = null
        loadedKey = null
    }
}
