package io.github.beeaann.dockos.emulation

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.util.Log
import android.util.LruCache
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.edit
import androidx.palette.graphics.Palette
import io.github.beeaann.dockos.library.Art
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** One game file found in a ROM folder. */
data class Rom(
    /** Library key: unique, and never a valid package name. */
    val key: String,
    /** Document URI (inside a granted folder tree). */
    val uri: String,
    val fileName: String,
    val title: String,
    val systemId: String,
    /** Box art the user put next to the game (same name, .png/.jpg), if any. */
    val localImage: String?,
) {
    val system: GameSystem? get() = Systems[systemId]
    val baseName: String get() = fileName.substringBeforeLast('.')
}

data class RomFolder(val uri: String, val label: String)

data class RomState(
    val folders: List<RomFolder> = emptyList(),
    val roms: List<Rom> = emptyList(),
    val scanning: Boolean = false,
    val lastScan: Long = 0,
    val downloadArt: Boolean = true,
    /** systemId -> Emulator.id chosen by the user. */
    val choices: Map<String, String> = emptyMap(),
)

/**
 * Emulated games: the user's ROM folders, the games found in them, their box art and which
 * emulator opens each system. This is the "front-end" model used by Daijishō, ES-DE and
 * Pegasus: DockOS lists the games and hands each one to an installed emulator app.
 *
 * Folders are granted through the system folder picker (no storage permission needed). Systems
 * are recognised by folder name (`snes`, `gba`, `psx`… the ES-DE / RetroArch convention) or by
 * file types that only one system uses.
 */
