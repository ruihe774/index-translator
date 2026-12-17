// Who may call /api/v1: the `Host` header (against DNS rebinding) and a browser's `Origin` (against other web pages).
// Patterns are parsed once, at startup; one that could never match fails it.
//
// Hosts: `name`, `*.name`, either with `:port`. Origins: `scheme://name[:port]` or `scheme://*.name[:port]`.
// A bare `*` is refused in both: it would turn the protection off.

package indextranslator.core

import io.ktor.http.URLBuilder
import io.ktor.http.URLParserException
import io.ktor.http.Url
import io.ktor.http.takeFrom

private val NAME_CHARS = Regex("""^[^\s/?#@*\\]+$""")
private val HOST_PORT = Regex("""^(\[[^\]]*]|[^:]*)(?::(\d+))?$""")
private val ORIGIN = Regex("""^(https?)://(\*\.)?(.+?)/*$""", RegexOption.IGNORE_CASE)

/** A host name or address as a URL holds it, lowercase, IPv6 without brackets; null when it is not one. */
private fun canonicalName(name: String): String? {
    if (name.isEmpty()) return null
    val bracketed = if (':' in name && !name.startsWith("[")) "[$name]" else name
    return try {
        Url("http://$bracketed/").host.lowercase().removeSurrounding("[", "]").takeIf { it.isNotEmpty() }
    } catch (_: URLParserException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}

/** An IPv4 or IPv6 address, which has no subdomains. */
private fun isIpName(name: String) = ':' in name || name.all { it.isDigit() || it == '.' }

/** "name", "name:port" or "[v6]:port" (an unbracketed IPv6 address has no port). */
private fun splitHostPort(value: String): Pair<String, Int?>? {
    if (value.count { it == ':' } > 1 && !value.startsWith("[")) return value to null
    val m = HOST_PORT.matchEntire(value) ?: return null
    // A port past Int's range is a port above 65535 all the same, not no port
    return m.groupValues[1] to m.groups[2]?.value?.let { it.toIntOrNull() ?: Int.MAX_VALUE }
}

/** `*.name` matches any subdomain of `name` at any depth, not `name` itself. */
private fun nameMatches(name: String, wildcard: Boolean, host: String) =
    if (wildcard) host.length > name.length + 1 && host.endsWith(".$name") else host == name

private fun fail(setting: String, entry: String, why: String): Nothing =
    throw ConfigException("$setting: \"$entry\" $why")

data class HostRule(val name: String, val wildcard: Boolean, val port: Int?) {
    fun matches(host: String, port: Int?) =
        nameMatches(name, wildcard, host) && (this.port == null || this.port == port)

    companion object {
        fun exact(name: String) = HostRule(name.lowercase().removeSurrounding("[", "]"), wildcard = false, port = null)

        fun parse(entry: String): HostRule {
            val setting = "ALLOWED_HOSTS"
            val value = entry.trim().lowercase()
            if (value == "*") fail(setting, entry, "would allow every host name; list names, or `*.example.com`")
            if ("/" in value) {
                fail(
                    setting,
                    entry,
                    "must be a host name (`app.example.com`); origins with a scheme go to ALLOWED_ORIGINS",
                )
            }
            val wildcard = value.startsWith("*.")
            val (rawName, port) = splitHostPort(if (wildcard) value.drop(2) else value)
                ?.takeIf { (n, _) -> n.isNotEmpty() && NAME_CHARS.matches(n) }
                ?: fail(setting, entry, "is not a host name; use `name`, `name:port` or `*.name`")
            val name = canonicalName(rawName) ?: fail(setting, entry, "is not a valid host name")
            if (wildcard &&
                isIpName(name)
            ) {
                fail(setting, entry, "puts a wildcard on an IP address, which has no subdomains")
            }
            if (port != null && port > 65_535) fail(setting, entry, "has a port above 65535")
            return HostRule(name, wildcard, port)
        }
    }
}

data class OriginRule(val protocol: String, val name: String, val wildcard: Boolean, val port: Int) {
    companion object {
        fun parse(entry: String): OriginRule {
            val setting = "ALLOWED_ORIGINS"
            val value = entry.trim()
            if (value ==
                "*"
            ) {
                fail(
                    setting,
                    entry,
                    "would let every web page call the API; list origins, or `https://*.example.com`",
                )
            }
            val m = ORIGIN.matchEntire(value)
                ?: fail(
                    setting,
                    entry,
                    "must be an origin such as `https://app.example.com` or `https://*.example.com`",
                )
            val rest = m.groupValues[3]
            if (!NAME_CHARS.matches(rest)) fail(setting, entry, "must be scheme, host and port only, without a path")
            val url =
                parseUrl("${m.groupValues[1].lowercase()}://$rest") ?: fail(setting, entry, "is not a valid origin")
            val name = url.host.lowercase().removeSurrounding("[", "]")
            val wildcard = m.groups[2] != null
            if (wildcard &&
                isIpName(name)
            ) {
                fail(setting, entry, "puts a wildcard on an IP address, which has no subdomains")
            }
            return OriginRule(url.protocol.name, name, wildcard, url.port)
        }
    }
}

private fun parseUrl(text: String): Url? = try {
    URLBuilder().takeFrom(text).build().takeIf { it.host.isNotEmpty() }
} catch (_: URLParserException) {
    null
} catch (_: IllegalArgumentException) {
    null
}

/** The host rules a server on `host` accepts: loopback, its own address, and ALLOWED_HOSTS. */
fun hostRules(host: String, allowed: List<HostRule>): List<HostRule> =
    listOf("localhost", "127.0.0.1", "::1", host).map(HostRule::exact) + allowed

/** Whether a `Host` header value (`name`, `name:port`, `[v6]:port`) is one of `rules`. */
fun hostAllowed(rules: List<HostRule>, header: String): Boolean {
    val (rawName, port) = splitHostPort(header.trim().lowercase()) ?: return false
    val host = canonicalName(rawName) ?: return false
    return rules.any { it.matches(host, port) }
}

/** Whether an `Origin` header value is one of `rules`; "null" and non-web origins never are. */
fun originAllowed(rules: List<OriginRule>, origin: String): Boolean {
    val url = parseUrl(origin) ?: return false
    val host = url.host.lowercase().removeSurrounding("[", "]")
    return rules.any {
        it.protocol == url.protocol.name && it.port == url.port &&
            nameMatches(it.name, it.wildcard, host)
    }
}

/** Whether `origin` is the page's own: the same host (and port) as the `Host` header. */
fun sameOrigin(origin: String, hostHeader: String): Boolean {
    val url = parseUrl(origin) ?: return false
    val (rawName, port) = splitHostPort(hostHeader.trim().lowercase()) ?: return false
    return url.host.lowercase().removeSurrounding("[", "]") == canonicalName(rawName) &&
        url.port == (port ?: url.protocol.defaultPort)
}
