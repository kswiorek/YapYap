@file:OptIn(ExperimentalComposeUiApi::class)

package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.TestScene
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private const val WIDTH = 400

class ChatSwipeTest {
    private val room = RoomId(Uuid.random())
    private var open by mutableStateOf<RoomId?>(room)
    private var last by mutableStateOf<RoomId?>(null)
    private var menus = 0
    private val state = ChatSwipeState()

    private fun TestScope.scene() = TestScene(this, WIDTH, 300) {
        SwipedChat(
            state, open, last, enabled = true,
            onOpen = { open = it },
            onLeave = {
                last = open
                open = null
            },
            onMenu = { menus++ },
            list = {}, chat = {},
            modifier = Modifier.fillMaxSize(),
        )
    }

    /** Moves a finger from [from] to [to] in steps of 10; [release] lets go after resting, so there is no fling. */
    private fun TestScope.swipe(on: TestScene, from: Int, to: Int, release: Boolean = true) = with(on) {
        fun send(type: PointerEventType, x: Int) {
            scene.sendPointerEvent(type, Offset(x.toFloat(), 150f), timeMillis = currentTime, type = PointerType.Touch)
            settle(1)
        }
        send(PointerEventType.Press, from)
        val steps = if (to > from) from..to step 10 else from downTo to step 10
        steps.forEach { send(PointerEventType.Move, it) }
        if (release) {
            settle(20)
            send(PointerEventType.Move, to)
            send(PointerEventType.Release, to)
            settle(60)
        }
    }

    @Test
    fun swipeRight_overHalf_closesTheChat() = runTest {
        scene().use { swipe(it, 20, 330) }
        assertNull(open)
        assertTrue(state.settled)
    }

    @Test
    fun swipeRight_short_keepsTheChat() = runTest {
        scene().use { swipe(it, 20, 120) }
        assertEquals(room, open)
        assertTrue(state.settled)
        assertEquals(0f, state.away)
    }

    @Test
    fun swipeRight_whileHeld_doesNotCountAsShown() = runTest {
        scene().use {
            swipe(it, 20, 120, release = false)
            assertEquals(room, open)
            assertFalse(state.settled)
        }
    }

    @Test
    fun swipeLeft_onTheList_bringsTheLastChatBack() = runTest {
        open = null
        last = room
        scene().use { swipe(it, 380, 60) }
        assertEquals(room, open)
        assertTrue(state.settled)
        assertEquals(0f, state.away)
    }

    @Test
    fun swipeLeft_withoutALastChat_doesNothing() = runTest {
        open = null
        scene().use { swipe(it, 380, 60) }
        assertNull(open)
        assertEquals(0, menus)
    }

    @Test
    fun swipeRight_onTheList_opensTheMenuOnce() = runTest {
        open = null
        last = room
        scene().use { swipe(it, 20, 330) }
        assertEquals(1, menus)
        assertNull(open)
    }
}
