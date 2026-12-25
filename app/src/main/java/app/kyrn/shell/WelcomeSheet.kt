package app.kyrn.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.kyrn.R
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.ui.AccountScreens
import app.kyrn.feed.ui.NoPersonalizedLearning
import app.kyrn.ui.kit.AppTextButton
import app.kyrn.ui.kit.PrimaryButton
import app.kyrn.ui.kit.SecondaryButton
import app.kyrn.ui.kit.icons.AppIcons
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private val ObsidianTop = Color(0xFF181119)
private val ObsidianMid = Color(0xFF0B1018)
private val ObsidianBottom = Color(0xFF080B10)
private val WelcomeInk = Color(0xFFEEF3F9)
private val WelcomeMuted = Color(0x99EEF3F9)
private val WelcomeAccentGlow = Color(0xFF60A5FA)
private val WelcomeGold = Color(0xFFF6D578)

@Composable
fun BoxScope.WelcomeSheet(visible: Boolean) {
    val view = LocalView.current
    val restoreLightBars = !AppTheme.colors.isDark
    DisposableEffect(visible, restoreLightBars, view) {
        val window = (view.context as? android.app.Activity)?.window
        val controller = if (window != null && !view.isInEditMode) {
            androidx.core.view.WindowCompat.getInsetsController(window, view)
        } else null
        if (visible && controller != null) {
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        }
        onDispose {
            if (controller != null) {
                controller.isAppearanceLightStatusBars = restoreLightBars
                controller.isAppearanceLightNavigationBars = restoreLightBars
            }
        }
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(260)),
        exit = fadeOut(tween(220)),
        modifier = Modifier.matchParentSize()
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to ObsidianTop,
                        0.42f to ObsidianMid,
                        1.0f to ObsidianBottom
                    )
                )
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) { }
        ) {
            when (ShellNavigator.welcomeStep) {
                WelcomeStep.INTRO -> IntroStep()
                WelcomeStep.NAME -> {
                    Box(Modifier.align(Alignment.BottomCenter)) {
                        WelcomeSheetFrame { NameStep() }
                    }
                }
                WelcomeStep.IMPORT -> {
                    Box(Modifier.align(Alignment.BottomCenter)) {
                        WelcomeSheetFrame { ImportStep() }
                    }
                }
            }
        }
    }
}

@Composable
internal fun WelcomeSheetFrame(content: @Composable () -> Unit) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .shadow(24.dp, shape, clip = false)
            .clip(shape)
            .background(c.surface)
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 22.dp, end = 22.dp, top = 28.dp, bottom = 26.dp)
    ) { content() }
}

@Composable
private fun IntroStep() {
    IntroStepContent(
        onGetStarted = { ShellNavigator.goToWelcomeStep(WelcomeStep.NAME) },
        onHaveAccount = { ShellNavigator.goToWelcomeStep(WelcomeStep.IMPORT) }
    )
}

