// What a request's `Accept` header says about one media type of the speech answer.

package indextranslator.audio

private val DECIMAL = Regex("[0-9]+(\\.[0-9]*)?|\\.[0-9]+")

/**
 * The weight a header gives `type`, 0 when it does not name it or gives it no weight. Only a range that names the
 * type counts: a bare star and an audio wildcard are answered with WAV, which every client can play.
 */
fun acceptWeight(accept: String?, type: String): Double {
    for (range in accept.orEmpty().split(',')) {
        val parts = range.split(';').map { it.trim().lowercase() }
        if (parts[0] != type) continue
        val q = parts.drop(1).firstOrNull { it.startsWith("q=") } ?: return 1.0
        // JavaScript's Number("") is 0 and Number("x") NaN, both "no weight" here; only a plain decimal is a weight
        val text = q.substring(2)
        if (!DECIMAL.matches(text)) return 0.0
        return (text.toDoubleOrNull() ?: 0.0).coerceIn(0.0, 1.0)
    }
    return 0.0
}
