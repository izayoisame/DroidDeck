package com.droiddeck.launcher.session

import com.droiddeck.launcher.R
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE, application = android.app.Application::class)
class SteamClientRemovalTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val arm get() = SessionPrefs.steamRoot(app, "arm64")
    private val x64 get() = SessionPrefs.steamRoot(app, "x86_64")

    @After fun idle() {
        SessionState.running = false
        SessionState.savingSnapshot = false
        SessionState.phase = SessionPhase.IDLE
    }

    private fun put(root: File, path: String) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText("kept")
    }

    private fun remove(): Boolean {
        val operation = checkNotNull(SteamClientRemoval.begin(app))
        return operation.run(null) { SteamClientRemoval.remove(app) }
    }

    @Test fun removesBothClientsAndResetsOnDemandInstallWithoutTouchingGameOrAccountFiles() {
        val kept = listOf(arm, x64).flatMap { root ->
            listOf(
                "steamapps/common/Game/game.exe", "steamapps/appmanifest_12.acf",
                "steamapps/compatdata/4294967290/pfx/save", "steamapps/compatdata/12/pfx/save",
                "compatibilitytools.d/Proton/proton", "userdata/42/config/shortcuts.vdf",
                "config/loginusers.vdf", "appcache/appinfo.vdf", "ssfn1234", "my-files/keep",
            ).map { put(root, it) }
        }
        assertFalse(SteamClientRemoval.present(app))
        val removed = listOf(
            put(arm, "steamrtarm64/steam"), put(arm, "package/droiddeck-installed"),
            put(arm, "package/droiddeck-cached"), put(arm, "package/droiddeck-download/part"),
            put(arm, "steamui/index.html"), put(x64, "steamrt64/steam"),
            put(x64, "package/steam_client_stable_steamrt64.installed"), put(x64, "ubuntu12_32/steam"),
        )
        assertTrue(NoSteamLaunch.steamInstalled(app))
        assertFalse(SteamClientPrefetch.pending(app))
        assertTrue(SteamRepair.queue(app))
        assertTrue(SteamClientRemoval.present(app))
        assertTrue(remove())
        assertFalse(SteamRepair.queued(app))
        assertFalse(NoSteamLaunch.steamInstalled(app))
        assertTrue(SteamClientPrefetch.pending(app))
        assertFalse(SteamClientRemoval.present(app))
        removed.forEach { assertFalse(it.path, it.exists()) }
        kept.forEach { assertEquals(it.path, "kept", it.readText()) }
        put(arm, "steamrtarm64/steam")
        put(arm, "package/droiddeck-installed")
        assertTrue(NoSteamLaunch.steamInstalled(app))
    }

    @Test fun clearsPartialPackagesAndLegacyStampsWithoutFollowingLinks() {
        val save = put(arm, "steamapps/compatdata/12/save")
        val partial = put(x64, "package/partial")
        assertTrue(SteamClientRemoval.present(app))
        val stamp = put(arm, "package/bannerlator-installed")
        val linked = arm.resolve("steamrtarm32").toPath()
        Files.createSymbolicLink(linked, save.parentFile!!.toPath())
        Files.createSymbolicLink(partial.toPath().resolveSibling("link"), save.parentFile!!.toPath())
        assertTrue(remove())
        assertFalse(Files.isSymbolicLink(linked))
        assertEquals("kept", save.readText())
        assertFalse(partial.exists())
        assertFalse(stamp.exists())
        assertFalse(SteamClientRemoval.present(app))
    }

    @Test fun onlyCleansRootsWithAClient() {
        val userFiles = put(arm, "bin/custom-tool")
        val installed = put(x64, "steamrt64/steam")
        assertTrue(remove())
        assertFalse(installed.exists())
        assertTrue(userFiles.exists())
        assertFalse(SteamClientRemoval.present(app))
    }

    @Test fun refusesRedirectedClientRootsBeforeDeletingAnything() {
        val installed = put(arm, "steamrtarm64/steam")
        val other = put(arm, "steamapps/common/Game/bin/game")
        x64.parentFile!!.mkdirs()
        Files.createSymbolicLink(x64.toPath(), arm.resolve("steamapps/common/Game").toPath())
        assertFalse(remove())
        assertTrue(installed.exists())
        assertTrue(other.exists())
        assertFalse(LinuxRuntimeInstaller.isBusy())
    }

    @Test fun refusesActiveStartingAndSavedSessionsAndExcludesOtherMaintenance() {
        val installed = put(arm, "steamrtarm64/steam")
        SessionState.running = true
        assertNull(SteamClientRemoval.begin(app))
        SessionState.running = false
        SessionState.phase = SessionPhase.STARTING_GUEST
        assertNull(SteamClientRemoval.begin(app))
        SessionState.phase = SessionPhase.IDLE
        SessionState.savingSnapshot = true
        assertNull(SteamClientRemoval.begin(app))
        SessionState.savingSnapshot = false
        val operation = checkNotNull(SteamClientRemoval.begin(app))
        assertEquals(app.getString(R.string.main_removing_named, app.getString(R.string.load_steam)), LinuxRuntimeInstaller.maintenanceStage())
        assertNull(SteamClientRemoval.begin(app))
        assertTrue(installed.exists())
        assertTrue(operation.run(null) { SteamClientRemoval.remove(app) })
        assertNull(LinuxRuntimeInstaller.maintenanceStage())
    }
}
