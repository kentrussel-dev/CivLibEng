package com.example.ui.components

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateRectAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.LibraryBooks
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.DmSansFontFamily
import com.example.ui.theme.EspressoBg
import com.example.ui.theme.EspressoCard
import com.example.ui.theme.EspressoInk
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LoraFontFamily
import com.example.ui.theme.PlayfairDisplayFontFamily
import com.example.ui.theme.SageOlive
import com.example.ui.theme.SandCream
import com.example.ui.theme.SandCreamLight
import com.example.ui.theme.SandCreamMuted
import kotlin.math.roundToInt

/**
 * Shared keys for spotlight targets across CivLib screens.
 */
object GuideTargets {
    const val HOME_SEARCH_BAR = "guide_home_search_bar"
    const val HOME_MEDALLIONS = "guide_home_medallions"
    const val NAV_LIBRARY = "guide_nav_library"
    const val NAV_BOOKMARKS = "guide_nav_bookmarks"
    const val NAV_PROFILE = "guide_nav_profile"
    const val NAV_HOME = "guide_nav_home"
}

/**
 * Holds live screen bounds of registered UI widgets so the spotlight coach-mark
 * always points accurately regardless of device size, insets, or rotation.
 */
class GuideTargetRegistry {
    private val targets = mutableStateMapOf<String, Rect>()

    fun register(id: String, boundsInRoot: Rect) {
        if (boundsInRoot.width > 0f && boundsInRoot.height > 0f) {
            targets[id] = boundsInRoot
        }
    }

    fun get(id: String): Rect? = targets[id]
}

val LocalGuideTargetRegistry = compositionLocalOf<GuideTargetRegistry?> { null }

/**
 * Attach to any composable to expose its live bounds to the interactive App Guide spotlight.
 */
fun Modifier.guideTarget(id: String): Modifier = composed {
    val registry = LocalGuideTargetRegistry.current
    if (registry == null) {
        this
    } else {
        this.onGloballyPositioned { coords ->
            if (coords.isAttached) {
                registry.register(id, coords.boundsInRoot())
            }
        }
    }
}

/**
 * Persists whether the user has completed or skipped the first-time interactive App Guide.
 */
object AppGuidePrefs {
    private const val PREFS_NAME = "civlib_guide_prefs"
    private const val KEY_COMPLETED = "has_seen_app_guide_v1"

    fun hasSeenGuide(context: Context): Boolean {
        return context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_COMPLETED, false)
    }

    fun markGuideSeen(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_COMPLETED, true)
            .apply()
    }
}

private data class AppGuideStep(
    val id: String,
    val targetKey: String?,
    val badge: String,
    val title: String,
    val description: String,
    val actionHint: String,
    val icon: ImageVector,
    val cutoutPaddingDp: Float = 8f,
    val cutoutCornerRadiusDp: Float = 20f
)

