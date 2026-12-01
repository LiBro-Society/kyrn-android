package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.crypto.EncryptionService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Wiping the account must remove the on-disk signing key store even when it can't be opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SigningKeyStoreWipeTest {

    @Test
    fun `deleteSecurePrefsFile removes the on-disk signing key store`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val file = java.io.File(context.applicationInfo.dataDir, "shared_prefs/bitchat_crypto_secure.xml")
        file.parentFile?.mkdirs()
        file.writeText("<map><string name=\"k\">encrypted-signing-key</string></map>")
        assertTrue(file.exists())

        // Used when only the in-memory fallback was open, so the disk copy must really go.
        assertTrue(EncryptionService.deleteSecurePrefsFile(context))
        assertFalse(file.exists())
        // Nothing left to delete still counts as cleared.
        assertTrue(EncryptionService.deleteSecurePrefsFile(context))
    }
}
