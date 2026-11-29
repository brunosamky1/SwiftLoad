package com.swiftload.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlocklistTest {

    @Test fun blocksMainYoutubeHosts() {
        assertTrue(Blocklist.isBlocked("https://www.youtube.com/watch?v=T2Lbii-Mu-4"))
        assertTrue(Blocklist.isBlocked("https://youtube.com/"))
        assertTrue(Blocklist.isBlocked("https://m.youtube.com/"))
        assertTrue(Blocklist.isBlocked("https://music.youtube.com/watch?v=abc"))
        assertTrue(Blocklist.isBlocked("https://www.youtube.com/shorts/abcdefghijk"))
    }

    @Test fun blocksShortLinksAndUrlsWithoutScheme() {
        assertTrue(Blocklist.isBlocked("https://youtu.be/xyz"))
        assertTrue(Blocklist.isBlocked("youtu.be/xyz"))
        assertTrue(Blocklist.isBlocked("m.youtube.com/watch?v=1"))
        assertTrue(Blocklist.isBlocked("//www.youtube.com/embed/abc"))
    }

    @Test fun blocksNoCookieAndVideoCdns() {
        assertTrue(Blocklist.isBlocked("https://www.youtube-nocookie.com/embed/abc"))
        assertTrue(Blocklist.isBlocked("https://youtube-nocookie.com/embed/abc"))
        assertTrue(Blocklist.isBlocked("https://rr3---sn-abc.googlevideo.com/videoplayback?expire=1"))
        assertTrue(Blocklist.isBlocked("https://googlevideo.com/x"))
        assertTrue(Blocklist.isBlocked("https://i.ytimg.com/vi/abc/hqdefault.jpg"))
        assertTrue(Blocklist.isBlocked("https://ytimg.com/"))
        assertTrue(Blocklist.isBlocked("https://youtubei.googleapis.com/youtubei/v1/player"))
        assertTrue(Blocklist.isBlocked("https://youtube.googleapis.com/v/abc"))
    }

    @Test fun uppercasePortsUserInfoAndTrailingDots() {
        assertTrue(Blocklist.isBlocked("HTTPS://WWW.YOUTUBE.COM/WATCH?V=ABC"))
        assertTrue(Blocklist.isBlocked("https://M.YouTube.Com/"))
        assertTrue(Blocklist.isBlocked("https://www.youtube.com:443/watch?v=1"))
        assertTrue(Blocklist.isBlocked("https://user:pw@youtube.com/"))
        assertTrue(Blocklist.isBlocked("https://www.youtube.com./"))
        assertTrue(Blocklist.isBlocked("YOUTU.BE"))
        assertTrue(Blocklist.isBlocked("  https://youtu.be/xyz  "))
    }

    @Test fun barehosts() {
        assertTrue(Blocklist.isBlocked("youtube.com"))
        assertTrue(Blocklist.isBlocked("rr1---sn-4g5e6nsz.googlevideo.com"))
        assertFalse(Blocklist.isBlocked("vimeo.com"))
    }

    @Test fun doesNotBlockOtherSites() {
        assertFalse(Blocklist.isBlocked("https://www.tiktok.com/@a/video/1"))
        assertFalse(Blocklist.isBlocked("https://vimeo.com/123"))
        assertFalse(Blocklist.isBlocked("https://www.google.com/search?q=youtube.com"))
        assertFalse(Blocklist.isBlocked("https://example.com/watch?u=https://youtube.com/x"))
        assertFalse(Blocklist.isBlocked("https://notyoutube.com/"))
        assertFalse(Blocklist.isBlocked("https://myyoutu.be/"))
        assertFalse(Blocklist.isBlocked("https://youtube.com.example.org/"))
        assertFalse(Blocklist.isBlocked("https://fakegooglevideo.com/"))
        assertFalse(Blocklist.isBlocked("https://googleapis.com/"))
        assertFalse(Blocklist.isBlocked("https://www.googleapis.com/drive/v3"))
    }

    @Test fun emptyAndNull() {
        assertFalse(Blocklist.isBlocked(null))
        assertFalse(Blocklist.isBlocked(""))
        assertFalse(Blocklist.isBlocked("   "))
    }

    @Test fun everyRequiredDomainIsBlocked() {
        val required = listOf(
            "youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be",
            "youtube-nocookie.com", "googlevideo.com", "rr5---sn-n4v7knll.googlevideo.com",
            "ytimg.com", "i.ytimg.com", "youtubei.googleapis.com", "youtube.googleapis.com",
        )
        required.forEach { assertTrue("$it must be blocked", Blocklist.isBlocked("https://$it/x")) }
    }

    @Test fun otherSupportedSitesStayAllowed() {
        listOf(
            "https://www.tiktok.com/@a/video/1", "https://www.facebook.com/watch?v=1", "https://www.instagram.com/reel/x/",
            "https://x.com/a/status/1", "https://www.threads.net/@a/post/x", "https://www.pinterest.com/pin/1/",
            "https://vimeo.com/1", "https://www.dailymotion.com/video/x1", "https://soundcloud.com/a/b",
            "https://likee.video/@a/video/1", "https://www.google.com/search?q=cats",
        ).forEach { assertFalse("$it must be allowed", Blocklist.isBlocked(it)) }
    }

    @Test fun messageText() {
        assertEquals("YouTube downloads are not supported.", Blocklist.MESSAGE)
    }

    @Test fun hostParsing() {
        assertEquals("m.youtube.com", Blocklist.hostOf("https://M.YOUTUBE.COM/watch?v=1#t=3"))
        assertEquals("youtu.be", Blocklist.hostOf("youtu.be/xyz"))
        assertEquals("example.com", Blocklist.hostOf("http://a:b@example.com:8080/p"))
    }
}
