package com.hcexport.wear.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WatchUpdateTest {

    private val json = """{"versionCode": 109, "versionName": "1.109", "buildDate": "2026-12-08T15:00:00Z"}"""

    @Test
    fun aNewerWatchBuildIsOffered() {
        assertEquals(
            WatchUpdateInfo(109, "1.109"),
            WatchUpdate.parseVersionJson(json, installedCode = 108),
        )
    }

    @Test
    fun theSameOrAnOlderBuildIsNotOffered() {
        assertNull(WatchUpdate.parseVersionJson(json, installedCode = 109))
        assertNull(WatchUpdate.parseVersionJson(json, installedCode = 110))
    }

    @Test
    fun aMalformedDocumentOffersNothing() {
        assertNull(WatchUpdate.parseVersionJson("<html>not found</html>", installedCode = 1))
        assertNull(WatchUpdate.parseVersionJson("{}", installedCode = 1))
    }

    @Test
    fun theApkUrlIsVersionedSoTheCdnCannotServeTheOldBuild() {
        assertEquals(
            "https://downloads.nvlf.uk/hc-sync/wear-release.apk?v=109",
            WatchUpdate.apkUrl(109),
        )
    }
}
