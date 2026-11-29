package com.swiftload.app

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdLoader
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.appopen.AppOpenAd
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.nativead.NativeAd
import com.google.android.gms.ads.nativead.NativeAdOptions
import com.google.android.gms.ads.nativead.NativeAdView
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Google AdMob + UMP consent.
 *
 * ALL AD IDs ARE HERE. These are Google's official TEST IDs — replace them with your own before publishing.
 * The App ID must also be in AndroidManifest.xml (com.google.android.gms.ads.APPLICATION_ID);
 * the unit test AdsConfigTest checks that both are the same.
 */
object AdsManager : AdsProvider {
    const val APP_ID = "ca-app-pub-3940256099942544~3347511713"
    const val BANNER_ID = "ca-app-pub-3940256099942544/9214589741"       // adaptive banner
    const val NATIVE_ID = "ca-app-pub-3940256099942544/2247696110"       // native advanced
    const val INTERSTITIAL_ID = "ca-app-pub-3940256099942544/1033173712"
    const val APP_OPEN_ID = "ca-app-pub-3940256099942544/9257395921"
    const val REWARDED_ID = "ca-app-pub-3940256099942544/5224354917"

    private const val INTERSTITIAL_GAP_MS = 3 * 60_000L
    private const val APP_OPEN_AFTER_BACKGROUND_MS = 4 * 60 * 60_000L
    private const val NO_ADS_MS = 60 * 60_000L
    private const val NATIVE_COUNT = 3

    private lateinit var app: Application
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var consent: ConsentInformation? = null
    private val started = AtomicBoolean(false)
    @Volatile private var ready = false
    private var resumed: WeakReference<Activity>? = null
    private var showingFullScreen = false

    private var interstitial: InterstitialAd? = null
    private var interstitialLoading = false
    private var lastInterstitial = 0L

    private var appOpen: AppOpenAd? = null
    private var appOpenLoading = false
    private var backgroundSince = 0L

    private val natives = mutableListOf<NativeAd>()
    private var nativeLoading = false
    private val _adsChanged = MutableStateFlow(0)
    override val adsChanged: StateFlow<Int> = _adsChanged

    private val banners = mutableListOf<WeakReference<AdView>>()

    private fun prefs(c: Context) = c.getSharedPreferences("ads", Context.MODE_PRIVATE)
    private fun noAdsUntil() = prefs(app).getLong("noAdsUntil", 0)
    private fun launchCount() = prefs(app).getInt("launchCount", 0)

    override fun adsAllowed() = ::app.isInitialized && System.currentTimeMillis() >= noAdsUntil()

