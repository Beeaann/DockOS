# Device testing (Phase 0)

DockOS relies on platform behavior that cannot be verified without real hardware. Run these
tests on each device, record the results below, and file a
[Device report](https://github.com/Beeaann/DockOS/issues/new?template=device_report.yml).

Most tests have a button in **DockOS → Settings → Diagnostics**. Run them with the phone **docked**
unless noted, then tap **Copy report**.

## Setup

- DeX auto-start off (Samsung). Enhanced mode on (*Settings → Enhanced mode* shows "On"), phone on Wi-Fi.
- Note your adapter/hub model and TV model and resolution.

## Checklist

| # | Test | How | Pass when |
|---|---|---|---|
| T1 | TV is visible to apps while mirroring | Diagnostics → **Displays** (docked) | A non-zero display with `presentation=true` and the TV's resolution; "DockMonitor sees" shows the TV |
| T2 | Mirror survives panel power-off | Diagnostics → **Screen off 5s** | The phone goes dark for 5 s **and the TV keeps showing the picture**; the log says `OK via …` |
| T3 | Shell can resize the display | Diagnostics → **Resolution**, then dock with the dashboard open | `profile=` matches the TV's aspect ratio; after docking, the TV picture fills the screen with no side bars |
| T4 | Original resolution is restored | Note `Override size` first; dock, then Exit console | `wm size` / `wm density` return to the noted values (e.g. Samsung FHD+) |
| T5 | Silent home swap | Fresh start → open DockOS; press Home | No dialog; Home shows DockOS. Diagnostics → **Home role** shows the DockOS package |
| T6 | Home is restored on exit | Power → Exit console; press Home | The Samsung launcher, with no chooser dialog |
| T7 | Fallback home swap (no enhanced mode) | Turn Wi-Fi off; repeat T5 and T6 | One system dialog on start; the Samsung launcher returns after exit |
| T8 | Controller navigation | Dashboard with Xbox / PS / 8BitDo controllers | D-pad and left stick move focus; A launches; + opens options; B closes dialogs and screens |
| T9 | Return from game | Launch a game, then press Home | Back at the dashboard; the game shows a ▶ Running badge and is first in the row |
| T9b | Close software | Select the running game, press X → Close | The game is closed; the badge is gone; relaunching starts fresh |
| T10 | Undock mid-game | Undock while playing | The phone screen turns on within ~1 s and the game is still running |
| T11 | Re-dock mid-game | Dock again while the game runs | The panel turns off, the game keeps running (resolution changes only after returning to the dashboard) |
| T12 | Sleep / wake while docked | Press power twice while docked | The TV picture returns; the phone panel stays on until the dashboard is next shown |
| T13 | Process death | `adb shell am kill io.github.beeaann.dockos` while a game is running, then undock | The service restarts; undock still turns the panel on |
| T13b | Enhanced mode survives unplug | Unplug and replug USB, then Diagnostics → **Enhanced mode** | Status READY; `uid=2000(shell)` |
| T13c | Enhanced mode after reboot | Reboot (on Wi-Fi), open DockOS | No home dialog; Settings → Enhanced mode shows "On" |
| T14 | Heat | 30 min of a demanding game, docked and charging | Note throttling and whether Pause USB PD helps |

## Results

| Device | Android / One UI | Adapter | TV | T1 | T2 | T3 | T4 | T5 | T6 | T7 | T8 | T9 | T10 | T11 | T12 | T13 | Notes |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Galaxy S23 Ultra | | | | | | | | | | | | | | | | | |
