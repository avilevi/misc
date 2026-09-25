package com.warden.updater

import com.warden.models.VersionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The self-update decision, and the two URLs it depends on.
 *
 * Both of these have already caused a real problem in the sibling app this is modelled
 * on, which is why they are pinned here:
 *
 *  * Without the `?v=` cache-buster, Cloudflare serves a republished APK from cache by
 *    extension and a fresh build stays invisible at the origin URL for hours.
 *  * Offering a `versionCode` that is not strictly greater produces a download that
 *    Android then refuses to install, because it will not downgrade.
 */
class UpdateCheckerTest {

    private val server = "https://child.nvlf.uk"

    @Test
    fun `the version manifest lives under the configured server`() {
        assertEquals(
            "https://child.nvlf.uk/downloads/version.json",
            UpdateChecker.versionUrl(server),
        )
    }

    @Test
    fun `a trailing slash on the server url does not double up`() {
        // The server URL is user-editable in Settings. A slip there should not produce a
        // link that 404s.
        assertEquals(UpdateChecker.versionUrl(server), UpdateChecker.versionUrl("$server/"))
        assertEquals(UpdateChecker.apkUrl(server, 5), UpdateChecker.apkUrl("$server/", 5))
    }

    @Test
    fun `the apk url is version-scoped`() {
        // This is not cosmetic. Cloudflare caches by extension, so without a
        // version-scoped query string a republished APK is served from cache and the
        // update simply never arrives.
        val url = UpdateChecker.apkUrl(server, 42)

        assertEquals("https://child.nvlf.uk/downloads/app-release.apk?v=42", url)
        assertTrue("the query string is the cache-buster", url.contains("?v=42"))
    }

    @Test
    fun `each version gets a distinct url`() {
        // The property the cache-busting relies on: a new build must never share a URL
        // with the previous one.
        val urls = (1..20).map { UpdateChecker.apkUrl(server, it) }
        assertEquals(20, urls.toSet().size)
    }

    @Test
    fun `a higher version is an update`() {
        assertTrue(UpdateChecker.isNewer(VersionInfo(versionCode = 10), currentVersionCode = 9))
        assertTrue(UpdateChecker.isNewer(VersionInfo(versionCode = 2), currentVersionCode = 1))
    }

    @Test
    fun `the same version is not an update`() {
        // Reinstalling the identical build would be a pointless download with no
        // visible effect, which reads as a broken update.
        assertFalse(UpdateChecker.isNewer(VersionInfo(versionCode = 9), currentVersionCode = 9))
    }

    @Test
    fun `an older version is not an update`() {
        // Android refuses to install a downgrade, so offering one means sending the user
        // through a download and an install prompt that are guaranteed to fail. A server
        // that has been rolled back must not trigger this.
        assertFalse(UpdateChecker.isNewer(VersionInfo(versionCode = 3), currentVersionCode = 9))
        assertFalse(UpdateChecker.isNewer(VersionInfo(versionCode = 0), currentVersionCode = 9))
    }

    @Test
    fun `a version manifest with no usable versionCode is ignored`() {
        // A truncated or malformed version.json must not be read as "version 0", and
        // must certainly not be read as an update.
        val empty = VersionInfo()
        assertFalse(empty.isValid)
        assertFalse(UpdateChecker.isNewer(empty, currentVersionCode = 1))

        assertFalse(UpdateChecker.isNewer(VersionInfo(versionCode = 0), currentVersionCode = 1))
        assertFalse(UpdateChecker.isNewer(VersionInfo(versionCode = -5), currentVersionCode = 1))
    }

    @Test
    fun `the version manifest parses from the server's actual shape`() {
        // What `build-and-publish.sh` writes.
        val json = """{"versionCode":12,"versionName":"1.12","buildDate":"2026-09-25T11:01:45Z"}"""
        val adapter = com.squareup.moshi.Moshi.Builder()
            .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
            .build()
            .adapter(VersionInfo::class.java)

        val info = adapter.fromJson(json)!!
        assertEquals(12, info.versionCode)
        assertEquals("1.12", info.versionName)
        assertEquals("2026-09-25T11:01:45Z", info.buildDate)
        assertTrue(info.isValid)
    }

    @Test
    fun `extra fields in the manifest do not break parsing`() {
        // The server may add fields; an older client must keep working.
        val json = """{"versionCode":3,"versionName":"1.3","buildDate":"x","notes":"something new"}"""
        val adapter = com.squareup.moshi.Moshi.Builder()
            .add(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
            .build()
            .adapter(VersionInfo::class.java)

        assertEquals(3, adapter.fromJson(json)!!.versionCode)
    }
}
