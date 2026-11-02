package io.github.beeaann.dockos.emulation

import io.github.beeaann.dockos.privileged.Privileged

import android.Manifest
import android.content.ClipData
import android.content.pm.PackageManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.util.Log

sealed interface LaunchResult {
    data class Started(val emulatorPackage: String) : LaunchResult
    /** No emulator for this system is installed; [suggestPackage] is worth offering from the store. */
    data class NoEmulator(val system: GameSystem, val suggestPackage: String?) : LaunchResult
    data class Failed(val message: String) : LaunchResult
}

/**
 * Starts a game in its emulator, using the launch formats front-ends such as ES-DE and
 * Daijishō use. Every launch replaces whatever the emulator had open (CLEAR_TASK), so starting a
 * different game never resumes the previous one by accident.
 */
object EmulatorLauncher {
    private const val TAG = "DockOS/Emu"

    /** The emulator package [rom] would open in, or null if none is installed. */
    fun packageFor(rom: Rom): String? = rom.system?.let { Roms.emulatorFor(it)?.second }

    /**
     * @param path file path to hand over instead of the game's own, e.g. the copy made by
     * [stage] for an emulator that can't read the game's folder.
     */
    fun launch(context: Context, rom: Rom, options: Bundle? = null, path: String? = null): LaunchResult {
        val system = rom.system ?: return LaunchResult.Failed("Unknown system")
        val (emulator, pkg) = Roms.emulatorFor(system)
            ?: return LaunchResult.NoEmulator(system, suggestion(system))
        val uri = Uri.parse(rom.uri)
        val intent = when (val l = emulator.launch) {
            is Launch.RetroArch -> {
                val file = path ?: Roms.filePath(rom) ?: return LaunchResult.Failed("RetroArch can't open games from this folder. Use a folder on the phone or SD card.")
                @Suppress("DEPRECATION")
                val storage = Environment.getExternalStorageDirectory().path
                Intent(Intent.ACTION_MAIN)
                    .setClassName(pkg, Systems.RETROARCH_ACTIVITY)
                    .putExtra("ROM", file)
                    .putExtra("LIBRETRO", "/data/data/$pkg/cores/${l.core}")
                    .putExtra("CONFIGFILE", "$storage/Android/data/$pkg/files/retroarch.cfg")
            }
            is Launch.Extra -> {
                val value = if (l.path) {
                    path ?: Roms.filePath(rom) ?: return LaunchResult.Failed("${emulator.name} can't open games from this folder.")
                } else uri.toString()
                Intent(Intent.ACTION_MAIN).setClassName(pkg, l.activity).putExtra(l.key, value).apply {
                    // URI permissions only travel with an intent's data or ClipData, not extras.
                    if (!l.path) clipData = ClipData.newRawUri(rom.fileName, uri)
                }
            }
            is Launch.View -> Intent(Intent.ACTION_VIEW, uri).apply {
                if (l.activity != null) setClassName(pkg, l.activity) else setPackage(pkg)
            }
        }
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        return try {
            context.startActivity(intent, options)
            Roms.onLaunched(pkg, rom.key)
            LaunchResult.Started(pkg)
        } catch (t: Throwable) {
            Log.w(TAG, "launch ${rom.fileName} in $pkg failed", t)
            // The emulator's activity moved (renamed fork, new version): fall back to a plain VIEW.
            if (emulator.launch !is Launch.RetroArch && fallbackView(context, uri, pkg, options)) {
                Roms.onLaunched(pkg, rom.key)
                LaunchResult.Started(pkg)
            } else {
                LaunchResult.Failed("${emulator.name} couldn't open ${rom.title}")
            }
        }
    }

    /**
     * The emulator package when [rom] would be handed to it as a file path (RetroArch, some
     * standalone emulators) rather than a content URI. Those emulators read the file themselves
     * and need Android's "All files access"; without it they open to a black screen.
     */
    fun fileAccessPackage(rom: Rom): String? {
        val system = rom.system ?: return null
        val (emulator, pkg) = Roms.emulatorFor(system) ?: return null
        val usesPath = when (val l = emulator.launch) {
            is Launch.RetroArch -> true
            is Launch.Extra -> l.path
            is Launch.View -> false
        }
        return pkg.takeIf { usesPath }
    }

