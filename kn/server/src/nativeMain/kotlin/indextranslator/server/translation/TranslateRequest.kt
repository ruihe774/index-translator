// The body of POST /translate and POST /tokenize, checked field by field: a bad field is an `invalid_request` naming it
// (docs/openapi.yaml). The checks and their order are those of the Bun server's parseTranslateRequest.

package indextranslator.server.translation

import indextranslator.api.ErrorCode
import indextranslator.api.ErrorDetails
import indextranslator.api.ModelKind
import indextranslator.core.ApiException
import indextranslator.core.invalid
import indextranslator.core.optionalBoolean
import indextranslator.core.optionalString
import indextranslator.core.optionalStringList
import indextranslator.core.optionalStringMap
import indextranslator.core.present
import indextranslator.core.requiredString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Largest image file (this server does not read images, but its limits are the API's). */
const val MAX_IMAGE_BYTES: Long = 8L * 1024 * 1024

/** Longest `image` string: the largest image in base64, with room for a data URL's head. */
val MAX_IMAGE_CHARS: Long = (MAX_IMAGE_BYTES + 2) / 3 * 4 + 64

class TranslateRequest(
    val prompt: PromptInput,
    val model: ModelSpec,
    /** The body carried a (well-formed) `image`; this server cannot read it. */
    val hasImage: Boolean,
    val maxOutputTokens: Long?,
    val stream: Boolean,
    /** SSE only: the translation survives a dropped connection and can be picked up again. */
    val resumable: Boolean,
) {
    /** The text of the user message. */
    val promptText: String
        get() = if (model.kind == ModelKind.Document) {
            buildDocumentPrompt(documentDirection(prompt).code, prompt.text)
        } else {
            buildPrompt(prompt)
        }
}

/** The length of the body's `image` string, which does not count towards the body limit. */
fun imageLength(body: JsonObject): Long =
    (body["image"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.length?.toLong() ?: 0

/** The `image` field: base64, bare or as a `data:` URL. Whether it is a decodable picture is not checked here. */
@OptIn(ExperimentalEncodingApi::class)
private fun hasImage(body: JsonObject): Boolean {
    val value = body.present("image") ?: return false
    val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
        ?: throw invalid("image must be a base64 string or a data: URL", "image")
    if (text.length > MAX_IMAGE_CHARS) {
        throw ApiException(
            413,
            ErrorCode.ImageTooLarge,
            "the image is larger than $MAX_IMAGE_BYTES bytes",
            ErrorDetails(field = "image", maxImageBytes = MAX_IMAGE_BYTES),
        )
    }
    val base64 = if (text.startsWith("data:")) text.substring(text.indexOf(',') + 1) else text
    val bytes = try {
        // ASCII white space is ignored, as JavaScript's Uint8Array.fromBase64 does
        Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(
            base64.filterNot {
                it in
                    " \t\n\r\u000C"
            },
        )
    } catch (_: IllegalArgumentException) {
        throw invalid("image must be a base64 string or a data: URL", "image")
    }
    if (bytes.isEmpty()) throw invalid("image must be a base64 string or a data: URL", "image")
    return true
}

/** `max_output_tokens`: a positive integer, which may be larger than an Int. */
private fun maxOutputTokens(body: JsonObject): Long? {
    val value = body.present("max_output_tokens") ?: return null
    val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
    if (number == null || number != kotlin.math.floor(number) || number < 1) {
        throw invalid("max_output_tokens must be a positive integer", "max_output_tokens")
    }
    return number.toLong()
}

fun parseTranslateRequest(body: JsonObject, defaultModel: String): TranslateRequest {
    val image = hasImage(body)
    val text = if (image) {
        body.optionalString("text").orEmpty()
    } else {
        body.requiredString("text")
    }
    val targetLang = body.optionalString("target_lang", 64)
    if (targetLang == null ||
        targetLang.isBlank()
    ) {
        throw invalid("target_lang must be a non-empty string", "target_lang")
    }

    val modelId = body.optionalString("model", 64) ?: defaultModel
    val model = Models.find(modelId) ?: throw invalid("unknown model \"$modelId\"; see GET /api/v1/models", "model")

    val glossary = body.optionalStringMap("glossary", "an object mapping source terms to target terms")
    val maxOutput = maxOutputTokens(body)
    val stream = body.optionalBoolean("stream")
    val resumable = body.optionalBoolean("resumable")

    val request = TranslateRequest(
        prompt = PromptInput(
            text = text,
            targetLang = targetLang,
            sourceLang = body.optionalString("source_lang", 64),
            glossary = glossary,
            hardConstraints = body.optionalStringList("hard_constraints"),
            softConstraints = body.optionalStringList("soft_constraints"),
            genre = body.optionalString("genre", 64),
        ),
        model = model,
        hasImage = image,
        maxOutputTokens = maxOutput,
        stream = stream == true,
        resumable = resumable == true,
    )
    if (request.resumable && !request.stream) throw invalid("resumable requires stream: true", "resumable")
    if (image) {
        if (!model.takesImages) throw invalid("image is not supported by ${model.id}", "image")
        if (!request.prompt.genre.isNullOrEmpty()) throw invalid("genre is not supported with an image", "genre")
    }
    if (model.kind == ModelKind.Document) checkDocumentRequest(request)
    return request
}

/** The languages of a document request, as the fixed directions name them. */
private class Direction(val source: String, val target: String) {
    /** `zh-en`, as [DOCUMENT_DIRECTIONS] lists it. */
    val code: String get() = "$source-$target"
}

/** Only valid once [hasSourceLang] holds, as after [checkDocumentRequest]. */
private fun documentDirection(prompt: PromptInput) =
    Direction(prompt.sourceLang!!.jsTrim().lowercase(), prompt.targetLang.jsTrim().lowercase())

/** The document model takes a whole text in one of its fixed directions and nothing else. */
private fun checkDocumentRequest(request: TranslateRequest) {
    val prompt = request.prompt
    val id = request.model.id
    if (!hasSourceLang(prompt.sourceLang)) throw invalid("source_lang is required by $id", "source_lang")
    val direction = documentDirection(prompt)
    if (direction.code !in DOCUMENT_DIRECTIONS) {
        throw ApiException(
            400,
            ErrorCode.UnsupportedLanguagePair,
            "$id does not translate ${direction.source} to ${direction.target}",
            ErrorDetails(field = "target_lang", supported = DOCUMENT_DIRECTIONS),
        )
    }
    val unsupported = when {
        !prompt.glossary.isNullOrEmpty() -> "glossary"
        !prompt.hardConstraints.isNullOrEmpty() -> "hard_constraints"
        !prompt.softConstraints.isNullOrEmpty() -> "soft_constraints"
        prompt.genre != null -> "genre"
        else -> null
    }
    unsupported?.let { throw invalid("$it is not supported by $id", it) }
}
