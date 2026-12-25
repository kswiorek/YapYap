package org.yapyap.gui.screens.shell

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The follow rules of [MessageWindowScrollEffects] over a real list, 400 high, so 200 is the limit of "near". */
class EndFollowStateTest {
    private data class Row(val key: String, val height: Int = 50)

    private class Chat(initial: List<Row> = List(40) { Row("m$it") }) {
        var rows by mutableStateOf(initial)
        var height by mutableStateOf(400)
        var atPresent by mutableStateOf(true)
        val list = LazyListState()
        val end = EndFollowState()
        private val scene = ImageComposeScene(400, 1000, Density(1f), coroutineContext = Dispatchers.Main) {
            MessageWindowScrollEffects(
                listState = list,
                rows = emptyList(),
                atPresent = atPresent,
                scrollTarget = null,
                end = end,
                followKey = rows.last().key,
                onLoadOlder = {},
                onLoadNewer = {},
                onScrolled = {},
            )
            LazyColumn(Modifier.height(height.dp), state = list) {
                items(rows, key = { it.key }) { Box(Modifier.fillMaxWidth().height(it.height.dp)) }
            }
        }
        private val start = System.nanoTime()

        val atEnd get() = !list.canScrollForward

        suspend fun settle() = repeat(4) {
            scene.render(System.nanoTime() - start)
            delay(20)
        }

        suspend fun scrollUp(by: Int) {
            list.scrollBy(-by.toFloat())
            settle()
        }

        fun close() = scene.close()
    }

    private fun chatTest(chat: () -> Chat = { Chat() }, block: suspend Chat.() -> Unit): Unit = runBlocking {
        withContext(Dispatchers.Main) {
            val opened = chat()
            opened.settle()
            opened.block()
            opened.close()
        }
    }

    @Test
    fun newMessage_atTheEnd_isBroughtIntoView() = chatTest {
        assertTrue(atEnd)
        rows = rows + Row("new", 120)
        settle()
        assertTrue(atEnd)
        assertTrue(end.pinnedToEnd)
    }

    @Test
    fun ownMessage_replacedByItsRealRow_staysInView() = chatTest {
        val before = rows
        rows = before + Row("pending", 120)
        settle()
        rows = before + Row("real", 180)
        settle()
        assertTrue(atEnd)
        assertTrue(end.pinnedToEnd)
    }

    @Test
    fun newMessage_scrolledUpALittle_isBroughtIntoViewWithoutAPill() = chatTest {
        // The last three rows are out of view: the distance has to be known without them.
        scrollUp(170)
        assertFalse(end.pinnedToEnd)
        assertTrue(end.nearEnd)
        rows = rows + Row("new")
        settle()
        assertTrue(atEnd)
    }

    @Test
    fun newMessage_scrolledFarUp_keepsThePlace() = chatTest {
        repeat(5) { scrollUp(60) }
        assertFalse(end.nearEnd)
        val place = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        rows = rows + Row("new")
        settle()
        assertEquals(place, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset)
        assertFalse(end.nearEnd)
        list.scrollBy(10_000f)
        settle()
        assertTrue(end.pinnedToEnd)
    }

    @Test
    fun lastRowGrows_atTheEnd_staysAtTheEnd() = chatTest {
        rows = rows.dropLast(1) + rows.last().copy(height = 300)
        settle()
        assertTrue(atEnd)
        assertTrue(end.pinnedToEnd)
    }

    @Test
    fun lastRowGrows_scrolledUpALittle_keepsThePlace() = chatTest {
        scrollUp(30)
        val place = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        rows = rows.dropLast(1) + rows.last().copy(height = 90)
        settle()
        assertEquals(place, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset)
    }

    @Test
    fun groupTallerThanTheView_growsUnderANewKey_staysAtTheEnd() = chatTest({ Chat(listOf(Row("a", 900))) }) {
        assertTrue(atEnd)
        rows = listOf(Row("b", 950))
        settle()
        assertTrue(atEnd)
        assertTrue(end.pinnedToEnd)
    }

    @Test
    fun listGetsShorter_atTheEnd_staysAtTheEnd() = chatTest {
        height = 200
        settle()
        assertTrue(atEnd)
        assertTrue(end.pinnedToEnd)
    }

    @Test
    fun lastPageOfNewerMessagesLands_keepsThePlace() = chatTest {
        atPresent = false
        settle()
        scrollUp(100)
        list.scrollBy(100f)
        settle()
        assertFalse(end.nearEnd)
        rows = rows + List(20) { Row("newer$it") }
        atPresent = true
        settle()
        assertFalse(atEnd)
        assertFalse(end.nearEnd)
    }

    @Test
    fun jumpToPresent_reloadedWindowLands_showsTheEnd() = chatTest {
        atPresent = false
        settle()
        scrollUp(500)
        end.follow()
        rows = List(30) { Row("latest$it") }
        atPresent = true
        settle()
        assertTrue(atEnd)
        assertTrue(end.pinnedToEnd)
    }
}
