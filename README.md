# HyperFPS

A lightweight root & LSPosed real-time FPS monitor for Xiaomi HyperOS. Measures true presented frames via SurfaceFlinger TimeStats (including LTPO / VRR downclocking to 1–3 fps at idle) and displays them in the Status Bar, a Floating Overlay, and in-app.

> **Verified On:** Xiaomi 17 (`pudding_global`) • HyperOS 4.0 (Android 17) • KernelSU + LSPosed (libxposed API 102) • Package: `com.cramqin.hyperfps`

---

## Features

- **Native Status Bar FPS** — Integrated directly into `StatusBarIconController` / `IconManager` (right side, leftmost slot, including Lockscreen & Quick Status Bar) or beside the clock (left side, unlocked only). Coexists cleanly with HyperCeiler.
- **Floating Overlay** — Minimal draggable overlay with gesture controls (single-tap cycles Collapsed → Horizontal → Vertical with battery temp & watts; double-tap pins/unpins position), Quick Settings tile, and `system_server` exemption over Settings and secure dialogs.
- **Customizable Typography** — Adjust font size, weight, colors, background, margins, vertical offset, or load a custom `.ttf` / `.otf` font.
- **Battery-First Single-Producer Sync** — Only one SurfaceFlinger poller runs at a time across the Overlay, Status Bar, and App, keeping all enabled displays in exact sync and halting all polling when the screen is off or the app is backgrounded.

---

## Setup

1. Install the APK.
2. In **LSPosed Manager**, enable **HyperFPS** for **System UI** (`com.android.systemui`) and **System Framework** (`android`), then soft reboot.
3. Open **HyperFPS**, grant Root access and "Display over other apps" permission, and configure your preferred layout.

---

## Releases

Pushing a version tag (`v*.*.*`) triggers `.github/workflows/release.yml` to build and publish a signed release APK (`hyperfps.jks`):

```bash
git tag v1.0.0 && git push origin v1.0.0
```

---

## License

Licensed under the [MIT License](LICENSE).
