package com.droiddeck.launcher.session

import android.content.Context
import android.os.Environment
import android.os.Process
import android.util.Log
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional, user-enabled root fast-path that runs the Linux session through `su` + `libddrootexec.so`,
 * keeping UID 0 (root) for full read/write access across `/data/media/0` subdirectories regardless of
 * per-app owner/mode while setting the primary GID to the app's own GID (plus `media_rw`
 * supplementary groups, `umask 0002`, and `AT_SECURE=0` so ld.so honors LD_PRELOAD), and rewrites
 * `/storage/emulated/<user>` binds to the underlying ext4/f2fs `/data/media/<user>` path (and
 * external `/storage/<UUID>` to `/mnt/media_rw/<UUID>` when accessible) to completely bypass
 * Android's MediaProvider FUSE layer.
 */
object RootStorage {
    private const val TAG = "RootStorage"
    private const val HELPER_NAME = "libddrootexec.so"
    private val EMULATED_RE = Regex("^/storage/emulated/(\\d+)(/.*)?$")
    private val EXTRA_GIDS = intArrayOf(
        1023, // AID_MEDIA_RW (/data/media/0 and /mnt/media_rw/*)
        1078, // AID_EXT_DATA_RW
        1079, // AID_EXT_OBB_RW
        1015, // AID_SDCARD_RW
        9997, // AID_EVERYBODY
        3003, // AID_INET
    )
    private val specSeq = AtomicLong(0L)

    class Session(
        val suPrefix: List<String>,
        val emulatedRoot: String,
        val realRoot: String,
        val extraRewrites: Map<String, String> = emptyMap(),
    ) {
        fun rewritePath(path: String): String =
            rewriteHostPath(path, emulatedRoot, realRoot, extraRewrites)

        fun rewriteBinds(specs: List<String>): List<String> =
            rewriteBindSpecs(specs, emulatedRoot, realRoot, extraRewrites)
    }

    sealed class ProbeResult {
        class Success(val suPrefix: List<String>, val emulatedRoot: String, val realRoot: String) : ProbeResult()
        class Failure(val reason: String) : ProbeResult()
    }

    /** Active root direct-storage session while a Linux session is running; null otherwise. */
    @Volatile var activeSession: Session? = null

    fun helperFile(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, HELPER_NAME)

    internal fun realEmulatedPath(storagePath: String): String? {
        val clean = storagePath.trimEnd('/')
        val match = EMULATED_RE.matchEntire(clean) ?: return null
        val userId = match.groupValues[1]
        val rest = match.groupValues[2]
        return "/data/media/$userId$rest"
    }

    internal fun rewriteHostPath(
        path: String,
        emulatedRoot: String,
        realRoot: String,
        extraRewrites: Map<String, String> = emptyMap(),
    ): String {
        val normEmulated = emulatedRoot.trimEnd('/')
        val normReal = realRoot.trimEnd('/')
        if (path == normEmulated) return normReal
        if (path.startsWith("$normEmulated/")) return normReal + path.removePrefix(normEmulated)
        for ((from, to) in extraRewrites) {
            val f = from.trimEnd('/')
            val t = to.trimEnd('/')
            if (path == f) return t
            if (path.startsWith("$f/")) return t + path.removePrefix(f)
        }
        return path
    }

