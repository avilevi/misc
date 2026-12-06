package com.avilevi.scanner.ui

/**
 * The back stack's rules, as pure functions.
 *
 * Separate from the Compose code that calls them because the rules are where the mistake
 * was: a scanned page was saved correctly and then made to look lost, because finishing the
 * editor popped back to the *camera* rather than to the document. The stack that produced
 * that was `[Library, Capture, Edit]` — the camera had been pushed on its own, with nothing
 * underneath for the editor to return to.
 *
 * None of that is visible in a screenshot of any single screen, and it is not the kind of
 * thing a build catches. As a list of destinations it is two lines, and it can be asserted.
 */
object Nav {

    /**
     * Starting a new scan: the document, then the camera on top of it.
     *
     * Both, and in that order. Pushing the camera alone is the bug described above — the
     * editor then has nowhere to pop back to but the viewfinder. Putting the document
     * underneath also means backing out of the camera lands on the document, which is where
     * someone who has just changed their mind expects to be.
     */
    fun newScan(docId: Long): List<Screen> =
        listOf(Screen.Document(docId), Screen.Capture(docId))

    /**
     * The camera is finished — a page exists, so the editor takes its place.
     *
     * A replace rather than a push: the camera has nothing left to do, and leaving it in the
     * stack puts it between the editor and the document.
     */
    fun afterCapture(stack: List<Screen>, docId: Long, page: String): List<Screen> =
        replace(stack, Screen.Edit(docId, page))

    fun push(stack: List<Screen>, screen: Screen): List<Screen> = stack + screen

    fun replace(stack: List<Screen>, screen: Screen): List<Screen> =
        if (stack.isEmpty()) listOf(screen) else stack.dropLast(1) + screen

    /** False at the root, so the caller knows to let the system close the app instead. */
    fun pop(stack: List<Screen>): List<Screen> = if (stack.size <= 1) stack else stack.dropLast(1)
}