    /**
     * Whether [pkg] can be given "All files access" at all. Store builds (e.g. RetroArch from
     * Google Play) don't request it, so granting it has no effect: those get [stage]d copies.
     */
    fun canRequestFileAccess(context: Context, pkg: String): Boolean = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().contains(Manifest.permission.MANAGE_EXTERNAL_STORAGE)
    }.getOrDefault(false)

    /**
     * Copies [rom] (and, for .cue/.gdi/.m3u, the files it refers to) into [pkg]'s own media
     * folder, which every app can read without permissions, and returns the copy's path. Uses
     * enhanced mode (shell can write there; DockOS can't). An existing copy of the same size
     * is reused, so only the first launch pays for the copy. Null on failure.
     */
    suspend fun stage(rom: Rom, pkg: String): String? {
        val src = Roms.filePath(rom) ?: return null
        val srcDir = src.substringBeforeLast('/')
        @Suppress("DEPRECATION")
        val storage = Environment.getExternalStorageDirectory().path
        // A library kept inside the emulator's own media folder is readable as-is: no copy.
        if (src.startsWith("$storage/Android/media/$pkg/")) return src
        val dstDir = "$storage/Android/media/$pkg/DockOS/${rom.systemId}"
        val files = listOf(src.substringAfterLast('/')) + companions(src)
        val script = buildString {
            appendLine("set -e")
            for (f in files.distinct()) {
                val s = q("$srcDir/$f")
                val d = q("$dstDir/$f")
                appendLine("mkdir -p ${q("$dstDir/$f".substringBeforeLast('/'))}")
                appendLine("if [ ! -f $d ] || [ \"\$(stat -c %s $s)\" != \"\$(stat -c %s $d)\" ]; then cp $s $d; fi")
            }
        }
        val r = Privileged.exec(script, timeoutMs = 180_000)
        Log.i(TAG, "stage ${rom.fileName} for $pkg (${files.size} files) -> ${r?.exitCode} ${r?.output?.take(200)}")
        return if (r?.ok == true) "$dstDir/${files.first()}" else null
    }

    /** Files a playlist/sheet game needs next to it, as paths relative to its folder. */
    private suspend fun companions(path: String, depth: Int = 0): List<String> {
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("cue", "gdi", "m3u") || depth > 1) return emptyList()
        val text = Privileged.exec("head -c 65536 ${q(path)}", timeoutMs = 4_000)?.takeIf { it.ok }?.output ?: return emptyList()
        val names = when (ext) {
            "cue" -> CUE_FILE.findAll(text).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
            "gdi" -> text.lines().drop(1).mapNotNull { line ->
                GDI_TRACK.find(line.trim())?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            }
            else -> text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        }.map { it.replace('\\', '/') }.filter { !it.startsWith("/") && ".." !in it }
        val dir = path.substringBeforeLast('/')
        // An .m3u lists discs that are often .cue sheets with their own track files.
        return names + names.flatMap { n -> companions("$dir/$n", depth + 1).map { "${n.substringBeforeLast('/', "").let { p -> if (p.isEmpty()) "" else "$p/" }}$it" } }
    }

    /** Single-quotes [s] for the shell. */
    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private val CUE_FILE = Regex("""(?im)^\s*FILE\s+(?:"([^"]+)"|(\S+))""")
    private val GDI_TRACK = Regex("""^\d+\s+\d+\s+\d+\s+\d+\s+(?:"([^"]+)"|(\S+))""")

    /** Whether [pkg] has "All files access"; null when that can't be checked (no enhanced mode). */
    suspend fun hasFileAccess(pkg: String): Boolean? =
        Privileged.exec("appops get $pkg MANAGE_EXTERNAL_STORAGE", timeoutMs = 4_000)
            ?.takeIf { it.ok }?.output?.let { it.contains("MANAGE_EXTERNAL_STORAGE: allow") }

    /**
     * Grants "All files access" through enhanced mode (only after the player agreed). The
     * emulator is stopped too, because it checks the permission when it starts.
     */
    suspend fun grantFileAccess(pkg: String): Boolean =
        Privileged.exec("appops set $pkg MANAGE_EXTERNAL_STORAGE allow && am force-stop $pkg", timeoutMs = 4_000)?.ok == true

    /** Android's "All files access" page for [pkg], for granting it by hand. */
    fun fileAccessSettings(pkg: String): Intent =
        Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$pkg"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Brings the emulator back to the front without restarting the game. */
    fun resume(context: Context, emulatorPackage: String, options: Bundle? = null): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(emulatorPackage) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent, options) }.isSuccess
    }

    private fun fallbackView(context: Context, uri: Uri, pkg: String, options: Bundle?): Boolean = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION,
            ),
            options,
        )
    }.isSuccess

    private fun suggestion(system: GameSystem): String? =
        system.emulators.firstOrNull()?.let { if (it.launch is Launch.RetroArch) Systems.RETROARCH_STORE_PACKAGE else it.packages.first() }
}
