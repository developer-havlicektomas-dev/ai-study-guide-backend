package dev.havlicek.studyguide.study

import org.springframework.boot.context.properties.ConfigurationProperties

/** `studyguide.study.*`. Sizes are characters of stored page text, not tokens. */
@ConfigurationProperties("studyguide.study")
data class StudyProperties(
    val chunkChars: Int = 1_200,
    val windowChars: Int = 6_000,
    val windowConcurrency: Int = 3,
    val maxInputChars: Int = 60_000,
) {
    init {
        require(chunkChars >= 50) { "studyguide.study.chunk-chars must be >= 50" }
        require(windowChars >= chunkChars) { "studyguide.study.window-chars must be >= chunk-chars" }
        require(windowConcurrency >= 1) { "studyguide.study.window-concurrency must be >= 1" }
        require(maxInputChars >= windowChars) { "studyguide.study.max-input-chars must be >= window-chars" }
    }
}
