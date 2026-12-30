package com.fasttv.app.subtitles

enum class SubtitleProviderId(val displayNameAr: String) {
    OPENSUBTITLES_V3_PUBLIC("عام"),
    SUBDL("SubDL"),
    OPENSUBTITLES_REST("OpenSubtitles")
}

data class ImdbMatch(
    val imdbId: String,
    val title: String,
    val year: Int? = null,
    val isSeries: Boolean = false
)

data class SubtitleCandidate(
    val id: String,
    val provider: SubtitleProviderId,
    val releaseName: String,
    val language: String, // "ar" or "en"
    val downloadUrl: String? = null,
    val fileId: Long? = null,
    val fileNameHint: String? = null,
    val isHashMatch: Boolean = false,
    val isHearingImpaired: Boolean = false,
    val downloadCount: Int = 0,
    val score: Int = 0,
    val matchTags: List<String> = emptyList()
)

data class ProviderSearchNote(
    val provider: SubtitleProviderId,
    val success: Boolean,
    val count: Int,
    val messageAr: String? = null
)

data class SubtitleSearchReport(
    val query: ParsedMediaQuery,
    val imdbMatch: ImdbMatch? = null,
    val movieHash: String? = null,
    val arabicResults: List<SubtitleCandidate> = emptyList(),
    val englishResults: List<SubtitleCandidate> = emptyList(),
    val providerNotes: List<ProviderSearchNote> = emptyList()
)

data class DownloadedSubtitlePayload(
    val bytes: ByteArray,
    val fileName: String
)

interface SubtitleProvider {
    val id: SubtitleProviderId
    val isEnabled: Boolean

    suspend fun search(
        query: ParsedMediaQuery,
        imdbMatch: ImdbMatch?,
        movieHash: String?
    ): List<SubtitleCandidate>

    suspend fun download(candidate: SubtitleCandidate): DownloadedSubtitlePayload
}

class SubtitleProviderException(
    val messageAr: String,
    val httpCode: Int? = null,
    cause: Throwable? = null
) : RuntimeException(messageAr, cause)
