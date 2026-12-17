// The models this server can run. Only one is loaded at a time (16 GiB of VRAM holds one 9B Q6_K with its long context,
// not two), so a request for another model swaps the engine.

package indextranslator.server.translation

import indextranslator.api.ModelKind

data class ModelSpec(
    /** Public identifier used in requests and responses. */
    val id: String,
    val label: String,
    /** File name inside the models directory. */
    val file: String,
    /**
     * [ModelKind.Chat]: free-form translation with glossary and constraints. [ModelKind.Document]: the NativeLong
     * checkpoint, fixed prompt templates for whole-document translation.
     */
    val kind: ModelKind,
    /** Directions a document model accepts, as `<source>-<target>` codes. */
    val directions: List<String>? = null,
    /**
     * The model translates the text in an image (through an mmproj file this server does not load: a request with an
     * image is checked as the Bun server checks it and then answers `503 image_unavailable`).
     */
    val takesImages: Boolean = false,
    /** The GGUF has an MTP layer, which drafts tokens for faster decoding where the GPU has room for it. */
    val mtp: Boolean = false,
)

object Models {
    val all: List<ModelSpec> = listOf(
        ModelSpec(
            id = "index-translate-9b",
            label = "Index-Translate-9B (Q6_K)",
            file = "Index-Translate-9B.Q6_K.gguf",
            kind = ModelKind.Chat,
            takesImages = true,
            mtp = true,
        ),
        ModelSpec(
            id = "index-nailong-9b",
            label = "Index-NativeLong-9B (Q6_K)",
            file = "Index-Nailong-9B.Q6_K.gguf",
            kind = ModelKind.Document,
            directions = DOCUMENT_DIRECTIONS,
        ),
    )

    fun find(id: String): ModelSpec? = all.firstOrNull { it.id == id }

    /** The spec of the configured default model; `Config` has refused an unknown id, so it exists. */
    fun default(id: String): ModelSpec = checkNotNull(find(id)) { "unknown default model \"$id\"" }
}
