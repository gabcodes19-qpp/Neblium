package official.neblium.browse

import android.content.Context
import android.webkit.CookieManager

/**
 * Keeps one pinned session per platform. The pinned cookie is applied to the
 * WebView immediately and survives restarts until the user changes or clears it.
 */
object CookieStore {

    private const val PREFS = "neblium_prefs"
    private const val PREFIX = "active_cookie_"

    fun active(context: Context, platform: Platform): ActiveCookie? {
        val raw = prefs(context).getString(PREFIX + platform.key, null)
        return ActiveCookie.fromJson(raw)
    }

    fun allActive(context: Context): List<ActiveCookie> =
        Platform.entries.mapNotNull { active(context, it) }

    fun activate(context: Context, result: CheckResult): ActiveCookie {
        val previous = active(context, result.platform)
        val active = ActiveCookie(
            platform = result.platform,
            title = result.title,
            subtitle = result.subtitle.ifBlank { result.note },
            cookies = result.cookies,
            session = result.session,
            plan = result.plan
        )
        prefs(context).edit()
            .putString(PREFIX + result.platform.key, active.toJson().toString())
            .apply()
        apply(context, active, previous, force = true)
        return active
    }

    fun clear(context: Context, platform: Platform) {
        val previous = active(context, platform)
        prefs(context).edit().remove(PREFIX + platform.key).apply()
        if (previous == null) return
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        for (host in platform.hosts) {
            val url = "https://$host/"
            previous.cookies.map { it.name }.plus(platform.required).distinct().forEach { name ->
                manager.setCookie(url, "$name=; Max-Age=0; Path=/")
            }
        }
        manager.flush()
    }

    /** Explicitly re-applies a pinned session (used when the user taps it). */
    fun reapply(context: Context, active: ActiveCookie) {
        apply(context, active, previous = active, force = true)
    }

    /** Re-applies saved sessions without clobbering a newer site cookie. */
    fun applyAll(context: Context) {
        for (active in allActive(context)) {
            apply(context, active, previous = null, force = false)
        }
    }

    private fun apply(
        context: Context,
        active: ActiveCookie,
        previous: ActiveCookie?,
        force: Boolean
    ) {
        val manager = CookieManager.getInstance()
        manager.setAcceptCookie(true)
        val previousNames = previous?.cookies?.map { it.name }.orEmpty()
        for (host in active.platform.hosts) {
            val url = "https://$host/"
            val existing = if (force) "" else manager.getCookie(url).orEmpty()

            if (force) {
                (previousNames + active.platform.required + active.cookies.map { it.name })
                    .distinct()
                    .forEach { name ->
                        manager.setCookie(url, "$name=; Max-Age=0; Path=/")
                    }
            }

            for (cookie in active.cookies) {
                if (!force && hasCookie(existing, cookie.name)) continue
                val value = cookie.value.replace("\r", "").replace("\n", "")
                val path = cookie.path.ifBlank { "/" }
                val secure = if (cookie.secure) "; Secure" else ""
                manager.setCookie(
                    url,
                    "${cookie.name}=$value; Path=$path; Max-Age=31536000$secure"
                )
            }
        }
        manager.flush()
    }

    private fun hasCookie(header: String, name: String): Boolean =
        header.split(';').any { it.trim().startsWith("$name=") }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
