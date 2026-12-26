package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.R
import com.droiddeck.launcher.files.FileOps
import com.droiddeck.launcher.runtime.LinuxRuntimeInstaller
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

internal object SteamClientRemoval {
    // Both clients share their install directories with game libraries, prefixes and account data.
    private val clientMarkers = setOf("steamrtarm64", "steamrt64", "steam.sh", "steamui", "package")
    private val clientFiles = listOf(
        "steamrtarm32", "steamrt32",
        "linuxarm64", "linuxarm32", "linux64", "linux32", "ubuntu12_32", "ubuntu12_64",
        "bin", "clientui", "controller_base", "friends", "graphics", "public", "resource",
        "tenfoot", "steam_msg.sh", "steamdeps.txt", "steam.pid",
        ".steam-enable-steamrt64-client", ".crash",
    ) + clientMarkers

    private fun roots(context: Context) = listOf(
        SessionPrefs.steamRoot(context, "arm64"), SessionPrefs.steamRoot(context, "x86_64"),
    )

    private fun hasClient(root: File) = root.list()?.any { it in clientMarkers } == true

    fun present(context: Context): Boolean = roots(context).any(::hasClient)

    fun begin(context: Context): LinuxRuntimeInstaller.Maintenance? = synchronized(SteamClientPrefetch) {
        if (SteamClientPrefetch.running() || ProtonExtras.heldBySave(context)) return null
        val stage = context.getString(R.string.main_removing_named, context.getString(R.string.load_steam))
        LinuxRuntimeInstaller.beginMaintenance(context, stage)
    }

    fun remove(context: Context): String? {
        val failed = context.getString(R.string.xproton_remove_failed, context.getString(R.string.load_steam))
        if (!LinuxRuntimeInstaller.isMaintaining() || SessionState.running || SteamClientPrefetch.running()) return failed
        if (ProtonExtras.heldBySave(context)) return context.getString(R.string.cmgr_saved_session)
        val roots = roots(context)
        val files = context.filesDir
        for (root in roots) {
            var dir = root
            while (dir != files) {
                if (Files.isSymbolicLink(dir.toPath())) return failed
                dir = dir.parentFile ?: return failed
            }
        }
        for (root in roots) {
            if (!hasClient(root)) continue
            for (name in clientFiles) {
                val file = File(root, name)
                if (!Files.notExists(file.toPath(), NOFOLLOW_LINKS) && !FileOps.delete(file)) return failed
            }
        }
        if (!SteamRepair.cancel(context)) return failed
        Onboarding.finish(Onboarding.Step.STEAM)
        return null
    }
}
