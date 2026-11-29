package com.swiftload.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class VaultTypeTest {
    @Test fun typeByMime() {
        assertEquals(VaultType.PHOTOS, VaultType.of("image/jpeg"))
        assertEquals(VaultType.PHOTOS, VaultType.of("image/heic"))
        assertEquals(VaultType.VIDEOS, VaultType.of("video/mp4"))
        assertEquals(VaultType.AUDIO, VaultType.of("audio/mpeg"))
        assertEquals(VaultType.DOCUMENTS, VaultType.of("application/pdf"))
        assertEquals(VaultType.DOCUMENTS, VaultType.of("text/plain"))
        assertEquals(VaultType.DOCUMENTS, VaultType.of("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        assertEquals(VaultType.DOCUMENTS, VaultType.of("application/msword"))
        assertEquals(VaultType.DOCUMENTS, VaultType.of("application/vnd.oasis.opendocument.text"))
        assertEquals(VaultType.OTHER, VaultType.of("application/zip"))
        assertEquals(VaultType.OTHER, VaultType.of("application/vnd.android.package-archive"))
    }

    @Test fun itemJsonKeepsAlbumAndOrigin() {
        val item = VaultItem("id1", "a.jpg", "image/jpeg", Category.IMAGE, 10, 5, album = "alb", origin = "DCIM/Camera")
        val back = VaultItem.fromJson(item.toJson())
        assertEquals(item, back)
        assertEquals(VaultType.PHOTOS, back.type)
    }

    @Test fun oldFolderFieldIsRead() {
        // v3.0.0 wrote the folder name in "folder"; it is read into "album" and turned into an album on load
        val o = JSONObject("""{"id":"x","name":"v.mp4","mime":"video/mp4","category":"VIDEO","folder":"Family"}""")
        assertEquals("Family", VaultItem.fromJson(o).album)
    }

    @Test fun albumJson() {
        val a = VaultAlbum("a1", "Trip", 123, cover = "id1")
        assertEquals(a, VaultAlbum.fromJson(a.toJson()))
        assertEquals(null, VaultAlbum.fromJson(VaultAlbum("a2", "X", 1).toJson()).cover)
    }
}
