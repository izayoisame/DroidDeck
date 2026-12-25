package com.droiddeck.launcher.runtime

import com.droiddeck.launcher.BuildConfig
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DesktopCatalogTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun desktopNeedsTheCompleteCurrentPinnedPackage() {
        val root = temporary.root
        val kwin = File(root, "usr/bin/kwin_wayland").apply {
            parentFile.mkdirs()
            writeText("fixture")
        }
        val marker = File(root, ".droiddeck-pkg-${DesktopCatalog.DESKTOP_ID}")
        assertFalse(DesktopCatalog.desktopInstalled(root))
        marker.writeText("older-package")
        assertFalse(DesktopCatalog.desktopInstalled(root))
        marker.writeText("${BuildConfig.DESKTOP_KDE_TAG}\n")
        assertTrue(DesktopCatalog.desktopInstalled(root))
        val pending = File(root, DesktopRemoval.PENDING).apply { writeText(BuildConfig.DESKTOP_KDE_TAG) }
        assertFalse(DesktopCatalog.desktopInstalled(root))
        pending.delete()
        assertTrue(DesktopCatalog.desktopInstalled(root))
        kwin.delete()
        assertFalse(DesktopCatalog.desktopInstalled(root))
    }

    @Test fun anInterruptedInstallIsFoundAgainWithEverythingNeededToFinishIt() {
        val root = temporary.root
        val entry = DesktopCatalog.Entry(
            DesktopCatalog.DESKTOP_ID, "Desktop", 1, "desktop-kde-r2", "tar",
            "https://example.invalid/desktop-kde.tar.zst", "a".repeat(64), 846933224L, "", "", "",
        )
        assertTrue(DesktopCatalog.interrupted(root).isEmpty())
        File(root, ".droiddeck-pkg-${entry.id}.installing").writeText(DesktopCatalog.entryJson(entry).toString())
        File(root, ".droiddeck-pkg-emulators.installing").writeText("not json")
        File(root, ".droiddeck-pkg-emulators").writeText("1")

        val found = DesktopCatalog.interrupted(root).single()

        assertEquals(entry.id, found.id)
        assertEquals(entry.version, found.version)
        assertEquals(entry.url, found.url)
        assertEquals(entry.sha256, found.sha256)
        assertEquals(entry.size, found.size)
        assertEquals(entry.kind, found.kind)
    }

    @Test fun protonExperimentalIsOnDemandAndRemovable() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = LinuxRuntime.rootDir(context)
        val steam = File(root, "root/.local/share/Steam")
        val depot = File(steam, "steamapps/common/${DesktopCatalog.PROTON_SEED_NAME}")
        val manifest = File(steam, "steamapps/appmanifest_${DesktopCatalog.PROTON_SEED_APPID}.acf")
        val wrapper = File(steam, "compatibilitytools.d/droiddeck-proton-arm64")
        val marker = File(root, ".droiddeck-pkg-${DesktopCatalog.PROTON_SEED_ID}")
        File(depot, "files/lib/wine").mkdirs()
        File(depot, "proton").writeText("#!/bin/sh\n")
        manifest.parentFile?.mkdirs()
        manifest.writeText("\"AppState\" { \"appid\" \"4427310\" }\n")
        wrapper.mkdirs()
        File(wrapper, "droiddeck-proton").writeText("#!/bin/sh\n")
        marker.writeText("25502785\n")

        assertFalse(DesktopCatalog.protonSeedNeeded(context))
        assertTrue(DesktopCatalog.protonSeedInstalled(context))
        assertTrue(DesktopCatalog.removeProtonSeed(context))
        assertFalse(DesktopCatalog.protonSeedInstalled(context))
        assertFalse(depot.exists())
        assertFalse(manifest.exists())
        assertFalse(wrapper.exists())
        assertFalse(marker.exists())
    }
}

