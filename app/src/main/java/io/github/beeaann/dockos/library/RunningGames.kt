package io.github.beeaann.dockos.library

import android.content.Context
import androidx.core.content.edit
import io.github.beeaann.dockos.privileged.Privileged
import kotlinx.coroutines.delay

enum class CloseResult { CLOSED, STILL_RUNNING, NEEDS_ENHANCED_MODE }

/**
 * Which games are still alive in the background ("suspended"), and closing them.
 *
 * Android only lets an app see and stop its own processes, so:
 *  - **With enhanced mode:** read the real process list (`ps`) and close like a console does: remove
 *    the game's task (also drops it from Recents), then force-stop the package, then verify.
 *  - **Without:** Switch-style single slot: the last game launched from DockOS counts as
 *    running. Closing is not possible; the UI offers the system App info page instead.
 */
class RunningGames(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("running", Context.MODE_PRIVATE)

    /** Real process names, or null when they can't be read. */
    suspend fun alive(): Set<String>? {
        val r = Privileged.exec("ps -A -o NAME") ?: return null
        if (!r.ok) return null
        return r.output.lineSequence()
            .map { it.trim().substringBefore(':') }
            .filter { it.isNotEmpty() && it != "NAME" }
            .toSet()
    }

    /** Packages from [candidates] that are running. */
    suspend fun running(candidates: Collection<String>): Set<String> {
        val alive = alive()
        if (alive != null) return candidates.filterTo(mutableSetOf()) { it in alive }
        return setOfNotNull(prefs.getString(K_LAST, null)?.takeIf { it in candidates })
    }

    fun onLaunched(packageName: String) = prefs.edit { putString(K_LAST, packageName) }

    /** Closes a game completely; unsaved progress is lost. */
    suspend fun close(packageName: String): CloseResult {
        val script = closeScript(packageName)
        Privileged.exec(script) ?: return CloseResult.NEEDS_ENHANCED_MODE
        if (prefs.getString(K_LAST, null) == packageName) prefs.edit { remove(K_LAST) }

        // Processes take a moment to exit; poll briefly before reporting.
        repeat(10) {
            val alive = alive() ?: return CloseResult.CLOSED
            if (packageName !in alive) return CloseResult.CLOSED
            delay(150)
        }
        return CloseResult.STILL_RUNNING
    }

    /**
     * Closes [packageNames] in one shell round trip without waiting for them to exit, used when a
     * new game starts so the old ones stop using memory and CPU. Returns false without enhanced mode.
     */
    suspend fun closeQuietly(packageNames: Collection<String>): Boolean {
        if (packageNames.isEmpty()) return true
        Privileged.exec(packageNames.joinToString("\n") { closeScript(it) }) ?: return false
        if (prefs.getString(K_LAST, null) in packageNames) prefs.edit { remove(K_LAST) }
        return true
    }

    companion object {
        private const val K_LAST = "last_launched"
        private val PACKAGE = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")

        /**
         * Removes every root task whose activities belong to the package (kills it and drops it
         * from Recents), then force-stops it to catch services and other leftover processes.
         */
        fun closeScript(packageName: String): String {
            require(PACKAGE.matches(packageName)) { "invalid package name" }
            return """
                am stack list | awk -v p=' $packageName/' '/^RootTask id=/{split(${'$'}2,a,"=");r=a[2]} /taskId=/&&index(${'$'}0,p){print r}' |
                  sort -u | while read r; do am stack remove "${'$'}r"; done
                am force-stop $packageName
            """.trimIndent()
        }
    }
}
