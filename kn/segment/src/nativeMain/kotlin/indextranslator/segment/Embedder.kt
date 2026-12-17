// libllama as a sentence encoder, through cinterop: LaBSE (a BERT with CLS pooling) on the processor. Used by the
// segmentation thread only (a thread other than the chat engine's); [LlamaBackend.init] sets the library up once for
// the process. Every call blocks.

package indextranslator.segment

import cnames.structs.llama_context
import cnames.structs.llama_model
import indextranslator.llama.LlamaBackend
import indextranslator.llama.capi.LLAMA_POOLING_TYPE_CLS
import indextranslator.llama.capi.llama_batch_free
import indextranslator.llama.capi.llama_batch_init
import indextranslator.llama.capi.llama_context_default_params
import indextranslator.llama.capi.llama_decode
import indextranslator.llama.capi.llama_free
import indextranslator.llama.capi.llama_get_embeddings_seq
import indextranslator.llama.capi.llama_get_memory
import indextranslator.llama.capi.llama_init_from_model
import indextranslator.llama.capi.llama_memory_clear
import indextranslator.llama.capi.llama_model_default_params
import indextranslator.llama.capi.llama_model_free
import indextranslator.llama.capi.llama_model_load_from_file
import indextranslator.llama.capi.llama_model_n_embd
import indextranslator.llama.capi.llama_n_batch
import indextranslator.llama.capi.llama_n_seq_max
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.convert
import kotlinx.cinterop.copy
import kotlinx.cinterop.get
import kotlinx.cinterop.readValue
import kotlinx.cinterop.set
import kotlinx.cinterop.useContents

/** Sequences in one [Embedder.encode] call. */
internal const val MAX_SEQUENCES = 16

/** The longest sequence it takes: LaBSE's 512 positions. */
internal const val MAX_SEQUENCE_TOKENS = 512

internal class Embedder private constructor(
    private var model: CPointer<llama_model>?,
    private var context: CPointer<llama_context>?,
    /** Floats per embedding. */
    val dimensions: Int,
) : Encoder,
    AutoCloseable {
    /** The first token's state of each sequence (token ids, [CLS] first), [dimensions] floats a row. */
    override fun encode(sequences: List<IntArray>): FloatArray {
        val ctx = checkNotNull(context) { "the model is freed" }
        val total = sequences.sumOf { it.size }
        val failure = { status: Int -> IllegalStateException("llama.cpp failed to embed (status $status)") }
        if (sequences.isEmpty() || sequences.size > llama_n_seq_max(ctx).toInt() ||
            total > llama_n_batch(ctx).toInt()
        ) {
            throw failure(-1)
        }
        val out = FloatArray(sequences.size * dimensions)
        val batch = llama_batch_init(total, 0, 1)
        try {
            val status = batch.useContents {
                var k = 0
                sequences.forEachIndexed { s, tokens ->
                    for (i in tokens.indices) {
                        token!![k] = tokens[i]
                        pos!![k] = i
                        n_seq_id!![k] = 1
                        seq_id!![k]!![0] = s
                        logits!![k] = 1
                        k++
                    }
                }
                n_tokens = total
                llama_get_memory(ctx)?.let { llama_memory_clear(it, true) }
                llama_decode(ctx, readValue())
            }
            if (status != 0) throw failure(status)
            sequences.indices.forEach { s ->
                val embedding = llama_get_embeddings_seq(ctx, s) ?: throw failure(-2)
                for (d in 0 until dimensions) out[s * dimensions + d] = embedding[d]
            }
        } finally {
            llama_batch_free(batch)
        }
        return out
    }

    override fun close() {
        context?.let(::llama_free)
        model?.let(::llama_model_free)
        context = null
        model = null
    }

    companion object {
        /** Loads the GGUF at `file` on the processor with `threads` threads; throws when it is not an encoder with `dimensions`. */
        fun load(file: String, threads: Int, dimensions: Int): Embedder {
            LlamaBackend.init()
            val model = llama_model_load_from_file(file, llama_model_default_params().copy { n_gpu_layers = 0 })
                ?: throw IllegalStateException("could not load $file")
            val n = llama_model_n_embd(model)
            if (n != dimensions) {
                llama_model_free(model)
                throw IllegalStateException("$file embeds in $n dimensions, not $dimensions")
            }
            // Processor only: without op_offload=false a large batch would borrow the GPU for the matrix products of
            // weights in memory.
            val batch = MAX_SEQUENCES * MAX_SEQUENCE_TOKENS
            val context = llama_init_from_model(
                model,
                llama_context_default_params().copy {
                    n_ctx = batch.convert()
                    n_batch = batch.convert()
                    n_ubatch = batch.convert()
                    n_seq_max = MAX_SEQUENCES.convert()
                    embeddings = true
                    pooling_type = LLAMA_POOLING_TYPE_CLS
                    op_offload = false
                    if (threads > 0) {
                        n_threads = threads
                        n_threads_batch = threads
                    }
                },
            )
            if (context == null) {
                llama_model_free(model)
                throw IllegalStateException("could not create a context for $file")
            }
            return Embedder(model, context, dimensions)
        }
    }
}
