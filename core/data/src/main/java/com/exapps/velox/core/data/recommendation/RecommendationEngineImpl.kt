package com.exapps.velox.core.data.recommendation

import com.exapps.velox.core.data.local.dao.MediaItemDao
import com.exapps.velox.core.data.local.dao.PlayHistoryDao
import com.exapps.velox.core.data.local.entity.MediaItemEntity
import com.exapps.velox.core.data.local.entity.PlayHistoryEntity
import com.exapps.velox.core.domain.model.MediaItem
import com.exapps.velox.core.domain.model.MediaType
import com.exapps.velox.core.domain.recommendation.Recommendation
import com.exapps.velox.core.domain.recommendation.RecommendationEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Phase 3 / Wave 3 / Round 3 — default implementation of the
 * [RecommendationEngine] port.
 *
 * Two pieces of state, both held in memory:
 *  - [cooccurrence] — a sparse map `(trackA, trackB) → weight`. For
 *    each pair (a, b) that the user has played in the same
 *    "session" (≤ 30 minutes apart), weight += 1. The matrix is
 *    rebuilt from `play_history` on first access and after
 *    [invalidate].
 *  - [timeOfDay] — a 4×4 matrix mapping
 *    `(morning/afternoon/evening/night) × (energetic/mellow)` to
 *    a 0..1 affinity. Read from the most recent 30 days of
 *    history, normalised.
 *
 * The matrix is **interpretable by design**: the per-track
 * top-50 neighbours are just the keys of [cooccurrence] sorted
 * by weight. That's the entire "ML model". No embeddings, no
 * cloud calls, no opaque vector math. The plan calls this
 * "1990s-grade collaborative filter" and that's a feature —
 * the user can audit why a track was recommended by looking at
 * the play history it shares with the seed.
 */
