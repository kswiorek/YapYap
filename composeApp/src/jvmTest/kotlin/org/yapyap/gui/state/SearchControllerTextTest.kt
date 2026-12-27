package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

class SearchControllerTextTest {

    private fun TestScope.fixture() = SearchFixture(this)

    @Test
    fun search_thatFails_reportsItAndStopsSearching() = runTest {
        val f = fixture()
        f.messaging.searchPage = { error("no index") }

        f.search()

        f.errors.next()
        assertFalse(f.controller.state.value.searching)
    }
}