@Composable
internal fun IntroStepContent(onGetStarted: () -> Unit, onHaveAccount: () -> Unit) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0.0f to ObsidianTop,
                    0.42f to ObsidianMid,
                    1.0f to ObsidianBottom
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        val compact = maxHeight < 680.dp
        val heroHeight = if (compact) 168.dp else 212.dp
        val sectionGap = if (compact) 16.dp else 22.dp
        val rowGap = if (compact) 12.dp else 15.dp
        val dockTop = if (compact) 16.dp else 24.dp

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = if (compact) 12.dp else 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            WelcomeHeroMedallion(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(heroHeight),
                compact = compact
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Social that Never",
                    style = AppTheme.type.headline.copy(
                        fontSize = if (compact) 22.sp else 24.sp,
                        lineHeight = if (compact) 26.sp else 28.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.3).sp
                    ),
                    color = WelcomeInk.copy(alpha = 0.94f),
                    textAlign = TextAlign.Center
                )
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = WelcomeInk)) { append("goes ") }
                        withStyle(SpanStyle(color = WelcomeAccentGlow)) { append("OFF") }
                        withStyle(SpanStyle(color = WelcomeInk)) { append("line") }
                    },
                    style = AppTheme.type.headline.copy(
                        fontSize = if (compact) 28.sp else 31.sp,
                        lineHeight = if (compact) 32.sp else 35.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.6).sp
                    ),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 2.dp)
                )

                Spacer(Modifier.height(12.dp))

                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0x1F4C9AFF))
                        .border(1.dp, Color(0x474C9AFF), CircleShape)
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = "No sign-up  ·  No phone  ·  No email",
                        style = AppTheme.type.caption.copy(
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = Color(0xFFBFDBFE),
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(Modifier.height(sectionGap))

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(rowGap)
                ) {
                    WelcomeFeatureRow(
                        icon = AppIcons.Nearby,
                        iconTint = WelcomeAccentGlow,
                        title = "Works with no signal",
                        body = "Connects nearby phones over Bluetooth automatically."
                    )
                    WelcomeFeatureRow(
                        icon = AppIcons.ShieldCheck,
                        iconTint = WelcomeAccentGlow,
                        title = "Private by default",
                        body = "Secure chats, zero ads, and nobody tracking you."
                    )
                    WelcomeFeatureRow(
                        icon = AppIcons.DollarCoin,
                        iconTint = WelcomeGold,
                        title = "Tip anyone in a tap",
                        body = "Support posts or pay friends directly, online or off."
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = dockTop, bottom = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                WelcomePrimaryButton(
                    label = stringResource(R.string.p5_welcome_get_started),
                    onClick = onGetStarted
                )
                Spacer(Modifier.height(6.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onHaveAccount),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.p5_welcome_have_account),
                        style = AppTheme.type.bodyMedium.copy(fontSize = 14.5.sp),
                        color = WelcomeInk.copy(alpha = 0.84f)
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeHeroMedallion(modifier: Modifier = Modifier, compact: Boolean = false) {
    val transition = rememberInfiniteTransition(label = "kyrnWelcomeHero")
    val floatDp by transition.animateFloat(
        initialValue = 0f,
        targetValue = -6f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "medallionFloat"
    )
    val pulseA by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseA"
    )
    val orbitAngle by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 18000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "orbit"
    )

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val maxR = minOf(size.width, size.height) * 0.48f

            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0x4AD72020),
                        Color(0x2E3B82F6),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = maxR * 1.15f
                ),
                radius = maxR * 1.15f,
                center = Offset(cx, cy)
            )

            val rx1 = maxR * 0.88f
            val ry1 = rx1 * 0.36f
            drawOval(
                color = Color(0x384C9AFF),
                topLeft = Offset(cx - rx1, cy - ry1),
                size = Size(rx1 * 2f, ry1 * 2f),
                style = Stroke(width = 1.2.dp.toPx())
            )

            val rx2 = maxR * 1.12f
            val ry2 = rx2 * 0.36f
            drawOval(
                color = Color(0x1AFFFFFF),
                topLeft = Offset(cx - rx2, cy - ry2),
                size = Size(rx2 * 2f, ry2 * 2f),
                style = Stroke(width = 1.dp.toPx())
            )

            listOf(pulseA, (pulseA + 0.5f) % 1f).forEachIndexed { idx, p ->
                val scale = 0.72f + p * 0.52f
                val alpha = (1f - p) * 0.32f
                val prx = rx1 * scale
                val pry = ry1 * scale
                val ringColor = if (idx == 0) WelcomeAccentGlow else Color(0xFFE34A4A)
                drawOval(
                    color = ringColor.copy(alpha = alpha),
                    topLeft = Offset(cx - prx, cy - pry),
                    size = Size(prx * 2f, pry * 2f),
                    style = Stroke(width = 1.3.dp.toPx())
                )
            }

            val nodeA = Offset(
                cx + cos(orbitAngle) * rx1,
                cy + sin(orbitAngle) * ry1
            )
            val nodeB = Offset(
                cx + cos(-orbitAngle * 0.7f + 2.3f) * rx2,
                cy + sin(-orbitAngle * 0.7f + 2.3f) * ry2
            )
            val nodeC = Offset(
                cx + cos(orbitAngle * 0.85f + 4.4f) * (rx1 * 0.76f),
                cy + sin(orbitAngle * 0.85f + 4.4f) * (ry1 * 0.76f)
            )

            fun drawOrbNode(pos: Offset, radiusPx: Float, core: Color, halo: Color) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(halo, Color.Transparent),
                        center = pos,
                        radius = radiusPx * 2.8f
                    ),
                    radius = radiusPx * 2.8f,
                    center = pos
                )
                drawCircle(color = core, radius = radiusPx, center = pos)
            }

            drawOrbNode(nodeA, 4.5.dp.toPx(), Color(0xFF93C5FD), Color(0x754C9AFF))
            drawOrbNode(nodeB, 3.8.dp.toPx(), WelcomeGold, Color(0x66F6D578))
            drawOrbNode(nodeC, 3.0.dp.toPx(), Color(0xFFEEF6FF), Color(0x55FFFFFF))
        }

        val medallionSize = if (compact) 88.dp else 104.dp
        val logoSize = if (compact) 48.dp else 56.dp
        val medallionShape = RoundedCornerShape(if (compact) 24.dp else 30.dp)
        Box(
            modifier = Modifier
                .offset(y = floatDp.dp)
                .size(medallionSize)
                .shadow(24.dp, medallionShape, ambientColor = Color(0xAA000000), spotColor = Color(0x80D72020))
                .clip(medallionShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF282226),
                            Color(0xFF14181D),
                            Color(0xFF0A0D10)
                        ),
                        center = Offset(28f, 22f),
                        radius = 220f
                    )
                )
                .border(
                    width = 1.5.dp,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color(0x66F6D578),
                            Color(0x28FFFFFF),
                            Color(0x44C71212)
                        )
                    ),
                    shape = medallionShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.linearGradient(
                            0.0f to Color(0x2EFFFFFF),
                            0.38f to Color(0x08FFFFFF),
                            0.62f to Color.Transparent
                        )
                    )
            )
            Image(
                painter = painterResource(R.drawable.ic_kyrn_mark),
                contentDescription = stringResource(R.string.app_name),
                modifier = Modifier.size(logoSize)
            )
        }
    }
}

