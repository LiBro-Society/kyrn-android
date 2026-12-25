package app.kyrn.feed.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.res.stringResource
import app.kyrn.R
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.OwnProfile
import app.kyrn.feed.OwnProfileLoad
import app.kyrn.feed.PortableBackup
import app.kyrn.feed.ProfileData
import app.kyrn.feed.ProfileEdits
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.ProfilePublisher
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaQr
import app.kyrn.shell.Overlay
import app.kyrn.shell.ShellNavigator
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.kyrn.kaspa.CheckingWalletDialog
import app.kyrn.kaspa.KaspaWalletGuard
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.WalletBalanceWarningDialog
import app.kyrn.shell.ApplyHideOverlayWindows

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

object AccountScreens {
    suspend fun createAccount(context: Context, overwriteUnreadable: Boolean): Boolean =
        withContext(Dispatchers.IO + NonCancellable) {
            FeedAccount.createNewAsync(context, overwriteUnreadable = overwriteUnreadable)
        }

    fun publishFirstProfile(context: Context, name: String, expectedPubkeyHex: String? = null) {
        ProfilePublisher.publishFirstProfileDetached(context, name, expectedPubkeyHex)
    }

    fun keyProblemText(problem: FeedKeys.Problem): String = when (problem) {
        FeedKeys.Problem.EMPTY -> "Paste your key first."
        FeedKeys.Problem.PUBLIC_KEY_GIVEN -> "That is a public key (npub). Paste the secret key that starts with nsec."
        FeedKeys.Problem.ENCRYPTED_KEY -> "Password-protected keys are not supported yet. Use the plain nsec key."
        FeedKeys.Problem.INVALID_KEY, FeedKeys.Problem.SECRET_KEY_GIVEN -> "That key is not valid."
        FeedKeys.Problem.NOT_A_KEY -> "That does not look like a key. It should start with nsec or be 64 letters and digits."
    }

