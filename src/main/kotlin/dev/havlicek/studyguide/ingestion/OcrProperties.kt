package dev.havlicek.studyguide.ingestion

import org.springframework.boot.context.properties.ConfigurationProperties

/** `studyguide.ocr.*`. None of these are secrets. The model still comes from the OCR profile. */
@ConfigurationProperties("studyguide.ocr")
data class OcrProperties(
    /** How many pages may be in flight against the model at once. */
    val concurrency: Int = 3,
    /** Raster DPI for a PDF page that has no text layer. The bitmap is kept in memory and then downscaled. */
    val renderDpi: Float = 150f,
) {
    init {
        require(concurrency in 1..16) { "studyguide.ocr.concurrency must be 1..16" }
        require(renderDpi in 72f..300f) { "studyguide.ocr.render-dpi must be 72..300" }
    }
}
