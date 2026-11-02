package io.github.beeaann.dockos.library

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Bundle
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.edit
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import io.github.beeaann.dockos.emulation.Rom
import io.github.beeaann.dockos.emulation.Systems
import io.github.beeaann.dockos.privileged.Privileged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Tile artwork plus a representative color used to tint the dashboard background. */
data class Art(val bitmap: ImageBitmap, val color: Int?, val isBanner: Boolean)

data class AppEntry(
    /** Package name, or a `rom:` key for an emulated game. */
    val packageName: String,
    val label: String,
    val isGame: Boolean,
    val lastPlayed: Long,
    /** Set for emulated games: the file and its system. */
    val rom: Rom? = null,
)

/**
 * Discovers launchable apps and sorts games from regular apps. An app is a game when, in order:
 *  1. the player said so (Move to Games / Move to Apps), which always wins;
 *  2. it is an emulator: never a game itself, its games get their own tiles;
 *  3. its manifest says so (category or the legacy isGame flag);
 *  4. the system's own game list has it (Samsung Game Booster's server-classified list, read
 *     through enhanced mode and remembered);
 *  5. it is built with a game engine (launch activity or native libraries).
 */
class AppLibrary(context: Context) {
    private val app = context.applicationContext
    private val pm = app.packageManager
    private val prefs = app.getSharedPreferences("library", Context.MODE_PRIVATE)

    /** Bounded artwork cache: at most ~48 tiles' worth of bitmaps in memory. */
    private val artCache = LruCache<String, Art>(48)

    suspend fun load(): List<AppEntry> = withContext(Dispatchers.IO) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val systemGames = prefs.getStringSet(K_SYSTEM_GAMES, emptySet()).orEmpty()
        pm.queryIntentActivities(intent, 0)
            .asSequence()
            .filter { it.activityInfo.packageName != app.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { ri ->
                val info = ri.activityInfo.applicationInfo
                AppEntry(
                    packageName = info.packageName,
                    label = info.loadLabel(pm).toString(),
                    isGame = isGame(info, ri.activityInfo.name, systemGames),
                    lastPlayed = prefs.getLong("played:${info.packageName}", 0L),
                )
            }
            .sortedWith(compareByDescending<AppEntry> { it.lastPlayed }.thenBy { it.label.lowercase() })
            .toList()
    }

    private fun isGame(info: ApplicationInfo, launchActivity: String, systemGames: Set<String>): Boolean {
        when (prefs.getString(K_KIND + info.packageName, null)) {
            KIND_GAME -> return true
            KIND_APP -> return false
        }
        if (info.packageName in Systems.emulatorPackages) return false
        if (info.category == ApplicationInfo.CATEGORY_GAME) return true
        @Suppress("DEPRECATION")
        if (info.flags and ApplicationInfo.FLAG_IS_GAME != 0) return true
        if (info.packageName in systemGames) return true
        if (GameDetection.byActivity(launchActivity)) return true
        // Engine libraries alone also turn up in regular apps (Unity embedded for an AR feature),
        // so only trust them for sideloaded apps: store installs already have a store category.
        return !fromStore(info.packageName) && engineLibraries(info)
    }

    private fun fromStore(packageName: String): Boolean = runCatching {
        pm.getInstallSourceInfo(packageName).installingPackageName in STORES
    }.getOrDefault(false)

