/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.remoteapi

import com.metrolist.shared.api.YouTubeRepository
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.PlaylistEntity
import com.metrolist.shared.db.entities.toSongItem
import com.metrolist.shared.db.hasCompleteStoredSongs
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.playlistLibraryKey
import com.metrolist.shared.playlist.LibraryBookmarkMutations
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.playback.PlaybackController
import com.metrolist.shared.ui.playback.PlaybackUiState
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.viewmodels.currentLibraryAccountKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** One operation of the remote API. Both the JSON endpoints and the MCP adapter run these handlers. */
class ApiOperation(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val handler: suspend (arguments: JsonObject) -> JsonElement,
)

/** Thrown by operations for invalid input or unavailable state; the message and details are shown to the client. */
class ApiException(
    message: String,
    val details: JsonObject? = null,
) : Exception(message)

/** Fixed text for unexpected failures; the cause is logged locally and never sent to the client. */
internal const val API_INTERNAL_ERROR_MESSAGE = "The operation failed."

internal fun errorJson(
    message: String,
    details: JsonObject?,
): JsonObject =
    buildJsonObject {
        put("error", message)
        details?.forEach { (key, value) -> put(key, value) }
    }

/** The operations a transport can run, looked up by name. */
class ApiOperations(
    val list: List<ApiOperation>,
) {
    private val byName = list.associateBy { it.name }

    suspend fun call(
        name: String,
        arguments: JsonObject,
    ): ApiCallResult {
        val operation = byName[name] ?: return ApiCallResult.UnknownOperation
        return try {
            ApiCallResult.Success(operation.handler(arguments))
        } catch (error: CancellationException) {
            throw error
        } catch (error: ApiException) {
            ApiCallResult.Rejected(error.message.orEmpty(), error.details)
        } catch (error: Exception) {
            Logger.e(LOG_TAG, "Operation $name failed", error)
            ApiCallResult.Failed
        }
    }
}

private const val LOG_TAG = "RemoteApi"

/** The outcome of running an operation, shared by every transport. */
sealed interface ApiCallResult {
    data class Success(
        val value: JsonElement,
    ) : ApiCallResult

    /** An error the operation reported on purpose, safe to show to the client. */
    data class Rejected(
        val message: String,
        val details: JsonObject?,
    ) : ApiCallResult

    data object UnknownOperation : ApiCallResult

    /** An unexpected failure; the client only learns that it happened. */
    data object Failed : ApiCallResult
}

/**
 * Library and playback operations for remote clients. Descriptions and errors are protocol text read by the
 * client or its model, not app UI, so they are not localized. Authorization happens before an operation runs, in
 * [RemoteApiService].
 */
