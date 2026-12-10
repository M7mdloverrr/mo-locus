package dev.locus.core.ondevice

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.benchmark
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.llm.AssistantTurn
import dev.locus.core.llm.ChatEvent
import dev.locus.core.llm.ChatModel
import dev.locus.core.llm.ChatRequest
import dev.locus.core.llm.LlmException
import dev.locus.core.llm.StopReason
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import com.google.ai.edge.litertlm.Conversation
import dev.locus.core.llm.DeviceConditions
import dev.locus.core.model.PowerPolicy
import dev.locus.core.model.isGgufModel
import dev.locus.core.ondevice.gguf.GgufChatModel
import dev.locus.core.ondevice.gguf.GgufErrors
import dev.locus.core.ondevice.gguf.GgufModel
import dev.locus.core.ondevice.gguf.GgufModels
import dev.locus.core.ondevice.gguf.GgufWire
import dev.locus.core.ondevice.gguf.LlamaNative
import dev.locus.core.ondevice.gguf.LlamaNativeException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps one on-device model loaded (loading takes seconds and gigabytes) and hands out chat models
 * that use it: a LiteRT-LM engine for the catalogue's models, or llama.cpp for an imported GGUF file
 * (docs/design/llamacpp.md). Only one model of either kind is loaded at a time, and both follow the
 * same lifecycle: loaded on first use, unloaded when idle ([IdleUnloader]), light mode and the stop
 * at critical heat.
 *
 * Every LiteRT-LM call (initialize, createConversation, sendMessageAsync, close) runs on [dispatcher],
 * one dedicated background thread, so engine work never lands on the main thread or ties up the
 * shared IO pool, and native calls are serialised.
 */
