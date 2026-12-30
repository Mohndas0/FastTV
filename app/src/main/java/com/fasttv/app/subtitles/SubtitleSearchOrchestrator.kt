package com.fasttv.app.subtitles

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout

/**
 * Parallel multi-provider subtitle search orchestrator.
 * - Step 0: Zero-key IMDb metadata resolution.
 * - Runs all enabled providers concurrently inside `supervisorScope` with per-provider timeout (`12s`)
 *   so one slow/down API NEVER blocks or crashes the others.
 */
class SubtitleSearchOrchestrator(
    private val imdbResolver: ImdbResolver,
    private val providers: List<SubtitleProvider>,
    private val perProviderTimeoutMs: Long = DEFAULT_PROVIDER_TIMEOUT_MS
) {
    suspend fun search(
        query: ParsedMediaQuery,
        movieHash: String? = null
    ): SubtitleSearchReport {
        val imdbMatch = try {
            withTimeout(IMDB_TIMEOUT_MS) {
                imdbResolver.resolve(query)
            }
        } catch (_: Exception) {
            null
        }

        val activeProviders = providers.filter { it.isEnabled }
        if (activeProviders.isEmpty()) {
            return SubtitleSearchReport(
                query = query,
                imdbMatch = imdbMatch,
                movieHash = movieHash
            )
        }

        val outcomes = supervisorScope {
            activeProviders.map { provider ->
                async {
                    try {
                        val results = withTimeout(perProviderTimeoutMs) {
                            provider.search(query, imdbMatch, movieHash)
                        }
                        ProviderOutcome(
                            note = ProviderSearchNote(
                                provider = provider.id,
                                success = true,
                                count = results.size
                            ),
                            results = results
                        )
                    } catch (_: TimeoutCancellationException) {
                        ProviderOutcome(
                            note = ProviderSearchNote(
                                provider = provider.id,
                                success = false,
                                count = 0,
                                messageAr = "انتهت مهلة الاتصال بـ ${provider.id.displayNameAr}"
                            ),
                            results = emptyList()
                        )
                    } catch (e: SubtitleProviderException) {
                        ProviderOutcome(
                            note = ProviderSearchNote(
                                provider = provider.id,
                                success = false,
                                count = 0,
                                messageAr = e.messageAr
                            ),
                            results = emptyList()
                        )
                    } catch (e: Exception) {
                        ProviderOutcome(
                            note = ProviderSearchNote(
                                provider = provider.id,
                                success = false,
                                count = 0,
                                messageAr = "${provider.id.displayNameAr}: ${e.message ?: "خطأ غير متوقع"}"
                            ),
                            results = emptyList()
                        )
                    }
                }
            }.awaitAll()
        }

        val merged = outcomes.flatMap { it.results }
        val ranked = SubtitleRanker.rankAndGroup(merged, query)
        val notes = outcomes.map { it.note }

        return SubtitleSearchReport(
            query = query,
            imdbMatch = imdbMatch,
            movieHash = movieHash,
            arabicResults = ranked.arabic,
            englishResults = ranked.english,
            providerNotes = notes
        )
    }

    suspend fun download(candidate: SubtitleCandidate): DownloadedSubtitlePayload {
        val provider = providers.firstOrNull { it.id == candidate.provider }
            ?: throw SubtitleProviderException("مزود الترجمة غير متوفر")
        return provider.download(candidate)
    }

    private data class ProviderOutcome(
        val note: ProviderSearchNote,
        val results: List<SubtitleCandidate>
    )

    companion object {
        const val DEFAULT_PROVIDER_TIMEOUT_MS = 12_000L
        const val IMDB_TIMEOUT_MS = 8_000L
    }
}
