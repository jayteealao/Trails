package com.jayteealao.trails.services.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Checked facts about the repository source: no file names the retired Gemini model, the
 * Firebase BoM is at least the version whose AI library serves the current models, and the
 * Gemini client sends no sampling setting (current models ignore them).
 *
 * The PR build runs every JVM test, so these hold for each change.
 */
class GeminiModelSourceTest {

    private val repoRoot: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "android").isDirectory && File(it, "warg").isDirectory }

    @Test
    fun noFileNamesTheRetiredModel() {
        // Built in two parts so this file never matches itself.
        val needle = "gemini-2" + ".5-flash"
        val offenders = sourceFiles()
            .filter { it.readText().contains(needle) }
            .map { it.relativeTo(repoRoot).invariantSeparatorsPath }
            .toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun firebaseBomIsAtLeast35_1_0() {
        val catalog = File(repoRoot, "android/gradle/libs.versions.toml").readText()
        val version = Regex("""(?m)^firebaseBom\s*=\s*"(\d+(?:\.\d+)*)"""").find(catalog)
            ?.groupValues?.get(1)
            ?: error("firebaseBom is not set in libs.versions.toml")
        assertTrue("firebaseBom $version is below 35.1.0", compareVersions(version, "35.1.0") >= 0)
    }

    @Test
    fun geminiClientSendsNoSamplingSetting() {
        val client = File(
            repoRoot,
            "android/app/src/main/java/com/jayteealao/trails/services/gemini/GeminiClient.kt",
        ).readText()
        val setting = Regex("""\b(temperature|topK|topP)\s*=""").find(client)
        assertEquals(null, setting?.value)
    }

    private fun sourceFiles(): Sequence<File> =
        repoRoot.walkTopDown()
            .onEnter { it == repoRoot || it.name !in SKIPPED_DIRECTORIES }
            .filter { it.isFile && it.extension in SCANNED_EXTENSIONS }

    private fun compareVersions(a: String, b: String): Int {
        val left = a.split('.').map { it.toInt() }
        val right = b.split('.').map { it.toInt() }
        for (i in 0 until maxOf(left.size, right.size)) {
            val diff = left.getOrElse(i) { 0 } - right.getOrElse(i) { 0 }
            if (diff != 0) return diff
        }
        return 0
    }

    private companion object {
        val SKIPPED_DIRECTORIES = setOf(
            ".git", ".gradle", "build", "node_modules", ".ai", ".scratch", ".idea",
        )
        val SCANNED_EXTENSIONS = setOf(
            "kt", "kts", "java", "toml", "xml", "ts", "js", "mjs", "json", "jsonc",
            "yaml", "yml", "md", "properties",
        )
    }
}