@Singleton
class OnDeviceEngines @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val models: OnDeviceModels,
    /** Heat, battery saver and memory: idle unloading, light mode and the stop at critical heat. */
    val conditions: DeviceConditions,
    private val gguf: GgufModels,
) {
    private val lock = Mutex()
    private var loaded: LoadedEngine? = null

    /** [threads] is the CPU thread count asked for (null: LiteRT-LM's default); unused on GPU. */
    private class LoadedEngine(val modelId: String, val engine: Engine, val backend: Accelerator, val threads: Int?)

    /** A GGUF model loaded in llama.cpp: [handle] is the native session (locus_llama.cpp). */
    private class LoadedLlama(val modelId: String, val handle: Long)

    private var llama: LoadedLlama? = null

    /**
     * llama.cpp's CPU threads: half the cores, 2 to 4. Phones pair a few fast cores with slower ones, and
     * llama.cpp runs at the pace of its slowest thread, so using every core is slower than using the fast
     * ones. Light mode uses [LIGHT_CPU_THREADS]; the count is set per reply, so a change needs no reload.
     */
    internal val llamaThreads: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

    private val _lightMode = MutableStateFlow(false)

    /**
     * Light mode, chosen by the user from the warning before an on-device reply while the phone is hot
     * or in battery saver: replies are capped at [LIGHT_MAX_OUTPUT_TOKENS] and a CPU engine runs on
     * [LIGHT_CPU_THREADS] threads. It ends by itself once the phone is cool and out of battery saver.
     * GPU stays GPU: its prefill is several times faster than CPU's, and no published source shows CPU
     * using less energy per token (docs/design/battery-thermal.md).
     */
    val lightMode: StateFlow<Boolean> = _lightMode.asStateFlow()

    fun setLightMode(on: Boolean) {
        _lightMode.value = on
    }

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    internal val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "locus-litert").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val tracker = EngineStatusTracker()

    /** Which model is loaded, on which backend (only as actually created), and how fast it ran. */
    val status: StateFlow<EngineStatus> = tracker.status

    /** Speeds of recent replies by their trimmed text, for the line under an on-device reply. Memory only. */
    val recentTurns: StateFlow<Map<String, TurnSpeed>> = tracker.recentTurns

    /**
     * The conversation left over from the last finished turn, kept so the next agent step only has to
     * prefill the new message instead of the whole transcript. Only touched while [lock] is held.
     */
    internal var live: LiveConversation? = null

    init {
        // An idle model holds gigabytes: unload it after a while, sooner in battery saver, when hot or when memory is short.
        IdleUnloader(
            background,
            idle = status.map { it.loaded && !it.busy && !it.benchmarking },
            conditions = conditions.state,
            unload = ::unload,
        )
        // Light mode ends once the phone is back to normal.
        background.launch {
            conditions.state.collect { s -> if (!s.hot && !s.powerSave && _lightMode.value) _lightMode.value = false }
        }
    }

    fun chatModel(modelId: String): ChatModel =
        if (isGgufModel(modelId)) GgufChatModel(this, modelId) else OnDeviceChatModel(this, modelId)

    internal fun ggufSendsTools(modelId: String): Boolean = gguf.model(modelId)?.callsTools == true

    /** Runs [block] with the GGUF model [modelId] loaded in llama.cpp, loading it first if needed. */
    internal suspend fun <T> withLlama(modelId: String, block: suspend (GgufModel, Long) -> T): T = lock.withLock {
        val model = gguf.model(modelId) ?: throw LlmException("This imported model was deleted. Pick another model for this chat.")
        val current = llama?.takeIf { it.modelId == modelId } ?: loadLlama(model)
        tracker.busy(true)
        try {
            // A load can find the template takes no tools (GgufModels.confirmTools): this turn already
            // goes out chat only, as the picker and "What was sent" now say.
            block(gguf.model(modelId) ?: model, current.handle)
        } finally {
            tracker.busy(false)
        }
    }

    private fun loadLlama(model: GgufModel): LoadedLlama {
        if (!gguf.isReady(model.id)) throw LlmException("${model.name}'s file is missing. Delete it in Settings → Models and import it again.")
        // A model bigger than the phone's memory would only get Locus killed mid-load.
        if (gguf.tooLarge(model)) throw LlmException(gguf.ramWarning(model) ?: "${model.name} is too large for this phone.")
        closeLoaded()
        gguf.ramWarning(model)?.let { android.util.Log.w(TAG, "loading ${model.id}: $it") }
        tracker.loading(model.id)
        val systemInfo = try {
            LlamaNative.init(context.applicationInfo.nativeLibraryDir)
        } catch (e: UnsatisfiedLinkError) {
            tracker.loadFailed(model.id, "llama.cpp isn't available on this device")
            throw LlmException("llama.cpp couldn't start on this device (${e.message?.take(120)}).", cause = e)
        }
        val memoryBefore = processMemoryBytes()
        val started = System.nanoTime()
        gguf.loadStarted(model.id)
        val handle = try {
            LlamaNative.nativeLoad(gguf.file(model).path, model.contextTokens, llamaThreads, LLAMA_BATCH)
        } catch (e: LlamaNativeException) {
            gguf.loadFinished(model.id, ok = false)
            tracker.loadFailed(model.id, BackendLoader.reason(e, 200))
            throw GgufErrors.load(model, e)
        }
        gguf.loadFinished(model.id, ok = true)
        val info = runCatching { GgufWire.info(String(LlamaNative.nativeInfo(handle), Charsets.UTF_8)) }.getOrNull()
        gguf.confirmTools(model.id, info?.supportsToolCalls)
        val millis = (System.nanoTime() - started) / 1_000_000
        val memory = processMemoryBytes()?.let { after -> memoryBefore?.let { after - it } }
        android.util.Log.i(TAG, "loaded ${model.id} (${info?.description}) ctx=${info?.contextTokens} tools=${info?.supportsToolCalls} in $millis ms; $systemInfo")
        tracker.loaded(model.id, LoadedBackend(Unit, Accelerator.CPU, gpuFailure = null), millis, memory)
        return LoadedLlama(model.id, handle).also { llama = it }
    }

    internal suspend fun <T> withEngine(modelId: String, block: suspend (Engine, Accelerator) -> T): T = lock.withLock {
        val threads = if (_lightMode.value) LIGHT_CPU_THREADS else null
        // A CPU engine is created with its thread count, so a change of light mode means loading it again.
        val current = loaded?.takeIf { it.modelId == modelId && (it.backend == Accelerator.GPU || it.threads == threads) } ?: load(modelId, threads)
        tracker.busy(true)
        // Crash guard: if the process dies in native code during this turn, this marker survives and the
        // next load knows the backend (and the model) it died on.
        writeMarker("run", current.backend, modelId)
        try {
            block(current.engine, current.backend)
        } finally {
            clearMarker()
            tracker.busy(false)
        }
    }

    internal fun recordTurn(reply: String, speed: TurnSpeed) = tracker.turn(reply, speed)

    private fun load(modelId: String, threads: Int?): LoadedEngine {
        val model = models.model(modelId) ?: throw LlmException("Unknown on-device model $modelId.")
        if (!models.isReady(modelId)) throw LlmException("${model.name} isn't downloaded yet. Download it in Settings → Models.")
        closeLoaded()
        handleStaleMarker(model.name)
        val ramWarning = models.ramCheck(modelId)?.let { MemoryGate.warning(model.name, it) }
        if (ramWarning != null) android.util.Log.w(TAG, "loading $modelId: $ramWarning")
        tracker.loading(modelId)
        val path = models.file(model).path
        val memoryBefore = processMemoryBytes()
        val started = System.nanoTime()
        // GPU is much faster where the driver supports it; fall back to CPU otherwise. The backend
        // reported is the one the engine was created with, never assumed.
        val result = try {
            BackendLoader.load { accelerator -> createEngine(path, accelerator, threads) }
        } catch (e: Throwable) {
            tracker.loadFailed(modelId, BackendLoader.reason(e, 200))
            if (e !is Exception) throw e
            throw LlmException("Couldn't load ${model.name}: ${e.message}" + (ramWarning?.let { " $it" } ?: ""), cause = e)
        }
        val millis = (System.nanoTime() - started) / 1_000_000
        val memory = processMemoryBytes()?.let { after -> memoryBefore?.let { after - it } }
        android.util.Log.i(
            TAG,
            "loaded $modelId on ${result.backend} in $millis ms, ≈${memory?.div(1_000_000)} MB" +
                (result.gpuFailure?.let { " (GPU failed: $it)" } ?: "") + " (thread ${Thread.currentThread().name})",
        )
        tracker.loaded(modelId, result, millis, memory)
        return LoadedEngine(modelId, result.engine, result.backend, threads).also { loaded = it }
    }

    /** A fully initialised engine on [accelerator], or an exception with nothing left allocated. */
    private fun createEngine(path: String, accelerator: Accelerator, threads: Int?): Engine {
        refuseGpuIfForcedOff(accelerator)
        // Zoor AI: CPU is the default. GPU closed the app on the S26 Ultra test, so it only runs when a
        // file named gpu-allowed is in the app's files directory (never created by the app).
        if (accelerator == Accelerator.GPU && !java.io.File(context.filesDir, "gpu-allowed").exists()) {
            throw IllegalStateException("GPU is off by default in Zoor AI")
        }
        if (accelerator == Accelerator.GPU && gpuBlockedFile().exists()) {
            throw IllegalStateException("GPU skipped: it closed the app the last time it was used")
        }
        writeMarker("load", accelerator, path)
        try {
            return createEngineGuarded(path, accelerator, threads)
        } finally {
            clearMarker()
        }
    }

    private fun createEngineGuarded(path: String, accelerator: Accelerator, threads: Int?): Engine {
        // The vision encoder is loaded on demand, so declaring it costs nothing until a photo is sent.
        val config = EngineConfig(
            modelPath = path,
            backend = backendFor(accelerator, threads),
            visionBackend = backendFor(accelerator, threads),
            maxNumTokens = MAX_TOKENS,
            cacheDir = context.cacheDir.path,
        )
        val engine = Engine(config)
        try {
            engine.initialize()
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
        // The label comes from what the engine holds, so it can't say GPU for a CPU engine.
        check((engine.engineConfig.backend is Backend.GPU) == (accelerator == Accelerator.GPU)) { "Engine backend doesn't match the request." }
        return engine
    }

    private fun closeLoaded() {
        live?.conversation?.closeQuietly()
        live = null
        loaded?.engine?.let { runCatching { it.close() } }
        loaded = null
        llama?.let { LlamaNative.nativeFree(it.handle) }
        llama = null
    }

    /**
     * Frees the loaded engine. Returns false, leaving it loaded, while a reply is being generated; an
     * agent run that is between steps simply loads it again for its next step.
     */
    suspend fun unload(): Boolean = withContext(dispatcher) {
        if (!lock.tryLock()) return@withContext false
        try {
            closeLoaded()
            tracker.unloaded()
            true
        } finally {
            lock.unlock()
        }
    }

    /**
     * Runs LiteRT-LM's own benchmark on [modelId] with a fixed short prompt: [BENCH_PREFILL] prefill and
     * [BENCH_DECODE] decode tokens, GPU first and CPU if that fails. The chat engine is unloaded first
     * so two copies never share the memory. The result stays in memory on the phone.
     */
    @OptIn(ExperimentalApi::class)
    suspend fun runBenchmark(modelId: String): BenchmarkResult = withContext(dispatcher) {
        val model = models.model(modelId) ?: throw LlmException("Unknown on-device model $modelId.")
        if (!models.isReady(modelId)) throw LlmException("${model.name} isn't downloaded yet.")
        if (!lock.tryLock()) throw LlmException("A reply is being generated on this phone. Try again when it finishes.")
        tracker.benchmarkStarted()
        try {
            closeLoaded()
            tracker.unloaded()
            val path = models.file(model).path
            val run = BackendLoader.load { accelerator ->
                refuseGpuIfForcedOff(accelerator)
                benchmark(
                    path, backendFor(accelerator), null, null, BENCH_PREFILL, BENCH_DECODE,
                    context.cacheDir.path, Contents.of(BENCH_PROMPT), null, null, MAX_TOKENS,
                )
            }
            val info = run.engine
            BenchmarkResult(
                modelId = modelId,
                backend = run.backend,
                gpuFailure = run.gpuFailure,
                loadSeconds = info.initTimeInSecond,
                prefillTokens = info.lastPrefillTokenCount,
                prefillPerSecond = info.lastPrefillTokensPerSecond,
                decodeTokens = info.lastDecodeTokenCount,
                decodePerSecond = info.lastDecodeTokensPerSecond,
            ).also {
                android.util.Log.i(TAG, "benchmark $modelId: $it")
                tracker.benchmarkDone(it)
            }
        } catch (e: Exception) {
            tracker.benchmarkFailed(BackendLoader.reason(e, 200))
            throw e
        } finally {
            lock.unlock()
        }
    }

    /**
     * Testing hook for the CPU fallback path, debuggable builds only: with a file named [FORCE_CPU_FILE]
     * in the app's files directory, GPU creation fails as a real GPU failure would. Create it with
     * `adb shell run-as <package> touch files/force-cpu`.
     */
    private fun refuseGpuIfForcedOff(accelerator: Accelerator) {
        if (accelerator != Accelerator.GPU) return
        val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (debuggable && java.io.File(context.filesDir, FORCE_CPU_FILE).exists()) {
            throw IllegalStateException("GPU turned off for testing ($FORCE_CPU_FILE)")
        }
    }

    private fun markerFile() = java.io.File(context.filesDir, "ondevice-active")
    private fun gpuBlockedFile() = java.io.File(context.filesDir, "gpu-blocked")

    private fun writeMarker(kind: String, accelerator: Accelerator, what: String) {
        runCatching { markerFile().writeText("$kind ${accelerator.name} $what") }
    }

    private fun clearMarker() {
        runCatching { markerFile().delete() }
    }

    /** Why Android last ended this app's process, from the system's own record (API 30+). */
    private fun lastExitDescription(): String = runCatching {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return@runCatching "unknown"
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val info = am.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return@runCatching "unknown"
        val reason = when (info.reason) {
            android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
            android.app.ApplicationExitInfo.REASON_CRASH -> "crash"
            android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "low memory"
            android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by signal"
            android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "too many resources"
            else -> "reason ${info.reason}"
        }
        "$reason${info.description?.let { ": $it" } ?: ""}"
    }.getOrDefault("unknown")

    /**
     * A marker still on disk means the process died inside the engine last time. If it was on the GPU, GPU is
     * switched off from now on (the CPU engine loads instead). If it was already on the CPU, the model
     * most likely doesn't fit this phone's memory: the user gets that as an error in the chat, once.
     */
    private fun handleStaleMarker(modelName: String) {
        val stale = runCatching { markerFile().takeIf { it.exists() }?.readText() }.getOrNull() ?: return
        clearMarker()
        val exit = lastExitDescription()
        android.util.Log.w(TAG, "last on-device session ended the app: '$stale' (Android: $exit)")
        if (stale.contains(" GPU ")) {
            runCatching { gpuBlockedFile().writeText(stale) }
            return
        }
        throw LlmException(
            "Zoor AI was closed while running $modelName on the CPU (Android: $exit; last step: $stale). " +
                "This model is probably too big for this phone's free memory. Close other apps, or pick the smaller Gemma 4 E2B in Settings → Models, then try again.",
        )
    }

    /** This process's proportional memory, including graphics memory Android attributes to it. */
    private fun processMemoryBytes(): Long? = runCatching {
        val info = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(info)
        info.totalPss * 1024L
    }.getOrNull()?.takeIf { it > 0 }

    private companion object {
        const val TAG = "LocusOnDevice"
        const val MAX_TOKENS = ON_DEVICE_CONTEXT_TOKENS
        const val FORCE_CPU_FILE = "force-cpu"
        /** llama.cpp's prompt batch: its default, a fair trade between prefill speed and compute-buffer memory. */
        const val LLAMA_BATCH = 512
        const val BENCH_PREFILL = 256
        const val BENCH_DECODE = 128
        const val BENCH_PROMPT = "Explain in three short sentences why the sky is blue."

        fun backendFor(accelerator: Accelerator, threads: Int? = null): Backend = when (accelerator) {
            Accelerator.GPU -> Backend.GPU()
            Accelerator.CPU -> Backend.CPU(threadCount = threads)
        }
    }
}

