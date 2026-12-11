package com.roufsyed.onekey.core.domain.model

import androidx.compose.runtime.Immutable

@Immutable
data class CredentialHistoryEntry(
    val id: String,
    val credentialId: String,
    val title: String,
    val username: String,
    val password: String,
    val url: String,
    val modifiedAt: Long,
) {
    companion object {
        /** History rows kept per entry: every write trims to the newest this many by date. */
        const val MAX_PER_ENTRY = 20
    }
}
