package com.exapps.velox.core.data.plugin

import com.exapps.velox.core.data.preferences.PluginPreferences
import com.exapps.velox.core.domain.plugin.LocalizedPluginName
import com.exapps.velox.core.domain.plugin.MediaEntry
import com.exapps.velox.core.domain.plugin.MediaSourceProvider
import com.exapps.velox.core.domain.plugin.MediaStream
import com.exapps.velox.core.domain.plugin.PluginDiscovery
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Phase 3 / Wave 3 / Round 3.5d — registry contract tests for
 * the merged first-party + discovery surface.
 *
 * v1.11.0 (audit finding 1a / Principal B5): discovered APK providers
 * are now merged into the hot scheme map (first-party wins) instead
 * of being listed-only, and discovery runs exactly once. These tests
 * pin the inverted hot-path behaviour, the disabled filter on the
 * hot path, and duplicate-scheme precedence.
 */
class PluginRegistryAdapterTest {

    @Test
    fun `available merges first-party and discovery with first-party winning on duplicate ids`() = runTest {
        val firstParty = setOf(
            FakeProvider("velox-http", listOf("http", "https")),
            FakeProvider("velox-smb", listOf("smb")),
        )
        // Discovery has a "velox-http" duplicate (should be ignored)
        // and a brand-new "external-nfs" provider (should win through).
        val registry = newRegistry(
            firstParty = firstParty,
            discovered = listOf(
                FakeProvider("velox-http", listOf("http")),
                FakeProvider("external-nfs", listOf("nfs")),
            ),
        )
        val ids = registry.available().map { it.id }
        // First-party's velox-http wins; velox-smb and external-nfs both come through.
        assertEquals(listOf("external-nfs", "velox-http", "velox-smb"), ids)
    }

    @Test
    fun `available returns first-party list when discovery is empty`() = runTest {
        val registry = newRegistry(
            firstParty = setOf(FakeProvider("velox-http", listOf("http"))),
            discovered = emptyList(),
        )
        val ids = registry.available().map { it.id }
        assertEquals(listOf("velox-http"), ids)
    }

    @Test
    fun `providerForScheme routes discovered plugins in the hot path`() {
        val registry = newRegistry(
            firstParty = setOf(FakeProvider("velox-smb", listOf("smb"))),
            discovered = listOf(FakeProvider("external-nfs", listOf("nfs"))),
        )
        // v1.11.0: discovery plugins DO appear in the hot path now —
        // they are merged into the cached scheme map at startup.
        assertEquals("velox-smb", registry.providerForScheme("smb")?.id)
        assertEquals("external-nfs", registry.providerForScheme("nfs")?.id)
        assertNull("unknown scheme", registry.providerForScheme("unknown"))
    }

    @Test
    fun `disabled provider is excluded from providerForScheme but still listed`() = runTest {
        val registry = newRegistry(
            firstParty = setOf(
                FakeProvider("velox-smb", listOf("smb")),
                FakeProvider("velox-ftp", listOf("ftp")),
            ),
            discovered = emptyList(),
            disabledIds = setOf("velox-smb"),
        )
        // Hot path honours the disabled cache (audit finding 1b).
        assertNull("disabled velox-smb must not route", registry.providerForScheme("smb"))
        assertEquals("velox-ftp", registry.providerForScheme("ftp")?.id)
        // available() still lists disabled providers so the Settings UI
        // can show their toggle.
        assertEquals(
            listOf("velox-ftp", "velox-smb"),
            registry.available().map { it.id },
        )
    }

    @Test
    fun `duplicate scheme resolves to first-party provider`() {
        val firstPartyHttp = FakeProvider("velox-http", listOf("http", "https"))
        val registry = newRegistry(
            firstParty = setOf(firstPartyHttp),
            discovered = listOf(FakeProvider("external-http", listOf("http"))),
        )
        assertSame(firstPartyHttp, registry.providerForScheme("http"))
        assertSame(firstPartyHttp, registry.providerForScheme("https"))
    }

    @Test
    fun `discovered provider squatting a first-party id routes nothing, not even novel schemes`() = runTest {
        // G-3c (security gate §2.4): a same-signer discovered provider
        // claiming a first-party id is hidden from available() behind
        // the first-party entry, so NONE of its schemes may route —
        // not its novel one, which would otherwise be routing the
        // Plugins UI cannot show or toggle.
        val firstPartySmb = FakeProvider("velox-smb", listOf("smb"))
        val registry = newRegistry(
            firstParty = setOf(firstPartySmb),
            discovered = listOf(
                FakeProvider("velox-smb", listOf("smb", "squattedproto")),
                FakeProvider("external-nfs", listOf("nfs")),
            ),
        )
        assertNull("squatter's novel scheme must not route", registry.providerForScheme("squattedproto"))
        assertSame(firstPartySmb, registry.providerForScheme("smb"))
        // Control: a discovered provider with a fresh id still routes.
        assertEquals("external-nfs", registry.providerForScheme("nfs")?.id)
        // available() shows the id exactly once, as the first-party instance.
        val available = registry.available()
        assertEquals(listOf("external-nfs", "velox-smb"), available.map { it.id })
        assertSame(firstPartySmb, available.single { it.id == "velox-smb" })
    }

