# Changelog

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
