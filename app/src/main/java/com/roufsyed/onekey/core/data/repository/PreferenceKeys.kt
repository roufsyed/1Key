package com.roufsyed.onekey.core.data.repository

import androidx.datastore.preferences.core.booleanPreferencesKey

/**
 * Whether biometric unlock is on: a key of the "onekey_prefs" DataStore. AppPreferencesRepositoryImpl
 * reads it for Settings and the Lock screen. AuthRepositoryImpl is its only writer: it saves it when
 * biometric unlock is turned on or off, and a reset clears it with the rest of the DataStore. It reads
 * it too, as one of the two quick unlock settings that decide whether a master-password unlock may
 * make a quick copy of the vault key.
 */
internal val KEY_BIOMETRIC_ENABLED = booleanPreferencesKey("biometric_enabled")
