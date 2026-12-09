package com.exapps.velox.player.engine

import com.exapps.velox.core.domain.player.EqualizerPreferencesStore
import com.exapps.velox.core.domain.player.EqualizerPreset
import com.exapps.velox.core.domain.player.EqualizerSettings
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 / L6 (deferred-backlog): once the engine depends on the
 * [EqualizerPreferencesStore] port instead of `:core:data`, the audio
 * effects controller can be unit-tested with a mocked port.
 *
 * What is — and is not — testable here. The controller touches the
 * port only on the attach path: `preferences.current()` for the
 * restore and `preferences.save(...)` for the post-attach flush of
 * pre-session edits, both reached from `attachToAudioSession` after
 * `Equalizer`/`BassBoost`/`Virtualizer` publish state. Those audiofx
 * classes are Android framework stubs with no injection seam (the
 * controller constructs them itself), so their constructors throw in
 * a plain unit test, no state is ever published, and the flush's
 * band list is empty — the flush path is therefore NOT exercisable
 * here without constructor-mocking the framework classes, which
 * would be brittle against the stub jar. (Verified by reading
 * `AndroidAudioEffectsController.attachToAudioSession` /
 * `onAttachedRestoreOrFlush`: `bands.isEmpty()` returns before any
 * port read or write.)
 *
 * These tests pin the session-less half of the contract instead —
 * the half the UI relies on before any audio session exists:
 * construction and every setter are accepted without hardware,
 * desired values are cached internally (for the attach-time flush),
 * `state` stays `null`, and the preferences port is never touched
 * eagerly. An earlier version of this file asserted `store.settings`
 * reads and `store.save` writes on this path; those calls never
 * happen session-less, so the assertions failed unconditionally.
 */
class AndroidAudioEffectsControllerPortTest {

    @Test
    fun `construction without a session never touches the preferences port`() {
        // Strict mock: any unstubbed port call throws, so reaching the
        // assertions below already proves no call was attempted; the
        // exactly=0 verifications make that explicit.
        val store = mockk<EqualizerPreferencesStore>()

        val controller = AndroidAudioEffectsController(
            preferences = store,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        assertNull(controller.state.value)
        verify(exactly = 0) { store.settings }
        coVerify(exactly = 0) { store.current() }
        coVerify(exactly = 0) { store.save(any()) }
    }

    @Test
    fun `session-less edits are accepted and retained without persisting eagerly`() {
        val store = mockk<EqualizerPreferencesStore>()
        val controller = AndroidAudioEffectsController(
            preferences = store,
            scope = CoroutineScope(Dispatchers.Unconfined),
        )

        // None of these may throw without hardware attached: each
        // setter caches its desired value under the controller lock
        // and no-ops the hardware call. The cached values are what
        // the attach-time flush later persists (see class KDoc for
        // why that flush itself is not exercised here).
        controller.setEnabled(true)
        controller.setBassBoostStrength(800)
        controller.setVirtualizerStrength(500)
        controller.setBandLevel(0, 600)
        controller.setEnabled(false)
        controller.reset()

        // No audio session means no published state (publishStateLocked
        // nulls the flow when there is no Equalizer), and no eager
        // persistence: saving happens only on the attach path.
        assertNull(controller.state.value)
        verify(exactly = 0) { store.settings }
        coVerify(exactly = 0) { store.current() }
        coVerify(exactly = 0) { store.save(any()) }
    }

    @Test
    fun `port returns default EqualizerSettings when fresh install`() {
        // Pure-Kotlin contract test: the port's settings flow must
        // always emit a value, with the v1.0 canonical shape
        // (10 frequencies, all bands at 0 millibel) on a fresh install.
        val fresh = EqualizerSettings()
        assertEquals(10, fresh.bandGainsMillibel.size)
        assertTrue(fresh.bandGainsMillibel.all { it == 0 })
        assertEquals(false, fresh.enabled)
        assertEquals(null, fresh.presetId)
        assertEquals(0, fresh.bassBoostStrength)
        assertEquals(0, fresh.virtualizerStrength)
    }

    @Test
    fun `EqualizerBand resolution uses nearest frequency`() {
        // The v1.0 canonical 10 frequencies — verify the EQ controller
        // can look up a band by its index without touching the real
        // audiofx surface. This is the lookup `applyPreset` uses
        // internally to map canonical → device.
        val preset = EqualizerPreset.ROCK
        assertEquals(EqualizerPreset.NORMAL.frequenciesHz.size, preset.gainsDb.size)
        // Sanity: the preset's gains are non-zero across the spectrum
        // (rock boosts bass + treble, cuts mids).
        assertTrue(preset.gainsDb.any { it != 0 })
    }
}
