package official.neblium.browse

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Server-side validation for each supported platform.
 *
 * Roblox  : users.roblox.com/v1/users/authenticated
 * Cursor  : cursor.com/api/usage-summary (401 = dead, unlike /api/auth/me which is 204)
 * Netflix : netflix.com/YourAccount HTML (countryOfSignup / membershipStatus)
 * Claude  : claude.ai/api/organizations
 */
object Checkers {

    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private data class HttpResult(val code: Int, val body: String)

    fun check(platform: Platform, parsed: ParsedCookies): CheckResult {
        if (!parsed.hasRequired()) {
            return CheckResult(
                platform = platform,
                file = parsed.source,
                status = CheckStatus.EMPTY,
                title = "No ${platform.tokenName}",
                subtitle = "This file does not contain a ${platform.label} session cookie.",
                cookies = parsed.cookies
            )
        }
        return try {
            when (platform) {
                Platform.ROBLOX -> checkRoblox(parsed)
                Platform.CURSOR -> checkCursor(parsed)
                Platform.NETFLIX -> checkNetflix(parsed)
                Platform.CLAUDE -> checkClaude(parsed)
            }
        } catch (_: SocketTimeoutException) {
            failure(parsed, "Timed out — the site did not answer. Try again.")
        } catch (e: Exception) {
            failure(parsed, e.message ?: "Network error")
        }
    }

    // ------------------------------------------------------------- Roblox

    private fun checkRoblox(parsed: ParsedCookies): CheckResult {
        val cookie = parsed.header()
        val auth = get(
            "https://users.roblox.com/v1/users/authenticated",
            cookie,
            mapOf(
                "Accept" to "application/json",
                "Referer" to "https://www.roblox.com/"
            )
        )
        when (auth.code) {
            200 -> Unit
            401 -> return dead(parsed, "Session expired or invalid")
            403 -> return failure(parsed, "Roblox blocked the request (HTTP 403)")
            else -> return failure(parsed, "Roblox returned HTTP ${auth.code}")
        }

        val obj = runCatching { JSONObject(auth.body) }.getOrNull()
            ?: return failure(parsed, "Unexpected Roblox response")
        val id = obj.optLong("id", 0L)
        val username = clean(obj.optString("name")).ifBlank { "Roblox user" }
        val display = clean(obj.optString("displayName")).ifBlank { username }

        var robux: Long? = null
        var premium = false
        var created = ""
        if (id > 0) {
            runCatching {
                val currency = get(
                    "https://economy.roblox.com/v1/users/$id/currency",
                    cookie,
                    mapOf("Accept" to "application/json")
                )
                if (currency.code == 200) {
                    robux = JSONObject(currency.body).optLong("robux", 0L)
                }
            }
            runCatching {
                val membership = get(
                    "https://premiumfeatures.roblox.com/v1/users/$id/validate-membership",
                    cookie,
                    mapOf("Accept" to "application/json")
                )
                if (membership.code == 200) {
                    premium = membership.body.trim().equals("true", ignoreCase = true)
                }
            }
            runCatching {
                val profile = get(
                    "https://users.roblox.com/v1/users/$id",
                    cookie,
                    mapOf("Accept" to "application/json")
                )
                if (profile.code == 200) {
                    created = JSONObject(profile.body).optString("created").take(10)
                }
            }
        }

        val details = buildList {
            if (id > 0) add("User ID" to id.toString())
            add("Robux" to (robux?.let(::formatNumber) ?: "—"))
            add("Premium" to if (premium) "Yes" else "No")
            if (created.isNotBlank()) add("Created" to created)
        }
        val subtitle = buildString {
            append("@").append(username)
            robux?.let { append(" · ").append(formatNumber(it)).append(" Robux") }
        }
        return CheckResult(
            platform = parsed.platform,
            file = parsed.source,
            status = CheckStatus.HIT,
            title = display,
            subtitle = subtitle,
            details = details,
            cookies = parsed.cookies,
            paid = premium,
            plan = if (premium) "Roblox Premium" else "Standard account",
            accountStatus = "Active"
        )
    }

