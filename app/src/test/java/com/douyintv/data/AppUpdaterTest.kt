package com.douyintv.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun isNewerVersion_comparesSemanticVersionsAccurately() {
        assertTrue(AppUpdater.isNewerVersion("v2.0.1", "2.0.0"))
        assertTrue(AppUpdater.isNewerVersion("2.1.0", "2.0.9"))
        assertTrue(AppUpdater.isNewerVersion("v10.0.0", "2.9.9"))
        assertFalse(AppUpdater.isNewerVersion("v2.0.0", "2.0.0"))
        assertFalse(AppUpdater.isNewerVersion("1.5.0", "2.0.0"))
        assertFalse(AppUpdater.isNewerVersion("2.0.0-debug", "2.0.0"))
    }

    @Test
    fun isValidApkMagic_acceptsZipHeaderAndRejectsHtmlOrShort() {
        val validApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        val htmlPage = "<!DOCTYPE html><html>".toByteArray()
        val shortBuf = byteArrayOf(0x50, 0x4B, 0x03)

        assertTrue(AppUpdater.isValidApkMagic(validApk, validApk.size))
        assertFalse(AppUpdater.isValidApkMagic(htmlPage, htmlPage.size))
        assertFalse(AppUpdater.isValidApkMagic(shortBuf, shortBuf.size))
    }
}
