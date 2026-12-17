// Settings: environment variables, each overridden by its lowercase-dashed flag (`PORT` / `--port`). The same names
// and defaults as the Bun server's src/config.ts, less what does not apply to this port: the library directories
// (LLAMA_DIR, AUDIO_DIR, SAT_DIR; the libraries are linked at build time, see kn/README.md), the web app (PUBLIC_DIR,
// DEV_RELOAD, OPEN_BROWSER), and features it does not implement (ALLOWED_WEBPAGE_DOMAINS, PUSH_CONTACT).

package indextranslator.core

import kotlinx.cinterop.toKString
import kotlinx.io.files.Path
import platform.posix.getenv

/** Slack between a token estimate and what the engine counts; also kept free after the prompt. */
const val CONTEXT_MARGIN = 64

class ConfigException(message: String) : Exception(message)

enum class SpeechBackend { Vulkan, Cpu }

data class Config(
    val host: String,
    val port: Int,
    val modelsDir: Path,
    /** Model loaded at startup; requests that name no model use it. */
    val defaultModel: String,
    /** Layers on the GPU; -1 is all of them. */
    val gpuLayers: Int,
    /** CPU threads for decoding; 0 picks the performance cores ([inferenceThreads]). */
    val threads: Int,
    val mtp: Boolean,
    val ctxSize: Int,
    val maxInputTokens: Int,
    /** Requests allowed to wait behind the running one, in each line. */
    val maxQueue: Int,
    val allowedOrigins: List<OriginRule>,
    /** Host names besides loopback and `host` that /api/v1 accepts. */
    val allowedHosts: List<HostRule>,
    val speech: Boolean,
    val speechModelDir: Path,
    val separationModelDir: Path,
    val voicesDir: Path,
    val speechBackend: SpeechBackend,
    /** Seconds without a speech request after which the speech model is freed; 0 keeps it. */
    val speechIdleUnload: Int,
    val transcribe: Boolean,
    val transcribeModelDir: Path,
    val segment: Boolean,
    val segmentModelDir: Path,
    val segmentThreads: Int,
    val segmentIdleUnload: Int,
    val align: Boolean,
    val alignModelDir: Path,
) {
    val limits get() = indextranslator.api.Limits(contextTokens = ctxSize, maxInputTokens = maxInputTokens)

    companion object {
        /** Every setting by its environment variable, with its help line. */
        val SETTINGS: Map<String, String> = linkedMapOf(
            "HOST" to "address to listen on (default 127.0.0.1; no authentication, keep it on loopback)",
            "PORT" to "port to listen on (default 3000)",
            "ALLOWED_ORIGINS" to "browser origins allowed to call the API cross-origin, comma separated: https://app.example.com, https://*.example.com",
            "ALLOWED_HOSTS" to "extra Host header names (comma separated: app.example.com, *.example.com, name:port), needed when HOST is 0.0.0.0 or ::",
            "MODELS_DIR" to "directory with the GGUF translation models (default ../models from the working directory's repository, else models/)",
            "DEFAULT_MODEL" to "model loaded at startup (default index-translate-9b)",
            "CTX_SIZE" to "context size shared by prompt and output (default 65536)",
            "MAX_INPUT_TOKENS" to "largest accepted prompt, in tokens (default 28000)",
            "MAX_QUEUE" to "requests allowed to wait (default 8)",
            "GPU_LAYERS" to "`all` (default), a layer count, or 0 to run on the processor",
            "LLAMA_THREADS" to "CPU threads for decoding (default the performance cores, at most 8)",
            "MTP" to "0 turns multi-token prediction off (default on where all layers are on a GPU with 16 GiB or more)",
            "SPEECH" to "0 turns reading aloud off (default on)",
            "SPEECH_MODEL_DIR" to "directory with the speech model (default MODELS_DIR/IndexTTS2.5-GGUF)",
            "SEPARATION_MODEL_DIR" to "directory with the voice separation model (default MODELS_DIR/Mel-Band-RoFormer-GGUF)",
            "VOICES_DIR" to "directory with the voice recordings, one .wav each (default voices/)",
            "SPEECH_BACKEND" to "speech backend: vulkan (default) or cpu",
            "SPEECH_IDLE_UNLOAD" to "seconds without speech before the model is freed; 0 never (default 300)",
            "TRANSCRIBE" to "0 turns transcription (a preview) off (default on)",
            "TRANSCRIBE_MODEL_DIR" to "directory with the transcription model (default MODELS_DIR/MOSS-Transcribe-Diarize-GGUF)",
            "SEGMENT" to "0 turns sentence segmentation off (default on)",
            "SEGMENT_MODEL_DIR" to "directory with the sentence segmentation model (default MODELS_DIR/sat-3l-sm)",
            "SEGMENT_THREADS" to "CPU threads for sentence segmentation and alignment (default the performance cores, at most 8)",
            "SEGMENT_IDLE_UNLOAD" to "seconds without segmentation (or alignment) before its model is freed; 0 never (default 300)",
            "ALIGN" to "0 turns matching the sentences of a source and its translation off (default on)",
            "ALIGN_MODEL_DIR" to "directory with the sentence alignment model (default MODELS_DIR/labse)",
        )

        private fun flagOf(name: String) = "--" + name.lowercase().replace('_', '-')

        /** `--port 8080` or `--port=8080` as `PORT=8080`. An unknown argument or a missing value throws. */
        fun parseArgs(args: List<String>): Map<String, String> {
            val byFlag = SETTINGS.keys.associateBy(::flagOf)
            val out = mutableMapOf<String, String>()
            val rest = args.iterator()
            while (rest.hasNext()) {
                val arg = rest.next()
                val flag = arg.substringBefore('=')
                val name = byFlag[flag]
                    ?: throw ConfigException("unknown argument \"$arg\"; settings are ${byFlag.keys.joinToString()}")
                out[name] = when {
                    '=' in arg -> arg.substringAfter('=')
                    rest.hasNext() -> rest.next()
                    else -> throw ConfigException("$flag needs a value")
                }
            }
            return out
        }

        /** The process environment's values of [SETTINGS]. */
        fun environment(): Map<String, String> =
            SETTINGS.keys.mapNotNull { name -> getenv(name)?.toKString()?.let { name to it } }.toMap()

        /** Settings from `env`, overridden by the flags in `args`. */
        fun load(env: Map<String, String>, args: List<String> = emptyList(), root: Path = Path(".")): Config =
            Settings(env + parseArgs(args), root).toConfig()

        fun helpText(command: String = "index-translator.kexe"): String {
            val rows = SETTINGS.map { (name, help) -> "${flagOf(name)} <value>" to help }
            val width = rows.maxOf { it.first.length }
            return buildString {
                appendLine("Index Translator (Kotlin/Native server): a local translator that runs on your GPU.")
                appendLine()
                appendLine("Usage: $command [--setting value ...]")
                appendLine()
                appendLine("Every setting is a flag (--port 8080 or --port=8080) or an environment variable (PORT=8080);")
                appendLine("the flag wins. Settings:")
                appendLine()
                rows.forEach { (flag, help) -> appendLine("  ${flag.padEnd(width)}  $help") }
                appendLine()
                appendLine("  -h, --help  print this text")
            }
        }
    }
}

