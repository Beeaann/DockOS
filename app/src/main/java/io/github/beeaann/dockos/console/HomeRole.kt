package io.github.beeaann.dockos.console

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import io.github.beeaann.dockos.diagnostics.DebugLog
import io.github.beeaann.dockos.privileged.Privileged
import kotlinx.coroutines.delay

/**
 * Makes DockOS the default home app while the console is on, and gives home back on exit.
 *
 * Two strategies:
 *  - **Enhanced mode (seamless):** `cmd role` swaps the HOME role silently and restores the exact
 *    previous holder on exit.
 *  - **Fallback:** Android's own "Set DockOS as default home app?" dialog on start. On exit the
 *    HOME alias is disabled, so DockOS no longer qualifies and Android falls back to the
 *    phone's launcher.
 */
object HomeRole {
    private const val ROLE_HOME = "android.app.role.HOME"
    private const val ALIAS = "io.github.beeaann.dockos.ConsoleHome"
    private const val TAG = "DockOS/Home"

    private val userId: Int get() = Process.myUid() / 100_000

    fun aliasComponent(context: Context) = ComponentName(context.packageName, ALIAS)

    fun setAliasEnabled(context: Context, enabled: Boolean) {
        val want = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        // Skip no-op writes: they still go through PackageManager and can broadcast a package change.
        if (context.packageManager.getComponentEnabledSetting(aliasComponent(context)) == want) return
        context.packageManager.setComponentEnabledSetting(
            aliasComponent(context),
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }

    fun isHeld(context: Context): Boolean =
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_HOME) == true

    /** Android's system dialog asking the user to make DockOS the home app. */
    fun requestIntent(context: Context): Intent? {
        val rm = context.getSystemService(RoleManager::class.java) ?: return null
        return if (rm.isRoleAvailable(RoleManager.ROLE_HOME)) rm.createRequestRoleIntent(RoleManager.ROLE_HOME) else null
    }

    /** Current HOME role holder package via shell, or null if unknown / enhanced mode unavailable. */
    suspend fun currentHolder(): String? {
        val r = Privileged.exec("cmd role get-role-holders --user $userId $ROLE_HOME") ?: return null
        if (!r.ok) return null
        return r.output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.contains(' ') }
    }

    /**
     * Makes [packageName] the home app via shell. Returns true only once the change is verified.
     *
     * Role changes are applied asynchronously, and right after the HOME alias is enabled the role
     * controller may not consider DockOS eligible yet, so each step is polled and retried rather
     * than checked once.
     */
    suspend fun assign(context: Context, packageName: String): Boolean {
        val component = if (packageName == context.packageName) {
            aliasComponent(context).flattenToShortString()
        } else {
            resolveHomeActivity(context, packageName)
        }
        repeat(3) { attempt ->
            Privileged.exec("cmd role add-role-holder --user $userId $ROLE_HOME $packageName") ?: return false
            if (awaitHolder(context, packageName)) return true
            // Older / OEM builds: pin the home activity directly.
            if (component != null) {
                Privileged.exec("cmd package set-home-activity --user $userId $component")
                if (awaitHolder(context, packageName)) return true
            }
            DebugLog.w(TAG, "HOME role not granted to $packageName (attempt ${attempt + 1})")
            delay(600)
        }
        return false
    }

    private suspend fun awaitHolder(context: Context, packageName: String, timeoutMs: Long = 1_500): Boolean {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val held = if (packageName == context.packageName) isHeld(context) else currentHolder() == packageName
            if (held) return true
            if (System.currentTimeMillis() > until) return false
            delay(150)
        }
    }

    private fun resolveHomeActivity(context: Context, packageName: String): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName)
        val info = context.packageManager.queryIntentActivities(intent, 0).firstOrNull() ?: return null
        return ComponentName(info.activityInfo.packageName, info.activityInfo.name).flattenToShortString()
    }

    /** Sends the user to the phone's (now default) launcher. */
    fun goHome(context: Context) {
        context.startActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