/** Light mode's CPU threads: fewer cores busy draws less power at once, so the phone heats more slowly. */
const val LIGHT_CPU_THREADS = 2

/** Light mode's cap on a reply's length, in tokens: less decoding is less work, on any backend. */
const val LIGHT_MAX_OUTPUT_TOKENS = 512

/** The on-device engine's context window; new chats on it get a system prompt sized for it. */
const val ON_DEVICE_CONTEXT_TOKENS = 16_384

/** A LiteRT-LM conversation that has seen exactly [consumed] under the system prompt and tools in [key]. */
internal class LiveConversation(val conversation: Conversation, val key: String, val consumed: List<TurnKey>, val start: Int = 0)

internal fun Conversation.closeQuietly() {
    if (isAlive) runCatching { close() }
}

/**
 * Adapts LiteRT-LM to the agent's [ChatModel]. LiteRT-LM conversations are stateful, but the agent
 * sends the whole transcript every step. When the previous step's conversation has seen all but the
 * newest message it is reused (see [OnDeviceEngines.live]); otherwise a conversation is rebuilt from
 * the history (all but the last message) and the last message is sent. Tools are declared from their JSON
 * schemas; automatic tool calling is off so the agent loop runs tools and approvals itself.
 */
internal class OnDeviceChatModel(private val engines: OnDeviceEngines, private val modelId: String) : ChatModel {

