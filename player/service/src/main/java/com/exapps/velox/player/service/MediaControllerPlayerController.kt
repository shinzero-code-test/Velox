package com.exapps.velox.player.service

import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.exapps.velox.core.data.preferences.UserSettingsPreferences
import com.exapps.velox.core.domain.audio.IntroOutroKind
import com.exapps.velox.core.domain.audio.TrackAnalysisService
import com.exapps.velox.core.domain.model.MediaItem
import com.exapps.velox.core.domain.model.MediaType
import com.exapps.velox.core.domain.player.PlaybackState
import com.exapps.velox.core.domain.player.PlaybackStatus
import com.exapps.velox.core.domain.player.PlaybackPositionStore
import com.exapps.velox.core.domain.player.PlayerController
import com.exapps.velox.core.domain.player.PlayerTrack
import com.exapps.velox.core.domain.player.RepeatMode
import com.exapps.velox.core.domain.player.TrackType
import com.exapps.velox.player.engine.Media3PlayerAccessor
import com.exapps.velox.player.engine.subtitleMimeTypeFor
import com.exapps.velox.player.engine.toMedia3MediaItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import androidx.media3.common.MediaItem as Media3MediaItem
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks as Media3Tracks

/**
 * The one place outside `:player:service` itself that is allowed to know Media3
 * exists (see the `PlayerController` doc comment in `:core:domain`). Everything an
 * app-level `ViewModel` calls here is translated into `MediaController` calls
 * against the session `VeloxPlaybackService` hosts.
 *
 * Known Phase 0 simplification: the queue is tracked locally (via [queueById]) and
 * matched back up to the Media3 controller's reported item index, rather than
 * round-tripping full `MediaItem` payloads through Media3's own metadata — that
 * keeps this class simple as long as playback is always started from within the
 * app. A voice-assistant / Android Auto entry point (Phase 2+) would need the
 * reverse mapping done properly. See PROGRESS.md.
 */
