// Multi-token prediction (MTP): the model's own MTP layer drafts the next tokens, and one decode of the target checks
// them all. Greedy, one sequence, one MTP layer (Qwen3.5); ported from common/speculative.cpp (draft-mtp) and the
// server's verification in tools/server/server-context.cpp. The MTP layer reads, for each token, the hidden state the
// target computed for the token before it; those come from llama_get_embeddings_nextn and its _ith.

package indextranslator.llama

import cnames.structs.llama_batch_ext
import cnames.structs.llama_context
import cnames.structs.llama_model
import indextranslator.llama.capi.LLAMA_CONTEXT_TYPE_MTP
import indextranslator.llama.capi.llama_batch_ext_add_token
import indextranslator.llama.capi.llama_batch_ext_clear
import indextranslator.llama.capi.llama_batch_ext_free
import indextranslator.llama.capi.llama_batch_ext_init
import indextranslator.llama.capi.llama_batch_ext_set_embd_state
import indextranslator.llama.capi.llama_batch_ext_set_output_logits
import indextranslator.llama.capi.llama_batch_ext_set_pos
import indextranslator.llama.capi.llama_context_default_params
import indextranslator.llama.capi.llama_embd
import indextranslator.llama.capi.llama_free
import indextranslator.llama.capi.llama_get_embeddings_nextn
import indextranslator.llama.capi.llama_get_embeddings_nextn_ith
import indextranslator.llama.capi.llama_get_memory
import indextranslator.llama.capi.llama_init_from_model
import indextranslator.llama.capi.llama_memory_clear
import indextranslator.llama.capi.llama_memory_seq_rm
import indextranslator.llama.capi.llama_model_n_embd_out
import indextranslator.llama.capi.llama_model_n_layer_nextn
import indextranslator.llama.capi.llama_process
import indextranslator.llama.capi.llama_process_type.LLAMA_PROCESS_TYPE_DECODE
import indextranslator.llama.capi.llama_sampler
import indextranslator.llama.capi.llama_sampler_free
import indextranslator.llama.capi.llama_sampler_init_greedy
import indextranslator.llama.capi.llama_sampler_sample
import indextranslator.llama.capi.llama_set_embeddings_nextn
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.cValue
import kotlinx.cinterop.cValuesOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.copy
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import platform.posix.memcpy
import platform.posix.memset

