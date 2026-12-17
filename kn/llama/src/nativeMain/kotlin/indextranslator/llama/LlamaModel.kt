// One model with one context, through libllama's C API. Not thread-safe: every call blocks its thread, so it is only
// used from the engine thread (LlamaEngine).

package indextranslator.llama

import cnames.structs.llama_context
import cnames.structs.llama_model
import cnames.structs.llama_vocab
import indextranslator.core.log
import indextranslator.llama.capi.llama_batch
import indextranslator.llama.capi.llama_batch_free
import indextranslator.llama.capi.llama_batch_init
import indextranslator.llama.capi.llama_context_default_params
import indextranslator.llama.capi.llama_decode
import indextranslator.llama.capi.llama_free
import indextranslator.llama.capi.llama_get_memory
import indextranslator.llama.capi.llama_init_from_model
import indextranslator.llama.capi.llama_memory_clear
import indextranslator.llama.capi.llama_model_chat_template
import indextranslator.llama.capi.llama_model_default_params
import indextranslator.llama.capi.llama_model_free
import indextranslator.llama.capi.llama_model_get_vocab
import indextranslator.llama.capi.llama_model_load_from_file
import indextranslator.llama.capi.llama_n_ctx
import indextranslator.llama.capi.llama_sampler
import indextranslator.llama.capi.llama_sampler_free
import indextranslator.llama.capi.llama_sampler_init_greedy
import indextranslator.llama.capi.llama_sampler_sample
import indextranslator.llama.capi.llama_token_to_piece
import indextranslator.llama.capi.llama_tokenize
import indextranslator.llama.capi.llama_vocab_is_eog
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.convert
import kotlinx.cinterop.copy
import kotlinx.cinterop.get
import kotlinx.cinterop.readValue
import kotlinx.cinterop.refTo
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import kotlinx.cinterop.useContents

/** Most tokens one `llama_decode` call accepts. */
internal const val BATCH_SIZE = 512

/** Prompt tokens per decode without a GPU, where a full batch would block the thread for seconds. */
private const val CPU_PROMPT_STEP = 64

/**
 * Tokens the MTP layer drafts per step. With Index-Translate-9B (Q8_0, GB10) 2 decoded 1.65 times as fast as without
 * MTP, 1 1.53 times and 3 1.57 times: the layer is trained one token ahead, and a second draft is kept about half the time.
 */
internal const val MTP_DRAFT = 2

/**
 * GPU memory (all GPUs, as the backend reports it) that MTP needs: it adds about 0.65 GiB (the layer, its KV cache,
 * two more copies of the recurrent state). A 16 GiB card reports a little under that (15.9 GiB on an RX 9070), so the
 * limit sits below it.
 */
const val MTP_MIN_GPU_BYTES: Long = 15L * (1L shl 30) + (1L shl 29)

class ModelOptions(
    val path: String,
    /** Layers to offload; negative means all. */
    val gpuLayers: Int,
    val ctxSize: Int,
    /** 0 keeps the library default. */
    val threads: Int,
    /**
     * Draft with the model's MTP layer (multi-token prediction) where it has one, every layer is on the GPU and the GPU
     * has [MTP_MIN_GPU_BYTES].
     */
    val mtp: Boolean,
)

/**
 * Whether a loaded model decodes with multi-token prediction: `Off` when the options did not ask for it,
 * `Ineligible` when they did but not every layer is on the GPU or the GPU is under [MTP_MIN_GPU_BYTES], `NoLayer` when
 * the model has no MTP layer (or its context could not be created), `On` otherwise.
 */
private enum class MtpStatus(val message: String?) {
    Off(null),
    Ineligible("no multi-token prediction: not every layer is on the GPU, or the GPU has too little memory"),
    NoLayer("no multi-token prediction: the model has no MTP layer, or its context could not be created"),
    On("multi-token prediction: $MTP_DRAFT draft tokens per step"),
}

