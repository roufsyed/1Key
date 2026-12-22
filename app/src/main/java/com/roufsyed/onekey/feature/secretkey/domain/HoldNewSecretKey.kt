package com.roufsyed.onekey.feature.secretkey.domain

import com.roufsyed.onekey.core.security.SecretKeyHolder
import com.roufsyed.onekey.core.security.VaultKeyHolder

/**
 * Puts [newSk], the Secret Key that an enable or a rotate has just made active, into [holder],
 * but only while the vault is open. The holder serves the open vault: the Emergency Kit and the
 * encrypted export read the Secret Key from it. A change that ends after a lock leaves the
 * holder empty, as the lock left it, and the next unlock reads the new Secret Key from the
 * wrapped blob that the change saved.
 *
 * The auth repository's lock() clears the holder first and then marks the vault locked
 * ([VaultKeyHolder.isUnlocked] turns false). In each of these cases a lock ends with the holder
 * empty:
 *  - a lock that has marked the vault locked before the first check: nothing is put in;
 *  - one that marks it locked after the first check and before the second: the second check
 *    finds the vault locked and clears the holder;
 *  - one that clears the holder after [SecretKeyHolder.setBytes]: that clear zeroes the new
 *    Secret Key.
 *
 * Only a lock() on another thread whose two steps fall on either side of all of this, its
 * clear before setBytes and its mark after the second check, would leave the new Secret Key
 * held in the locked vault's holder.
 */
internal fun holdNewSecretKeyWhileUnlocked(
    holder: SecretKeyHolder,
    vaultKeyHolder: VaultKeyHolder,
    newSk: ByteArray,
) {
    if (!vaultKeyHolder.isUnlocked.value) return
    holder.setBytes(newSk)
    if (!vaultKeyHolder.isUnlocked.value) holder.clear()
}
