package io.github.beeaann.dockos.privileged

import android.annotation.SuppressLint
import android.os.Build
import android.os.IBinder

/**
 * Command-line entry point run as
 * `CLASSPATH=<DockOS apk> app_process /system/bin io.github.beeaann.dockos.privileged.DisplayPowerMain on|off`
 * over DockOS's own ADB connection, i.e. with shell identity, outside the app process.
 */
object DisplayPowerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val on = args.firstOrNull() != "off"
        println(DisplayPower.set(on))
    }
}

/**
 * Turns the built-in panel off while SurfaceFlinger keeps compositing, so HDMI mirroring
 * continues on the TV. This is the same technique scrcpy uses for `--turn-screen-off`.
 *
 * Every step uses hidden APIs whose shape changes between Android versions, so each
 * strategy is attempted in order and the full attempt log is returned for diagnostics.
 *
 * Lint's hidden-API checks target normal app processes. This code only ever runs under
 * app_process with shell identity, where those restrictions do not apply.
 */
@SuppressLint("BlockedPrivateApi", "DiscouragedPrivateApi", "PrivateApi", "SoonBlockedPrivateApi")
internal object DisplayPower {
    private const val POWER_MODE_OFF = 0
    private const val POWER_MODE_NORMAL = 2
    private const val DISPLAY_STATE_OFF = 1
    private const val DISPLAY_STATE_ON = 2

    fun set(on: Boolean): String {
        val log = StringBuilder("sdk=${Build.VERSION.SDK_INT} on=$on\n")
        // SurfaceControl first: it powers only the physical panel and leaves DisplayManager's
        // display states alone. requestDisplayPower goes through DisplayManager, which (tested on
        // One UI 8 / Android 16) also turns the other displays in the default group off, i.e. the
        // mirrored TV, and makes DockOS think the TV was unplugged.
        if (viaSurfaceControl(on, log)) {
            return log.append("OK via SurfaceControl.setDisplayPowerMode").toString()
        }
        if (Build.VERSION.SDK_INT >= 35 && viaRequestDisplayPower(on, log)) {
            return log.append("OK via IDisplayManager.requestDisplayPower").toString()
        }
        return log.append("FAILED: no strategy worked").toString()
    }

    /** Android 15+: IDisplayManager.requestDisplayPower(displayId, on|state). Display 0 = built-in panel. */
    private fun viaRequestDisplayPower(on: Boolean, log: StringBuilder): Boolean = attempt("requestDisplayPower", log) {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "display") as IBinder
        val dm = Class.forName("android.hardware.display.IDisplayManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)!!
        val method = dm.javaClass.methods.first {
            it.name == "requestDisplayPower" && it.parameterTypes.size == 2
        }
        val arg: Any = when (method.parameterTypes[1]) {
            java.lang.Boolean.TYPE -> on
            else -> if (on) DISPLAY_STATE_ON else DISPLAY_STATE_OFF
        }
        val result = method.invoke(dm, 0, arg)
        result != false
    }

    private fun viaSurfaceControl(on: Boolean, log: StringBuilder): Boolean = attempt("SurfaceControl", log) {
        val sc = Class.forName("android.view.SurfaceControl")
        val token = internalDisplayToken(sc, log) ?: error("no internal display token")
        sc.getMethod("setDisplayPowerMode", IBinder::class.java, Integer.TYPE)
            .invoke(null, token, if (on) POWER_MODE_NORMAL else POWER_MODE_OFF)
        true
    }

    private fun internalDisplayToken(sc: Class<*>, log: StringBuilder): IBinder? {
        // Android 10-13.
        runCatching { sc.getMethod("getInternalDisplayToken").invoke(null) as IBinder? }
            .getOrNull()?.let { log.append("token via getInternalDisplayToken\n"); return it }

        // Physical display IDs: SurfaceControl (<= 13) or DisplayControl in services.jar (14+).
        val (ids, tokenFor) = runCatching {
            val ids = sc.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            ids to { id: Long -> sc.getMethod("getPhysicalDisplayToken", java.lang.Long.TYPE).invoke(null, id) as IBinder? }
        }.recoverCatching {
            val dc = loadDisplayControl()
            val ids = dc.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
            ids to { id: Long -> dc.getMethod("getPhysicalDisplayToken", java.lang.Long.TYPE).invoke(null, id) as IBinder? }
        }.getOrElse {
            log.append("physical ids unavailable: ${it.javaClass.simpleName}: ${it.message}\n")
            return null
        }
        log.append("physical ids=${ids.joinToString()}\n")
        if (ids.isEmpty()) return null

        // Only the built-in panel must be powered off, never the HDMI output.
        val internalId = defaultDisplayPhysicalId()?.takeIf { it in ids } ?: ids.first()
        log.append("internal physical id=$internalId\n")
        return tokenFor(internalId)
    }

    /** Physical ID backing logical display 0, via DisplayManagerGlobal -> DisplayInfo.address. */
    private fun defaultDisplayPhysicalId(): Long? = runCatching {
        val dmg = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val global = dmg.getMethod("getInstance").invoke(null)
        val info = dmg.getMethod("getDisplayInfo", Integer.TYPE).invoke(global, 0)!!
        val address = info.javaClass.getField("address").get(info)!!
        address.javaClass.getMethod("getPhysicalDisplayId").invoke(address) as Long
    }.getOrNull()

    private fun loadDisplayControl(): Class<*> {
        val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
        val create = factory.getDeclaredMethod(
            "createClassLoader",
            String::class.java, String::class.java, String::class.java,
            ClassLoader::class.java, Integer.TYPE, java.lang.Boolean.TYPE, String::class.java,
        )
        val loader = create.invoke(
            null, "/system/framework/services.jar", null, null,
            ClassLoader.getSystemClassLoader(), 0, true, null,
        ) as ClassLoader
        val dc = loader.loadClass("com.android.server.display.DisplayControl")
        Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(Runtime.getRuntime(), dc, "android_servers")
        return dc
    }

    private inline fun attempt(name: String, log: StringBuilder, block: () -> Boolean): Boolean = try {
        block().also { log.append("$name -> $it\n") }
    } catch (t: Throwable) {
        val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        log.append("$name threw ${cause.javaClass.simpleName}: ${cause.message}\n")
        false
    }
}