private val CivLibGuideSteps = listOf(
    AppGuideStep(
        id = "search",
        targetKey = GuideTargets.HOME_SEARCH_BAR,
        badge = "QUICK SEARCH",
        title = "Search Textbooks & Archives",
        description = "Tap this search bar to find Civil Engineering books instantly by title, course code (like CE 101), author, or ISBN—including free online open-access libraries.",
        actionHint = "Tap here to search anytime",
        icon = Icons.Filled.Search,
        cutoutPaddingDp = 8f,
        cutoutCornerRadiusDp = 28f
    ),
    AppGuideStep(
        id = "medallions",
        targetKey = GuideTargets.HOME_MEDALLIONS,
        badge = "QUICK TOOLS",
        title = "Sync, Browse & Import PDFs",
        description = "Use these three shortcuts to refresh free open-access PDFs, jump straight into all subjects, or import your own class handouts and lecture notes from your phone.",
        actionHint = "PDF Books · Subjects · Import PDF",
        icon = Icons.AutoMirrored.Filled.MenuBook,
        cutoutPaddingDp = 10f,
        cutoutCornerRadiusDp = 22f
    ),
    AppGuideStep(
        id = "library",
        targetKey = GuideTargets.NAV_LIBRARY,
        badge = "CURRICULUM",
        title = "Library & Year 1 → 4 Roadmap",
        description = "Tap Library here to explore all 9 Civil Engineering subjects and open the chronological Roadmap so you always know which textbook to study next.",
        actionHint = "Click Library tab",
        icon = Icons.AutoMirrored.Filled.LibraryBooks,
        cutoutPaddingDp = 8f,
        cutoutCornerRadiusDp = 18f
    ),
    AppGuideStep(
        id = "bookmarks",
        targetKey = GuideTargets.NAV_BOOKMARKS,
        badge = "OFFLINE VAULT",
        title = "Bookmarks & Saved PDFs",
        description = "Tap Bookmarks to access your personal shelf, downloaded textbooks you can read completely offline without Wi-Fi, and all your saved page notes.",
        actionHint = "Click Bookmarks tab",
        icon = Icons.Filled.Bookmark,
        cutoutPaddingDp = 8f,
        cutoutCornerRadiusDp = 18f
    ),
    AppGuideStep(
        id = "profile",
        targetKey = GuideTargets.NAV_PROFILE,
        badge = "YOUR STUDY SPACE",
        title = "Profile, Settings & Ad-Free Mode",
        description = "Tap Profile to personalize your year level & focus subjects, switch reading themes in Settings, or watch one short ad for 5 hours of ad-free study.",
        actionHint = "Click Profile tab",
        icon = Icons.Filled.Person,
        cutoutPaddingDp = 8f,
        cutoutCornerRadiusDp = 18f
    ),
    AppGuideStep(
        id = "reader_ai",
        targetKey = null,
        badge = "PRO STUDY TIP",
        title = "2-Page Landscape Reader & AI Tutor",
        description = "Tap any textbook to read in crisp 1-Page Portrait or rotate your phone for a real 2-Page Landscape book spread. On any Book Detail page, tap Ask AI for instant formulas and explanations!",
        actionHint = "You can replay this guide anytime in Profile → Settings",
        icon = Icons.Filled.AutoAwesome
    )
)

/**
 * Interactive Spotlight Coach-Mark Walkthrough Overlay:
 * - Punches a real glowing spotlight cutout over live UI controls (Search, Medallions, Bottom Nav tabs).
 * - Animates smoothly between targets with a pulsing Sand-Cream ring and directional pointer arrow.
 * - Lets users step through with Next / Back, tap Skip anytime, or tap right inside the spotlight.
 */
