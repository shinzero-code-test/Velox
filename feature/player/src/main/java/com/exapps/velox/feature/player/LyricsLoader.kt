package com.exapps.velox.feature.player

import android.content.Context
import com.exapps.velox.core.common.util.LrcParser
import com.exapps.velox.core.domain.model.MediaItem
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Phase 1.1 "Lyrics display (basic)": sidecar lookup next to the audio file —
 * `TrackName.lrc` first (synced), then `TrackName.txt` (plain). Embedded tags are
 * not read yet; see PROGRESS.md for what's deferred.
 */
@Singleton
class LyricsLoader @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    data class Lyrics(
        /** Non-null when a synced .lrc was found (sorted by timestamp, no nulls). */
        val syncedLines: List<LrcParser.LyricLine>,
        /** Plain-text fallback (.txt sidecar or an .lrc with no timestamps). */
        val plainText: String?,
    ) {
        val isEmpty: Boolean get() = syncedLines.isEmpty() && plainText.isNullOrBlank()
    }

    // M7: sidecar reads are file IO; the caller maps loads on the main
    // dispatcher (viewModelScope flow), so hop to IO here — mirroring
    // ChaptersLoader — instead of blocking the UI thread on readText().
    suspend fun load(item: MediaItem): Lyrics = withContext(Dispatchers.IO) {
        runCatching { loadUnsafe(item) }.getOrDefault(Lyrics(emptyList(), null))
    }

    private fun loadUnsafe(item: MediaItem): Lyrics {
        val name = item.fileName ?: return empty()
        val base = File(name).nameWithoutExtension
        if (base.isEmpty()) return empty()

        // D4: siblings are read through the MediaStore Files index
        // (scoped storage denies direct File access to them). The
        // resolver keeps a direct-File fallback internally. An .lrc
        // that exists (even unreadable/empty) keeps the previous
        // precedence: it wins over .txt and degrades to plain text.
        SidecarResolver.readText(context, item, "$base.lrc")?.let { lrcText ->
            val parsed = LrcParser.parse(lrcText)
            if (parsed.any { it.timeMs != null }) {
                return Lyrics(syncedLines = parsed.filter { it.timeMs != null }, plainText = null)
            }
            // An .lrc without usable timestamps degrades to plain text.
            return Lyrics(emptyList(), parsed.joinToString("\n") { it.text }.takeIf { it.isNotBlank() })
        }

        val text = SidecarResolver.readText(context, item, "$base.txt")
        if (!text.isNullOrBlank()) return Lyrics(emptyList(), text)

        return empty()
    }

    private fun empty() = Lyrics(emptyList(), null)
}
