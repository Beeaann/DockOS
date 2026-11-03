package io.github.beeaann.dockos.emulation

/** How an emulator is told which game to start. */
sealed interface Launch {
    /** RetroArch with a libretro core. RetroArch needs a real file path, not a content URI. */
    data class RetroArch(val core: String) : Launch

    /**
     * The game in an intent extra on an explicit activity: a content URI (granted through
     * ClipData), or a file path when [path] is true.
     */
    data class Extra(val activity: String, val key: String, val path: Boolean = false) : Launch

    /** ACTION_VIEW with the game's content URI; [activity] null lets the package pick its handler. */
    data class View(val activity: String? = null) : Launch
}

/** An emulator app. [packages] are alternatives (builds/forks) in preference order. */
data class Emulator(val name: String, val packages: List<String>, val launch: Launch) {
    /** Stable id for the user's choice; RetroArch entries differ by core. */
    val id: String get() = if (launch is Launch.RetroArch) "retroarch:${launch.core}" else name
    val label: String get() = if (launch is Launch.RetroArch) "RetroArch (${launch.core.substringBefore('_')})" else name
}

data class GameSystem(
    val id: String,
    val name: String,
    val shortName: String,
    /** Folder names (ES-DE / RetroArch conventions) that mark a folder as holding this system. */
    val folders: Set<String>,
    /** File types accepted inside this system's folder. */
    val extensions: Set<String>,
    /** File types that identify this system even outside a named folder. */
    val uniqueExtensions: Set<String> = emptySet(),
    /** Folder name on thumbnails.libretro.com, for box art; null if none. */
    val thumbnails: String?,
    /** In preference order; the first installed one is the default. */
    val emulators: List<Emulator>,
)

object Systems {
    private val RETROARCH_PACKAGES = listOf("com.retroarch.aarch64", "com.retroarch", "com.retroarch.ra32")
    val retroArchPackages: List<String> get() = RETROARCH_PACKAGES
    const val RETROARCH_ACTIVITY = "com.retroarch.browser.retroactivity.RetroActivityFuture"
    /** Suggested when nothing is installed for a system: covers almost every retro system. */
    const val RETROARCH_STORE_PACKAGE = "com.retroarch"

    private fun ra(core: String) = Emulator("RetroArch", RETROARCH_PACKAGES, Launch.RetroArch(core))

    private val dolphin = Emulator(
        "Dolphin", listOf("org.dolphinemu.dolphinemu"),
        Launch.Extra("org.dolphinemu.dolphinemu.ui.main.MainActivity", "AutoStartFile"),
    )
    private val ppsspp = Emulator(
        "PPSSPP", listOf("org.ppsspp.ppssppgold", "org.ppsspp.ppsspp"),
        Launch.View("org.ppsspp.ppsspp.PpssppActivity"),
    )
    private val duckstation = Emulator(
        "DuckStation", listOf("com.github.stenzek.duckstation"),
        Launch.Extra("com.github.stenzek.duckstation.EmulationActivity", "bootPath"),
    )
    private val aethersx2 = Emulator(
        "NetherSX2 / AetherSX2", listOf("xyz.aethersx2.android"),
        Launch.Extra("xyz.aethersx2.android.EmulationActivity", "bootPath"),
    )
    private val melonds = Emulator(
        "melonDS", listOf("me.magnum.melonds"),
        Launch.Extra("me.magnum.melonds.ui.emulator.EmulatorActivity", "uri"),
    )
    private val drastic = Emulator(
        "DraStic", listOf("com.dsemu.drastic"),
        Launch.Extra("com.dsemu.drastic.DraSticActivity", "GAMEPATH", path = true),
    )
    private val citra = Emulator(
        "Azahar / Citra", listOf("org.azahar_emu.azahar", "io.github.lime3ds.android", "org.citra.citra_emu", "org.citra.citra_emu.canary"),
        Launch.View(),
    )
    private val switchEmu = Emulator(
        "Eden / Citron / Sudachi", listOf("dev.eden.eden_emulator", "org.citron.citron_emu", "org.sudachi.sudachi_emu", "org.yuzu.yuzu_emu"),
        Launch.View(),
    )
    private val mupen = Emulator(
        "Mupen64Plus FZ", listOf("org.mupen64plusae.v3.fzurita", "org.mupen64plusae.v3.fzurita.pro"),
        Launch.View("paulscode.android.mupen64plusae.SplashActivity"),
    )
    private val redream = Emulator("Redream", listOf("io.recompiled.redream"), Launch.View("io.recompiled.redream.MainActivity"))
    private val flycast = Emulator("Flycast", listOf("com.flycast.emulator"), Launch.View())

    private val ARCHIVES = setOf("zip", "7z")
    private val DISC = setOf("cue", "chd", "iso", "m3u", "pbp", "ccd", "img")

