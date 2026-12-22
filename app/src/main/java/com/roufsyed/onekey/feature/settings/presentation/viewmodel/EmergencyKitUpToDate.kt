package com.roufsyed.onekey.feature.settings.presentation.viewmodel

/**
 * The generation of a Secret Key that a set-up or an Enable put in place. Both set-ups install
 * generation 1, and an Enable counts up from 0, which stands for no Secret Key (Disable removes
 * the generation). Each Rotate counts the generation in use up by one
 * ([com.roufsyed.onekey.core.security.SP_SK_ACTIVE_ALIAS_VERSION]).
 */
private const val FIRST_SECRET_KEY_VERSION = 1

/**
 * Whether the Emergency Kit saved last on this device holds the Secret Key in use, from what the
 * auth store keeps: [generationDateMs], the time that Secret Key took effect, [lastKitDownloadAtMs],
 * the time a kit was last saved on this device, and [secretKeyVersion], the generation of the
 * Secret Key in use ([com.roufsyed.onekey.core.security.SecretKeyKeystoreWrapper.activeVersion]).
 * A kit holds the Secret Key that is in use when it is saved.
 *
 * With a time, the kit is up to date when it was saved at or after that time. The sign-up and
 * Settings' Enable and Rotate store the time of their new Secret Key and remove the time of the
 * kit, and a restore, Disable and "Delete vault" remove both.
 *
 * Without a time, the kit is up to date only while the Secret Key in use is of the first
 * generation, the one a set-up or an Enable put in place. A restore stores no time, because its
 * Secret Key was made before the backup, at a time this device does not know, and the sign-up of
 * older versions stored none. A vault also keeps the times it had when a change of its Secret
 * Key did not save them: a change saves them in a save of its own once the Secret Key changed,
 * which older versions skipped when a lock closed the Secret Key screen meanwhile, and which can
 * still fail or be cut short when the process ends. In a vault without a time, no kit counts
 * after such a Rotate until a Rotate stores a time again, a kit saved after it included: without
 * a time, that kit cannot be told from one saved before the Rotate. Two such cases go unseen: a
 * Rotate that did not save its time in a vault that had one, and an Enable that did not save its
 * times after a Disable that did not save its own.
 */
internal fun isEmergencyKitUpToDate(
    generationDateMs: Long?,
    lastKitDownloadAtMs: Long?,
    secretKeyVersion: Int,
): Boolean = when {
    lastKitDownloadAtMs == null -> false
    generationDateMs != null -> lastKitDownloadAtMs >= generationDateMs
    else -> secretKeyVersion == FIRST_SECRET_KEY_VERSION
}
