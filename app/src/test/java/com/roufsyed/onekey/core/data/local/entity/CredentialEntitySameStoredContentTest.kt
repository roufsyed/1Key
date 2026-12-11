package com.roufsyed.onekey.core.data.local.entity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * [sameStoredContent] decides whether a conditional save may write, so it has
 * to see a change in any column. Each test changes exactly one stored value.
 * The two guard tests fail when a property is added to an entity without a
 * case here, which is the reminder to compare it in [sameStoredContent] too.
 */
class CredentialEntitySameStoredContentTest {

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private val field = CustomFieldEntity(
        key = "",
        keyEncrypted = bytes(1, 2),
        keyIv = bytes(3, 4),
        valueEncrypted = bytes(5, 6),
        iv = bytes(7, 8),
        isSensitive = true,
    )

    private val row = CredentialEntity(
        id = "c1",
        title = "",
        titleEncrypted = bytes(10),
        ivTitle = bytes(11),
        usernameEncrypted = bytes(12),
        passwordEncrypted = bytes(13),
        url = "",
        urlEncrypted = bytes(14),
        ivUrl = bytes(15),
        notesEncrypted = bytes(16),
        totpSecretEncrypted = bytes(17),
        tags = listOf("work"),
        customFields = listOf(field),
        createdAt = 100L,
        updatedAt = 200L,
        accessedAt = 300L,
        importedAt = 400L,
        ivUsername = bytes(18),
        ivPassword = bytes(19),
        ivNotes = bytes(20),
        ivTotp = bytes(21),
        isFavorite = false,
        type = "LOGIN",
        deletedAt = null,
        otpType = "TOTP",
        totpAlgorithm = "SHA1",
        totpDigits = 6,
        totpPeriod = 30L,
        hotpCounter = null,
        cipherVersion = 2,
        cardTheme = "GRAPHITE",
    )

    /** One changed column per entry, keyed by the property name. */
    private val oneColumnChanged: Map<String, (CredentialEntity) -> CredentialEntity> = mapOf(
        "id" to { it.copy(id = "c2") },
        "title" to { it.copy(title = "Bank") },
        "titleEncrypted" to { it.copy(titleEncrypted = bytes(99)) },
        "ivTitle" to { it.copy(ivTitle = null) },
        "usernameEncrypted" to { it.copy(usernameEncrypted = bytes(99)) },
        "passwordEncrypted" to { it.copy(passwordEncrypted = bytes(99)) },
        "url" to { it.copy(url = "example.com") },
        "urlEncrypted" to { it.copy(urlEncrypted = bytes(99)) },
        "ivUrl" to { it.copy(ivUrl = bytes(99)) },
        "notesEncrypted" to { it.copy(notesEncrypted = bytes(99)) },
        "totpSecretEncrypted" to { it.copy(totpSecretEncrypted = null) },
        "tags" to { it.copy(tags = listOf("work", "home")) },
        "customFields" to { it.copy(customFields = emptyList()) },
        "createdAt" to { it.copy(createdAt = 101L) },
        "updatedAt" to { it.copy(updatedAt = 201L) },
        "accessedAt" to { it.copy(accessedAt = 301L) },
        "importedAt" to { it.copy(importedAt = null) },
        "ivUsername" to { it.copy(ivUsername = bytes(99)) },
        "ivPassword" to { it.copy(ivPassword = bytes(99)) },
        "ivNotes" to { it.copy(ivNotes = bytes(99)) },
        "ivTotp" to { it.copy(ivTotp = bytes(99)) },
        "isFavorite" to { it.copy(isFavorite = true) },
        "type" to { it.copy(type = "SECURE_NOTE") },
        "deletedAt" to { it.copy(deletedAt = 500L) },
        "otpType" to { it.copy(otpType = "HOTP") },
        "totpAlgorithm" to { it.copy(totpAlgorithm = "SHA256") },
        "totpDigits" to { it.copy(totpDigits = 8) },
        "totpPeriod" to { it.copy(totpPeriod = 60L) },
        "hotpCounter" to { it.copy(hotpCounter = 1L) },
        "cipherVersion" to { it.copy(cipherVersion = 1) },
        "cardTheme" to { it.copy(cardTheme = "MIDNIGHT") },
    )

    private val oneFieldPropertyChanged: Map<String, (CustomFieldEntity) -> CustomFieldEntity> = mapOf(
        "key" to { it.copy(key = "PIN") },
        "keyEncrypted" to { it.copy(keyEncrypted = bytes(99)) },
        "keyIv" to { it.copy(keyIv = null) },
        "valueEncrypted" to { it.copy(valueEncrypted = bytes(99)) },
        "iv" to { it.copy(iv = bytes(99)) },
        "isSensitive" to { it.copy(isSensitive = false) },
    )

    @Test
    fun the_same_values_in_new_arrays_count_as_the_same_row() {
        val sameValues = row.copy(
            titleEncrypted = bytes(10),
            usernameEncrypted = bytes(12),
            ivTotp = bytes(21),
            tags = listOf("work"),
            customFields = listOf(field.copy(keyEncrypted = bytes(1, 2), iv = bytes(7, 8))),
        )

        assertTrue(row.sameStoredContent(sameValues))
        assertTrue(sameValues.sameStoredContent(row))
    }

    @Test
    fun a_change_in_any_one_column_is_seen() {
        oneColumnChanged.forEach { (name, change) ->
            val changed = change(row)
            assertFalse("a change in $name was missed", row.sameStoredContent(changed))
            assertFalse("a change in $name was missed the other way round", changed.sameStoredContent(row))
        }
    }

    @Test
    fun a_change_in_any_one_custom_field_property_is_seen() {
        oneFieldPropertyChanged.forEach { (name, change) ->
            val changed = row.copy(customFields = listOf(change(field)))
            assertFalse("a change in the custom field's $name was missed", row.sameStoredContent(changed))
        }
    }

    @Test
    fun an_extra_or_reordered_custom_field_is_seen() {
        val second = field.copy(valueEncrypted = bytes(42))
        val two = row.copy(customFields = listOf(field, second))

        assertFalse(row.sameStoredContent(two))
        assertFalse(two.sameStoredContent(row.copy(customFields = listOf(second, field))))
    }

    @Test
    fun every_entity_property_has_a_case_here() {
        assertEquals(storedProperties(CredentialEntity::class.java), oneColumnChanged.keys)
    }

    @Test
    fun every_custom_field_property_has_a_case_here() {
        assertEquals(storedProperties(CustomFieldEntity::class.java), oneFieldPropertyChanged.keys)
    }

    private fun storedProperties(type: Class<*>): Set<String> =
        type.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .map { it.name }
            .toSet()
}
