# Add project specific ProGuard rules here.

# Media3 / ExoPlayer
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Room
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-dontwarn androidx.room.paging.**

# Hilt
-keep class dagger.hilt.** { *; }
-keep class javax.inject.** { *; }
-keep class * extends dagger.hilt.android.internal.managers.ViewComponentManager

# Kotlin coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler

# Keep data/domain models (Room entities + anything (de)serialized)
-keep class com.exapps.velox.core.domain.model.** { *; }
-keep class com.exapps.velox.core.data.local.entity.** { *; }

# Plugin SPI (audit finding 7 / DevOps F2): MediaSourceProvider, MediaStream,
# MediaEntry and LocalizedPluginName are loaded across a PathClassLoader
# boundary by same-signer plugin APKs compiled against these exact type
# descriptors. They must keep their names and members unobfuscated —
# external plugins' public no-arg constructors and interface methods
# resolve against them at runtime. Do NOT add `allowobfuscation` here.
-keep class com.exapps.velox.core.domain.plugin.** { *; }
