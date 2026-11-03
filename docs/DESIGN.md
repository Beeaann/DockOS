# DockOS design

Originally based on the *Android Console concept brief*, revised after a technical critique.
This is the source of truth for product decisions. Update it when a decision changes.

## 1. Vision

Plug the phone in, pick up a controller, play on the TV. Unplug, keep playing in your hands.
The launcher is a gateway to games, not a resource-heavy app running in the background.

### Target user

Someone who already plays Android games, emulators or cloud/streamed games on their phone
with a controller, and wants a "couch mode" without buying a separate device.

### Principles

1. **Performance first.** Visual polish must never make games slower.
2. **Controller first.** No touch is needed once the console is on.
3. **Console-quality UI.** Clean, calm, readable from the couch. Inspired by the clarity of
   modern console home screens without copying any one console's branding or layout.
4. **Leave no trace.** Every system change is reversible and is reverted on exit.

## 2. Key decisions

| # | Decision | Why |
|---|---|---|
| D1 | **Mirror mode.** The TV mirrors the phone. Games run on the phone's own display. | Every game works unchanged; audio and controllers just work; undocking mid-game is seamless. Rendering games on a separate TV display depends on each game handling a secondary display, and controller input follows whichever screen was touched last. |
| D2 | **Phone panel off while docked.** | The phone isn't used separately. Saves power and heat and avoids OLED burn-in. |
| D3 | **Phone display resized to the TV's aspect ratio while docked.** | Fills a 16:9 TV instead of pillarboxing the phone's ~20:9 image. Renders at the TV's resolution where possible, otherwise downscaled at the same aspect ratio. |
| D4 | **Console on/off = DockOS temporarily becomes the home app.** | The controller's Home button returns to the dashboard; on exit the previous launcher is restored. |
| D5 | **Built-in ADB client ("enhanced mode") is the privileged backend.** | D2, D3, a silent D4 and closing games need ADB-shell permissions. DockOS pairs once with the phone's own Wireless debugging (LibADB Android, Apache-2.0) and runs shell commands over a local TLS connection: no root, no PC, no companion app. It replaced Shizuku because (a) users shouldn't install dependencies and (b) a helper *server* started over ADB dies whenever adbd restarts (a USB replug on Samsung), while a *client* just reconnects. After the first connection DockOS grants itself `WRITE_SECURE_SETTINGS` so it can re-enable Wireless debugging after reboots. Root is not possible on locked-bootloader phones (e.g. US Galaxy models). Without enhanced mode, DockOS still runs, with limits (README table). |
| D6 | **Distribution: GitHub (sideload), not Google Play, for now.** | Play's policies restrict hidden-API reflection and some background-service usage. Revisit later. |
| D7 | **Kotlin + Jetpack Compose, single module.** | Compose focus handling works well with a D-pad; one module is enough at this size. |

## 3. Architecture

```
 ┌──────────────────────── DockOS app process ─────────────────────────┐
 │                                                                     │
 │  MainActivity (dashboard, Compose)      DiagnosticsActivity         │
 │        │  start / visible / exit               │                    │
 │        ▼                                       │                    │
 │  ConsoleSession  ◄── DockMonitor (DisplayManager listener, events)  │
 │   state machine      HomeRole (role swap / alias enable)            │
 │   prefs-persisted    DisplayProfiles (pure math, unit tested)       │
 │        │                                                            │
 │  ConsoleService (foreground, alive only while the console is on)    │
 │        │                                                            │
 │  Privileged (built-in ADB client) ─TLS─┐                            │
 └────────────────────────────────────────┼────────────────────────────┘
                                          ▼
                     adbd (Wireless debugging, paired once) → shell uid
                       exec("wm size …", "cmd role …", "am stack remove …")
                       app_process DisplayPowerMain on|off  ← SurfaceControl / DisplayControl
```

| Component | Responsibility |
|---|---|
| `ConsoleSession` | The single owner of every system change. Persists intent *before* acting, so a crash can be undone. |
| `DockMonitor` | Detects the TV via `DisplayManager` presentation displays. Purely event-driven. |
| `DisplayProfiles` | Pure function: (panel size, TV mode) → (`wm size`, `wm density`). |
| `HomeRole` | Takes and returns the HOME role. Via `cmd role` in enhanced mode; otherwise the system dialog (asked once) plus a disabled-alias fallback. |
| `Privileged` / `DockAdbManager` / `AdbPairing` | Enhanced mode: one-time pairing (mDNS discovery + code typed into a notification), auto-reconnect, shell exec with exit codes. |
| `DisplayPowerMain` | Run under `app_process` with shell identity from DockOS's own APK; panel power via the same technique as scrcpy's `--turn-screen-off`. |
| `ConsoleService` | Foreground keep-alive with an "Exit console" action. Does no work of its own. |
| `AppLibrary` | Launchable-app discovery, game detection, bounded artwork cache, last-played ordering. |

## 4. Session lifecycle

