package app.kyrn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackupExclusionContractTest {
    private val resourcesDirectory = File("src/main/res")
    private val manifest = File("src/main/AndroidManifest.xml")

    private val allDomains = setOf(
        "root",
        "file",
        "database",
        "sharedpref",
        "external",
        "device_root",
        "device_file",
        "device_database",
        "device_sharedpref"
    )

    private fun rulesFile(name: String) = File(resourcesDirectory, "xml/$name").readText()

    private fun excludedDomains(xml: String, section: String?): Set<String> {
        val scope = if (section == null) {
            xml
        } else {
            Regex("""<$section[^>]*>(.*?)</$section>""", RegexOption.DOT_MATCHES_ALL)
                .find(xml)
                ?.groupValues
                ?.get(1)
                ?: fail("missing <$section> section")
        }
        return Regex("""<exclude\s+domain="([^"]+)"\s+path="\."\s*/>""")
            .findAll(scope)
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun fail(message: String): Nothing = throw AssertionError(message)

    @Test
    fun `cloud backup excludes every storage domain`() {
        assertEquals(
            allDomains,
            excludedDomains(rulesFile("data_extraction_rules.xml"), "cloud-backup")
        )
    }

    @Test
    fun `device to device transfer excludes every storage domain`() {
        assertEquals(
            allDomains,
            excludedDomains(rulesFile("data_extraction_rules.xml"), "device-transfer")
        )
    }

    @Test
    fun `legacy auto backup rules exclude every storage domain`() {
        assertEquals(allDomains, excludedDomains(rulesFile("backup_rules.xml"), null))
    }

    @Test
    fun `no rule opts any path back in`() {
        for (name in listOf("data_extraction_rules.xml", "backup_rules.xml")) {
            assertFalse(
                "$name must not re-include anything",
                rulesFile(name).contains("<include")
            )
        }
    }

    @Test
    fun `the manifest still disables backup and points at both rule files`() {
        val text = manifest.readText()
        assertTrue(text.contains("""android:allowBackup="false""""))
        assertTrue(text.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        assertTrue(text.contains("""android:fullBackupContent="@xml/backup_rules""""))
    }
}