    @Composable
    fun rememberRestoreFlow(
        onSaveBackup: () -> Unit,
        onRestored: () -> Unit,
        onError: (String) -> Unit
    ): () -> Unit {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var restoreBlob by remember { mutableStateOf<String?>(null) }
        var restorePassword by remember { mutableStateOf("") }
        var showRestorePassword by remember { mutableStateOf(false) }
        var restoreError by remember { mutableStateOf<String?>(null) }
        var checkingRestoreWarning by remember { mutableStateOf(false) }
        var restoreWalletWarning by remember { mutableStateOf<String?>(null) }
        var confirmRestoreOverUnreadable by remember { mutableStateOf(false) }
        var restoreConfirmedOverUnreadable by rememberSaveable { mutableStateOf(false) }

        val openBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) {
                restoreConfirmedOverUnreadable = false
                return@rememberLauncherForActivityResult
            }
            scope.launch {
                val content = withContext(Dispatchers.IO) {
                    try {
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            val maxBytes = PortableBackup.MAX_BACKUP_BYTES
                            val buf = ByteArray(4096)
                            val out = java.io.ByteArrayOutputStream()
                            var total = 0
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > maxBytes) return@use null
                                out.write(buf, 0, n)
                            }
                            out.toString(Charsets.UTF_8.name())
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
                if (content.isNullOrBlank()) {
                    restoreConfirmedOverUnreadable = false
                    onError("Could not read that backup file.")
                } else {
                    restoreBlob = content
                    restorePassword = ""
                    restoreError = null
                }
            }
        }

        if (confirmRestoreOverUnreadable) {
            AlertDialog(
                onDismissRequest = { confirmRestoreOverUnreadable = false },
                title = { Text("Replace unreadable wallet?") },
                text = {
                    ApplyHideOverlayWindows()
                    val accountState = FeedAccount.state.value
                    Text(
                        if (accountState.hasAccount) {
                            FeedAccount.RESTORE_OVER_UNREADABLE_WALLET_MESSAGE + "\n\n" +
                                FeedAccount.replacesReadableAccountMessage(accountState.backupOpened, restoring = true)
                        } else {
                            FeedAccount.RESTORE_OVER_UNREADABLE_WALLET_MESSAGE
                        }
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        confirmRestoreOverUnreadable = false
                        restoreConfirmedOverUnreadable = true
                        openBackupLauncher.launch(arrayOf("*/*"))
                    }) { Text("Continue") }
                },
                dismissButton = {
                    TextButton(onClick = { confirmRestoreOverUnreadable = false }) { Text("Cancel") }
                }
            )
        }

        if (checkingRestoreWarning) {
            CheckingWalletDialog(onDismiss = { checkingRestoreWarning = false })
            LaunchedEffect(Unit) {
                val appCtx = context.applicationContext
                val accountState = FeedAccount.state.value
                val baseEng = if (accountState.hasAccount && !accountState.walletUnreadable) {
                    withContext(Dispatchers.IO) {
                        runCatching { app.kyrn.base.BaseWalletRuntime.engine(appCtx) }.getOrNull()
                    }
                } else {
                    null
                }
                val online = KaspaWalletGuard.isDeviceOnline(appCtx)
                val walletWarning = KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = KaspaWalletRuntime.engine(context),
                    walletBackedUp = accountState.walletBackedUp,
                    allowRefresh = online,
                    baseEngine = baseEng,
                    deviceOffline = !online
                )
                val warning = walletWarning ?: if (accountState.hasAccount && !accountState.backupOpened) {
                    "This phone's account has no backup yet. Save a backup first, or you will lose access to this account."
                } else {
                    null
                }
                checkingRestoreWarning = false
                if (warning != null) {
                    restoreWalletWarning = warning
                } else {
                    restoreConfirmedOverUnreadable = false
                    openBackupLauncher.launch(arrayOf("*/*"))
                }
            }
        }

        restoreWalletWarning?.let { warning ->
            WalletBalanceWarningDialog(
                message = warning,
                onSaveBackup = {
                    restoreWalletWarning = null
                    onSaveBackup()
                },
                onContinueAnyway = {
                    restoreWalletWarning = null
                    restoreConfirmedOverUnreadable = false
                    openBackupLauncher.launch(arrayOf("*/*"))
                },
                onDismiss = { restoreWalletWarning = null }
            )
        }

        val pendingRestore = restoreBlob
        if (pendingRestore != null) {
            AlertDialog(
                onDismissRequest = {
                    if (!busy) {
                        restorePassword = ""
                        restoreError = null
                        restoreBlob = null
                        restoreConfirmedOverUnreadable = false
                    }
                },
                properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                title = { Text("Restore from backup file") },
                text = {
                    ApplyHideOverlayWindows()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Enter the backup password to restore both your account key and your wallet seed.")
                        Text(
                            "Waiting offline messages sealed to this phone's old keys can't be opened after a restore.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        NoPersonalizedLearning {
                            OutlinedTextField(
                                value = restorePassword,
                                onValueChange = { restorePassword = it; restoreError = null },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                label = { Text("Backup password") },
                                visualTransformation = if (showRestorePassword) VisualTransformation.None else PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                                trailingIcon = {
                                    TextButton(
                                        onClick = { showRestorePassword = !showRestorePassword },
                                        modifier = Modifier.heightIn(min = 48.dp)
                                    ) {
                                        Text(
                                            stringResource(if (showRestorePassword) R.string.c3_password_hide else R.string.c3_password_show)
                                        )
                                    }
                                },
                                isError = restoreError != null,
                                supportingText = { restoreError?.let { Text(it) } }
                            )
                        }
                    }
                },
                confirmButton = {
                    TextButton(enabled = !busy && restorePassword.isNotEmpty(), onClick = {
                        busy = true
                        restoreError = null
                        val pw = restorePassword
                        val hadUnreadable = restoreConfirmedOverUnreadable || FeedAccount.state.value.walletUnreadable
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { PortableBackup.decrypt(pendingRestore, pw) }
                            when (res) {
                                is PortableBackup.RestoreResult.Ok -> {
                                    val saved = withContext(Dispatchers.IO + NonCancellable) {
                                        FeedAccount.restoreBackup(context, res, confirmedOverUnreadable = hadUnreadable)
                                    }
                                    restorePassword = ""
                                    busy = false
                                    if (saved) {
                                        restoreBlob = null
                                        restoreConfirmedOverUnreadable = false
                                        onRestored()
                                    } else if (hadUnreadable && !FeedAccount.state.value.walletUnreadable && FeedAccount.state.value.hasAccount) {
                                        restoreError = "Existing wallet became readable. Save a backup before restoring."
                                    } else {
                                        restoreError = "Could not store restored keys on this phone."
                                    }
                                }
                                PortableBackup.RestoreResult.WrongPassword -> {
                                    busy = false
                                    restoreError = "Wrong password"
                                }
                                PortableBackup.RestoreResult.InvalidFile -> {
                                    busy = false
                                    restoreError = "Not a valid backup file."
                                }
                            }
                        }
                    }) { Text(if (busy) "Restoring…" else "Restore") }
                },
                dismissButton = {
                    TextButton(enabled = !busy, onClick = {
                        restorePassword = ""
                        restoreBlob = null
                        restoreConfirmedOverUnreadable = false
                    }) { Text("Cancel") }
                }
            )
        }

        return {
            if (!busy && !checkingRestoreWarning) {
                val accountState = FeedAccount.state.value
                when {
                    accountState.walletUnreadable -> confirmRestoreOverUnreadable = true
                    !accountState.hasAccount -> {
                        restoreConfirmedOverUnreadable = false
                        openBackupLauncher.launch(arrayOf("*/*"))
                    }
                    else -> checkingRestoreWarning = true
                }
            }
        }
    }
}