    // ------------------------------------------------------------- Cursor

    private fun checkCursor(parsed: ParsedCookies): CheckResult {
        val cookie = parsed.header()
        val headers = mapOf(
            "Accept" to "application/json, text/plain, */*",
            "Referer" to "https://cursor.com/dashboard",
            "Origin" to "https://cursor.com"
        )
        val summary = get("https://cursor.com/api/usage-summary", cookie, headers)
        when (summary.code) {
            200 -> Unit
            401, 403 -> return dead(parsed, "Session expired or invalid")
            429 -> return failure(parsed, "Cursor rate-limited the request")
            else -> return failure(parsed, "Cursor returned HTTP ${summary.code}")
        }

        val obj = runCatching { JSONObject(summary.body) }.getOrNull()
            ?: return failure(parsed, "Unexpected Cursor response")
        if (!obj.has("billingCycleStart") && !obj.has("membershipType")) {
            return failure(parsed, "Unexpected Cursor response")
        }

        val membership = clean(obj.optString("membershipType"))
        val cycleStart = clean(obj.optString("billingCycleStart")).take(10)
        val cycleEnd = clean(obj.optString("billingCycleEnd")).take(10)
        var email = ""
        var name = ""
        var userId = ""
        runCatching {
            val me = get("https://cursor.com/api/auth/me", cookie, headers)
            if (me.code == 200 && me.body.isNotBlank()) {
                val profile = JSONObject(me.body)
                email = clean(profile.optString("email"))
                name = clean(profile.optString("name"))
                userId = clean(profile.optString("id")).ifBlank { clean(profile.optString("sub")) }
            }
        }

        val planLabel = when {
            membership.isBlank() -> "Cursor"
            else -> titleCase(membership.replace('_', ' '))
        }
        val lower = membership.lowercase(Locale.US)
        val paid = membership.isNotBlank() && !lower.contains("free")
        val details = buildList {
            if (email.isNotBlank()) add("Email" to email)
            if (name.isNotBlank()) add("Name" to name)
            add("Plan" to planLabel)
            if (cycleStart.isNotBlank() || cycleEnd.isNotBlank()) {
                add("Cycle" to listOf(cycleStart, cycleEnd).filter { it.isNotBlank() }.joinToString(" → "))
            }
            if (userId.isNotBlank()) add("User ID" to userId)
        }
        val title = email.ifBlank { name.ifBlank { "Cursor account" } }
        return CheckResult(
            platform = parsed.platform,
            file = parsed.source,
            status = if (lower.contains("free")) CheckStatus.FREE else CheckStatus.HIT,
            title = title,
            subtitle = "$planLabel plan · session valid",
            details = details,
            cookies = parsed.cookies,
            paid = paid,
            plan = planLabel,
            renews = cycleEnd,
            accountStatus = "Active"
        )
    }

    // ------------------------------------------------------------ Netflix