class LlamaModel private constructor(
    private val model: CPointer<llama_model>,
    private val ctx: CPointer<llama_context>,
    private val vocab: CPointer<llama_vocab>,
    private val sampler: CPointer<llama_sampler>,
    private val emptyThink: Boolean,
    onGpu: Boolean,
    private val mtp: MtpDrafter?,
    /** Shared with [mtp]: the batch every decode of the target is written into. */
    private val batch: DecodeBatch,
) : AutoCloseable {
    /** Context window in tokens, as the library allocated it. */
    val ctxSize: Int = llama_n_ctx(ctx).toInt()

    /** Tokens to hand to one [decode] call: the prompt is fed in pieces so the caller can stop between them. */
    val promptStep: Int = if (onGpu) BATCH_SIZE else CPU_PROMPT_STEP

    /** Where the next token goes: the number of tokens the context holds. */
    private var position = 0
    private val one = IntArray(1)
    private val chosen = IntArray(MTP_DRAFT + 1)
    private var pieceBuffer = ByteArray(256)
    private var closed = false

    /** Tokens of the whole prompt for a user message with this content. Special tokens written out in the content are plain text. */
    fun tokenize(content: String): IntArray {
        val parts = chatPromptParts(content, emptyThink).map { it.encodeToByteArray() }
        // A token covers at least one byte; the slack is for special tokens the vocabulary may add.
        val out = IntArray(parts.sumOf { if (it.isEmpty()) 0 else it.size + 8 })
        var count = 0
        // Only the template's pieces (head, tail) parse special tokens; the vocabulary's BOS, if any, goes first.
        for ((i, text) in parts.withIndex()) {
            if (text.isEmpty()) continue
            val n = llama_tokenize(vocab, text.refTo(0), text.size, out.refTo(count), out.size - count, i == 0, i != 1)
            check(n >= 0) { "llama_tokenize failed" }
            count += n
        }
        return out.copyOf(count)
    }

    /** Empties the context so the next prompt starts from position 0. */
    fun reset() {
        llama_memory_clear(llama_get_memory(ctx), true)
        mtp?.reset()
        position = 0
    }

    /** Evaluates `n` tokens of `tokens` from `from` (at most [promptStep]) after what the context already holds. */
    fun decode(tokens: IntArray, from: Int = 0, n: Int = tokens.size - from) {
        var status = batch.decode(tokens, from, n, position, allLogits = false)
        // The MTP layer reads what the model computed for each token, so it follows every decode
        if (status == 0 && mtp != null) status = mtp.catchUp(tokens, from, n, position)
        check(status == 0) { "llama_decode failed with status $status" }
        position += n
    }

    /**
     * Decodes `token`, the last one chosen, and answers the most likely tokens after it: one, or with multi-token
     * prediction up to MTP_DRAFT + 1, the same the model would choose one at a time. At most `most` (at least 1).
     */
    fun next(token: Int, most: Int): IntArray {
        if (mtp == null) {
            one[0] = token
            decode(one)
            return intArrayOf(sample())
        }
        val draft = (most - 1).coerceIn(0, MTP_DRAFT)
        val n = mtp.step(sampler, token, position, draft, chosen)
        check(n >= 1) { "decoding with multi-token prediction failed" }
        position += n
        return chosen.copyOf(n)
    }

    /** The most likely next token after the last decode. */
    fun sample(): Int = llama_sampler_sample(sampler, ctx, -1)

    /** True for end-of-turn and end-of-text tokens. */
    fun isEnd(token: Int): Boolean = llama_vocab_is_eog(vocab, token)

    /** The token's UTF-8 bytes, which may end inside a character. Control tokens render as nothing. */
    fun piece(token: Int): ByteArray {
        var n = llama_token_to_piece(vocab, token, pieceBuffer.refTo(0), pieceBuffer.size, 0, false)
        if (n < 0) {
            pieceBuffer = ByteArray(-n)
            n = llama_token_to_piece(vocab, token, pieceBuffer.refTo(0), pieceBuffer.size, 0, false)
        }
        return pieceBuffer.copyOf(n.coerceAtLeast(0))
    }

    override fun close() {
        if (closed) return
        closed = true
        llama_sampler_free(sampler)
        mtp?.close()
        batch.close()
        llama_free(ctx)
        llama_model_free(model)
    }

    companion object {
        /**
         * Loads the model. `gpuTotal` is the GPUs' memory in bytes (0 without one), which decides whether MTP is on; the
         * outcome is logged unless it was not asked for.
         */
        fun load(options: ModelOptions, gpuTotal: Long): LlamaModel {
            LlamaBackend.init()
            val eligible = options.gpuLayers < 0 && gpuTotal >= MTP_MIN_GPU_BYTES
            val useMtp = options.mtp && eligible
            val model = llama_model_load_from_file(
                options.path,
                llama_model_default_params().copy {
                    n_gpu_layers = options.gpuLayers
                    load_mtp = useMtp
                },
            ) ?: throw EngineException("llama.cpp could not load ${options.path}")
            val templateText = llama_model_chat_template(model, null)?.toKString().orEmpty()
            if ("<|im_start|>" !in templateText) {
                llama_model_free(model)
                throw EngineException(
                    "the model's chat template is not ChatML, which is the only format this engine writes",
                )
            }
            // Whatever a later step fails to build is freed here, in the reverse order of creation.
            var ctx: CPointer<llama_context>? = null
            var batch: DecodeBatch? = null
            var mtp: MtpDrafter? = null
            try {
                // Rejected drafts are taken back out of the recurrent layers, which keep a copy of their state per draft token.
                val nRsSeq = if (useMtp) MTP_DRAFT else 0
                ctx = newContext(model, options.ctxSize, options.threads, nRsSeq)
                    ?: throw EngineException(
                        "llama.cpp could not create a ${options.ctxSize}-token context (out of memory?)",
                    )
                batch = DecodeBatch(ctx)
                mtp =
                    if (useMtp) {
                        MtpDrafter.create(
                            model,
                            ctx,
                            batch,
                            options.ctxSize,
                            options.threads,
                            MTP_DRAFT,
                        )
                    } else {
                        null
                    }
                val status = when {
                    !options.mtp -> MtpStatus.Off
                    !eligible -> MtpStatus.Ineligible
                    mtp != null -> MtpStatus.On
                    else -> MtpStatus.NoLayer
                }
                status.message?.let { log("engine", it) }
                return LlamaModel(
                    model = model,
                    ctx = ctx,
                    vocab = checkNotNull(llama_model_get_vocab(model)),
                    sampler = checkNotNull(llama_sampler_init_greedy()),
                    emptyThink = "enable_thinking" in templateText,
                    onGpu = options.gpuLayers != 0,
                    mtp = mtp,
                    batch = batch,
                )
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                // Frees what was created, then rethrows
                mtp?.close()
                batch?.close()
                ctx?.let(::llama_free)
                llama_model_free(model)
                throw e
            }
        }

        /**
         * One sequence that may use the whole window. `nRsSeq`: how many of its last tokens a recurrent model can drop
         * again, which costs one more copy of the recurrent state each; 0 without speculative decoding. It is also the
         * longest draft a multi-token prediction step may verify, so a verification of up to nRsSeq + 1 tokens wants
         * logits for each.
         */
        private fun newContext(
            model: CPointer<llama_model>,
            ctxSize: Int,
            threads: Int,
            nRsSeq: Int,
        ): CPointer<llama_context>? = llama_init_from_model(
            model,
            llama_context_default_params().copy {
                n_ctx = ctxSize.convert()
                n_batch = BATCH_SIZE.convert()
                n_seq_max = 1.convert()
                n_rs_seq = nRsSeq.convert()
                // Logits are only wanted for the last token of a decode, or for each token of an MTP verification
                // (the last token and the drafts). The default (n_batch) reserves n_batch * n_vocab floats, about
                // 0.4 GiB of GPU memory for a vocabulary of 248K. More outputs in one batch would abort in
                // llama.cpp (an assertion), not fail.
                n_outputs_max = (nRsSeq + 1).convert()
                if (threads > 0) {
                    n_threads = threads
                    n_threads_batch = threads
                }
            },
        )
    }
}

/**
 * The batch a context's decodes are written into, allocated once for as many tokens as one decode takes
 * ([BATCH_SIZE]) and freed with its owner.
 */
internal class DecodeBatch(private val ctx: CPointer<llama_context>) : AutoCloseable {
    private val batch: CValue<llama_batch> = llama_batch_init(BATCH_SIZE, 0, 1)

    /**
     * Decodes `n` tokens of sequence 0 (from `from` in `tokens`) at the positions from `position` on, with logits for
     * each token or only for the last one. Returns llama_decode's status.
     */
    fun decode(tokens: IntArray, from: Int, n: Int, position: Int, allLogits: Boolean): Int {
        require(n in 1..BATCH_SIZE) { "a decode takes 1 to $BATCH_SIZE tokens, not $n" }
        return batch.useContents {
            for (i in 0 until n) {
                token!![i] = tokens[from + i]
                pos!![i] = position + i
                n_seq_id!![i] = 1
                seq_id!![i]!![0] = 0
                logits!![i] = if (allLogits || i == n - 1) 1 else 0
            }
            n_tokens = n
            llama_decode(ctx, readValue())
        }
    }

    override fun close() = llama_batch_free(batch)
}
