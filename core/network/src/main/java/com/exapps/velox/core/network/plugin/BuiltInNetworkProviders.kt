package com.exapps.velox.core.network.plugin

import com.exapps.velox.core.domain.plugin.LocalizedPluginName
import com.exapps.velox.core.domain.plugin.MediaEntry
import com.exapps.velox.core.domain.plugin.MediaSourceProvider
import com.exapps.velox.core.domain.plugin.MediaStream
import com.exapps.velox.core.network.model.NetworkEntry
import com.exapps.velox.core.network.net.FtpClientHolder
import com.exapps.velox.core.network.net.SmbClient
import com.exapps.velox.core.network.net.WebDavClient
import com.exapps.velox.core.network.repo.NetworkLibraryRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 3 / Wave 3 / Round 3.5b — built-in `MediaSourceProvider`
 * adapters for the three first-party network clients (SMB, FTP,
 * WebDAV). Each wraps a concrete client and uses the existing
 * [NetworkLibraryRepository.findServerCached] to resolve the
 * credential context for a URL — same path the legacy
 * `RoutingDataSource` uses, so behaviour matches the
 * pre-plugin browsing/streaming surface exactly.
 *
 * The Hilt wiring aggregates all three via `@IntoSet` so they
 * land in the `PluginRegistry`'s multibound set, alongside the
 * `HttpUrlProvider` from `:core:data`. After this change, the
 * Settings → About → Plugins list shows all four first-party
 * providers, and the engine router picks the right one by scheme.
 */
@Singleton
class SmbMediaSourceProvider @Inject constructor(
    private val client: SmbClient,
    private val repository: NetworkLibraryRepository,
) : MediaSourceProvider {
    override val id: String = "velox-smb"
    override val displayName: LocalizedPluginName = LocalizedPluginName(
        defaultName = "SMB / CIFS",
        ar = "SMB / CIFS",
        en = "SMB / CIFS",
    )
    override val supportedProtocols: List<String> = listOf("smb")
    override suspend fun listDirectory(url: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        val server = repository.findServerCached(url)
            ?: error("No saved network server matches $url")
        client.list(server, url).map { it.toMediaEntry() }
    }
    override suspend fun openStream(url: String, offset: Long?): MediaStream = withContext(Dispatchers.IO) {
        val server = repository.findServerCached(url)
            ?: error("No saved network server matches $url")
        // Range-aware: honour byte offset via skip. For these protocols we
        // could also translate bytes→ms for a true range request, but byte
        // skipping is always correct (if slower) and avoids the lossy
        // BYTES_PER_MS heuristic. ExoPlayer will re-open with a larger
        // offset for forward seeks; the skip loop is bounded by offset.
        val raw = client.openStream(server, url, positionMs = 0L)
        val effectiveOffset = skipFully(raw, offset)
        wrapStream(raw, effectiveOffset)
    }
}

@Singleton
class FtpMediaSourceProvider @Inject constructor(
    private val client: FtpClientHolder,
    private val repository: NetworkLibraryRepository,
) : MediaSourceProvider {
    override val id: String = "velox-ftp"
    // Security C-3: FTPS is no longer advertised. The underlying client
    // is plain FTP (no TLS), so claiming "ftps" would offer credentials
    // in cleartext under a false sense of security. `ftps://` URLs now
    // fall through to an error instead of silently downgrading.
    override val displayName: LocalizedPluginName = LocalizedPluginName(
        defaultName = "FTP",
        ar = "FTP",
        en = "FTP",
    )
    override val supportedProtocols: List<String> = listOf("ftp")
    override suspend fun listDirectory(url: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        val server = repository.findServerCached(url)
            ?: error("No saved network server matches $url")
        client.list(server, url).map { it.toMediaEntry() }
    }
    override suspend fun openStream(url: String, offset: Long?): MediaStream = withContext(Dispatchers.IO) {
        val server = repository.findServerCached(url)
            ?: error("No saved network server matches $url")
        val raw = client.openStream(server, url, positionMs = 0L)
        val effectiveOffset = skipFully(raw, offset)
        wrapStream(raw, effectiveOffset)
    }
}

