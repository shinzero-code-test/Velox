package com.exapps.velox.core.data.plugin

import com.exapps.velox.core.common.di.ApplicationScope
import com.exapps.velox.core.data.preferences.PluginPreferences
import com.exapps.velox.core.domain.plugin.MediaSourceProvider
import com.exapps.velox.core.domain.plugin.PluginDiscovery
import com.exapps.velox.core.domain.plugin.PluginRegistry
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Phase 3 / Milestone 4 — Plugin registry default implementation.
 *
 * Phase 3 / Wave 3 / Round 3.5d — also folds in third-party
 * plugins returned by [PluginDiscovery.discover] (APK-form
 * plugins). The Hilt-bound `Set<MediaSourceProvider>` is the
 * first-party surface; the discovery list is appended (with
 * dedup by [MediaSourceProvider.id]).
 *
 * v1.9.x — Per-plugin enable/disable: disabled ids are persisted
 * in [PluginPreferences] (DataStore StringSet) and cached in
 * memory so the hot path [providerForScheme] (called on ExoPlayer's
 * loader thread, non-suspend) can filter without blocking.
 *
 * v1.11.0 (audit finding 1a / Principal B5+H6) — Discovery now
 * runs **once, eagerly**, on [appScope] at construction, and the
 * result is cached for the life of the process:
 *
 *  - Eager, not lazy inside [available]: [providerForScheme] is a
 *    non-suspend hot path on the loader thread and cannot trigger
 *    suspend discovery itself. Lazy-on-first-[available] would
 *    leave APK-plugin schemes unroutable until the user opened
 *    Settings → Plugins. Eager discovery off-main (the app scope
 *    uses `Dispatchers.Default`, not main) also removes the
 *    main-thread PackageManager walk / reflective instantiation
 *    that previously happened inside the Plugins screen's
 *    `viewModelScope` (Principal H6).
 *  - [available] awaits the same [discoveryDeferred] and merges
 *    from the cache — it never re-walks PackageManager or
 *    re-instantiates providers. A plugin installed while the
 *    process is running therefore appears after the next process
 *    start (no in-process refresh trigger exists yet).
 *  - Discovered providers are merged into the hot scheme map on
 *    completion, **first-party wins** on duplicate schemes (and
 *    on duplicate ids in [available]). The previous behaviour —
 *    discovered providers listed but never routed — is gone.
 *
 * G-3c (security gate §2.4) — a discovered provider whose id
 * collides with a first-party id (or with an earlier discovered
 * provider) is excluded **entirely** from the hot scheme map, not
 * just from its overlapping schemes: [available] already hides
 * such a duplicate behind the winning entry, so letting its novel
 * schemes route would create routing the Plugins UI cannot show
 * or toggle. First-party providers are always merged (the
 * disabled filter still applies at lookup time).
 */