    @Test
    fun `second discovered provider sharing an id with an earlier one routes nothing`() {
        // G-3c parenthetical: within-list id duplicates get the same
        // treatment — only the first (list-visible) entry may route.
        val firstDup = FakeProvider("external-dup", listOf("dup-a"))
        val registry = newRegistry(
            firstParty = setOf(FakeProvider("velox-http", listOf("http"))),
            discovered = listOf(
                firstDup,
                FakeProvider("external-dup", listOf("dup-b")),
            ),
        )
        assertSame(firstDup, registry.providerForScheme("dup-a"))
        assertNull("second duplicate's novel scheme must not route", registry.providerForScheme("dup-b"))
    }

    @Test
    fun `primeDisabledCache closes the startup fail-open window`() = runTest {
        // 20-H5: before priming, a provider the user disabled can still
        // route (fail-open) because the init collector has not emitted
        // yet. Reproduce that window with a Standard dispatcher scope
        // whose queued init work has not run.
        val scope = TestScope(StandardTestDispatcher())
        val registry = PluginRegistryAdapter(
            providers = setOf(
                FakeProvider("velox-smb", listOf("smb")),
                FakeProvider("velox-ftp", listOf("ftp")),
            ),
            discovery = object : PluginDiscovery {
                override suspend fun discover(): List<MediaSourceProvider> = emptyList()
            },
            pluginPreferences = fakePluginPreferences(setOf("velox-smb")),
            appScope = scope,
        )
        assertEquals(
            "pre-prime fail-open window (known H5 behaviour)",
            "velox-smb",
            registry.providerForScheme("smb")?.id,
        )
        registry.primeDisabledCache()
        assertNull("after priming, disabled provider must not route", registry.providerForScheme("smb"))
        assertEquals("velox-ftp", registry.providerForScheme("ftp")?.id)
        scope.testScheduler.advanceUntilIdle()
    }

    @Test
    fun `discovery runs exactly once across repeated available calls`() = runTest {
        var discoverCalls = 0
        val countingDiscovery = object : PluginDiscovery {
            override suspend fun discover(): List<MediaSourceProvider> {
                discoverCalls++
                return listOf(FakeProvider("external-nfs", listOf("nfs")))
            }
        }
        val registry = PluginRegistryAdapter(
            providers = setOf(FakeProvider("velox-http", listOf("http"))),
            discovery = countingDiscovery,
            pluginPreferences = fakePluginPreferences(emptySet()),
            appScope = TestScope(UnconfinedTestDispatcher()),
        )
        registry.available()
        registry.available()
        registry.providerForScheme("nfs")
        assertEquals(1, discoverCalls)
    }

    /**
     * Builds an adapter whose eager appScope work (disabled-cache
     * collection + discovery) has already settled: the unconfined
     * test scope runs both to their first suspension point eagerly,
     * and both fakes complete without suspending.
     */
    private fun newRegistry(
        firstParty: Set<MediaSourceProvider>,
        discovered: List<MediaSourceProvider>,
        disabledIds: Set<String> = emptySet(),
    ): PluginRegistryAdapter = PluginRegistryAdapter(
        providers = firstParty,
        discovery = object : PluginDiscovery {
            override suspend fun discover(): List<MediaSourceProvider> = discovered
        },
        pluginPreferences = fakePluginPreferences(disabledIds),
        appScope = TestScope(UnconfinedTestDispatcher()),
    )

    private fun fakePluginPreferences(disabledIds: Set<String>): PluginPreferences {
        val prefs = mockk<PluginPreferences>()
        every { prefs.disabledIds } returns flowOf(disabledIds)
        coEvery { prefs.setEnabled(any(), any()) } returns Unit
        return prefs
    }
}

private class FakeProvider(
    override val id: String,
    override val supportedProtocols: List<String>,
) : MediaSourceProvider {
    override val displayName: LocalizedPluginName = LocalizedPluginName(defaultName = id)
    override suspend fun listDirectory(url: String): List<MediaEntry> = emptyList()
    override suspend fun openStream(url: String, offset: Long?): MediaStream =
        object : MediaStream {
            override val offset: Long = offset ?: 0L
            override val totalSize: Long? = null
            override fun read() = java.io.ByteArrayInputStream(ByteArray(0))
            override fun close() {}
        }
}
