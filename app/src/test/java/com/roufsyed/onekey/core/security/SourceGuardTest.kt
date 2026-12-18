package com.roufsyed.onekey.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Scans the app's sources, main and both flavours, for code that could write the auth
 * store without [AuthStoreGuard], which undoes a failed save in memory. A file that
 * injects the store (`@Named("auth")`) may not start a SharedPreferences edit in any
 * form, whatever the receiver, because the store can be passed on under another name;
 * the guard's own file is the one exception. No other file may open the store by its
 * file name. It also scans the encrypted export and the Emergency Kit's view model for a
 * read of the Secret Key holder other than withBytesOrNull (see
 * [encryptedExportReadsTheSecretKeyHolderOnce] and [emergencyKitReadsTheSecretKeyHolderOnce]).
 * A plain JVM test: unit tests run in the app module's directory, and from the project
 * directory the sources are under app/. Comments are left out of the scan, so a comment
 * that names a call is not taken for the call.
 */
class SourceGuardTest {

    @Test fun noAuthPrefsEditOutsideGuard() {
        val sources = appSources()
        val consumers = sources.filter { AUTH_QUALIFIER.containsMatchIn(it.code) }
        val found = consumers.map { it.path }.toSet()
        assertTrue("Auth store consumers not found: ${KNOWN_CONSUMERS - found}", found.containsAll(KNOWN_CONSUMERS))

        val problems = mutableListOf<String>()
        for (source in consumers) {
            if (source.path == GUARD) continue
            for ((rule, what) in EDIT_RULES) {
                if (rule.containsMatchIn(source.code)) problems += "${source.path}: $what"
            }
        }
        // Opening the store by its file name would get around the qualifier.
        val openers = sources.filter { STORE_NAME.containsMatchIn(it.code) }.map { it.path }
        if (openers != listOf(PROVIDER)) problems += "The store is opened by name in $openers"

        assertEquals("Auth store writes outside AuthStoreGuard", emptyList<String>(), problems)
    }

    /**
     * The encrypted export reads the Secret Key holder once, with withBytesOrNull, which
     * reports an empty holder as null. A separate isPresent() check, or a withBytes call,
     * which throws its own "Secret Key is not loaded" for an empty holder, would let a
     * clear() between the check and the use show that text to the user (edge case 56 of
     * the password-locked key plan). No behavioural test can put a clear() there: the
     * holder is a final class whose read is a final AtomicReference.get().
     */
    @Test fun encryptedExportReadsTheSecretKeyHolderOnce() {
        assertEquals(
            "How $EXPORTER reads the Secret Key holder",
            emptyList<String>(),
            holderReadProblems(EXPORTER),
        )
    }

    /**
     * The Emergency Kit's view model reads the Secret Key holder the same way, once each
     * time it needs the Secret Key: to show it on the save prompt, and to render the kit.
     * With a separate isPresent() check before a withBytes call, a
     * clear() between the two would make a save fail with withBytes's own "Secret Key is
     * not loaded" rather than the text the user should see (edge case 56 of the
     * password-locked key plan). As above, no behavioural test can put a clear() there.
     */
    @Test fun emergencyKitReadsTheSecretKeyHolderOnce() {
        assertEquals(
            "How $KIT_VIEW_MODEL reads the Secret Key holder",
            emptyList<String>(),
            holderReadProblems(KIT_VIEW_MODEL),
        )
    }

    private class Source(val path: String, val code: String)

    /**
     * The ways the source file at [path] reads the Secret Key holder other than with
     * withBytesOrNull, or "no withBytesOrNull read" when it never reads it that way.
     */
    private fun holderReadProblems(path: String): List<String> {
        val code = appSources().firstOrNull { it.path == path }?.code
            ?: error("$path not found")
        val problems = OTHER_HOLDER_READS.filter { (rule, _) -> rule.containsMatchIn(code) }
            .map { (_, what) -> what }
            .toMutableList()
        if (!WITH_BYTES_OR_NULL.containsMatchIn(code)) problems += "no withBytesOrNull read"
        return problems
    }

    /**
     * Every source file of [SOURCE_SETS], by its path under the src directory (for example
     * main/java/com/...), with comments left out.
     */
    private fun appSources(): List<Source> {
        val src = listOf(File("src"), File("app/src"))
            .firstOrNull { File(it, "main/java/com/roufsyed/onekey").isDirectory }
            ?: error("Main sources not found from ${File("").absolutePath}")
        return SOURCE_SETS.flatMap { set ->
            val root = File(src, "$set/java")
            val files = root.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
            assertTrue("No source files found under ${root.absolutePath}", files.isNotEmpty())
            files.map { file ->
                val code = withoutComments(file.readText(), nestedBlockComments = file.extension == "kt")
                Source(file.relativeTo(src).invariantSeparatorsPath, code)
            }
        }
    }

