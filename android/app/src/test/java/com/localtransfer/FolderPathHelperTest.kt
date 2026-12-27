package com.localtransfer

import com.localtransfer.storage.FolderPathHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FolderPathHelperTest {

    @Test
    fun testResolveContainingDirPathForFileAndDirectory() {
        assertEquals(
            "/storage/emulated/0/Download/LocalTransfer",
            FolderPathHelper.resolveContainingDirPath(
                "/storage/emulated/0/Download/LocalTransfer/photo.jpg",
                isKnownDirectory = false
            )
        )
        assertEquals(
            "/storage/emulated/0/Download/LocalTransfer/album",
            FolderPathHelper.resolveContainingDirPath(
                "/storage/emulated/0/Download/LocalTransfer/album/pic.png",
                isKnownDirectory = false
            )
        )
        assertEquals(
            "/storage/emulated/0/Download/LocalTransfer",
            FolderPathHelper.resolveContainingDirPath(
                "/storage/emulated/0/Download/LocalTransfer/",
                isKnownDirectory = true
            )
        )
    }

    @Test
    fun testToExternalStorageRelativeDir() {
        assertEquals(
            "Download/LocalTransfer",
            FolderPathHelper.toExternalStorageRelativeDir("/storage/emulated/0/Download/LocalTransfer")
        )
        assertEquals(
            "Download/LocalTransfer/sub",
            FolderPathHelper.toExternalStorageRelativeDir("/storage/emulated/0/Download/LocalTransfer/sub/")
        )
        assertEquals(
            "",
            FolderPathHelper.toExternalStorageRelativeDir("/storage/emulated/0")
        )
        assertNull(
            FolderPathHelper.toExternalStorageRelativeDir("/data/user/0/com.localtransfer.app/cache")
        )
    }

    @Test
    fun testExtractPrimaryPathFromDocumentId() {
        assertEquals(
            "/storage/emulated/0/DCIM/Camera/IMG_2026.jpg",
            FolderPathHelper.extractPrimaryPathFromDocumentId("primary:DCIM/Camera/IMG_2026.jpg")
        )
        assertEquals(
            "/storage/emulated/0",
            FolderPathHelper.extractPrimaryPathFromDocumentId("primary:")
        )
        assertNull(
            FolderPathHelper.extractPrimaryPathFromDocumentId("1234-5678:Movies/test.mp4")
        )
    }
}
