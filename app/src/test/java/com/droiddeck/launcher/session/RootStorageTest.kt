package com.droiddeck.launcher.session

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class RootStorageTest {
    @Test
    fun realEmulatedPath_mapsMultiUserPaths() {
        assertEquals("/data/media/0", RootStorage.realEmulatedPath("/storage/emulated/0"))
        assertEquals("/data/media/0", RootStorage.realEmulatedPath("/storage/emulated/0/"))
        assertEquals("/data/media/10/Games", RootStorage.realEmulatedPath("/storage/emulated/10/Games"))
        assertNull(RootStorage.realEmulatedPath("/storage/1234-5678"))
        assertNull(RootStorage.realEmulatedPath("/data/user/0"))
    }

    @Test
    fun rewriteBindSpecs_rewritesIdentityAndMappedBindsWithoutBreakingOtherMounts() {
        val input = listOf(
            "/dev",
            "/storage/emulated/0",
            "/storage/emulated/0:/root/Storage",
            "/storage/emulated/0/Games:/root/Games",
            "/storage/ABCD-1234/Steam:/mnt/droiddeck-sd",
            "/data/user/0/com.droiddeck.launcher/files/linuxfs:/root/private",
        )
        val out = RootStorage.rewriteBindSpecs(
            specs = input,
            emulatedRoot = "/storage/emulated/0",
            realRoot = "/data/media/0",
            extraRewrites = mapOf("/storage/ABCD-1234" to "/mnt/media_rw/ABCD-1234"),
        )
        assertTrue("/dev" in out)
        assertTrue("/data/media/0:/storage/emulated/0" in out)
        assertTrue("/data/media/0:/root/Storage" in out)
        assertTrue("/data/media/0/Games:/root/Games" in out)
        assertTrue("/mnt/media_rw/ABCD-1234/Steam:/mnt/droiddeck-sd" in out)
        assertTrue("/mnt/media_rw/ABCD-1234:/storage/ABCD-1234" in out)
        assertTrue("/data/media/0:/sdcard" in out)
        assertTrue("/data/user/0/com.droiddeck.launcher/files/linuxfs:/root/private" in out)
    }

    @Test
    fun parseAndBuildSupplementaryGroups_includesMediaRwAndAppGid() {
        val status = "Name:\tdroiddeck\nUid:\t10285\t10285\nGroups:\t3003 9997 20285 50285 \n"
        val parsed = RootStorage.parseStatusGroups(status)
        assertEquals(listOf(3003, 9997, 20285, 50285), parsed)
        val merged = RootStorage.buildSupplementaryGroups(10285, parsed)
        assertEquals(10285, merged[0])
        assertTrue(1023 in merged)
        assertTrue(1078 in merged)
        assertTrue(3003 in merged)
        assertTrue(20285 in merged)
    }

    @Test
    fun encodeSpec_encodesNullDelimitedFieldsWithUtf8() {
        val bytes = RootStorage.encodeSpec(
            uid = 10285,
            gid = 10285,
            groups = intArrayOf(10285, 1023),
            pidFile = "/tmp/p.pid",
            cwd = "/data/media/0/游戏",
            probeDir = "",
            env = linkedMapOf("A" to "1", "LANG" to "zh_CN.UTF-8"),
            argv = listOf("/usr/bin/env", "游戏.exe"),
        )
        val fields = String(bytes, StandardCharsets.UTF_8).split('\u0000').dropLast(1)
        assertArrayEquals(
            arrayOf(
                "DDROOT1", "10285", "10285", "10285,1023",
                "/tmp/p.pid", "/data/media/0/游戏", "",
                "2", "A=1", "LANG=zh_CN.UTF-8",
                "2", "/usr/bin/env", "游戏.exe",
            ),
            fields.toTypedArray(),
        )
    }

    @Test
    fun buildTeardownScript_flushesWineserverKillsTreeAndFixesOwnership() {
        val script = RootStorage.buildTeardownScript(
            pids = listOf(2622, 2612, -1, 2622),
            appUid = 10387,
            fixupPaths = listOf(
                "/data/user/0/com.droiddeck.launcher/files/logs/test'dir",
                "/data/user/0/com.droiddeck.launcher/files/session",
            ),
        )
        assertTrue(script.contains("for p in 2622 2612; do"))
        assertTrue(script.contains("wineserver*"))
        assertTrue(script.contains("kill -15"))
        assertTrue(script.contains("kill -9"))
        assertTrue(script.contains("chown -R 10387:10387 '/data/user/0/com.droiddeck.launcher/files/logs/test'\"'\"'dir'"))
        assertTrue(script.contains("chown -R 10387:10387 '/data/user/0/com.droiddeck.launcher/files/session'"))
    }
}
