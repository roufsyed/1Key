package com.roufsyed.onekey.feature.settings.presentation.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Settings search finds an entry by its title, its subtitle or its keywords
 * ([SettingsSearchViewModel.results]). Remove PIN is still found by a search for "pin" now that
 * its subtitle says only that the PIN stops unlocking.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsSearchViewModelTest {

    private val main = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(main)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun a_search_for_pin_finds_Remove_PIN() = runTest(main) {
        val search = SettingsSearchViewModel(SettingsHighlightStore())
        // The results are worked out only while someone collects them, as the Settings screen does.
        backgroundScope.launch { search.results.collect {} }

        search.updateQuery("pin")
        advanceUntilIdle()

        val titles = search.results.value.map { it.title }
        assertTrue("Remove PIN must be found, with $titles", "Remove PIN" in titles)
    }
}