    internal fun rewriteBindSpecs(
        specs: List<String>,
        emulatedRoot: String,
        realRoot: String,
        extraRewrites: Map<String, String> = emptyMap(),
    ): List<String> {
        val normEmulated = emulatedRoot.trimEnd('/')
        val normReal = realRoot.trimEnd('/')
        val out = ArrayList<String>(specs.size + 2)
        var hasEmulatedDst = false
        var hasSdcardDst = false
        for (spec in specs) {
            val colon = spec.indexOf(':')
            if (colon < 0) {
                val clean = spec.trimEnd('/')
                val rewritten = rewriteHostPath(clean, normEmulated, normReal, extraRewrites)
                if (rewritten != clean) {
                    out.add("$rewritten:$clean")
                    if (clean == normEmulated) hasEmulatedDst = true
                    if (clean == "/sdcard") hasSdcardDst = true
                } else {
                    out.add(spec)
                }
            } else {
                val src = spec.substring(0, colon)
                val dst = spec.substring(colon + 1)
                val rewrittenSrc = rewriteHostPath(src, normEmulated, normReal, extraRewrites)
                out.add("$rewrittenSrc:$dst")
                val cleanDst = dst.trimEnd('/')
                if (cleanDst == normEmulated) hasEmulatedDst = true
                if (cleanDst == "/sdcard") hasSdcardDst = true
            }
        }
        if (!hasEmulatedDst) out.add("$normReal:$normEmulated")
        if (!hasSdcardDst) out.add("$normReal:/sdcard")
        for ((from, to) in extraRewrites) {
            val f = from.trimEnd('/')
            val t = to.trimEnd('/')
            if (out.none { it.endsWith(":$f") }) out.add("$t:$f")
        }
        return out
    }

    internal fun parseStatusGroups(statusText: String): List<Int> {
        for (line in statusText.lineSequence()) {
            if (!line.startsWith("Groups:")) continue
            return line.removePrefix("Groups:").trim()
                .split(Regex("\\s+"))
                .mapNotNull { it.toIntOrNull() }
        }
        return emptyList()
    }

    internal fun buildSupplementaryGroups(appGid: Int, existing: List<Int>): IntArray {
        val merged = LinkedHashSet<Int>()
        merged.add(appGid)
        existing.forEach { if (it >= 0) merged.add(it) }
        EXTRA_GIDS.forEach { merged.add(it) }
        return merged.take(64).toIntArray()
    }

    fun currentSupplementaryGroups(): IntArray {
        val status = runCatching { File("/proc/self/status").readText() }.getOrDefault("")
        return buildSupplementaryGroups(Process.myUid(), parseStatusGroups(status))
    }

    internal fun encodeSpec(
        uid: Int,
        gid: Int,
        groups: IntArray,
        pidFile: String,
        cwd: String,
        probeDir: String,
        env: Map<String, String>,
        argv: List<String>,
    ): ByteArray {
        val out = ByteArrayOutputStream(4096)
        fun field(s: String) {
            out.write(s.toByteArray(StandardCharsets.UTF_8))
            out.write(0)
        }
        field("DDROOT1")
        field(uid.toString())
        field(gid.toString())
        field(groups.joinToString(","))
        field(pidFile)
        field(cwd)
        field(probeDir)
        field(env.size.toString())
        for ((k, v) in env) field("$k=$v")
        field(argv.size.toString())
        for (arg in argv) field(arg)
        return out.toByteArray()
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\"'\"'") + "'"

    private fun nextSpecFile(context: Context, prefix: String): File {
        val dir = LinuxRuntime.sessionRoot(context).apply { mkdirs() }
        return File(dir, "$prefix-${Process.myPid()}-${specSeq.incrementAndGet()}.spec")
    }

    private fun runProbe(
        context: Context,
        helper: File,
        suPrefix: List<String>,
        probeDir: String,
        timeoutSec: Long,
    ): Pair<Boolean, String> {
        val spec = nextSpecFile(context, "root-probe")
        return try {
            val gid = Process.myUid()
            spec.writeBytes(
                encodeSpec(
                    uid = 0,
                    gid = gid,
                    groups = currentSupplementaryGroups(),
                    pidFile = "",
                    cwd = "",
                    probeDir = probeDir,
                    env = emptyMap(),
                    argv = emptyList(),
                ),
            )
            spec.setReadable(true, true)
            val cmd = suPrefix + listOf("${shellQuote(helper.path)} ${shellQuote(spec.path)}")
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val outBuf = StringBuilder()
            val reader = Thread({
                runCatching { proc.inputStream.bufferedReader().use { outBuf.append(it.readText()) } }
            }, "root-probe-io").apply { isDaemon = true; start() }
            val done = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) {
                proc.destroyForcibly()
                return false to "su timed out"
            }
            reader.join(500)
            val text = outBuf.toString().trim()
            val ok = proc.exitValue() == 0 && text.lines().any { it.trim() == "OK" }
            ok to (text.ifBlank { "exit ${proc.exitValue()}" })
        } catch (e: Exception) {
            false to (e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { spec.delete() }
        }
    }

