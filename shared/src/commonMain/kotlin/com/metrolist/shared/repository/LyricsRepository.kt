package com.metrolist.shared.repository

import com.metrolist.shared.api.lyrics.LyprioLyricsProvider
import com.metrolist.shared.api.lyrics.LyricsFetcher
import com.metrolist.shared.api.lyrics.LyricsUtils
import com.metrolist.shared.api.lyrics.MusicVideoLyricsRetimer
import com.metrolist.shared.api.lyrics.YouTubeLyricsApi
import com.metrolist.shared.api.lyrics.YouTubeLyricsProvider
import com.metrolist.shared.api.lyrics.YouTubeSubtitleLyricsProvider
import com.metrolist.shared.api.lyrics.YouTubeTranscriptCue
import com.metrolist.shared.api.lyrics.lyricsTimingKind
import com.metrolist.shared.api.lyrics.romanizer.LyricsRomanizer
import com.metrolist.shared.api.lyrics.romanizer.prepareRomanizationDictionaries
import com.metrolist.shared.db.daos.DatabaseDao
import com.metrolist.shared.db.entities.LyricsEntity
import com.metrolist.shared.model.LyricsEntry
import com.metrolist.shared.model.LyricsProvider
import com.metrolist.shared.model.LyricsProviderResult
import com.metrolist.shared.model.LyricsTimingKind
import com.metrolist.shared.model.MlxDocument
import com.metrolist.shared.model.MlxSong
import com.metrolist.shared.model.WordTimestamp
import com.metrolist.shared.model.lyricsProviderLabel
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import com.metrolist.shared.model.LyricsWithProvider as LyricsWithProviderModel

internal const val LYRICS_PREVIEW_VIDEO_ID = "dQw4w9WgXcQ"
internal const val LYRICS_PREVIEW_DURATION_MS = 213_000L
private val VIDEO_SPECIFIC_LYRICS_PROVIDERS =
    listOf(LyricsProvider.YOUTUBESUBTITLE, LyricsProvider.YOUTUBE, LyricsProvider.SIMPMUSIC, LyricsProvider.LIMUSIC)

// Keep saved lyrics from retired providers available offline.
private fun isRetiredLyricsProvider(provider: String): Boolean = LyricsProvider.retiredProviderName(provider) != null

private fun configuredLyricsProviders(): List<LyricsProvider> =
    LyricsProvider.preferredProvidersForFetch(
        LyricsProvider.parseUserOrderFromStoredCsv(Settings.shared.lyricsProviderOrder),
        LyricsProvider.parseEnabledFromStoredCsv(Settings.shared.lyricsEnabledProviders),
        Settings.shared.lyricsYoutubeCaptionsEnabled,
    )

private fun providerPriority(
    provider: String,
    providers: List<LyricsProvider>,
): Int =
    providers
        .indexOf(
            if (provider == "YouTube Subtitle") {
                LyricsProvider.YOUTUBESUBTITLE
            } else {
                LyricsProvider.parseTokenFromSettings(provider.substringBefore('/'))
            },
        ).takeIf { it >= 0 } ?: Int.MAX_VALUE

internal fun prefersLyrics(
    candidate: LyricsWithProviderModel,
    current: LyricsWithProviderModel,
    providers: List<LyricsProvider> = configuredLyricsProviders(),
    preferWordSynced: Boolean = false,
): Boolean {
    if (candidate.provider == USER_LYRICS_PROVIDER && current.provider != USER_LYRICS_PROVIDER) return true
    if (current.provider == USER_LYRICS_PROVIDER && candidate.provider != USER_LYRICS_PROVIDER) return false
    val candidateTiming = lyricsTimingKind(LyricsUtils.parseLyrics(candidate.lyrics))
    val currentTiming = lyricsTimingKind(LyricsUtils.parseLyrics(current.lyrics))
    if (preferWordSynced && candidateTiming != currentTiming) return candidateTiming > currentTiming
    if ((candidateTiming == LyricsTimingKind.UNSYNCED) != (currentTiming == LyricsTimingKind.UNSYNCED)) {
        return candidateTiming != LyricsTimingKind.UNSYNCED
    }
    val candidatePriority = providerPriority(candidate.provider, providers)
    val currentPriority = providerPriority(current.provider, providers)
    if (candidatePriority != currentPriority) return candidatePriority < currentPriority
    return candidateTiming > currentTiming
}

const val USER_LYRICS_PROVIDER = "User"

const val LOCAL_LYRICS_PROVIDER = "METROLIST_LOCAL"

fun isLocalLyricsProvider(provider: String?): Boolean =
    provider == USER_LYRICS_PROVIDER || provider == LOCAL_LYRICS_PROVIDER || provider == "Local"

internal fun translationSourceLine(entry: LyricsEntry): String {
    if (entry.isBackground) return ""
    return entry.words
        ?.filterNot(WordTimestamp::isBackground)
        ?.joinToString("") { it.text + if (it.hasTrailingSpace) " " else "" }
        ?.trim()
        ?: entry.text
}

private fun romanizedWordText(words: List<WordTimestamp>?): String? =
    words
        ?.filterNot(WordTimestamp::isBackground)
        ?.joinToString("") { it.text + if (it.hasTrailingSpace) " " else "" }
        ?.trim()
        ?.takeIf(String::isNotBlank)

