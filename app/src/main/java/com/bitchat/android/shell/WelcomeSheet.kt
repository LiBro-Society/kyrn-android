package com.bitchat.android.shell

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.bitchat.android.R
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.ui.AccountScreens
import com.bitchat.android.feed.ui.NoPersonalizedLearning
import com.bitchat.android.ui.kit.AppTextButton
import com.bitchat.android.ui.kit.KaspaInlineText
import com.bitchat.android.ui.kit.PrimaryButton
import com.bitchat.android.ui.kit.SecondaryButton
import kotlinx.coroutines.launch

/**
 * The first-run welcome sheet (design FIRST RUN SHEET): three steps over the feed.
 * It never asks for Bluetooth, location, notifications or any other permission; the only system
 * dialog it can lead to is the file picker of "Restore from a backup file".
 */
@Composable
fun BoxScope.WelcomeSheet(visible: Boolean) {
    val c = AppTheme.colors
    AnimatedVisibility(visible = visible, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.matchParentSize()) {
        // Swallows taps so the feed under the sheet is not usable until the user chooses.
        Box(
            Modifier
                .fillMaxSize()
                .background(c.scrim)
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { }
        )
    }
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically { it },
        exit = slideOutVertically { it },
        modifier = Modifier.align(Alignment.BottomCenter)
    ) {
        WelcomeSheetBody()
    }
}

@Composable
private fun WelcomeSheetBody() {
    WelcomeSheetFrame {
        when (ShellNavigator.welcomeStep) {
            WelcomeStep.INTRO -> IntroStep()
            WelcomeStep.NAME -> NameStep()
            WelcomeStep.IMPORT -> ImportStep()
        }
    }
}

/** The sheet's surface: 26 dp top corners, insets, scrolling. Stateless. */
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

// ---------------------------------------------------------------- Intro

@Composable
private fun IntroStep() {
    IntroStepContent(
        onGetStarted = { ShellNavigator.goToWelcomeStep(WelcomeStep.NAME) },
        onHaveAccount = { ShellNavigator.goToWelcomeStep(WelcomeStep.IMPORT) }
    )
}

@Composable
internal fun IntroStepContent(onGetStarted: () -> Unit, onHaveAccount: () -> Unit) {
    val c = AppTheme.colors
    AppMark(size = 44.dp)
    Text(
        stringResource(R.string.p5_welcome_title),
        style = AppTheme.type.headline,
        color = c.text,
        modifier = Modifier.padding(top = 16.dp, bottom = 8.dp)
    )
    KaspaInlineText(
        stringResource(R.string.p5_welcome_body),
        style = AppTheme.type.body,
        color = c.muted,
        modifier = Modifier.padding(bottom = 22.dp)
    )
    PrimaryButton(
        stringResource(R.string.p5_welcome_get_started),
        onClick = onGetStarted,
        modifier = Modifier.fillMaxWidth()
    )
    AppTextButton(
        stringResource(R.string.p5_welcome_have_account),
        onClick = onHaveAccount,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
    )
}

// ---------------------------------------------------------------- Name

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
            // Run account creation + first profile publish inside NonCancellable so Back cannot abort mid-write.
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

    androidx.activity.compose.BackHandler(enabled = busy) {}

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
        }
    )

    if (confirmReplaceUnreadable) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirmReplaceUnreadable = false },
            title = { Text(stringResource(R.string.p5_welcome_replace_title)) },
            text = { Text(stringResource(R.string.p5_welcome_replace_body)) },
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
    onContinue: () -> Unit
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
}

// ---------------------------------------------------------------- Import

@Composable
private fun ImportStep() {
    // Protect secret-key (nsec) entry against screenshots and screen recording.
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

    androidx.activity.compose.BackHandler(enabled = busy) {}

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
        // The wallet seed can be unreadable while the account key is still readable. Signing in
        // with a different key then replaces that readable account too, so say so (and whether it has
        // a backup) instead of only mentioning the unreadable key.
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
    // Password-style field with keyboard learning off. A key typed or pasted here is the one place a secret belongs.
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

/** The design's 52 dp field: bg fill, 1 dp line2 border, 14 dp corners, 16 sp text. */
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