@Singleton
class MediaControllerPlayerController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val userSettings: UserSettingsPreferences,
    private val positionStore: PlaybackPositionStore,
    // Phase 3 / Wave 3 / Round 2 — silent-intro skip. The service
    // exposes "schedule first-listen analysis" and "look up the
    // saved intro row for this track". The player controller calls
    // both: the first play triggers analysis in the background,
    // every play consults the (possibly already-populated) intro
    // row to decide whether to seek past the silence run.
    private val analysisService: TrackAnalysisService,
) : PlayerController, Media3PlayerAccessor {

    /**
     * Media3 throws IllegalStateException when a MediaController (or Player) method
     * is touched off the looper it was built on — and the injected application scope runs
     * on Dispatchers.Default (position polling, callers from ViewModels, etc.), which
     * is exactly how the crash happened. Every controller interaction therefore runs
     * on this main-confined scope; commands are fire-and-forget because the
     * observable result surfaces through [state]/[tracks] StateFlows either way.
     */
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Serialises every user command (see [launchSerial]). Commands used to
     * each launch independently on [mainScope]: because [play] suspends on
     * DataStore reads before touching the controller, a `pause()` tapped
     * right after a new track could run *first* (nothing to pause) and the
     * pending play then started playback after the user had paused. The
     * mutex makes commands execute in issue order, each to completion.
     * Listener-driven work (position polling, resume-position saves) stays
     * outside the lock — polling is an unbounded loop and must never hold
     * it. The only wait inside a command is [awaitController]'s bounded
     * connect poll, so queued commands are delayed by at most that bound.
     */
    private val commandMutex = Mutex()

    private fun launchSerial(block: suspend () -> Unit) {
        mainScope.launch { commandMutex.withLock { block() } }
    }

    /** Bumped per reconnect so superseded connect attempts cannot assign a stale controller. Main-thread confined. */
    private var reconnectGeneration = 0

    /** Count of natural AUTO item transitions this process; published as [PlaybackState.autoTransitionSerial]. Main-thread confined. */
    private var autoTransitionSerial = 0L

    private val _state = MutableStateFlow(PlaybackState())
    override val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val _tracks = MutableStateFlow<List<PlayerTrack>>(emptyList())
    override val tracks: StateFlow<List<PlayerTrack>> = _tracks.asStateFlow()

    override val media3Player: Player?
        get() = controller

    private var controller: MediaController? = null
    private var queueById: Map<String, MediaItem> = emptyMap()
    private var positionPollingJob: Job? = null

    /** Our stable track ids → the (TrackGroup, index) needed for selection overrides. */
    private var trackSelectionRefs: Map<String, Pair<TrackGroup, Int>> = emptyMap()

    /**
     * M6 (player-stack review): [MediaSessionService] can be killed and restarted by
     * the platform (low memory, app update, etc.) but [MediaController] lives for the
     * whole process. When the service restarts the existing controller is bound to a
     * dead session — every method call would silently no-op or throw. We register
     * a disconnect listener that nulls the controller and kicks off a fresh connect
     * attempt; the next command (or [play] call) will see `controller == null` and
     * go through [awaitController] to wait for the new connect.
     *
     * Declared as a val (eagerly initialised) so the [init] block can pass it
     * to [MediaController.Builder.setListener]. The listener body is a thin
     * trampoline to [reconnectController] so the type checker doesn't have
     * to chase a self-reference inside a SAM lambda (which trips
     * "Type checking has run into a recursive problem" in Kotlin 2.0+).
     */
    /**
     * M6 (player-stack review): [MediaSessionService] can be killed and restarted
     * by the platform, but [MediaController] lives for the whole process.
     * When the service restarts the existing controller is bound to a dead
     * session — every method call would silently no-op or throw. We
     * register a disconnect listener that nulls the controller and kicks
     * off a fresh connect attempt; the next command (or [play] call)
     * will see `controller == null` and go through [awaitController] to
     * wait for the new connect.
     *
     * The listener is built as an explicit `object : Interface` rather
     * than a SAM lambda because [androidx.media3.session.MediaController.Listener]
     * is a regular Java interface (not `fun interface`) and the strict
     * SAM conversion in Kotlin 2.0 doesn't accept lambda shorthand for
     * regular Java interfaces. The reconnect logic lives in
     * [reconnectController] to keep the type checker out of self-reference
     * cycles.
     *
     * Declared with an explicit `lateinit var` so the [init] block can
     * assign the real instance — the `private val` form tripped
     * "does not have constructors" because the field initializer was being
     * parsed as a constructor call instead of an object expression.
     */
    private lateinit var mediaControllerListener: androidx.media3.session.MediaController.Listener

    private suspend fun reconnectController() {
        // M6: the controller died while the service restarts. Drop the
        // reference immediately and rebuild asynchronously.
        val thisGeneration = ++reconnectGeneration
        // Per the MediaController.Listener reference, onDisconnected is
        // also called after release() and the host does NOT need to call
        // release() on the disconnected controller — verified against
        // developer.android.com. Detach our player listener and drop the
        // reference instead. (A superseded *pending* connect below is a
        // different case: that controller was never disconnected, so it
        // is released when its future completes.)
        controller?.let { dead -> runCatching { dead.removeListener(playerListener) } }
        controller = null
        trackSelectionRefs = emptyMap()
        // Reset to idle so the UI cannot show "playing" over a dead
        // session while the reconnect runs; shuffle/repeat/speed
        // preferences survive, mirroring the STATE_IDLE reset below.
        _state.update {
            it.copy(
                status = PlaybackStatus.IDLE,
                isPlaying = false,
                currentItem = null, queue = emptyList(), currentIndex = -1,
                positionMs = 0, bufferedPositionMs = 0, durationMs = 0,
            )
        }
        attemptReconnect(thisGeneration, attempt = 1)
    }

    /**
     * One bounded connect attempt for [generation]; a failed attempt
     * retries with linear back-off up to [MAX_RECONNECT_ATTEMPTS]
     * instead of leaving every later command to burn the full
     * [awaitController] timeout against a permanently null controller.
     */
    private fun attemptReconnect(generation: Int, attempt: Int) {
        if (generation != reconnectGeneration) return
        val sessionToken = SessionToken(context, ComponentName(context, VeloxPlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken)
            // Pass the same listener so the new connection also wires up
            // disconnect detection; this is the only place we re-read the
            // listener field, and it's only read after this val is initialised
            // (the field is declared above [init], which is the only caller).
            .setListener(mediaControllerListener)
            .buildAsync()
        future.addListener(
            {
                if (generation != reconnectGeneration) {
                    // Superseded by a newer reconnect: never assign this
                    // controller, and release it so it cannot leak.
                    runCatching { future.get().release() }
                } else {
                    try {
                        controller = future.get().also { it.addListener(playerListener) }
                        syncStateFromController()
                        publishTracks(controller?.currentTracks)
                    } catch (e: Exception) {
                        android.util.Log.w("VeloxPlayer", "MediaController reconnect failed (attempt $attempt)", e)
                        if (attempt < MAX_RECONNECT_ATTEMPTS) {
                            mainScope.launch {
                                delay(RECONNECT_BACKOFF_MS * attempt)
                                attemptReconnect(generation, attempt + 1)
                            }
                        }
                    }
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    init {
        // Build the disconnect listener now that the rest of the class
        // is initialised; the lateinit var avoids a self-reference at
        // declaration time and the object expression dodges the strict
        // SAM conversion rules in Kotlin 2.0.
        mediaControllerListener = object : androidx.media3.session.MediaController.Listener {
            override fun onDisconnected(controller: androidx.media3.session.MediaController) {
                mainScope.launch { reconnectController() }
            }
        }
        val sessionToken = SessionToken(context, ComponentName(context, VeloxPlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken)
            .setListener(mediaControllerListener)
            .buildAsync()
        future.addListener(
            {
                try {
                    controller = future.get().also { it.addListener(playerListener) }
                    syncStateFromController()
                    publishTracks(controller?.currentTracks)
                } catch (e: Exception) {
                    // H1 (player-stack review): unhandled connect failure crashed the
                    // main thread; log and leave controller null so awaitController()
                    // can time out cleanly instead of crashing the process.
                    // Retry through the bounded reconnect path so a failed
                    // first connect does not strand every later command.
                    android.util.Log.w("VeloxPlayer", "MediaController connect failed", e)
                    mainScope.launch { reconnectController() }
                }
            },
            ContextCompat.getMainExecutor(context),
        )
    }

    override fun play(queue: List<MediaItem>, startIndex: Int) {
        if (queue.isEmpty()) return
        launchSerial {
            queueById = queue.associateBy { it.id.toString() }
            val media3Items = queue.map(MediaItem::toMedia3MediaItem)

            // The single session player is shared by songs and videos. A speed set
            // for a video used to bleed into music playback; songs always start at
            // 1x (the Now Playing chip re-applies a song speed explicitly).
            val startType = queue.getOrNull(startIndex.coerceIn(queue.indices))?.mediaType
                ?: queue.firstOrNull()?.mediaType
            if (startType != MediaType.VIDEO && _state.value.playbackSpeed != 1f) {
                controller?.setPlaybackSpeed(1f)
                _state.update { it.copy(playbackSpeed = 1f) }
            }

            // A-B loops are per-item; a fresh queue always starts clean.
            _state.update { it.copy(loopStartMs = null, loopEndMs = null) }

            val startItem = queue.getOrNull(startIndex.coerceIn(queue.indices))

            // One settings read for this play: scheduling, resume and
            // intro-skip below all consume this snapshot. (Each helper
            // used to re-read the flow, tripling the DataStore reads and
            // letting a mid-play toggle flip half-apply.) Defaults match
            // the previous per-helper fallbacks when the read fails.
            val settings = runCatching {
                userSettings.settings.first()
            }.getOrNull()
            val silenceEnabled = settings?.intelligentSilenceEnabled ?: true
            val chaptersEnabled = settings?.autoChapterGenerationEnabled ?: false
            val resumeEnabled = settings?.resumePlayback ?: true
            val subtitleAutoLoadEnabled = settings?.autoLoadExternalSubtitles ?: true

            // Phase 3 / Wave 3 / Round 2 — smart intro skip. The
            // first time a track plays, kick off background analysis.
            // For *every* play, consult the saved intro row (if any)
            // and seek past the silence run. The analysis service
            // no-ops when analysis rows already exist for the track
            // (see DefaultTrackAnalysisService). When the saved intro
            // row is null, the service still scheduled analysis on the
            // previous listen — the *next* play will see the row and
            // skip.
            startItem?.let { item ->
                if (item.mediaType == MediaType.AUDIO) {
                    // Phase 3 / Wave 3 / Round 3.5c — chapter
                    // generation has its own Settings toggle.
                    // Default OFF; users opt in via Settings →
                    // Playback → Auto chapter generation. The
                    // toggle is read at call time (the snapshot
                    // above), so toggling it during a session
                    // picks up on the next play.
                    when {
                        silenceEnabled && chaptersEnabled -> {
                            // Both on: do the full analysis.
                            analysisService.scheduleFirstListenAnalysis(
                                mediaItemId = item.id,
                                mediaUri = item.uri,
                            )
                        }
                        silenceEnabled && !chaptersEnabled -> {
                            // Smart silence only — same as before.
                            analysisService.scheduleFirstListenAnalysis(
                                mediaItemId = item.id,
                                mediaUri = item.uri,
                            )
                        }
                        !silenceEnabled && chaptersEnabled -> {
                            // Chapters only — skip the silence
                            // detector to save the PCM-decode cost.
                            analysisService.scheduleChapterOnlyAnalysis(
                                mediaItemId = item.id,
                                mediaUri = item.uri,
                            )
                        }
                        // both off: do nothing.
                    }
                }
            }

            // Resume / intro-skip are decided *before* the items are set
            // and folded into the initial position: seeking after play()
            // raced the playhead (a slow read lost the skip once position
            // passed 500 ms, and resume validity depended on a duration
            // read immediately after prepare()).
            val startPositionMs = decideStartPositionMs(
                item = startItem,
                resumeEnabled = resumeEnabled,
                silenceEnabled = silenceEnabled,
            )

            // Sidecar subtitle auto-load (Settings → Subtitles toggle,
            // persisted since Phase 1 but previously read by nothing).
            // Resolved here on Dispatchers.IO for the start item only;
            // attachment itself happens right after play() starts,
            // via the same replaceMediaItem mechanism the manual SAF
            // picker uses. Queue-wide attachment is out of scope: when
            // playback auto-advances, later items play without a
            // sidecar subtitle until the user picks one manually.
            val sidecarSubtitle = if (subtitleAutoLoadEnabled) {
                resolveSidecarSubtitle(startItem)
            } else {
                null
            }

            awaitController()?.apply {
                setMediaItems(media3Items, startIndex.coerceIn(media3Items.indices), startPositionMs)
                prepare()
                play()
                sidecarSubtitle?.let { subtitle ->
                    attachExternalSubtitle(
                        controller = this,
                        uri = subtitle.uri,
                        mimeType = subtitle.mimeType,
                        label = subtitle.label,
                    )
                }
            }
        }
    }

    /** A resolved sidecar subtitle file next to a local media file. */
    private data class SidecarSubtitle(
        val uri: String,
        val mimeType: String,
        val label: String,
    )

    /**
     * Finds the first sidecar subtitle (`.srt`, `.vtt`, `.ttml`, `.ass`,
     * `.ssa`, in that order) sitting next to [item]'s media file, or null
     * when there is none. Local items only: `file://`, `content://` and
     * bare paths are probed; every other scheme (http(s), smb/ftp/dav,
     * plugin schemes) returns null without touching the filesystem, so
     * network playback is never probed or altered. An unresolvable path
     * or a missing file is a silent no-op — the manual picker remains
     * the fallback. All IO runs on [Dispatchers.IO]; the caller is
     * already inside the serialised play preparation, so the main
     * thread only ever suspends here.
     */
    private suspend fun resolveSidecarSubtitle(item: MediaItem?): SidecarSubtitle? {
        if (item == null) return null
        val parsed = runCatching { Uri.parse(item.uri) }.getOrNull() ?: return null
        val scheme = parsed.scheme
        if (scheme != null && scheme != "file" && scheme != "content") return null
        return withContext(Dispatchers.IO) {
            runCatching {
                // D4: for content:// items, probe the MediaStore Files
                // index first — direct File access to sidecars is
                // denied under scoped storage. A hit attaches via its
                // content URI; the File probe below remains as fallback
                // (and the only path for file:// schemes).
                if (scheme == "content") {
                    resolveSidecarViaMediaStore(parsed, item)?.let { return@runCatching it }
                }
                val mediaPath = when (scheme) {
                    "content" -> queryMediaStoreDataPath(parsed)
                        ?: item.folderPath?.let { folder ->
                            item.fileName?.let { name -> File(folder, name).path }
                        }
                    else -> parsed.path
                } ?: return@runCatching null
                val mediaFile = File(mediaPath)
                val parent = mediaFile.parentFile ?: return@runCatching null
                val base = mediaFile.nameWithoutExtension
                if (base.isEmpty()) return@runCatching null
                for (extension in SIDECAR_SUBTITLE_EXTENSIONS) {
                    val candidate = File(parent, "$base.$extension")
                    if (candidate.isFile) {
                        return@runCatching SidecarSubtitle(
                            uri = Uri.fromFile(candidate).toString(),
                            mimeType = subtitleMimeTypeFor(candidate.name),
                            label = candidate.name,
                        )
                    }
                }
                null
            }.getOrNull()
        }
    }

    /**
     * Probes the MediaStore Files index for a sidecar subtitle next to a
     * `content://` media item, by `(RELATIVE_PATH, DISPLAY_NAME)` — the
     * same resolution the lyrics/chapters sidecars use. Returns the
     * first extension (in [SIDECAR_SUBTITLE_EXTENSIONS] order) with a
     * Files row. Caller runs on IO (see [resolveSidecarSubtitle]).
     */
    private fun resolveSidecarViaMediaStore(contentUri: Uri, item: MediaItem): SidecarSubtitle? {
        val row = queryMediaStoreRow(contentUri) ?: return null
        val relativePath = row.second?.let { normalizeRelativePath(it) }
            ?: row.first?.let { dataPath -> File(dataPath).parentFile?.let { deriveRelativePath(it.path) } }
            ?: item.folderPath?.let { deriveRelativePath(it) }
            ?: return null
        val base = (row.first?.let { File(it).nameWithoutExtension }
            ?: item.fileName?.let { File(it).nameWithoutExtension })
            ?.takeIf { it.isNotEmpty() } ?: return null
        for (extension in SIDECAR_SUBTITLE_EXTENSIONS) {
            val displayName = "$base.$extension"
            val uri = findFileInMediaStore(displayName, relativePath) ?: continue
            return SidecarSubtitle(
                uri = uri.toString(),
                mimeType = subtitleMimeTypeFor(displayName),
                label = displayName,
            )
        }
        return null
    }

    /** First Files-index row id for [displayName] under [relativePath] across volumes, as a content URI. */
    private fun findFileInMediaStore(displayName: String, relativePath: String): Uri? {
        for (collection in filesCollections()) {
            val id = runCatching {
                context.contentResolver.query(
                    collection,
                    arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                    arrayOf(displayName, relativePath),
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else null
                }
            }.getOrNull() ?: continue
            return ContentUris.withAppendedId(collection, id)
        }
        return null
    }

    /** Files-table collections for every external volume ("external" legacy name pre-API 29). */
    private fun filesCollections(): List<Uri> {
        val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { MediaStore.getExternalVolumeNames(context) }.getOrNull().orEmpty()
        } else {
            emptyList()
        }
        return (if (volumes.isEmpty()) listOf("external") else volumes)
            .map { volume -> MediaStore.Files.getContentUri(volume) }
    }

    private fun normalizeRelativePath(relativePath: String): String =
        if (relativePath.isEmpty() || relativePath.endsWith('/')) relativePath else "$relativePath/"

    /** Absolute directory under primary external storage → `RELATIVE_PATH` form; null outside it. */
    private fun deriveRelativePath(dirPath: String): String? {
        val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val dir = dirPath.trimEnd('/')
        if (dir.isEmpty()) return null
        return when {
            dir == root -> ""
            dir.startsWith("$root/") -> normalizeRelativePath(dir.removePrefix("$root/"))
            else -> null
        }
    }

    /**
     * Reads `(DATA, RELATIVE_PATH)` for a MediaStore media row. Either
     * column may be absent (RELATIVE_PATH predates API 29 in practice);
     * nulls are preserved rather than failing the lookup.
     */
    private fun queryMediaStoreRow(contentUri: Uri): Pair<String?, String?>? {
        val id = contentUri.lastPathSegment?.toLongOrNull() ?: return null
        val segments = contentUri.pathSegments
        val mediaUri = when {
            "video" in segments ->
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
            "audio" in segments ->
                ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            else -> return null
        }
        return context.contentResolver.query(
            mediaUri,
            arrayOf(MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.RELATIVE_PATH),
            null, null, null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val dataColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
            val dataPath = if (dataColumn >= 0) cursor.getString(dataColumn) else null
            val relColumn = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val relativePath = if (relColumn >= 0) cursor.getString(relColumn) else null
            dataPath to relativePath
        }
    }

    /**
     * Resolves a MediaStore `content://.../media/<id>` URI to its `_data`
     * file path (the same column the library scanner reads), or null when
     * the URI is not a numeric audio/video media id or the row cannot be
     * read. Callers always run this on IO (see [resolveSidecarSubtitle]).
     */
    private fun queryMediaStoreDataPath(uri: Uri): String? = queryMediaStoreRow(uri)?.first

    /**
     * The position a fresh play of [item] should start at: the saved
     * resume position when usable, else the end of a detected intro
     * when smart-silence is on, else 0. A usable resume position wins
     * over a newly-detected intro — a manual "Resume" the user picked
     * last time should not be overridden by the analysis row.
     *
     * Resume validity uses the domain duration only: before
     * `setMediaItems` the controller still describes the previous
     * item, so its duration says nothing about this one. Items with
     * an unknown domain duration (`durationMs == 0`, common for
     * network streams) therefore never resume — the previous
     * post-prepare read had the same hole, since the live duration is
     * not valid until the item is READY.
     */
    private suspend fun decideStartPositionMs(
        item: MediaItem?,
        resumeEnabled: Boolean,
        silenceEnabled: Boolean,
    ): Long {
        if (item == null) return 0L
        if (resumeEnabled && item.durationMs > 0L) {
            val saved = runCatching { positionStore.get(item.id) }.getOrNull()
            val maxResume = item.durationMs - END_RESUME_GUARD_MS
            if (saved != null && saved > START_RESUME_GUARD_MS && saved < maxResume) {
                return saved
            }
        }
        if (silenceEnabled && item.mediaType == MediaType.AUDIO) {
            // Settings → Playback → Smart silence skip toggle; a
            // fresh install with it off never auto-skips, even if
            // the analysis row is present.
            val intro = runCatching {
                analysisService.getIntroOutro(item.id, IntroOutroKind.INTRO)
            }.getOrNull()
            if (intro != null && intro.endMs > 0L) return intro.endMs
        }
        return 0L
    }

    override fun playPause() {
        // M8 (player-stack review): all controller-touching commands go through
        // [awaitController] so a connect that's still in flight doesn't silently
        // drop the user's tap. The bounded wait (CONTROLLER_WAIT_TIMEOUT_MS)
        // prevents the coroutine from leaking if the service is dead.
        launchSerial {
            val c = awaitController() ?: return@launchSerial
            if (c.isPlaying) c.pause() else c.play()
        }
    }

    override fun pause() { launchSerial { awaitController()?.pause() } }
    override fun resume() { launchSerial { awaitController()?.play() } }
    override fun seekTo(positionMs: Long) { launchSerial { awaitController()?.seekTo(positionMs) } }
    override fun skipNext() { launchSerial { seekRelativeMediaItem(next = true) } }
    override fun skipPrevious() { launchSerial { seekRelativeMediaItem(next = false) } }

    /**
     * Skips to the adjacent item via an explicit index seek (device D3:
     * `seekToNextMediaItem()`/`seekToPreviousMediaItem()` were observed
     * as no-ops while paused on every surface, while playing-state skips
     * worked). The target index comes from `nextMediaItemIndex` /
     * `previousMediaItemIndex`, which already account for repeat mode
     * and shuffle exactly as the seek-to-next APIs do, so shuffle order
     * is preserved. The explicit `seekTo(index, 0)` is the core
     * COMMAND_SEEK_TO_MEDIA_ITEM path and works paused; state is then
     * force-published so the UI advances even if listener ordering
     * races the seek. Play/pause intent is untouched: skipping never
     * starts or stops playback by itself.
     */
    private suspend fun seekRelativeMediaItem(next: Boolean) {
        val c = awaitController() ?: return
        val hasTarget = if (next) c.hasNextMediaItem() else c.hasPreviousMediaItem()
        if (!hasTarget) return
        val target = if (next) c.nextMediaItemIndex else c.previousMediaItemIndex
        if (target !in 0 until c.mediaItemCount) return
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        c.seekTo(target, 0L)
        syncStateFromController()
    }

    override fun setShuffleEnabled(enabled: Boolean) {
        _state.update { it.copy(shuffleEnabled = enabled) }
        launchSerial { awaitController()?.shuffleModeEnabled = enabled }
    }

    override fun setRepeatMode(mode: RepeatMode) {
        _state.update { it.copy(repeatMode = mode) }
        launchSerial {
            val c = awaitController() ?: return@launchSerial
            c.repeatMode = when (mode) {
                RepeatMode.OFF -> Player.REPEAT_MODE_OFF
                RepeatMode.ONE -> Player.REPEAT_MODE_ONE
                RepeatMode.ALL -> Player.REPEAT_MODE_ALL
            }
        }
    }

    override fun setPlaybackSpeed(speed: Float) {
        _state.update { it.copy(playbackSpeed = speed) }
        // Through awaitController like every other command: reading
        // `controller` directly dropped speed changes issued during the
        // (re)connect window while the published state already claimed
        // the new speed.
        launchSerial { awaitController()?.setPlaybackSpeed(speed) }
    }

    /** Phase 2 A-B repeat — state-only bookkeeping; the poll enforces the wrap. */
    override fun setLoopRegion(startMs: Long?, endMs: Long?) {
        _state.update {
            it.copy(
                loopStartMs = startMs,
                loopEndMs = endMs?.takeIf { end -> startMs != null && end > startMs },
            )
        }
    }

    /** Phase 2 sleep-timer fade-out surface. Serialised so fade steps and resets cannot overtake each other. */
    override fun setVolume(scale: Float) {
        launchSerial { awaitController()?.volume = scale.coerceIn(0f, 1f) }
    }

    override fun setFavorite(mediaItemId: Long, favorite: Boolean) {
        // Favorite status is persisted via MediaLibraryRepository (see
        // ToggleFavoriteUseCase); mirrored here only so an already-open Now Playing
        // screen reflects the change immediately without waiting on a Flow re-query.
        // StateFlow.update is thread-safe, so no main hop needed.
        _state.update {
            if (it.currentItem?.id == mediaItemId) it.copy(isFavorite = favorite) else it
        }
    }

    override fun playQueueItem(index: Int) {
        launchSerial {
            val c = awaitController() ?: return@launchSerial
            if (index !in 0 until c.mediaItemCount) return@launchSerial
            c.seekTo(index, 0L)
            c.play()
        }
    }

    override fun addToQueue(item: MediaItem) {
        launchSerial {
            queueById = queueById + (item.id.toString() to item)
            awaitController()?.addMediaItem(item.toMedia3MediaItem())
        }
    }

    override fun playNext(item: MediaItem) {
        launchSerial {
            queueById = queueById + (item.id.toString() to item)
            val c = awaitController() ?: return@launchSerial
            val insertAt = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
            c.addMediaItem(insertAt, item.toMedia3MediaItem())
        }
    }

    override fun removeFromQueue(index: Int) { launchSerial { awaitController()?.removeMediaItem(index) } }
    override fun moveQueueItem(fromIndex: Int, toIndex: Int) { launchSerial { awaitController()?.moveMediaItem(fromIndex, toIndex) } }
    override fun clearQueue() {
        launchSerial {
            queueById = emptyMap()
            awaitController()?.clearMediaItems()
        }
    }

    override fun selectTrack(type: TrackType, trackId: String?) {
        launchSerial {
            // Through awaitController: a plain `controller` read dropped
            // selections issued during the (re)connect window.
            val c = awaitController() ?: return@launchSerial
            val media3Type = when (type) {
                TrackType.AUDIO -> C.TRACK_TYPE_AUDIO
                TrackType.TEXT -> C.TRACK_TYPE_TEXT
                TrackType.VIDEO -> C.TRACK_TYPE_VIDEO
            }
            c.trackSelectionParameters = c.trackSelectionParameters.buildUpon().apply {
                clearOverridesOfType(media3Type)
                if (trackId == null) {
                    setTrackTypeDisabled(media3Type, true)
                } else {
                    setTrackTypeDisabled(media3Type, false)
                    trackSelectionRefs[trackId]?.let { (group, index) ->
                        setOverrideForType(androidx.media3.common.TrackSelectionOverride(group, index))
                    }
                }
            }.build()
        }
    }

    override fun addExternalSubtitle(uri: String, mimeType: String, label: String) {
        launchSerial {
            // Through awaitController, as in selectTrack above.
            val c = awaitController() ?: return@launchSerial
            attachExternalSubtitle(c, uri, mimeType, label)
        }
    }

    /**
     * Attaches an external subtitle to the controller's *current* item and
     * un-disables the text track type so an earlier "subtitles off"
     * selection cannot hide it. Shared by the manual SAF picker (above)
     * and sidecar auto-load in [play] (which calls it directly on its
     * already-awaited controller — re-entering [addExternalSubtitle]
     * there would deadlock on the serialisation mutex).
     */
    private fun attachExternalSubtitle(
        controller: MediaController,
        uri: String,
        mimeType: String,
        label: String,
    ) {
        val index = controller.currentMediaItemIndex
        val current = controller.getMediaItemAt(index)
        val configuration = Media3MediaItem.SubtitleConfiguration.Builder(Uri.parse(uri))
            .setMimeType(mimeType)
            .setLabel(label)
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val existing = current.localConfiguration?.subtitleConfigurations.orEmpty()
        val withSubtitle = current.buildUpon()
            .setSubtitleConfigurations(existing + configuration)
            .build()
        controller.replaceMediaItem(index, withSubtitle)
        controller.trackSelectionParameters = controller.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
    }

    override fun stop() {
        // M8 (player-stack review): route the stop through awaitController so
        // the resume-position write and the controller.stop() see the same
        // (possibly just-reconnected) controller instance.
        launchSerial {
            val c = awaitController() ?: return@launchSerial
            saveResumePosition(c)
            c.stop()
        }
    }

    /**
     * Commands can legally arrive before the async MediaController connect
     * completes (e.g. track selection right after opening the app). Dropping them
     * made features like subtitle/track selection silently do nothing; wait a
     * short bounded window instead.
     */
    private suspend fun awaitController(): MediaController? {
        var waitedMs = 0L
        while (controller == null && waitedMs < CONTROLLER_WAIT_TIMEOUT_MS) {
            delay(CONTROLLER_POLL_MS)
            waitedMs += CONTROLLER_POLL_MS
        }
        return controller
    }

    /** Remember-position write (Settings → "Remember position" gates reads only —
     * writes are cheap and always-on so the setting applies to past plays too). */
    private suspend fun saveResumePosition(c: MediaController) {
        val duration = c.duration
        if (duration <= 0) return // unknown/unset duration → position not trustworthy
        val mediaItemId = c.currentMediaItem?.mediaId?.toLongOrNull() ?: return
        runCatching { positionStore.put(mediaItemId, c.currentPosition.coerceAtLeast(0)) }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update { it.copy(isPlaying = isPlaying) }
            if (!isPlaying) {
                // Poll stops with pause — flush one last position save so "remember
                // position" never trails more than the moment of pausing.
                mainScope.launch { controller?.let { saveResumePosition(it) } }
            }
            managePositionPolling(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            _state.update { it.copy(status = playbackState.toDomainStatus()) }
            if (playbackState == Player.STATE_READY) {
                // Duration/queue metadata become valid here — without this sync the
                // progress bar pinned at max while both time labels read zero until
                // the first track change happened to fire a transition event.
                syncStateFromController()
            } else if (playbackState == Player.STATE_IDLE) {
                // M2: stop()/clearMediaItems leaves stale currentItem/positionMs/
                // durationMs in state; reset so the UI doesn't render a dead session
                // as paused-ish. Shuffle/repeat/speed prefs survive.
                _state.update {
                    it.copy(
                        currentItem = null, queue = emptyList(), currentIndex = -1,
                        positionMs = 0, bufferedPositionMs = 0, durationMs = 0,
                    )
                }
            }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            syncStateFromController()
        }

        override fun onMediaItemTransition(mediaItem: Media3MediaItem?, reason: Int) {
            // C2 (player-stack review): clear the A-B loop on every track change so
            // it doesn't hijack subsequent queue items.
            _state.update {
                if (it.loopStartMs != null || it.loopEndMs != null)
                    it.copy(loopStartMs = null, loopEndMs = null)
                else it
            }
            // Deterministic natural-end signal for consumers (the
            // end-of-track sleep timer): only AUTO transitions bump the
            // serial. REPEAT (repeat-one loop), SEEK (manual skip/seek)
            // and PLAYLIST_CHANGED deliberately do not — see
            // PlaybackState.autoTransitionSerial. syncStateFromController
            // below preserves the field (it copies the current state).
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                autoTransitionSerial++
                val serial = autoTransitionSerial
                _state.update { it.copy(autoTransitionSerial = serial) }
            }
            syncStateFromController()
        }

        override fun onTracksChanged(tracks: Media3Tracks) {
            publishTracks(tracks)
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            _state.update { it.copy(shuffleEnabled = shuffleModeEnabled) }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            _state.update { it.copy(repeatMode = repeatMode.toDomainRepeatMode()) }
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            _state.update { it.copy(playbackSpeed = playbackParameters.speed) }
        }

        /** H2 (player-stack review): a paused seekTo fires this but not the poll —
         * without the override the scrubber snaps back to its pre-seek position.
         *
         * M1 (player-stack review): if the new position lands outside an
         * active A-B loop on a user seek, the previously documented policy
         * was "behave however — undefined". We now snap the playback back
         * to A so the loop never plays outside its window. A `SEEK_PLACEHOLDER`
         * is also issued in `setLoopRegion` when the user picks B before A;
         * the position the scrubber lands on is clamped to the new loop
         * region so feedback is consistent. */
        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            _state.update {
                it.copy(
                    positionMs = newPosition.positionMs.coerceAtLeast(0),
                    currentIndex = newPosition.mediaItemIndex,
                )
            }
            // A-B: if the discontinuity was a user seek that landed
            // outside the loop region, wrap to A. The seek-back itself
            // happens on the next poll tick (≤500 ms later) so we just
            // check the precondition here.
            val s = _state.value
            val a = s.loopStartMs
            val b = s.loopEndMs
            if (a != null && b != null && reason == Player.DISCONTINUITY_REASON_SEEK) {
                val pos = newPosition.positionMs.coerceAtLeast(0)
                if (pos < a || pos > b) {
                    mainScope.launch {
                        awaitController()?.let { c ->
                            c.seekTo(a)
                            _state.update { it.copy(positionMs = a) }
                        }
                    }
                }
            }
        }
    }

    private fun syncStateFromController() {
        val c = controller ?: return
        val currentItem = c.currentMediaItem?.mediaId?.let { queueById[it] }
        val queue = (0 until c.mediaItemCount).mapNotNull { i -> c.getMediaItemAt(i).mediaId.let { queueById[it] } }
        _state.update {
            it.copy(
                status = c.playbackState.toDomainStatus(),
                isPlaying = c.isPlaying,
                currentItem = currentItem,
                queue = queue,
                currentIndex = c.currentMediaItemIndex,
                positionMs = c.currentPosition.coerceAtLeast(0),
                bufferedPositionMs = c.bufferedPosition.coerceAtLeast(0),
                durationMs = c.duration.coerceAtLeast(0),
                shuffleEnabled = c.shuffleModeEnabled,
                repeatMode = c.repeatMode.toDomainRepeatMode(),
                playbackSpeed = c.playbackParameters.speed,
                isFavorite = currentItem?.isFavorite ?: false,
            )
        }
        managePositionPolling(c.isPlaying)
    }

    /** Media3 only pushes discrete events, not a continuous position stream — poll
     * while actively playing so the Now Playing progress bar advances smoothly, and
     * stop polling the instant playback pauses to avoid burning battery in the
     * background (SCREEN_NOW_PLAYING.md's scrubber needs live position; nothing
     * else does while paused). */
    private fun managePositionPolling(isPlaying: Boolean) {
        positionPollingJob?.cancel()
        if (!isPlaying) return
        // Main-confined: reading currentPosition/bufferedPosition off the
        // controller's application looper throws (see [mainScope] doc).
        var ticks = 0
        positionPollingJob = mainScope.launch {
            while (isActive) {
                val c = controller
                if (c != null) {
                    val position = c.currentPosition.coerceAtLeast(0)
                    _state.update { it.copy(positionMs = position) }

                    // Phase 2 A-B repeat: wrap to point A once playback crosses B.
                    val loop = _state.value
                    val loopEnd = loop.loopEndMs
                    val loopStart = loop.loopStartMs
                    if (loopEnd != null && position >= loopEnd) {
                        val restartAt = (loopStart ?: 0L)
                        c.seekTo(restartAt)
                        _state.update { it.copy(positionMs = restartAt) }
                    }
                    // L10 (player-stack review): always run the
                    // position-save cadence, even on a tick where the
                    // A-B wrap fired. The previous `else if` meant the
                    // save was skipped on wrap ticks, which silently
                    // drifted the saved position (the post-wrap
                    // `restartAt` was never persisted until the loop
                    // region ended).
                    if (++ticks % POSITION_SAVE_EVERY_TICKS == 0) {
                        saveResumePosition(c)
                    }
                }
                delay(POSITION_POLL_INTERVAL_MS)
            }
        }
    }

    private fun publishTracks(tracks: Media3Tracks?) {
        if (tracks == null) {
            _tracks.value = emptyList()
            trackSelectionRefs = emptyMap()
            return
        }
        val result = mutableListOf<PlayerTrack>()
        val refs = mutableMapOf<String, Pair<TrackGroup, Int>>()
        tracks.groups.forEach { group ->
            val domainType = when (group.type) {
                C.TRACK_TYPE_AUDIO -> TrackType.AUDIO
                C.TRACK_TYPE_TEXT -> TrackType.TEXT
                else -> return@forEach // video track switching is out of scope for v1
            }
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                // L8 (player-stack review): the previous fallback
                // (label-language-i) could collide when two formats in
                // the same group shared label + language + null id
                // (e.g. identical-language undifferentiated streams).
                // Hash the format's full codec/container metadata so the
                // id is unique per format within a group.
                val id = format.id ?: "${group.type}-${format.label}-${format.language}-" +
                    "${format.codecs ?: "?"}-${format.sampleMimeType ?: "?"}-$i"
                result += PlayerTrack(
                    id = id,
                    type = domainType,
                    label = format.label ?: format.language ?: "#${i + 1}",
                    language = format.language,
                    isSelected = group.isTrackSelected(i),
                )
                refs[id] = group.mediaTrackGroup to i
            }
        }
        _tracks.value = result
        trackSelectionRefs = refs
    }

    private fun Int.toDomainStatus(): PlaybackStatus = when (this) {
        Player.STATE_IDLE -> PlaybackStatus.IDLE
        Player.STATE_BUFFERING -> PlaybackStatus.BUFFERING
        Player.STATE_READY -> PlaybackStatus.READY
        Player.STATE_ENDED -> PlaybackStatus.ENDED
        else -> PlaybackStatus.IDLE
    }

    private fun Int.toDomainRepeatMode(): RepeatMode = when (this) {
        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
        Player.REPEAT_MODE_ALL -> RepeatMode.ALL
        else -> RepeatMode.OFF
    }

    private companion object {
        const val POSITION_POLL_INTERVAL_MS = 500L

        /** ~5s between remember-position writes (every 10th 500ms poll tick). */
        const val POSITION_SAVE_EVERY_TICKS = 10
        const val START_RESUME_GUARD_MS = 5_000L
        const val END_RESUME_GUARD_MS = 10_000L

        /** Bounded wait for the async MediaController connect (see [awaitController]). */
        const val CONTROLLER_WAIT_TIMEOUT_MS = 2_500L
        const val CONTROLLER_POLL_MS = 50L

        /** Bounded reconnect attempts after a disconnect / failed first connect (see [attemptReconnect]). */
        const val MAX_RECONNECT_ATTEMPTS = 3
        const val RECONNECT_BACKOFF_MS = 500L

        /** Sidecar subtitle extensions probed by auto-load, first match wins (see [resolveSidecarSubtitle]). */
        val SIDECAR_SUBTITLE_EXTENSIONS = listOf("srt", "vtt", "ttml", "ass", "ssa")
    }
}
