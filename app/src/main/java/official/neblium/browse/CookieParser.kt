package official.neblium.browse

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Parses the cookie formats people actually export:
 *  - Netscape cookies.txt (including Chrome's #HttpOnly_ lines)
 *  - EditThisCookie / Cookie-Editor JSON arrays
 *  - JSON dictionaries of name -> value
 *  - raw "Cookie:" headers
 *  - a bare session token
 */
object CookieParser {

    private val TOKEN_RE = Regex("^[A-Za-z0-9_\\-.,%+/=:|~]+$")
    private val COOKIE_NAME_RE = Regex("^[A-Za-z0-9_.\\-]+$")
    private val META_KEYS = setOf(
        "url", "domain", "host", "hostOnly", "path", "expirationDate", "expires",
        "secure", "httpOnly", "sameSite", "source", "version", "storeId", "id"
    )

    fun parse(raw: String, source: String, platform: Platform): ParsedCookies {
        val text = raw.replace("\uFEFF", "").trim()
        if (text.isEmpty()) return ParsedCookies(platform, emptyList(), source)

        var items: List<CookieItem> = emptyList()
        if (text.startsWith("[") || text.startsWith("{")) {
            items = parseJson(text, platform)
        }
        if (items.isEmpty() && text.contains('\t')) {
            items = parseNetscape(text, platform)
        }
        if (items.isEmpty()) {
            items = parseRawToken(text, platform)
        }
        if (items.isEmpty()) {
            items = parseHeader(text, platform)
        }
        return ParsedCookies(platform, normalize(items, platform), source)
    }

    // ---------------------------------------------------------------- JSON

    private fun parseJson(text: String, platform: Platform): List<CookieItem> {
        return try {
            val trimmed = text.trim()
            if (trimmed.startsWith("[")) {
                fromArray(JSONArray(trimmed), platform)
            } else {
                val obj = JSONObject(trimmed)
                when {
                    obj.has("cookies") -> fromArray(obj.optJSONArray("cookies") ?: JSONArray(), platform)
                    obj.has("data") && obj.optJSONArray("data") != null ->
                        fromArray(obj.getJSONArray("data"), platform)
                    obj.has("name") && obj.has("value") ->
                        listOfNotNull(itemFromJson(obj, platform))
                    else -> fromMap(obj, platform)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fromArray(array: JSONArray, platform: Platform): List<CookieItem> {
        val out = mutableListOf<CookieItem>()
        for (i in 0 until array.length()) {
            when (val value = array.opt(i)) {
                is JSONObject -> itemFromJson(value, platform)?.let(out::add)
                is JSONArray -> out.addAll(fromArray(value, platform))
            }
        }
        return out
    }

    private fun fromMap(obj: JSONObject, platform: Platform): List<CookieItem> {
        val out = mutableListOf<CookieItem>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key in META_KEYS) continue
            val value = obj.opt(key)
            if (value is String && value.isNotBlank() && value != "null") {
                out.add(CookieItem(key, value, platform.primaryDomain))
            } else if (value is Number || value is Boolean) {
                out.add(CookieItem(key, value.toString(), platform.primaryDomain))
            }
        }
        return out
    }

    private fun itemFromJson(obj: JSONObject, platform: Platform): CookieItem? {
        val name = obj.optString("name").trim()
        val value = obj.optString("value")
        if (name.isEmpty() || value.isEmpty() || value == "null") return null
        val domain = obj.optString("domain").ifBlank { obj.optString("host") }
        val expires = when {
            obj.has("expirationDate") -> obj.optLong("expirationDate", 0L)
            obj.has("expires") -> obj.optLong("expires", 0L)
            else -> 0L
        }
        return CookieItem(
            name = name,
            value = value,
            domain = domain,
            path = obj.optString("path", "/").ifBlank { "/" },
            secure = obj.optBoolean("secure", true),
            expires = expires
        )
    }

    // ------------------------------------------------------------ Netscape

    private fun parseNetscape(text: String, platform: Platform): List<CookieItem> {
        val out = mutableListOf<CookieItem>()
        for (rawLine in text.lineSequence()) {
            var line = rawLine.trimEnd('\r')
            if (line.isBlank()) continue
            if (line.startsWith("#HttpOnly_")) {
                line = line.removePrefix("#HttpOnly_")
            } else if (line.startsWith("#")) {
                continue
            }
            val parts = line.split('\t', limit = 7)
            if (parts.size >= 7) {
                out.add(
                    CookieItem(
                        name = parts[5].trim(),
                        value = parts[6],
                        domain = parts[0].trim(),
                        path = parts[2].trim().ifBlank { "/" },
                        secure = parts[3].trim().equals("TRUE", true),
                        expires = parts[4].trim().toLongOrNull() ?: 0L
                    )
                )
            } else if (parts.size == 6) {
                // Slightly truncated exports exist; last field is name=value.
                val split = parts[5].split('=', limit = 2)
                if (split.size == 2) {
                    out.add(
                        CookieItem(
                            name = split[0].trim(),
                            value = split[1],
                            domain = parts[0].trim(),
                            path = parts[2].trim().ifBlank { "/" },
                            secure = parts[3].trim().equals("TRUE", true),
                            expires = parts[4].trim().toLongOrNull() ?: 0L
                        )
                    )
                }
            }
        }
        return out
    }

    // -------------------------------------------------------------- header

    private fun parseHeader(text: String, platform: Platform): List<CookieItem> {
        var body = text.trim()
        if (body.startsWith("Cookie:", ignoreCase = true)) {
            body = body.substringAfter(':').trim()
        }
        if (body.length >= 2 &&
            ((body.startsWith("\"") && body.endsWith("\"")) ||
                    (body.startsWith("'") && body.endsWith("'")))
        ) {
            body = body.substring(1, body.length - 1)
        }

        val out = mutableListOf<CookieItem>()
        for (line in body.lines()) {
            val clean = line.trim().removeSuffix(";").trim()
            if (clean.isEmpty()) continue
            for (piece in clean.split(';')) {
                val pair = piece.trim()
                if (pair.isEmpty()) continue
                val split = pair.split('=', limit = 2)
                if (split.size != 2) continue
                val name = split[0].trim()
                val value = split[1].trim()
                if (name.isEmpty() || value.isEmpty()) continue
                if (name.length > 64 || !COOKIE_NAME_RE.matches(name)) continue
                out.add(CookieItem(name, value, platform.primaryDomain))
            }
        }
        return out
    }

    // ----------------------------------------------------------- raw token

    private fun parseRawToken(text: String, platform: Platform): List<CookieItem> {
        if (text.lineSequence().count { it.isNotBlank() } != 1) return emptyList()
        val line = text.trim()
        if (line.contains(' ') || line.contains('\t') || line.contains(';')) return emptyList()
        if (line.length < 10 || !TOKEN_RE.matches(line)) return emptyList()
        val eq = line.indexOf('=')
        if (eq >= 0) {
            val name = line.substring(0, eq)
            if (name in knownNames(platform)) return emptyList()
            // A raw token may only carry base64 padding at the very end.
            if (!line.substring(eq).all { it == '=' }) return emptyList()
        }
        return listOf(CookieItem(platform.tokenName, line, platform.primaryDomain))
    }

    // ------------------------------------------------------------ normalize

    private fun normalize(items: List<CookieItem>, platform: Platform): List<CookieItem> {
        val known = knownNames(platform)
        val unique = LinkedHashMap<String, CookieItem>()
        for (raw in items) {
            var name = raw.name.trim()
            if (name.startsWith("#HttpOnly_")) name = name.removePrefix("#HttpOnly_")
            var value = raw.value.trim()
            if (name.isEmpty() || value.isEmpty() || value == "null") continue
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1)
            }
            if (value.isEmpty()) continue

            val domain = raw.domain.trim().lowercase(Locale.US)
                .removePrefix("#httponly_")
                .removePrefix("http://")
                .removePrefix("https://")
                .substringBefore('/')
            val domainMatches = domain.isNotEmpty() && platform.domains.any { base ->
                domain == base || domain.endsWith(".$base")
            }
            val nameMatches = name in known
            if (!domainMatches && !nameMatches) continue
            if (domain.isEmpty() && !nameMatches) continue

            unique.putIfAbsent(
                name,
                raw.copy(
                    name = name,
                    value = value,
                    domain = domain.ifEmpty { platform.primaryDomain },
                    path = raw.path.ifBlank { "/" }
                )
            )
        }
        return unique.values.toList()
    }

    private fun knownNames(platform: Platform): Set<String> = when (platform) {
        Platform.ROBLOX -> setOf(
            ".ROBLOSECURITY", "RBXSessionTracker", "RBXcb", "RBXSource", "GuestData"
        )
        Platform.CURSOR -> setOf(
            "WorkosCursorSessionToken", "workos_id", "cursor-web-target-synced-user",
            "access-token", "__cf_bm", "__wuid", "__kduid", "_dd_s", "__recent_auth"
        )
        Platform.NETFLIX -> setOf(
            "NetflixId", "SecureNetflixId", "nfvdid", "memclid",
            "OptanonConsent", "profilesNewSession"
        )
        Platform.CLAUDE -> setOf(
            "sessionKey", "sessionKeyLC", "lastActiveOrg", "__ssid",
            "cf_clearance", "anthropic-device-id"
        )
    }
}
