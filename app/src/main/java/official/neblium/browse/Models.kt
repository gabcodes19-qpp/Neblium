package official.neblium.browse

import org.json.JSONArray
import org.json.JSONObject

enum class Platform(
    val key: String,
    val label: String,
    val tokenName: String,
    val domains: List<String>,
    val homeUrl: String,
    val required: Set<String>,
    val accent: Int
) {
    ROBLOX(
        "roblox", "Roblox", ".ROBLOSECURITY",
        listOf("roblox.com"), "https://www.roblox.com/home",
        setOf(".ROBLOSECURITY"), 0xFFE11D48.toInt()
    ),
    CURSOR(
        "cursor", "Cursor", "WorkosCursorSessionToken",
        listOf("cursor.com"), "https://cursor.com/dashboard",
        setOf("WorkosCursorSessionToken"), 0xFF22D3EE.toInt()
    ),
    NETFLIX(
        "netflix", "Netflix", "NetflixId",
        listOf("netflix.com"), "https://www.netflix.com/browse",
        setOf("NetflixId"), 0xFFE50914.toInt()
    ),
    CLAUDE(
        "claude", "Claude", "sessionKey",
        listOf("claude.ai"), "https://claude.ai/new",
        setOf("sessionKey"), 0xFFD97757.toInt()
    );

    val primaryDomain: String get() = domains.first()
    val hosts: List<String> get() = domains.flatMap { listOf(it, "www.$it") }.distinct()

    companion object {
        fun of(key: String?): Platform =
            Platform.entries.firstOrNull { it.key == key } ?: ROBLOX
    }
}

data class CookieItem(
    val name: String,
    val value: String,
    val domain: String = "",
    val path: String = "/",
    val secure: Boolean = true,
    val expires: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("value", value)
        put("domain", domain)
        put("path", path)
        put("secure", secure)
        put("expires", expires)
    }

    companion object {
        fun fromJson(obj: JSONObject): CookieItem? {
            val name = obj.optString("name").trim()
            val value = obj.optString("value")
            if (name.isEmpty() || value.isEmpty()) return null
            return CookieItem(
                name = name,
                value = value,
                domain = obj.optString("domain"),
                path = obj.optString("path", "/").ifBlank { "/" },
                secure = obj.optBoolean("secure", true),
                expires = obj.optLong("expires", 0L)
            )
        }
    }
}

data class ParsedCookies(
    val platform: Platform,
    val cookies: List<CookieItem>,
    val source: String
) {
    fun header(): String = cookies.joinToString("; ") { "${it.name}=${it.value}" }
    fun hasRequired(): Boolean = cookies.any { it.name in platform.required }
    fun token(): String = cookies.firstOrNull { it.name == platform.tokenName }?.value ?: ""
}

enum class CheckStatus(val label: String, val color: Int, val rank: Int) {
    HIT("HIT", 0xFF22C55E.toInt(), 0),
    FREE("FREE", 0xFF38BDF8.toInt(), 1),
    ERROR("ERROR", 0xFFA855F7.toInt(), 2),
    DEAD("DEAD", 0xFFEF4444.toInt(), 3),
    EMPTY("INVALID", 0xFFF59E0B.toInt(), 4)
}

data class CheckResult(
    val platform: Platform,
    val file: String,
    val status: CheckStatus,
    val title: String,
    val subtitle: String = "",
    val details: List<Pair<String, String>> = emptyList(),
    val cookies: List<CookieItem> = emptyList(),
    val note: String = "",
    val paid: Boolean = false,
    val checkedAt: Long = System.currentTimeMillis(),
    val session: Int = 0,
    val plan: String = "",
    val price: String = "",
    val renews: String = "",
    val accountStatus: String = ""
) {
    val cookieHeader: String get() = cookies.joinToString("; ") { "${it.name}=${it.value}" }
    val isUsable: Boolean get() = status == CheckStatus.HIT || status == CheckStatus.FREE
}

data class ActiveCookie(
    val platform: Platform,
    val title: String,
    val subtitle: String,
    val cookies: List<CookieItem>,
    val setAt: Long = System.currentTimeMillis(),
    val session: Int = 0,
    val plan: String = ""
) {
    fun toJson(): JSONObject {
        val array = JSONArray()
        cookies.forEach { array.put(it.toJson()) }
        return JSONObject().apply {
            put("platform", platform.key)
            put("title", title)
            put("subtitle", subtitle)
            put("setAt", setAt)
            put("session", session)
            put("plan", plan)
            put("cookies", array)
        }
    }

    companion object {
        fun fromJson(raw: String?): ActiveCookie? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(raw)
                val platform = Platform.of(obj.optString("platform"))
                val array = obj.optJSONArray("cookies") ?: return null
                val list = mutableListOf<CookieItem>()
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { item ->
                        CookieItem.fromJson(item)?.let(list::add)
                    }
                }
                if (list.isEmpty()) return null
                ActiveCookie(
                    platform = platform,
                    title = obj.optString("title").ifBlank { platform.label },
                    subtitle = obj.optString("subtitle"),
                    cookies = list,
                    setAt = obj.optLong("setAt", System.currentTimeMillis()),
                    session = obj.optInt("session", 0),
                    plan = obj.optString("plan")
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