internal fun hasCompleteRomanizedWords(entry: LyricsEntry): Boolean {
    val romanizedWords = entry.romanizedWords ?: return false
    if (romanizedWordText(romanizedWords) == null || romanizedWords.any { it.romanizationPending || it.text.isBlank() }) return false
    return entry.words?.let { romanizedWords.size >= it.size } ?: true
}

internal fun needsLocalRomanizationOrAlignment(entry: LyricsEntry): Boolean =
    !hasCompleteRomanizedWords(entry) &&
        (entry.romanizedText.isNullOrBlank() || !entry.words.isNullOrEmpty())

internal fun needsRomanizedWordAlignment(entry: LyricsEntry): Boolean =
    !entry.isBackground &&
        !hasCompleteRomanizedWords(entry) &&
        !entry.romanizedText.isNullOrBlank() &&
        entry.romanizedText != entry.text &&
        !entry.words.isNullOrEmpty()

internal fun needsDictionaryPreparation(
    entry: LyricsEntry,
    romanizationEnabled: Boolean,
): Boolean = romanizationEnabled && needsLocalRomanizationOrAlignment(entry)

private fun mergeRomanizedWords(
    entry: LyricsEntry,
    generated: List<WordTimestamp>,
    includesBacking: Boolean = false,
): List<WordTimestamp> {
    val existing = entry.romanizedWords ?: return generated
    if (existing.size > generated.size && hasCompleteRomanizedWords(entry)) {
        return existing
    }

    fun keep(word: WordTimestamp): Boolean =
        word.text.isNotBlank() && (!word.romanizationPending || (word.isBackground && !includesBacking))

    val isAlignedPrefix =
        existing.size <= generated.size &&
            existing.indices.all { index ->
                val source = entry.words?.getOrNull(index) ?: return@all false
                existing[index].isBackground == source.isBackground &&
                    existing[index].startTime >= source.startTime &&
                    existing[index].endTime <= source.endTime
            }
    if (isAlignedPrefix) {
        return generated.mapIndexed { index, word ->
            existing.getOrNull(index)?.takeIf(::keep) ?: word
        }
    }

    // A provider can supply backing words out of order. Match each occurrence only once.
    fun timing(word: WordTimestamp) = Triple(word.isBackground, word.startTime, word.endTime)

    val byTiming = existing.filter(::keep).groupBy(::timing).mapValues { ArrayDeque(it.value) }
    val merged = generated.map { word -> byTiming[timing(word)]?.removeFirstOrNull() ?: word }
    if (byTiming.values.all { it.isEmpty() }) return merged

    val preservedBackground = existing.filter { it.isBackground && keep(it) }
    if (preservedBackground.isEmpty()) return merged
    val generatedMain = merged.filterNot(WordTimestamp::isBackground)
    val uncoveredGeneratedBackground =
        generated.filter { word ->
            word.isBackground &&
                preservedBackground.none { preserved ->
                    if (
                        word.isLineTimed ||
                        preserved.isLineTimed ||
                        word.endTime <= word.startTime ||
                        preserved.endTime <= preserved.startTime
                    ) {
                        preserved.startTime == word.startTime && preserved.endTime == word.endTime
                    } else {
                        preserved.startTime < word.endTime && preserved.endTime > word.startTime
                    }
                }
        }
    return (generatedMain + preservedBackground + uncoveredGeneratedBackground)
        .sortedWith(compareBy(WordTimestamp::startTime, WordTimestamp::endTime, WordTimestamp::isBackground))
}

internal fun romanizationDetectionText(entries: List<LyricsEntry>): String =
    entries.joinToString("\n") { entry ->
        val words = entry.words
        if (words.isNullOrEmpty()) return@joinToString entry.text
        // Glyphmind selects dictionaries per line, so each vocal needs its own line here too.
        words.groupBy(WordTimestamp::isBackground).values.joinToString("\n") { vocal ->
            vocal.joinToString("") { it.text + if (it.hasTrailingSpace) " " else "" }.trim()
        }
    }

internal fun alignRomanizedWords(
    entry: LyricsEntry,
    romanizedLine: String,
    aiWords: List<String>?,
): List<WordTimestamp>? {
    val words = entry.words ?: return null
    val includedIndices = words.indices.filter { !entry.isBackground && !words[it].isBackground }
    if (includedIndices.isEmpty()) return words
    val includedWords = includedIndices.map(words::get)
    val guides =
        if (aiWords?.size == includedWords.size) {
            aiWords.map(LyricsRomanizer::stripAccents)
        } else {
            includedWords.map { LyricsRomanizer.romanizeIsolatedWord(it.text) }
        }
    val aligned = LyricsRomanizer.alignRomanizationAnchors(romanizedLine, guides, includedWords)
    val result = words.toMutableList()
    includedIndices.forEachIndexed { index, originalIndex ->
        result[originalIndex] = words[originalIndex].copy(text = aligned.getOrNull(index)?.takeIf(String::isNotBlank) ?: guides[index])
    }
    return result
}

