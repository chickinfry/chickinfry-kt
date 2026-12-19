package com.chickinfry

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DependencyAuditWorkflowTest {
    @Test
    fun sbomJobDoesNotUploadWorkflowArtifact() {
        val root = generateSequence(File(System.getProperty("user.dir")).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "settings.gradle.kts").isFile }
            ?: return
        val workflow = File(root, ".github/workflows/dependency-audit.yml")
        if (!workflow.isFile) return

        val content = workflow.readText(Charsets.UTF_8).replace("\r\n", "\n")
        assertFalse(content.contains("actions/upload-artifact@"))
        assertFalse(content.contains("workflow artifact"))
        assertFalse(content.contains("gh release create"))

        val sbomSection = content.substringAfter("\n  sbom:\n", missingDelimiterValue = "")
        assertTrue(sbomSection.contains("if: github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')"))
        assertTrue(sbomSection.contains("permissions:\n      contents: write"))
        assertTrue(sbomSection.contains("gh release upload \"\$GITHUB_REF_NAME\" \"sbom/\$GITHUB_REF_NAME.spdx.json\" --clobber"))
    }
}
