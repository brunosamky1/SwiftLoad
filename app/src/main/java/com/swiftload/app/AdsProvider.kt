package com.swiftload.app

import android.app.Activity
import android.app.Application
import android.view.ViewGroup
import kotlinx.coroutines.flow.StateFlow

/**
 * Everything about ads goes through this interface, so the ad network can be changed in one place
 * ([Ads] delegates to [AdsManager], Google AdMob).
 *
 * Rules: if an ad fails, nothing breaks and no empty space is left (containers stay hidden).
 * Private vault: an adaptive banner ONLY on the PIN / lock screen and one interstitial before the vault opens;
 * never on a screen that shows the user's private media (grid, viewer, player).
 */
interface AdsProvider {
    fun init(app: Application)

    /** UMP consent (EU/UK…), then the SDK starts. Call from the main screen. */
    fun gatherConsent(activity: Activity)

    /** True when Settings → "Ad privacy" should be shown (UMP says a privacy options form is required). */
    fun privacyOptionsRequired(): Boolean
    fun showPrivacyOptions(activity: Activity, onDone: (String?) -> Unit)

    /** Banner at the bottom of the Home and Play tabs; [container] stays hidden until an ad is loaded. */
    fun bindBanner(container: ViewGroup, activity: Activity)

    /** Native ad row in a list ([slot] = 0, 1, 2 … for the ad rows of that list), labelled "Ad". */
    fun bindNative(container: ViewGroup, slot: Int)

    /** Changes when native ads arrive or ads get switched off: lists re-bind their ad rows. */
    val adsChanged: StateFlow<Int>

    /** Interstitial after a finished download (max 1 per 3 min, never on the first launch, never during playback). */
    fun onDownloadCompleted()

    /**
     * Private vault: one interstitial after the PIN check and before the vault opens (max once per 5 min).
     * [onDone] opens the vault; it runs whether or not an ad was shown.
     */
    fun showBeforeVault(activity: Activity, onDone: () -> Unit)

    /** Rewarded video: "No ads for 1 hour". */
    fun showRewarded(activity: Activity, onReward: () -> Unit, onUnavailable: () -> Unit)

    /** False during the no-ads hour. */
    fun adsAllowed(): Boolean
}

/** The app's ads (AdMob). */
object Ads : AdsProvider by AdsManager {
    /** Native ad rows: after list item 2, then after every 6 more items (8, 14, 20 …). */
    fun isNativeSlotAfter(index: Int): Boolean {
        val n = index + 1
        return n == 2 || (n > 2 && (n - 2) % 6 == 0)
    }
}