@Singleton
class PluginRegistryAdapter @Inject constructor(
    private val providers: Set<@JvmSuppressWildcards MediaSourceProvider>,
    private val discovery: PluginDiscovery,
    private val pluginPreferences: PluginPreferences,
    @ApplicationScope private val appScope: CoroutineScope,
) : PluginRegistry {

    /** Guards [disabledCache], [hotByScheme] and [discoveredCache] so a
     *  [setEnabled] optimistic update cannot lose a concurrent toggle or
     *  interleave with the collector / discovery publication (Principal H5). */
    private val lock = Any()

    @Volatile
    private var disabledCache: Set<String> = emptySet()

    /** Hot scheme → provider map. Starts as first-party only; replaced
     *  wholesale once discovery completes (first-party still wins). */
    @Volatile
    private var hotByScheme: Map<String, MediaSourceProvider> = firstPartyByScheme()

    @Volatile
    private var discoveredCache: List<MediaSourceProvider> = emptyList()

    /**
     * The one and only discovery run. Launched eagerly on [appScope];
     * [available] awaits it, [providerForScheme] reads the published
     * [hotByScheme] without suspending. A discovery failure degrades
     * to "no third-party providers" rather than failing the registry
     * (matching the previous per-plugin `runCatching` isolation).
     */
    private val discoveryDeferred: Deferred<Unit> = appScope.async {
        val discovered = runCatching { discovery.discover() }.getOrDefault(emptyList())
        synchronized(lock) {
            discoveredCache = discovered
            hotByScheme = mergeByScheme(discovered)
        }
    }

    init {
        // Warm cache asynchronously; first call before prime is emptySet (all enabled).
        appScope.launch {
            pluginPreferences.disabledIds.collect { ids ->
                synchronized(lock) { disabledCache = ids }
            }
        }
    }

    /**
     * Synchronously (suspending until the first emission) loads the
     * persisted disabled-id set into [disabledCache]. The app layer
     * calls this during startup priming (finding 20-H5) to close the
     * fail-open window between registry construction and the async
     * collector in [init] emitting: without priming, playback started
     * in that window routes through providers the user disabled.
     * The [init] collector keeps the cache fresh afterwards.
     */
    suspend fun primeDisabledCache() {
        val ids = pluginPreferences.disabledIds.first()
        synchronized(lock) { disabledCache = ids }
    }

    private fun firstPartyByScheme(): Map<String, MediaSourceProvider> =
        mergeByScheme(emptyList())

    /** First-party entries are inserted first and therefore win duplicate
     *  schemes; discovered providers only fill schemes nobody claimed.
     *
     *  G-3c: a discovered provider whose id collides with a first-party
     *  id — or with an earlier discovered provider's id — is skipped
     *  entirely (none of its schemes enter the map). Such a duplicate
     *  is invisible in [available] (deduped behind the winner), so
     *  routing any of its schemes would be hidden routing the UI
     *  cannot show or toggle. */
    private fun mergeByScheme(
        discovered: List<MediaSourceProvider>,
    ): Map<String, MediaSourceProvider> {
        val byScheme = LinkedHashMap<String, MediaSourceProvider>()
        for (provider in providers) {
            for (protocol in provider.supportedProtocols) {
                byScheme.putIfAbsent(protocol.lowercase(), provider)
            }
        }
        val firstPartyIds = providers.mapTo(HashSet()) { it.id }
        val acceptedDiscoveredIds = HashSet<String>()
        for (provider in discovered) {
            if (provider.id in firstPartyIds) continue
            if (!acceptedDiscoveredIds.add(provider.id)) continue
            for (protocol in provider.supportedProtocols) {
                byScheme.putIfAbsent(protocol.lowercase(), provider)
            }
        }
        return byScheme
    }

    override fun providerForScheme(scheme: String): MediaSourceProvider? {
        // Hot path must not suspend — check the in-memory caches under one
        // lock so the scheme entry and the disabled set are read coherently.
        synchronized(lock) {
            val provider = hotByScheme[scheme.lowercase()] ?: return null
            return if (provider.id in disabledCache) null else provider
        }
    }

    override suspend fun available(): List<MediaSourceProvider> {
        // Wait for the single eager discovery run (a no-op once it has
        // completed) — never re-discover here.
        discoveryDeferred.await()
        // Merge first-party (Hilt) + third-party (APK discovery) from cache.
        // Dedup by id; the Hilt-bound list wins on collision.
        val byId = LinkedHashMap<String, MediaSourceProvider>()
        for (p in providers) byId.putIfAbsent(p.id, p)
        for (p in discoveredCache) byId.putIfAbsent(p.id, p)
        return byId.values.sortedBy { it.id }
    }

    override suspend fun isEnabled(id: String): Boolean = pluginPreferences.isEnabled(id)

    override suspend fun setEnabled(id: String, enabled: Boolean) {
        pluginPreferences.setEnabled(id, enabled)
        // Optimistically update cache so subsequent providerForScheme sees new value
        // without waiting for DataStore flow emission. The read-modify-write
        // is atomic under [lock]; the collector applies the persisted value
        // under the same lock, so concurrent toggles cannot lose updates.
        synchronized(lock) {
            disabledCache = if (enabled) disabledCache - id else disabledCache + id
        }
    }

    override fun observeDisabledIds(): Flow<Set<String>> = pluginPreferences.disabledIds
}
