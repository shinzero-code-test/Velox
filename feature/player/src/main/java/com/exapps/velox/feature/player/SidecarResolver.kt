package com.exapps.velox.feature.player

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.exapps.velox.core.domain.model.MediaItem
import java.io.File

/**
 * MediaStore-backed sidecar lookup (device defect D4).
 *
 * Lyrics (`.lrc`/`.txt`), chapter sidecars (`.chapters.txt`) and
 * subtitle siblings sit next to media files in shared storage, but
 * on scoped-storage Android versions direct `java.io.File` access
 * to those paths is denied with only `READ_MEDIA_AUDIO` granted —
 * `File.isFile` is simply false and sidecars silently never render.
 * The MediaStore Files collection indexes non-media files too, and
 * the app already holds media read permission, so siblings are
 * resolved by `(RELATIVE_PATH, DISPLAY_NAME)` — the same pair the
 * M3U import fallback in `:core:data` uses — and read through the
 * `ContentResolver`. A direct-`File` fallback remains for
 * pre-scoped-storage devices and locations the Files index does
 * not cover (e.g. non-primary volumes, where the relative-path
 * derivation below intentionally gives up and the fallback applies).
 *
 * All functions here perform provider/file IO and must be called
 * off the main thread (both loaders already hop to `Dispatchers.IO`).
 */
internal object SidecarResolver {

    /** Full text of the sibling named [displayName] next to [item], or null when absent/unreadable. */
    fun readText(context: Context, item: MediaItem, displayName: String): String? {
        findSiblingUri(context, item, displayName)?.let { uri ->
            runCatching {
                context.contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
            }.getOrNull()?.let { return it }
        }
        val folder = item.folderPath ?: return null
        val file = File(folder, displayName)
        return if (file.isFile) runCatching { file.readText() }.getOrNull() else null
    }

    /** Content URI of the sibling named [displayName] next to [item] in the MediaStore Files index, or null. */
    fun findSiblingUri(context: Context, item: MediaItem, displayName: String): Uri? {
        val relativePath = relativePathOf(context, item) ?: return null
        for (collection in filesCollections(context)) {
            val id = queryFileId(context, collection, displayName, relativePath) ?: continue
            return ContentUris.withAppendedId(collection, id)
        }
        return null
    }

    /** Files-table collections for every external volume (primary first on API 29+). */
    fun filesCollections(context: Context): List<Uri> {
        val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { MediaStore.getExternalVolumeNames(context) }.getOrNull().orEmpty()
        } else {
            emptyList()
        }
        return (if (volumes.isEmpty()) listOf("external") else volumes)
            .map { volume -> MediaStore.Files.getContentUri(volume) }
    }

    private fun queryFileId(context: Context, collection: Uri, displayName: String, relativePath: String): Long? {
        return runCatching {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(displayName, relativePath),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
        }.getOrNull()
    }

    /**
     * The item's directory as a MediaStore `RELATIVE_PATH` (relative to
     * the primary external-storage root, trailing slash included —
     * `"Music/VeloxTest/"`, or `""` for the root). Read from the item's
     * own MediaStore row when possible; otherwise derived from its
     * `_data`/folder path. Null when it lives outside primary external
     * storage, where the Files index cannot be addressed this way.
     */
    private fun relativePathOf(context: Context, item: MediaItem): String? {
        val uri = runCatching { Uri.parse(item.uri) }.getOrNull()
        if (uri != null && uri.scheme == "content") {
            val fromRow = queryRelativePathOrData(context, uri)
            if (fromRow != null) return fromRow
        }
        item.folderPath?.let { folder ->
            deriveRelativePath(folder)?.let { return it }
        }
        val path = uri?.path ?: return null
        return deriveRelativePath(File(path).parent ?: return null)
    }

    private fun queryRelativePathOrData(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DATA),
                null, null, null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val relColumn = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                if (relColumn >= 0) {
                    val relative = cursor.getString(relColumn)
                    if (!relative.isNullOrEmpty()) return normalizeRelativePath(relative)
                }
                val dataColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                if (dataColumn >= 0) {
                    val dataPath = cursor.getString(dataColumn)
                    if (!dataPath.isNullOrEmpty()) {
                        return deriveRelativePath(File(dataPath).parent ?: return null)
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun normalizeRelativePath(relativePath: String): String =
        if (relativePath.endsWith('/')) relativePath else "$relativePath/"

    /** Absolute directory under primary external storage → `RELATIVE_PATH` form; null outside it. */
    private fun deriveRelativePath(dirPath: String): String? {
        val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val dir = dirPath.trimEnd('/')
        if (dir.isEmpty()) return null
        return when {
            dir == root -> ""
            dir.startsWith("$root/") -> normalizeRelativePath(dir.removePrefix("$root/"))
            else -> null
        }
    }
}
