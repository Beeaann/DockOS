# DockOS

[![Build](https://github.com/Beeaann/DockOS/actions/workflows/build.yml/badge.svg)](https://github.com/Beeaann/DockOS/actions/workflows/build.yml)

**Turn an Android phone into a TV game console.** Plug the phone into a TV over USB-C → HDMI,
pick up a controller, and get a fast, controller-first game dashboard. The phone screen
switches off and the picture fills the TV. Unplug and whatever you were playing carries on in
your hands.

DockOS is an Android app, not a custom ROM or a Samsung DeX skin. You turn the console **on**
by opening DockOS, and **off** with *Power → Exit console*, which hands everything back to your
normal phone launcher.

> **Status: early development.** HDMI mode switching and the frame rate limits were checked by hand
> on a **Samsung Galaxy S23 Ultra** and a Panasonic TV. The complete app still needs device testing.
> See [docs/DEVICE_TESTING.md](docs/DEVICE_TESTING.md) and help by filing a device report.

## How it works

| You do | DockOS does |
|---|---|
| Open DockOS | Console on: becomes your home app so the controller's Home button always comes back to the dashboard |
| Plug into the TV | Turns the phone panel off; resizes the phone's display to the TV's aspect ratio so the picture fills the screen (no black side bars) |
| Pick a game | Launches it full screen on the TV; exiting the game returns to the dashboard |
| Unplug mid-game | Turns the phone screen back on; the game keeps running in handheld mode |
| Menu → Exit console | Restores your resolution, screen and default launcher exactly as they were |

### The home screen

- **Game row:** games and anything you've played from DockOS. The selected game grows, its
  name and button prompts appear above it, and the background takes on its colors.
- **Running indicators:** games still running in the background get a ▶ badge and move to
  the front. Press **X** (or **+ → Close software**) to close one, like on a console.
- **Top bar:** your Google Play Games avatar (opens your profile and friends), Store, All
  software, Controllers, Settings and Power on the left; the time, network status and battery
  percentage on the right.
- **Bottom bar:** connected controllers (up to four), plus status such as the TV resolution.
- **Light and dark mode:** follows your system setting by default; change it in *Settings → Theme*.

The TV shows a **mirror** of the phone. That is deliberate: every Android game works, with no
per-game compatibility problems, and undocking mid-game is seamless. See
[docs/DESIGN.md](docs/DESIGN.md) for the reasoning.

## Requirements

- Android 11 or newer, on a phone with **wired video output** (USB-C DisplayPort Alt Mode).
  Galaxy S8 and newer flagships support this; many budget phones do not.
- A USB-C → HDMI adapter, ideally a hub with USB-C power passthrough so the phone charges while you play.
- A Bluetooth or USB controller (Xbox, PlayStation, 8BitDo, etc.).
- Wi-Fi, for **enhanced mode** (strongly recommended). Nothing else to install, no root, no PC.

### Enhanced mode

A normal app can't turn the phone panel off while mirroring continues, change the display
resolution, or close other apps. DockOS has a built-in client for Android's own **Wireless
debugging** that gives it the same permissions you'd have over ADB, without root, a PC or a
companion app. You pair it once (like pairing a computer); after that DockOS reconnects by
itself, including after reboots and USB unplugs, as long as the phone is on Wi-Fi.

| Feature | Enhanced mode | Without |
|---|---|---|
| Console dashboard, controller navigation, launching games | ✅ | ✅ |
| Phone screen off while docked | ✅ | ❌ screen stays on |
| Picture fills the TV (matches the TV's aspect ratio) | ✅ | ❌ side bars on a 16:9 TV |
| Switching the home app on start/exit | ✅ silent, never asks | ⚠️ Android asks; if you decline, DockOS stops asking (*Settings → Home button* to change) |
| "Running" badges | ✅ every game that is actually running | ⚠️ last game started from DockOS, until you close it |
| Close software | ✅ removes the game from memory and Recents, then confirms it is gone | ❌ opens App info so you can use *Force stop* |
| Sleep from the Power menu | ✅ | ❌ |

## Setup

1. **Install DockOS.** Download the APK from the latest
   [build artifacts](https://github.com/Beeaann/DockOS/actions/workflows/build.yml) or
   [build it yourself](#building-from-source).
2. **Samsung only: stop DeX from taking over the TV.** In *Settings → Connected devices →
   Samsung DeX*, turn off auto-start when HDMI is connected. The exact path varies by One UI
   version. When you plug in, the TV should mirror the phone.
3. **Turn on enhanced mode** (one time, about a minute): DockOS → *Settings → Enhanced mode*.
   1. Turn on Developer options if they aren't already (*About phone → Software information*,
      tap *Build number* 7 times). DockOS has a button that opens the right page.
   2. Tap *Start pairing*. DockOS opens Developer options: turn on *Wireless debugging*, open
      it, and tap *Pair device with pairing code*.
   3. Pull down the DockOS notification and type the 6-digit code. Done.
4. **Optional, Samsung: reduce heat.** In *Game Booster* settings, enable *Pause USB Power
   Delivery* (S23 series and newer). The phone then runs from the charger instead of charging
   the battery while you play.

## Using it

- **Turn on:** open DockOS from your app drawer.
- **Navigate:** D-pad or left stick moves, **A** starts or resumes, **+ (Start)** opens game
  options, **X** closes a running game, **B** goes back.
- **Touch:** everything also works on the touchscreen. Tap a game to select it, tap again to
  start it, long-press for options; the on-screen button prompts are tappable.
- **Turn off:** *Power → Exit console*, or *Exit console* in the DockOS notification.
- **Google Play profile:** optional; requires a one-time Play Console setup. See
  [docs/PLAY_GAMES_SETUP.md](docs/PLAY_GAMES_SETUP.md).

## Building from source

Requirements: JDK 17 and the Android SDK (API 34). Android Studio already includes both.

```sh
git clone https://github.com/Beeaann/DockOS.git
cd DockOS
./gradlew assembleDebug          # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # unit tests
./gradlew lintDebug              # lint
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Troubleshooting

**Wrong resolution or everything looks huge after a crash.** DockOS saves your original
settings and restores them the next time enhanced mode is connected: open DockOS and choose
*Exit console*. To fix it by hand:
```sh
adb shell wm size reset
adb shell wm density reset
```
On Samsung, re-selecting your choice under *Settings → Display → Screen resolution* also works.

**The phone screen stays black.** Unplug the cable; undocking always turns the screen back on.
Pressing the power button twice also wakes it.

**Where does sound go when docked?** Android sends game and media audio to the HDMI output
(the TV) automatically while the adapter is connected; Bluetooth headphones take priority if
connected. Check with *Settings → Diagnostics → Audio*. With HDMI, the phone's volume is often
fixed at maximum, so use the TV remote for volume.

**DockOS keeps opening when I press Home.** The console is still on. Use *Exit console*, or
choose a different app under *Settings → Apps → Default apps → Home app*.

## Project docs

- [Design](docs/DESIGN.md): goals, decisions, architecture, roadmap
- [Device testing](docs/DEVICE_TESTING.md): Phase 0 hardware verification checklist
- [Google Play Games setup](docs/PLAY_GAMES_SETUP.md): enabling the profile and friends list
- [Contributing](CONTRIBUTING.md)

## License

[MIT](LICENSE). Bundled libraries: [LibADB Android](https://github.com/MuntashirAkon/libadb-android)
(used under Apache-2.0), [Conscrypt](https://github.com/google/conscrypt) (Apache-2.0),
[Bouncy Castle](https://www.bouncycastle.org/) (MIT) and AndroidX/Jetpack (Apache-2.0).

DockOS is an independent project. It is not affiliated with Samsung, Google or
Nintendo, and it does not include or download games, ROMs or BIOS files.
