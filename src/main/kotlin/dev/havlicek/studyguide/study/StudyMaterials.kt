package dev.havlicek.studyguide.study

/** Pages are chunked on their own. Chunk ids are `D1-P2-C1`: document 1 in request order, page 2, chunk 1. */
object StudyMaterials {
    fun chunks(pages: List<PageSource>, maxChars: Int): List<StudyChunk> = pages.flatMap { page ->
        NoteChunker.chunk(page.text, maxChars).map { chunk ->
            StudyChunk(
                id = "D${page.documentOrdinal}-P${page.pageNo}-${chunk.id}",
                documentId = page.documentId,
                pageNo = page.pageNo,
                start = chunk.start,
                end = chunk.end,
                text = chunk.text,
                pageText = page.text,
            )
        }
    }

    fun windows(chunks: List<StudyChunk>, maxChars: Int): List<List<StudyChunk>> {
        val grouped = NoteChunker.windows(chunks.map { it.toNoteChunk() }, maxChars)
        val byId = chunks.associateBy { it.id }
        return grouped.map { window -> window.map { byId.getValue(it.id) } }
    }

    fun materialTitle(pages: List<PageSource>): String =
        pages.mapNotNull { it.title?.trim()?.takeIf(String::isNotEmpty) }.distinct().joinToString(" / ")

    fun excerpt(pages: List<PageSource>, maxChars: Int = 2_000): String =
        pages.joinToString("\n\n") { it.text }.take(maxChars)
}
