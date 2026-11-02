package io.github.beeaann.dockos.library

import android.content.pm.ApplicationInfo
import java.io.File
import java.util.zip.ZipFile

/**
 * Recognises games that don't declare themselves as games in their manifest (most don't), from
 * how they're built: the engine's launch activity or its native libraries. Catches sideloaded
 * games no store has classified, e.g. native ports.
 */
internal object GameDetection {
    /** Launch activities of game engines and native game frameworks (prefix match). */
    private val ENGINE_ACTIVITIES = listOf(
        "com.unity3d.player.",                     // Unity
        "com.epicgames.",                          // Unreal Engine
        "org.godotengine.",                        // Godot
        "org.cocos2dx.", "com.cocos.",             // Cocos
        "org.libsdl.app.",                         // SDL
        "com.badlogic.gdx.",                       // libGDX
        "com.yoyogames.",                          // GameMaker
        "org.love2d.",                             // LOVE
        "android.app.NativeActivity",              // pure native games
        "com.google.androidgamesdk.GameActivity",  // Android Game Development Kit
    ).map { it.lowercase() }

    /** Native libraries only game engines ship. */
    private val ENGINE_LIBS = setOf(
        "libunity.so", "libil2cpp.so", "libUE4.so", "libUnreal.so", "libgodot_android.so",
        "libcocos2dcpp.so", "libcocos2djs.so", "libcocos.so", "libgdx.so", "libSDL2.so",
        "libyoyo.so", "liblove.so",
    )

    fun byActivity(launchActivity: String?): Boolean {
        val name = launchActivity?.lowercase() ?: return false
        return ENGINE_ACTIVITIES.any { name.startsWith(it) }
    }

    /** Looks for engine libraries, extracted or still inside the APK. Slower: callers cache it. */
    fun byLibraries(info: ApplicationInfo): Boolean {
        info.nativeLibraryDir?.let { dir ->
            File(dir).list()?.let { files -> if (files.any { it in ENGINE_LIBS }) return true }
        }
        val apks = listOfNotNull(info.sourceDir) + info.splitSourceDirs.orEmpty()
        return apks.any { apk ->
            runCatching {
                ZipFile(apk).use { zip ->
                    zip.entries().asSequence().any { e ->
                        e.name.startsWith("lib/") && e.name.substringAfterLast('/') in ENGINE_LIBS
                    }
                }
            }.getOrDefault(false)
        }
    }

    /**
     * Package names under the "Game:" headings of Samsung's `dumpsys gamemanager`: the
     * "Package Data in SGM" table and the "App Category in PackageManager" table. Only the
     * main user's (0) entries.
     */
    fun parseSamsungGames(dump: String): Set<String> {
        val games = mutableSetOf<String>()
        var inGames = false
        for (line in dump.lineSequence()) {
            val t = line.trim()
            if (t.endsWith(":")) {
                // Headings: "Game:", "Game (Manifest excluded):", "SecGameFamily:", ...
                inGames = t == "Game:" || t.startsWith("Game (")
                continue
            }
            if (!inGames || t.isEmpty() || t.startsWith("-") || t.startsWith("UserId") || t.startsWith("Installer")) continue
            val parts = t.split(WHITESPACE)
            val pkg = parts.last()
            if (PACKAGE.matches(pkg) && parts.dropLast(1).any { it == "0" || it.startsWith("0,") }) games += pkg
        }
        return games
    }

    private val WHITESPACE = Regex("""\s+""")
    private val PACKAGE = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+""")
}
