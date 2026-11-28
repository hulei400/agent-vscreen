package com.kilon.agentvscreen.core

/**
 * 2.0.2-beta1: the one rule for how app windows sit on our screens: every app task there is full screen.
 *
 * Field report (rainbow, 2026-11-28): the user took over an app, used it as the system's floating window on the main
 * screen, and handed it back. The task came back still floating: a small window in the middle of the background screen,
 * the area around it never repainted (our screens have no wallpaper or launcher behind the apps, so whatever was drawn
 * there last stays, here the shrinking window's shadow, frame after frame), and the agent saw and tapped a picture that
 * was not the app. The same happens for every way a task can arrive in a window mode the main screen gave it:
 * a floating window, split screen, picture-in-picture; and for every way in: hand back, `handoff in`, the user's own
 * moves. Split screen was worse: the move took the split's parent, so the user's other app came along.
 *
 * So the window mode is decided here, once, from what the system reports, for every app (no app is special):
 *  - a task in a non-full-screen mode on our screen is made full screen; a picture-in-picture one also goes to the
 *    back, so it does not cover the app the agent is using;
 *  - a task inside a multi-window parent (split screen) is first taken out of it, alone, then moved; the parent and
 *    the other app stay where they are.
 * The service applies it ([VScreenDisplayService]); this object only decides, so it can be tested without a phone.
 */
internal object TaskWindows {
    const val UNDEFINED = 0
    const val FULLSCREEN = 1
    const val PINNED = 2
    const val SPLIT_PRIMARY = 3
    const val SPLIT_SECONDARY = 4
    const val FREEFORM = 5
    const val MULTI_WINDOW = 6

    /** Undefined inherits the screen's mode, which is full screen on ours. */
    fun isFullscreen(mode: Int) = mode == UNDEFINED || mode == FULLSCREEN

    fun name(mode: Int) = when (mode) {
        UNDEFINED -> "undefined"; FULLSCREEN -> "fullscreen"; PINNED -> "pinned"; SPLIT_PRIMARY -> "split-primary"
        SPLIT_SECONDARY -> "split-secondary"; FREEFORM -> "freeform"; MULTI_WINDOW -> "multi-window"; else -> "mode $mode"
    }

    /** A root task as the system reports it: its own id, window mode, activity type and leaf tasks. */
    data class RootView(val rootId: Int, val mode: Int, val type: Int, val children: List<Int>)

    /** One task to make full screen: [detach] = take it out of its multi-window parent first; [toBack] = then send it behind. */
    data class Fix(val taskId: Int, val fromMode: Int, val detach: Boolean, val toBack: Boolean)

    /** Standard (0 undefined, 1 standard) tasks only: home, recents, assistant and dream are left alone. */
    private fun isApp(type: Int) = type == 0 || type == 1

    private fun multiChild(r: RootView) = r.children.size > 1 || (r.children.size == 1 && r.children[0] != r.rootId && r.mode == MULTI_WINDOW)

    /**
     * What to change on one of our screens. [given up]: (task, mode) pairs already tried and refused by the system;
     * they are not tried again every second (a ROM that reports another mode for all its virtual-display tasks).
     */
    fun fixes(roots: List<RootView>, givenUp: Set<Pair<Int, Int>> = emptySet()): List<Fix> = roots
        .filter { isApp(it.type) && !isFullscreen(it.mode) }
        .flatMap { r ->
            val tasks = if (multiChild(r)) r.children.filter { it != r.rootId } else listOf(r.children.singleOrNull() ?: r.rootId)
            tasks.map { Fix(it, r.mode, detach = multiChild(r), toBack = r.mode == PINNED) }
        }
        .filter { (it.taskId to it.fromMode) !in givenUp }

    /** Before moving [taskId] to another screen: must it be taken out of a multi-window parent first? */
    fun detachBeforeMove(root: RootView?, taskId: Int): Boolean =
        root != null && root.rootId != taskId && !isFullscreen(root.mode) && multiChild(root)

    /**
     * Ids to hand to moveRootTaskToDisplay, in order. A root that holds only this task may be moved by the root's id
     * (some ROMs nest an app task in a root and only know that id); a root shared with other tasks never is: that
     * would move the user's other apps too.
     */
    fun moveIds(root: RootView?, taskId: Int): List<Int> = when {
        root == null -> listOf(taskId)
        root.rootId == taskId -> listOf(taskId)
        root.children.size <= 1 -> listOf(root.rootId, taskId)
        else -> listOf(taskId)
    }
}