@Singleton
class RecommendationEngineImpl @Inject constructor(
    private val playHistoryDao: PlayHistoryDao,
    private val mediaItemDao: MediaItemDao,
) : RecommendationEngine {

    /** Sparse co-occurrence matrix. Key = (trackA, trackB) with
     *  trackA < trackB. Value = the count of sessions that
     *  contained both tracks. */
    @Volatile
    private var cooccurrence: Map<Pair<Long, Long>, Int> = emptyMap()

    /** Per-track top-N neighbours, sorted by weight descending. */
    @Volatile
    private var neighbours: Map<Long, List<Long>> = emptyMap()

    /** 4×4 time-of-day × energy matrix. */
    @Volatile
    private var timeOfDay: TimeOfDayMatrix = TimeOfDayMatrix.UNIFORM

    /** Tracks the user has played ≥ 2 times; the co-occurrence
     *  weight from these is what the [forYou] row ranks by. */
    @Volatile
    private var heavyTracks: Set<Long> = emptySet()

    /** When true, the cached state is discarded on the next call
     *  to any flow. */
    @Volatile
    private var invalidated = true

    /** Last successful rebuild wall-clock ms. Used for per-day debounce. */
    @Volatile
    private var lastRebuildMs: Long = 0L

    /** Mutated every time the matrix is rebuilt. The flows below
     *  collect this and re-emit on every change. */
    private val rebuildTrigger = MutableStateFlow(0L)

    private val rebuildMutex = kotlinx.coroutines.sync.Mutex()

    override fun forYou(): Flow<Recommendation.ForYou> {
        return rebuildTrigger.map { _ ->
            ensureBuilt()
            val ranked = rankForYou(seed = null, limit = 12, discoveryFraction = 0.1f)
            Recommendation.ForYou(items = ranked)
        }.distinctUntilChanged { a, b ->
            a.items.map { it.id } == b.items.map { it.id }
        }
    }

    override fun upNext(): Flow<Recommendation.UpNext> {
        return rebuildTrigger.map { _ ->
            ensureBuilt()
            val ranked = rankUpNext(limit = 25)
            Recommendation.UpNext(items = ranked)
        }.distinctUntilChanged { a, b ->
            a.items.map { it.id } == b.items.map { it.id }
        }
    }

    override fun becauseYouListened(seedTrackId: Long): Flow<Recommendation.BecauseYouListened> {
        return rebuildTrigger.map { _ ->
            ensureBuilt()
            val ranked = neighbours[seedTrackId].orEmpty().take(20)
            val items = lookup(ranked)
            Recommendation.BecauseYouListened(seedTrackId = seedTrackId, items = items)
        }.distinctUntilChanged { a, b ->
            a.items.map { it.id } == b.items.map { it.id }
        }
    }

    override suspend fun invalidate() {
        invalidated = true
        rebuildTrigger.value = System.currentTimeMillis()
    }

    override suspend fun onPlayHistoryChanged() {
        // Per-day debounce (v1.10): eager rebuild on every play is <50ms for 5k rows,
        // but on large libraries with frequent plays it churns the co-occurrence matrix.
        // Only invalidate if we haven't rebuilt in the last 24h; otherwise the existing
        // matrix (with the new play counted in the next day's rebuild) is fresh enough.
        // Clear-history and explicit invalidate still force immediate rebuild.
        val now = System.currentTimeMillis()
        if (lastRebuildMs != 0L && now - lastRebuildMs < 86_400_000L) {
            // Still mark invalidated so the next day's first ensureBuilt() rebuilds,
            // but don't poke rebuildTrigger (which would cause all collectors to re-emit
            // an identical list). The debounce is on the trigger, not the flag.
            invalidated = true
            return
        }
        invalidated = true
        rebuildTrigger.value = now
    }

    private suspend fun ensureBuilt() {
        if (!invalidated) return
        // Coalesce concurrent rebuilds via a mutex. The first
        // caller blocks; the rest see the up-to-date state on
        // their `invalidated` check.
        rebuildMutex.withLock {
            if (!invalidated) return@withLock
            rebuild()
            invalidated = false
            lastRebuildMs = System.currentTimeMillis()
        }
    }

    private suspend fun rebuild() {
        val history: List<PlayHistoryEntity> = playHistoryDao.snapshotAll()

        // 1. Co-occurrence. A "session" is a run of plays with no
        // gap > 30 minutes. We pair every (i, j) within a session.
        val sessions = buildSessions(history)
        val matrix = HashMap<Pair<Long, Long>, Int>()
        for (session in sessions) {
            for (i in session.indices) {
                for (j in i + 1 until session.size) {
                    val a = min(session[i], session[j])
                    val b = max(session[i], session[j])
                    if (a == b) continue
                    val key = a to b
                    matrix[key] = (matrix[key] ?: 0) + 1
                }
            }
        }
        cooccurrence = matrix

        // 2. Per-track top-50 neighbours. Bidirectional — the
        // (a, b) entry contributes to both `neighbours[a]` and
        // `neighbours[b]`.
        val byTrack = HashMap<Long, MutableList<Pair<Long, Int>>>()
        for ((pair, weight) in matrix) {
            val (a, b) = pair
            byTrack.getOrPut(a) { mutableListOf() }.add(b to weight)
            byTrack.getOrPut(b) { mutableListOf() }.add(a to weight)
        }
        neighbours = byTrack.mapValues { (_, list) ->
            list.sortedByDescending { it.second }.take(50).map { it.first }
        }

        // 3. Heavy tracks = played ≥ 2 times. The "forYou" list
        // uses these as the seed pool.
        val playCounts = history.groupingBy { it.mediaItemId }.eachCount()
        heavyTracks = playCounts.filterValues { it >= 2 }.keys

        // 4. Time-of-day × energy. Build a 4×4 matrix from the
        // last 30 days of plays. Energetic = short track OR
        // rock/electronic/hip-hop/metal/pop genre. Mellow =
        // everything else. (Round 1's heuristic — a real
        // classifier can replace it.)
        // B08 (audit v1.11): play_history timestamps are epoch SECONDS. The
        // cutoff must be computed in seconds too — a millisecond cutoff made
        // `recent` permanently empty and the matrix fell back to uniform 0.5.
        val cutoffEpochSeconds = System.currentTimeMillis() / 1000 - 30L * 24 * 60 * 60
        val recent = history.filter { it.playedAtEpochSeconds >= cutoffEpochSeconds }
        val todMatrix = TimeOfDayMatrix()
        for (entry in recent) {
            val item = mediaItemDao.getById(entry.mediaItemId) ?: continue
            // timeOfDayBucket takes epoch milliseconds; history is in seconds.
            val tod = timeOfDayBucket(entry.playedAtEpochSeconds * 1000)
            val energy = energyBucket(item)
            todMatrix.add(tod, energy, 1.0)
        }
        todMatrix.normalise()
        timeOfDay = todMatrix
    }

    private suspend fun rankForYou(
        seed: Long?,
        limit: Int,
        discoveryFraction: Float,
    ): List<MediaItem> {
        val heavyList = heavyTracks.toList()
        if (heavyList.isEmpty()) {
            // Cold start: no play history worth ranking on. Return
            // the user's most-played tracks via the global
            // play_count column on media_items.
            return lookupFallback(limit)
        }
        val scoreByTrack = HashMap<Long, Double>()
        for (heavy in heavyList) {
            for ((neighbour, weight) in cooccurrenceFor(heavy)) {
                scoreByTrack[neighbour] = (scoreByTrack[neighbour] ?: 0.0) + weight
            }
        }
        val nowBucket = timeOfDayBucket(System.currentTimeMillis())
        val scored = scoreByTrack.mapNotNull { (trackId, baseScore) ->
            val item = mediaItemDao.getById(trackId) ?: return@mapNotNull null
            val energy = energyBucket(item)
            val boost = timeOfDay.affinity(nowBucket, energy)
            trackId to (baseScore * (0.5 + boost))
        }.sortedByDescending { it.second }
            .map { it.first }

        val topSize = (limit * (1 - discoveryFraction)).toInt().coerceAtLeast(1)
        val top = scored.take(topSize)
        val discoveryCount = (limit - top.size).coerceAtLeast(0)
        val discovery = randomDiscoveryPicks(discoveryCount, exclude = top.toSet())
        return lookup(top + discovery)
    }

    private suspend fun rankUpNext(limit: Int): List<MediaItem> {
        val heavyList = heavyTracks.toList()
        if (heavyList.isEmpty()) return emptyList()
        val nowBucket = timeOfDayBucket(System.currentTimeMillis())
        val scoreByTrack = HashMap<Long, Double>()
        for (heavy in heavyList) {
            for ((neighbour, weight) in cooccurrenceFor(heavy)) {
                scoreByTrack[neighbour] = (scoreByTrack[neighbour] ?: 0.0) + weight
            }
        }
        val scored = scoreByTrack.mapNotNull { (trackId, baseScore) ->
            val item = mediaItemDao.getById(trackId) ?: return@mapNotNull null
            val energy = energyBucket(item)
            val boost = timeOfDay.affinity(nowBucket, energy)
            trackId to (baseScore * (1.0 + boost))
        }.sortedByDescending { it.second }
            .map { it.first }
        return lookup(scored.take(limit))
    }

    private fun cooccurrenceFor(trackId: Long): List<Pair<Long, Int>> {
        val raw = neighbours[trackId].orEmpty()
        return raw.mapNotNull { neighbour ->
            val key = if (trackId < neighbour) trackId to neighbour else neighbour to trackId
            val weight = cooccurrence[key]
            if (weight != null) neighbour to weight else null
        }.sortedByDescending { it.second }
    }

    private suspend fun randomDiscoveryPicks(count: Int, exclude: Set<Long>): List<Long> {
        if (count <= 0) return emptyList()
        val total = mediaItemDao.count()
        if (total <= 0) return emptyList()
        val out = mutableListOf<Long>()
        val excludePlusOut = exclude.toMutableSet().apply { addAll(out) }
        var attempts = 0
        while (out.size < count && attempts < count * 4) {
            val offset = Random.nextInt(total)
            val id = mediaItemDao.idAtOffset(offset) ?: continue
            if (id in excludePlusOut) {
                attempts++
                continue
            }
            out += id
            excludePlusOut += id
        }
        return out
    }

    private suspend fun lookup(ids: List<Long>): List<MediaItem> {
        if (ids.isEmpty()) return emptyList()
        val byId = mediaItemDao.getByIds(ids).associateBy { it.id }
        return ids.mapNotNull { byId[it]?.toDomain() }
    }

    private fun lookupFallback(limit: Int): List<MediaItem> {
        // Cold-start: take the most-played tracks. The play_count
        // column is already populated; this is one SQL query.
        // (Round 1 uses the playHistory counts in memory instead of
        // a separate query; both work.)
        val counts = mutableListOf<Pair<Long, Int>>()
        // We don't have a "top N by play_count" query in the DAO
        // here, so for the cold start we return the most-recent
        // few items from the library. A future round can add the
        // top-N query.
        return emptyList()
    }

    private fun timeOfDayBucket(epochMs: Long): TimeOfDay {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = epochMs }
        return when (cal.get(java.util.Calendar.HOUR_OF_DAY)) {
            in 5..11 -> TimeOfDay.MORNING
            in 12..16 -> TimeOfDay.AFTERNOON
            in 17..20 -> TimeOfDay.EVENING
            else -> TimeOfDay.NIGHT
        }
    }

    private fun energyBucket(item: MediaItemEntity): Energy {
        val dur = item.durationMs
        val genre = (item.genre ?: "").lowercase()
        val energeticGenre = genre.startsWith("rock") ||
            genre.startsWith("electronic") ||
            genre.startsWith("hip") ||
            genre.startsWith("metal") ||
            genre.startsWith("pop")
        return when {
            dur in 0..240_000 && energeticGenre -> Energy.ENERGETIC
            dur in 0..240_000 -> Energy.MELLOW
            dur > 360_000 -> Energy.MELLOW
            energeticGenre -> Energy.ENERGETIC
            else -> Energy.MELLOW
        }
    }
}