@Composable
private fun WelcomeFeatureRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    body: String
) {
    val tileShape = RoundedCornerShape(13.dp)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(40.dp)
                .clip(tileShape)
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color(0x1CFFFFFF),
                            Color(0xCC111926),
                            Color(0xEE090D14)
                        )
                    )
                )
                .border(1.dp, Color(0x22FFFFFF), tileShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(20.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = AppTheme.type.bodyMedium.copy(
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold
                ),
                color = WelcomeInk
            )
            Text(
                text = body,
                style = AppTheme.type.caption.copy(
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp
                ),
                color = WelcomeMuted,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

@Composable
private fun WelcomePrimaryButton(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .shadow(16.dp, CircleShape, ambientColor = Color(0x991D6CE0), spotColor = Color(0x991D6CE0))
            .clip(CircleShape)
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF3B82F6), Color(0xFF1D6CE0))
                )
            )
            .border(1.dp, Color(0x45FFFFFF), CircleShape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = AppTheme.type.bodyMedium.copy(
                fontSize = 15.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.2.sp
            ),
            color = Color.White
        )
    }
}

@Composable
private fun NameStep() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirmReplaceUnreadable by remember { mutableStateOf(false) }
    val toastIn = stringResource(R.string.p5_toast_in)
    val createFailed = stringResource(R.string.p5_welcome_error_create)

    fun performCreate(overwriteUnreadable: Boolean) {
        busy = true
        val appCtx = context.applicationContext
        val chosenName = name
        scope.launch {
            val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val created = AccountScreens.createAccount(appCtx, overwriteUnreadable)
                if (created) {
                    val createdPub = FeedAccount.state.value.publicKeyHex
                    AccountScreens.publishFirstProfile(appCtx, chosenName, createdPub)
                }
                created
            }
            if (!ok) {
                error = createFailed
                busy = false
            } else {
                ShellNavigator.closeWelcome()
                ShellToast.show(toastIn)
            }
        }
    }

    androidx.activity.compose.BackHandler(enabled = true) {
        if (!busy) ShellNavigator.goToWelcomeStep(WelcomeStep.INTRO)
    }

    NameStepContent(
        name = name,
        onNameChange = {
            val (safe, warn) = FeedKeys.guardPublicInput(it)
            if (warn != null) {
                name = ""
                error = warn
            } else if (safe.length <= 50) {
                name = safe
                error = null
            }
        },
        error = error,
        busy = busy,
        onContinue = {
            if (account.walletUnreadable && !account.hasAccount) confirmReplaceUnreadable = true
            else performCreate(overwriteUnreadable = false)
        },
        onBack = { if (!busy) ShellNavigator.goToWelcomeStep(WelcomeStep.INTRO) }
    )

    if (confirmReplaceUnreadable) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmReplaceUnreadable = false },
            title = { Text(stringResource(R.string.p5_welcome_replace_title)) },
            text = {
                ApplyHideOverlayWindows()
                Text(stringResource(R.string.p5_welcome_replace_body))
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmReplaceUnreadable = false
                    performCreate(overwriteUnreadable = true)
                }) { Text(stringResource(R.string.p5_welcome_replace_confirm)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { confirmReplaceUnreadable = false }) {
                    Text(stringResource(R.string.p5_cancel))
                }
            }
        )
    }
}