internal class MtpDrafter private constructor(
    private val target: CPointer<llama_context>,
    private val targetBatch: DecodeBatch,
    /** A context of type MTP on the same model: the MTP layer with its own KV cache. */
    private val draft: CPointer<llama_context>,
    private val batch: CPointer<llama_batch_ext>,
    private val greedy: CPointer<llama_sampler>,
    private val nEmbd: Int,
    /** Most tokens one step drafts; `rows` has room for one more row than that. */
    private val maxDraft: Int,
) : AutoCloseable {
    /** The target's hidden state for the last token it has evaluated, which goes with the next token. */
    private val pending: CPointer<FloatVar> = nativeHeap.allocArray<FloatVar>(nEmbd).also {
        memset(
            it,
            0,
            nEmbd.toULong() * 4u,
        )
    }

    /** The target's hidden states for the tokens of the last verification. */
    private val rows: CPointer<FloatVar> = nativeHeap.allocArray<FloatVar>((maxDraft + 1) * nEmbd)
    private val rowBytes = nEmbd.toULong() * 4u

    /** Empties the MTP layer's cache for a new prompt (the target's is cleared by the caller). */
    fun reset() {
        llama_memory_clear(llama_get_memory(draft), true)
        memset(pending, 0, rowBytes)
    }

    private fun CPointer<FloatVar>.row(i: Int): CPointer<FloatVar> = checkNotNull(this + i.toLong() * nEmbd)

    private fun embd(data: CPointer<FloatVar>) = cValue<llama_embd> {
        this.data = data
        n_rows = 1.convert()
        n_embd = nEmbd.convert()
    }

    /**
     * Feeds the MTP layer the `n` tokens (from `from` in `tokens`) the target has just decoded at positions `position`
     * on, each with the target's state for the token before it. `keepRows`, when not null, is where the target's states
     * for the `n` tokens (at most maxDraft + 1) are also copied to. Returns llama_process's status.
     */
    private fun catchUp(tokens: IntArray, from: Int, n: Int, position: Int, keepRows: CPointer<FloatVar>?): Int {
        val h = llama_get_embeddings_nextn(target)
        if (h == null || n < 1) return -1
        llama_batch_ext_clear(batch)
        for (i in 0 until n) {
            val idx = llama_batch_ext_add_token(batch, 0, tokens[from + i])
            val state = embd(if (i == 0) pending else h.row(i - 1))
            if (idx < 0 || !llama_batch_ext_set_pos(batch, idx, cValuesOf(position + i)) ||
                !llama_batch_ext_set_embd_state(batch, idx, state)
            ) {
                return -1
            }
        }
        val status = llama_process(draft, LLAMA_PROCESS_TYPE_DECODE, batch)
        if (status != 0) return status
        memcpy(pending, h.row(n - 1), rowBytes)
        if (keepRows != null) memcpy(keepRows, h, n.toULong() * rowBytes)
        return 0
    }

    /** After the target decoded the `n` prompt tokens at positions `position` on. */
    fun catchUp(tokens: IntArray, from: Int, n: Int, position: Int): Int = catchUp(tokens, from, n, position, null)

    /**
     * One step after `last`, the token the target chose at position `position` that is not decoded yet: drafts
     * `nDraft` tokens (at most maxDraft; 0 only decodes `last`), decodes `last` and the drafts with the target and
     * keeps the drafts it would have chosen itself. Writes the target's choices to `out` (nDraft + 1 room): the token
     * after `last`, then one more for each draft kept. Returns how many, or -1 on failure. The contexts end after
     * `last` and the kept drafts, so the next step starts at `position` + the count with `out`'s last token.
     */
    fun step(sampler: CPointer<llama_sampler>, last: Int, position: Int, draftCount: Int, out: IntArray): Int {
        val nDraft = draftCount.coerceIn(0, maxDraft)
        val memTarget = llama_get_memory(target)
        val memDraft = llama_get_memory(draft)

        // `tokens`: `last`, then the drafts. Each draft decodes the token before it with the state the MTP layer itself
        // output for that one (the first: the target's).
        val tokens = IntArray(nDraft + 1)
        tokens[0] = last
        var state: CPointer<FloatVar> = pending
        for (i in 0 until nDraft) {
            llama_batch_ext_clear(batch)
            val idx = llama_batch_ext_add_token(batch, 0, tokens[i])
            if (idx < 0 || !llama_batch_ext_set_pos(batch, idx, cValuesOf(position + i)) ||
                !llama_batch_ext_set_output_logits(batch, idx, true) ||
                !llama_batch_ext_set_embd_state(batch, idx, embd(state))
            ) {
                return -1
            }
            if (llama_process(draft, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) return -1
            tokens[i + 1] = llama_sampler_sample(greedy, draft, idx)
            state = llama_get_embeddings_nextn_ith(draft, idx) ?: return -1
        }
        // The drafts leave the MTP layer's cache: catching up after the verification writes it again
        if (nDraft > 0 && !llama_memory_seq_rm(memDraft, 0, position, -1)) return -1

        val n = nDraft + 1
        if (targetBatch.decode(tokens, 0, n, position, allLogits = true) != 0 ||
            catchUp(tokens, 0, n, position, rows) != 0
        ) {
            return -1
        }

        // The target's choice after each token; a draft is kept while it is what the target chose
        var kept = 0
        while (true) {
            out[kept] = llama_sampler_sample(sampler, target, kept)
            if (kept == nDraft || out[kept] != tokens[kept + 1]) break
            kept++
        }
        memcpy(pending, rows.row(kept), rowBytes)
        // Drop the drafts after the kept ones; the recurrent layers can (n_rs_seq), the KV caches always
        if (kept < nDraft) {
            if (!llama_memory_seq_rm(memTarget, 0, position + kept + 1, -1) ||
                !llama_memory_seq_rm(memDraft, 0, position + kept + 1, -1)
            ) {
                return -1
            }
        }
        return kept + 1
    }

    override fun close() {
        llama_batch_ext_free(batch)
        llama_sampler_free(greedy)
        llama_free(draft)
        nativeHeap.free(pending.rawValue)
        nativeHeap.free(rows.rawValue)
    }

    companion object {
        /**
         * The MTP drafter for `target`, a context of `model` loaded with its MTP layers and created with n_rs_seq of
         * `maxDraft`, the most tokens one step may draft. Null when the model has no MTP layer or something cannot be
         * created. Closed before `target` is freed.
         */
        fun create(
            model: CPointer<llama_model>,
            target: CPointer<llama_context>,
            targetBatch: DecodeBatch,
            ctxSize: Int,
            threads: Int,
            maxDraft: Int,
        ): MtpDrafter? {
            if (llama_model_n_layer_nextn(model) < 1 || maxDraft < 1) return null
            val draft = llama_init_from_model(
                model,
                llama_context_default_params().copy {
                    ctx_type = LLAMA_CONTEXT_TYPE_MTP
                    n_ctx = ctxSize.convert()
                    n_batch = BATCH_SIZE.convert()
                    n_seq_max = 1.convert()
                    // A draft has one output and catching up none: logits for a whole batch would reserve
                    // n_batch * n_vocab floats (half a GiB on Vulkan) for nothing.
                    n_outputs_max = 1.convert()
                    if (threads > 0) {
                        n_threads = threads
                        n_threads_batch = threads
                    }
                },
            ) ?: return null
            var batch: CPointer<llama_batch_ext>? = null
            var greedy: CPointer<llama_sampler>? = null
            try {
                batch = llama_batch_ext_init(draft)
                greedy = llama_sampler_init_greedy()
                if (batch == null ||
                    greedy == null
                ) {
                    throw EngineException("could not create the MTP layer's batch or sampler")
                }
                // The target's state for every token of a batch, the MTP layer's only for the ones with logits
                llama_set_embeddings_nextn(target, true, false)
                llama_set_embeddings_nextn(draft, true, true)
                return MtpDrafter(target, targetBatch, draft, batch, greedy, llama_model_n_embd_out(model), maxDraft)
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                // Frees what was created; only an EngineException means no drafting, the rest is rethrown
                batch?.let(::llama_batch_ext_free)
                greedy?.let(::llama_sampler_free)
                llama_free(draft)
                // Only a failed allocation is an error; a missing piece just means no drafting, as before
                if (e is EngineException) return null
                throw e
            }
        }
    }
}
