package com.roufsyed.onekey.core.domain.combine

import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CredentialType
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.OtpParams

/** The two entries of a combine. The survivor is the one the user started from; it keeps its id. */
enum class Side {
    SURVIVOR,
    ABSORBED,
    ;

    val other: Side get() = if (this == SURVIVOR) ABSORBED else SURVIVOR
}

/**
 * The entry types that can be combined: the ones whose screens show a
 * username, password, website and 2FA. Any other type would hide what the
 * combine merges into it.
 */
object CombineEligibility {
    private val COMBINABLE = setOf(
        CredentialType.LOGIN,
        CredentialType.PASSWORD,
        CredentialType.DATABASE,
        CredentialType.EMAIL,
        CredentialType.SERVER,
    )

    fun canCombine(type: CredentialType): Boolean = type in COMBINABLE
}

/**
 * What combining two entries does, as far as the entries decide it. Made by
 * [planCombine]; [resolve] adds the user's [CombineChoices]. It holds
 * decrypted values, so drop it when the vault locks.
 */
class CombinePlan internal constructor(
    /** What the plan was made from. Its revision tells whether a later load read the same entries. */
    val source: CombineSource,
    /** The recycle-bin setting the plan was made with, which decides what happens to the absorbed entry. */
    val recycleBinEnabled: Boolean,
    /** Present when both entries have a title and they differ. The survivor's is preselected. */
    val titleDecision: TitleDecision?,
    /** Present when the username and password don't follow from the entries. Nothing is preselected. */
    val signInDecision: SignInDecision?,
    /** Present when both entries have 2FA and it is not the same setup. Nothing is preselected. */
    val twoFaDecision: TwoFaDecision?,
    /** Passkeys the survivor would hold twice for one account. Both copies are kept. */
    val passkeyWarnings: List<PasskeyWarning>,
    /** Problems to fix in the entries before they can be combined. */
    val blockers: List<CombineBlocker>,
    internal val autoTitle: String,
    internal val autoSignIn: SignInValues?,
    internal val website: WebsitePlan,
    internal val autoOtp: OtpParams?,
    internal val notes: String,
    internal val tags: List<String>,
    internal val customFields: List<CustomField>,
    /** "Added automatically" lines that come before the website's line, and the ones after it. */
    internal val additionsBeforeWebsite: List<CombineAddition>,
    internal val additionsAfterWebsite: List<CombineAddition>,
) {
    val survivor: Credential get() = source.survivor
    val absorbed: Credential get() = source.absorbed

    fun entry(side: Side): Credential = if (side == Side.SURVIVOR) survivor else absorbed
}

/** Both entries have a title and they differ. */
class TitleDecision internal constructor(val survivorTitle: String, val absorbedTitle: String)

enum class SignInDecisionKind {
    /** Neither entry has a password, and the usernames differ. */
    USERNAME,

    /** The usernames are the same and the passwords differ. */
    PASSWORD,

    /** The username and password are chosen together, as one sign-in. */
    PAIR,
}

class SignInDecision internal constructor(
    val kind: SignInDecisionKind,
    val survivor: SignInOption,
    val absorbed: SignInOption,
    /** Both usernames are filled in and differ, so these may be two different accounts. */
    val differentUsernames: Boolean,
) {
    fun option(side: Side): SignInOption = if (side == Side.SURVIVOR) survivor else absorbed
}

/** One entry's sign-in. Choosing it keeps its username and password exactly as they are. */
class SignInOption internal constructor(
    val side: Side,
    val username: String,
    val password: String,
    /** The entry's last change. */
    val modifiedAt: Long,
    /** The entry whose history holds this password, so it is an older password of that entry; else null. */
    val olderPasswordOf: Side?,
)

/** A website answer: one entry's address, or no website. */
enum class WebsiteChoice { SURVIVOR, ABSORBED, NONE }

enum class WebsiteDecisionKind {
    /** The entries have different addresses. */
    DIFFERENT,

    /**
     * Only one entry has an address, and keeping it would make autofill
     * offer the combined entry's password there for the first time.
     */
    NEW_FOR_PASSWORD,
}

class WebsiteDecision internal constructor(
    val kind: WebsiteDecisionKind,
    val options: List<WebsiteOption>,
)

class WebsiteOption internal constructor(
    val choice: WebsiteChoice,
    /** The address as stored; empty for [WebsiteChoice.NONE]. */
    val url: String,
    /** What autofill reads from [url], to show instead of the raw address; null when it can't read anything. */
    val host: String?,
    /** [url] names an Android app (`androidapp://`), not a website. */
    val app: Boolean,
)

/**
 * The chosen website would make autofill offer the password where it was
 * never saved. The user must confirm it before combining.
 */
