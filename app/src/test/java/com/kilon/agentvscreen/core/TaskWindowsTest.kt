package com.kilon.agentvscreen.core

import com.kilon.agentvscreen.core.TaskWindows.RootView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.0.2-beta1: the one window rule for our screens (field report: a floating window handed back stayed floating). */
class TaskWindowsTest {
    @Test fun fullScreenTasksAreLeftAlone() {
        assertEquals(emptyList<TaskWindows.Fix>(), TaskWindows.fixes(listOf(
            RootView(10, TaskWindows.FULLSCREEN, 1, listOf(10)),
            RootView(11, TaskWindows.UNDEFINED, 1, listOf(11)))))
    }

    @Test fun aFloatingWindowHandedBackIsMadeFullScreenInPlace() {
        val f = TaskWindows.fixes(listOf(RootView(42, TaskWindows.FREEFORM, 1, listOf(42)))).single()
        assertEquals(42, f.taskId); assertFalse(f.detach); assertFalse(f.toBack)
    }

    @Test fun pictureInPictureGoesFullScreenBehindTheAppInFront() {
        val f = TaskWindows.fixes(listOf(RootView(7, TaskWindows.PINNED, 1, listOf(7)))).single()
        assertTrue(f.toBack)
    }

    @Test fun splitScreenChildrenAreTakenOutOneByOne() {
        val fx = TaskWindows.fixes(listOf(RootView(3, TaskWindows.MULTI_WINDOW, 1, listOf(5, 6))))
        assertEquals(listOf(5, 6), fx.map { it.taskId }); assertTrue(fx.all { it.detach })
    }

    @Test fun homeRecentsAndRefusedTasksAreNotTouched() {
        val roots = listOf(RootView(1, TaskWindows.FREEFORM, 2, listOf(1)), RootView(8, TaskWindows.FREEFORM, 1, listOf(8)))
        assertEquals(listOf(8), TaskWindows.fixes(roots).map { it.taskId })
        assertTrue(TaskWindows.fixes(roots, setOf(8 to TaskWindows.FREEFORM)).isEmpty())
    }

    @Test fun aSplitParentIsNeverMovedOnlyTheTaskAlone() {
        val split = RootView(3, TaskWindows.MULTI_WINDOW, 1, listOf(5, 6))
        assertTrue(TaskWindows.detachBeforeMove(split, 5))
        assertEquals(listOf(5), TaskWindows.moveIds(split, 5))
    }

    @Test fun aRootHoldingOnlyTheTaskMayBeMovedByItsId() {
        // Some ROMs nest an app task in a root and only know the root's id.
        assertEquals(listOf(30, 31), TaskWindows.moveIds(RootView(30, TaskWindows.FULLSCREEN, 1, listOf(31)), 31))
        assertEquals(listOf(31), TaskWindows.moveIds(RootView(31, TaskWindows.FREEFORM, 1, listOf(31)), 31))
        assertFalse(TaskWindows.detachBeforeMove(RootView(31, TaskWindows.FREEFORM, 1, listOf(31)), 31))
        assertEquals(listOf(9), TaskWindows.moveIds(null, 9))
    }
}