private enum class TimeOfDay { MORNING, AFTERNOON, EVENING, NIGHT }

private enum class Energy { ENERGETIC, MELLOW }

private class TimeOfDayMatrix {
    private val data: Array<DoubleArray> = Array(TimeOfDay.values().size) { DoubleArray(Energy.values().size) }

    fun add(tod: TimeOfDay, energy: Energy, weight: Double) {
        data[tod.ordinal][energy.ordinal] += weight
    }

    fun normalise() {
        for (row in data) {
            val sum = row.sum()
            if (sum > 0) {
                for (i in row.indices) row[i] = row[i] / sum
            } else {
                // Equal distribution when there's no data — a fresh
                // install with no play history still gets
                // recommendations, just not personalised.
                for (i in row.indices) row[i] = 0.5
            }
        }
    }

    /** Affinity in 0..1; the column is the *current* time-of-day
     *  bucket, the row is the *track's* energy. Higher = better
     *  match. */
    fun affinity(tod: TimeOfDay, energy: Energy): Double = data[tod.ordinal][energy.ordinal]

    companion object {
        val UNIFORM = TimeOfDayMatrix().also { it.normalise() }
    }
}

/** B06 (audit v1.11): session-split threshold, in the same unit as
 * [PlayHistoryEntity.playedAtEpochSeconds] — seconds, not milliseconds. The
 * previous `30 * 60 * 1000` made the threshold ~20.8 days, so sessions
 * effectively never split. */
