package com.warden

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The share message.
 *
 * Worth testing because of where it ends up: a chat, on someone else's phone, where a
 * broken link is a dead end that nobody can debug. The URL has to be exactly right and
 * has to be tappable — messaging clients are unreliable about auto-linking a URL that
 * sits inside a paragraph.
 */
class AppShareTest {

    private val server = "https://child.nvlf.uk"

    @Test
    fun `the download url is built from the configured server`() {
        assertEquals(
            "https://child.nvlf.uk/downloads/app-release.apk",
            AppShare.downloadUrl(server),
        )
    }

    @Test
    fun `a trailing slash does not produce a doubled separator`() {
        // The server URL is user-editable in Settings and gets stored trimmed, but a
        // typo there should not produce a link that 404s.
        assertEquals(
            "https://child.nvlf.uk/downloads/app-release.apk",
            AppShare.downloadUrl("https://child.nvlf.uk/"),
        )
        assertEquals(
            "https://example.test/downloads/app-release.apk",
            AppShare.downloadUrl("https://example.test///"),
        )
    }

    @Test
    fun `the url sits alone on its own line`() {
        // So a client that auto-links can find its boundaries.
        val lines = AppShare.message(server, "7K4M-9Q2P", "en").lines()

        assertTrue("the URL should be a line of its own", lines.contains(AppShare.downloadUrl(server)))
    }

    @Test
    fun `the english message carries the link and the code`() {
        val text = AppShare.message(server, "7K4M-9Q2P", "en")

        assertTrue(text.contains("https://child.nvlf.uk/downloads/app-release.apk"))
        assertTrue(text.contains("7K4M-9Q2P"))
        assertTrue(text.contains("Pairing code"))
    }

    @Test
    fun `the hebrew message is used by default`() {
        val hebrewText = AppShare.message(server, "7K4M-9Q2P", "he")

        assertTrue(hebrewText.contains("קוד צימוד"))
        assertTrue(hebrewText.contains("https://child.nvlf.uk/downloads/app-release.apk"))
        // The link is language-independent; it must survive whichever branch is taken.
        assertFalse(hebrewText.contains("Pairing code"))
    }

    @Test
    fun `without a code the message is just the link`() {
        // The Settings button has no pairing code to hand, and a dangling
        // "Pairing code: null" would be worse than saying nothing.
        for (language in listOf("he", "en")) {
            val text = AppShare.message(server, null, language)

            assertTrue(text.contains(AppShare.downloadUrl(server)))
            assertFalse("no code line expected: $text", text.contains("null"))
            assertFalse(text.contains("Pairing code"))
            assertFalse(text.contains("קוד צימוד"))
        }
    }

    @Test
    fun `an unknown language falls back to english rather than throwing`() {
        // Only "he" is special-cased, so anything else must land somewhere sensible.
        val text = AppShare.message(server, "ABCD-1234", "fr")

        assertTrue(text.contains("Install Warden"))
        assertTrue(text.contains("ABCD-1234"))
    }

    @Test
    fun `every message ends without a trailing blank line`() {
        // Some clients render a trailing newline as an empty bubble line.
        for (code in listOf(null, "7K4M-9Q2P")) {
            for (language in listOf("he", "en")) {
                val text = AppShare.message(server, code, language)
                assertFalse("trailing newline in: $text", text.endsWith("\n"))
            }
        }
    }

    @Test
    fun `a different server produces a different link`() {
        // The point of building it from the configured server: an install pointed
        // elsewhere must not share a link that goes to the wrong place.
        val other = AppShare.message("https://staging.example.test", null, "en")

        assertTrue(other.contains("https://staging.example.test/downloads/app-release.apk"))
        assertFalse(other.contains("child.nvlf.uk"))
    }
}