class SiteConsent internal constructor(
    /** Where autofill would offer the password. */
    val host: String,
    val app: Boolean,
    /** Where the password was saved; null when autofill can't read that address. */
    val savedForHost: String?,
    val savedForApp: Boolean,
)

/** What keeping one 2FA setup does to the other one. */
enum class TwoFaLoss {
    /** The survivor's 2FA is deleted for good: history does not keep 2FA. */
    SURVIVOR_DELETED,

    /** The absorbed entry's 2FA stays with it in the recycle bin until the bin clears it. */
    ABSORBED_IN_BIN,

    /** The absorbed entry's 2FA is deleted for good, because the recycle bin is off. */
    ABSORBED_DELETED,
}

class TwoFaDecision internal constructor(val survivor: TwoFaOption, val absorbed: TwoFaOption) {
    fun option(side: Side): TwoFaOption = if (side == Side.SURVIVOR) survivor else absorbed
}

class TwoFaOption internal constructor(
    val side: Side,
    val title: String,
    val username: String,
    /** The setup this option keeps, whole: settings never mix across setups. */
    val params: OtpParams,
    val modifiedAt: Long,
    /** The setup key doesn't look valid, so its codes may not work. */
    val malformed: Boolean,
    /** False when this key is malformed and the other one is not: a malformed key can't replace a valid one. */
    val selectable: Boolean,
    /** What keeping this option does to the other setup. */
    val lossIfKept: TwoFaLoss,
)

/** One line of the "Added automatically" list: something the combine changes without asking. */
sealed interface CombineAddition {
    /** The survivor had no title; it takes the other entry's. */
    data object TitleFromOther : CombineAddition

    /** The survivor had no password; it takes the other entry's. */
    data object PasswordFromOther : CombineAddition

    /** The survivor had no username; it takes the other entry's. */
    data object UsernameFromOther : CombineAddition

    /** The username that belongs with the password is kept; [username], from the other side, goes to history. */
    data class OtherUsernameToHistory(val username: String) : CombineAddition

    /** The survivor had no website; it takes the other entry's. [host] is null when autofill can't read the address. */
    data class WebsiteFromOther(val url: String, val host: String?, val app: Boolean) : CombineAddition

    /** The survivor had no 2FA; it takes the other entry's. */
    data class TwoFaFromOther(val malformed: Boolean) : CombineAddition

    /** Both entries have the same 2FA setup; one copy is kept. */
    data class SameTwoFaKept(val malformed: Boolean) : CombineAddition

    /** The other entry's notes are added: below the survivor's when [appended], else in place of empty notes. */
    data class NotesFromOther(val appended: Boolean) : CombineAddition

    data class CategoriesFromOther(val names: List<String>) : CombineAddition

    /** The labels of the custom fields added, never their values. A blank label is a field without one. */
    data class CustomFieldsFromOther(val labels: List<String>) : CombineAddition

    data object AddedToFavourites : CombineAddition

    data class PasskeyFromOther(val rpId: String, val userName: String) : CombineAddition
}

sealed interface PasskeyWarning {
    val rpId: String
    val userName: String

    /** The survivor would hold [count] different passkeys for [userName] on [rpId], copies counted once. */
    data class TwoForOneAccount(override val rpId: String, override val userName: String, val count: Int) : PasskeyWarning

    /** The survivor would hold two copies of the same passkey. */
    data class IdenticalCopies(override val rpId: String, override val userName: String) : PasskeyWarning
}

/** Something in the entries that stops the combine until the user fixes it there. */
sealed interface CombineBlocker {
    /** Neither entry has a title. */
    data object NoTitle : CombineBlocker

    /** The notes hold a character 1Key can't save. */
    data object NotesUnsavable : CombineBlocker

    /** The joined notes are longer than one entry can hold. */
    data object NotesTooLong : CombineBlocker

    /** Together the entries have [count] custom fields, more than one entry can hold. */
    data class TooManyCustomFields(val count: Int) : CombineBlocker

    /** One entry is of a type that can't be combined. */
    data class TypeNotCombinable(val side: Side, val type: CredentialType) : CombineBlocker
}

/** The username and password of the combined entry, and the entry the password came from. */
internal class SignInValues(val username: String, val password: String, val passwordFrom: Side?)

/** The website outcome as far as the entries decide it, before the sign-in is known. */
internal sealed interface WebsitePlan {
    /** No question: the combined entry keeps [url]. */
    class Settled(val url: String) : WebsitePlan

    /** Only [side] has an address. It is kept unless keeping it would bind the password to it. */
    class OneSide(val side: Side, val url: String) : WebsitePlan

    /** The entries have different addresses. */
    data object Different : WebsitePlan
}