class RemoteApi(
    private val database: MusicDatabase,
    private val repository: YouTubeRepository,
    private val playback: PlaybackController,
) {
    val operations: ApiOperations =
        ApiOperations(
            listOf(
                ApiOperation(
                    name = "search_songs",
                    description = "Search YouTube Music for songs. Returns video IDs that other tools accept.",
                    inputSchema =
                        objectSchema(required = listOf("query")) {
                            stringProperty("query", "Search text, for example an artist and song title.")
                            integerProperty("limit", "Maximum number of results, 1 to $MAX_SEARCH_RESULTS. Defaults to 10.")
                        },
                    handler = ::searchSongs,
                ),
                ApiOperation(
                    name = "list_playlists",
                    description = "List the playlists in the Metrolist library with their IDs and song counts.",
                    inputSchema = objectSchema {},
                    handler = { listPlaylists() },
                ),
                ApiOperation(
                    name = "get_playlist",
                    description = "Get the songs saved in a library playlist.",
                    inputSchema =
                        objectSchema(required = listOf("playlist_id")) {
                            stringProperty("playlist_id", "Playlist ID from list_playlists or create_playlist.")
                        },
                    handler = ::getPlaylist,
                ),
                ApiOperation(
                    name = "play",
                    description = "Replace the queue and start playback, either with a library playlist or with a list of video IDs.",
                    inputSchema =
                        objectSchema {
                            stringProperty("playlist_id", "Library playlist to play.")
                            objectProperty("video_ids") {
                                put("type", "array")
                                put("description", "Video IDs to play in order, used when playlist_id is absent.")
                                putJsonObject("items") { put("type", "string") }
                            }
                            booleanProperty("shuffle", "Shuffle the songs. Defaults to false.")
                        },
                    handler = ::play,
                ),
                ApiOperation(
                    name = "playback_control",
                    description = "Control the current playback.",
                    inputSchema =
                        objectSchema(required = listOf("action")) {
                            objectProperty("action") {
                                put("type", "string")
                                putJsonArray("enum") { PlaybackAction.entries.forEach { add(JsonPrimitive(it.id)) } }
                            }
                        },
                    handler = ::playbackControl,
                ),
                ApiOperation(
                    name = "now_playing",
                    description = "Get the current song, playback state and queue length.",
                    inputSchema = objectSchema {},
                    handler = { nowPlaying() },
                ),
            ),
        )

    private suspend fun searchSongs(arguments: JsonObject): JsonElement {
        val query = arguments.requireString("query")
        val limit = (arguments.int("limit") ?: DEFAULT_SEARCH_RESULTS).coerceIn(1, MAX_SEARCH_RESULTS)
        val page = repository.searchFiltered(query, SearchFilter.SONG)
        val songs = page.items.filterIsInstance<SongItem>().take(limit)
        if (songs.isEmpty() && page.onlineSearchFailed) throw ApiException("YouTube Music search failed.")
        return buildJsonArray { songs.forEach { add(it.toJson()) } }
    }

    private fun isVisible(playlist: PlaylistEntity): Boolean {
        if (playlist.isLocal) return true
        if (playlist.bookmarkedAt == null) return false
        // Stored remote bookmarks have no owner. Wait for this account's refresh or an explicit bookmark.
        LibraryBookmarkMutations.choice(playlistLibraryKey(playlist.browseId ?: playlist.id))?.let { return it }
        return Settings.shared.lastLibraryRefreshAccount == currentLibraryAccountKey() ||
            (!repository.canManagePlaylists() && Settings.shared.innerTubeCookie.isBlank())
    }

    private suspend fun listPlaylists(): JsonElement {
        val playlists = database.dao().libraryPlaylistsWithCounts()
        return buildJsonArray {
            playlists.forEach { row ->
                if (isVisible(row.playlist)) add(row.playlist.toJson(row.songCount))
            }
        }
    }

    private suspend fun getPlaylist(arguments: JsonObject): JsonElement {
        val playlist = requirePlaylist(arguments.requireString("playlist_id"))
        val songs = playlistSongs(playlist)
        return buildJsonObject {
            put("playlist", playlist.toJson(songs.size))
            putJsonArray("songs") { songs.forEach { add(it.toJson()) } }
        }
    }

    // Main orders overlapping lookups without cancelling playback until a request has playable songs.
    private var nextPlayId = 0L
    private var appliedPlayId = 0L
    private var appliedGeneration: Long? = null

    private suspend fun play(arguments: JsonObject): JsonElement {
        val playlistId = arguments.string("playlist_id")
        val videoIds =
            (arguments["video_ids"] as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
        if (playlistId == null && videoIds.isEmpty()) throw ApiException("Pass playlist_id or video_ids.")

        val (requestId, initialGeneration) =
            withContext(Dispatchers.Main) {
                nextPlayId++
                nextPlayId to playback.explicitPlaybackGeneration
            }
        val songs =
            if (playlistId != null) {
                playlistSongs(requirePlaylist(playlistId))
            } else {
                songsForVideoIds(videoIds)
            }
        val playable = BlockedContent.filterPlayableSongs(songs)
        if (playable.isEmpty()) throw ApiException("There are no playable songs.")
        // Without "shuffle" the queue plays in order, even when the player keeps shuffle on across queues.
        val shuffle = arguments.boolean("shuffle") == true
        withContext(Dispatchers.Main) {
            val current = playback.explicitPlaybackGeneration
            // Only an earlier API request may have advanced playback during this lookup.
            if (requestId <= appliedPlayId || (current != initialGeneration && current != appliedGeneration)) {
                throw ApiException("Playback was changed before this request finished, so it was not applied.")
            }
            val generation = playback.reserveExplicitPlaybackGeneration()
            appliedPlayId = requestId
            appliedGeneration = generation
            playback.playQueueAtGeneration(generation, playable, shuffle)
        }
        return buildJsonObject { put("queued_songs", playable.size) }
    }

    private suspend fun playbackControl(arguments: JsonObject): JsonElement {
        val id = arguments.requireString("action")
        val action =
            PlaybackAction.entries.firstOrNull { it.id == id }
                ?: throw ApiException("Unknown action: $id")
        withContext(Dispatchers.Main) {
            when (action) {
                PlaybackAction.PAUSE -> playback.pausePlayback()
                PlaybackAction.RESUME -> playback.resumePlayback()
                PlaybackAction.TOGGLE -> playback.togglePlayPause()
                PlaybackAction.NEXT -> playback.skipToNext()
                PlaybackAction.PREVIOUS -> playback.skipToPrevious()
            }
        }
        return nowPlaying()
    }

    private suspend fun nowPlaying(): JsonElement {
        val state = currentPlaybackState()
        val durationMs = state.durationMs
        return buildJsonObject {
            state.currentSong?.let { put("song", it.toJson()) }
            put("is_playing", state.isPlaying)
            put("position_seconds", state.positionMs / 1000)
            if (durationMs > 0) put("duration_seconds", durationMs / 1000)
            put("queue_length", state.queue.size)
            put("queue_index", state.currentQueueIndex)
            state.queueTitle?.let { put("queue_title", it) }
        }
    }

    // Android only updates the playback state while something collects it, so collect briefly before reading it.
    private suspend fun currentPlaybackState(): PlaybackUiState {
        withTimeoutOrNull(STATE_REFRESH_MS) { playback.state.collect {} }
        return playback.state.value
    }

    private suspend fun requirePlaylist(id: String): PlaylistEntity =
        database
            .dao()
            .playlist(id)
            .first()
            ?.playlist
            ?.takeIf(::isVisible)
            ?: throw ApiException("No playlist with ID $id. Use list_playlists to find one.")

    private suspend fun playlistSongs(playlist: PlaylistEntity): List<SongItem> {
        val session = repository.playbackTrackingSession()
        val stored =
            database
                .dao()
                .playlistSongs(playlist.id)
                .first()
                .map { it.toSongItem() }
        val remoteId = playlist.browseId ?: return stored
        if (playlist.hasCompleteStoredSongs(stored)) return stored

        val firstPage = repository.getPlaylistPageData(remoteId, applyContentFilters = false)
        val page = repository.completePlaylistPage(firstPage, applyContentFilters = false)
        if (!repository.isPlaybackTrackingSessionCurrent(session) || requirePlaylist(playlist.id).browseId != remoteId) {
            throw ApiException("The playlist or account changed during loading. Try again.")
        }
        return page.songs
    }

    private suspend fun songsForVideoIds(videoIds: List<String>): List<SongItem> {
        val known =
            videoIds.associateWith { id ->
                database
                    .dao()
                    .song(id)
                    .first()
                    ?.toSongItem()
            }
        val missing = known.filterValues { it == null }.keys.toList()
        val fetched = if (missing.isEmpty()) emptyMap() else repository.getSongsMetadata(missing).associateBy { it.id }
        return videoIds.mapNotNull { id -> known[id] ?: fetched[id] }
    }

    private enum class PlaybackAction(
        val id: String,
    ) {
        PAUSE("pause"),
        RESUME("resume"),
        TOGGLE("toggle"),
        NEXT("next"),
        PREVIOUS("previous"),
    }

    private companion object {
        const val DEFAULT_SEARCH_RESULTS = 10
        const val MAX_SEARCH_RESULTS = 50
        const val STATE_REFRESH_MS = 300L
    }
}

private fun SongItem.toJson(): JsonObject =
    buildJsonObject {
        put("video_id", id)
        put("title", title)
        put("artists", artists.joinToString(", ") { it.name })
        album?.let { put("album", it.name) }
        duration?.let { put("duration_seconds", it) }
    }

private fun PlaylistEntity.toJson(songCount: Int?): JsonObject =
    buildJsonObject {
        put("playlist_id", id)
        put("name", name)
        songCount?.let { put("song_count", it) }
        put("editable", isEditable)
        browseId?.let { put("youtube_playlist_id", it) }
    }

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)

private fun JsonObject.requireString(key: String): String = string(key) ?: throw ApiException("Missing required argument: $key")

private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private class SchemaBuilder {
    val properties = mutableMapOf<String, JsonElement>()

    fun objectProperty(
        name: String,
        content: JsonObjectBuilder.() -> Unit,
    ) {
        properties[name] = buildJsonObject(content)
    }

    fun stringProperty(
        name: String,
        description: String,
    ) = property(name, "string", description)

    fun integerProperty(
        name: String,
        description: String,
    ) = property(name, "integer", description)

    fun booleanProperty(
        name: String,
        description: String,
    ) = property(name, "boolean", description)

    private fun property(
        name: String,
        type: String,
        description: String,
    ) {
        objectProperty(name) {
            put("type", type)
            put("description", description)
        }
    }
}

private fun objectSchema(
    required: List<String> = emptyList(),
    content: SchemaBuilder.() -> Unit,
): JsonObject {
    val builder = SchemaBuilder().apply(content)
    return buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(builder.properties))
        if (required.isNotEmpty()) putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
    }
}
