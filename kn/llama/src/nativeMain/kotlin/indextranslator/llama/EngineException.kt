// The engine's failure. The server reports it as `502 engine_error`.

package indextranslator.llama

/** The engine could not load a model or generate; a failed load is attempted again by the next request. */
open class EngineException(message: String, cause: Throwable? = null) : Exception(message, cause)
