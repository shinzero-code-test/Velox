package com.exapps.velox

import android.app.Application
import android.util.Log
import com.exapps.velox.core.data.plugin.PluginRegistryAdapter
import com.exapps.velox.core.data.preferences.UserSettingsPreferences
import com.exapps.velox.core.data.preferences.VeloxLocaleManager
import com.exapps.velox.core.domain.player.DecoderPreferenceStore
import com.exapps.velox.core.domain.theme.ThemeRegistry
import java.io.File
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.runBlocking
import javax.inject.Inject

@HiltAndroidApp
class VeloxApplication : Application() {

    @Inject lateinit var localeManager: VeloxLocaleManager
    @Inject lateinit var userSettings: UserSettingsPreferences
    @Inject lateinit var decoderPreferenceStore: DecoderPreferenceStore
    @Inject lateinit var themeRegistry: ThemeRegistry
    @Inject lateinit var pluginRegistryAdapter: PluginRegistryAdapter

    companion object {
        const val LAST_CRASH_FILE = "last_crash.txt"
        const val PREV_CRASH_FILE = "last_crash_prev.txt"
    }

    override fun onCreate() {
        super.onCreate()

        // Phase 1.1 "Crash & ANR hardening": persist the last crash so it can be
        // inspected/shared from Settings → About even after the process is gone.
        // L10 (app-shell review): keep one previous report so consecutive crashes
        // don't erase each other before the About screen can read them.
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val current = File(filesDir, LAST_CRASH_FILE)
                if (current.isFile) {
                    current.renameTo(File(filesDir, PREV_CRASH_FILE))
                }
                File(filesDir, LAST_CRASH_FILE).writeText(
                    buildString {
                        appendLine("time_epoch_ms=" + System.currentTimeMillis())
                        appendLine("thread=" + thread.name)
                        appendLine(android.util.Log.getStackTraceString(throwable))
                    },
                )
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
        // H5 (player-stack review): warm the caches the playback service reads
        // synchronously on its main thread (locale → attachBaseContext, decoder
        // preference → renderers factory). Doing it here, while the process is
        // still cold-starting, costs a single DataStore read per key rather
        // than one per service create.
        // Explore H6 follow-up: each prime is isolated in its own runCatching
        // — a corrupt or unreadable DataStore must not crash cold start. A
        // failed prime logs a warning and startup continues with that cache
        // at its default, without cascading into the remaining primes.
        runBlocking {
            runCatching { localeManager.load() }
                .onFailure { Log.w("VeloxApplication", "Locale prime failed; continuing with defaults", it) }
            runCatching { userSettings.primeCache() }
                .onFailure { Log.w("VeloxApplication", "User settings prime failed; continuing with defaults", it) }
            // B07 (audit v1.11): also prime the domain-port adapter the player
            // factory actually reads — priming UserSettingsPreferences alone
            // left the adapter's cachedPreferSoftware at its hard-coded false.
            runCatching { decoderPreferenceStore.primeCache() }
                .onFailure { Log.w("VeloxApplication", "Decoder preference prime failed; continuing with defaults", it) }
            // Phase 3 / Milestone 2: prime the active-theme cache so the
            // very first composition of MainActivity sees a resolved
            // VeloxThemeSpec instead of a fallback.
            runCatching { themeRegistry.primeCache() }
                .onFailure { Log.w("VeloxApplication", "Theme registry prime failed; continuing with defaults", it) }
            // 20-H5 (QA gate follow-up): warm the plugin disabled-id cache so
            // the non-suspend routing path filters disabled providers from
            // the very first lookup instead of failing open on an empty cache.
            runCatching { pluginRegistryAdapter.primeDisabledCache() }
                .onFailure { Log.w("VeloxApplication", "Plugin disabled-cache prime failed; continuing with defaults", it) }
        }
        VeloxLocaleManager.instance = localeManager
    }
}
