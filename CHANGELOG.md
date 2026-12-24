# Changelog

## v1.3.2

### FPS Counter — Active-Mode Block Selection
- **Fixed 0 fps when overlay or status bar is enabled**: v1.3.1 picked the timestats block with the **highest `renderRate`**, but on a 360 Hz vsync panel with a 120 Hz content cap that block's `totalTimelineFrames` counter only advances on vsync ticks — it's nearly frozen while content renders at 120 Hz, so the readout sat at 0 fps. Both pollers now track each block's raw counter across polls and pick the block whose counter **advanced the most** since the last poll, i.e. the mode actually rendering content.
- **Removed incorrect u16 wrap logic**: `totalTimelineFrames` / `totalFrames` are 32-bit counters on current hardware (observed values well above 65536); the 65536 rollover correction in v1.3.1 could corrupt deltas. A raw decrease now simply means the block set changed (mode switch / DP connect) and the baseline re-seeds.
- `StatusBarFpsHook.readTotalFrames` replaced with `readBlockValues`, which returns the per-block counter list; the hook's delta computation matches the overlay's.

---

## v1.3.1

### FPS Counter — Phone-Only, Wrap-Safe
- **Fixed 0 fps / wrong-block selection**: The phone-only FPS fix in v1.2.6 picked the first `totalTimelineFrames` block, which on this panel (SM8850 / 360 Hz vsync) is a **frozen sub-mode** — the overlay and status bar sat on 0 fps. Now both pickers select the **highest-rate** timestats block (the phone's own panel; any attached DP/HDMI display reports a lower rate and is ignored).
- **u16 wrap handling**: `totalFrames` / `totalTimelineFrames` roll over at **65536**. A raw value decreasing between two samples is a wrap, not a negative delta; the delta is now `(last - cur) + 65536` when a rollover is detected. This removes both the 0-fps dropouts and the occasional over-cap spikes the wrap was causing.
- The status bar's local poller (`StatusBarFpsHook.readTotalFrames`) uses the identical highest-rate + wrap-safe logic so it and the overlay always agree.

---

## v1.3.0

### Status Bar 2-Line Centering
- **True geometric centering for 2-metric columns**: The `0.86` line-spacing multiplier compresses the gap between the two stacked values, which pulled the second line upward and made a 2-metric column read top-anchored even with `Vertical Offset = 0`. The block now shifts down by half the saved inter-line gap, so `0` lands the two values on the bar's true geometric center. The `Vertical Offset` control still nudges from that centered position.
- Single-metric columns (multiplier `1.0`, no saved gap) are unchanged.

---

## v1.2.6

### Phone-Only FPS Counter
- **FPS now reports the phone's own refresh rate when DisplayPort/HDMI output is active.** The legacy global `totalFrames` counter mixes all displays, so the overlay and status bar could show the monitor's rate (e.g. 60/144 Hz) instead of the phone's 120 Hz.
- Both pollers (overlay `FpsService` and SystemUI `StatusBarFpsHook`) now prefer the per-mode `totalTimelineFrames` counter — its blocks follow the phone's `mPrimaryFrameRates` order, so block 0 is always the phone's primary mode (120 Hz). Falls back to the legacy global counter when no per-mode blocks exist (older builds / single-display devices).
- Same reading on overlay, status bar, and Quick Settings tile: all driven by the same phone-only counter.

---

## v1.2.5

### PCB / Board Temperature
- **New `PCB / Board Temp` metric** for both the floating overlay and the status bar metric editor, labeled `🖥️🌡️` on the overlay and `PCB / Board Temp` in-app.
- **Reads the real motherboard sensor** (`thermal_zone` type `batt_temp` on Xiaomi/SM8850 — the board sensor near the SoC and charging IC, not the battery cell NTC). This is the same reading HyperOS's MCA charging derate watches, so it shows the temperature that actually triggers the 5W charging drop, even when a Peltier cooler keeps the battery NTC cool.
- Reads directly inside SystemUI (zero-root, cached zone discovery) and syncs to the status bar via `ACTION_FPS_UPDATE` when the overlay is expanded, keeping both displays identical.
- Defaults to OFF with its own color picker (deep orange `#FF6E40`); the metric now brings the total to 9 selectable status bar metrics and 12 expanded overlay metrics.

---

## v1.2.0

### Dynamic 2-Column Status Bar (LSPosed / SystemUI)
- **Customizable 2-Column Layout Editor**: Configure up to **2 columns** with **1–2 metrics per column** (works on both Left and Right status bar positions) — add, remove, or swap top/bottom order directly in the app.
- **8 Zero-Root Status Bar Metrics (Values Only)**: Choose from `FPS`, `Battery Temp`, `Watts`, `RAM Free`, `RAM Used`, `CPU Temp` (real core sensors, excluding hardware trip thresholds), `GPU Temp`, and `Shell / Skin Temp` — all read directly inside SystemUI with zero background service.
- **Dynamic 1-Line / 2-Line Sizing**: Single-metric columns stay centered at your normal `Font Size` (default `FPS` alone looks identical to previous releases); 2-metric columns stack cleanly using the new independent **`2-Line Font Size`** (`6–14 sp`, default `8 sp`) with tabular digits (`tnum`) to prevent horizontal jitter.
- **True HyperOS Bold Weight**: Uses HyperOS's variable `MiSansVF` font (`'wght' 650` Bold / `'wght' 500` Normal) and explicit `700` weight across other typefaces for crisp, native status bar boldness.
- **100% Overlay ↔ Status Bar Metric Sync**: Unified thermal zone discovery across Overlay and Status Bar, with expanded overlay metrics synced live onto `ACTION_FPS_UPDATE` so both displays always show the exact same reading.

### Floating Overlay & Live Previews
- **Shell / Skin Temp (`📱🌡️`)**: Added device shell / board sensor temperature (`board_sensor_temp` / `quiet_therm`) as an 11th selectable expanded overlay metric with its own color picker.
- **Interactive Overlay Preview**: Tap the Overlay Appearance preview box to cycle **Collapsed** → **Horizontal** → **Vertical** with live icons, per-metric colors, `•` separators, and row wrapping.
- **Live 2-Column Status Bar Preview**: Status Bar preview strip now renders your exact 1- or 2-column layout in real time.

---

## v1.1.0

### Floating Overlay
- **10 Selectable Expanded Metrics**: Toggle any combination of Battery Temp (`🔋🌡️`), Watts (`⚡`), CPU Temp (`⚙️🌡️`), GPU Temp (`🎮🌡️`), CPU Usage & Freq (`⚙️`), GPU Usage & Freq (`🎮`), RAM Used (`💾`), RAM Left (`🆓`), Virtual RAM Used (`🔄`), and Virtual RAM Left (`♻️`), each with its own independent color picker (font family, weight, and size inherit from FPS).
- **Compact Icon Prefixes**: Clean icons (including `🎞️` for FPS) with paired temp icons joined cleanly (`🔋🌡️`, `⚙️🌡️`, `🎮🌡️`) and a single space before each value.
- **Customizable Horizontal Row Wrap**: Choose how many items appear per row in Horizontal mode (`2`, `3`, `4`, `5`, `6`, or `All`; default `4`) with tight `•` separators; Vertical mode stacks cleanly downwards with no `•`.
- Starts collapsed (FPS only) on first setup; sensors are only read when expanded and enabled.

### Battery & Performance
- **Zero-Tick SystemUI Standby**: `StatusBarFpsHook` completely pauses its sampling timer on screen-off, doze/AOD, or disable.
- **Foreground-Gated IPC**: Status Bar only broadcasts `ACTION_STATUSBAR_ACK` while `MainActivity` is in the foreground (`ACTION_APP_PAUSED` stops IPC immediately on background).

---

## v1.0.0 — Initial Official Release

### Status Bar FPS (LSPosed / SystemUI)
- Native integration into HyperOS `StatusBarIconController` & `IconManager` (right side, leftmost slot — works across Home, Lockscreen, and Quick Status Bar).
- Left-side mode beside the status bar clock (automatically hidden on Lockscreen and AOD).
- Coexists cleanly with HyperCeiler battery info and stock network speed (always leftmost regardless of toggle state).
- Smooth native AOD / lockscreen transitions and zero blinking on heads-up notifications.
- Full typography customization: font size, bold weight, system/custom `.ttf`/`.otf` fonts, horizontal margins, vertical offset, and dynamic clock color sync.

### Floating Overlay
- Minimal, buttonless draggable overlay with gesture controls:
  - **Single tap**: cycles **Collapsed** (FPS) → **Horizontal** (FPS + Temp + Watts) → **Vertical** (stacked) → **Collapsed**.
  - **Double tap**: pins / unpins overlay position to prevent accidental dragging.
- Independent **FPS**, **Temperature**, and **Watts** color pickers (font family, weight, and size inherit from FPS).
- Smart boundary clamping, portrait/landscape orientation handling, Quick Settings tile toggle, and `system_server` exemption so the overlay stays visible over Settings and secure dialogs.

### Performance & Battery
- Single-producer SurfaceFlinger TimeStats architecture: only one poller runs at a time across Overlay, Status Bar, and App, keeping all enabled displays in exact sync.
- Battery temperature & wattage are only sampled when the overlay is expanded.
- Zero background polling when the screen is off or the app is backgrounded.

### Signing & Updates
- Signed with the permanent release keystore (`hyperfps.jks`) for seamless in-place updates on all future releases.
