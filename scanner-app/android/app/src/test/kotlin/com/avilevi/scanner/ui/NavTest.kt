package com.avilevi.scanner.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The back stack, asserted by walking the flow a user actually walks.
 *
 * This exists because of a real bug: a page was scanned, cropped and enhanced, the record was
 * written correctly to disk — and the app made it look lost. Finishing the editor popped to
 * the camera, and the library had been read once at launch and never again, so the new
 * document was not in the list either. Every screen involved looked plausible on its own.
 *
 * The stack is the thing that was wrong, so the stack is the thing worth asserting. `Screen`
 * is a sealed interface of data classes with no Android in it, which is what lets this run
 * as a plain JVM test with no device.
 */
class NavTest {

    private val doc = 42L

    @Test
    fun `a new scan puts the document under the camera`() {
        val stack = Nav.newScan(doc)
        assertEquals(listOf(Screen.Document(doc), Screen.Capture(doc)), stack)
    }

    @Test
    fun `finishing the editor returns to the document, not to the camera`() {
        // The whole flow, in order. This is the assertion that would have caught it: with the
        // camera pushed on its own, `Done` landed back in front of a viewfinder and the page
        // the user had just made was nowhere to be seen.
        var stack = listOf<Screen>(Screen.Library)

        stack = Nav.push(stack, Screen.Document(doc))
        stack = Nav.push(stack, Screen.Capture(doc))
        stack = Nav.afterCapture(stack, doc, "p000")
        assertEquals(Screen.Edit(doc, "p000"), stack.last())

        stack = Nav.pop(stack)
        assertEquals(
            "Done must land on the document that holds the page",
            Screen.Document(doc),
            stack.last(),
        )
    }

    @Test
    fun `the camera is not left on the stack after a capture`() {
        val stack = Nav.afterCapture(
            listOf(Screen.Library, Screen.Document(doc), Screen.Capture(doc)),
            doc,
            "p000",
        )
        assertTrue("the camera is still in the stack: $stack", stack.none { it is Screen.Capture })
    }

    @Test
    fun `cameras never stack up, however many pages are added`() {
        // "Add page" from the document, twice. The property is asserted at every step rather
        // than at the end: what matters is not the final shape of the stack but that it never
        // passes through a state with two cameras in it, because each one of those is a
        // screen the user has to back out of to get to their pages.
        var stack = listOf<Screen>(Screen.Library, Screen.Document(doc))
        val seen = mutableListOf<List<Screen>>()

        stack = Nav.push(stack, Screen.Capture(doc)).also { seen += it }
        stack = Nav.afterCapture(stack, doc, "p001").also { seen += it }
        stack = Nav.pop(stack).also { seen += it }
        stack = Nav.push(stack, Screen.Capture(doc)).also { seen += it }
        stack = Nav.afterCapture(stack, doc, "p002").also { seen += it }

        seen.forEach { s ->
            assertTrue("two cameras at once: $s", s.count { it is Screen.Capture } <= 1)
        }
        assertEquals("the camera should not survive the second capture", 0, stack.count { it is Screen.Capture })
        assertEquals(Screen.Edit(doc, "p002"), stack.last())
        assertEquals(Screen.Document(doc), Nav.pop(stack).last())
    }

    @Test
    fun `the root cannot be popped`() {
        // Back at the library the caller has to finish the activity; popping the root would
        // leave an empty stack and `last()` would throw.
        val root = listOf<Screen>(Screen.Library)
        assertEquals(root, Nav.pop(root))
        assertEquals(root, Nav.pop(Nav.pop(root)))
    }

    @Test
    fun `replacing into an empty stack yields that screen, not an empty list`() {
        assertEquals(
            listOf(Screen.Library),
            Nav.replace(emptyList(), Screen.Library),
        )
    }
}