@Composable
internal fun NameStepContent(
    name: String,
    onNameChange: (String) -> Unit,
    error: String?,
    busy: Boolean,
    onContinue: () -> Unit,
    onBack: (() -> Unit)? = null
) {
    val c = AppTheme.colors
    Text(stringResource(R.string.p5_welcome_name_title), style = AppTheme.type.title1, color = c.text)
    Spacer(Modifier.height(16.dp))
    FieldLabel(stringResource(R.string.p5_welcome_name_label))
    NoPersonalizedLearning {
        SheetField(
            value = name,
            onValueChange = onNameChange,
            placeholder = stringResource(R.string.p5_welcome_name_hint),
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false)
        )
    }
    Text(
        error ?: stringResource(R.string.p5_welcome_name_note),
        style = AppTheme.type.caption,
        color = if (error != null) c.danger else c.muted,
        modifier = Modifier.padding(top = 10.dp, bottom = 20.dp)
    )
    PrimaryButton(
        stringResource(R.string.p5_welcome_continue),
        enabled = !busy,
        onClick = onContinue,
        modifier = Modifier.fillMaxWidth()
    )
    if (onBack != null) {
        AppTextButton(
            stringResource(R.string.p5_welcome_back),
            onClick = onBack,
            enabled = !busy,
            color = c.muted,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
        )
    }
}

