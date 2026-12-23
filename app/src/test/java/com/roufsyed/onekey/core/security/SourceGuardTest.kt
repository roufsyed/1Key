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
 * And it scans the navigation graph, which needs Hilt and so runs in no JVM test, for a pop that
 * could take the Lock screen away (see [aScreenAsksWhetherItIsOnTopBeforeItPops]), for the
 * parts of the Lock screen's rules that it has to put in place (see
 * [theNavigationGraphPutsTheLockScreenRulesInPlace]), and for the ways to the Secret Key scanner
 * (see [theSecretKeyScannerOpensOnlyThroughOpenSecretKeyScanner]). And it scans the vault key
 * holder for how it compares a key with the key it holds, and VaultKeyCopies for how it compares a
 * new copy's key with the vault key, whose timing no test can measure (see
 * [theHeldKeyComparisonNeverStopsAtTheFirstDifference] and
 * [theNewCopyComparisonNeverStopsAtTheFirstDifference]).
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

    /**
     * In OneKeyNavGraph, a screen that closes calls popIfOnTop, or asks isOnTop itself right before
     * a popBackStack(). Without the question, a pop that comes after a lock would take the Lock
     * screen away, whether it follows finished work or a tap. LockScreenRedirectTest shows what
     * such a late pop does.
     */
    @Test fun aScreenAsksWhetherItIsOnTopBeforeItPops() {
        val code = codeOf(NAV_GRAPH)
        val starts = CALLBACK_OR_DESTINATION.findAll(code).toList()
        val asking = mutableListOf<String>()
        val plain = mutableListOf<String>()
        var afterLastPop = 0
        for (pop in POP.findAll(code)) {
            val start = starts.last { it.range.last < pop.range.first }
            // A question counts only in the callback that asks it, and only for its first pop.
            val before = code.substring(maxOf(afterLastPop, start.range.last), pop.range.first)
            val name = start.groupValues[1].ifEmpty { "a destination's own code" }
            (if (ASKS_ON_TOP.containsMatchIn(before)) asking else plain) += name
            afterLastPop = pop.range.last + 1
        }
        assertTrue("Pops that ask not found: ${ASKING_CALLBACKS - asking}", asking.containsAll(ASKING_CALLBACKS))
        assertEquals("Pops that do not ask whether the screen is on top", emptyList<String>(), plain)
    }

    /**
     * What OneKeyNavGraph puts in place for the Lock screen, which the tests of the parts cannot
     * tell: the redirect, with the vault itself, the sign-up's own state and the stored setting
     * rather than their copies; Back on the Lock screen, and where its unlock goes; and the
     * sign-up's view model, which has to be the one that the redirect asks.
     */
    @Test fun theNavigationGraphPutsTheLockScreenRulesInPlace() {
        val code = codeOf(NAV_GRAPH)
        assertInThisOrder(
            "The redirect", code,
            "LockScreenRedirect(",
            "vaultOpen = appViewModel.vaultOpen",
            "vaultExists = appViewModel.vaultExists",
            "signUpState = { onboarding ->",
            "ViewModelProvider(onboarding, HiltViewModelFactory(context, onboarding))[AuthViewModel::class.java].state",
            "keepBackStack = appViewModel::keepsScreensOnLock",
            "NavHost(",
        )
        assertInThisOrder(
            "The Lock screen", destination(code, "Screen.Lock.route"),
            "LockScreenBackHandler(navController",
            "moveTaskToBack(true)",
            "LockScreen(",
            "onUnlocked = { navController.leaveLockScreen(keepBackStack = restoreLastScreenOnUnlock) }",
        )
        assertInThisOrder(
            "Onboarding", destination(code, "Screen.Onboarding.route"),
            "val vm = hiltViewModel<AuthViewModel>()",
            "OnboardingScreen(",
            "viewModel = vm,",
        )
    }

    /**
     * Both dialogs that ask for the Secret Key, in the sign-up's restore and in Backup's import, open
     * the scanner with openSecretKeyScanner and their own screen's entry, so it opens only while that
     * screen is on top, and no other code goes to the scanner. Two scanners over the sign-up ended on
     * a Lock screen with no vault behind it; LockScreenRedirectTest and OnboardingScreenTest show what
     * a second request does instead.
     */
    @Test fun theSecretKeyScannerOpensOnlyThroughOpenSecretKeyScanner() {
        val code = codeOf(NAV_GRAPH)
        for (route in listOf("Screen.Onboarding.route", "Screen.Backup.route")) {
            assertInThisOrder(
                route, destination(code, route),
                "onScanEmergencyKitQr = { navController.openSecretKeyScanner(backStackEntry) }",
            )
        }
        val ways = appSources().flatMap { source -> TO_THE_SCANNER.findAll(source.code).map { source.path } }
        assertEquals("Code that goes to the scanner", listOf(NAV_GRAPH), ways)
        val opener = code.substringAfter("fun NavController.openSecretKeyScanner(", "").substringBefore("\n}")
        assertTrue("openSecretKeyScanner goes to the scanner", TO_THE_SCANNER.containsMatchIn(opener))
    }

    /**
     * VaultKeyHolder compares a stored copy of the vault key with the key it holds in a time that
     * depends on their lengths only, so the time does not tell how many of the first bytes match.
     * No test can measure that time, so this pins how the comparison is written: compareWithHeldKey
     * goes through constantTimeEquals and reads no byte of a key itself, constantTimeEquals's one
     * loop collects each difference with `or` and has no way out before its last index, and neither
     * of the two calls a library comparison, most of which stop at the first difference. A rewrite
     * that these rules do not recognise could still stop early, so the rules complement a review of
     * that code; they do not replace it. VaultKeyHolderCompareTest checks what the comparison
     * answers.
     */
    @Test fun theHeldKeyComparisonNeverStopsAtTheFirstDifference() {
        val code = codeOf(VAULT_KEY_HOLDER)
        val compare = functionBody(code, "compareWithHeldKey")
        val equals = functionBody(code, "constantTimeEquals")
        val problems = mutableListOf<String>()
        if (!CALLS_CONSTANT_TIME_EQUALS.containsMatchIn(compare)) {
            problems += "compareWithHeldKey does not call constantTimeEquals"
        }
        // A byte read outside constantTimeEquals, such as a first byte compared before it runs,
        // could end the comparison early.
        if (READS_ONE_BYTE.containsMatchIn(compare)) {
            problems += "compareWithHeldKey reads a byte of a key itself"
        }
        for ((name, body) in listOf("compareWithHeldKey" to compare, "constantTimeEquals" to equals)) {
            for ((rule, what) in EARLY_EXIT_COMPARISONS) {
                if (rule.containsMatchIn(body)) problems += "$name: $what"
            }
        }
        val loops = FOR_LOOP.findAll(equals).toList()
        if (loops.size == 1) {
            val loop = blockFrom(equals, loops.single().range.last)
            if (LOOP_EXIT.containsMatchIn(loop)) {
                problems += "the loop of constantTimeEquals can end before its last index"
            }
            if (!COLLECTS_WITH_OR.containsMatchIn(loop)) {
                problems += "the loop of constantTimeEquals does not collect the differences with or"
            }
        } else {
            problems += "constantTimeEquals has ${loops.size} for loops, not 1"
        }
        assertEquals("How VaultKeyHolder compares a key with the key it holds", emptyList<String>(), problems)
    }

    /**
     * VaultKeyCopies.sameKey, with which a new copy of the vault key proves that it opens to the
     * vault key, compares the two the same way: through constantTimeEquals, whose loop
     * [theHeldKeyComparisonNeverStopsAtTheFirstDifference] pins, reading no byte of a key itself
     * and calling no library comparison. As there, no test can measure the time, and these rules
     * complement a review of that code. VaultKeyCopiesTest checks what sameKey answers.
     */
    @Test fun theNewCopyComparisonNeverStopsAtTheFirstDifference() {
        val compare = functionBody(codeOf(VAULT_KEY_COPIES), "sameKey")
        val problems = mutableListOf<String>()
        if (!CALLS_CONSTANT_TIME_EQUALS.containsMatchIn(compare)) {
            problems += "sameKey does not call constantTimeEquals"
        }
        if (READS_ONE_BYTE.containsMatchIn(compare)) {
            problems += "sameKey reads a byte of a key itself"
        }
        for ((rule, what) in EARLY_EXIT_COMPARISONS) {
            if (rule.containsMatchIn(compare)) problems += "sameKey: $what"
        }
        assertEquals("How VaultKeyCopies compares two keys", emptyList<String>(), problems)
    }

    private class Source(val path: String, val code: String)

    /** The body of the function [name] in [code], with the braces that open and close it. */
    private fun functionBody(code: String, name: String): String {
        val start = Regex("""\bfun\s+$name\s*\(""").find(code) ?: error("fun $name not found")
        return blockFrom(code, start.range.last)
    }

    /** The block that the first opening brace at or after [from] in [code] opens, with its braces. */
    private fun blockFrom(code: String, from: Int): String {
        val open = code.indexOf('{', from)
        check(open >= 0) { "No block after index $from" }
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return code.substring(open, i + 1)
            }
        }
        error("The block that opens at index $open is not closed")
    }

    private fun codeOf(path: String): String =
        appSources().firstOrNull { it.path == path }?.code ?: error("$path not found")

    /** The code of the destination at [route] in [graph], up to the next destination. */
    private fun destination(graph: String, route: String): String =
        graph.substringAfter("composable($route)", "").substringBefore("composable(")

    /** Fails unless every one of [parts] is in [code], each after the one before it. */
    private fun assertInThisOrder(what: String, code: String, vararg parts: String) {
        var from = 0
        for (part in parts) {
            val at = code.indexOf(part, from)
            assertTrue("$what: \"$part\" is missing, or is not where it belongs", at >= 0)
            from = at + part.length
        }
    }

    /**
     * The ways the source file at [path] reads the Secret Key holder other than with
     * withBytesOrNull, or "no withBytesOrNull read" when it never reads it that way.
     */
    private fun holderReadProblems(path: String): List<String> {
        val code = codeOf(path)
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

        const val NAV_GRAPH = "main/java/com/roufsyed/onekey/core/presentation/navigation/NavGraph.kt"

        /** The start of a callback, with its name, or of the next destination. */
        val CALLBACK_OR_DESTINATION = Regex("""\b(on[A-Z]\w*)\s*=\s*\{|\bcomposable\s*\(""")

        /** Every way to close a screen, as a call or a reference. */
        val POP = Regex("""\b(?:popBackStack|navigateUp)\b""")

        /** isOnTop, or the same question written out. popIfOnTop asks it too, but pops by itself. */
        val ASKS_ON_TOP = Regex("""\bisOnTop\s*\(|\bcurrentBackStackEntry\?\.id\s*==""")

        /** Callbacks that must be found to ask before a popBackStack(), or the scan is broken. */
        val ASKING_CALLBACKS = setOf("onSavedNew", "onClose", "onMoved", "onScanned", "onContinue")

        /** A navigation to the Secret Key scanner. */
        val TO_THE_SCANNER = Regex("""\bnavigate\s*\(\s*(?:route\s*=\s*)?Screen\s*\.\s*SecretKeyImportScanner\b""")

        const val VAULT_KEY_HOLDER = "main/java/com/roufsyed/onekey/core/security/VaultKeyHolder.kt"

        const val VAULT_KEY_COPIES = "main/java/com/roufsyed/onekey/core/security/VaultKeyCopies.kt"

        val CALLS_CONSTANT_TIME_EQUALS = Regex("""\bconstantTimeEquals\s*\(""")

        /** A read of one element of an array, as in `bytes[0]` or `bytes.get(0)`. */
        val READS_ONE_BYTE = Regex("""\[|\.\s*get\s*\(""")

        /**
         * Comparisons that the key comparisons scanned here must not make: each can stop at the
         * first difference, or, for MessageDigest.isEqual, was not checked on every API level that
         * 1Key runs on.
         */
        val EARLY_EXIT_COMPARISONS = listOf(
            Regex("""\bcontent(?:Deep)?Equals\b""") to "an array comparison (contentEquals)",
            Regex("""\bArrays\s*\.\s*equals\b|\bmismatch\s*\(""") to "java.util.Arrays.equals or mismatch",
            Regex("""\bisEqual\b""") to "MessageDigest.isEqual, whose timing on API 26 to 29 was not checked",
            Regex("""\.\s*equals\s*\(""") to "an equals() call",
            Regex("""\.\s*(?:all|any|none|first|firstOrNull|find|indexOfFirst|takeWhile|zip)\s*[({]""") to
                "a collection function that can stop early",
        )

        val FOR_LOOP = Regex("""\bfor\s*\(""")

        /** A way out of a loop before its last index. */
        val LOOP_EXIT = Regex("""\b(?:return|break|throw)\b""")

        /** A value that collects each difference, as in `difference = difference or (...)`. */
        val COLLECTS_WITH_OR = Regex("""\b(\w+)\s*=\s*\1\s+or\b""")
    }
}