    fun probe(context: Context, timeoutSec: Long = 15L): ProbeResult {
        val helper = helperFile(context)
        if (!helper.isFile) return ProbeResult.Failure("libddrootexec.so missing")
        val emulatedRoot = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val realRoot = realEmulatedPath(emulatedRoot)
            ?: return ProbeResult.Failure("unsupported storage path: $emulatedRoot")
        val probeDir = if (File(emulatedRoot, "Android").isDirectory) "$realRoot/Android" else realRoot
        val candidates = listOf(
            listOf("su", "--mount-master", "-c"),
            listOf("su", "-c"),
        )
        var lastError = "su unavailable"
        for (suPrefix in candidates) {
            val (ok, detail) = runProbe(context, helper, suPrefix, probeDir, timeoutSec)
            if (ok) return ProbeResult.Success(suPrefix, emulatedRoot, realRoot)
            lastError = detail
            if ("timed out" in detail) break
        }
        return ProbeResult.Failure(lastError)
    }

    fun resolveForSession(context: Context): Session? {
        if (!SessionPrefs.rootDirectStorage(context)) return null
        return when (val result = probe(context, timeoutSec = 5L)) {
            is ProbeResult.Failure -> {
                Log.w(TAG, "root direct storage unavailable this session (${result.reason}); falling back to FUSE storage")
                null
            }
            is ProbeResult.Success -> {
                val helper = helperFile(context)
                val extras = LinkedHashMap<String, String>()
                val storageDir = File("/storage")
                storageDir.listFiles()?.forEach { child ->
                    val name = child.name
                    if (name == "emulated" || name == "self" || name.startsWith(".")) return@forEach
                    val raw = "/mnt/media_rw/$name"
                    val (ok, _) = runProbe(context, helper, result.suPrefix, raw, timeoutSec = 2L)
                    if (ok) extras["/storage/$name"] = raw
                }
                Session(result.suPrefix, result.emulatedRoot, result.realRoot, extras)
            }
        }
    }

    fun prepareWrappedCommand(
        context: Context,
        session: Session,
        command: List<String>,
        env: Map<String, String>,
        cwd: String,
        pidFile: File? = null,
    ): List<String> {
        val helper = helperFile(context)
        val spec = nextSpecFile(context, "root-exec")
        val gid = Process.myUid()
        val wrappedEnv = LinkedHashMap(env).apply { put("DD_ROOT_DIRECT_STORAGE", "1") }
        spec.writeBytes(
            encodeSpec(
                uid = 0,
                gid = gid,
                groups = currentSupplementaryGroups(),
                pidFile = pidFile?.path.orEmpty(),
                cwd = cwd,
                probeDir = "",
                env = wrappedEnv,
                argv = command,
            ),
        )
        spec.setReadable(true, true)
        return session.suPrefix + listOf("${shellQuote(helper.path)} ${shellQuote(spec.path)}")
    }

