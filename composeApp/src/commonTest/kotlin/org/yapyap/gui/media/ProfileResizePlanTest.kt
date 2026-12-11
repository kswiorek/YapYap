package org.yapyap.gui.media

import org.yapyap.orchestrator.runtime.message.MediaSize
import kotlin.test.Test
import kotlin.test.assertEquals

class ProfileResizePlanTest {
    @Test
    fun planProfileResize_avatar_cropsACentredSquareAndShrinksIt() {
        val plan = planProfileResize(MediaSize(3000, 2000), ProfileImageKind.Avatar)

        assertEquals(ProfileResizePlan(500, 0, 2000, 2000, MediaSize(512, 512)), plan)
    }

    @Test
    fun planProfileResize_smallAvatar_isNeverEnlarged() {
        val plan = planProfileResize(MediaSize(100, 300), ProfileImageKind.Avatar)

        assertEquals(ProfileResizePlan(0, 100, 100, 100, MediaSize(100, 100)), plan)
    }

    @Test
    fun planProfileResize_wideBackground_keepsItsAspectRatio() {
        val plan = planProfileResize(MediaSize(3200, 1000), ProfileImageKind.Background)

        assertEquals(ProfileResizePlan(0, 0, 3200, 1000, MediaSize(1600, 500)), plan)
    }

    @Test
    fun planProfileResize_tallBackground_isBoundedByItsHeight() {
        val plan = planProfileResize(MediaSize(800, 3200), ProfileImageKind.Background)

        assertEquals(MediaSize(400, 1600), plan.output)
    }
}
