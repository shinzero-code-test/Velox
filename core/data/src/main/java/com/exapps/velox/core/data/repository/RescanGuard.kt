package com.exapps.velox.core.data.repository

/**
 * D2 (device-test v1.11.0, fixed in v1.11.1): pure guard decisions for
 * [MediaLibraryRepositoryImpl.rescanLibrary].
 *
 * The v1.11.0 rescan treated a permission-denied MediaStore query as a
 * genuine empty/per-type result: the scanner only throws on a null cursor,
 * and a revoked permission yields an *empty* cursor, not null. The stale-set
 * deletion then ran against the snapshot of every existing row, so a scan
 * with the audio permission revoked (video still granted, hence a non-empty
 * combined result) deleted every audio row — favourites, play counts and
 * tag-editor overrides included — and the restore pass had nothing left to
 * restore onto.
 *
 * Both functions are pure (ints/booleans in, plain values out — no Android
 * framework calls) so the guard contract is unit-testable on the JVM.
 */

/**
 * The single media permission a rescan requires before it may scan or touch
 * the database.
 *
 * API 33+ (Android 13): [android.Manifest.permission.READ_MEDIA_AUDIO].
 * Audio is the library's primary type (Tracks/Albums/Artists and the
 * favourites/history surfaces all derive from it); a VIDEO-only grant must
 * not authorise a scan whose audio result is permission-filtered to empty.
 * (The literals equal the `Manifest.permission` constants; literals keep
 * this helper loadable in plain JVM unit tests against the android stub.)
 *
 * Pre-33: [android.Manifest.permission.READ_EXTERNAL_STORAGE], the legacy
 * all-media grant. (`READ_EXTERNAL_STORAGE` is a no-op denial on API 33+,
 * which is why the SDK switch must happen here rather than probing both.)
 */
internal fun requiredMediaPermissionForSdk(sdkInt: Int): String =
    if (sdkInt >= 33) {
        "android.permission.READ_MEDIA_AUDIO"
    } else {
        "android.permission.READ_EXTERNAL_STORAGE"
    }

/**
 * Whether a rescan must abort without any database mutation.
 *
 * Two independent abort conditions, either of which vetoes the run:
 *
 * 1. **Permission** — [hasRequiredMediaPermission] is false. Checked by the
 *    caller *before* scanning, so a denied permission never reaches
 *    MediaStore or Room at all.
 * 2. **Suspect-empty (defence in depth)** — both scanner type-lists came
 *    back empty, a scan has completed before ([hasScannedBefore]), and rows
 *    already exist ([existingMediaCount] > 0). A genuinely emptied library
 *    cannot be distinguished from a filtered/failed scan at this layer, so
 *    the safe action is to keep the existing rows. A fresh install
 *    ([hasScannedBefore] false) or an already-empty table
 *    ([existingMediaCount] == 0) has nothing to protect and proceeds — the
 *    caller's empty-result deletion skips still apply there.
 *
 * A per-type zero on only one side (e.g. audio present, video empty on a
 * device that simply has no videos) is *not* an abort at this layer: the
 * audio-permission gate (condition 1) is what stops the revoked-audio case
 * from ever reaching the scan, and the scanner's per-type throw on a null
 * cursor covers provider failures.
 */
internal fun shouldAbortRescan(
    hasRequiredMediaPermission: Boolean,
    scannedAudioCount: Int,
    scannedVideoCount: Int,
    hasScannedBefore: Boolean,
    existingMediaCount: Int,
): Boolean =
    !hasRequiredMediaPermission ||
        (
            scannedAudioCount == 0 &&
                scannedVideoCount == 0 &&
                hasScannedBefore &&
                existingMediaCount > 0
            )