    private fun checkNetflix(parsed: ParsedCookies): CheckResult {
        val response = get(
            "https://www.netflix.com/YourAccount",
            parsed.header(),
            mapOf(
                "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                "Upgrade-Insecure-Requests" to "1"
            )
        )
        when {
            response.code == 429 -> return failure(parsed, "Netflix rate-limited the request")
            response.code >= 500 -> return failure(parsed, "Netflix returned HTTP ${response.code}")
            response.body.isBlank() -> return failure(parsed, "Netflix returned an empty page")
        }

        val html = response.body
        val country = clean(find(COUNTRY_RE, html))
        if (country.isBlank() || country == "null") {
            return dead(parsed, "Not signed in — the account page redirected to login")
        }

        val membership = clean(find(MEMBERSHIP_RE, html))
        val plan = clean(find(PLAN_RE, html)).replace('_', ' ')
        val streams = clean(find(STREAMS_RE, html))
        val email = clean(find(EMAIL_RE, html))
        val memberSince = clean(find(MEMBER_SINCE_RE, html))
        val nextBilling = clean(find(NEXT_BILLING_RE, html))
        val quality = clean(find(VIDEO_QUALITY_RE, html))
        val payment = clean(find(PAYMENT_RE, html)).let {
            when (it) {
                "true" -> "Yes"
                "false" -> "No"
                else -> ""
            }
        }
        val guid = clean(find(GUID_RE, html))

        val paid = membership.equals("CURRENT_MEMBER", ignoreCase = true)
        val details = buildList {
            if (plan.isNotBlank()) add("Plan" to plan)
            if (streams.isNotBlank()) add("Streams" to streams)
            if (quality.isNotBlank()) add("Quality" to quality)
            add("Country" to country)
            if (membership.isNotBlank()) add("Status" to membership.replace('_', ' '))
            if (email.isNotBlank()) add("Email" to email)
            if (memberSince.isNotBlank()) add("Member since" to memberSince)
            if (nextBilling.isNotBlank()) add("Next billing" to nextBilling)
            if (payment.isNotBlank()) add("Payment method" to payment)
            if (guid.isNotBlank()) add("Profile" to guid.take(12))
        }
        val subtitleParts = mutableListOf<String>()
        if (plan.isNotBlank()) subtitleParts.add(plan)
        subtitleParts.add(country)
        if (membership.isNotBlank()) subtitleParts.add(
            membership.replace('_', ' ').lowercase(Locale.US)
                .replaceFirstChar { it.uppercase() }
        )

        return CheckResult(
            platform = parsed.platform,
            file = parsed.source,
            status = if (paid) CheckStatus.HIT else CheckStatus.FREE,
            title = email.ifBlank { "Netflix account" },
            subtitle = subtitleParts.joinToString(" · "),
            details = details,
            cookies = parsed.cookies,
            note = if (paid) "" else "Session valid — no active subscription.",
            paid = paid,
            plan = plan.replace('_', ' ').ifBlank { "Netflix" },
            renews = nextBilling,
            accountStatus = membership.replace('_', ' ').lowercase(Locale.US)
                .replaceFirstChar { it.uppercase() }
        )
    }

    // ------------------------------------------------------------- Claude

    private fun checkClaude(parsed: ParsedCookies): CheckResult {
        val cookie = parsed.header()
        val headers = mapOf(
            "Accept" to "application/json",
            "Referer" to "https://claude.ai/",
            "Origin" to "https://claude.ai"
        )
        val response = get("https://claude.ai/api/organizations", cookie, headers)
        when (response.code) {
            200 -> Unit
            401, 403 -> return dead(parsed, "Session expired or invalid")
            429 -> return failure(parsed, "Claude rate-limited the request")
            else -> return failure(parsed, "Claude returned HTTP ${response.code}")
        }

        val organizations = runCatching { JSONArray(response.body) }.getOrNull()
            ?: runCatching { JSONObject(response.body).optJSONArray("organizations") }.getOrNull()
            ?: JSONArray()

        val org = if (organizations.length() > 0) organizations.optJSONObject(0) else null
        val orgName = clean(org?.optString("name").orEmpty())
        val orgId = clean(org?.optString("uuid").orEmpty())
        val plan = clean(
            org?.optString("plan").orEmpty().ifBlank {
                org?.optString("billing_type").orEmpty().ifBlank {
                    org?.optJSONObject("subscription")?.optString("plan_type").orEmpty()
                }
            }
        )

        var email = ""
        var name = ""
        runCatching {
            val account = get("https://claude.ai/api/account", cookie, headers)
            if (account.code == 200 && account.body.isNotBlank()) {
                val obj = JSONObject(account.body)
                email = clean(obj.optString("email_address")).ifBlank { clean(obj.optString("email")) }
                name = clean(obj.optString("full_name")).ifBlank { clean(obj.optString("name")) }
            }
        }

        val lowerPlan = plan.lowercase(Locale.US)
        val paid = plan.isNotBlank() && listOf("pro", "max", "team", "enterprise", "business")
            .any { lowerPlan.contains(it) }
        val details = buildList {
            if (email.isNotBlank()) add("Email" to email)
            if (name.isNotBlank()) add("Name" to name)
            if (orgName.isNotBlank()) add("Organization" to orgName)
            if (plan.isNotBlank()) add("Plan" to titleCase(plan.replace('_', ' ')))
            if (orgId.isNotBlank()) add("Org ID" to orgId.take(18))
        }
        val title = name.ifBlank { email.ifBlank { orgName.ifBlank { "Claude account" } } }
        val subtitle = buildString {
            if (orgName.isNotBlank()) append(orgName).append(" · ")
            append("session valid")
        }
        return CheckResult(
            platform = parsed.platform,
            file = parsed.source,
            status = if (lowerPlan.contains("free")) CheckStatus.FREE else CheckStatus.HIT,
            title = title,
            subtitle = subtitle,
            details = details,
            cookies = parsed.cookies,
            paid = paid,
            plan = if (plan.isBlank()) "Free" else titleCase(plan.replace('_', ' ')),
            accountStatus = "Active"
        )
    }

