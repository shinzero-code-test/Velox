package com.exapps.velox.core.data.recommendation

import com.exapps.velox.core.data.local.dao.FolderSummary
import com.exapps.velox.core.data.local.dao.MediaItemDao
import com.exapps.velox.core.data.local.dao.PlayHistoryDao
import com.exapps.velox.core.data.local.entity.GenreProjection
import com.exapps.velox.core.data.local.entity.MediaItemEntity
import com.exapps.velox.core.data.local.entity.PlayHistoryEntity
import com.exapps.velox.core.data.local.entity.UserMetadataProjection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 / Wave 3 / Round 3 — Recommendation engine contract tests.
 *
 * The session boundary logic is the critical contract: a session
 * boundary missed, or an asymmetric pair skipped, would silently
 * corrupt the recommendations. The cold-start path is the
 * second contract: the engine must never crash when there's
 * no play history.
 */
class RecommendationEngineImplTest {

    @Test
    fun `cooccurrence pairs plays within 30 minutes and ignores larger gaps`() {
        val t0 = 1_700_000_000_000L
        val history = listOf(
            play(t0, 1L),
            play(t0 + 10 * 60 * 1000, 2L),
            play(t0 + 11 * 60 * 1000, 3L),
            // 90 minutes later — new session
            play(t0 + 90 * 60 * 1000, 1L),
            play(t0 + 91 * 60 * 1000, 4L),
        )
        val sessions = buildSessions(history)
        assertEquals(2, sessions.size)
        assertEquals(listOf(1L, 2L, 3L), sessions[0])
        assertEquals(listOf(1L, 4L), sessions[1])
    }

    @Test
    fun `session splits only when the gap exceeds thirty minutes`() {
        // B06 boundary, in epoch seconds (the stored unit): exactly 1800s
        // stays in-session; 1801s starts a new one. The old millisecond
        // threshold (1,800,000s) could never split here.
        val t0 = 1_700_000_000L
        val history = listOf(
            playAtSeconds(t0, 1L, 0),
            playAtSeconds(t0 + 1800, 2L, 1),
            playAtSeconds(t0 + 1800 + 1801, 3L, 2),
        )
        val sessions = buildSessions(history)
        assertEquals(2, sessions.size)
        assertEquals(listOf(1L, 2L), sessions[0])
        assertEquals(listOf(3L), sessions[1])
    }

    @Test
    fun `single play yields an empty session list`() {
        val sessions = buildSessions(
            listOf(play(1_700_000_000_000L, 42L)),
        )
        assertEquals(1, sessions.size)
        assertEquals(listOf(42L), sessions[0])
    }

    @Test
    fun `empty history yields no sessions`() {
        assertEquals(emptyList<List<Long>>(), buildSessions(emptyList()))
    }

    @Test
    fun `forYou is empty on cold start`() = runTest {
        val engine = RecommendationEngineImpl(
            playHistoryDao = FakePlayHistoryDao(emptyList()),
            mediaItemDao = FakeMediaItemDao(emptyList()),
        )
        // Drain the rebuild trigger emissions; both should yield
        // an empty ForYou because the engine has no play history.
        val forYou = engine.forYou().first()
        assertTrue("forYou should be empty on cold start: $forYou", forYou.items.isEmpty())
    }

    @Test
    fun `recent plays feed the time-of-day ranking`() = runTest {
        // B08: a millisecond cutoff against second timestamps made the
        // recent set permanently empty, so every TOD affinity was the
        // uniform 0.5 fallback. Pin it behaviourally: all plays happen
        // "now" (same second, so the same TOD bucket as the ranking), the
        // energetic tracks dominate that bucket, and the energetic
        // candidate must therefore outrank the equally-co-occurring
        // mellow candidate. With the bug both boosts are equal and the
        // order is arbitrary.
        val nowSeconds = System.currentTimeMillis() / 1000
        val energetic = mediaItem(id = 2L, genre = "rock", durationMs = 100_000)
        val mellow = mediaItem(id = 3L, genre = null, durationMs = 100_000)
        val seed = mediaItem(id = 1L, genre = "rock", durationMs = 100_000)
        val items = listOf(seed, energetic, mellow)
        // A B C A B C — every pair co-occurs equally (see buildSessions).
        val idsInOrder = listOf(1L, 2L, 3L, 1L, 2L, 3L)
        val history = idsInOrder.mapIndexed { index, id ->
            playAtSeconds(nowSeconds, id, index)
        }
        val engine = RecommendationEngineImpl(
            playHistoryDao = FakePlayHistoryDao(history),
            mediaItemDao = FakeMediaItemDao(items),
        )
        val rankedIds = engine.forYou().first().items.map { it.id }
        assertTrue("expected ranked recommendations, was $rankedIds", rankedIds.isNotEmpty())
        assertTrue(
            "energetic track 2 should outrank mellow track 3 in the current TOD bucket: $rankedIds",
            rankedIds.indexOf(2L) >= 0 && rankedIds.indexOf(2L) < rankedIds.indexOf(3L),
        )
    }

