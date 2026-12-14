package org.yapyap.gui.screens.managespace

import org.yapyap.protocol.RoleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.uuid.Uuid

class RoleReorderDragTest {
    private val first = RoleId(Uuid.random())
    private val second = RoleId(Uuid.random())
    private val third = RoleId(Uuid.random())
    private val order = listOf(first, second, third)

    private fun dragOf(roleId: RoleId): RoleReorderDrag {
        val drag = RoleReorderDrag()
        order.forEach { drag.report(it, 40f) }
        drag.start(roleId)
        return drag
    }

    @Test
    fun move_lessThanHalfANeighbour_staysAndFollowsThePointer() {
        val drag = dragOf(second)

        assertEquals(0, drag.move(15f, order))
        assertEquals(15f, drag.offset)
    }

    @Test
    fun move_pastTheMiddleOfTheRoleBelow_stepsDownAndRebasesTheOffset() {
        val drag = dragOf(second)

        assertEquals(1, drag.move(25f, order))
        assertEquals(-15f, drag.offset)
    }

    @Test
    fun move_pastTheMiddleOfTheRoleAbove_stepsUp() {
        val drag = dragOf(second)

        assertEquals(-1, drag.move(-25f, order))
        assertEquals(15f, drag.offset)
    }

    @Test
    fun move_atTheEnds_neverSteps() {
        val top = dragOf(first)
        val bottom = dragOf(third)

        assertEquals(0, top.move(-100f, order))
        assertEquals(0, bottom.move(100f, order))
    }

    @Test
    fun move_withoutADrag_doesNothing() {
        val drag = RoleReorderDrag()

        assertEquals(0, drag.move(100f, order))
    }

    @Test
    fun finish_clearsTheDrag() {
        val drag = dragOf(second)
        drag.move(10f, order)

        drag.finish()

        assertNull(drag.dragged)
        assertEquals(0f, drag.offset)
    }
}