| Event | Panel | Resolution profile | Home | Notes |
|---|---|---|---|---|
| Open DockOS | unchanged | unchanged | → DockOS | Starts `ConsoleService` and `DockMonitor` |
| Dock (TV appears) | **off** immediately | applied when the dashboard is visible | DockOS | Screen-bright wake lock keeps the mirror alive |
| Launch game | off | already applied | DockOS | Game inherits the TV-shaped display |
| Dock while a game is running | off | **deferred** until the dashboard | DockOS | Resizing a running game can make it restart |
| Undock (TV removed) | **on** immediately | **deferred** until the dashboard | DockOS | The running game continues in handheld mode |
| Power button while docked | system controls | unchanged | DockOS | Escape hatch: waking turns the panel on until the dashboard is shown again |
| Exit console | on | **restored to the user's own override** | → previous launcher | Then goes to the phone launcher |
| Process restart / reboot | — | restored on the next exit | DockOS stays home | Session flag in prefs; the console comes back on |

**Restore, don't reset.** Samsung's own *Screen resolution* setting (FHD+/WQHD+) is itself a
`wm size` override. DockOS saves `Override size` and `Override density` before changing
anything and restores those exact values, not `reset`.

**Escape hatches.** Unplugging always turns the panel back on. The notification's *Exit console*
always works. The README documents `adb shell wm size reset`.

## 5. Display profile

Inputs: the physical panel size (from `wm size`) and the TV's active mode (from `DisplayManager`).

1. Find the largest box with the TV's aspect ratio that fits inside the panel.
2. If the TV's resolution is smaller than that box, use the TV's exact resolution.
3. Even dimensions only; never larger than the panel, so the GPU never renders more pixels than native.
4. Density = long edge / 960 dp × 160, so the docked UI is always 960×540 dp, the Android TV
   layout convention, at any resolution.

| Panel (S23U 1440×3088) + TV | Render | Density |
|---|---|---|
| 4K 3840×2160 | 2560×1440 | 427 |
| 1080p 1920×1080 | 1920×1080 | 320 |
| 720p 1280×720 | 1280×720 | 213 |
| Ultrawide 2560×1080 | 2560×1080 | 427 |

*Planned:* a "maximum render resolution" setting (for example a 1080p cap on a 4K TV) to trade
sharpness for frame rate and heat.

**TV output mode.** Android always outputs a TV's highest resolution, whatever its refresh rate.
USB-C adapters without 4K60 bandwidth then run 4K TVs at 30Hz, and with the phone's panel off
the TV paces every app, so the whole console (emulators included) runs at 30 fps. DockOS picks
the mode itself (Settings → TV → Refresh rate, `OutputModes.pick`): by default the highest
resolution at 60Hz (1080p60 instead of 4K30), optionally the highest refresh rate up to 120Hz.
It's set with `cmd display set-user-preferred-display-mode W H HZ <display> false` (shell holds
`MODIFY_USER_PREFERRED_DISPLAY_MODE`; `false` = not persisted, so it ends with the connection)
and cleared on Exit console. A mode Android accepts but doesn't switch to is detected after 10 s
and not requested again until the TV is replugged, since every attempt makes the TV re-sync.

## 6. Home screen

```
 (avatar) │ Store  All  Controllers  Settings  Power          12:34  ≋  88% [▮▮▮ ]
                                                              time  net  battery
 Game Title
 (A) Start  (+) Options  (X) Close  ▶ Running

 ┌────────────┐ ┌──────┐ ┌──────┐ ┌──────┐ ┌──────┐
 │  focused   │ │      │ │      │ │      │ │ All  │   row scrolls so the focused
 │  (larger)  │ │      │ │      │ │      │ │      │   tile stays at the left edge
 └────────────┘ └──────┘ └──────┘ └──────┘ └──────┘
 ▮▮□□
 🎮                                            Limited mode · TV 1920×1080
```

- **Row contents:** games (manifest category) plus anything launched from DockOS; running
  games first, then most recently played; an "All software" tile at the end.
- **Focus:** the focused tile animates to a larger size (not just a scale effect) with an inset
  accent ring. The background is a gradient tinted with a color extracted from the focused
  game's art (Palette), cross-faded. No blur, no live wallpaper.
- **Running games:** in enhanced mode, from the real process list (`ps`), refreshed whenever the
  dashboard becomes visible. Without it, a single slot: the last game launched from DockOS.
  *Close* = remove the game's root task (also drops it from Recents) + `am force-stop`, then
  verify the process is gone (enhanced mode); without it, open App info for *Force stop*. Always after confirmation
  ("Unsaved progress will be lost").
- **Status:** battery (sticky broadcast), network (default-network callback, Wi-Fi signal
  level, warning color when the network has no internet) and controllers (input-device
  listener). All event-driven and registered only while the dashboard is on screen.
- **Profile:** Google Play Games Services v2 (automatic sign-in, current player, friends with
  consent, compare-profile intent). Compiled in only when a PGS project ID is configured
  ([PLAY_GAMES_SETUP.md](PLAY_GAMES_SETUP.md)).
- **Theme:** System default (initial), Light or Dark, in Settings.

