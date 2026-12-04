package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.BuildConfig
import com.example.ads.AdMobManager
import com.example.ui.theme.EspressoCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.SageOlive
import com.example.ui.theme.SandCreamMuted
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.LoadAdError

/**
 * Adaptive Google AdMob Banner seamlessly styled into CivLib's Warm Espresso aesthetic:
 * - Automatically collapses to 0dp when Ad-Free Study Mode is active or if offline/no fill.
 * - Uses full-width anchored adaptive banner sizing for optimal eCPM on phones & tablets.
 * - Destroys AdView properly on disposal to avoid memory leaks.
 */
@Composable
fun CivLibAdBanner(
    modifier: Modifier = Modifier,
    adUnitId: String = BuildConfig.ADMOB_BANNER_AD_UNIT_ID
) {
    val adFreeUntil by AdMobManager.adFreeUntilMillis.collectAsStateWithLifecycle()
    val isAdFree = adFreeUntil > System.currentTimeMillis()
    if (isAdFree) return

    val context = LocalContext.current
    var adLoaded by remember(adUnitId) { mutableStateOf(false) }
    var adFailed by remember(adUnitId) { mutableStateOf(false) }

    if (adFailed) return

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .testTag("civlib_ad_banner")
    ) {
        val availableWidthDp = maxWidth.value.toInt().coerceAtLeast(300)
        val adView = remember(adUnitId, availableWidthDp) {
            AdView(context).apply {
                setAdUnitId(adUnitId)
                val adaptiveSize = AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(
                    context,
                    availableWidthDp
                )
                setAdSize(adaptiveSize)
                adListener = object : AdListener() {
                    override fun onAdLoaded() {
                        adLoaded = true
                        adFailed = false
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        adLoaded = false
                        adFailed = true
                    }
                }
                loadAd(AdRequest.Builder().build())
            }
        }

        DisposableEffect(adView) {
            onDispose {
                try {
                    adView.destroy()
                } catch (_: Exception) {
                }
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (adLoaded) {
                        Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(EspressoCard)
                            .border(0.75.dp, SageOlive.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
                            .padding(vertical = 8.dp, horizontal = 6.dp)
                    } else {
                        Modifier.height(1.dp)
                    }
                )
        ) {
            if (adLoaded) {
                Text(
                    text = "SPONSORED",
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 8.5.sp,
                    letterSpacing = 1.sp,
                    color = SandCreamMuted.copy(alpha = 0.72f)
                )
                Spacer(modifier = Modifier.height(4.dp))
            }
            AndroidView(
                factory = { adView },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
