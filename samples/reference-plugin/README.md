# Velox Reference Plugin (sample)

This is a minimal APK-form plugin that demonstrates the `com.exapps.velox.MEDIA_SOURCE_PROVIDER`
contract (ADR 0001). It lives outside the host repo so the host does not depend on it at
compile-time; install the built APK alongside Velox on the same device (same signing key)
and Velox's `PackageManagerPluginDiscovery` will load it at runtime via `PathClassLoader`.

> **Security warning — treat this plugin as fully trusted code.**
> A plugin only loads in a Velox build signed with the **same key** as the
> plugin — for a release build of Velox, that means the **Velox release
> key** (`SIGNATURE_MATCH` plus the signature-level
> `com.exapps.velox.permission.PLUGIN_HOST` permission). The plugin runs
> **in the Velox host process with Velox's privileges**: it can access the
> host app's data (including stored network credentials), the network, and
> any host API. There is no sandbox and no per-plugin consent prompt —
> Velox instantiates the provider eagerly at startup (after its signature
> and type checks), and the Settings → Plugins enable toggle controls
> routing/serving, not load-time execution. Same-signer therefore means
> *first-party-grade trust*: only ever install plugin APKs you would trust
> as much as Velox itself, and never distribute debug-signed host/plugin
> pairings (see “Build” below).

## What it does
- Implements `MediaSourceProvider` with id `velox-ref-sample`
- Advertises `myproto://` URLs (replace with your own scheme)
- `listDirectory` returns a synthetic 2-entry listing
- `openStream` returns an empty `ByteArrayInputStream` (replace with real IO)

## Build
This sample is **not** included in Velox's `settings.gradle.kts` — build it standalone:

```bash
cd samples/reference-plugin
gradle assembleDebug
adb install app/build/outputs/apk/debug/reference-plugin-debug.apk
```

The host and plugin **must** be signed with the same keystore for the
`com.exapps.velox.permission.PLUGIN_HOST` signature permission to grant.
The `assembleDebug` commands above therefore only pair with a
**debug-signed** Velox build, for local experimentation on your own
device: that APK will not load in a release-signed Velox, and a
debug-signed host must never be distributed as a release build — under
it, anyone holding the debug keystore could sign a “plugin” that Velox
would load into its own process. For a real device, sign the plugin
with the Velox release keystore and install it alongside the
release-signed Velox.

## Manifest contract (see also velox-docs/adr/0001-plugin-architecture.md)
```xml
<manifest package="com.example.veloxrefplugin">
    <uses-permission android:name="com.exapps.velox.permission.PLUGIN_HOST"/>
    <application>
        <service android:name=".ExamplePluginProvider" android:exported="true">
            <intent-filter>
                <action android:name="com.exapps.velox.MEDIA_SOURCE_PROVIDER"/>
            </intent-filter>
            <meta-data
                android:name="com.exapps.velox.MEDIA_SOURCE_PROVIDER"
                android:value="com.example.veloxrefplugin.ExamplePluginProvider"/>
        </service>
    </application>
</manifest>
```
The class must have a public no-arg constructor and implement `MediaSourceProvider`.

## Process isolation (future)
v1.9.x loads plugins in the host process (`PathClassLoader`), and v1.11.0
still does — same-signer plugin code is fully trusted host code (see the
security warning at the top). True isolation via
`android:process=":plugin_myproto"` + Binder is tracked as a future round; this
sample declares no `android:process` and runs in the host process by design.
