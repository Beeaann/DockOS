package io.github.beeaann.dockos.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.beeaann.dockos.emulation.Roms
import io.github.beeaann.dockos.emulation.Systems

/** Settings → Emulated games: ROM folders, scanning, box art and the emulator for each system. */
@Composable
fun EmulationScreen(ui: ConsoleUiState, actions: ConsoleActions, onBack: () -> Unit) {
    val p = LocalPalette.current
    val e = ui.emulation
    val first = remember { FocusRequester() }
    val counts = e.roms.groupingBy { it.systemId }.eachCount()
    val systems = Systems.all.filter { it.id in counts }

    ScreenScaffold("Emulated games", onBack) {
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(6.dp)) {
            item {
                Text(
                    "Add the folders that hold your games. DockOS recognises each system by folder name " +
                        "(snes, gba, psx, n64, gc, ps2…) or by file type, and opens games in the emulator you pick " +
                        "below. Games you've played appear on the home screen; all of them are in All software.",
                    color = p.textSecondary, fontSize = 14.sp, modifier = Modifier.width(680.dp),
                )
            }
            item { SettingRow("Add a game folder", "", first, actions::addRomFolder) }
            items(e.folders, key = { it.uri }) { folder ->
                SettingRow(folder.label, "Remove", null) { actions.removeRomFolder(folder.uri) }
            }
            if (e.folders.isNotEmpty()) {
                item {
                    SettingRow("Scan for new games", if (e.scanning) "Scanning…" else "${e.roms.size} games", null, actions::rescanRoms)
                }
            }
            item {
                SettingRow("Download box art", if (e.downloadArt) "On" else "Off", null) { actions.setDownloadArt(!e.downloadArt) }
            }
            if (systems.isNotEmpty()) {
                item {
                    Spacer(Modifier.height(8.dp))
                    Text("Emulators", color = p.textSecondary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                }
                items(systems, key = { it.id }) { system ->
                    // Re-read when the choice changes.
                    val current = remember(e.choices[system.id]) { Roms.emulatorFor(system)?.first }
                    val installed = remember(e.choices[system.id]) { system.emulators.count { Roms.installedPackage(it) != null } }
                    val value = when {
                        current == null -> "None installed: get ${system.emulators.first().name}"
                        installed > 1 -> "${current.label}  ›"
                        else -> current.label
                    }
                    SettingRow("${system.name} (${counts[system.id]})", value, null) { actions.chooseEmulator(system) }
                }
            }
        }
    }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
}