    fun waitForRealPid(pidFile: File, fallbackPid: Int, timeoutMs: Long = 2500L): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (pidFile.isFile) {
                val text = runCatching { pidFile.readText() }.getOrNull()
                if (text != null && text.endsWith("\n")) {
                    val parsed = text.trim().toIntOrNull()
                    runCatching { pidFile.delete() }
                    if (parsed != null && parsed > 1) return parsed
                    break
                }
            }
            try {
                Thread.sleep(20)
            } catch (_: InterruptedException) {
                break
            }
        }
        runCatching { pidFile.delete() }
        return fallbackPid
    }

    internal fun buildTeardownScript(
        pids: List<Int>,
        appUid: Int,
        fixupPaths: List<String>,
    ): String {
        val validPids = pids.filter { it > 1 }.distinct()
        val sb = StringBuilder(1024)
        if (validPids.isNotEmpty()) {
            val roots = validPids.joinToString(" ")
            sb.append(
                """
                roots=""
                for p in $roots; do
                  [ -d "/proc/${'$'}p" ] && roots="${'$'}roots ${'$'}p"
                done
                if [ -n "${'$'}roots" ]; then
                  all=""
                  frontier="${'$'}roots"
                  while [ -n "${'$'}frontier" ]; do
                    next=""
                    for d in /proc/[0-9]*; do
                      p="${'$'}{d#/proc/}"
                      [ -r "${'$'}d/stat" ] || continue
                      read -r s < "${'$'}d/stat" 2>/dev/null || continue
                      rest="${'$'}{s##*) }"
                      set -- ${'$'}rest
                      pp="${'$'}2"
                      case " ${'$'}frontier " in
                        *" ${'$'}pp "*)
                          case " ${'$'}roots ${'$'}all ${'$'}next " in
                            *" ${'$'}p "*) ;;
                            *) next="${'$'}next ${'$'}p" ;;
                          esac
                          ;;
                      esac
                    done
                    all="${'$'}all ${'$'}next"
                    frontier="${'$'}next"
                  done
                  wines=""
                  for p in ${'$'}all; do
                    read -r c < "/proc/${'$'}p/comm" 2>/dev/null || continue
                    case "${'$'}c" in
                      wineserver*) kill -15 "${'$'}p" 2>/dev/null; wines="${'$'}wines ${'$'}p" ;;
                    esac
                  done
                  if [ -n "${'$'}wines" ]; then
                    i=0
                    while [ "${'$'}i" -lt 15 ]; do
                      alive=0
                      for p in ${'$'}wines; do
                        [ -d "/proc/${'$'}p" ] && alive=1 && break
                      done
                      [ "${'$'}alive" -eq 0 ] && break
                      sleep 0.1 2>/dev/null || sleep 1
                      i=${'$'}((i + 1))
                    done
                  fi
                  for p in ${'$'}roots; do
                    kill -15 "${'$'}p" 2>/dev/null
                  done
                  i=0
                  while [ "${'$'}i" -lt 15 ]; do
                    alive=0
                    for p in ${'$'}roots; do
                      [ -d "/proc/${'$'}p" ] && alive=1 && break
                    done
                    [ "${'$'}alive" -eq 0 ] && break
                    sleep 0.1 2>/dev/null || sleep 1
                    i=${'$'}((i + 1))
                  done
                  for p in ${'$'}roots ${'$'}all; do
                    kill -9 "${'$'}p" 2>/dev/null
                  done
                fi
                """.trimIndent(),
            )
            sb.append('\n')
        }
        if (appUid > 0) {
            for (path in fixupPaths.distinct()) {
                if (path.isBlank()) continue
                val q = shellQuote(path)
                sb.append("[ -e ").append(q).append(" ] && chown -R ").append(appUid).append(':').append(appUid)
                    .append(' ').append(q).append(" 2>/dev/null || true\n")
            }
        }
        return sb.toString()
    }

    /**
     * Tears down root-owned guest processes (and their descendants, flushing wineserver first)
     * and restores ownership of session/log/runtime directories back to [appUid] so log collection
     * and subsequent non-root sessions remain fully accessible.
     */
    fun teardownRootProcessTree(
        suPrefix: List<String>,
        pids: List<Int>,
        appUid: Int,
        fixupDirs: List<File>,
        timeoutSec: Long = 8L,
    ) {
        val script = buildTeardownScript(pids, appUid, fixupDirs.map { it.path })
        if (script.isBlank()) return
        try {
            val proc = ProcessBuilder(suPrefix + listOf(script)).redirectErrorStream(true).start()
            val drained = Thread({
                runCatching { proc.inputStream.bufferedReader().use { it.readText() } }
            }, "root-teardown-io").apply { isDaemon = true; start() }
            if (!proc.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                Log.w(TAG, "root teardown timed out after ${timeoutSec}s")
                proc.destroyForcibly()
            }
            drained.join(300)
        } catch (e: Exception) {
            Log.w(TAG, "root teardown failed: ${e.message}")
        }
    }
}
