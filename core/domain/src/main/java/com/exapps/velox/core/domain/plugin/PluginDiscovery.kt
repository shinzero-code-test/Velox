package com.exapps.velox.core.domain.plugin

/**
 * Phase 3 / Wave 3 / Round 3.5d — APK-form plugin discovery
 * foundation. The [PluginDiscovery] interface lets a host
 * implementation enumerate installed APKs that advertise the
 * `com.exapps.velox.MEDIA_SOURCE_PROVIDER` intent filter and
 * return each as a [MediaSourceProvider].
 *
 * The host implementation (`:core:data`) walks PackageManager,
 * gates on the signature-level `PLUGIN_HOST` permission, loads
 * the provider class via `PathClassLoader` with
 * `initialize = false`, and only instantiates classes verified
 * assignable to [MediaSourceProvider] with a public no-arg
 * constructor (audit P-1, v1.11.0). The registry calls
 * [discover] exactly once and caches the result.
 */
interface PluginDiscovery {
    /** Enumerate every installed plugin. Order is undefined. */
    suspend fun discover(): List<MediaSourceProvider>
}