    override val format = ApiFormat.ON_DEVICE

    /**
     * The chat is cut to fit the window before it is sent (see [ContextFit]). If the engine still refuses
     * the size, the one retry cuts deeper, so a long session carries on instead of stopping on the error.
     */
    override fun stream(request: ChatRequest): Flow<ChatEvent> =
        streamFitted(request, shrinkPercent = 100).catch { e ->
            if (e is LlmException && e.message.orEmpty().contains("too long", ignoreCase = true)) {
                android.util.Log.w(TAG, "prompt over the window, retrying with a deeper cut")
                emitAll(streamFitted(request, shrinkPercent = RETRY_SHRINK_PERCENT))
            } else {
                throw e
            }
        }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun streamFitted(fullRequest: ChatRequest, shrinkPercent: Int): Flow<ChatEvent> = flow {
        engines.withEngine(modelId) { engine, backend ->
            val tools = OnDeviceText.tools(fullRequest)
            val light = engines.lightMode.value
            val system = fullRequest.system + OnDeviceText.STYLE_NOTE
            val key = configKey(system, tools) + if (light) "\u0000light" else ""

            // Reuse the conversation from the previous step when it has seen exactly this transcript
            // except the newest message: only that message is prefilled, the rest is already in its
            // KV cache. Anything else (an edit, a retry, another chat, other tools) rebuilds it.
            val cached = engines.live
            engines.live = null
            val fixedChars = system.length + tools.sumOf { it.name.length + it.description.length + it.inputSchema.toString().length }
            val fitted = ContextFit.fit(fullRequest.messages, fixedChars, shrinkPercent, cached?.takeIf { it.key == key }?.start ?: 0)
            val request = fullRequest.copy(system = system, messages = fitted.messages)
            // Photos go to the model only with the newest user message; older ones are referenced by path.
            val lastUser = request.messages.indexOfLast { it.role == Role.USER }
            val turns = request.messages.map(TurnKey::of)
            val reuse = cached?.takeIf { it.key == key && it.conversation.isAlive && TranscriptPrefix.continues(it.consumed, turns) }
            if (cached != null && reuse == null) cached.conversation.closeQuietly()

            val conversation: Conversation
            val last: com.google.ai.edge.litertlm.Message
            if (reuse != null) {
                conversation = reuse.conversation
                last = toLiteRt(request.messages.last(), withImages = request.messages.lastIndex == lastUser).single()
            } else {
                val history = request.messages.flatMapIndexed { i, m -> toLiteRt(m, withImages = i == lastUser) }
                last = history.lastOrNull() ?: throw LlmException("Nothing to send.")
                val config = ConversationConfig(
                    systemInstruction = Contents.of(request.system),
                    initialMessages = history.dropLast(1),
                    tools = tools.map { spec -> tool(SchemaTool(spec.name, spec.description, spec.inputSchema)) },
                    automaticToolCalling = false,
                    maxOutputToken = if (light) LIGHT_MAX_OUTPUT_TOKENS else null,
                )
                conversation = engine.createConversation(config)
            }

            var keep = false
            try {
                // Tokens already in the KV cache, so this turn's prefill can be estimated afterwards.
                val kvBefore = runCatching { conversation.getTokenCount() }.getOrNull()
                val started = System.nanoTime()
                var firstTokenMs = -1L
                var pieces = 0
                val text = StringBuilder()
                val calls = mutableListOf<Part.ToolCall>()
                val channels = linkedMapOf<String, StringBuilder>()
                // Calls recovered from a LiteRT parse error (see GemmaCallRepair); the turn then ends there.
                var repaired: List<GemmaCallRepair.Call> = emptyList()
                // Set when the phone reached critical heat mid-reply and decoding was stopped (see below).
                val stoppedHot = AtomicBoolean(false)
                callbackFlow {
                    val finished = AtomicBoolean(false)
                    // At critical heat, stop decoding now and keep what was written (PowerPolicy.stopLocalGeneration).
                    val heatWatch = launch {
                        engines.conditions.state.first(PowerPolicy::stopLocalGeneration)
                        if (!finished.get()) {
                            stoppedHot.set(true)
                            runCatching { conversation.cancelProcess() }
                            // Don't wait on the runtime's callback to end the stream: what was written so far is the reply.
                            finished.set(true)
                            close()
                        }
                    }
                    conversation.sendMessageAsync(last, object : MessageCallback {
                        override fun onMessage(message: com.google.ai.edge.litertlm.Message) {
                            trySend(message)
                        }

                        override fun onDone() {
                            finished.set(true)
                            close()
                        }

                        override fun onError(throwable: Throwable) {
                            finished.set(true)
                            // The cancel above ends the stream with an error; that is a clean stop, not a failure.
                            if (stoppedHot.get()) {
                                close()
                                return
                            }
                            val recovered = GemmaCallRepair.fromError(throwable.message)
                            if (recovered.isNotEmpty()) {
                                repaired = recovered
                                close()
                            } else {
                                close(LlmException("On-device model error: ${throwable.message}", cause = throwable))
                            }
                        }
                    })
                    // Cancelled mid-reply (user pressed stop): stop decoding instead of letting it run on.
                    awaitClose { heatWatch.cancel(); if (!finished.get()) runCatching { conversation.cancelProcess() } }
                }.buffer(Channel.UNLIMITED).collect { message ->
                    if (firstTokenMs < 0) firstTokenMs = (System.nanoTime() - started) / 1_000_000
                    pieces++
                    val delta = message.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                    if (delta.isNotEmpty()) {
                        text.append(delta)
                        emit(ChatEvent.TextDelta(delta))
                    }
                    message.channels.forEach { (name, value) -> channels.getOrPut(name) { StringBuilder() }.append(value) }
                    message.toolCalls.forEach { call ->
                        val id = "call_${calls.size + 1}"
                        calls += Part.ToolCall(id, call.name, toJson(call.arguments).toString())
                        emit(ChatEvent.ToolCallStarted(id, call.name))
                    }
                }
                val repairedIds = mutableSetOf<String>()
                repaired.forEach { call ->
                    val id = "call_${calls.size + 1}"
                    repairedIds += id
                    calls += Part.ToolCall(id, call.name, call.arguments.toString())
                    emit(ChatEvent.ToolCallStarted(id, call.name))
                }
                if (repaired.isNotEmpty()) android.util.Log.w(TAG, "repaired ${repaired.size} malformed tool call(s): ${repaired.map { it.name }}")
                val totalMs = (System.nanoTime() - started) / 1_000_000
                val kvAfter = runCatching { conversation.getTokenCount() }.getOrNull()
                val speed = runtimeSpeed(conversation, backend)
                    ?: SpeedMath.estimate(backend, pieces, firstTokenMs, totalMs, kvBefore, kvAfter)
                android.util.Log.i(
                    TAG,
                    "turn done: backend=$backend reused=${reuse != null} history=${request.messages.size} firstToken=${firstTokenMs}ms " +
                        "total=${totalMs}ms kvTokens=$kvBefore→$kvAfter pieces=$pieces speed=$speed " +
                        "text=${text.length} calls=${calls.size} channels=${channels.mapValues { it.value.length }}",
                )
                if (stoppedHot.get()) {
                    // A cut-off tool call isn't run; the note says why the reply ends here, and stays in the chat.
                    val note = HeatStop.note(droppedCalls = calls.size + repaired.size)
                    calls.clear()
                    repairedIds.clear()
                    repaired = emptyList()
                    text.append(note)
                    emit(ChatEvent.TextDelta(note))
                    android.util.Log.w(TAG, "stopped at critical thermal status after ${text.length} chars")
                } else if (text.isBlank() && calls.isEmpty()) {
                    // Some model builds route the answer to a named channel; use it unless it's reasoning.
                    val reasoning = listOf("thought", "think", "analysis", "reason")
                    val answer = channels.filterKeys { name -> reasoning.none { name.contains(it, true) } }.values.joinToString("") { it }.trim()
                    if (answer.isEmpty()) throw LlmException("The on-device model returned an empty reply. Try again, or rephrase.", retryable = true)
                    text.append(answer)
                    emit(ChatEvent.TextDelta(answer))
                }
                val reply = text.toString()
                engines.recordTurn(reply, speed)
                // Keep the conversation for the next step: the agent will send this transcript plus our
                // reply (as it builds it from the turn) plus one new message.
                // After a repaired call LiteRT's own state is unreliable; start fresh next step.
                // After a stop for heat LiteRT's state is unreliable too (a cancel isn't rolled back).
                if (repaired.isEmpty() && !stoppedHot.get()) {
                    engines.live = LiveConversation(conversation, key, turns + TurnKey.assistant(reply, calls), fitted.start)
                    keep = true
                }
                emit(
                    ChatEvent.Completed(
                        AssistantTurn(
                            text = reply,
                            toolCalls = calls,
                            stopReason = if (calls.isEmpty()) StopReason.END_TURN else StopReason.TOOL_USE,
                            format = ApiFormat.ON_DEVICE,
                            rawPayload = null,
                            repairedCallIds = repairedIds,
                        ),
                    ),
                )
            } finally {
                // An error, cancellation or empty reply leaves the conversation in an unknown state.
                if (!keep) conversation.closeQuietly()
            }
        }
    }.flowOn(engines.dispatcher)

