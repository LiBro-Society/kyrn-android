package app.kyrn.service

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.LocationManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import app.kyrn.identity.IdentityVault
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.VaultKekProvider
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.services.VerifiedAccountBindings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PermissionControllerTest {
    private lateinit var app: Application

    private class InMemoryKekProvider : VaultKekProvider {
        private val keys = HashMap<String, SecretKey>()
        override fun wrapDek(alias: String, dek: ByteArray, aad: ByteArray): ByteArray {
            val k = keys.getOrPut(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, k)
            cipher.updateAAD(aad)
            val iv = cipher.iv
            val ct = cipher.doFinal(dek)
            return byteArrayOf(iv.size.toByte()) + iv + ct
        }
        override fun unwrapDek(alias: String, wrappedDek: ByteArray, aad: ByteArray): ByteArray {
            val k = keys[alias] ?: throw java.security.GeneralSecurityException("missing")
            val ivLen = wrappedDek[0].toInt() and 0xFF
            val iv = wrappedDek.copyOfRange(1, 1 + ivLen)
            val ct = wrappedDek.copyOfRange(1 + ivLen, wrappedDek.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(ct)
        }
        override fun destroyKey(alias: String): Boolean {
            keys.remove(alias)
            return true
        }
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        VerifiedAccountBindings.resetForTest(
            IdentityVault(KeyStoreVault(app, IdentityVault.VAULT_NAME, InMemoryKekProvider()))
        )
    }

    @After
    fun tearDown() {
        VerifiedAccountBindings.resetForTest(null)
    }

    @Test
    fun `requiredBlePermissions splits API 29-30 vs API 31+`() {
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            PermissionController.requiredBlePermissions(Build.VERSION_CODES.Q)
        )
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            PermissionController.requiredBlePermissions(Build.VERSION_CODES.R)
        )
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            ),
            PermissionController.requiredBlePermissions(Build.VERSION_CODES.S)
        )
    }

    @Test
    fun `isLocationServiceSatisfied always true on API 31+ and checks LocationManager on API 29-30`() {
        val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadowLm = Shadows.shadowOf(lm)
        shadowLm.setLocationEnabled(false)

        assertTrue(PermissionController.isLocationServiceSatisfied(app, Build.VERSION_CODES.S))
        assertFalse(PermissionController.isLocationServiceSatisfied(app, Build.VERSION_CODES.Q))
        assertFalse(PermissionController.isLocationServiceSatisfied(app, Build.VERSION_CODES.R))

        shadowLm.setLocationEnabled(true)
        assertTrue(PermissionController.isLocationServiceSatisfied(app, Build.VERSION_CODES.Q))
    }

    @Test
    fun `KyrnNotifier clearAllForAccountReset rotates internal intent token`() {
        val before = KyrnNotifier.INTERNAL_INTENT_TOKEN
        KyrnNotifier.clearAllForAccountReset(app)
        val after = KyrnNotifier.INTERNAL_INTENT_TOKEN
        assertNotEquals("Internal intent token must rotate on account reset", before, after)
        assertFalse(KyrnNotifier.isValidInternalToken(before))
        assertTrue(KyrnNotifier.isValidInternalToken(after))
    }

    @Test
    fun `VerifiedAccountBindings and NostrIdentity reject fixed-seed malformed inputs cleanly`() {
        val rng = Random(0xB440_0003L)
        val validNoise = ByteArray(32) { (it + 11).toByte() }
        val (_, validPub) = NostrKeyCrypto.generateKeyPair()

        VerifiedAccountBindings.record(app, validNoise, "  $validPub  ")
        assertEquals(validPub, VerifiedAccountBindings.accountForNoiseKey(app, validNoise))

        val noise2 = ByteArray(32) { (it + 33).toByte() }
        VerifiedAccountBindings.record(app, noise2, "ff".repeat(32))
        assertNull(VerifiedAccountBindings.accountForNoiseKey(app, noise2))

        repeat(100) { i ->
            val len = rng.nextInt(140)
            val raw = buildString(len) {
                repeat(len) { append(rng.nextInt(128).toChar()) }
            }
            val badNoise = ByteArray(if (i % 2 == 0) 32 else rng.nextInt(64)) { rng.nextInt().toByte() }
            VerifiedAccountBindings.record(app, badNoise, raw)
            if (badNoise.size == 32 && !NostrKeyCrypto.isValidPublicKey(raw.trim().lowercase())) {
                assertNull(VerifiedAccountBindings.accountForNoiseKey(app, badNoise))
            }

            if (!NostrKeyCrypto.isValidPrivateKey(raw.trim().lowercase())) {
                val threw = try {
                    NostrIdentity.fromPrivateKey(raw)
                    false
                } catch (_: IllegalArgumentException) {
                    true
                }
                assertTrue("Malformed private key must throw IllegalArgumentException", threw)
            }
        }
    }
}