@Singleton
class WebDavMediaSourceProvider @Inject constructor(
    private val client: WebDavClient,
    private val repository: NetworkLibraryRepository,
) : MediaSourceProvider {
    override val id: String = "velox-webdav"
    override val displayName: LocalizedPluginName = LocalizedPluginName(
        defaultName = "WebDAV",
        ar = "WebDAV",
        en = "WebDAV",
    )
    override val supportedProtocols: List<String> = listOf("dav", "davs")
    override suspend fun listDirectory(url: String): List<MediaEntry> = withContext(Dispatchers.IO) {
        val server = repository.findServerCached(url)
            ?: error("No saved network server matches $url")
        client.list(server, url).map { it.toMediaEntry() }
    }
    override suspend fun openStream(url: String, offset: Long?): MediaStream = withContext(Dispatchers.IO) {
        val server = repository.findServerCached(url)
            ?: error("No saved network server matches $url")
        val raw = client.openStream(server, url, positionMs = 0L)
        val effectiveOffset = skipFully(raw, offset)
        wrapStream(raw, effectiveOffset)
    }
}

/** Hilt module — three providers in one multibound set. */
@Module
@InstallIn(SingletonComponent::class)
abstract class BuiltInNetworkProvidersModule {

    @Binds
    @IntoSet
    abstract fun bindSmbProvider(impl: SmbMediaSourceProvider): MediaSourceProvider

    @Binds
    @IntoSet
    abstract fun bindFtpProvider(impl: FtpMediaSourceProvider): MediaSourceProvider

    @Binds
    @IntoSet
    abstract fun bindWebDavProvider(impl: WebDavMediaSourceProvider): MediaSourceProvider
}

// --- private helpers ---------------------------------------------------------

/**
 * Skips exactly [offset] bytes (0 when [offset] is null/non-positive)
 * and returns the position the stream now sits at. Throws (closing the
 * stream first) when the skip is stuck or short, mirroring the legacy
 * loop in `VeloxDataSourceFactory` — so on success the returned value
 * is the honest post-skip `MediaStream.offset`.
 */
private fun skipFully(stream: java.io.InputStream, offset: Long?): Long {
    if (offset == null || offset <= 0L) return 0L
    var remaining = offset
    try {
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped <= 0) throw java.io.IOException(
                "Cannot honour offset $offset (stuck at ${offset - remaining})"
            )
            remaining -= skipped
        }
    } catch (error: java.io.IOException) {
        runCatching { stream.close() }
        throw error
    }
    return offset
}

/**
 * Wrap the [NetworkClient]'s blocking [java.io.InputStream] in a
 * [MediaStream]. The client stream's `close()` releases the
 * underlying protocol handle; we forward that to the
 * `MediaStream.close()` contract. The explicit `: Unit` is
 * required because `runCatching` infers `Result<Unit>`, which
 * would not satisfy the override's `Unit` return type.
 */
private fun wrapStream(
    raw: java.io.InputStream,
    offset: Long,
): MediaStream = object : MediaStream {
    // Honest post-skip position: [skipFully] only returns normally once
    // the requested offset has been consumed (or offset was 0/null).
    override val offset: Long = offset
    override val totalSize: Long? = null
    override fun read(): java.io.InputStream = raw
    override fun close(): Unit {
        runCatching { raw.close() }
    }
}

private fun NetworkEntry.toMediaEntry(): MediaEntry = MediaEntry(
    name = name,
    url = url,
    isDirectory = isDirectory,
    sizeBytes = sizeBytes.takeIf { it >= 0 },
    lastModifiedEpochSeconds = null,
    mimeType = null,
)
