package com.bitchat.android.feed.ui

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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.OwnProfile
import com.bitchat.android.feed.OwnProfileLoad
import com.bitchat.android.feed.PortableBackup
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.feed.ProfileEdits
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.feed.ProfilePublisher
import com.bitchat.android.kaspa.KaspaPreferenceManager
import com.bitchat.android.kaspa.KaspaQr
import com.bitchat.android.shell.Overlay
import com.bitchat.android.shell.ShellNavigator
import com.bitchat.android.ui.ScannerView
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

object AccountScreens {

    // ------------------------------------------------- Welcome sheet helpers

    /** Creates and stores a new account off the main thread; true on success. */
    suspend fun createAccount(context: Context, overwriteUnreadable: Boolean): Boolean =
        withContext(Dispatchers.IO + NonCancellable) {
            FeedAccount.createNewAsync(context, overwriteUnreadable = overwriteUnreadable)
        }

    /**
     * Publishes the first profile (kind 0) of a brand-new account. A blank name is allowed: the
     * profile is then published without a name. A brand-new key has no older profile to protect,
     * so the base is empty; [ProfilePublisher] does the safe publish.
     */
    fun publishFirstProfile(context: Context, name: String, expectedPubkeyHex: String? = null) {
        ProfilePublisher.publishFirstProfileDetached(context, name, expectedPubkeyHex)
    }

    /** Text for a failed key check, or null when the key parsed. Never includes the key itself. */
    fun keyProblemText(problem: FeedKeys.Problem): String = when (problem) {
        FeedKeys.Problem.EMPTY -> "Paste your key first."
        FeedKeys.Problem.PUBLIC_KEY_GIVEN -> "That is a public key (npub). Paste the secret key that starts with nsec."
        FeedKeys.Problem.ENCRYPTED_KEY -> "Password-protected keys are not supported yet. Use the plain nsec key."
        FeedKeys.Problem.INVALID_KEY, FeedKeys.Problem.SECRET_KEY_GIVEN -> "That key is not valid."
        FeedKeys.Problem.NOT_A_KEY -> "That does not look like a key. It should start with nsec or be 64 letters and digits."
    }

    /**
     * Restore from a backup file: the existing flow unchanged (replace-unreadable-wallet confirm,
     * the money guard, the password dialog with the line about waiting offline messages).
     * Emits its dialogs where it is called and returns the function that starts the flow.
     */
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
        var restoreError by remember { mutableStateOf<String?>(null) }
        var checkingRestoreWarning by remember { mutableStateOf(false) }
        var restoreWalletWarning by remember { mutableStateOf<String?>(null) }
        var confirmRestoreOverUnreadable by remember { mutableStateOf(false) }
        // Remembered from the moment the user confirms "Replace unreadable wallet?", so a
        // background reload during file picking / password entry can't turn the restore into an
        // unguarded overwrite of keys that became readable meanwhile.
        // Saveable, because Android can recreate the activity while the external file picker is
        // open, and the picked file is then delivered to the recreated screen.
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
                    // With only the seed unreadable, a restore can also replace a readable account key.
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
            com.bitchat.android.kaspa.CheckingWalletDialog(onDismiss = { checkingRestoreWarning = false })
            LaunchedEffect(Unit) {
                val accountState = FeedAccount.state.value
                val walletWarning = com.bitchat.android.kaspa.KaspaWalletGuard.checkWarningBeforeOverwrite(
                    engine = com.bitchat.android.kaspa.KaspaWalletRuntime.engine(context),
                    walletBackedUp = accountState.walletBackedUp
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
            com.bitchat.android.kaspa.WalletBalanceWarningDialog(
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
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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