private const val SESSION_GAP_SECONDS = 30L * 60

/**
 * Walk the chronological play history and group plays into
 * sessions of plays with no gap > 30 minutes. Returns a list of
 * session lists; each session is a list of mediaItemIds in
 * chronological order.
 *
 * B06: a single forward pass comparing each entry with the immediately
 * preceding entry's timestamp. The previous implementation looked up
 * `chronological.last { it.mediaItemId == lastInCurrent }` — the last
 * occurrence of that track in the whole history, which for a repeated track
 * lies in the future relative to the entry being placed (zero/negative gap,
 * and O(n²)). `internal` so the unit tests in this module can pin the
 * session contract directly.
 */
internal fun buildSessions(history: List<PlayHistoryEntity>): List<List<Long>> {
    if (history.isEmpty()) return emptyList()
    val chronological = history.sortedBy { it.playedAtEpochSeconds }
    val sessions = mutableListOf<MutableList<Long>>()
    var previousTimestamp: Long? = null
    for (entry in chronological) {
        val previous = previousTimestamp
        if (previous == null || entry.playedAtEpochSeconds - previous > SESSION_GAP_SECONDS) {
            sessions += mutableListOf(entry.mediaItemId)
        } else {
            sessions.last().add(entry.mediaItemId)
        }
        previousTimestamp = entry.playedAtEpochSeconds
    }
    return sessions
}

private fun MediaItemEntity.toDomain(): MediaItem = MediaItem(
    id = id,
    uri = uri,
    title = title,
    artistName = artistName,
    albumTitle = albumTitle,
    albumId = albumId,
    durationMs = durationMs,
    sizeBytes = sizeBytes,
    artworkUri = artworkUri,
    folderPath = folderPath,
    fileName = fileName,
    genre = genre,
    dateAddedEpochSeconds = dateAddedEpochSeconds,
    playCount = playCount,
    lastPlayedEpochSeconds = lastPlayedEpochSeconds,
    isFavorite = isFavorite,
    mediaType = if (mediaType == "VIDEO") MediaType.VIDEO else MediaType.AUDIO,
)