@SuppressLint("StaticFieldLeak") // Application context only.
object Roms {
    private const val TAG = "DockOS/Roms"
    private const val MAX_DEPTH = 6
    private const val MAX_FILES = 50_000
    private const val ART_MISS_RETRY_MS = 7L * 24 * 60 * 60 * 1000
    private val SKIP_DIRS = setOf("media", "images", "downloaded_media", "saves", "states", "bios", "system", "screenshots", "manuals", "videos")
    private val IMAGE_EXTS = listOf("png", "jpg", "jpeg", "webp")

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("roms", Context.MODE_PRIVATE) }
    private val cacheFile by lazy { File(app.filesDir, "roms.json") }
    private val artDir by lazy { File(app.cacheDir, "boxart").apply { mkdirs() } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = Semaphore(4)
    private val artCache = LruCache<String, Art>(64)

    private val _state = MutableStateFlow(RomState())
    val state: StateFlow<RomState> = _state.asStateFlow()

    fun init(context: Context) {
        app = context.applicationContext
        scope.launch {
            val folders = prefs.getStringSet("folders", emptySet()).orEmpty().map { RomFolder(it, folderLabel(Uri.parse(it))) }
            val choices = prefs.all.filterKeys { it.startsWith("emu:") }
                .mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix("emu:") to it } }.toMap()
            _state.update {
                it.copy(
                    folders = folders.sortedBy { f -> f.label },
                    roms = readCache(),
                    lastScan = prefs.getLong("last_scan", 0),
                    downloadArt = prefs.getBoolean("download_art", true),
                    choices = choices,
                )
            }
        }
    }

    // ---------------------------------------------------------------- folders & scanning

    fun addFolder(tree: Uri) {
        runCatching {
            app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { Log.w(TAG, "could not persist access to $tree", it); return }
        val set = prefs.getStringSet("folders", emptySet()).orEmpty() + tree.toString()
        prefs.edit { putStringSet("folders", set) }
        _state.update { s -> s.copy(folders = (s.folders.filter { it.uri != tree.toString() } + RomFolder(tree.toString(), folderLabel(tree))).sortedBy { it.label }) }
        scan()
    }

    fun removeFolder(uri: String) {
        runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit { putStringSet("folders", prefs.getStringSet("folders", emptySet()).orEmpty() - uri) }
        _state.update { s -> s.copy(folders = s.folders.filter { it.uri != uri }) }
        scan()
    }

    /** Rescans when the last scan is older than [maxAgeMs] (new games copied over since). */
    fun scanIfStale(maxAgeMs: Long = 60 * 60_000L) {
        val s = _state.value
        if (s.folders.isNotEmpty() && !s.scanning && System.currentTimeMillis() - s.lastScan > maxAgeMs) scan()
    }

    fun scan() {
        if (_state.value.scanning) return
        _state.update { it.copy(scanning = true) }
        scope.launch {
            val found = mutableListOf<Rom>()
            for (folder in _state.value.folders) {
                runCatching { scanTree(Uri.parse(folder.uri), found) }
                    .onFailure { Log.w(TAG, "scan failed for ${folder.uri}", it) }
            }
            val roms = found.distinctBy { it.key }.sortedWith(compareBy({ it.systemId }, { it.title.lowercase() }))
            writeCache(roms)
            val now = System.currentTimeMillis()
            prefs.edit { putLong("last_scan", now) }
            Log.i(TAG, "scan found ${roms.size} games")
            _state.update { it.copy(roms = roms, scanning = false, lastScan = now) }
        }
    }

    private class Dir(val id: String, val system: GameSystem?, val depth: Int)
    private class Child(val id: String, val name: String, val isDir: Boolean)

    private fun scanTree(tree: Uri, out: MutableList<Rom>) {
        val queue = ArrayDeque<Dir>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        queue += Dir(rootId, Systems.forFolder(rootId.substringAfterLast('/').substringAfterLast(':')), 0)
        while (queue.isNotEmpty() && out.size < MAX_FILES) {
            val dir = queue.removeFirst()
            val children = list(tree, dir.id)
            val files = children.filter { !it.isDir }
            val lowerNames = files.map { it.name.lowercase() }.toSet()
            val hasPlaylist = lowerNames.any { it.endsWith(".m3u") }
            val hasCue = lowerNames.any { it.endsWith(".cue") || it.endsWith(".gdi") }

            for (c in children) {
                if (c.name.startsWith(".")) continue
                if (c.isDir) {
                    if (dir.depth < MAX_DEPTH && c.name.lowercase() !in SKIP_DIRS) {
                        queue += Dir(c.id, Systems.forFolder(c.name) ?: dir.system, dir.depth + 1)
                    }
                    continue
                }
                val ext = c.name.substringAfterLast('.', "").lowercase()
                if (ext.isEmpty()) continue
                val system = when {
                    dir.system != null -> dir.system.takeIf { ext in it.extensions }
                    else -> Systems.forExtension(ext)
                } ?: continue
                // Multi-file discs: list the playlist / cue sheet, not every track or disc.
                if (hasPlaylist && ext != "m3u" && ext in Systems.discExtensions) continue
                if (hasCue && ext in setOf("bin", "img", "raw")) continue

                val base = c.name.substringBeforeLast('.')
                val image = IMAGE_EXTS.firstNotNullOfOrNull { e ->
                    files.firstOrNull { it.name.equals("$base.$e", ignoreCase = true) }
                }
                val doc = DocumentsContract.buildDocumentUriUsingTree(tree, c.id).toString()
                out += Rom(
                    key = "rom:" + sha1(doc).take(20),
                    uri = doc,
                    fileName = c.name,
                    title = cleanTitle(base),
                    systemId = system.id,
                    localImage = image?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it.id).toString() },
                )
            }
        }
    }

    private fun list(tree: Uri, parentId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val result = mutableListOf<Child>()
        app.contentResolver.query(uri, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                result += Child(id, name, c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }
        return result
    }

    /** "Super Mario World (USA) [!]" -> "Super Mario World" */
    internal fun cleanTitle(base: String): String =
        base.replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]"), "").replace('_', ' ').trim().ifEmpty { base }

    private fun folderLabel(tree: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull() ?: return tree.toString()
        val (volume, path) = id.split(':', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val root = if (volume == "primary") "Phone" else "SD card"
        return if (path.isEmpty()) root else "$root › ${path.replace("/", " › ")}"
    }

    // ---------------------------------------------------------------- cache

    private fun readCache(): List<Rom> = runCatching {
        val arr = JSONArray(cacheFile.readText())
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            Rom(o.getString("k"), o.getString("u"), o.getString("f"), o.getString("t"), o.getString("s"), o.optString("i").ifEmpty { null })
        }.filter { Systems[it.systemId] != null }
    }.getOrDefault(emptyList())

    private fun writeCache(roms: List<Rom>) {
        val arr = JSONArray()
        roms.forEach { r ->
            arr.put(JSONObject().put("k", r.key).put("u", r.uri).put("f", r.fileName).put("t", r.title).put("s", r.systemId).put("i", r.localImage ?: ""))
        }
        runCatching { cacheFile.writeText(arr.toString()) }
    }

    // ---------------------------------------------------------------- emulator choice

    fun installedPackage(emulator: Emulator): String? =
        emulator.packages.firstOrNull { pkg -> runCatching { app.packageManager.getPackageInfo(pkg, 0) }.isSuccess }

    /** The emulator (and its installed package) that opens [system]: the user's choice, else the first installed. */
    fun emulatorFor(system: GameSystem): Pair<Emulator, String>? {
        val chosen = _state.value.choices[system.id]
        val ordered = system.emulators.sortedByDescending { it.id == chosen }
        return ordered.firstNotNullOfOrNull { e -> installedPackage(e)?.let { e to it } }
    }

    /** Switches [system] to the next installed emulator. */
    fun cycleEmulator(system: GameSystem) {
        val installed = system.emulators.filter { installedPackage(it) != null }
        if (installed.size < 2) return
        val current = emulatorFor(system)?.first
        val next = installed[(installed.indexOf(current) + 1) % installed.size]
        prefs.edit { putString("emu:${system.id}", next.id) }
        _state.update { it.copy(choices = it.choices + (system.id to next.id)) }
    }

    fun setDownloadArt(on: Boolean) {
        prefs.edit { putBoolean("download_art", on) }
        _state.update { it.copy(downloadArt = on) }
    }

    /** Which game each emulator package was last asked to run, to mark that game as running. */
    fun onLaunched(emulatorPackage: String, romKey: String) = prefs.edit { putString("running:$emulatorPackage", romKey) }
    fun launchedIn(emulatorPackage: String): String? = prefs.getString("running:$emulatorPackage", null)
    fun onClosed(emulatorPackage: String) = prefs.edit { remove("running:$emulatorPackage") }
    fun emulatorPackagesWithGames(): Map<String, String> =
        prefs.all.filterKeys { it.startsWith("running:") }.mapNotNull { (k, v) -> (v as? String)?.let { k.removePrefix("running:") to it } }.toMap()

    fun find(key: String): Rom? = _state.value.roms.firstOrNull { it.key == key }

    /**
     * A real file path for emulators that can't take content URIs (RetroArch, DraStic). Works for
     * folders on internal storage and SD cards (the external storage provider).
     */
    fun filePath(rom: Rom): String? {
        val uri = Uri.parse(rom.uri)
        if (uri.authority != "com.android.externalstorage.documents") return null
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        val parts = id.split(':', limit = 2)
        if (parts.size != 2) return null
        @Suppress("DEPRECATION")
        val root = if (parts[0] == "primary") Environment.getExternalStorageDirectory().path else "/storage/${parts[0]}"
        return "$root/${parts[1]}"
    }

    // ---------------------------------------------------------------- box art

    /**
     * Box art: an image next to the game, else libretro's thumbnail server (No-Intro names, the
     * same source RetroArch uses), cached on disk. Misses are remembered for a week.
     */
    suspend fun art(key: String, sizePx: Int): Art? = withContext(Dispatchers.IO) {
        artCache.get(key)?.let { return@withContext it }
        val rom = find(key) ?: return@withContext null
        val bitmap = rom.localImage?.let { decodeUri(Uri.parse(it), sizePx) } ?: thumbnail(rom, sizePx)
            ?: return@withContext null
        val swatch = Palette.from(bitmap).maximumColorCount(12).generate().let { it.vibrantSwatch ?: it.dominantSwatch }
        Art(bitmap.asImageBitmap(), swatch?.rgb, isBanner = true).also { artCache.put(key, it) }
    }

    private suspend fun thumbnail(rom: Rom, sizePx: Int): Bitmap? {
        val system = rom.system?.thumbnails ?: return null
        val file = File(artDir, sha1(rom.key) + ".png")
        val miss = File(artDir, sha1(rom.key) + ".none")
        if (file.exists()) return decodeFile(file, sizePx)
        if (!_state.value.downloadArt) return null
        if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < ART_MISS_RETRY_MS) return null

        // Exact No-Intro name first, then the cleaned title with the common regions.
        val names = listOf(rom.baseName) + listOf("USA", "World", "Europe", "Japan").map { "${rom.title} ($it)" }
        downloads.withPermit {
            for (name in names.distinct()) {
                val safe = name.replace(Regex("[&*/:`<>?\\\\|\"]"), "_")
                val url = "https://thumbnails.libretro.com/${Uri.encode(system)}/Named_Boxarts/${Uri.encode(safe)}.png"
                if (download(url, file)) return decodeFile(file, sizePx)
            }
        }
        runCatching { miss.createNewFile(); miss.setLastModified(System.currentTimeMillis()) }
        return null
    }

    private fun download(url: String, to: File): Boolean = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 8_000
        try {
            if (conn.responseCode != 200) return false
            val tmp = File(to.path + ".part")
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            tmp.renameTo(to)
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(false)

    private fun decodeFile(file: File, sizePx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds, sizePx) })
    }.getOrNull()

    private fun decodeUri(uri: Uri, sizePx: Int): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds, sizePx) }
        app.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()

    private fun sampleSize(bounds: BitmapFactory.Options, target: Int): Int {
        var s = 1
        while (bounds.outWidth / (s * 2) >= target && bounds.outHeight / (s * 2) >= target) s *= 2
        return s
    }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
