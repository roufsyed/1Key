package com.roufsyed.onekey.core.data.repository

import androidx.datastore.preferences.core.booleanPreferencesKey

/**
 * Whether biometric unlock is on: a key of the "onekey_prefs" DataStore. AppPreferencesRepositoryImpl
 * reads and saves it for Settings and the Lock screen. AuthRepositoryImpl reads it too, as one of
 * the two quick unlock settings that decide whether a master-password unlock may make a quick copy
 * of the vault key.
 */
internal val KEY_BIOMETRIC_ENABLED = booleanPreferencesKey("biometric_enabled")
