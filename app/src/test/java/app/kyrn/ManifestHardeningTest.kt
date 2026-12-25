package app.kyrn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

class ManifestHardeningTest {
    private val sourceManifestFile = File("src/main/AndroidManifest.xml")
    private val mergedManifestCandidates = listOf(
        File("build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"),
        File("build/intermediates/merged_manifests/debug/processDebugMainManifest/AndroidManifest.xml")
    )

    private val androidNs = "http://schemas.android.com/apk/res/android"
    private val toolsNs = "http://schemas.android.com/tools"

    private val forbiddenPermissions = setOf(
        "android.permission.RECEIVE_BOOT_COMPLETED",
        "android.permission.ACCESS_WIFI_STATE",
        "android.permission.CHANGE_WIFI_STATE",
        "android.permission.CHANGE_WIFI_MULTICAST_STATE",
        "android.permission.ACCESS_LOCAL_NETWORK",
        "android.permission.CHANGE_NETWORK_STATE",
        "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        "android.permission.WAKE_LOCK"
    )

    private fun resolveMergedManifest(): File {
        val merged = mergedManifestCandidates.firstOrNull { it.isFile }
        assertNotNull(
            "AGP merged manifest must exist (ensure :app:processDebugManifest runs before testDebugUnitTest); checked ${mergedManifestCandidates.map { it.path }}",
            merged
        )
        return merged!!
    }

    private fun parseXml(file: File): Document {
        assertTrue("Manifest not found at ${file.absolutePath}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        return factory.newDocumentBuilder().parse(file).apply {
            documentElement.normalize()
        }
    }

    private fun Document.elementsByTag(tag: String): List<Element> {
        val nodes = getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun Element.androidAttr(name: String): String =
        getAttributeNS(androidNs, name)

    @Test
    fun `merged manifest bluetooth scan retains neverForLocation flag`() {
        for (file in listOf(sourceManifestFile, resolveMergedManifest())) {
            val doc = parseXml(file)
            val scanPerm = doc.elementsByTag("uses-permission")
                .find { it.androidAttr("name") == "android.permission.BLUETOOTH_SCAN" }
            assertNotNull("BLUETOOTH_SCAN permission must be declared in ${file.path}", scanPerm)
            assertEquals(
                "BLUETOOTH_SCAN must retain neverForLocation in ${file.path}",
                "neverForLocation",
                scanPerm!!.androidAttr("usesPermissionFlags")
            )
        }
    }

    @Test
    fun `merged manifest strips unused and library-contributed permissions and legacy bitchat entries`() {
        val mergedFile = resolveMergedManifest()
        for (file in listOf(sourceManifestFile, mergedFile)) {
            val raw = file.readText()
            assertFalse(
                "Manifest ${file.path} must not contain com.bitchat",
                raw.contains("com.bitchat", ignoreCase = true)
            )
            assertFalse(
                "Manifest ${file.path} must not contain BitchatAndroid theme or references",
                raw.contains("BitchatAndroid", ignoreCase = true)
            )
            assertFalse(
                "Manifest ${file.path} must not contain BootCompletedReceiver",
                raw.contains("BootCompletedReceiver", ignoreCase = true)
            )
        }

        val mergedDoc = parseXml(mergedFile)
        val mergedPermissions = mergedDoc.elementsByTag("uses-permission")
            .map { it.androidAttr("name") }
            .toSet()
        for (forbidden in forbiddenPermissions) {
            assertFalse(
                "Merged manifest must not declare $forbidden",
                forbidden in mergedPermissions
            )
        }

        val sourceDoc = parseXml(sourceManifestFile)
        for (el in sourceDoc.elementsByTag("uses-permission")) {
            val name = el.androidAttr("name")
            if (name in forbiddenPermissions) {
                assertEquals(
                    "Forbidden permission $name in source manifest must use tools:node=\"remove\"",
                    "remove",
                    el.getAttributeNS(toolsNs, "node")
                )
            }
        }
    }

    @Test
    fun `merged manifest registers core app components with expected hardening attributes`() {
        val doc = parseXml(resolveMergedManifest())

        val app = doc.elementsByTag("application").singleOrNull()
        assertNotNull("Expected single <application> element", app)
        assertEquals("app.kyrn.KyrnApp", app!!.androidAttr("name"))
        assertEquals("@style/Theme.Kyrn", app.androidAttr("theme"))
        assertEquals("false", app.androidAttr("allowBackup"))
        assertEquals("false", app.androidAttr("usesCleartextTraffic"))

        val activity = doc.elementsByTag("activity")
            .singleOrNull { it.androidAttr("name") == "app.kyrn.KyrnActivity" }
        assertNotNull("Expected app.kyrn.KyrnActivity", activity)
        assertEquals("true", activity!!.androidAttr("exported"))
        assertEquals("@style/Theme.Kyrn", activity.androidAttr("theme"))

        val service = doc.elementsByTag("service")
            .singleOrNull { it.androidAttr("name") == "app.kyrn.service.SyncForegroundService" }
        assertNotNull("Expected app.kyrn.service.SyncForegroundService", service)
        assertEquals("false", service!!.androidAttr("exported"))
        assertEquals("connectedDevice", service.androidAttr("foregroundServiceType"))

        val receiver = doc.elementsByTag("receiver")
            .singleOrNull { it.androidAttr("name") == "app.kyrn.service.NotifActionReceiver" }
        assertNotNull("Expected app.kyrn.service.NotifActionReceiver", receiver)
        assertEquals("false", receiver!!.androidAttr("exported"))
    }
}