    /**
     * [source] with its comments left out. String and character literals are kept whole,
     * so a "//" inside one does not start a comment. String templates are not parsed: the
     * quotes inside one come in pairs, so the scan is back in step once it ends.
     */
    private fun withoutComments(source: String, nestedBlockComments: Boolean): String {
        val code = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            when {
                source.startsWith("//", i) -> {
                    val end = source.indexOf('\n', i)
                    i = if (end < 0) source.length else end
                }
                source.startsWith("/*", i) -> {
                    var depth = 0
                    do {
                        when {
                            source.startsWith("/*", i) && (depth == 0 || nestedBlockComments) -> {
                                depth++
                                i += 2
                            }
                            source.startsWith("*/", i) -> {
                                depth--
                                i += 2
                            }
                            else -> i++
                        }
                    } while (depth > 0 && i < source.length)
                    code.append(' ')
                }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3)
                    val stop = if (end < 0) source.length else end + 3
                    code.append(source, i, stop)
                    i = stop
                }
                source[i] == '"' || source[i] == '\'' -> {
                    val quote = source[i]
                    var j = i + 1
                    while (j < source.length && source[j] != quote && source[j] != '\n') {
                        j += if (source[j] == '\\') 2 else 1
                    }
                    val stop = minOf(j + 1, source.length)
                    code.append(source, i, stop)
                    i = stop
                }
                else -> {
                    code.append(source[i])
                    i++
                }
            }
        }
        return code.toString()
    }

    private companion object {
        /** The source sets compiled into the app: main and the full and fdroid flavours. */
        val SOURCE_SETS = listOf("main", "full", "fdroid")

        const val GUARD = "main/java/com/roufsyed/onekey/core/security/AuthStoreGuard.kt"
        const val PROVIDER = "main/java/com/roufsyed/onekey/core/di/EncryptedAuthPrefsModule.kt"

        /** Files that must be found to inject the auth store, or the scan is broken. */
        val KNOWN_CONSUMERS = setOf(
            GUARD,
            PROVIDER,
            "main/java/com/roufsyed/onekey/core/data/repository/AuthRepositoryImpl.kt",
            "main/java/com/roufsyed/onekey/core/security/KdfMigrator.kt",
            "main/java/com/roufsyed/onekey/core/security/SecretKeyKeystoreWrapper.kt",
            "main/java/com/roufsyed/onekey/feature/settings/presentation/viewmodel/SecretKeySettingsViewModel.kt",
            "main/java/com/roufsyed/onekey/feature/settings/presentation/viewmodel/SettingsViewModel.kt",
        )

        /** The qualifier of the auth store, with or without a use-site target. */
        val AUTH_QUALIFIER = Regex("""@(?:\w+:)?Named\(\s*(?:value\s*=\s*)?"auth"\s*\)""")

        /**
         * Each way to start a SharedPreferences edit. DataStore's edit is called with a
         * lambda and no parentheses, as in dataStore.edit { }, so the first rule leaves it.
         */
        val EDIT_RULES = listOf(
            Regex("""\.\s*edit\s*\(|::\s*edit\b""") to "an edit() call or reference",
            Regex("""(?<![\w.])edit\s*[({]""") to "an edit call with no receiver, such as inside with(authPrefs)",
            Regex("""\bimport\s+androidx\.core\.content\.edit\b""") to "imports the edit { } extension",
            Regex("""SharedPreferences\s*\.\s*Editor\b""") to "uses SharedPreferences.Editor",
        )

        val STORE_NAME = Regex("\"onekey_auth\"")

        const val EXPORTER = "main/java/com/roufsyed/onekey/feature/importexport/domain/VaultExporterImpl.kt"

        const val KIT_VIEW_MODEL =
            "main/java/com/roufsyed/onekey/feature/settings/presentation/viewmodel/SecretKeySettingsViewModel.kt"

        /** The one way the encrypted export and the Emergency Kit read the Secret Key holder. */
        val WITH_BYTES_OR_NULL = Regex("""\.\s*withBytesOrNull\b""")

        /** The other reads of the Secret Key holder, which those two must not make. */
        val OTHER_HOLDER_READS = listOf(
            Regex("""\bisPresent\s*\(""") to "an isPresent() check",
            Regex("""\bwithBytes\b""") to "a withBytes call, which throws when the holder is empty",
        )
    }
}
