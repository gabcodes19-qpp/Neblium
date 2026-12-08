package official.neblium.browse

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Remembers checked sessions across screen changes and app restarts.
 * Every checked file gets a stable "Session N" number so a direct/open
 * action or leaving the checker never loses where a cookie came from.
 */
object CheckStore {

    private const val PREFS = "neblium_prefs"
    private const val KEY_RESULTS = "check_results_v3"
    private const val KEY_SESSION = "session_counter_v1"
    private const val MAX_RESULTS = 300

    fun load(context: Context): List<CheckResult> {
        val raw = prefs(context).getString(KEY_RESULTS, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    array.optJSONObject(i)?.let { obj -> decode(obj)?.let(::add) }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, results: List<CheckResult>) {
        val trimmed = results.sortedBy { it.checkedAt }.takeLast(MAX_RESULTS)
        val array = JSONArray()
        trimmed.forEach { array.put(encode(it)) }
        prefs(context).edit().putString(KEY_RESULTS, array.toString()).apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_RESULTS).apply()
    }

    /** Reserves a contiguous block of session numbers and returns the first one. */
    @Synchronized
    fun allocateSessions(context: Context, count: Int): Int {
        if (count <= 0) return 0
        val current = prefs(context).getInt(KEY_SESSION, 0)
        val first = current + 1
        prefs(context).edit().putInt(KEY_SESSION, current + count).apply()
        return first
    }

    private fun encode(result: CheckResult): JSONObject = JSONObject().apply {
        put("platform", result.platform.key)
        put("file", result.file)
        put("status", result.status.name)
        put("title", result.title)
        put("subtitle", result.subtitle)
        put("note", result.note)
        put("paid", result.paid)
        put("checkedAt", result.checkedAt)
        put("session", result.session)
        put("plan", result.plan)
        put("price", result.price)
        put("renews", result.renews)
        put("accountStatus", result.accountStatus)

        val detailArray = JSONArray()
        result.details.forEach { (label, value) ->
            detailArray.put(JSONArray().put(label).put(value))
        }
        put("details", detailArray)

        val cookieArray = JSONArray()
        result.cookies.forEach { cookieArray.put(it.toJson()) }
        put("cookies", cookieArray)
    }

    private fun decode(obj: JSONObject): CheckResult? {
        val platform = Platform.entries.firstOrNull { it.key == obj.optString("platform") }
            ?: return null
        val status = runCatching { CheckStatus.valueOf(obj.optString("status")) }
            .getOrDefault(CheckStatus.ERROR)

        val details = mutableListOf<Pair<String, String>>()
        obj.optJSONArray("details")?.let { array ->
            for (i in 0 until array.length()) {
                val pair = array.optJSONArray(i) ?: continue
                val label = pair.optString(0)
                val value = pair.optString(1)
                if (label.isNotBlank()) details.add(label to value)
            }
        }

        val cookies = mutableListOf<CookieItem>()
        obj.optJSONArray("cookies")?.let { array ->
            for (i in 0 until array.length()) {
                array.optJSONObject(i)?.let { cookie ->
                    CookieItem.fromJson(cookie)?.let(cookies::add)
                }
            }
        }

        return CheckResult(
            platform = platform,
            file = obj.optString("file").ifBlank { "cookie" },
            status = status,
            title = obj.optString("title").ifBlank { platform.label },
            subtitle = obj.optString("subtitle"),
            details = details,
            cookies = cookies,
            note = obj.optString("note"),
            paid = obj.optBoolean("paid", false),
            checkedAt = obj.optLong("checkedAt", 0L),
            session = obj.optInt("session", 0),
            plan = obj.optString("plan"),
            price = obj.optString("price"),
            renews = obj.optString("renews"),
            accountStatus = obj.optString("accountStatus")
        )
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