    /**
     * LiteRT-LM's own token counts and rates for the turn, when the runtime records them (it may only
     * do so with its experimental benchmark mode on, which Locus leaves off for chats). Null otherwise.
     */
    @OptIn(ExperimentalApi::class)
    private fun runtimeSpeed(conversation: Conversation, backend: Accelerator): TurnSpeed? = runCatching {
        val info = conversation.getBenchmarkInfo()
        SpeedMath.fromRuntime(backend, info.lastPrefillTokenCount, info.lastPrefillTokensPerSecond, info.lastDecodeTokenCount, info.lastDecodeTokensPerSecond)
    }.getOrNull()

    /** Everything besides the messages that shapes the conversation; a change means it must be rebuilt. */
    private fun configKey(system: String, tools: List<dev.locus.core.model.ToolSpec>): String =
        buildString {
            append(system)
            tools.forEach { append('\u0000').append(it.name).append('\u0000').append(it.description).append('\u0000').append(it.inputSchema) }
        }

    private fun toLiteRt(message: Message, withImages: Boolean): List<com.google.ai.edge.litertlm.Message> = when (message.role) {
        Role.USER -> {
            val (images, others) = OnDeviceText.splitImages(message, withImages)
            val note = OnDeviceText.userNote(message, images, others)
            listOf(
                if (images.isEmpty()) com.google.ai.edge.litertlm.Message.user(note)
                else com.google.ai.edge.litertlm.Message.user(Contents.of(images.map { Content.ImageFile(it.path) } + Content.Text(note))),
            )
        }
        Role.ASSISTANT -> listOf(
            com.google.ai.edge.litertlm.Message.model(
                Contents.of(message.text),
                message.toolCalls.map { ToolCall(it.name, fromJson(it.argumentsJson)) },
                emptyMap(),
            ),
        )
        Role.TOOL -> listOf(
            com.google.ai.edge.litertlm.Message.tool(
                Contents.of(message.toolResults.map { Content.ToolResponse(it.toolName, OnDeviceText.toolText(it)) }),
            ),
        )
    }

