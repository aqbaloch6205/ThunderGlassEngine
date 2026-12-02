# Thunder Glass Engine

Native (no Xposed, no root) liquid-glass engine for Thunder A17. Ported from
[GlassLayer](https://github.com/Mahmud0808/GlassLayer) (view path only).

**License: GPL-3.0** (GlassLayer is GPLv3, so this derived engine is too).
Shipping it inside a ROM means the engine source must be available to ROM users.
Keep this repo public and keep LICENSE + the Kyant AndroidLiquidGlass Apache-2.0 notice.
Also keep credit to drdisagree/GlassLayer.

## Build
GitHub -> Actions -> "Build engine dex" -> Run workflow -> download `thunder-glass-engine-dex`
(`classes.dex` + `mapping.txt`). R8 shrinks the engine + Kotlin stdlib and moves everything
except the public API into `com.thunder.glass.internal.r.*`, so it cannot clash with the Kotlin
bundled in SystemUI/Settings.

## Install
Add `classes.dex` as the next free `classesN.dex` in `framework.jar`. Nothing else is needed for
the engine to load in every process.

## Public API (what smali calls)
`com.thunder.glass.GlassEngine` (all static, Java types only)
- `attach(View, String surface)` / `detach(View)`: glass behind a view, its background is the shape
- `drawRegion(View, Canvas, String surface, l, t, w, h, float[8] radii)`: for self-drawing hosts
- `isEnabled(String surface)`, `setRootLayerProvider(IntFunction)`, `addFrameListener(Runnable)`, `setDebug(boolean)`

Smali example:
    const-string v0, "qs_tile"
    invoke-static {p0, v0}, Lcom/thunder/glass/GlassEngine;->attach(Landroid/view/View;Ljava/lang/String;)V

## Settings (Settings.System, live via ContentObserver)
Global: `thunder_glass_enabled`, `_max_fps`, `_blur_dp`, `_refraction`, `_reflection`, `_rim`, `_shadow`
Per surface `<s>`: `thunder_glass_<s>_enabled`, `_tint` (ARGB int), plus optional per-surface overrides of the style keys.
Example: `settings put system thunder_glass_qs_tile_tint 1090519039`

## Allowing a new app (capture)
Run with `adb shell setprop log.tag.ThunderGlass D` and read `logcat -s ThunderGlass`.
If capture fails the engine logs once per process why:
- `permission denied ... READ_FRAME_BUFFER` -> add to privapp-permissions-<app>.xml (priv-app only)
- `capture API missing` -> hidden API whitelist / wrong Android version
- `no buffer (status N)` -> layer problem

## Not in v1 (comes with the hooks)
Compose hosts (sliders, switches, QS tiles; hook calls `drawRegion` with a native canvas),
lock-screen clock glass, water ripple, motion helpers. QS tiles on A17 are Compose, so they use `drawRegion`.

## Status
Source is ported and reviewed but NOT yet compiled (no Android SDK where it was written).
First CI run may need small compile fixes. Send me the log.
