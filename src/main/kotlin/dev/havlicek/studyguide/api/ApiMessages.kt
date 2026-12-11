package dev.havlicek.studyguide.api

/**
 * English and Czech text for the Phase 10 onboarding errors. `code` stays stable; `detail` follows
 * `Accept-Language` (en or cs) and otherwise the caller's `preferredLanguage`.
 */
object ApiMessages {
    private val text = mapOf(
        "en" to mapOf(
            "EMAIL_NOT_VERIFIED" to "Verify your email address before using the API.",
            "CONSENT_REQUIRED" to "Confirm that you are at least 15 and accept the current terms and privacy policy before uploading notes or using AI features.",
            "AGE_NOT_CONFIRMED" to "You must confirm that you are at least 15.",
            "CONSENT_VERSION" to "termsVersion and privacyVersion must be the current versions ({terms}, {privacy}).",
        ),
        "cs" to mapOf(
            "EMAIL_NOT_VERIFIED" to "Před použitím API ověřte svou e-mailovou adresu.",
            "CONSENT_REQUIRED" to "Před nahráním poznámek nebo použitím AI funkcí potvrďte, že je vám alespoň 15 let, a přijměte aktuální podmínky a zásady ochrany soukromí.",
            "AGE_NOT_CONFIRMED" to "Musíte potvrdit, že je vám alespoň 15 let.",
            "CONSENT_VERSION" to "termsVersion a privacyVersion musí být aktuální verze ({terms}, {privacy}).",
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