    private companion object {
        const val TAG = "LocusOnDevice"

    }

    /** Declares a tool to the model by its JSON schema; never executed here (automatic calling is off). */
    private class SchemaTool(private val name: String, private val description: String, private val schema: JsonObject) : OpenApiTool {
        override fun getToolDescriptionJsonString(): String =
            JsonObject(mapOf("name" to JsonPrimitive(name), "description" to JsonPrimitive(description), "parameters" to schema)).toString()

        override fun execute(paramsJsonString: String): String = "{\"error\":\"not executed on device\"}"
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
        is Iterable<*> -> JsonArray(value.map(::toJson))
        else -> JsonPrimitive(value.toString())
    }

    private fun fromJson(json: String): Map<String, Any?> {
        val obj = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(json) as JsonObject }.getOrNull() ?: return emptyMap()
        return obj.mapValues { (_, v) -> plain(v) }
    }

    private fun plain(e: JsonElement): Any? = when (e) {
        is JsonNull -> null
        is JsonPrimitive -> if (e.isString) e.content else e.booleanOrNull ?: e.longOrNull ?: e.doubleOrNull ?: e.content
        is JsonObject -> e.mapValues { plain(it.value) }
        is JsonArray -> e.map(::plain)
    }
}

/** How much of the window the retry after an "input too long" refusal may use, in percent. */
private const val RETRY_SHRINK_PERCENT = 55
