package io.github.beeaann.dockos.emulation

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import io.github.beeaann.dockos.diagnostics.DebugLog
import io.github.beeaann.dockos.privileged.Privileged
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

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
    val baseName: String get() = ArtNames.baseName(fileName)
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
    /** A download that failed (offline, server hiccup) is retried after this, not remembered as a miss. */
    private const val ART_FAIL_RETRY_MS = 2L * 60 * 1000
    private const val INDEX_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    /** Bumped when art lookup improves, so games remembered as "no art" are looked up again once. */
    private const val ART_LOOKUP_VERSION = 2
    private val SKIP_DIRS = setOf("media", "images", "downloaded_media", "saves", "states", "bios", "system", "screenshots", "manuals", "videos")
    private val IMAGE_EXTS = listOf("png", "jpg", "jpeg", "webp")

    private lateinit var app: Context
    private val prefs by lazy { app.getSharedPreferences("roms", Context.MODE_PRIVATE) }
    private val cacheFile by lazy { File(app.filesDir, "roms.json") }
    private val artDir by lazy { File(app.cacheDir, "boxart").apply { mkdirs() } }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads = Semaphore(4)
    private val artCache = LruCache<String, Art>(64)
    private val artFailedAt = ConcurrentHashMap<String, Long>()
    private val indexes = ConcurrentHashMap<String, List<String>>()
    private val indexMutex = Mutex()

    private val _state = MutableStateFlow(RomState())
    val state: StateFlow<RomState> = _state.asStateFlow()

    fun init(context: Context) {
        app = context.applicationContext
        scope.launch {
            if (prefs.getInt("art_lookup_version", 0) < ART_LOOKUP_VERSION) {
                forgetArtMisses()
                prefs.edit { putInt("art_lookup_version", ART_LOOKUP_VERSION) }
            }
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
        // Write access too (the folder picker grants it), so Options -> Delete works without enhanced mode.
        runCatching {
            app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }.recoverCatching {
            app.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { DebugLog.w(TAG, "could not persist access to $tree", it); return }
        val set = prefs.getStringSet("folders", emptySet()).orEmpty() + tree.toString()
        prefs.edit { putStringSet("folders", set) }
        _state.update { s -> s.copy(folders = (s.folders.filter { it.uri != tree.toString() } + RomFolder(tree.toString(), folderLabel(tree))).sortedBy { it.label }) }
        scan()
    }

    fun removeFolder(uri: String) {
        runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            .recoverCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit { putStringSet("folders", prefs.getStringSet("folders", emptySet()).orEmpty() - uri) }
        _state.update { s -> s.copy(folders = s.folders.filter { it.uri != uri }) }
        scan()
    }

    /** A scan has run since DockOS started: the first [scanIfStale] always scans, later ones only when stale. */
    @Volatile private var scannedThisRun = false

    /**
     * Scans once each time DockOS starts (games copied over while it wasn't running show up right
     * away), and after that only when the last scan is older than [maxAgeMs].
     */
    fun scanIfStale(maxAgeMs: Long = 60 * 60_000L) {
        val s = _state.value
        if (s.folders.isEmpty() || s.scanning) return
        if (!scannedThisRun || System.currentTimeMillis() - s.lastScan > maxAgeMs) scan()
    }

    /** @param retryArt also look up box art again for games remembered as having none. */
    fun scan(retryArt: Boolean = false) {
        if (retryArt) scope.launch { forgetArtMisses() }
        if (_state.value.scanning) return
        scannedThisRun = true
        _state.update { it.copy(scanning = true) }
        scope.launch {
            val found = mutableListOf<Rom>()
            for (folder in _state.value.folders) {
                runCatching { scanTree(Uri.parse(folder.uri), found) }
                    .onFailure { DebugLog.w(TAG, "scan failed for ${folder.uri}", it) }
            }
            val roms = found.distinctBy { it.key }.sortedWith(compareBy({ it.systemId }, { it.title.lowercase() }))
            writeCache(roms)
            val now = System.currentTimeMillis()
            prefs.edit { putLong("last_scan", now) }
            DebugLog.i(TAG, "scan found ${roms.size} games")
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

                val base = ArtNames.baseName(c.name)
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
    internal fun cleanTitle(base: String): String = ArtNames.cleanTitle(base)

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
            val f = o.getString("f")
            Rom(o.getString("k"), o.getString("u"), f, cleanTitle(ArtNames.baseName(f)), o.getString("s"), o.optString("i").ifEmpty { null })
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
        val id = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        return pathFor(uri.authority, id)
    }

    private fun pathFor(authority: String?, documentId: String): String? {
        if (authority != "com.android.externalstorage.documents") return null
        val parts = documentId.split(':', limit = 2)
        if (parts.size != 2) return null
        @Suppress("DEPRECATION")
        val root = if (parts[0] == "primary") Environment.getExternalStorageDirectory().path else "/storage/${parts[0]}"
        return "$root/${parts[1]}"
    }

    // ---------------------------------------------------------------- deleting

    /**
     * Deletes [rom] from storage: the game file, the files a .cue/.gdi/.m3u needs (tracks,
     * discs), the box-art image next to it, and any copy DockOS made for an emulator. Emulator
     * saves and states are left alone. Returns true when the game file is gone.
     *
     * Uses enhanced mode when available (works for any folder); otherwise the folder access the
     * player granted, which includes write access for folders added since DockOS asked for it.
     */
    suspend fun delete(rom: Rom): Boolean = withContext(Dispatchers.IO) {
        val uri = Uri.parse(rom.uri)
        val authority = uri.authority
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return@withContext false
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return@withContext false
        val tree = DocumentsContract.buildTreeDocumentUri(authority, treeId)
        val parent = docId.substringBeforeLast('/')
        val companions = referencedFiles(tree, docId)
        val image = rom.localImage?.let { runCatching { DocumentsContract.getDocumentId(Uri.parse(it)) }.getOrNull() }
        val docIds = (listOf(docId) + companions.map { "$parent/$it" } + listOfNotNull(image)).distinct()
        DebugLog.i(TAG, "delete ${rom.fileName}: ${docIds.size} files")

        var gone = false
        val paths = docIds.map { pathFor(authority, it) }
        if (paths.all { it != null } && Privileged.status.value == Privileged.Status.READY) {
            @Suppress("DEPRECATION")
            val storage = Environment.getExternalStorageDirectory().path
            // Copies staged for emulators that can't read the game folder (EmulatorLauncher.stage).
            val staged = rom.system?.emulators.orEmpty().flatMap { it.packages }.distinct().flatMap { pkg ->
                (listOf(rom.fileName) + companions).map { "$storage/Android/media/$pkg/DockOS/${rom.systemId}/$it" }
            }
            val main = q(paths.first()!!)
            val script = (paths.filterNotNull() + staged).joinToString("\n") { "rm -f ${q(it)}" } + "\n[ ! -e $main ]"
            val r = Privileged.exec(script, timeoutMs = 20_000)
            DebugLog.i(TAG, "delete via shell -> ${r?.exitCode} ${r?.output?.take(200)}")
            gone = r?.ok == true
        }
        if (!gone) {
            for (id in docIds) {
                runCatching { DocumentsContract.deleteDocument(app.contentResolver, DocumentsContract.buildDocumentUriUsingTree(tree, id)) }
                    .onFailure { DebugLog.w(TAG, "delete $id through the folder grant failed: ${it.message}") }
            }
            gone = !exists(DocumentsContract.buildDocumentUriUsingTree(tree, docId))
        }
        if (gone) forget(rom)
        gone
    }

    /** Removes a deleted game from the library, its cached art and its "running" marks. */
    private fun forget(rom: Rom) {
        artCache.remove(rom.key)
        File(artDir, sha1(rom.key) + ".png").delete()
        File(artDir, sha1(rom.key) + ".none").delete()
        prefs.edit {
            prefs.all.filter { (k, v) -> k.startsWith("running:") && v == rom.key }.keys.forEach { remove(it) }
        }
        _state.update { s -> s.copy(roms = s.roms.filter { it.key != rom.key }) }
        writeCache(_state.value.roms)
    }

    private fun exists(doc: Uri): Boolean = try {
        app.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { it.moveToFirst() } ?: false
    } catch (e: SecurityException) {
        true // can't tell: assume it's still there
    } catch (t: Throwable) {
        false // FileNotFoundException / IllegalArgumentException: it's gone
    }

    /**
     * Files a .cue/.gdi/.m3u game refers to, relative to its folder (an .m3u's discs are often
     * .cue sheets with tracks of their own). Read through the folder grant.
     */
    private fun referencedFiles(tree: Uri, docId: String, depth: Int = 0): List<String> {
        val ext = docId.substringAfterLast('.', "").lowercase()
        if (ext !in DISC_SHEETS || depth > 1) return emptyList()
        val text = runCatching {
            app.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, docId))?.use { input ->
                val buf = ByteArray(65_536)
                val n = input.read(buf).coerceAtLeast(0)
                String(buf, 0, n, Charsets.UTF_8)
            }
        }.getOrNull() ?: return emptyList()
        val names = referencedFiles(ext, text)
        val dir = docId.substringBeforeLast('/')
        return names + names.flatMap { n ->
            val sub = n.substringBeforeLast('/', "")
            referencedFiles(tree, "$dir/$n", depth + 1).map { if (sub.isEmpty()) it else "$sub/$it" }
        }
    }

    private val DISC_SHEETS = setOf("cue", "gdi", "m3u")
    private val CUE_FILE = Regex("""(?im)^\s*FILE\s+(?:"([^"]+)"|(\S+))""")
    private val GDI_TRACK = Regex("""^\d+\s+\d+\s+\d+\s+\d+\s+(?:"([^"]+)"|(\S+))""")

    /** File names a .cue/.gdi/.m3u sheet ([ext]) with contents [text] refers to, relative to its folder. */
    internal fun referencedFiles(ext: String, text: String): List<String> = when (ext) {
        "cue" -> CUE_FILE.findAll(text).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList()
        "gdi" -> text.lines().drop(1).mapNotNull { line -> GDI_TRACK.find(line.trim())?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } } }
        "m3u" -> text.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        else -> emptyList()
    }.map { it.replace('\\', '/') }.filter { !it.startsWith("/") && ".." !in it }

    /** Single-quotes [s] for the shell. */
    private fun q(s: String) = "'" + s.replace("'", "'\\''") + "'"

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

    private enum class Fetch { OK, MISSING, FAILED }

    private suspend fun thumbnail(rom: Rom, sizePx: Int): Bitmap? {
        val system = rom.system?.thumbnails ?: return null
        val file = File(artDir, sha1(rom.key) + ".png")
        val miss = File(artDir, sha1(rom.key) + ".none")
        if (file.exists()) return decodeFile(file, sizePx)
        if (!_state.value.downloadArt) return null
        if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < ART_MISS_RETRY_MS) return null
        artFailedAt[rom.key]?.let { if (System.currentTimeMillis() - it < ART_FAIL_RETRY_MS) return null }

        // Exact No-Intro name first, then the cleaned title with the common regions, then the
        // thumbnail set's own index for games named differently ("007 - GoldenEye" is
        // "GoldenEye 007 (USA)" there).
        val names = (listOf(rom.baseName) + listOf("USA", "World", "Europe", "Japan").map { "${rom.title} ($it)" }).distinct()
        var failed = false
        downloads.withPermit {
            for (name in names) {
                when (download(thumbnailUrl(system, name), file)) {
                    Fetch.OK -> return decodeFile(file, sizePx)
                    Fetch.FAILED -> failed = true
                    Fetch.MISSING -> Unit
                }
            }
            val index = index(system)
            val match = index?.let { ArtNames.bestMatch(rom.title, it) }?.takeIf { it !in names }
            DebugLog.d(TAG) { "art for '${rom.fileName}': exact names missing, index ${index?.size ?: "unavailable"}, match=$match" }
            if (index == null) failed = true
            if (match != null) when (download(thumbnailUrl(system, match), file)) {
                Fetch.OK -> return decodeFile(file, sizePx)
                Fetch.FAILED -> failed = true
                Fetch.MISSING -> Unit
            }
        }
        // Only a definite "not on the server" is remembered for a week; a failed download (no
        // network yet after docking, a server hiccup) is tried again in a couple of minutes.
        if (failed) {
            artFailedAt[rom.key] = System.currentTimeMillis()
            DebugLog.d(TAG) { "art for '${rom.fileName}': download failed, retrying later" }
            return null
        }
        DebugLog.d(TAG) { "art for '${rom.fileName}': none on the server" }
        runCatching { miss.createNewFile(); miss.setLastModified(System.currentTimeMillis()) }
        return null
    }

    private fun thumbnailUrl(system: String, name: String): String {
        // libretro's own file-name rule: these characters are replaced by underscores.
        val safe = name.replace(Regex("[&*/:`<>?\\\\|\"]"), "_")
        return "https://thumbnails.libretro.com/${Uri.encode(system)}/Named_Boxarts/${Uri.encode(safe)}.png"
    }

    /** Every thumbnail name in [system]'s box-art folder, cached on disk for a month. Null when unreachable. */
    private suspend fun index(system: String): List<String>? = indexMutex.withLock {
        indexes[system]?.let { return it }
        val cache = File(artDir, "index-" + sha1(system).take(16) + ".txt")
        if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < INDEX_MAX_AGE_MS) {
            return runCatching { cache.readLines() }.getOrNull()?.also { indexes[system] = it }
        }
        val html = fetchText("https://thumbnails.libretro.com/${Uri.encode(system)}/Named_Boxarts/")
        val names = html?.let(ArtNames::parseIndex)?.takeIf { it.isNotEmpty() }
            ?: return runCatching { cache.readLines() }.getOrNull() // stale beats nothing
        runCatching { cache.writeText(names.joinToString("\n")) }
        indexes[system] = names
        names
    }

    private fun fetchText(url: String): String? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 10_000
        try {
            if (conn.responseCode != 200) null else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun download(url: String, to: File): Fetch = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5_000
        conn.readTimeout = 8_000
        try {
            when (conn.responseCode) {
                200 -> {
                    val tmp = File(to.path + ".part")
                    conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                    if (tmp.renameTo(to)) Fetch.OK else Fetch.FAILED
                }
                404, 410 -> Fetch.MISSING
                else -> Fetch.FAILED
            }
        } finally {
            conn.disconnect()
        }
    } catch (t: Throwable) {
        DebugLog.d(TAG) { "download $url failed: ${t.javaClass.simpleName}: ${t.message}" }
        Fetch.FAILED
    }

    /** Forgets "this game has no box art" for every game, so the next look tries again. */
    private fun forgetArtMisses() {
        artFailedAt.clear()
        artDir.listFiles { f -> f.name.endsWith(".none") }?.forEach { it.delete() }
    }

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
