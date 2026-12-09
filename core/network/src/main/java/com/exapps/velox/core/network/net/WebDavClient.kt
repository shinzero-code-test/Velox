package com.exapps.velox.core.network.net

import com.exapps.velox.core.network.model.NetworkEntry
import com.exapps.velox.core.network.model.NetworkServer
import java.io.InputStream
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Minimal WebDAV client over OkHttp (Phase 2 "Network browsing"): PROPFIND Depth:1
 * listing with namespace-agnostic XML parsing, and ranged GET for streaming.
 */
class WebDavClient @javax.inject.Inject constructor() : NetworkClient {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    /** dav(s)://host[:port]/path → https?://host[:port]/path honouring the secure flag. */
    private fun toHttpUrl(url: String, secure: Boolean): String {
        val isSecure = url.startsWith("davs") || secure
        return if (isSecure) url.replaceFirst("davs://", "https://").replaceFirst("dav://", "https://")
        else url.replaceFirst("dav://", "http://")
    }

    private fun authHeader(server: NetworkServer): String? =
        server.username.takeIf { it.isNotBlank() }?.let { Credentials.basic(it, server.password) }

    private fun request(server: NetworkServer, url: String): Request.Builder {
        val httpUrl = toHttpUrl(url, server.secure)
        // C-1 (audit v1.11, security): never attach the configured server's
        // Basic credentials to a URL on a different host. Playback already
        // resolves its server by host (VeloxDataSourceFactory), but the
        // browsing path holds the NetworkServer directly and would happily
        // send credentials to a server-supplied foreign href. Host-only
        // comparison (not port): NetworkUrls.root omits the port when it is
        // the protocol default, so effective-port equality is not reliably
        // derivable from the stored server record.
        val targetHost = httpHostOf(httpUrl)
            ?: throw IllegalStateException("WebDAV URL has no parseable host: $url")
        val configuredHost = canonicalConfiguredHost(server.host)
        check(targetHost.equals(configuredHost, ignoreCase = true)) {
            "Refusing to send WebDAV credentials to foreign host '$targetHost'"
        }
        return Request.Builder().url(httpUrl).apply {
            authHeader(server)?.let { header("Authorization", it) }
        }
    }

    // httpHostOf / canonicalConfiguredHost (the G-3a host gate) live at the
    // bottom of this file as internal top-level functions so unit tests can
    // exercise the exact parser the gate uses — behaviour unchanged.

