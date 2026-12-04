package com.example.ads

import android.app.Activity
import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.android.gms.ads.rewarded.RewardedAd
import com.google.android.gms.ads.rewarded.RewardedAdLoadCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Policy-compliant Google AdMob manager for CivLib:
 * - Initializes MobileAds safely on a background thread so cold start stays instant.
 * - Frequency-caps Interstitial ads (every 5th book open, minimum 2-minute cooldown, never mid-reading).
 * - Supports optional Rewarded video ads granting 5 hours of uninterrupted Ad-Free Study.
 * - Persists the Ad-Free Study timestamp in SharedPreferences across sessions.
 */
object AdMobManager {
    private const val TAG = "CivLibAds"
    private const val PREFS_NAME = "civlib_ad_prefs"
    private const val KEY_AD_FREE_UNTIL_MS = "ad_free_until_ms"

    private const val INTERSTITIAL_INTERVAL_OPENS = 5
    private const val INTERSTITIAL_COOLDOWN_MS = 2L * 60L * 1000L // 2 minutes
    private const val REWARDED_AD_FREE_MINUTES = 5 * 60 // 5 hours

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val initialized = AtomicBoolean(false)

    private var interstitialAd: InterstitialAd? = null
    private var isLoadingInterstitial = false
    private var bookOpenCounter = 0
    private var lastInterstitialShownMs = 0L

    private var rewardedAd: RewardedAd? = null
    private var isLoadingRewarded = false

    private val _adFreeUntilMillis = MutableStateFlow(0L)
    val adFreeUntilMillis: StateFlow<Long> = _adFreeUntilMillis.asStateFlow()

    private val _isRewardedAdReady = MutableStateFlow(false)
    val isRewardedAdReady: StateFlow<Boolean> = _isRewardedAdReady.asStateFlow()

