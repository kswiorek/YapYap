package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** How [failingAs] sorts a native failure: the plain [Error] fails the call, everything else passes. */
class FailingAsTest {

    @Test
    fun plainError_isAFailure() {
        val failure = failingAs({ e -> e.message }) { throw Error("native failure") }

        assertEquals("native failure", failure)
    }

    @Test
    fun errorSubclass_isRethrown() {
        assertFailsWith<OutOfMemoryError> {
            failingAs({ "failed" }) { throw OutOfMemoryError("the VM is out") }
        }
    }

    @Test
    fun exception_isAFailure() {
        val failure = failingAs({ "failed" }) { throw IllegalStateException("busy") }

        assertEquals("failed", failure)
    }

    @Test
    fun success_passesThrough() {
        val result = failingAs({ "failed" }) { "opened" }

        assertEquals("opened", result)
    }
}
