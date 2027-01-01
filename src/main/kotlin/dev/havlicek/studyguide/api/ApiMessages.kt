package dev.havlicek.studyguide.api

/**
 * English and Czech text for client-facing errors. `code` stays stable; `detail` follows
 * `Accept-Language` (en or cs) and otherwise the caller's `preferredLanguage`.
 */
object ApiMessages {
    private val text = mapOf(
        "en" to mapOf(
            "EMAIL_NOT_VERIFIED" to "Verify your email address before using the API.",
            "CONSENT_REQUIRED" to "Confirm that you are at least 15 and accept the current terms and privacy policy before uploading notes or using AI features.",
            "AGE_NOT_CONFIRMED" to "You must confirm that you are at least 15.",
            "CONSENT_VERSION" to "termsVersion and privacyVersion must be the current versions ({terms}, {privacy}).",
            "PLAN_FEATURE_LOCKED" to "The {plan} plan does not include {feature}.",
            "PLAN_PAGE_LIMIT" to "The {plan} plan accepts at most {limit} pages per upload (this upload has {requested}).",
            "QUOTA_EXCEEDED" to "You have used {used} of {limit} {counter} for today. The counter resets at {resetAt}.",
            "MONTHLY_CAP_REACHED" to "You have reached this month's {limit} USD limit on the {plan} plan. It resets at {resetAt}.",
            "RATE_LIMITED" to "Too many requests. Try again in {seconds} seconds.",
        ),
        "cs" to mapOf(
            "EMAIL_NOT_VERIFIED" to "Před použitím API ověřte svou e-mailovou adresu.",
            "CONSENT_REQUIRED" to "Před nahráním poznámek nebo použitím AI funkcí potvrďte, že je vám alespoň 15 let, a přijměte aktuální podmínky a zásady ochrany soukromí.",
            "AGE_NOT_CONFIRMED" to "Musíte potvrdit, že je vám alespoň 15 let.",
            "CONSENT_VERSION" to "termsVersion a privacyVersion musí být aktuální verze ({terms}, {privacy}).",
            "PLAN_FEATURE_LOCKED" to "Tarif {plan} neobsahuje funkci {feature}.",
            "PLAN_PAGE_LIMIT" to "Tarif {plan} dovoluje nejvýše {limit} stránek na nahrání (tento soubor má {requested}).",
            "QUOTA_EXCEEDED" to "Dnešní limit {limit} pro {counter} je vyčerpán ({used}). Obnoví se v {resetAt}.",
            "MONTHLY_CAP_REACHED" to "Měsíční limit {limit} USD tarifu {plan} je vyčerpán. Obnoví se v {resetAt}.",
            "RATE_LIMITED" to "Příliš mnoho požadavků. Zkuste to znovu za {seconds} sekund.",
        ),
    )

    fun of(key: String, acceptLanguage: String?, preferred: String? = null, vars: Map<String, String> = emptyMap()): String {
        val lang = language(acceptLanguage, preferred)
        val template = text[lang]?.get(key) ?: text.getValue("en").getValue(key)
        return vars.entries.fold(template) { acc, (name, value) -> acc.replace("{$name}", value) }
    }

    /** `en` or `cs`. An explicit Accept-Language tag wins over [preferred]. */
    fun language(acceptLanguage: String?, preferred: String? = null): String =
        fromAcceptLanguage(acceptLanguage) ?: preferred?.takeIf { it == "en" || it == "cs" } ?: "en"

    /**
     * The winning en/cs tag, or null when the header does not mention either (so the caller can fall back).
     * Equal q-values keep the earlier tag.
     */
    internal fun fromAcceptLanguage(header: String?): String? {
        if (header.isNullOrBlank()) return null
        data class Choice(val lang: String, val q: Double, val index: Int)
        val choices = header.split(',').mapIndexedNotNull { index, raw ->
            val bits = raw.split(';').map { it.trim() }
            val tag = bits.firstOrNull()?.lowercase()?.takeIf { it.isNotEmpty() && it != "*" } ?: return@mapIndexedNotNull null
            val lang = when {
                tag == "cs" || tag.startsWith("cs-") -> "cs"
                tag == "en" || tag.startsWith("en-") -> "en"
                else -> return@mapIndexedNotNull null
            }
            val q = bits.drop(1).firstNotNullOfOrNull { part ->
                part.takeIf { it.startsWith("q=") }?.removePrefix("q=")?.toDoubleOrNull()
            } ?: 1.0
            if (q <= 0.0) null else Choice(lang, q, index)
        }
        return choices.maxWithOrNull(compareBy({ it.q }, { -it.index }))?.lang
    }
}
