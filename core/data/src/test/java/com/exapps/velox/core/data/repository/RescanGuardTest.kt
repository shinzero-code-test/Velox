package com.exapps.velox.core.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D2 (v1.11.1): contract tests for the rescan abort guard.
 *
 * The regression being pinned: revoking READ_MEDIA_AUDIO (while VIDEO
 * stayed granted) made the audio MediaStore query return an empty cursor,
 * the combined scan stayed non-empty via video, and the snapshot-derived
 * stale set deleted every audio row — favourites and play history with
 * them. Gate 1 (permission) must therefore veto regardless of what the
 * scan would have returned, before any scanning or database work happens.
 */
class RescanGuardTest {

    // --- requiredMediaPermissionForSdk ------------------------------------

    @Test
    fun `API 33 and above require READ_MEDIA_AUDIO`() {
        assertEquals(
            "android.permission.READ_MEDIA_AUDIO",
            requiredMediaPermissionForSdk(33),
        )
        assertEquals(
            "android.permission.READ_MEDIA_AUDIO",
            requiredMediaPermissionForSdk(36),
        )
    }

    @Test
    fun `pre-API 33 requires READ_EXTERNAL_STORAGE`() {
        assertEquals(
            "android.permission.READ_EXTERNAL_STORAGE",
            requiredMediaPermissionForSdk(32),
        )
        assertEquals(
            "android.permission.READ_EXTERNAL_STORAGE",
            requiredMediaPermissionForSdk(26),
        )
    }

    // --- shouldAbortRescan: permission gate --------------------------------

    @Test
    fun `missing permission aborts even when the scan has rows`() {
        // The device-test shape: audio denied, video granted and scanned.
        // The combined non-empty result must not authorise any deletion.
        assertTrue(
            shouldAbortRescan(
                hasRequiredMediaPermission = false,
                scannedAudioCount = 0,
                scannedVideoCount = 12,
                hasScannedBefore = true,
                existingMediaCount = 400,
            ),
        )
    }

    @Test
    fun `missing permission aborts on a fresh install too`() {
        assertTrue(
            shouldAbortRescan(
                hasRequiredMediaPermission = false,
                scannedAudioCount = 0,
                scannedVideoCount = 0,
                hasScannedBefore = false,
                existingMediaCount = 0,
            ),
        )
    }

    // --- shouldAbortRescan: suspect-empty defence in depth -----------------

    @Test
    fun `both lists empty against a scanned non-empty library aborts`() {
        assertTrue(
            shouldAbortRescan(
                hasRequiredMediaPermission = true,
                scannedAudioCount = 0,
                scannedVideoCount = 0,
                hasScannedBefore = true,
                existingMediaCount = 400,
            ),
        )
    }

    @Test
    fun `both lists empty on a fresh install proceeds`() {
        // Genuine empty library: nothing scanned before, nothing stored.
        // The first successful scan must still be recorded.
        assertFalse(
            shouldAbortRescan(
                hasRequiredMediaPermission = true,
                scannedAudioCount = 0,
                scannedVideoCount = 0,
                hasScannedBefore = false,
                existingMediaCount = 0,
            ),
        )
    }

    @Test
    fun `both lists empty with nothing stored proceeds`() {
        // Has scanned before but the table is already empty: there are no
        // rows to protect, so the abort would only block bookkeeping.
        assertFalse(
            shouldAbortRescan(
                hasRequiredMediaPermission = true,
                scannedAudioCount = 0,
                scannedVideoCount = 0,
                hasScannedBefore = true,
                existingMediaCount = 0,
            ),
        )
    }

    // --- shouldAbortRescan: runs that must proceed --------------------------

    @Test
    fun `granted scan with audio rows proceeds`() {
        assertFalse(
            shouldAbortRescan(
                hasRequiredMediaPermission = true,
                scannedAudioCount = 300,
                scannedVideoCount = 12,
                hasScannedBefore = true,
                existingMediaCount = 400,
            ),
        )
    }

    @Test
    fun `granted video-only scan proceeds`() {
        // A device with no music at all: audio zero is genuine here, and
        // the permission gate (audio granted) has already passed. Only a
        // *both-empty* result against a stored library is suspect.
        assertFalse(
            shouldAbortRescan(
                hasRequiredMediaPermission = true,
                scannedAudioCount = 0,
                scannedVideoCount = 12,
                hasScannedBefore = true,
                existingMediaCount = 12,
            ),
        )
    }

    @Test
    fun `granted scan before the first completed scan proceeds`() {
        // hasScannedBefore=false (e.g. rows restored from backup before
        // the first scan): the suspect-empty veto must not fire. The
        // repository's empty-result deletion skips provide the backstop.
        assertFalse(
            shouldAbortRescan(
                hasRequiredMediaPermission = true,
                scannedAudioCount = 0,
                scannedVideoCount = 0,
                hasScannedBefore = false,
                existingMediaCount = 400,
            ),
        )
    }
}