    // -------------------------------------------------------------- helpers

    private fun get(url: String, cookie: String, headers: Map<String, String> = emptyMap()): HttpResult {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", UA)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", cookie)
        headers.forEach { (key, value) -> builder.header(key, value) }
        client.newCall(builder.build()).execute().use { response ->
            return HttpResult(response.code, response.body?.string().orEmpty())
        }
    }

    private fun dead(parsed: ParsedCookies, reason: String): CheckResult = CheckResult(
        platform = parsed.platform,
        file = parsed.source,
        status = CheckStatus.DEAD,
        title = "Session invalid",
        subtitle = reason,
        cookies = parsed.cookies
    )

    private fun failure(parsed: ParsedCookies, reason: String): CheckResult = CheckResult(
        platform = parsed.platform,
        file = parsed.source,
        status = CheckStatus.ERROR,
        title = "Check failed",
        subtitle = reason,
        cookies = parsed.cookies
    )

    private fun find(pattern: Regex, text: String): String? =
        pattern.find(text)?.groupValues?.getOrNull(1)?.trim()

    private fun clean(value: String?): String {
        val text = value.orEmpty()
            .replace(Regex("\\\\u[0-9a-fA-F]{4}"), " ")
            .replace("\\x20", " ")
            .replace("\\/", "/")
        return text.trim().let { if (it == "null") "" else it }
    }

    private fun formatNumber(value: Long): String =
        NumberFormat.getIntegerInstance(Locale.US).format(value)

    private fun titleCase(value: String): String {
        if (value.isBlank()) return value
        return value.substring(0, 1).uppercase(Locale.US) + value.substring(1)
    }

    private val COUNTRY_RE = Regex("\"countryOfSignup\"\\s*:\\s*\"([^\"]+)\"")
    private val MEMBERSHIP_RE = Regex("\"membershipStatus\"\\s*:\\s*\"([^\"]+)\"")
    private val PLAN_RE = Regex("\"localizedPlanName\"\\s*:\\s*\\{[^}]*\"value\"\\s*:\\s*\"([^\"]+)\"")
    private val STREAMS_RE = Regex("\"maxStreams\"\\s*:\\s*\\{[^}]*\"value\"\\s*:\\s*([0-9]+)")
    private val EMAIL_RE = Regex("\"currentEmail\"\\s*:\\s*\"([^\"]+)\"")
    private val MEMBER_SINCE_RE = Regex("\"memberSince\"\\s*:\\s*\"([^\"]+)\"")
    private val NEXT_BILLING_RE = Regex("\"nextBillingDate\"\\s*:\\s*\"([^\"]+)\"")
    private val VIDEO_QUALITY_RE = Regex("\"videoQuality\"\\s*:\\s*\"([^\"]+)\"")
    private val PAYMENT_RE = Regex("\"paymentMethodExists\"\\s*:\\s*\\{[^}]*\"value\"\\s*:\\s*(true|false)")
    private val GUID_RE = Regex("\"userGuid\"\\s*:\\s*\"([^\"]+)\"")
}