    /** [GameDetection.byLibraries], cached per app version (it opens the APK). */
    private fun engineLibraries(info: ApplicationInfo): Boolean {
        val stamp = runCatching { pm.getPackageInfo(info.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val key = K_ENGINE + info.packageName
        prefs.getString(key, null)?.split(':')?.takeIf { it.size == 2 && it[0] == stamp.toString() }
            ?.let { return it[1] == "1" }
        val result = GameDetection.byLibraries(info)
        prefs.edit { putString(key, "$stamp:${if (result) 1 else 0}") }
        return result
    }

    /** The player's own call; null goes back to automatic detection. */
    fun setGame(packageName: String, isGame: Boolean?) = prefs.edit {
        if (isGame == null) remove(K_KIND + packageName)
        else putString(K_KIND + packageName, if (isGame) KIND_GAME else KIND_APP)
    }

    /**
     * Refreshes the system's own game list. On Samsung phones Game Booster classifies every
     * installed app server-side and lists the games in `dumpsys gamemanager`; enhanced mode can
     * read it. Remembered, so classification still works without enhanced mode.
     * @return true when the list changed.
     */
    suspend fun refreshSystemGames(): Boolean {
        val out = Privileged.exec("dumpsys gamemanager", timeoutMs = 6_000)?.takeIf { it.ok }?.output ?: return false
        val games = GameDetection.parseSamsungGames(out)
        if (games.isEmpty()) return false
        if (games == prefs.getStringSet(K_SYSTEM_GAMES, emptySet()).orEmpty()) return false
        prefs.edit { putStringSet(K_SYSTEM_GAMES, games) }
        return true
    }

    /**
     * Square tile art made from the app's own icon, scaled up to fill the tile edge to edge
     * instead of a small masked icon floating in a box.
     *
     * Adaptive icons are drawn from their raw background + foreground layers, without the
     * launcher's mask, and zoomed in slightly past the 108dp canvas so the artwork fills the
     * tile the way it fills the icon shape on a home screen. Legacy icons are scaled to fill.
     */
    suspend fun art(packageName: String, sizePx: Int): Art? = withContext(Dispatchers.IO) {
        artCache.get(packageName)?.let { return@withContext it }
        runCatching {
            val info = pm.getApplicationInfo(packageName, 0)
            val icon = pm.getApplicationIcon(info)
            val bitmap = if (icon is AdaptiveIconDrawable) renderAdaptive(icon, sizePx) else icon.toBitmap(sizePx, sizePx)
            val palette = Palette.from(bitmap).maximumColorCount(12).generate()
            val swatch = palette.vibrantSwatch ?: palette.dominantSwatch
            Art(bitmap.asImageBitmap(), swatch?.rgb, isBanner = false)
        }.getOrNull()?.also { artCache.put(packageName, it) }
    }

    private fun renderAdaptive(icon: AdaptiveIconDrawable, size: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // Layers are 108dp with the important content in the middle 72dp; launchers show
        // roughly the middle 80%. Expand the bounds so that visible region fills the tile.
        val inset = (size * ADAPTIVE_ZOOM).toInt()
        for (layer in listOfNotNull(icon.background, icon.foreground)) {
            layer.mutate().setBounds(-inset, -inset, size + inset, size + inset)
            layer.draw(canvas)
        }
        return bitmap
    }

    private companion object {
        /** Fraction of the tile added on each side when drawing adaptive icon layers. */
        const val ADAPTIVE_ZOOM = 0.12f
        const val K_SYSTEM_GAMES = "system_games"
        const val K_KIND = "kind:"
        const val K_ENGINE = "engine:"
        const val KIND_GAME = "game"
        const val KIND_APP = "app"
        /** App stores that classify apps themselves (Google Play, Galaxy Store). */
        val STORES = setOf("com.android.vending", "com.sec.android.app.samsungapps")
    }

    /** Library entries for emulated games, with their play history. */
    fun romEntries(roms: List<Rom>): List<AppEntry> = roms.map { rom ->
        AppEntry(rom.key, rom.title, isGame = true, lastPlayed = prefs.getLong("played:${rom.key}", 0L), rom = rom)
    }

    fun markPlayed(key: String) = prefs.edit { putLong("played:$key", System.currentTimeMillis()) }

    fun intentFor(packageName: String): Intent? = pm.getLaunchIntentForPackage(packageName)

    fun launch(context: Context, entry: AppEntry, options: Bundle? = null): Boolean {
        val intent = pm.getLaunchIntentForPackage(entry.packageName) ?: return false
        prefs.edit { putLong("played:${entry.packageName}", System.currentTimeMillis()) }
        context.startActivity(intent, options)
        return true
    }
}