@Composable
fun AppGuideOverlay(
    registry: GuideTargetRegistry,
    onEnsureHomeVisible: () -> Unit,
    onDismiss: () -> Unit
) {
    var stepIndex by remember { mutableIntStateOf(0) }
    var overlayOriginInRoot by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current

    // Ensure Home screen is visible when starting so Steps 1 & 2 highlight live Home controls
    LaunchedEffect(Unit) {
        onEnsureHomeVisible()
    }

    val currentStep = CivLibGuideSteps[stepIndex.coerceIn(CivLibGuideSteps.indices)]
    val rawTarget = currentStep.targetKey?.let { registry.get(it) }
    val localTargetRect: Rect? = remember(rawTarget, overlayOriginInRoot, currentStep.cutoutPaddingDp) {
        rawTarget?.let { r ->
            val padPx = with(density) { currentStep.cutoutPaddingDp.dp.toPx() }
            Rect(
                left = (r.left - overlayOriginInRoot.x) - padPx,
                top = (r.top - overlayOriginInRoot.y) - padPx,
                right = (r.right - overlayOriginInRoot.x) + padPx,
                bottom = (r.bottom - overlayOriginInRoot.y) + padPx
            )
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "guide_pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1300, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "guide_pulse_ring"
    )
    val pointerBouncePx by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 10f,
        animationSpec = infiniteRepeatable(
            animation = tween(680, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "guide_pointer_bounce"
    )

    val goNext: () -> Unit = {
        if (stepIndex < CivLibGuideSteps.lastIndex) {
            stepIndex += 1
        } else {
            onDismiss()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { coords ->
                if (coords.isAttached) {
                    overlayOriginInRoot = coords.positionInRoot()
                }
            }
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() }
            ) {
                // Absorb background touches so users don't accidentally trigger underlying UI
            }
            .testTag("app_guide_overlay")
    ) {
        val screenWidthPx = with(density) { maxWidth.toPx() }
        val screenHeightPx = with(density) { maxHeight.toPx() }

        val fallbackCenterRect = remember(screenWidthPx, screenHeightPx) {
            Rect(
                left = screenWidthPx * 0.5f,
                top = screenHeightPx * 0.42f,
                right = screenWidthPx * 0.5f,
                bottom = screenHeightPx * 0.42f
            )
        }

        val animatedRect by animateRectAsState(
            targetValue = localTargetRect ?: fallbackCenterRect,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMediumLow
            ),
            label = "spotlight_rect"
        )
        val hasActiveSpotlight = localTargetRect != null
        val cornerPx = with(density) { currentStep.cutoutCornerRadiusDp.dp.toPx() }

        // 1. Dimmed Backdrop + Punched-Out Glowing Spotlight Canvas
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        ) {
            drawRect(color = Color(0xD61A120E))

            if (hasActiveSpotlight && animatedRect.width > 4f && animatedRect.height > 4f) {
                // Clear real hole over the target UI element
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = Offset(animatedRect.left, animatedRect.top),
                    size = Size(animatedRect.width, animatedRect.height),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                    blendMode = BlendMode.Clear
                )

                // Crisp Sand-Cream spotlight border
                drawRoundRect(
                    color = SandCream,
                    topLeft = Offset(animatedRect.left, animatedRect.top),
                    size = Size(animatedRect.width, animatedRect.height),
                    cornerRadius = CornerRadius(cornerPx, cornerPx),
                    style = Stroke(width = 2.5.dp.toPx())
                )

                // Expanding subtle pulse ring to draw the eye immediately
                val expandPx = 14.dp.toPx() * pulseScale
                val pulseAlpha = (1f - pulseScale) * 0.72f
                drawRoundRect(
                    color = SandCream.copy(alpha = pulseAlpha),
                    topLeft = Offset(animatedRect.left - expandPx, animatedRect.top - expandPx),
                    size = Size(animatedRect.width + expandPx * 2f, animatedRect.height + expandPx * 2f),
                    cornerRadius = CornerRadius(cornerPx + expandPx * 0.5f, cornerPx + expandPx * 0.5f),
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

        // 2. Interactive Tap-Hitbox right over the spotlight (tapping the highlighted target advances)
        if (hasActiveSpotlight && animatedRect.width > 4f && animatedRect.height > 4f) {
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            animatedRect.left.roundToInt(),
                            animatedRect.top.roundToInt()
                        )
                    }
                    .size(
                        width = with(density) { animatedRect.width.toDp() },
                        height = with(density) { animatedRect.height.toDp() }
                    )
                    .clip(RoundedCornerShape(currentStep.cutoutCornerRadiusDp.dp))
                    .clickable { goNext() }
                    .testTag("guide_spotlight_hitbox")
            )
        }

        // 3. Determine whether Tooltip sits ABOVE or BELOW the highlighted element
        val targetInLowerHalf = hasActiveSpotlight && animatedRect.center.y > screenHeightPx * 0.52f
        val topStatusInsetPx = with(density) { 44.dp.toPx() }
        val bottomNavInsetPx = with(density) { 104.dp.toPx() }

        // Floating "Click Here" bouncing badge pointing right at the spotlight
        if (hasActiveSpotlight && animatedRect.width > 4f && animatedRect.height > 4f) {
            val pointerTopPx = if (targetInLowerHalf) {
                (animatedRect.top - with(density) { 42.dp.toPx() } - pointerBouncePx)
                    .coerceAtLeast(topStatusInsetPx)
            } else {
                (animatedRect.bottom + with(density) { 10.dp.toPx() } + pointerBouncePx)
                    .coerceAtMost(screenHeightPx - bottomNavInsetPx)
            }
            val badgeCenterX = animatedRect.center.x.coerceIn(
                with(density) { 88.dp.toPx() },
                screenWidthPx - with(density) { 88.dp.toPx() }
            )

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (badgeCenterX - with(density) { 64.dp.toPx() }).roundToInt(),
                            pointerTopPx.roundToInt()
                        )
                    }
                    .width(128.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = SandCream,
                    shadowElevation = 6.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.TouchApp,
                            contentDescription = null,
                            tint = EspressoInk,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "CLICK HERE",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.5.sp,
                            letterSpacing = 0.7.sp,
                            color = EspressoInk
                        )
                    }
                }
            }
        }

        // 4. Editorial Coach-Mark Instruction Card positioned safely without covering the spotlight
        val cardAlignment = when {
            !hasActiveSpotlight -> Alignment.Center
            targetInLowerHalf -> Alignment.Center
            else -> Alignment.BottomCenter
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(
                    horizontal = 20.dp,
                    vertical = if (cardAlignment == Alignment.BottomCenter) 28.dp else 20.dp
                ),
            contentAlignment = cardAlignment
        ) {
            GuideInstructionCard(
                step = currentStep,
                stepIndex = stepIndex,
                totalSteps = CivLibGuideSteps.size,
                hasSpotlight = hasActiveSpotlight,
                onBack = { if (stepIndex > 0) stepIndex -= 1 },
                onNext = goNext,
                onSkip = onDismiss
            )
        }
    }
}