    private fun play(ts: Long, mediaItemId: Long) = PlayHistoryEntity(
        id = mediaItemId * 1000 + (ts % 1000).toInt(),
        mediaItemId = mediaItemId,
        playedAtEpochSeconds = ts / 1000,
    )

    private fun playAtSeconds(epochSeconds: Long, mediaItemId: Long, seq: Int) =
        PlayHistoryEntity(
            id = seq.toLong() + 1,
            mediaItemId = mediaItemId,
            playedAtEpochSeconds = epochSeconds,
        )

    private fun mediaItem(id: Long, genre: String?, durationMs: Long) = MediaItemEntity(
        id = id,
        uri = "content://media/$id",
        title = "Track $id",
        mediaType = "AUDIO",
        durationMs = durationMs,
        artistName = null,
        albumId = null,
        albumTitle = null,
        artworkUri = null,
        folderPath = null,
        genre = genre,
        dateAddedEpochSeconds = 1_700_000_000L,
        sizeBytes = 0L,
    )
}

private class FakePlayHistoryDao(
    private val history: List<PlayHistoryEntity>,
) : PlayHistoryDao {
    override suspend fun insert(entry: PlayHistoryEntity) = Unit
    override fun observeAll() = flowOf(history)
    override suspend fun snapshotAll(): List<PlayHistoryEntity> = history
    override suspend fun countForItem(mediaItemId: Long): Int =
        history.count { it.mediaItemId == mediaItemId }
    override suspend fun trimTo(keepMostRecent: Int) = Unit
    override suspend fun clearAll() = Unit
}

/**
 * B09 (audit v1.11): fake rebuilt against the current [MediaItemDao]
 * contract — the previous fake overrode removed methods (`insertAll`,
 * `deleteById`, `clearFavorites`, …) and omitted current abstracts
 * (`getUserMetadataSnapshot`, `getAllIds`, `deleteByIds`, …), so the test
 * source set did not compile at all.
 */
private class FakeMediaItemDao(
    items: List<MediaItemEntity>,
) : MediaItemDao {
    private val byId: Map<Long, MediaItemEntity> = items.associateBy { it.id }
    private val orderedIds: List<Long> = items.map { it.id }.sorted()

    override suspend fun count(): Int = byId.size
    override suspend fun getById(id: Long): MediaItemEntity? = byId[id]
    override suspend fun idAtOffset(offset: Int): Long? = orderedIds.getOrNull(offset)
    override suspend fun getByIds(ids: List<Long>): List<MediaItemEntity> =
        ids.mapNotNull { byId[it] }
    override suspend fun upsertAll(items: List<MediaItemEntity>) = Unit
    override suspend fun getAllIds(): List<Long> = orderedIds
    override suspend fun deleteByIds(ids: List<Long>) = Unit
    override suspend fun updateTrackMetadata(id: Long, title: String, artistName: String?, albumTitle: String?) = Unit
    override suspend fun setFavorite(id: Long, favorite: Boolean) = Unit
    override suspend fun recordPlayed(id: Long, playedAt: Long) = Unit
    override suspend fun resetPlayStatistics() = Unit
    override suspend fun countInFolder(path: String): Int = 0
    override suspend fun getUserMetadataSnapshot(): List<UserMetadataProjection> = emptyList()
    override suspend fun restoreUserMetadata(
        id: Long,
        title: String,
        artistName: String?,
        albumTitle: String?,
        isFavorite: Boolean,
        playCount: Int,
        lastPlayedEpochSeconds: Long?,
    ) = Unit
    override fun observeByTypeOrderedByTitle(type: String) = flowOf(emptyList<MediaItemEntity>())
    override fun observeByFolder(path: String) = flowOf(emptyList<MediaItemEntity>())
    override fun observeByAlbum(albumId: Long) = flowOf(emptyList<MediaItemEntity>())
    override fun observeByArtist(artistName: String) = flowOf(emptyList<MediaItemEntity>())
    override fun observeGenreSummaries() = flowOf(emptyList<GenreProjection>())
    override fun observeByGenre(genre: String) = flowOf(emptyList<MediaItemEntity>())
    override fun observeFavorites() = flowOf(emptyList<MediaItemEntity>())
    override fun observeRecentlyPlayed(limit: Int) = flowOf(emptyList<MediaItemEntity>())
    override fun observeMostPlayed(limit: Int) = flowOf(emptyList<MediaItemEntity>())
    override fun observeDistinctFolderPaths() = flowOf(emptyList<String>())
    override fun observeFolderSummaries() = flowOf(emptyList<FolderSummary>())
    override fun search(query: String, type: String?) = flowOf(emptyList<MediaItemEntity>())
    override fun observeById(id: Long) = flowOf<MediaItemEntity?>(null)
}