    fun initialize(context: Context) {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedUntil = prefs.getLong(KEY_AD_FREE_UNTIL_MS, 0L)
        if (savedUntil > System.currentTimeMillis()) {
            _adFreeUntilMillis.value = savedUntil
        }

        if (!initialized.compareAndSet(false, true)) return

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    MobileAds.initialize(appContext)
                }
                preloadInterstitial(appContext)
                preloadRewarded(appContext)
            } catch (e: Exception) {
                Log.w(TAG, "MobileAds initialization skipped: ${e.message}")
            }
        }
    }

    fun isAdFreeActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        return _adFreeUntilMillis.value > nowMs
    }

    fun remainingAdFreeMinutes(nowMs: Long = System.currentTimeMillis()): Int {
        val diff = _adFreeUntilMillis.value - nowMs
        if (diff <= 0L) return 0
        return ((diff + 59_999L) / 60_000L).toInt()
    }

    fun formatRemainingAdFree(nowMs: Long = System.currentTimeMillis()): String {
        val totalMins = remainingAdFreeMinutes(nowMs)
        if (totalMins <= 0) return ""
        val hours = totalMins / 60
        val mins = totalMins % 60
        return when {
            hours > 0 && mins > 0 -> "${hours}h ${mins}m"
            hours > 0 -> "${hours}h"
            else -> "${mins}m"
        }
    }

    fun preloadInterstitial(context: Context) {
        val appContext = context.applicationContext
        if (interstitialAd != null || isLoadingInterstitial) return
        isLoadingInterstitial = true

        val request = AdRequest.Builder().build()
        InterstitialAd.load(
            appContext,
            BuildConfig.ADMOB_INTERSTITIAL_AD_UNIT_ID,
            request,
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    interstitialAd = ad
                    isLoadingInterstitial = false
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    interstitialAd = null
                    isLoadingInterstitial = false
                    Log.d(TAG, "Interstitial failed to load: ${error.message}")
                }
            }
        )
    }

    fun preloadRewarded(context: Context) {
        val appContext = context.applicationContext
        if (rewardedAd != null || isLoadingRewarded) return
        isLoadingRewarded = true

        val request = AdRequest.Builder().build()
        RewardedAd.load(
            appContext,
            BuildConfig.ADMOB_REWARDED_AD_UNIT_ID,
            request,
            object : RewardedAdLoadCallback() {
                override fun onAdLoaded(ad: RewardedAd) {
                    rewardedAd = ad
                    isLoadingRewarded = false
                    _isRewardedAdReady.value = true
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    rewardedAd = null
                    isLoadingRewarded = false
                    _isRewardedAdReady.value = false
                    Log.d(TAG, "Rewarded ad failed to load: ${error.message}")
                }
            }
        )
    }

    /**
     * Politely shows a frequency-capped interstitial at natural transitions (e.g. opening a book).
     * Always calls [onContinue] reliably even if offline, ad-free, or ad not yet cached.
     */
    fun maybeShowInterstitial(activity: Activity?, onContinue: () -> Unit) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            onContinue()
            return
        }
        val now = System.currentTimeMillis()
        if (isAdFreeActive(now)) {
            onContinue()
            return
        }

        bookOpenCounter += 1
        val cooldownMet = (now - lastInterstitialShownMs) >= INTERSTITIAL_COOLDOWN_MS
        val shouldShow = bookOpenCounter >= INTERSTITIAL_INTERVAL_OPENS && cooldownMet
        val ad = interstitialAd

        if (!shouldShow || ad == null) {
            if (ad == null) preloadInterstitial(activity.applicationContext)
            onContinue()
            return
        }

        bookOpenCounter = 0
        lastInterstitialShownMs = now
        interstitialAd = null

        val completed = AtomicBoolean(false)
        fun finishOnce() {
            if (completed.compareAndSet(false, true)) {
                preloadInterstitial(activity.applicationContext)
                onContinue()
            }
        }

        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                finishOnce()
            }

            override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                Log.d(TAG, "Interstitial failed to show: ${adError.message}")
                finishOnce()
            }
        }

        try {
            ad.show(activity)
        } catch (e: Exception) {
            Log.w(TAG, "Interstitial show error: ${e.message}")
            finishOnce()
        }
    }

    /**
     * Lets a student voluntarily watch a short rewarded video ad to unlock 5 hours of
     * uninterrupted ad-free study across Home, Library, Book Details, and Book Transitions.
     */
    fun showRewardedAdFreeSession(
        activity: Activity?,
        onRewardEarned: (minutesGranted: Int) -> Unit,
        onUnavailable: () -> Unit
    ) {
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            onUnavailable()
            return
        }

        val ad = rewardedAd
        if (ad == null) {
            preloadRewarded(activity.applicationContext)
            onUnavailable()
            return
        }

        rewardedAd = null
        _isRewardedAdReady.value = false

        var rewardGranted = false
        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdDismissedFullScreenContent() {
                preloadRewarded(activity.applicationContext)
                if (rewardGranted) {
                    onRewardEarned(REWARDED_AD_FREE_MINUTES)
                }
            }

            override fun onAdFailedToShowFullScreenContent(adError: AdError) {
                Log.d(TAG, "Rewarded ad failed to show: ${adError.message}")
                preloadRewarded(activity.applicationContext)
                onUnavailable()
            }
        }

        try {
            ad.show(activity) {
                rewardGranted = true
                grantAdFreeMinutes(activity.applicationContext, REWARDED_AD_FREE_MINUTES)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Rewarded show error: ${e.message}")
            preloadRewarded(activity.applicationContext)
            onUnavailable()
        }
    }

    private fun grantAdFreeMinutes(appContext: Context, minutes: Int) {
        val now = System.currentTimeMillis()
        val base = maxOf(now, _adFreeUntilMillis.value)
        val nextUntil = base + minutes * 60L * 1000L
        _adFreeUntilMillis.value = nextUntil
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_AD_FREE_UNTIL_MS, nextUntil)
            .apply()
    }
}