    val all: List<GameSystem> = listOf(
        GameSystem("nes", "Nintendo Entertainment System", "NES", setOf("nes", "famicom", "fds"),
            setOf("nes", "fds", "unf", "unif") + ARCHIVES, setOf("nes", "fds", "unf", "unif"),
            "Nintendo - Nintendo Entertainment System", listOf(ra("fceumm_libretro_android.so"), ra("mesen_libretro_android.so"))),
        GameSystem("snes", "Super Nintendo", "SNES", setOf("snes", "sfc", "superfamicom", "supernintendo"),
            setOf("sfc", "smc", "fig", "swc", "bs") + ARCHIVES, setOf("sfc", "smc", "fig", "swc"),
            "Nintendo - Super Nintendo Entertainment System", listOf(ra("snes9x_libretro_android.so"))),
        GameSystem("n64", "Nintendo 64", "N64", setOf("n64", "nintendo64"),
            setOf("n64", "z64", "v64") + ARCHIVES, setOf("n64", "z64", "v64"),
            "Nintendo - Nintendo 64", listOf(ra("mupen64plus_next_gles3_libretro_android.so"), mupen)),
        GameSystem("gb", "Game Boy", "GB", setOf("gb", "gameboy"),
            setOf("gb") + ARCHIVES, setOf("gb"),
            "Nintendo - Game Boy", listOf(ra("gambatte_libretro_android.so"), ra("mgba_libretro_android.so"))),
        GameSystem("gbc", "Game Boy Color", "GBC", setOf("gbc", "gameboycolor"),
            setOf("gbc", "gb") + ARCHIVES, setOf("gbc"),
            "Nintendo - Game Boy Color", listOf(ra("gambatte_libretro_android.so"), ra("mgba_libretro_android.so"))),
        GameSystem("gba", "Game Boy Advance", "GBA", setOf("gba", "gameboyadvance"),
            setOf("gba") + ARCHIVES, setOf("gba"),
            "Nintendo - Game Boy Advance", listOf(ra("mgba_libretro_android.so"))),
        GameSystem("nds", "Nintendo DS", "DS", setOf("nds", "ds"),
            setOf("nds") + ARCHIVES, setOf("nds"),
            "Nintendo - Nintendo DS", listOf(melonds, drastic, ra("melonds_libretro_android.so"))),
        GameSystem("n3ds", "Nintendo 3DS", "3DS", setOf("n3ds", "3ds"),
            setOf("3ds", "cci", "cxi", "3dsx", "cia"), setOf("3ds", "cci", "cxi", "3dsx"),
            "Nintendo - Nintendo 3DS", listOf(citra)),
        GameSystem("gc", "GameCube", "GC", setOf("gc", "gamecube", "ngc"),
            setOf("iso", "gcm", "gcz", "rvz", "ciso", "dol", "m3u"), setOf("gcm"),
            "Nintendo - GameCube", listOf(dolphin, ra("dolphin_libretro_android.so"))),
        GameSystem("wii", "Wii", "Wii", setOf("wii"),
            setOf("iso", "wbfs", "rvz", "gcz", "ciso", "wad", "m3u"), setOf("wbfs"),
            "Nintendo - Wii", listOf(dolphin, ra("dolphin_libretro_android.so"))),
        GameSystem("switch", "Nintendo Switch", "Switch", setOf("switch", "nsw"),
            setOf("nsp", "xci", "nca", "nro"), setOf("nsp", "xci"),
            null, listOf(switchEmu)),
        GameSystem("psx", "PlayStation", "PS1", setOf("psx", "ps1", "playstation"),
            DISC + setOf("bin", "ecm", "mds") , emptySet(),
            "Sony - PlayStation", listOf(duckstation, ra("pcsx_rearmed_libretro_android.so"), ra("swanstation_libretro_android.so"))),
        GameSystem("ps2", "PlayStation 2", "PS2", setOf("ps2", "playstation2"),
            setOf("iso", "chd", "cso", "bin", "cue", "m3u", "gz"), emptySet(),
            "Sony - PlayStation 2", listOf(aethersx2)),
        GameSystem("psp", "PlayStation Portable", "PSP", setOf("psp", "playstationportable"),
            setOf("iso", "cso", "pbp", "chd"), setOf("cso"),
            "Sony - PlayStation Portable", listOf(ppsspp, ra("ppsspp_libretro_android.so"))),
        GameSystem("genesis", "Mega Drive / Genesis", "Genesis", setOf("genesis", "megadrive", "md"),
            setOf("md", "gen", "smd", "bin") + ARCHIVES, setOf("md", "gen", "smd"),
            "Sega - Mega Drive - Genesis", listOf(ra("genesis_plus_gx_libretro_android.so"), ra("picodrive_libretro_android.so"))),
        GameSystem("mastersystem", "Master System", "SMS", setOf("mastersystem", "sms"),
            setOf("sms") + ARCHIVES, setOf("sms"),
            "Sega - Master System - Mark III", listOf(ra("genesis_plus_gx_libretro_android.so"))),
        GameSystem("gamegear", "Game Gear", "GG", setOf("gamegear", "gg"),
            setOf("gg") + ARCHIVES, setOf("gg"),
            "Sega - Game Gear", listOf(ra("genesis_plus_gx_libretro_android.so"))),
        GameSystem("sega32x", "32X", "32X", setOf("sega32x", "32x"),
            setOf("32x") + ARCHIVES, setOf("32x"),
            "Sega - 32X", listOf(ra("picodrive_libretro_android.so"))),
        GameSystem("segacd", "Sega CD", "Sega CD", setOf("segacd", "megacd"),
            DISC + "bin", emptySet(),
            "Sega - Mega-CD - Sega CD", listOf(ra("genesis_plus_gx_libretro_android.so"))),
        GameSystem("saturn", "Saturn", "Saturn", setOf("saturn"),
            DISC + "bin", emptySet(),
            "Sega - Saturn", listOf(ra("yabasanshiro_libretro_android.so"))),
        GameSystem("dreamcast", "Dreamcast", "DC", setOf("dreamcast", "dc"),
            setOf("gdi", "cdi", "chd", "cue", "m3u"), setOf("gdi", "cdi"),
            "Sega - Dreamcast", listOf(redream, flycast, ra("flycast_libretro_android.so"))),
        GameSystem("pcengine", "PC Engine / TurboGrafx-16", "PCE", setOf("pcengine", "tg16", "turbografx16", "pce"),
            setOf("pce", "sgx") + ARCHIVES, setOf("pce", "sgx"),
            "NEC - PC Engine - TurboGrafx 16", listOf(ra("mednafen_pce_fast_libretro_android.so"))),
        GameSystem("atari2600", "Atari 2600", "2600", setOf("atari2600", "2600"),
            setOf("a26", "bin") + ARCHIVES, setOf("a26"),
            "Atari - 2600", listOf(ra("stella2014_libretro_android.so"))),
        GameSystem("atari7800", "Atari 7800", "7800", setOf("atari7800", "7800"),
            setOf("a78", "bin") + ARCHIVES, setOf("a78"),
            "Atari - 7800", listOf(ra("prosystem_libretro_android.so"))),
        GameSystem("atarilynx", "Atari Lynx", "Lynx", setOf("atarilynx", "lynx"),
            setOf("lnx") + ARCHIVES, setOf("lnx"),
            "Atari - Lynx", listOf(ra("handy_libretro_android.so"))),
        GameSystem("ngp", "Neo Geo Pocket", "NGP", setOf("ngp", "ngpc", "neogeopocket"),
            setOf("ngp", "ngc") + ARCHIVES, setOf("ngp", "ngc"),
            "SNK - Neo Geo Pocket Color", listOf(ra("mednafen_ngp_libretro_android.so"))),
        GameSystem("wonderswan", "WonderSwan", "WS", setOf("wonderswan", "wonderswancolor", "ws", "wsc"),
            setOf("ws", "wsc") + ARCHIVES, setOf("ws", "wsc"),
            "Bandai - WonderSwan Color", listOf(ra("mednafen_wswan_libretro_android.so"))),
        GameSystem("virtualboy", "Virtual Boy", "VB", setOf("virtualboy", "vb"),
            setOf("vb", "vboy") + ARCHIVES, setOf("vb", "vboy"),
            "Nintendo - Virtual Boy", listOf(ra("mednafen_vb_libretro_android.so"))),
        GameSystem("arcade", "Arcade", "Arcade", setOf("arcade", "fbneo", "mame", "neogeo", "cps1", "cps2", "cps3"),
            ARCHIVES, emptySet(),
            "FBNeo - Arcade Games", listOf(ra("fbneo_libretro_android.so"), ra("mame2003_plus_libretro_android.so"))),
    )

    private val byId = all.associateBy { it.id }
    private val byFolder = all.flatMap { s -> s.folders.map { it to s } }.toMap()
    private val byUniqueExtension = all.flatMap { s -> s.uniqueExtensions.map { it to s } }.toMap()

    /** Every emulator app DockOS knows: apps, not games (their games get their own tiles). */
    val emulatorPackages: Set<String> by lazy { all.flatMap { it.emulators }.flatMap { it.packages }.toSet() }

    operator fun get(id: String): GameSystem? = byId[id]
    fun forFolder(name: String): GameSystem? = byFolder[name.lowercase().replace(Regex("[^a-z0-9]"), "")]
    fun forExtension(ext: String): GameSystem? = byUniqueExtension[ext]

    /** File types that are disc images (skipped when a playlist or cue sheet covers them). */
    val discExtensions = setOf("cue", "chd", "iso", "bin", "img", "ccd", "cso", "pbp", "gdi", "cdi", "rvz", "gcz", "wbfs")
}
