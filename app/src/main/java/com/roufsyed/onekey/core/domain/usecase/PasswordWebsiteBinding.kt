package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.url.HostExtractor

/**
 * The website binding rule shared by every merge of entries: import, restore
 * from the recycle bin, and combine. A merge newly binds a password when its
 * result has a password ([password]) and a readable site ([url]), and none of
 * the entries it was merged from ([inputs]) held that exact password together
 * with that same site. Autofill would then offer the password on a site it
 * was never saved for, so a merge that newly binds one must ask the user, or
 * leave the entries apart.
 *
 * Usernames are not part of the rule.
 */
fun newlyBindsPassword(password: String, url: String, inputs: List<Credential>): Boolean {
    if (password.isEmpty()) return false
    val site = siteOf(url) ?: return false
    return inputs.none { it.password == password && siteOf(it.url) == site }
}

/**
 * The host autofill reads from [url] ([HostExtractor.hostOf]) plus whether the
 * address names an Android app (`androidapp://`) or a website, because hostOf
 * ignores the scheme. So `https://github.com/login` and `github.com` are the
 * same site, while `androidapp://x` and `https://x` are not. Null for a blank
 * or unreadable address.
 */
internal fun siteOf(url: String): Pair<Boolean, String>? {
    val host = HostExtractor.hostOf(url) ?: return null
    return url.trim().startsWith(ANDROID_APP_SCHEME, ignoreCase = true) to host
}

private const val ANDROID_APP_SCHEME = "androidapp://"
