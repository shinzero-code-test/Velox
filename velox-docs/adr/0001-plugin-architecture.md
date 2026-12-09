# ADR 0001 — Plugin architecture

**Status:** accepted (v1.9.0), amended v1.11.0 — see
“Amendment — v1.11.0 security gate note” below
**Date:** 2026-08-30
**Deciders:** Velox core team

## Context

The Phase 3 plan calls for a plugin architecture that lets
third-party APKs add new media sources (SMBv2, NFS, S3, podcast
feeds, IPTV M3Us) without modifying the host. The first surface
ships in v1.5.0 (the `MediaSourceProvider` SPI), the registry
adapter in v1.5.0, the first-party providers (HTTP, SMB, FTP,
WebDAV) in v1.8.0, and the APK-form discovery foundation in
v1.9.0 (this ADR).

## Decision

A third-party plugin APK is identified by the **same signing
key** as the host, declares a **signature-level permission**
on the host, and exposes its provider via a **Service** with the
`com.exapps.velox.MEDIA_SOURCE_PROVIDER` action. The host
discovers installed plugins at runtime via `PackageManager`
and instantiates them with a `PathClassLoader` rooted at the
plugin APK's source dir.

### Plugin APK manifest

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.example.myplugin">

    <uses-permission
        android:name="com.exapps.velox.permission.PLUGIN_HOST" />

    <application>
        <service
            android:name=".MyPluginProvider"
            android:exported="true">
            <intent-filter>
                <action android:name="com.exapps.velox.MEDIA_SOURCE_PROVIDER" />
            </intent-filter>
            <meta-data
                android:name="com.exapps.velox.MEDIA_SOURCE_PROVIDER"
                android:value="com.example.myplugin.MyPluginProvider" />
        </service>
    </application>
</manifest>
```

### Plugin Kotlin class

```kotlin
class MyPluginProvider @Inject constructor() : MediaSourceProvider {
    override val id = "myplugin"
    override val displayName = LocalizedPluginName("My Plugin")
    override val supportedProtocols = listOf("myproto")
    override suspend fun listDirectory(url: String) = ...
    override suspend fun openStream(url: String, offset: Long?) = ...
}
```

The class must be a concrete `MediaSourceProvider` with a
**public** no-arg constructor. The host loads it uninitialised
(`Class.forName(className, false, classLoader)`), verifies
assignability to `MediaSourceProvider` and the public no-arg
constructor, and only then instantiates it via that constructor
(`Constructor.newInstance()`). Non-provider classes named in
meta-data are never initialised or instantiated.

### Security model

- **Signature-level permission** (`protectionLevel="signature"`):
  only APKs signed with the host's key can hold the permission
  and therefore be discovered.
- **`checkSignatures`**: the host verifies the plugin APK's
  signing certificate against its own before loading. The walk
  accepts **`SIGNATURE_MATCH` only** — both packages signed with
  the same key. (`SIGNATURE_FIRST_SAME_SIGNER` was named in the
  original v1.9.0 text; it is not accepted by the implementation
  and that claim is superseded — see the v1.11.0 amendment.)
- **No plugin sandbox in v1.9.0**: plugins run in the host
  process. A future round can add a per-plugin process via
  `android:process` + a remote binder; that is out of scope here.

### Why this shape

- The signature permission is the simplest gate that prevents
  random third-party APKs from being loaded. Same-signature
  APKs are by definition the same developer's; loading them is
  a deliberate side-load, not an unverified extension.
- A `<service>` with an `<intent-filter>` is the standard
  Android way to advertise background capabilities. The host
  queries it via `queryIntentServices` and the metadata carries
  the class name to instantiate.
- `PathClassLoader` is the framework's native classloader for
  installed APKs, and it is the loader the host uses — rooted at
  the plugin APK's `sourceDir`, parented on the host classloader
  (parent-first, so plugin code cannot shadow host classes or the
  SPI itself). `DexClassLoader` is **not** used: it exists for
  loading dex from writable, non-installed locations and would
  widen the surface pointlessly. The plugin's dependencies
  resolve through the host's classloader (so the plugin can use
  any androidx lib the host already links to); the plugin's own
  classes resolve through the APK's dex files.

## Consequences

- Plugins are **first-party-grade trusted** by signing key.
  This is appropriate for a media player where the threat
  model is "developer mistakes", not "user downloads a malware
  APK with the right permission name". A future round can add
  a per-plugin permission grant flow.
- The first-party providers (HTTP, SMB, FTP, WebDAV) ship
  in the host APK and are bound through Hilt multibinding.
  They do **not** need to hold the plugin permission.
- A v1.9.0 build of Velox that has never had a third-party
  plugin installed shows the same four first-party providers in
  Settings → About → Plugins, with a small "third-party
  plugins" footer explaining the contract. The footer is the
  developer-facing documentation; end users never see it.
- Adding `android:exported="true"` to the plugin's service is
  required for `queryIntentServices` to return it on Android
  12+. The `permission` attribute on the service is **not** set
  — the host doesn't gate its own intent queries by the
  permission because it already filters by the same-signature
  check during `discover()`.

## Amendment — v1.11.0 security gate note

This note records the behaviour as implemented in v1.11.0, following
the security sign-off gate (`tmp/review/audit-v111-security-gate.md`,
conditions G-1 to G-5). It supersedes the two stale points in the
original text above (`SIGNATURE_FIRST_SAME_SIGNER`; the instantiation
prescription). The original decision — same-signing-key trust, no
sandbox — is unchanged.

- **Routing enabled, conditionally.** APK-discovered providers are
  now merged into scheme routing (first-party providers win on
  duplicate schemes and ids). The gate approved this for v1.11.0
  subject to its conditions (release-signed artefacts only; honest
  documentation; tracked follow-ups), because the residual trust
  boundary is possession of the host signing key.
- **Eager loading after pre-checks.** Discovery runs once, eagerly,
  when the plugin registry is first constructed (in practice at app
  start). For each candidate the host first requires
  `SIGNATURE_MATCH` and the `PLUGIN_HOST` permission, then loads the
  provider class via `PathClassLoader` **without initialising it**,
  verifies it is a concrete `MediaSourceProvider` with a public
  no-arg constructor, and only then instantiates it. Instances are
  cached for the life of the process.
- **Enable/disable controls routing, not loading.** The
  Settings → Plugins toggle (keyed by provider `id`) stops a
  provider being routed to and serving streams; it does **not**
  prevent its class initialisers and constructor from running at
  process start. There is currently no per-plugin consent gate
  before instantiation, and no package-prefix requirement on the
  meta-data class name.
- **Fully trusted code.** Plugins still run in the host process
  with the host's privileges and access to host data. Treat every
  same-signer plugin APK as first-party code: only install plugins
  signed with the Velox release key on release-signed builds, and
  never distribute debug-signed host/plugin pairings.
- **Future work.** Package-keyed consent-before-instantiation
  (enumerate candidates from package metadata, persist the enabled
  set by package name, instantiate only enabled providers) is
  tracked follow-up work and is **not** present in v1.11.0. Audit
  finding P-1 is therefore recorded as mitigated (arbitrary-class
  execution fixed), not closed.

## References

- Phase 3 plan §6.1 (`MediaSourceProvider` SPI)
- Phase 3 plan §6.2 (APK-form discovery contract)
- `core/domain/.../plugin/PluginDiscovery.kt` (the port)
- `core/data/.../plugin/PackageManagerPluginDiscovery.kt` (the impl)
- `app/src/main/AndroidManifest.xml` (the host's signature
  permission + `<queries>` element)