    override fun init(app: Application) {
        this.app = app
        prefs(app).edit().putInt("launchCount", launchCount() + 1).apply()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: Activity) { resumed = WeakReference(a) }
            override fun onActivityPaused(a: Activity) { if (resumed?.get() === a) resumed = null }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) { backgroundSince = SystemClock.elapsedRealtime() }
            override fun onStart(owner: LifecycleOwner) {
                val away = if (backgroundSince == 0L) 0 else SystemClock.elapsedRealtime() - backgroundSince
                backgroundSince = 0
                if (away >= APP_OPEN_AFTER_BACKGROUND_MS) main.postDelayed({ showAppOpen() }, 600)
                else if (ready) preloadAppOpen()
            }
        })
    }

    // ---------------------------------------------------------------- consent + start

    override fun gatherConsent(activity: Activity) {
        val info = UserMessagingPlatform.getConsentInformation(activity)
        consent = info
        runCatching {
            info.requestConsentInfoUpdate(activity, ConsentRequestParameters.Builder().build(), {
                UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) { startSdkIfAllowed() }
            }, { startSdkIfAllowed() })
        }
        // Consent from an earlier start is enough to begin right away
        startSdkIfAllowed()
    }

    private fun startSdkIfAllowed() {
        val info = consent ?: return
        if (!info.canRequestAds() || !started.compareAndSet(false, true)) return
        runCatching {
            MobileAds.initialize(app) {
                main.post {
                    ready = true
                    preloadInterstitial()
                    preloadAppOpen()
                    loadNatives()
                    _adsChanged.value++ // banners waiting for the SDK bind again
                }
            }
        }.onFailure { started.set(false) }
    }

    override fun privacyOptionsRequired() =
        consent?.privacyOptionsRequirementStatus == ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED

    override fun showPrivacyOptions(activity: Activity, onDone: (String?) -> Unit) {
        runCatching {
            UserMessagingPlatform.showPrivacyOptionsForm(activity) { err -> onDone(err?.message) }
        }.onFailure { onDone(it.message) }
    }

    private fun request() = AdRequest.Builder().build()

    /** No full-screen ads over the Private vault, the players, the browser or the Share pop-up. */
    private fun mainScreenOutsideVault(): MainActivity? {
        val a = resumed?.get() as? MainActivity ?: return null
        return if (a.isPrivateTabShown()) null else a
    }

    private fun isPlaying() = PlaybackService.isPlaying || VaultPlayback.isPlaying

    // ---------------------------------------------------------------- banner

    override fun bindBanner(container: ViewGroup, activity: Activity) {
        container.removeAllViews()
        container.visibility = View.GONE
        if (!adsAllowed() || !ready) return
        runCatching {
            val dm = activity.resources.displayMetrics
            val width = ((container.width.takeIf { it > 0 } ?: dm.widthPixels) / dm.density).toInt()
            val view = AdView(activity).apply {
                adUnitId = BANNER_ID
                setAdSize(AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, width))
                adListener = object : AdListener() {
                    override fun onAdLoaded() { container.visibility = if (adsAllowed()) View.VISIBLE else View.GONE }
                    override fun onAdFailedToLoad(e: LoadAdError) { container.visibility = View.GONE }
                }
            }
            container.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            view.loadAd(request())
            banners.removeAll { it.get() == null }
            banners += WeakReference(view)
        }.onFailure { container.removeAllViews(); container.visibility = View.GONE }
    }

    // ---------------------------------------------------------------- native

    private fun loadNatives() {
        if (!ready || nativeLoading || natives.size >= NATIVE_COUNT || !adsAllowed()) return
        nativeLoading = true
        runCatching {
            val loader = AdLoader.Builder(app, NATIVE_ID)
                .forNativeAd { ad ->
                    natives += ad
                    if (natives.size > NATIVE_COUNT) natives.removeAt(0).destroy()
                    _adsChanged.value++
                }
                .withAdListener(object : AdListener() {
                    override fun onAdFailedToLoad(e: LoadAdError) { nativeLoading = false }
                    override fun onAdLoaded() { nativeLoading = false }
                })
                .withNativeAdOptions(NativeAdOptions.Builder().build())
                .build()
            loader.loadAds(request(), NATIVE_COUNT)
        }.onFailure { nativeLoading = false }
    }

    override fun bindNative(container: ViewGroup, slot: Int) {
        container.removeAllViews()
        container.visibility = View.GONE
        if (!adsAllowed()) return
        val ad = natives.takeIf { it.isNotEmpty() }?.let { it[slot % it.size] }
        if (ad == null) { loadNatives(); return }
        runCatching {
            val v = LayoutInflater.from(container.context).inflate(R.layout.item_native_ad, container, false) as NativeAdView
            val headline = v.findViewById<TextView>(R.id.adHeadline)
            val body = v.findViewById<TextView>(R.id.adBody)
            val icon = v.findViewById<ImageView>(R.id.adIcon)
            val cta = v.findViewById<Button>(R.id.adCta)
            headline.text = ad.headline
            body.text = ad.body.orEmpty()
            body.visibility = if (ad.body.isNullOrBlank()) View.GONE else View.VISIBLE
            ad.icon?.drawable?.let { icon.setImageDrawable(it); icon.visibility = View.VISIBLE } ?: run { icon.visibility = View.GONE }
            cta.text = ad.callToAction ?: "Open"
            cta.visibility = if (ad.callToAction.isNullOrBlank()) View.GONE else View.VISIBLE
            v.headlineView = headline
            v.bodyView = body
            v.iconView = icon
            v.callToActionView = cta
            v.setNativeAd(ad)
            container.addView(v)
            container.visibility = View.VISIBLE
        }.onFailure { container.removeAllViews(); container.visibility = View.GONE }
    }

    // ---------------------------------------------------------------- interstitial

    private fun preloadInterstitial() {
        if (!ready || interstitialLoading || interstitial != null || !adsAllowed()) return
        interstitialLoading = true
        InterstitialAd.load(app, INTERSTITIAL_ID, request(), object : InterstitialAdLoadCallback() {
            override fun onAdLoaded(ad: InterstitialAd) { interstitialLoading = false; interstitial = ad }
            override fun onAdFailedToLoad(e: LoadAdError) { interstitialLoading = false }
        })
    }

    override fun onDownloadCompleted() {
        main.post {
            if (!::app.isInitialized || !ready || showingFullScreen) return@post
            val now = SystemClock.elapsedRealtime()
            val screen = mainScreenOutsideVault()
            when {
                !adsAllowed() -> return@post
                launchCount() <= 1 -> return@post                                     // never on the first launch
                lastInterstitial != 0L && now - lastInterstitial < INTERSTITIAL_GAP_MS -> return@post
                screen == null -> return@post                                          // only on Home / Play / Settings
                isPlaying() -> return@post                                             // never during playback
            }
            val ad = interstitial ?: run { preloadInterstitial(); return@post }
            interstitial = null
            lastInterstitial = now
            showingFullScreen = true
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdDismissedFullScreenContent() { showingFullScreen = false; preloadInterstitial() }
                override fun onAdFailedToShowFullScreenContent(e: com.google.android.gms.ads.AdError) { showingFullScreen = false; preloadInterstitial() }
            }
            runCatching { ad.show(screen!!) }.onFailure { showingFullScreen = false }
        }
    }

    // ---------------------------------------------------------------- one interstitial before the vault opens

    private const val VAULT_GAP_MS = 5 * 60_000L
    private var lastVaultInterstitial = 0L

    /**
     * Shown right after the PIN / fingerprint check, BEFORE any private file is on screen (max once per 5 min).
     * [onDone] always runs (ad closed, not ready, not allowed) and is what opens the vault.
     */
    override fun showBeforeVault(activity: Activity, onDone: () -> Unit) {
        val now = SystemClock.elapsedRealtime()
        val ad = interstitial
        val allowed = ready && adsAllowed() && !showingFullScreen && !isPlaying() &&
            (lastVaultInterstitial == 0L || now - lastVaultInterstitial >= VAULT_GAP_MS)
        if (!allowed || ad == null) { if (allowed) preloadInterstitial(); onDone(); return }
        interstitial = null
        lastVaultInterstitial = now
        showingFullScreen = true
        VaultLock.setBusy("vault-ad", true)
        val finish = {
            showingFullScreen = false
            VaultLock.setBusy("vault-ad", false)
            preloadInterstitial()
            onDone()
        }
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() { finish() }
            override fun onAdFailedToShowFullScreenContent(e: com.google.android.gms.ads.AdError) { finish() }
        }
        runCatching { ad.show(activity) }.onFailure { finish() }
    }

    // ---------------------------------------------------------------- app open (after > 4 h in the background)

    private fun preloadAppOpen() {
        if (!ready || appOpenLoading || appOpen != null || !adsAllowed()) return
        appOpenLoading = true
        AppOpenAd.load(app, APP_OPEN_ID, request(), object : AppOpenAd.AppOpenAdLoadCallback() {
            override fun onAdLoaded(ad: AppOpenAd) { appOpenLoading = false; appOpen = ad }
            override fun onAdFailedToLoad(e: LoadAdError) { appOpenLoading = false }
        })
    }

    private fun showAppOpen() {
        if (!ready || showingFullScreen || !adsAllowed() || isPlaying()) return
        val screen = mainScreenOutsideVault() ?: return
        val ad = appOpen ?: run { preloadAppOpen(); return }
        appOpen = null
        showingFullScreen = true
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() { showingFullScreen = false; preloadAppOpen() }
            override fun onAdFailedToShowFullScreenContent(e: com.google.android.gms.ads.AdError) { showingFullScreen = false; preloadAppOpen() }
        }
        runCatching { ad.show(screen) }.onFailure { showingFullScreen = false }
    }

    // ---------------------------------------------------------------- rewarded: no ads for 1 hour

    override fun showRewarded(activity: Activity, onReward: () -> Unit, onUnavailable: () -> Unit) {
        if (!ready) { onUnavailable(); return }
        RewardedAd.load(activity, REWARDED_ID, request(), object : RewardedAdLoadCallback() {
            override fun onAdLoaded(ad: RewardedAd) {
                if (activity.isFinishing || activity.isDestroyed) return
                showingFullScreen = true
                ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                    override fun onAdDismissedFullScreenContent() { showingFullScreen = false }
                    override fun onAdFailedToShowFullScreenContent(e: com.google.android.gms.ads.AdError) { showingFullScreen = false; onUnavailable() }
                }
                ad.show(activity) {
                    prefs(app).edit().putLong("noAdsUntil", System.currentTimeMillis() + NO_ADS_MS).apply()
                    hideAll()
                    main.postDelayed({ _adsChanged.value++ }, NO_ADS_MS + 1_000) // ads come back after the hour
                    onReward()
                }
            }
            override fun onAdFailedToLoad(e: LoadAdError) { onUnavailable() }
        })
    }

    fun noAdsMinutesLeft(): Long = ((noAdsUntil() - System.currentTimeMillis()) / 60_000).coerceAtLeast(0)

    /** No-ads hour: remove banners and native rows right away. */
    private fun hideAll() {
        banners.mapNotNull { it.get() }.forEach { v ->
            (v.parent as? ViewGroup)?.let { it.removeAllViews(); it.visibility = View.GONE }
            v.destroy()
        }
        banners.clear()
        interstitial = null
        appOpen = null
        _adsChanged.value++
    }
}