    override fun list(server: NetworkServer, url: String): List<NetworkEntry> {
        val body = PROPFIND_BODY.toRequestBody("application/xml".toMediaType())
        val call = request(server, url.trimEnd('/') + "/")
            .header("Depth", "1")
            .method("PROPFIND", body)
            .build()

        http.newCall(call).execute().use { response ->
            if (response.code != 207 && !response.isSuccessful) {
                throw IllegalStateException("WebDAV PROPFIND failed: ${response.code}")
            }
            val xml = response.body?.string().orEmpty()
            return parsePropfind(xml, url)
                .sortedWith(compareByDescending<NetworkEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    /** Namespace-agnostic DOM walk — servers disagree on the DAV prefix. */
    private fun parsePropfind(xml: String, directoryUrl: String): List<NetworkEntry> {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val doc = factory.newDocumentBuilder().parse(java.io.ByteArrayInputStream(xml.toByteArray()))

        val entries = mutableListOf<NetworkEntry>()
        val responses = nodeListToList(doc.getElementsByTagName("*"))
            .filter { it.nodeName.substringAfter(':') == "response" }

        for (response in responses) {
            val children = nodeListToList(response.childNodes)

            fun prop(localName: String): org.w3c.dom.Node? {
                // data-layer (review): only the first propstat was
                // inspected, so servers that split properties across
                // multiple propstat elements (with 200 status each)
                // returned -1 size / non-collection for half the
                // entries. Merge across every 200-status propstat in
                // document order.
                val propstats = children.filter { it.nodeName.substringAfter(':') == "propstat" }
                for (propstat in propstats) {
                    val propNode = nodeListToList(propstat.childNodes)
                        .firstOrNull { it.nodeName.substringAfter(':') == "prop" } ?: continue
                    val found = nodeListToList(propNode.childNodes)
                        .firstOrNull { it.nodeName.substringAfter(':') == localName }
                    if (found != null) return found
                }
                return null
            }

            val href = children.firstOrNull { it.nodeName.substringAfter(':') == "href" }?.textContent ?: continue

            val resourceType = prop("resourcetype")
            val isDirectory = resourceType?.let { rt ->
                nodeListToList(rt.childNodes).any { it.nodeName.substringAfter(':') == "collection" }
            } ?: false

            val size = prop("getcontentlength")?.textContent?.toLongOrNull() ?: -1L
            // M6 (data-layer review): decode only the final raw segment with
            // android.net.Uri.decode — form-style URLDecoder on the whole href
            // turned encoded %2F into '/' (splitting names) and '+' into spaces.
            val name = android.net.Uri.decode(href.trimEnd('/').substringAfterLast('/'))

            // C-1: a foreign-host absolute href is dropped here, so it never
            // surfaces as a tappable entry (the request() gate is the second
            // line of defence for URLs that arrive by any other path).
            val entryUrl = absoluteDavUrl(directoryUrl, href) ?: continue
            entries += NetworkEntry(
                name = name,
                url = entryUrl,
                isDirectory = isDirectory,
                sizeBytes = size,
            )
        }

        // Depth:1 includes the requested collection itself — drop it.
        return entries.filterNot { it.url.trimEnd('/') == directoryUrl.trimEnd('/') }
    }

    /**
     * B01 + C-1 (audit v1.11): resolve a server href onto the directory's own
     * dav(s) authority, or return null for a foreign-host absolute href.
     * Authority extraction must skip the scheme (`dav://nas/…` — taking the
     * substring before the first `/` yields `"dav:"` and produced the bogus
     * `dav://http:/…` child URLs). Absolute hrefs on the same host are
     * grafted onto the directory authority/scheme, which also normalises
     * `http(s)://` hrefs back to `dav(s)://` so playback host matching works.
     */
    private fun absoluteDavUrl(directoryUrl: String, href: String): String? {
        val secure = directoryUrl.startsWith("davs")
        val davScheme = if (secure) "davs" else "dav"
        val afterScheme = directoryUrl.substringAfter("://", missingDelimiterValue = "")
        if (afterScheme.isEmpty()) return null
        val directoryAuthority = afterScheme.substringBefore('/')
        val directoryHost = httpHostOf(directoryUrl) ?: return null

        val hrefSchemeEnd = href.indexOf("://")
        if (hrefSchemeEnd >= 0) {
            val hrefHost = httpHostOf(href) ?: return null
            if (!hrefHost.equals(directoryHost, ignoreCase = true)) return null
            val hrefAfterScheme = href.substring(hrefSchemeEnd + 3)
            val hrefAuthority = hrefAfterScheme.substringBefore('/')
            val path = hrefAfterScheme.substringAfter(hrefAuthority, missingDelimiterValue = "")
            return "$davScheme://$directoryAuthority${path.ifEmpty { "/" }}".trimEnd('/')
        }

        // RFC 4918 §5.3 allows servers to answer with relative refs:
        //  - "/music/song.mp3" → authority-absolute → graft onto scheme+authority
        //  - "song.mp3"        → relative to the CURRENT directory (M7), not root.
        val currentPath = "/" + afterScheme.substringAfter('/', missingDelimiterValue = "")
        val directoryPath = if (currentPath.endsWith("/")) currentPath else "$currentPath/"
        val resolvedPath = if (href.startsWith("/")) href else directoryPath + href

        // Collapse any "./" or "../" the server emitted.
        val segments = mutableListOf<String>()
        resolvedPath.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments += segment
            }
        }
        return "$davScheme://$directoryAuthority/" + segments.joinToString("/")
    }

    override fun openStream(server: NetworkServer, url: String, positionMs: Long): InputStream {
        // Byte-offset heuristic consistent with SMB/FTP (~128 kbps audio); DAV
        // supports true ranges, but ms→bytes without duration metadata stays an
        // approximation. ExoPlayer corrects via its own re-seeks.
        val rangeStart = positionMs * APPROX_BYTES_PER_MS

        val builder = request(server, url)
        if (rangeStart > 0) builder.header("Range", "bytes=$rangeStart-")

        val response = http.newCall(builder.build()).execute()
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw IllegalStateException("WebDAV GET failed: $code")
        }
        val body = checkNotNull(response.body) { "WebDAV GET returned an empty body" }
        return object : InputStream() {
            override fun read(): Int = body.byteStream().read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = body.byteStream().read(b, off, len)
            override fun close() {
                runCatching { body.close() }
                response.close()
            }
        }
    }

