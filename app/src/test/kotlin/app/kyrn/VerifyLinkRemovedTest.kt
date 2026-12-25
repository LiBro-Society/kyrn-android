package app.kyrn

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VerifyLinkRemovedTest {
    private val link = Uri.parse(
        "bitchat://verify?v=1&noise=00&sign=00&nick=x&ts=1&nonce=AAAA&sig=00"
    )

    @Test
    fun noActivityOfOursOpensAVerifyLink() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val browsable = Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE)
        val plain = Intent(Intent.ACTION_VIEW, link)
        for (intent in listOf(browsable, plain)) {
            val ours = context.packageManager.queryIntentActivities(intent, 0)
                .filter { it.activityInfo.packageName == context.packageName }
            assertTrue("resolved to $ours", ours.isEmpty())
        }
    }

    @Test
    fun manifestHasNoBitchatSchemeFilter() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertFalse(Regex("""android:scheme\s*=\s*"bitchat"""").containsMatchIn(manifest))
        assertFalse(manifest.contains("android:host=\"verify\""))
    }

    @Test
    fun mainActivityIgnoresAVerifyLink() {
        assertTrue(KyrnActivity::class.java.declaredMethods.none { it.name.contains("Verification", ignoreCase = true) })
        val source = File("src/main/java/app/kyrn/KyrnActivity.kt").readText()
        for (gone in listOf("verifyScannedQR", "beginQRVerification", "showVerificationSheet", "\"verify\"", "bitchat")) {
            assertFalse("KyrnActivity still mentions $gone", source.contains(gone))
        }
    }
}