/** Reads one value at a time out of the merged settings; `root` is the repository, for the default directories. */
private class Settings(private val env: Map<String, String>, private val root: Path) {
    private operator fun get(name: String): String? = env[name]?.takeIf { it.isNotEmpty() }

    fun int(name: String, fallback: Int, min: Int = 0, max: Int = Int.MAX_VALUE): Int {
        val raw = this[name] ?: return fallback
        val n = raw.toIntOrNull()
        if (n == null || n < min) throw ConfigException("$name must be an integer of at least $min, got \"$raw\"")
        if (n > max) throw ConfigException("$name must be at most $max, got \"$raw\"")
        return n
    }

    fun list(name: String): List<String> = this[name].orEmpty().split(',').map(String::trim).filter(String::isNotEmpty)

    fun switch(name: String): Boolean = env[name] != "0"

    fun dir(name: String, fallback: Path): Path = this[name]?.let(::Path) ?: fallback

    fun toConfig(): Config {
        val defaultModel = this["DEFAULT_MODEL"] ?: "index-translate-9b"
        if (defaultModel !in KNOWN_MODELS) throw ConfigException("DEFAULT_MODEL \"$defaultModel\" is not a known model")
        val ctxSize = int("CTX_SIZE", 65_536, min = 1)
        val maxInputTokens = int("MAX_INPUT_TOKENS", 28_000, min = 1)
        // The prompt, the margin and at least one output token must fit
        val largestInput = ctxSize - CONTEXT_MARGIN - 1
        if (largestInput < 1) throw ConfigException("CTX_SIZE must be at least ${CONTEXT_MARGIN + 2}, got $ctxSize")
        if (maxInputTokens > largestInput) {
            throw ConfigException(
                "MAX_INPUT_TOKENS must be at most $largestInput for CTX_SIZE=$ctxSize (MAX_INPUT_TOKENS + $CONTEXT_MARGIN " +
                    "must be less than CTX_SIZE, leaving room for output), got $maxInputTokens",
            )
        }
        val modelsDir = dir("MODELS_DIR", Path(root, "models"))
        val gpuLayers = when (this["GPU_LAYERS"]) {
            null, "all" -> -1
            else -> int("GPU_LAYERS", -1)
        }
        val speechBackend = when (val raw = this["SPEECH_BACKEND"] ?: "vulkan") {
            "vulkan" -> SpeechBackend.Vulkan
            "cpu" -> SpeechBackend.Cpu
            else -> throw ConfigException("SPEECH_BACKEND must be one of vulkan, cpu, got \"$raw\"")
        }
        return Config(
            host = this["HOST"] ?: "127.0.0.1",
            port = int("PORT", 3000, max = 65_535),
            modelsDir = modelsDir,
            defaultModel = defaultModel,
            gpuLayers = gpuLayers,
            threads = int("LLAMA_THREADS", 0),
            mtp = switch("MTP"),
            ctxSize = ctxSize,
            maxInputTokens = maxInputTokens,
            maxQueue = int("MAX_QUEUE", 8),
            allowedOrigins = list("ALLOWED_ORIGINS").map(OriginRule::parse),
            allowedHosts = list("ALLOWED_HOSTS").map(HostRule::parse),
            speech = switch("SPEECH"),
            speechModelDir = dir("SPEECH_MODEL_DIR", Path(modelsDir, "IndexTTS2.5-GGUF")),
            separationModelDir = dir("SEPARATION_MODEL_DIR", Path(modelsDir, "Mel-Band-RoFormer-GGUF")),
            voicesDir = dir("VOICES_DIR", Path(root, "voices")),
            speechBackend = speechBackend,
            speechIdleUnload = int("SPEECH_IDLE_UNLOAD", 300),
            transcribe = switch("TRANSCRIBE"),
            transcribeModelDir = dir("TRANSCRIBE_MODEL_DIR", Path(modelsDir, "MOSS-Transcribe-Diarize-GGUF")),
            segment = switch("SEGMENT"),
            segmentModelDir = dir("SEGMENT_MODEL_DIR", Path(modelsDir, "sat-3l-sm")),
            segmentThreads = int("SEGMENT_THREADS", 0),
            segmentIdleUnload = int("SEGMENT_IDLE_UNLOAD", 300),
            align = switch("ALIGN"),
            alignModelDir = dir("ALIGN_MODEL_DIR", Path(modelsDir, "labse")),
        )
    }

    private companion object {
        /** The ids of docs/openapi.yaml's ModelInfo; the :llama module holds the models themselves. */
        val KNOWN_MODELS = setOf("index-translate-9b", "index-nailong-9b")
    }
}