    override fun test(server: NetworkServer): Boolean = runCatching {
        list(server, NetworkUrls.root(server))
        true
    }.getOrElse { failure ->
        // Some servers reject Depth:1 on the configured base — try a Depth:0 probe.
        failure is IllegalStateException && probeDepthZero(server)
    }

    private fun probeDepthZero(server: NetworkServer): Boolean {
        val body = PROPFIND_BODY.toRequestBody("application/xml".toMediaType())
        val call = request(server, NetworkUrls.root(server))
            .header("Depth", "0")
            .method("PROPFIND", body)
            .build()
        http.newCall(call).execute().use { return it.code == 207 || it.isSuccessful }
    }

    private companion object {
        val PROPFIND_BODY =
            """<?xml version="1.0"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/></d:prop></d:propfind>"""
    }
}

/** NodeList → List helper (org.w3c.dom lists aren't Kotlin iterables). */
private fun nodeListToList(list: org.w3c.dom.NodeList): List<org.w3c.dom.Node> =
    (0 until list.length).map { list.item(it) }

// Conservative ms→bytes estimate for range-request starts (~16 Mbps video).
// ExoPlayer corrects via its own byte-precise re-seeks.
private const val APPROX_BYTES_PER_MS = 2048L

/**
 * Canonical host of [url] as parsed by OkHttp itself, or null when the
 * URL is unparseable (callers treat null as foreign — fail closed).
 * G-3a (security gate): this must not hand-roll authority splitting.
 * OkHttp's `HttpUrl` parser terminates the authority at `@`, `/`, `\`,
 * `?` and `#`, whereas a split on `/` plus last-`@` misreads shapes like
 * `https://attacker?@configured/…`, `https://attacker#@configured/…` and
 * `https://attacker\@configured/…` as the configured host while OkHttp
 * actually connects to `attacker`. Parsing with `HttpUrl` makes the gate
 * agree with the client that ultimately opens the socket by construction.
 * dav/davs URLs are mapped onto http/https first, as `HttpUrl` only
 * accepts those schemes; any other scheme fails parsing → null.
 * `internal` top-level (not a private method) so [WebDavHostParsingTest]
 * can pin the gate parser directly; OkHttp `HttpUrl` is pure JVM, so the
 * test needs no Android classes.
 */
internal fun httpHostOf(url: String): String? {
    val parseableUrl = when {
        url.startsWith("davs://", ignoreCase = true) ->
            "https://" + url.substringAfter("://")
        url.startsWith("dav://", ignoreCase = true) ->
            "http://" + url.substringAfter("://")
        else -> url
    }
    return runCatching { parseableUrl.toHttpUrlOrNull()?.host }
        .getOrNull().takeIf { !it.isNullOrEmpty() }
}

/** Canonical form of the configured server host, via the same `HttpUrl`
 * parser (lower-cased, punycoded, IPv6 brackets stripped), so the
 * comparison is canonical-vs-canonical. Falls back to the
 * bracket-stripped raw value when the stored host is not parseable
 * inside a synthetic URL (e.g. an unbracketed IPv6 literal). */
internal fun canonicalConfiguredHost(configuredHost: String): String {
    val raw = configuredHost.trim()
    return httpHostOf("http://$raw/") ?: raw.removePrefix("[").removeSuffix("]")
}