internal fun LyricsEntry.withAlignedRomanizedWords(): LyricsEntry {
    if (!needsRomanizedWordAlignment(this)) return this
    val romanizedLine = romanizedText ?: return this
    return alignRomanizedWords(this, romanizedLine, null)?.let { copy(romanizedWords = mergeRomanizedWords(this, it)) } ?: this
}

internal fun usableProviderLyrics(entries: List<LyricsEntry>): Boolean {
    val text = entries.map { it.text.trim() }.filter(String::isNotBlank)
    return text.isNotEmpty() && !text.all { PLACEHOLDER_LYRIC.matches(it) }
}

private val PLACEHOLDER_LYRIC = Regex("(?:test|sample|placeholder) (?:line|lyrics?)(?: \\d+)?[.!]?", RegexOption.IGNORE_CASE)

class LyricsRepository(
    private val lyricsClient: LyricsFetcher,
    private val databaseDao: DatabaseDao? = null,
    private val youtubeLyricsApi: YouTubeLyricsApi? = null,
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val prepareDictionaries: suspend (String, Set<String>) -> Boolean = ::prepareRomanizationDictionaries,
    private val providerResultsDispatcher: CoroutineDispatcher? = Dispatchers.Default,
    private val isOnline: () -> Boolean = { PlaybackNetworkStateStore.current.connected },
) {
    private val songwritersCacheGuard = Mutex()
    private val songwritersCache = linkedMapOf<String, List<String>>()

    private val previewLyricsMutex = Mutex()
    private var previewLyrics: LyricsProviderResult? = null
    private var previewLyricsProviders: List<LyricsProvider>? = null

    internal suspend fun getPreviewLyrics(): LyricsProviderResult? =
        previewLyricsMutex.withLock {
            val providers =
                LyricsProvider.preferredProvidersForFetch(
                    LyricsProvider.parseUserOrderFromStoredCsv(Settings.shared.lyricsProviderOrder),
                    LyricsProvider.parseEnabledFromStoredCsv(Settings.shared.lyricsEnabledProviders),
                    Settings.shared.lyricsYoutubeCaptionsEnabled,
                )
            if (previewLyricsProviders == providers) previewLyrics?.let { return@withLock it }
            val synced =
                providers.firstNotNullOfOrNull { provider ->
                    getProviderResultsFlow(
                        videoId = LYRICS_PREVIEW_VIDEO_ID,
                        title = "Never Gonna Give You Up",
                        artist = "Rick Astley",
                        duration = LYRICS_PREVIEW_DURATION_MS,
                        preferredProviders = listOf(provider),
                    ).firstOrNull { it.timingKind != LyricsTimingKind.UNSYNCED }
                }
            currentCoroutineContext().ensureActive()
            synced.also {
                previewLyrics = it
                previewLyricsProviders = providers
            }
        }

    suspend fun getSongwriters(videoId: String): List<String> {
        songwritersCacheGuard.withLock {
            songwritersCache[videoId]?.let { return it }
        }
        val api = youtubeLyricsApi ?: return emptyList()
        if (!isOnline()) return emptyList()
        return try {
            val browseResponse = api.browse("MPTC$videoId")
            val songwriters = YouTubeLyricsProvider.extractSongwriters(browseResponse)
            songwritersCacheGuard.withLock {
                if (songwritersCache.size >= 100) {
                    val oldestKey = songwritersCache.keys.firstOrNull()
                    if (oldestKey != null) songwritersCache.remove(oldestKey)
                }
                songwritersCache[videoId] = songwriters
            }
            songwriters
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    suspend fun getCachedLyrics(
        videoId: String,
        preferredProviders: List<LyricsProvider> = configuredLyricsProviders(),
        isVideoContext: Boolean = false,
    ): LyricsWithProviderModel? =
        cachedLyricsResult(
            databaseDao?.cachedLyrics(videoId),
            preferredProviders + if (isVideoContext) listOf(LyricsProvider.SIMPMUSIC) else emptyList(),
        )

    private fun cachedLyricsResult(
        entity: LyricsEntity?,
        providers: List<LyricsProvider>,
    ): LyricsWithProviderModel? =
        entity?.userLyrics?.let { LyricsWithProviderModel(it, USER_LYRICS_PROVIDER, isUserSelected = true) } ?: entity
            ?.takeIf {
                it.provider != LyricsEntity.LYRICS_NOT_FOUND && it.lyrics.isNotBlank() &&
                    (
                        it.isLegacyProtected || it.isUserSelected || isLocalLyricsProvider(it.provider) ||
                            isRetiredLyricsProvider(it.provider) ||
                            providerPriority(it.provider, providers) != Int.MAX_VALUE
                    ) &&
                    (it.isLegacyProtected || isLocalLyricsProvider(it.provider) || usableProviderLyrics(LyricsUtils.parseLyrics(it.lyrics)))
            }?.let { LyricsWithProviderModel(it.lyrics, it.provider, isUserSelected = it.isUserSelected || it.isLegacyProtected) }

    suspend fun getLyrics(
        videoId: String,
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        preferredProviders: List<LyricsProvider> =
            LyricsProvider.preferredProvidersForFetch(
                LyricsProvider.parseUserOrderFromStoredCsv(Settings.shared.lyricsProviderOrder),
                LyricsProvider.parseEnabledFromStoredCsv(Settings.shared.lyricsEnabledProviders),
                Settings.shared.lyricsYoutubeCaptionsEnabled,
            ),
        skipCache: Boolean = false,
        isVideoContext: Boolean = false,
        preferVideoProviders: Boolean = false,
        ignoreVideoIdentity: Boolean = false,
        onLyricsAvailable: suspend (LyricsWithProviderModel) -> Unit = {},
    ): LyricsWithProviderModel? {
        getUserLyrics(videoId)?.let { return LyricsWithProviderModel(it, USER_LYRICS_PROVIDER, isUserSelected = true) }
        val lookupVideoId = videoId.takeUnless { ignoreVideoIdentity }
        val preferWordSynced = Settings.shared.preferWordSyncedLyrics
        val preferredTiming = if (preferWordSynced) LyricsTimingKind.WORD_SYNCED else LyricsTimingKind.LINE_SYNCED
        val lookupKey =
            lyricsLookupKey(
                lookupVideoId.orEmpty(),
                title,
                artist,
                duration,
                album,
                preferredProviders,
                isVideoContext,
                preferVideoProviders,
            )
        val providers = lookupKey.providers
        val cachedLyrics =
            databaseDao?.cachedLyrics(videoId)?.let { cached ->
                if (skipCache && cached.provider == LyricsEntity.LYRICS_NOT_FOUND) {
                    databaseDao.cacheLyricsIfUnchanged(cached.copy(missLookupKey = null, missExpiresAt = null), cached)
                } else {
                    cached
                }
            }
        if (!skipCache && cachedMissExpiry(cachedLyrics, lookupKey) != null) return null
        val cachedResult = cachedLyricsResult(cachedLyrics, providers)
        if (!skipCache && cachedResult != null &&
            (
                cachedResult.isUserSelected || isLocalLyricsProvider(cachedResult.provider) ||
                    (
                        providerPriority(cachedResult.provider, providers) == 0 &&
                            lyricsTimingKind(LyricsUtils.parseLyrics(cachedResult.lyrics)) >= preferredTiming
                    )
            )
        ) {
            return cachedResult
        }

        var finalResult = cachedResult.takeUnless { skipCache }
        var bestTimingKind = finalResult?.let { lyricsTimingKind(LyricsUtils.parseLyrics(it.lyrics)) } ?: LyricsTimingKind.UNSYNCED
        var bestProviderIndex = finalResult?.let { providerPriority(it.provider, providers) } ?: Int.MAX_VALUE
        var hadProviderFailure = false
        finalResult?.let { onLyricsAvailable(it) }

        suspend fun acceptFetch(
            fetch: ProviderLyricsFetch,
            providerIndex: Int,
        ) {
            hadProviderFailure = hadProviderFailure || fetch.failed
            for (candidate in fetch.lyrics) {
                val parsed = LyricsUtils.parseLyrics(candidate.lyrics)
                if (!usableProviderLyrics(parsed)) {
                    hadProviderFailure = true
                    continue
                }
                val timingKind = lyricsTimingKind(parsed)
                val synced = timingKind != LyricsTimingKind.UNSYNCED
                val bestSynced = bestTimingKind != LyricsTimingKind.UNSYNCED
                val better =
                    if (preferWordSynced && timingKind != bestTimingKind) {
                        timingKind > bestTimingKind
                    } else {
                        (synced && !bestSynced) ||
                            (
                                synced == bestSynced &&
                                    (
                                        providerIndex < bestProviderIndex ||
                                            (providerIndex == bestProviderIndex && timingKind > bestTimingKind)
                                    )
                            )
                    }
                if (finalResult == null || better) {
                    finalResult = candidate
                    bestTimingKind = timingKind
                    bestProviderIndex = providerIndex
                    currentCoroutineContext().ensureActive()
                    onLyricsAvailable(candidate)
                }
            }
        }

        // Offline, provider requests only time out; keep what is saved and cache no miss.
        if (!isOnline()) return finalResult

        for ((index, provider) in providers.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (bestTimingKind >= preferredTiming && index >= bestProviderIndex) continue
            val fetch = fetchProviderLyrics(lookupVideoId, title, artist, duration, album, provider, isVideoContext = isVideoContext)
            acceptFetch(fetch, index)
            if (bestTimingKind >= preferredTiming && index >= bestProviderIndex) break
        }

        val selectedResult = finalResult
        if (skipCache && selectedResult == null && !cachedLyrics?.lyrics.isNullOrBlank()) return null
        if (databaseDao != null && selectedResult?.isComplete != false && (selectedResult != null || !hadProviderFailure)) {
            currentCoroutineContext().ensureActive()
            val offsetMs = savedLyricsOffset(videoId)
            var expected = cachedLyrics
            var stored: LyricsEntity?
            do {
                stored =
                    databaseDao.cacheLyricsIfUnchanged(
                        cachedLyrics?.takeIf { !skipCache && cachedResult != null && selectedResult === cachedResult }
                            ?: LyricsEntity(
                                id = videoId,
                                lyrics = selectedResult?.lyrics.orEmpty(),
                                provider = selectedResult?.provider ?: LyricsEntity.LYRICS_NOT_FOUND,
                                offsetMs = offsetMs,
                                missLookupKey = if (selectedResult == null) Json.encodeToString(lookupKey) else null,
                                missExpiresAt = if (selectedResult == null) nowMs() + NEGATIVE_CACHE_TTL_MS else null,
                            ),
                        expected = expected,
                        allowLegacyOverwrite = skipCache,
                    )
                if (stored == null || stored.isLegacyProtected || stored.isUserSelected || isLocalLyricsProvider(stored.provider) ||
                    selectedResult == null ||
                    !prefersLyrics(selectedResult, LyricsWithProviderModel(stored.lyrics, stored.provider), providers, preferWordSynced)
                ) {
                    break
                }
                expected = stored
            } while (true)
            return cachedLyricsResult(stored, providers)
        }

        return getUserLyrics(videoId)?.let { LyricsWithProviderModel(it, USER_LYRICS_PROVIDER, isUserSelected = true) } ?: selectedResult
    }

    fun getProviderResultsFlow(
        videoId: String?,
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        preferredProviders: List<LyricsProvider> = LyricsProvider.userConfigurable + LyricsProvider.afterUserLyricsFallbacks,
        failOnError: Boolean = false,
    ): Flow<LyricsProviderResult> {
        val providers = preferredProviders.filter { it != LyricsProvider.AUTO }.distinct()
        val semaphore = Semaphore(PROVIDER_RESULTS_CONCURRENCY)
        val rawFlow =
            channelFlow {
                for (provider in providers) {
                    launch {
                        val results =
                            semaphore.withPermit {
                                fetchProviderLyricsResults(videoId, title, artist, duration, album, provider, failOnError)
                            }
                        for (result in results) {
                            val document = LyricsUtils.parseMlxDocument(result.lyrics)
                            val parsed = document?.lines ?: LyricsUtils.parseLyrics(result.lyrics)
                            if (provider != LyricsProvider.USER && !usableProviderLyrics(parsed)) continue

                            send(
                                LyricsProviderResult(
                                    provider = provider,
                                    providerName = lyricsProviderLabel(result.provider, document) ?: result.provider,
                                    lyrics = result.lyrics,
                                    timingKind = lyricsTimingKind(parsed),
                                    song =
                                        MlxSong(
                                            title = document?.song?.title?.takeIf(String::isNotBlank) ?: title,
                                            artist = document?.song?.artist?.takeIf(String::isNotBlank) ?: artist,
                                            album = document?.song?.album?.takeIf(String::isNotBlank) ?: album,
                                            durationMs = document?.song?.durationMs?.takeIf { it > 0 } ?: duration,
                                        ),
                                    preview = lyricsResultPreview(parsed),
                                ),
                            )
                        }
                    }
                }
            }
        return if (providerResultsDispatcher != null) rawFlow.flowOn(providerResultsDispatcher) else rawFlow
    }

    suspend fun getProviderResults(
        videoId: String?,
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        preferredProviders: List<LyricsProvider> = LyricsProvider.userConfigurable + LyricsProvider.afterUserLyricsFallbacks,
        failOnError: Boolean = false,
    ): List<LyricsProviderResult> {
        val providerOrder =
            preferredProviders
                .filter { it != LyricsProvider.AUTO }
                .distinct()
                .withIndex()
                .associate { (index, provider) -> provider to index }
        return getProviderResultsFlow(
            videoId = videoId,
            title = title,
            artist = artist,
            duration = duration,
            album = album,
            preferredProviders = preferredProviders,
            failOnError = failOnError,
        ).toList()
            .sortedBy { providerOrder[it.provider] ?: Int.MAX_VALUE }
    }

    private suspend fun fetchProviderLyrics(
        videoId: String?,
        title: String,
        artist: String,
        duration: Long?,
        album: String?,
        provider: LyricsProvider,
        allSources: Boolean = false,
        isVideoContext: Boolean = false,
    ): ProviderLyricsFetch {
        val normalizedVideoId = videoId?.takeIf { it.isNotBlank() }
        return try {
            withTimeoutOrNull(
                (if (provider == LyricsProvider.LYPRIO) LyprioLyricsProvider.SEARCH_TIMEOUT_MS else PROVIDER_TIMEOUT_MS).milliseconds,
            ) {
                ProviderLyricsFetch(
                    lyrics =
                        if (allSources) {
                            lyricsClient.getLyricsResults(title, artist, duration, album, normalizedVideoId, provider, isVideoContext)
                        } else {
                            listOfNotNull(
                                lyricsClient.getLyrics(
                                    title,
                                    artist,
                                    duration,
                                    album,
                                    normalizedVideoId,
                                    provider,
                                    isVideoContext,
                                    singleAttempt = provider in LyricsProvider.lyprioFallbacks,
                                ),
                            )
                        },
                )
            } ?: ProviderLyricsFetch(failed = true)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            ProviderLyricsFetch(failed = true)
        }
    }

    private suspend fun fetchProviderLyricsResults(
        videoId: String?,
        title: String,
        artist: String,
        duration: Long?,
        album: String?,
        provider: LyricsProvider,
        failOnError: Boolean,
    ): List<LyricsWithProviderModel> {
        if (provider ==
            LyricsProvider.USER
        ) {
            return listOfNotNull(
                videoId
                    ?.let { databaseDao?.cachedLyrics(it) }
                    ?.let { it.userLyrics ?: it.stashedUserLyrics }
                    ?.let { LyricsWithProviderModel(it, USER_LYRICS_PROVIDER, isUserSelected = true) },
            )
        }
        val result = fetchProviderLyrics(videoId, title, artist, duration, album, provider, allSources = true)
        check(!failOnError || !result.failed) { "Lyrics provider search failed: $provider" }
        return result.lyrics
    }

    private data class ProviderLyricsFetch(
        val lyrics: List<LyricsWithProviderModel> = emptyList(),
        val failed: Boolean = false,
    )

    suspend fun getCachedLyricsMissExpiry(
        videoId: String,
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        preferredProviders: List<LyricsProvider>,
        isVideoContext: Boolean = false,
        preferVideoProviders: Boolean = false,
    ): Long? =
        cachedMissExpiry(
            databaseDao?.cachedLyrics(videoId),
            lyricsLookupKey(videoId, title, artist, duration, album, preferredProviders, isVideoContext, preferVideoProviders),
        )

    private fun cachedMissExpiry(
        entity: LyricsEntity?,
        lookupKey: LyricsLookupKey,
    ): Long? {
        if (entity?.provider != LyricsEntity.LYRICS_NOT_FOUND || entity.missLookupKey != Json.encodeToString(lookupKey)) return null
        val expiresAt = entity.missExpiresAt ?: return null
        return expiresAt.takeIf { nowMs() in (it - NEGATIVE_CACHE_TTL_MS) until it }
    }

    private fun lyricsLookupKey(
        videoId: String,
        title: String,
        artist: String,
        duration: Long?,
        album: String?,
        preferredProviders: List<LyricsProvider>,
        isVideoContext: Boolean,
        preferVideoProviders: Boolean,
    ): LyricsLookupKey {
        val providers =
            (preferredProviders + if (isVideoContext) listOf(LyricsProvider.SIMPMUSIC) else emptyList())
                .filter {
                    it != LyricsProvider.AUTO
                }.distinct()
                .let {
                    if (preferVideoProviders) {
                        (
                            LyricsProvider.afterUserLyricsFallbacks.filter { fallback ->
                                fallback in it
                            } + it
                        ).distinct()
                    } else {
                        it
                    }
                }.let(LyricsProvider::automaticFetchOrder)
        return LyricsLookupKey(
            videoId,
            title,
            artist,
            duration,
            album,
            providers,
            isVideoContext,
            Settings.shared.preferWordSyncedLyrics,
        )
    }

    @Serializable
    private data class LyricsLookupKey(
        val videoId: String,
        val title: String,
        val artist: String,
        val duration: Long?,
        val album: String?,
        val providers: List<LyricsProvider>,
        val isVideoContext: Boolean,
        val preferWordSynced: Boolean = false,
    )

    suspend fun selectProviderResult(
        videoId: String,
        result: LyricsProviderResult,
    ): LyricsProviderResult {
        if (result.provider == LyricsProvider.USER) {
            databaseDao?.restoreStashedUserLyrics(videoId)
            return getUserLyrics(videoId)?.let(::userProviderResult) ?: result
        }
        // An explicit provider choice replaces the User fork; keep it so the User entry can restore it.
        databaseDao?.stashUserLyrics(videoId)
        databaseDao?.saveLyrics(
            LyricsEntity(
                id = videoId,
                lyrics = result.lyrics,
                provider = result.providerName,
                isUserSelected = true,
            ),
        )
        return result
    }

    private fun userProviderResult(lyrics: String): LyricsProviderResult =
        LyricsProviderResult(
            LyricsProvider.USER,
            USER_LYRICS_PROVIDER,
            lyrics,
            lyricsTimingKind(LyricsUtils.parseLyrics(lyrics)),
            preview = lyricsResultPreview(LyricsUtils.parseLyrics(lyrics)),
        )

    suspend fun getLyricsOffset(videoId: String): Int = savedLyricsOffset(videoId)

    suspend fun getVideoSpecificLyrics(
        videoId: String,
        title: String,
        artist: String,
        duration: Long?,
        album: String? = null,
        skipCache: Boolean = false,
        onLyricsAvailable: suspend (LyricsWithProviderModel) -> Unit = {},
    ): LyricsWithProviderModel? {
        getUserLyrics(videoId)?.let { return LyricsWithProviderModel(it, USER_LYRICS_PROVIDER, isUserSelected = true) }
        val providers = (configuredLyricsProviders() + LyricsProvider.SIMPMUSIC).filter { it in VIDEO_SPECIFIC_LYRICS_PROVIDERS }
        val cached =
            databaseDao
                ?.cachedLyrics(videoId)
                ?.takeIf {
                    it.provider != LyricsEntity.LYRICS_NOT_FOUND && it.lyrics.isNotBlank() &&
                        (
                            it.isLegacyProtected || isLocalLyricsProvider(it.provider) ||
                                usableProviderLyrics(LyricsUtils.parseLyrics(it.lyrics))
                        )
                }?.let { LyricsWithProviderModel(it.lyrics, it.provider, isUserSelected = it.isUserSelected || it.isLegacyProtected) }
        if (!skipCache && cached != null && (cached.isUserSelected || isLocalLyricsProvider(cached.provider))) return cached
        var bestResult =
            cached?.takeIf {
                !skipCache && (isRetiredLyricsProvider(it.provider) || providerPriority(it.provider, providers) != Int.MAX_VALUE)
            }
        bestResult?.let { onLyricsAvailable(it) }
        for ((index, provider) in providers.withIndex()) {
            currentCoroutineContext().ensureActive()
            val results = fetchProviderLyrics(videoId, title, artist, duration, album, provider, isVideoContext = true)
            for (result in results.lyrics) {
                if (!usableProviderLyrics(LyricsUtils.parseLyrics(result.lyrics))) continue
                val current = bestResult
                if (current == null || prefersLyrics(result, current, providers, Settings.shared.preferWordSyncedLyrics)) {
                    bestResult = result
                    currentCoroutineContext().ensureActive()
                    onLyricsAvailable(result)
                }
            }
            val best = bestResult
            if (best != null && LyricsUtils.hasPlaybackTiming(LyricsUtils.parseLyrics(best.lyrics)) &&
                providerPriority(best.provider, providers) <= index
            ) {
                break
            }
        }
        return bestResult
    }

    suspend fun setLyricsOffset(
        videoId: String,
        offsetMs: Int,
    ): Boolean {
        val dao = databaseDao ?: return false
        dao.setLyricsOffset(videoId, offsetMs)
        return true
    }

    private suspend fun savedLyricsOffset(videoId: String): Int =
        databaseDao?.lyricsOffset(videoId) ?: databaseDao?.legacyLyricsOffset(videoId) ?: 0

    suspend fun getRetimedMvLyrics(
        videoId: String,
        richLyrics: MlxDocument,
        title: String? = null,
        artist: String? = null,
        duration: Long? = null,
        album: String? = null,
        minimumScore: Float = MusicVideoLyricsRetimer.SCORE_MEDIUM_CONFIDENCE,
    ): MlxDocument? {
        if (richLyrics.meta.ignoreRetiming || lyricsTimingKind(richLyrics.lines) == LyricsTimingKind.UNSYNCED) return null
        val unisonResult =
            try {
                lyricsClient.getLyrics(
                    title = title ?: richLyrics.song.title.orEmpty(),
                    artist = artist ?: richLyrics.song.artist.orEmpty(),
                    duration = duration,
                    album = album,
                    videoId = videoId,
                    provider = LyricsProvider.UNISON,
                    isVideoContext = true,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

        if (unisonResult != null) {
            val unisonDoc = withContext(Dispatchers.Default) { LyricsUtils.parseMlxDocument(unisonResult.lyrics) }
            if (unisonDoc != null) {
                val retimed =
                    withContext(Dispatchers.Default) {
                        MusicVideoLyricsRetimer.retimeLyrics(richLyrics, unisonDoc.toTranscriptCues())
                    }
                if (retimed != null && retimed.score >= minimumScore) {
                    return retimed.document
                }
            }
        }

        val api = youtubeLyricsApi ?: return null
        val subtitleProvider = YouTubeSubtitleLyricsProvider(api)

        val allCueTracks = subtitleProvider.getAllTranscriptCueTracks(videoId)
        if (allCueTracks.isEmpty()) return null

        val finalResult =
            withContext(Dispatchers.Default) {
                var bestResult: MusicVideoLyricsRetimer.RetimedLyricsResult? = null
                for (cues in allCueTracks) {
                    currentCoroutineContext().ensureActive()
                    val result = MusicVideoLyricsRetimer.retimeLyrics(richLyrics, cues) ?: continue
                    if (result.score >= minimumScore &&
                        (bestResult == null || result.score > bestResult.score)
                    ) {
                        bestResult = result
                    }
                    if (result.score >= MusicVideoLyricsRetimer.SCORE_PRECISE_CONFIDENCE) break
                }
                bestResult
            } ?: return null

        return finalResult.document
    }

    private fun MlxDocument.toTranscriptCues(): List<YouTubeTranscriptCue> =
        lines.mapIndexedNotNull { index, line ->
            val text =
                line.words
                    ?.filterNot { it.isBackground }
                    ?.joinToString("") { it.text + if (it.hasTrailingSpace) " " else "" }
                    ?.trim()
                    ?.ifBlank { line.text }
                    ?: line.text
            if (text.isBlank() || line.time < 0L) {
                null
            } else {
                val endMs = line.endTime ?: lines.getOrNull(index + 1)?.time ?: (line.time + 5_000L)
                YouTubeTranscriptCue(
                    text = text,
                    startMs = line.time,
                    durationMs = (endMs - line.time).coerceAtLeast(1L),
                )
            }
        }

    suspend fun enrichLyricsEntries(
        entries: List<LyricsEntry>,
        onDictionaryPreparation: suspend () -> Unit = {},
    ): List<LyricsEntry> {
        if (entries.isEmpty()) return entries
        var enriched = entries
        val nonEmpty =
            entries.mapIndexedNotNull { index, entry ->
                if (entry.text.isNotBlank() ||
                    !entry.words.isNullOrEmpty() ||
                    !entry.backgroundText.isNullOrBlank()
                ) {
                    index to entry
                } else {
                    null
                }
            }
        if (nonEmpty.isEmpty()) return enriched


        val sourceLines = nonEmpty.map { (_, entry) -> translationSourceLine(entry) }
        val dictionaryDetectionText = romanizationDetectionText(entries)
        val enabledLanguages =
            Settings.shared.lyricsRomanizeLanguages
                .split(',')
                .mapNotNull { part ->
                    val pieces = part.split(':', limit = 2)
                    pieces.getOrNull(0)?.takeIf { pieces.getOrNull(1)?.toBooleanStrictOrNull() ?: false }
                }.toSet()
        val prepareDictionary: suspend () -> Boolean = {
            onDictionaryPreparation()
            prepareDictionaries(dictionaryDetectionText, enabledLanguages)
        }
        val romanizationEnabled = Settings.shared.isLyricsRomanizationActive
        val needsDictionary =
            nonEmpty.any { (index, _) -> needsDictionaryPreparation(enriched[index], romanizationEnabled) }
        val dictionariesReady =
            if (enabledLanguages.isNotEmpty() && needsDictionary) {
                currentCoroutineContext().ensureActive()
                LyricsRomanizer.prepareDictionariesIfNeeded(dictionaryDetectionText, enabledLanguages, prepareDictionary)
            } else {
                false
            }
        if (romanizationEnabled && enabledLanguages.isNotEmpty()) {
            val fullText = sourceLines.joinToString("\n")
            enriched =
                withContext(Dispatchers.Default) {
                    val coroutineContext = currentCoroutineContext()
                    val romanized = enriched.toMutableList()
                    nonEmpty.forEachIndexed { i, (index, entry) ->
                        coroutineContext.ensureActive()
                        if (!romanized[index].romanizedText.isNullOrBlank() &&
                            romanized[index].romanizedWords.orEmpty().none { it.isBackground && it.romanizationPending }
                        ) {
                            return@forEachIndexed
                        }
                        if (hasCompleteRomanizedWords(romanized[index])) {
                            romanizedWordText(romanized[index].romanizedWords)?.let { text ->
                                romanized[index] = romanized[index].copy(romanizedText = text)
                                return@forEachIndexed
                            }
                        }
                        val lineToRomanize = sourceLines[i]
                        if (!entry.words.isNullOrEmpty()) {
                            val wordRoman =
                                LyricsRomanizer.romanizeWords(
                                    fullText = dictionaryDetectionText,
                                    line = lineToRomanize,
                                    words = entry.words,
                                    enabledLanguages = enabledLanguages,
                                    cyrillicByLine = Settings.shared.lyricsRomanizeCyrillicByLine,
                                    dictionariesReady = dictionariesReady,
                                )
                            if (wordRoman != null) {
                                val romanizedWords = mergeRomanizedWords(romanized[index], wordRoman.second, includesBacking = true)
                                val mainRomanText =
                                    romanizedWords
                                        .filter { !it.isBackground }
                                        .joinToString("") { it.text + if (it.hasTrailingSpace) " " else "" }
                                        .trim()
                                        .ifBlank { wordRoman.first }
                                romanized[index] =
                                    romanized[index].copy(
                                        romanizedText =
                                            romanized[index].romanizedText?.takeIf(String::isNotBlank)
                                                ?: mainRomanText.takeUnless { romanizedWords.any(WordTimestamp::romanizationPending) },
                                        romanizedWords = romanizedWords,
                                    )
                            }
                        } else {
                            val roman =
                                LyricsRomanizer.romanize(
                                    fullText = fullText,
                                    line = lineToRomanize,
                                    enabledLanguages = enabledLanguages,
                                    cyrillicByLine = Settings.shared.lyricsRomanizeCyrillicByLine,
                                )
                            if (!roman.isNullOrBlank()) {
                                romanized[index] = romanized[index].copy(romanizedText = roman)
                            }
                        }
                    }
                    romanized
                }
        }

        if (enriched.none { !it.romanizedText.isNullOrBlank() }) return enriched
        return withContext(Dispatchers.Default) { enriched.map { it.withAlignedRomanizedWords() } }
    }

    suspend fun clearFetchedLyrics(): Int = databaseDao?.clearFetchedLyrics() ?: 0

    suspend fun getUserLyrics(videoId: String): String? = databaseDao?.cachedLyrics(videoId)?.userLyrics

    suspend fun getUserLyricsDraft(videoId: String): String? = databaseDao?.cachedLyrics(videoId)?.userLyricsDraft

    suspend fun saveCustomLyrics(
        videoId: String,
        lyricsText: String,
        draft: String? = null,
    ) {
        checkNotNull(databaseDao).saveUserLyrics(videoId, lyricsText, draft)
    }

    suspend fun revertUserLyrics(videoId: String) {
        checkNotNull(databaseDao).saveUserLyrics(videoId, null, null)
    }

    private companion object {
        const val AI_TRANSLATION_CACHE_VERSION = "v6"
        val LEGACY_AI_TRANSLATION_CACHE_VERSIONS = listOf("v2", "v3", "v4", "v5")
        const val PROVIDER_TIMEOUT_MS = 10_000L
        const val PROVIDER_RESULTS_CONCURRENCY = 12
        const val NEGATIVE_CACHE_TTL_MS = 7 * 24 * 60 * 60_000L
    }
}

