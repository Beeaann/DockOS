package io.github.beeaann.dockos.emulation

/**
 * Matching game files to libretro thumbnail names, which follow No-Intro / Redump naming
 * ("GoldenEye 007 (USA)", "Super Smash Bros. Brawl (USA) (Rev 2)"). Pure functions, so they're
 * unit-tested.
 */
object ArtNames {
    private val TAGS = Regex("\\s*[(\\[][^)\\]]*[)\\]]")
    /** Inner extensions some dump tools leave before the real one ("Game (USA).nkit.iso"). */
    private val INNER_EXT = Regex("\\.(nkit|dec)$", RegexOption.IGNORE_CASE)
    private val IGNORED_WORDS = setOf("the", "a", "an", "and")
    private val BAD_DUMPS = Regex("\\((Beta|Proto|Demo|Sample|Kiosk|Pirate|Unl|Hack)[^)]*\\)", RegexOption.IGNORE_CASE)

    /** The file name without its extension(s): "Mario Kart (USA).nkit.iso" -> "Mario Kart (USA)". */
    fun baseName(fileName: String): String = fileName.substringBeforeLast('.').replace(INNER_EXT, "")

    /** "Super Mario World (USA) [!]" -> "Super Mario World" */
    fun cleanTitle(base: String): String =
        base.replace(INNER_EXT, "").replace(TAGS, "").replace('_', ' ').trim().ifEmpty { base }

    /**
     * Order-insensitive comparison key: "007 - GoldenEye" and "GoldenEye 007 (USA)" both give
     * "007 goldeneye". libretro replaces characters like & and : with underscores, so
     * punctuation never counts.
     */
    fun key(name: String): String =
        cleanTitle(name).lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() && it !in IGNORED_WORDS }
            .sorted()
            .joinToString(" ")

    /**
     * The best thumbnail for [title] among [names] (a thumbnail folder's index, names without
     * ".png"): same [key], preferring USA, then World, Europe, Japan, and real releases over
     * betas and demos. Null if nothing matches.
     */
    fun bestMatch(title: String, names: List<String>): String? {
        val k = key(title)
        if (k.isEmpty()) return null
        return names.filter { key(it) == k }.minByOrNull { rank(it) }
    }

    private fun rank(name: String): Int {
        val region = when {
            "(USA" in name -> 0
            "(World" in name -> 1
            "(Europe" in name -> 2
            "(Japan" in name -> 3
            else -> 4
        }
        val bad = if (BAD_DUMPS.containsMatchIn(name)) 10 else 0
        return bad + region * 2 + (if ("(Rev" in name) 1 else 0)
    }

    /** The thumbnail names in a libretro directory listing (`href="Name.png"`), decoded. */
    fun parseIndex(html: String): List<String> =
        Regex("href=\"([^\"/?]+)\\.png\"").findAll(html).map { java.net.URLDecoder.decode(it.groupValues[1].replace("+", "%2B"), "UTF-8") }.toList()
}
