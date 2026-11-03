package io.github.beeaann.dockos

import android.app.Application
import io.github.beeaann.dockos.console.ConsoleService
import io.github.beeaann.dockos.console.ConsoleSession
import io.github.beeaann.dockos.emulation.Roms
import io.github.beeaann.dockos.privileged.Privileged
import io.github.beeaann.dockos.profile.PlayGamesProfile
import io.github.beeaann.dockos.settings.ConsoleSettings

class DockOsApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ConsoleSettings.init(this)
        io.github.beeaann.dockos.diagnostics.DebugLog.init(this)
        PlayGamesProfile.init(this)
        ConsoleService.createChannel(this)
        Privileged.init(this)
        ConsoleSession.init(this)
        Roms.init(this)
        io.github.beeaann.dockos.ui.Sfx.init(this)
    }
}
