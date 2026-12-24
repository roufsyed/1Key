package com.roufsyed.onekey.testing

import android.content.Context
import android.content.SharedPreferences
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.Tag
import com.roufsyed.onekey.core.domain.model.ThemeMode
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.AuthRepository
import com.roufsyed.onekey.core.domain.repository.CredentialHistoryRepository
import com.roufsyed.onekey.core.domain.repository.CredentialRepository
import com.roufsyed.onekey.core.domain.repository.PasskeyRepository
import com.roufsyed.onekey.core.domain.repository.TagRepository
import com.roufsyed.onekey.core.domain.usecase.DeleteTagUseCase
import com.roufsyed.onekey.core.domain.usecase.ResetVaultUseCase
import com.roufsyed.onekey.core.domain.usecase.SeedDataUseCase
import com.roufsyed.onekey.core.security.AuthAttemptsStore
import com.roufsyed.onekey.core.security.AuthStoreGuard
import com.roufsyed.onekey.core.security.HardwareKeyIsolationProbe
import com.roufsyed.onekey.core.security.KdfBenchmark
import com.roufsyed.onekey.core.security.KdfMigrator
import com.roufsyed.onekey.core.security.LockReasonStore
import com.roufsyed.onekey.core.security.VaultKeyHolder
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SettingsHighlightStore
import com.roufsyed.onekey.feature.settings.presentation.viewmodel.SettingsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CopyOnWriteArrayList

/*
 * What the tests of "Delete vault" share: the entries that it deletes, the settings that
 * SettingsViewModel reads, and the real SettingsViewModel on top of them.
 */

/**
 * The three tables of entries that "Delete vault" empties after its lock. Each delete works on a
 * thread of its own and comes back from there, as Room's does (CoroutinesRoom.execute runs it
 * with withContext on Room's executor), so a caller whose scope was cancelled meanwhile gets a
 * CancellationException in place of the result, while the rows are gone all the same.
 * [atTheEntries] can hold the first delete on its thread, as a large vault holds it there.
 */
internal class VaultEntries {
    val atTheEntries = Gate("the delete of the entries")

    /** The tables whose delete has begun, in order. */
    val begun: MutableList<String> = CopyOnWriteArrayList()

    /** The tables emptied so far, in order. */
    val emptied: MutableList<String> = CopyOnWriteArrayList()

    val credentials: CredentialRepository = object : CredentialRepository by unused() {
        override suspend fun deleteAllCredentials(): AppResult<Unit> = empty(CREDENTIALS) { atTheEntries.pass() }
    }

    val history: CredentialHistoryRepository = object : CredentialHistoryRepository by unused() {
        override suspend fun deleteAll(): AppResult<Unit> = empty(HISTORY)
    }

    val passkeys: PasskeyRepository = object : PasskeyRepository by unused() {
        override suspend fun deleteAll(): AppResult<Unit> = empty(PASSKEYS)
    }

    private suspend fun empty(table: String, first: () -> Unit = {}): AppResult<Unit> =
        withContext(Dispatchers.IO) {
            begun += table
            first()
            emptied += table
            AppResult.Success(Unit)
        }

    companion object {
        const val CREDENTIALS = "credentials"
        const val HISTORY = "history"
        const val PASSKEYS = "passkeys"

        /** What a whole delete empties, in its order (ResetVaultUseCase). */
        val ALL = listOf(CREDENTIALS, HISTORY, PASSKEYS)
    }
}

/** The settings that SettingsViewModel reads besides those of [FakeUnlockSettings], at their defaults. */
internal class FakeSettings : AppPreferencesRepository by FakeUnlockSettings() {
    override fun getThemeMode(): Flow<ThemeMode> = flowOf(ThemeMode.SYSTEM)
    override fun isScreenshotsEnabled(): Flow<Boolean> = flowOf(false)
    override fun isHideTopBarOnScroll(): Flow<Boolean> = flowOf(true)
    override fun isNotesRenderMarkdownEnabled(): Flow<Boolean> = flowOf(true)
    override fun isRecycleBinEnabled(): Flow<Boolean> = flowOf(true)
    override fun isVaultFooterVisible(): Flow<Boolean> = flowOf(true)
}

/**
 * The real SettingsViewModel on [auth], whose "Delete vault" empties [entries]. [authPrefs] and
 * [guard] are the auth store, which it also reads. [scope] stands for the app's own scope, and
 * [timings] for the store of the encryption strength's measured times. [settings] keep the reason
 * of a lock, as the app's settings do. The categories, the encryption strength and the hardware
 * check are there because the view model needs them, and it starts the last two when it is made;
 * a test that looks at the hardware check passes its own as [hardwareKeyIsolationProbe].
 */
internal fun newSettingsViewModel(
    auth: AuthRepository,
    entries: VaultEntries,
    authPrefs: SharedPreferences,
    guard: AuthStoreGuard,
    scope: CoroutineScope,
    timings: DataStore<Preferences>,
    settings: AppPreferencesRepository = FakeSettings(),
    hardwareKeyIsolationProbe: HardwareKeyIsolationProbe? = null,
): SettingsViewModel {
    val context: Context = RuntimeEnvironment.getApplication()
    val crypto = TestCrypto()
    val tags = object : TagRepository by unused() {
        override fun observeTags(): Flow<List<Tag>> = flowOf(emptyList())
    }
    return SettingsViewModel(
        tagRepository = tags,
        appPrefs = settings,
        authRepository = auth,
        deleteTagUseCase = DeleteTagUseCase(tags, entries.credentials),
        resetVaultUseCase = ResetVaultUseCase(auth, entries.credentials, entries.history, entries.passkeys),
        seedDataUseCase = SeedDataUseCase(entries.credentials),
        lockReasonStore = LockReasonStore(settings, scope),
        authAttemptsStore = AuthAttemptsStore(),
        highlightStore = SettingsHighlightStore(),
        hardwareKeyIsolationProbe = hardwareKeyIsolationProbe ?: HardwareKeyIsolationProbe(crypto, scope),
        deviceCapacityDetector = FixedCapacity(context),
        kdfBenchmark = KdfBenchmark(timings),
        kdfMigrator = KdfMigrator(
            authPrefs, crypto, FixedCapacity(context), InMemorySkWrapper(authPrefs, guard), guard,
            vaultKeyCopiesOn(authPrefs, crypto), VaultKeyHolder(), FakeBootStamp(context),
        ),
        authPrefs = authPrefs,
    )
}
