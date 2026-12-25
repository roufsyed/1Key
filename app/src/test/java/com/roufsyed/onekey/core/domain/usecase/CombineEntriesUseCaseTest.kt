package com.roufsyed.onekey.core.domain.usecase

import com.roufsyed.onekey.core.domain.combine.CombineChoices
import com.roufsyed.onekey.core.domain.combine.CombinePlan
import com.roufsyed.onekey.core.domain.combine.KeepOtherQuestion
import com.roufsyed.onekey.core.domain.combine.KeptField
import com.roufsyed.onekey.core.domain.combine.Side
import com.roufsyed.onekey.core.domain.model.AppResult
import com.roufsyed.onekey.core.domain.model.CombineCommit
import com.roufsyed.onekey.core.domain.model.CombineCommitResult
import com.roufsyed.onekey.core.domain.model.CombineSource
import com.roufsyed.onekey.core.domain.model.Credential
import com.roufsyed.onekey.core.domain.model.CustomField
import com.roufsyed.onekey.core.domain.model.EntryNotActiveException
import com.roufsyed.onekey.core.domain.model.EntryRevision
import com.roufsyed.onekey.core.domain.model.PasskeyMoveResult
import com.roufsyed.onekey.core.domain.repository.AppPreferencesRepository
import com.roufsyed.onekey.core.domain.repository.CombineRepository
import com.roufsyed.onekey.core.security.VaultLockedException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class CombineEntriesUseCaseTest {

    private val repo = FakeCombineRepository()
    private val prefs = BinPrefs()
    private val migrating = MutableStateFlow(false)
    private val useCase = CombineEntriesUseCase(repo, prefs, migrating)

    @Test fun load_plans_with_the_current_recycle_bin_setting() = runTest {
        prefs.binEnabled.value = false
        val ready = useCase.load("s", "a") as CombineLoad.Ready
        assertFalse(ready.plan.recycleBinEnabled)
        assertSame(repo.source, ready.plan.source)
    }

    @Test fun load_says_which_entry_is_gone() = runTest {
        repo.loadResult = AppResult.Error(EntryNotActiveException("s"))
        assertEquals(CombineLoad.Gone(Side.SURVIVOR), useCase.load("s", "a"))
        repo.loadResult = AppResult.Error(EntryNotActiveException("a"))
        assertEquals(CombineLoad.Gone(Side.ABSORBED), useCase.load("s", "a"))
    }

    @Test fun load_reports_a_locked_vault_and_other_failures() = runTest {
        repo.loadResult = AppResult.Error(VaultLockedException())
        assertEquals(CombineLoad.VaultLocked, useCase.load("s", "a"))
        repo.loadResult = AppResult.Error(IllegalArgumentException("An entry cannot be combined with itself"))
        assertEquals(CombineLoad.Failed, useCase.load("s", "a"))
    }

    @Test fun commit_writes_the_chosen_entry_with_its_history() = runTest {
        val plan = loadedPlan()
        assertEquals(CombineOutcome.Combined("s"), useCase.commit(plan, CombineChoices().withSignIn(plan, Side.ABSORBED)))
        val request = repo.commits.single()
        assertEquals("s" to "pw-2", request.result.id to request.result.password)
        assertEquals("pw-1", request.survivorBefore?.password)
        assertNull("everything of the other entry is kept", request.absorbedBefore)
        assertTrue(request.recycleBinEnabled)
        assertSame(repo.source.revision, request.revision)
    }

    @Test fun commit_refuses_while_entries_are_being_converted() = runTest {
        val plan = loadedPlan()
        migrating.value = true
        assertEquals(CombineOutcome.NotReady, useCase.commit(plan, CombineChoices().withSignIn(plan, Side.SURVIVOR)))
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun commit_refuses_when_the_recycle_bin_setting_changed_since_the_review() = runTest {
        val plan = loadedPlan()
        prefs.binEnabled.value = false
        assertEquals(CombineOutcome.RecycleBinChanged, useCase.commit(plan, CombineChoices().withSignIn(plan, Side.SURVIVOR)))
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun commit_refuses_an_open_question_or_a_blocker() = runTest {
        assertEquals(CombineOutcome.Failed, useCase.commit(loadedPlan(), CombineChoices()))
        repo.source = source(entry("s", title = ""), entry("a", title = " "))
        assertEquals(CombineOutcome.Failed, useCase.commit(loadedPlan(), CombineChoices()))
        assertTrue(repo.commits.isEmpty())
    }

    @Test fun every_commit_result_maps_to_its_outcome() = runTest {
        val plan = loadedPlan()
        val choices = CombineChoices().withSignIn(plan, Side.SURVIVOR)
        val expected = mapOf(
            CombineCommitResult.COMBINED to CombineOutcome.Combined("s"),
            CombineCommitResult.CHANGED to CombineOutcome.Changed,
            CombineCommitResult.NOT_READY to CombineOutcome.NotReady,
            CombineCommitResult.VAULT_LOCKED to CombineOutcome.VaultLocked,
            CombineCommitResult.FAILED to CombineOutcome.Failed,
        )
        assertEquals(CombineCommitResult.entries.toSet(), expected.keys)
        expected.forEach { (result, outcome) ->
            repo.commitResult = result
            assertEquals(result.name, outcome, useCase.commit(plan, choices))
        }
    }

    @Test fun commit_writes_the_value_kept_as_a_custom_field_with_its_label() = runTest {
        val plan = loadedPlan()
        val choices = CombineChoices().withSignIn(plan, Side.ABSORBED).withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        assertEquals(CombineOutcome.Combined("s"), useCase.commit(plan, choices, mapOf(KeptField.PASSWORD to " Old\npassword ")))
        val request = repo.commits.single()
        assertEquals("pw-2", request.result.password)
        assertEquals(listOf(CustomField("Old password", "pw-1", true)), request.result.customFields)
        assertEquals("history keeps it as well, as without the tick", "pw-1", request.survivorBefore?.password)
        assertNull(request.absorbedBefore)
    }

    @Test fun commit_works_the_kept_fields_out_from_the_choices_and_labels_it_is_given() = runTest {
        val plan = loadedPlan()
        val keep = CombineChoices().withSignIn(plan, Side.SURVIVOR).withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        useCase.commit(plan, keep, mapOf(KeptField.PASSWORD to "First"))
        useCase.commit(plan, keep, mapOf(KeptField.PASSWORD to "Second"))
        useCase.commit(plan, keep.withKeepOther(KeepOtherQuestion.SIGN_IN, false), mapOf(KeptField.PASSWORD to "Third"))
        assertEquals(
            listOf(listOf(CustomField("First", "pw-2", true)), listOf(CustomField("Second", "pw-2", true)), emptyList()),
            repo.commits.map { it.result.customFields },
        )
    }

    @Test fun commit_refuses_a_label_the_rule_refuses_and_kept_fields_that_do_not_fit() = runTest {
        val plan = loadedPlan()
        val keep = CombineChoices().withSignIn(plan, Side.ABSORBED).withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        for (labels in listOf(emptyMap(), mapOf(KeptField.PASSWORD to " PASSWORD "), mapOf(KeptField.PASSWORD to "\r\n"))) {
            assertEquals("$labels", CombineOutcome.Failed, useCase.commit(plan, keep, labels))
        }

        val twenty = (1..CustomField.MAX_FIELDS).map { CustomField("PIN $it", "$it", false) }
        repo.source = source(
            entry("s", title = "GitHub", username = "ann@example.com", password = "pw-1").copy(customFields = twenty),
            entry("a", title = "GitHub", username = "ann@example.com", password = "pw-2"),
        )
        val full = loadedPlan()
        val noRoom = CombineChoices().withSignIn(full, Side.ABSORBED).withKeepOther(KeepOtherQuestion.SIGN_IN, true)
        assertEquals(CombineOutcome.Failed, useCase.commit(full, noRoom, mapOf(KeptField.PASSWORD to "Old password")))
        assertTrue(repo.commits.isEmpty())
    }

    private suspend fun loadedPlan(): CombinePlan = (useCase.load("s", "a") as CombineLoad.Ready).plan

    private class FakeCombineRepository : CombineRepository {
        /** Two entries with the same username and different passwords: the sign-in is a question. */
        var source = source(
            entry("s", title = "GitHub", username = "ann@example.com", password = "pw-1"),
            entry("a", title = "GitHub", username = "ann@example.com", password = "pw-2"),
        )
        var loadResult: AppResult<CombineSource>? = null
        var commitResult = CombineCommitResult.COMBINED
        val commits = mutableListOf<CombineCommit>()

        override suspend fun load(survivorId: String, absorbedId: String): AppResult<CombineSource> =
            loadResult ?: AppResult.Success(source)

        override suspend fun commit(request: CombineCommit): CombineCommitResult {
            commits += request
            return commitResult
        }

        override suspend fun movePasskey(passkeyId: String, fromCredentialId: String, toCredentialId: String): PasskeyMoveResult =
            error("unused")
    }

    /** Only the recycle-bin setting is read; any other call fails the test. */
    private class BinPrefs : AppPreferencesRepository by unusedPreferences() {
        val binEnabled = MutableStateFlow(true)
        override fun isRecycleBinEnabled(): Flow<Boolean> = binEnabled
    }

    private companion object {
        fun unusedPreferences(): AppPreferencesRepository = Proxy.newProxyInstance(
            AppPreferencesRepository::class.java.classLoader,
            arrayOf(AppPreferencesRepository::class.java),
        ) { _, method, _ -> throw UnsupportedOperationException("unused: ${method.name}") } as AppPreferencesRepository

        fun source(s: Credential, a: Credential) = CombineSource(
            survivor = s,
            absorbed = a,
            survivorPasskeys = emptyList(),
            absorbedPasskeys = emptyList(),
            survivorHistoryCount = 0,
            absorbedHistoryCount = 0,
            survivorHistoryPasswords = emptySet(),
            absorbedHistoryPasswords = emptySet(),
            revision = object : EntryRevision {},
        )

        fun entry(id: String, title: String, username: String = "", password: String = "") = Credential(
            id = id,
            title = title,
            username = username,
            password = password,
            url = "",
            notes = "",
            otpParams = null,
            tags = emptyList(),
            customFields = emptyList(),
            createdAt = 10L,
            updatedAt = 20L,
        )
    }
}