@Composable
private fun ImportStep() {
    ApplyFlagSecure()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val account by FeedAccount.state.collectAsState()
    var key by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingConfirmImport by remember { mutableStateOf<FeedKeys.ParseResult.Ok?>(null) }
    val storeFailed = stringResource(R.string.p5_welcome_error_store_key)
    val toastSignedIn = stringResource(R.string.p5_toast_signed_in)
    val toastRestored = stringResource(R.string.p5_toast_restored)

    androidx.activity.compose.BackHandler(enabled = true) {
        if (!busy) ShellNavigator.goToWelcomeStep(WelcomeStep.INTRO)
    }

    fun performImport(parsed: FeedKeys.ParseResult.Ok, overwriteUnreadable: Boolean) {
        busy = true
        val appCtx = context.applicationContext
        scope.launch {
            val stored = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                FeedAccount.importKeyAsync(appCtx, parsed, overwriteUnreadable = overwriteUnreadable)
            }
            key = ""
            busy = false
            if (stored) {
                ShellNavigator.closeWelcome()
                ShellToast.show(toastSignedIn)
            } else {
                error = storeFailed
            }
        }
    }

    val startRestore = AccountScreens.rememberRestoreFlow(
        onSaveBackup = {
            ShellNavigator.closeWelcome()
            ShellNavigator.open(Overlay.BACKUP)
        },
        onRestored = {
            ShellNavigator.closeWelcome()
            ShellToast.show(toastRestored)
        },
        onError = { error = it }
    )

    ImportStepContent(
        key = key,
        onKeyChange = { key = it; error = null },
        error = error,
        busy = busy,
        onSignIn = {
            if (!busy) {
                when (val r = FeedKeys.parsePrivateKey(key)) {
                    is FeedKeys.ParseResult.Error -> error = AccountScreens.keyProblemText(r.problem)
                    is FeedKeys.ParseResult.Ok -> {
                        if (account.walletUnreadable || account.hasAccount) {
                            pendingConfirmImport = r
                        } else {
                            performImport(r, overwriteUnreadable = false)
                        }
                    }
                }
            }
        },
        onRestore = startRestore,
        onBack = { if (!busy) ShellNavigator.goToWelcomeStep(WelcomeStep.INTRO) }
    )

    val confirmImport = pendingConfirmImport
    if (confirmImport != null) {
        val replacingUnreadable = account.walletUnreadable
        val replacesReadableAccount = replacingUnreadable && account.hasAccount &&
            !confirmImport.publicKeyHex.equals(account.publicKeyHex, ignoreCase = true)
        AlertDialog(
            onDismissRequest = { if (!busy) pendingConfirmImport = null },
            title = {
                Text(
                    if (replacingUnreadable) stringResource(R.string.p5_welcome_replace_title)
                    else "Switch account?"
                )
            },
            text = {
                ApplyHideOverlayWindows()
                Text(
                    if (replacesReadableAccount) {
                        FeedAccount.replacesReadableAccountMessage(account.backupOpened, restoring = false)
                    } else if (replacingUnreadable) {
                        "An account or wallet key on this phone can't be read. Signing in with a key replaces it; you can restore a backup file instead."
                    } else {
                        "Signing in with another key replaces the current account on this phone and clears local messages. Your current wallet seed is kept if readable."
                    }
                )
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    pendingConfirmImport = null
                    performImport(confirmImport, overwriteUnreadable = replacingUnreadable)
                }) { Text(stringResource(R.string.p5_welcome_signin)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pendingConfirmImport = null }) {
                    Text(stringResource(R.string.p5_cancel))
                }
            }
        )
    }
}

@Composable
internal fun ImportStepContent(
    key: String,
    onKeyChange: (String) -> Unit,
    error: String?,
    busy: Boolean,
    onSignIn: () -> Unit,
    onRestore: () -> Unit,
    onBack: () -> Unit
) {
    val c = AppTheme.colors
    Text(stringResource(R.string.p5_welcome_signin_title), style = AppTheme.type.title1, color = c.text)
    Spacer(Modifier.height(16.dp))
    FieldLabel(stringResource(R.string.p5_welcome_key_label))
    NoPersonalizedLearning {
        SheetField(
            value = key,
            onValueChange = onKeyChange,
            placeholder = stringResource(R.string.p5_welcome_key_hint),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false)
        )
    }
    Text(
        error ?: stringResource(R.string.p5_welcome_key_note),
        style = AppTheme.type.caption,
        color = if (error != null) c.danger else c.muted,
        modifier = Modifier.padding(top = 8.dp, bottom = 16.dp)
    )
    PrimaryButton(
        stringResource(R.string.p5_welcome_signin),
        enabled = !busy,
        onClick = onSignIn,
        modifier = Modifier.fillMaxWidth()
    )
    SecondaryButton(
        stringResource(R.string.p5_welcome_restore),
        enabled = !busy,
        onClick = onRestore,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
    )
    AppTextButton(
        stringResource(R.string.p5_welcome_back),
        onClick = onBack,
        enabled = !busy,
        color = c.muted,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, style = AppTheme.type.captionSemi, color = AppTheme.colors.muted, modifier = Modifier.padding(bottom = 6.dp))
}

@Composable
private fun SheetField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default
) {
    val c = AppTheme.colors
    val textStyle: TextStyle = AppTheme.type.body.copy(color = c.text, fontSize = androidx.compose.ui.unit.TextUnit(16f, androidx.compose.ui.unit.TextUnitType.Sp))
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = textStyle,
        cursorBrush = SolidColor(c.accent),
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(c.bg)
            .border(1.dp, c.line2, RoundedCornerShape(14.dp))
            .padding(horizontal = 14.dp),
        decorationBox = { inner ->
            Box(contentAlignment = Alignment.CenterStart, modifier = Modifier.fillMaxSize()) {
                if (value.isEmpty()) Text(placeholder, style = textStyle, color = c.muted)
                inner()
            }
        }
    )
}