@Composable
private fun GuideInstructionCard(
    step: AppGuideStep,
    stepIndex: Int,
    totalSteps: Int,
    hasSpotlight: Boolean,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit
) {
    val isLastStep = stepIndex == totalSteps - 1

    Surface(
        shape = RoundedCornerShape(24.dp),
        color = EspressoCard,
        shadowElevation = 18.dp,
        modifier = Modifier
            .fillMaxWidth()
            .widthIn(max = 460.dp)
            .border(1.25.dp, SandCream.copy(alpha = 0.55f), RoundedCornerShape(24.dp))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 20.dp)
        ) {
            // Top Row: Step Badge + Skip Button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .background(SandCream)
                    ) {
                        Icon(
                            imageVector = step.icon,
                            contentDescription = null,
                            tint = EspressoInk,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Column {
                        Text(
                            text = "STEP ${stepIndex + 1} OF $totalSteps · ${step.badge}",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 9.5.sp,
                            letterSpacing = 0.9.sp,
                            color = SageOlive
                        )
                        Text(
                            text = "CivLib Quick Guide",
                            fontFamily = DmSansFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 11.5.sp,
                            color = SandCreamMuted
                        )
                    }
                }

                TextButton(
                    onClick = onSkip,
                    modifier = Modifier.testTag("guide_skip_button")
                ) {
                    Text(
                        text = "Skip",
                        fontFamily = DmSansFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = SandCreamMuted
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Animated Title & Description Content
            AnimatedContent(
                targetState = step,
                transitionSpec = {
                    fadeIn(tween(240)) togetherWith fadeOut(tween(160))
                },
                label = "guide_step_copy"
            ) { activeStep ->
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = activeStep.title,
                        fontFamily = PlayfairDisplayFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 22.sp,
                        lineHeight = 27.sp,
                        color = SandCreamLight
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = activeStep.description,
                        fontFamily = LoraFontFamily,
                        fontSize = 14.sp,
                        lineHeight = 21.sp,
                        color = SandCreamLight.copy(alpha = 0.88f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = EspressoBg,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (hasSpotlight) Icons.Filled.TouchApp else Icons.Filled.AutoAwesome,
                                contentDescription = null,
                                tint = SandCream,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = activeStep.actionHint,
                                fontFamily = DmSansFontFamily,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                color = SandCream
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Step Indicator Dots
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(totalSteps) { idx ->
                    val active = idx == stepIndex
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 3.5.dp)
                            .width(if (active) 20.dp else 7.dp)
                            .height(7.dp)
                            .clip(CircleShape)
                            .background(
                                if (active) SandCream else SageOlive.copy(alpha = 0.42f)
                            )
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Navigation Actions: Back & Next / Start Studying
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (stepIndex > 0) {
                    TextButton(
                        onClick = onBack,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("guide_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = null,
                            tint = SandCreamLight,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Back",
                            fontFamily = DmSansFontFamily,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.5.sp,
                            color = SandCreamLight
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.width(8.dp))
                }

                Button(
                    onClick = onNext,
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SandCream,
                        contentColor = EspressoInk
                    ),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("guide_next_button")
                ) {
                    Text(
                        text = if (isLastStep) "Start Studying" else "Next",
                        fontFamily = DmSansFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = EspressoInk
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = if (isLastStep) Icons.Filled.Check else Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = EspressoInk,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}
