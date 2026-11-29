package com.swiftload.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** AdMob IDs live in AdsManager.kt; the App ID must match the manifest. No other ad SDK may be left. */
class AdsConfigTest {
    private val src = File("src/main")

    @Test fun manifestAppIdMatchesAdsManager() {
        val manifest = File(src, "AndroidManifest.xml").readText()
        val id = Regex("""com\.google\.android\.gms\.ads\.APPLICATION_ID"\s+android:value="([^"]+)"""").find(manifest)?.groupValues?.get(1)
        assertEquals(AdsManager.APP_ID, id)
    }

    @Test fun noStartIoLeft() {
        val all = src.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "xml") } +
            sequenceOf(File("build.gradle.kts"))
        all.forEach { f -> assertFalse("Start.io found in $f", f.readText().contains("startapp", ignoreCase = true)) }
    }

    @Test fun nativeSlots() {
        val slots = (0 until 30).filter { Ads.isNativeSlotAfter(it) }.map { it + 1 }
        assertEquals(listOf(2, 8, 14, 20, 26), slots)
        assertTrue(AdsManager.BANNER_ID.startsWith("ca-app-pub-"))
    }
}
