package dev.havlicek.studyguide.intake

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

enum class SourceKind { IMAGE, PDF, TEXT }

enum class DocumentStatus { RECEIVED, PROCESSING, READY, FAILED }

enum class Extraction { OCR, TEXT_LAYER, PASTED }

/**
 * One page ready to insert. [toString] omits [text] so a log of the object cannot leak the page.
 */
data class PageInsert(
    val pageNo: Int,
    val text: String,
    val extraction: Extraction,
    /** Set when this page has no text layer and Phase 5 OCR still has to read it. */
    val unreadableCode: String? = null,
) {
    override fun toString(): String =
        "PageInsert(pageNo=$pageNo, extraction=$extraction, chars=${text.length}, unreadable=$unreadableCode)"
}

data class DocumentRecord(
    val id: UUID,
    val userId: UUID,
    val title: String?,
    val sourceKind: SourceKind,
    val status: DocumentStatus,
    val language: String?,
    val subject: String?,
    val pageCount: Int?,
    val mime: String,
    val sizeBytes: Long,
    val sha256: String,
    val originalDeletedAt: Instant?,
    val error: JsonNode?,
    val createdAt: Instant,
    val deletedAt: Instant?,
)

data class PageRecord(
    val pageNo: Int,
    val text: String,
    val extraction: Extraction,
    val legibility: String?,
    val unreadable: JsonNode?,
    val model: String?,
) {
    override fun toString(): String =
        "PageRecord(pageNo=$pageNo, extraction=$extraction, chars=${text.length})"
}

/** A file that passed intake and is ready to be committed with its job. */
data class StagedUpload(
    val id: UUID,
    val title: String?,
    val sourceKind: SourceKind,
    val mime: String,
    val sizeBytes: Long,
    val sha256: String,
    val maxPages: Int,
)
