package com.roufsyed.onekey.feature.settings.presentation.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The screens with the texts about the copies of the vault key (Group B of section 9 of the
 * password-locked key plan), and the settings search index, which repeats the text of the Remove
 * PIN row, hold no em dash, no en dash and no section sign: the app's texts use a plain hyphen and
 * spell out the word section. Each source file is read whole, so its comments count too, and a
 * Kotlin escape of one of those characters counts as the character.
 */
class PasswordCopyTextsCharacterTest {

    @Test fun the_files_hold_no_em_dash_en_dash_or_section_sign() {
        // From the module directory, where Gradle runs the unit tests, or from the project directory.
        val src = listOf(File("src"), File("app/src"))
            .firstOrNull { File(it, "main/java/com/roufsyed/onekey").isDirectory }
            ?: error("Main sources not found from ${File("").absolutePath}")
        val found = FILES.flatMap { path ->
            val file = File(src, "main/java/com/roufsyed/onekey/$path")
            assertTrue("No file ${file.absolutePath}", file.isFile)
            file.readLines().withIndex().flatMap { (index, line) ->
                val characters = line.filter { it in BANNED }.map { "U+%04X".format(it.code) }
                val escapes = BANNED_ESCAPE.findAll(line).map { it.value }.toList()
                (characters + escapes).map { "$path:${index + 1}: $it" }
            }
        }
        assertEquals("Banned characters", emptyList<String>(), found)
    }

    private companion object {
        val FILES = listOf(
            "feature/settings/presentation/screen/SettingsSecurityScreen.kt",
            "feature/auth/presentation/screen/ChangePasswordScreen.kt",
            "feature/settings/presentation/screen/SettingsFaqScreen.kt",
            "feature/settings/presentation/screen/SettingsPrivacyPolicyScreen.kt",
            "feature/settings/presentation/viewmodel/SettingsSearchIndex.kt",
        )

        /** The em dash, the en dash and the section sign. */
        val BANNED = setOf('\u2014', '\u2013', '\u00A7')

        /** The same three as Kotlin escapes in the source, which show as the characters themselves. */
        val BANNED_ESCAPE = Regex("""\\u(2014|2013|00A7)""", RegexOption.IGNORE_CASE)
    }
}
