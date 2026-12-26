package com.douyintv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DtvUpdateManagerTest {

    @Test
    fun versionComparisonHandlesSemanticVersions() {
        assertTrue(DtvUpdateManager.isNewerVersion("1.6.0", "1.5.0"))
        assertTrue(DtvUpdateManager.isNewerVersion("2.0.0", "1.9.9"))
        assertFalse(DtvUpdateManager.isNewerVersion("1.6.0", "1.6.0"))
        assertFalse(DtvUpdateManager.isNewerVersion("1.5.0", "1.6.0"))
    }

    @Test
    fun orderCandidatesPrioritizesVerifiedRouteWithoutDuplicates() {
        val direct = "https://github.com/zcc0402/DTV/releases/download/v1.6.0/app-release.apk"
        val mirror1 = "https://gh-proxy.com/$direct"
        val info = ReleaseInfo(
            versionName = "1.6.0",
            notes = "test",
            apkUrl = direct,
            assetName = "app-release.apk",
            verifiedRouteLabel = "加速镜像 1",
            verifiedDownloadUrl = mirror1
        )
        val ordered = DtvUpdateManager.orderCandidatesWithVerified(info)
        assertEquals(3, ordered.size)
        assertEquals(mirror1, ordered[0].second)
        assertEquals("加速镜像 1", ordered[0].first)
        assertEquals(direct, ordered[1].second)
    }
}