## 7. Controller model

- Android's built-in gamepad support (Xbox, PlayStation, 8BitDo, etc.) and the system's
  joystick → D-pad translation handle navigation. Compose focus handles everything else.
- **A** = confirm / start / resume (handled explicitly, not via fallback keys), **B** = back,
  **+ (Start)** = options for the focused game, **X** = close the focused running game.
- **Guide/Home** returns to DockOS from any game while the console is on. Android only turns an
  *unhandled* Guide press into Home, and some apps handle every gamepad key (RetroArch opens its
  menu with Guide and marks all buttons handled), which trapped the player. `GuideButtonService`
  is a key-filtering accessibility service (no window content, no events) that sees Guide first:
  press = Home, hold 0.5 s = sent to the game (RetroArch gets F1, its menu key). Every other key
  is returned unhandled at once. DockOS switches it on with the console and off on Exit console
  by editing `enabled_accessibility_services` with its self-granted WRITE_SECURE_SETTINGS
  (Settings → Guide button in games turns it off). Note: injected key events (`adb shell input`)
  bypass accessibility filters; test with a real controller or a virtual one (`hid` command).
- Planned: Nintendo-style A/B swap, a controller test screen, rumble on focus (opt-in).
- **Out of scope:** system-wide remapping or dead zones for *other apps*. A normal app cannot
  remap input for other apps; per-game remapping belongs to the game or emulator.

## 8. Library

**Now:** every launchable app, with games first (manifest `CATEGORY_GAME`), sorted by last
played. Android TV banners are used as 16:9 cover art when an app ships one.

**Planned (Phase 2):**
- **Curation:** pin as game, hide, and collections. Needed because many games don't set
  `CATEGORY_GAME`.
- **Streaming shelf:** Moonlight, Steam Link, Xbox Cloud Gaming, GeForce NOW. These fit
  docked play especially well.
- **Emulation:** per-system libraries built from ROM folders the user picks via the Storage
  Access Framework; launch configurations per emulator (RetroArch, Dolphin, PPSSPP,
  DuckStation, …) using their documented intents. ES-DE's open-source launch rules are a good
  reference. Show which emulator a title needs and whether it is installed. Never bundle ROMs or BIOS files.
- **Artwork:** an optional SteamGridDB or IGDB integration (user-supplied API key), with
  bounded disk and memory caches.

## 9. Performance budgets

Measured on the S23 Ultra, checked from Phase 1 onward, not left until the end.

| Metric | Budget |
|---|---|
| Cold start to interactive dashboard | < 500 ms |
| Dashboard memory (PSS) | < 80 MB |
| CPU while a game is in the foreground | ~0 (no polling, no timers; display events only) |
| Controller press → focus moves | ≤ 1 frame after input delivery |
| Dashboard frame rate | Steady 60 fps, no dropped frames when scrolling |
| In-memory artwork cache | ≤ 48 bitmaps |

Planned tooling: a Macrobenchmark module plus Baseline Profiles.

## 10. Non-goals

- Rendering games on a separate TV display while the phone is used independently (see D1).
- System-wide controller remapping, CPU/GPU clock or thermal control.
- An in-game overlay or quick menu (possible later via an accessibility service; costs Play eligibility).
- Social features beyond what Google Play Games exposes per game.
- Auto-switching the TV's HDMI input: that depends on HDMI-CEC support in the TV and adapter chain.

## 11. Risks (verify in Phase 0)

| Risk | Impact | Fallback |
|---|---|---|
| Samsung doesn't report the mirrored HDMI display to apps | Dock detection fails | Detect via shell `dumpsys display`, or a manual "docked" toggle |
| Panel power-off also blanks the mirror, or doesn't work on One UI 7/8 | D2 fails | Minimum brightness via `settings put system screen_brightness` |
| Mirror output ignores the logical size (keeps pillarboxing) | D3 fails | Accept pillarboxing; still lower the render size to reduce GPU load |
| `cmd role` blocked for shell on One UI | Silent D4 fails | System dialog plus the alias-disable fallback |
| Disabling the alias doesn't hand home back in fallback mode | Stuck as home | Open *Default apps → Home* settings on exit |
| Thermal throttling when docked and charging | Frame drops | Thermal-status warning in the top bar; recommend Pause USB PD |

## 12. Roadmap

- **Phase 0: Hardware verification.** Run every item in [DEVICE_TESTING.md](DEVICE_TESTING.md)
  on the S23 Ultra and record results. Adjust fallbacks.
- **Phase 1: Core docked loop.** *(scaffolded)* Session lifecycle, dashboard, controller
  navigation, launch/return, undock handling, performance budgets in place.
- **Phase 2: Library.** Curation, collections, search, streaming shelf, emulation, artwork, settings screen.
- **Phase 3: Polish.** UI sounds (muted while a game runs), A/B swap, thermal warnings,
  max-resolution setting, real cover art.
- **Phase 4: Reach.** More devices (Pixel 8+, other Samsungs), dock/TV compatibility list,
  optional auto-start on dock.
