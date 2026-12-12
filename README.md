# Thunder Glass Engine

Native (no Xposed, no root) liquid-glass engine for Thunder A17, ported from
[GlassLayer](https://github.com/Mahmud0808/GlassLayer). Everything that is pure graphics/logic lives
here; only the tiny "call the engine from class X" hooks stay on the app side.

**License: GPL-3.0** (GlassLayer is GPLv3, so this derived engine is too). Keep this repo public, keep
LICENSE + the Kyant AndroidLiquidGlass Apache-2.0 notice, and credit drdisagree/GlassLayer.

## Build / install
Actions -> "Build engine dex" -> download `thunder-glass-engine-dex` (`classes.dex`, `mapping.txt`).
Add `classes.dex` as the next free `classesN.dex` in `framework.jar`. R8 moves the Kotlin stdlib and all
non-public classes into `com.thunder.glass.internal.r.*` so it cannot clash with SystemUI's Kotlin.

## What is inside
- Glass core: shader, renderer, rim, blur, backdrop capture (+ failure diagnostics), `ViewGlassDrawable`
- `GlassConfig` + `PrefKeys` (same keys/defaults as the app), `ModulePrefs` on Settings.System (live, no restart)
- `CapturePacing`: performance mode fps cap, battery-saver and thermal actions (pause/ultra/saver/balanced)
- Water ripple (shader, simulation, overlay window), unlock ripple, charging ripple, fingerprint sensor point
- Lock-screen clock glass (mask, wallpaper blur, tracker), clock view detection
- `ViewGlassUnderlay`: glass under any View (buttons, dialogs, cards) via begin/end draw, press spring + highlight
- Dim-window tracker, doze tracker, touch tracker, cross-window-blur state, display root layer
- Helpers: KyantThumb, track/thumb colours, switch/slider motion, solid shapes, keyboard slab, settings card shadow

## Settings (Settings.System, key = `thunder_glass_<name>`)
Same names as the original app: `enabled` (0/1), `performance_mode` (0 full, 1 balanced 60, 2 saver 30, 3 ultra 15),
`battery_saver_action`, `thermal_action`, `blur_radius` (dp), `refraction/reflection/rim/shadow` (percent, 100 = default),
module switches (`tiles`, `footer`, `notifications`, `buttons`, `folder`, `unlock_ripple`, ...) and tints in percent (`tile_tint` = 30 ...).
Per-surface style override: `<surface>_blur_radius`, `<surface>_refraction`, ... (negative = inherit).
Example: `settings put system thunder_glass_tile_tint 40`. Default for `enabled` is ON in this build.

## Hook map (what the app side calls). All are static on `com.thunder.glass.GlassEngine`
| Where to hook | Call |
|---|---|
| `View.draw(Canvas)` start / end (framework) | `beginViewDraw(view, canvas)` -> token, `endViewDraw(view, canvas, token)` |
| `View.drawableHotspotChanged(x,y)` | `onHotspotChanged(view, x, y)` |
| any View you want glass on | `attach(view, "surface")` or `attachUnderlay(...)`, `attachPress(view, "buttons")` |
| Compose draw / custom `onDraw` | `drawRegion(view, canvas, surface, l, t, w, h, radii8)` |
| `StatusBarStateControllerImpl.setDozeAmountInternal` | `onDozeAmount(float)` (also drives the AOD clock overlay) |
| `AndroidComposeView.dispatchTouchEvent` (before) | `onTouch(event)` |
| `ViewRootImpl.setView` (before) | `onWindowAdded(view, layoutParams)` |
| `RootDisplayAreaOrganizer.onDisplayAreaAppeared` (after) | `onDisplayAreaAppeared(this)` |
| `KeyguardTransitionRepositoryImpl.emitTransition` | `onKeyguardTransition(fromStr, toStr, stateStr)` |
| `KeyguardStateControllerImpl.notifyKeyguardGoingAway` | `onKeyguardGoingAway(bool)` |
| `KeyguardUpdateMonitor.onFingerprintAuthenticated` | `onFingerprintAuthenticated()` |
| `NotificationShadeWindowView.dispatchTouchEvent` | `onShadeTouch(event)` |
| `PreviewBackground.drawBackground` (start; closed folder icon) | `if (drawFolderIcon(view, canvas, style, previewSize, scale, offX, offY, scaledRadius, clipPathOrNull)) skip stock fill` |
| `Folder.dispatchDraw` (open folder panel) | `if (drawFolderPanel(this, canvas)) skip BlurBackgroundHelper + mBackground` |
| `Launcher.showDefaultOptions` (long-press on empty home screen), at the start | `if (showHomeEditBar(launcher, launcher.getHotseat())) return` else stock popup (catch-all in smali = stock popup if the engine is missing) |
| `Launcher.onNewIntent` (Home pressed), at the start | `onHomeIntent(launcher, intent)` (closes the edit bar, goes to the "Default page"; old `dismissHomeEditBar()` still works) |
| long-press popup of a folder (`FolderSystemShortcuts`) | `PopupData` "Customize folder" -> `FolderStylePickerSheet.Companion.show` -> `showFolderEditor` |
| `FolderIcon.getFolderStyle` (style 0 -> default) | `defaultFolderStyle()`; setting `folder_square` (0/1, default 1) |
| app open/close remote animation start (`RemoteAnimationRunner.onAnimationStart`, apps array) (after) | `onAppAnimationTargets(apps)` (animating apps, open and close, are kept out of the glass backdrop) |
| shell transition start (`TransitionInfo`) (after) | `onTransitionChanges(info.getChanges())` (same, for shell transitions) |
| that animation's finish / cancel (`finishCallback`, `onAnimationCancelled`) | `onAppAnimationFinished()` (auto-expires after 4 s if never called; switch `exclude_app_close`). Recents / swipe-up: `RemoteAnimationTargets.<init>` or `RecentsAnimationCallbacks.onAnimationStart` -> `onAppAnimationTargets(apps)`, `onAnimationFinished/Canceled` -> `onAppAnimationFinished()` |
| `Workspace.onScrollChanged` (at the end, before `return-void`) | `onWorkspaceScrolled(this)` (home screen page transition) |
| `AuthRippleView.onDraw`, `LightRevealScrim.onDraw` | `if (mutesStockRipple()) return` |
| `WiredChargingRippleController.startRipple` | `if (onWiredChargingRipple(this)) return` |
| `WirelessChargingLayout.onLayout` (after) | `onWirelessChargingLayout(this)` |
| `KeyguardClockViewBinder.addClockViews`, `ClockEventController.setClock` | `onClock(clock)` (also feeds the AOD clock: it remembers the stock clock faces) |
| custom clock style `addViews` / `updateClockView` | `onCustomClockView(currentClockView)` |
| `ImageWallpaper$CanvasEngine.drawFrameOnCanvas` (after) | `onLockWallpaperFrame(this, bitmap)` |
| `WallpaperService$Engine.setZoom` (after) | `onLockWallpaperZoom(this)` |
Extras: `addRefreshListener`, `addBlurListener`, `addFrameListener`, `playRipple(ctx,x,y,scale)` (test), `setDebug`.

## Allowing a new app (capture)
`adb shell setprop log.tag.ThunderGlass D`, then `logcat -s ThunderGlass`. The engine logs once per process why capture failed:
`READ_FRAME_BUFFER` (privapp-permissions xml, priv-app only), missing capture API (hidden-API whitelist), or no buffer.

## Still on the app side (needs the app's own classes / Compose)
The Compose modifier plumbing for QS tiles, sliders, switches, volume panel, notification rows, QS open motion
(they call `drawRegion`), and the SystemUI class names above. Engine API for them is ready.

## Status
Ported and statically reviewed, **not compiled yet** (no Android SDK where it was written). First CI run may need small
compile fixes: send the log.

## Folder page look (settings, Settings.System)
- `thunder_folder_page_style`: open folder page transition, 0 plain slide, 1 cube (default), 2 flip (old look)
- `thunder_folder_dots_autohide`: 1 (default) page dots fade out after ~1.2 s and wake on swipe, 0 always visible
- Closed folder swipe: cube turn. Open folder dots: tap a dot to jump to that page, active pill slides with the finger.

## Notification numbers (switch `thunder_badge_numbers`, default 1)
- Every BubbleTextView (home, dock, open folder, drawer): `BubbleTextView.drawDotIfNecessary` first line -> `if (drawAppBadge(this, canvas)) return` (smali hook, needs BubbleTextView.smali).
- Closed folder: `FolderIcon.drawDot` first line -> `if (drawFolderBadges(this, canvas)) return`. Each shown app gets its own badge on its mini icon; apps not on the shown preview page add up to one small badge on the folder corner.

## Home edit bar (OEM look, replaces the long-press popup)
Round glass buttons (Wallpaper & style, Widgets, Home settings) in place of the dock: the dock slides down + fades, the buttons spring up
one after the other; close = tap on free space, Back, Home, vertical swipe or long-press (drag start). Horizontal swipes keep it open.
Off switch: `settings put system thunder_glass_home_edit_bar 0` (stock popup again). Glass surface = `popup` (its blur/tint settings apply).
Widgets sheet is reached by reflection (`WidgetsFullSheet.show`), wallpaper/settings by intent. Code: `HomeEditBar.kt`.

Edit mode extras (HomeEditBar.kt / EditConfirmDialog.kt): while the bar is open every app / folder on the home screen gets an x badge (ViewOverlay drawables,
touches seen through the Window.Callback wrapper). x on an app = glass confirm dialog -> uninstall (PackageInstaller, falls back to ACTION_DELETE;
system apps / shortcuts = "Remove from Home" via Launcher.removeItem). x on a folder = confirm -> pop animation -> Launcher.removeItem (deletes folder + contents),
then the apps are re-added with LauncherModel.addAndBindAddedWorkspaceItems (stock "new app" placement: free cells, new page when full). Log tag ThunderGlass "home edit bar:".

## Home edit mode (long-press on the empty home screen), settings
- `thunder_glass_home_edit_hide_remove`: 1 (default) the stock "Remove" drop target at the top is hidden while the bar is open (the x badges remove)
- `thunder_glass_home_edit_page_highlight`: 1 (default) pages show the rounded drag highlight for the whole edit mode, not only while dragging
- `thunder_glass_home_edit_dock_on_drag`: 0 (default) dock stays away and the buttons stay while dragging, 1 = old look (dock back, buttons away)
Log tag `ThunderGlass`: "home edit bar: page highlight via ..." tells which launcher hook was found.

Edit bar: Pages, Wallpaper, Widgets, Home settings. "Pages" turns the same bar into a strip of page cards (thumbnail, home =
default page, x = remove page, "Add page" card); Back / tap outside / starting a drag returns to the buttons. Removing a page
removes its items from Home (apps stay in the drawer). The default page is saved in the launcher's own prefs and used by the
`onHomeIntent` hook. The uninstall screen no longer closes edit mode.

## Home screen page transition
Edit bar -> **Transition** opens a sheet with a live preview of every style; tap = pick, the home screen turns one page and back as a demo.
Stored in the launcher's own prefs (`thunder_glass_transition`, key `style`): 0 Slide (stock), 1 Cube, 2 Flip, 3 Fan,
4 Swing, 5 Portal, 6 Door, 7 Cascade, 8 Dynamic (random style on every page change), 9 Jelly, 10 Vortex, 11 Elevator, 12 Glide (iOS-like), 13 Genie (default), 14 Flap, 15 Topple, 16 Seesaw, 17 Carousel. No style ever draws two pages' icons on top of each other. Code: `WorkspaceFx.kt` (maths + hook), `TransitionPicker.kt` (sheet). Needs the one smali hook above
(`smali/com/android/launcher3/Workspace.smali`).

## Performance
- `BackdropCapture` polls every 100 ms (not every frame) while no glass view is on screen.
- `JankMonitor` (debug): `adb shell setprop debug.thunder.jank 1`, reopen the launcher, swipe; then `adb logcat -s ThunderGlass | grep jank`.
  Prints janky frames / total, worst frame and the layout / draw / sync / gpu split every 120 frames.

## Engine threads and frame rate (`EnginePool.kt`, `EngineFps.kt`)

One shared worker team for every mode (glass, edit mode, unlock, AOD, home cards), and one frame rate.

- `EnginePool` render lane: cores - 1 threads (2..4), foreground priority. Backdrop blur and anything that feeds a frame.
- `EnginePool` io lane: 2 threads, background priority. Settings writes (unlock settle), lock screen wallpaper decode, binder calls to the page app (home cards, widget options).
- Every worker measures its own load (share of the last 0.5 s spent running tasks). One queue per lane, so a free worker always takes the next task.
- `EnginePool.split(tag, count) { from, to -> }` is the load-aware split: it learns what the job costs and cuts it so no thread carries more than 45% of a frame, using only the workers that are free, and joins the slices in sync (waits at most 24 ms, returns false if a slice was late). A cheap job stays on the caller's thread. `parallel(...)` is the fixed split over all render threads. Both are for the layered AOD scenes.
- `EngineGovernor`: every 0.5 s (only while the engine works, no timer) it looks at the busiest render thread and at late main-thread frames. If more than 25% of frames are late, or a thread stays above 80% while 8% or more are late, the engine rate steps down 60 -> 48 -> 40 fps; after about 2 calm seconds it steps back up; idle 3 s = full rate. Logcat: `engine load: busiest thread 86%, late frames 12% -> 24 fps (step 1)`. Off by default; on with `thunder_glass_engine_adaptive 1`.
- Every task runs inside `Guard`, so a failing task is logged and never kills a worker or SystemUI.
- The backdrop capture loop keeps its own looper thread (it needs timed ticks); the blur it produces is now processed on the render lane, one frame at a time, newest capture wins.
- Frame rate: `thunder_glass_engine_fps`, default **60**, `0` = follow the display. `CapturePacing` merges it with performance mode, battery saver and thermal limits (they can only lower it) and gives the result to `BackdropCapture.maxFps` and to `EngineFps`.
- Glass capture + blur has its own lower cap: 30 fps (40 fps on a 90 Hz+ panel without a load step). The UI stays at the engine rate.
- Capped at the engine rate: backdrop capture (also see above), unlock ripple and unlock styles (simulation + capture + redraw), glass redraw bursts (`ViewGlass.requestFrame`), AOD clock animations (the last frame of an animation always draws).
- Edit mode and folders (`addEngineUpdateListener`, same rate): icon wiggle (the only loop that runs all the time in edit mode), edit bar show / hide, badges and page-card recede / enter, page slide-in, folder open / close springs, folder grid resize, folder dots, glass clock settle. First and last frame always run.
- Not capped: anything the finger drives (icon drag, reorder tick, page swipe, scroll-follow effects) and the launcher's own animators (app open spring). Those stay at display rate so touch never feels late.
- Main-thread view work (rotation, translation, alpha of many views) cannot move to another thread; the rate cap and the governor are what keep edit mode light.
- Logcat: `adb logcat -s ThunderGlass` shows `engine threads: render x3, io x2, 60 fps` at start. Thread names are `ThunderEngine-render-N` / `ThunderEngine-io-N`.

## Edit mode icon wiggle
`IconWiggle.kt`: while the edit bar is open the icons (BubbleTextView / FolderIcon, not widgets) of the current page and its neighbours wiggle
(rotation only, ~1.7 degrees, alternating direction). Started / stopped from `HomeEditBar` (show / close). Tune: `AMPLITUDE`, `PERIOD_MS`.

## Smart page (swipe right on the first home page)
`SmartPage.kt`: a glass panel with clock/date, the apps last opened from the home screen, battery, storage and memory. No smali:
the launcher window callback is wrapped once (`GlassEngine.onWorkspaceBound` -> `SmartPage.install`); recent apps come from
`GlassEngine.onIconClick`; `onHomeIntent` closes it. Setting `thunder_glass_smart_page` (default 1, 0 = off).

## App open feel (spring)
`LaunchSpring.kt`: critically damped spring instead of the stock beziers for the icon -> window zoom (open) and the same spring feel for the close (`tuneClose`). Smali: three calls in
`QuickstepTransitionManager.<init>` (`appOpenInterpolator`, `appOpenXInterpolator`). Setting `thunder_glass_launch_spring` (default 1, 0 = stock).

## Glass bubble on app open (BubbleOverlay)

ClipIconView.draw (smali hook) calls `GlassEngine.bubbleOverlay`: a soft glass sheen over the icon while it grows into the app window.
Strong on the small icon, gone when it fills the screen. Off switch: `settings put system thunder_glass_bubble 0`. Strength: `MAX_ALPHA` in BubbleOverlay.kt.

## App animation presets + smoother launch

- Edit bar -> **App animation**: 12 presets (iOS, Snappy, Gentle, Silk, Pop, Cinematic, Glide, Float, Liquid, Orbit, Thunder, Stock). Silk / Cinematic / Pop / Thunder are time-compressed (`speed` in AppAnimStyle). The choice works at once
  (the launcher gets one delegating interpolator, see LaunchSpring / AppAnimStyle) and the close spring (home gesture and back) follows it.
- Curves are eased in over their first 5 %: a late first frame no longer shows as a jump.
- BackdropCapture runs at most ~30 fps while an app opens / closes (`LAUNCH_INTERVAL_MS`), so it does not compete with the zoom.
- Edit bar shows 5 buttons whole and the 6th half, the rest scrolls sideways (`VISIBLE_BUTTONS`).

## Smart page redesign (SmartContent)

The page is now built by `SmartContent.kt`: greeting, 10 quick buttons (torch toggles; the rest open Internet / Bluetooth / Calculator / Camera /
Alarm / Timer / Calendar / Downloads / Settings), Today (+ year progress), Recent from home (only when there are any), Water counter
(saved per day in prefs `thunder_glass_smart`), Battery, Storage and Memory rings, and a search pill. Cards rise in one by one while the panel
slides open, bars / rings fill and numbers count up, cards sink under the finger, the list stretches at its ends, and a fade keeps scrolled
cards out of the status bar and the search pill. Water goal / cup size: `WATER_GOAL`, `WATER_CUP_ML`.

## Smart page: frosted cards, app search, back

- Cards are frosted (translucent fill + hairline, no live backdrop): 7 glass cards made the page lag. `frost()` in SmartContent.
- Search pill: type to filter the installed apps (best match first, max `MAX_APP_RESULTS`), the last row is "Search Google for ..."; the keyboard's
  search key opens the best app, or the web if there is none. The pill and results follow the keyboard (WindowInsetsAnimation).
- Back: works while the page is still sliding in; an open search closes first, then the page; 3-button / key back goes through
  `Gesture.dispatchKeyEvent`; with predictive back (Android 14+) the page follows the back swipe and springs back if cancelled.

## Smart page: frosted page, search page, settings per card

- The page is frosted: a light tint, with the home screen behind it blurred once (`applyBlur`, RenderEffect on `android.R.id.content`,
  Android 12+, `BLUR_DP`). Cards are flat 70 % translucent fills (cheap): `frost()` in SmartContent.
- Search: the pill opens a search page (the field glides from the pill to the top, keyboard up, results under it). Apps first, last row
  "Search Google for ...". Empty field shows your recent apps. Logs: `adb logcat -s ThunderGlass | grep "smart page"`.
- Every card opens its own settings: Today -> Date & time, Battery -> Battery usage, Storage -> Storage, Memory -> About phone,
  Water -> its own goal / cup size sheet.

Now playing line: NowPlayingSeekGlow reads the widget's line view description ("tnp|position|at|speed|duration|playing|accent") and draws
an AGSL line (SeekGlowView) over it in the host's overlay, animated every frame from the player's clock.

## Unlock styles (Settings.System `thunder_glass_unlock_style`)
0 Water ripple (default, refraction), 1 Aura (glow ring), 2 Aurora (ribbons rising), 3 Prism (RGB dispersion shockwave),
4 Bloom (soft flash + glass ring + light sweep), 5 Edge (rainbow light around the screen border), 6 Random (new style each unlock),
7 **Off** (no lock screen effect, the stock ripple stays muted), 8 Halo (premium, one crisp ice-white ring), 9 Glint (premium,
glass sheen with colour fringes), 10 Thunder (unique, flash + jagged electric rays), 11 Veil (premium, pastel curtain lifting
up the screen), 12 Stardust (unique, twinkling sparkles in a wave), 13 Sonar (unique, echo rings + radar sweep).
The ids are stored, so old values keep working; the picker shows them in `UnlockStyle.ORDER` (Off first, Random last).
`unlock_ripple_duration` (ms, default 1400), `unlock_ripple_strength` and `unlock_ripple_speed` apply to every style except Off.
Edit bar -> **Unlock style** opens a sheet with a live preview of every style and two length sliders; tap = pick (writes the setting). Needs WRITE_SETTINGS for the launcher (a system app has it).
Example: `settings put system thunder_glass_unlock_style 10`. Code: `UnlockStyle.kt` (ids + AGSL), `UnlockStyleView.kt`, `RippleOverlay.kt` (picks the view), `UnlockStylePicker.kt` (sheet).
`UnlockStyle.kt` / `UnlockSettle.kt` are copied into the Thunder Styles app (`UnlockKit.kt`): change both together.
No extra smali: the styles use the same unlock hooks as the water ripple.

## Unlock settle (Settings.System `thunder_glass_unlock_settle`)
After an unlock the home screen settles into place (iOS / ColorOS feel). Works together with any unlock style.
0 Off, 1 Zoom (home comes from slightly bigger, iOS-like, default), 2 Rise (home grows out of the depth with a soft spring),
3 Spring (icons pop in row by row), 4 Ripple (icons pop in as a wave from the fingerprint sensor), 5 Float (icons float up
from the dock), 6 Random, 7 Soft (premium, soft fade + tiny zoom), 8 Drop (icons drop in from above and bounce), 9 Sweep (icons
slide in left to right), 10 Burst (icons fly out from the middle), 11 Twist (icons spin into place). Picked in the same **Unlock style** sheet, second row "Home after unlock".
`unlock_settle_duration` (ms, default 840, 300..3000) stretches the whole animation.
Signal: SystemUI (`UnlockRipple`, on the existing keyguard hooks) writes a changing number to `thunder_glass_unlock_tick`;
the launcher's settings observer sees it and animates the current page + dock (`UnlockSettle.kt`). The launcher remembers
its workspace in `onWorkspaceBound` / `onWorkspaceScrolled`. Whole-home zoom uses `View.animationMatrix`, icons use
scale / alpha / translationY and are always put back at the end. No extra smali.
Example: `settings put system thunder_glass_unlock_settle 3`.

## Always-on display clock (`AodOverlay.kt`, `AodClockPainter.kt`)
The stock AOD stays (notifications, smartspace, brightness). When Styles has a Thunder clock picked and the AOD is really on
(`doze_always_on` = 1 and doze amount 1.0), the engine hides the stock clock faces with `View.setTransitionAlpha(0)` (no SystemUI
animation uses it, so nothing fights it) and draws its own clock in a small overlay window (`TYPE_SECURE_SYSTEM_OVERLAY`, same as the
unlock ripple) exactly where the stock clock is, so the icons below still line up. Entry fade + scale, a slide on every minute change,
a few pixels of burn-in drift. **Unlock glide**: when the doze amount falls below 0.99 the Thunder clock moves to where the stock lock screen clock is
while it fades out and the stock clock fades in (380 ms, `AodClockView.startUnlock`); AOD coming back mid-glide cancels it.
- **Only the clock is hidden.** Date, weather / smartspace, notification icons, battery / charging text of the stock AOD stay. A view whose
  class or id name has one of `date smartspace weather notification icon battery charging indication media fingerprint alarm` is never
  hidden; a container that holds such a view is entered and only its clock parts are hidden (`AodOverlay.collect`).
- Required smali hooks (all already in the hook map): `setDozeAmountInternal` -> `onDozeAmount`, `KeyguardClockViewBinder.addClockViews` and
  `ClockEventController.setClock` -> `onClock`. Nothing else.
- **Position**, Settings.System `thunder_aod_clock_position`: 1 Top (default, 12 % of the height, like the Styles preview), 0 System spot (centred in
  the stock clock's rectangle; when the stock clock is smaller, e.g. a small clock while notifications are shown, ours shrinks to fit so it
  does not run into them), 2 Centre. In Top / Centre the system's own date and icons stay where SystemUI puts them (below the stock clock's spot).
- **Keeps clear of notifications (dynamic).** A `ViewTreeObserver` layout listener on the keyguard root re-measures, 60 ms debounced, every time the
  layout changes (a notification of any app comes, goes or grows, the pulse opens). `AodOverlay.obstacleTop` finds the first thing below the clock
  (notification rows in the `notification*stack/scroll*` view, the AOD notification icon row, a heads-up, the date / smartspace line); the clock keeps an
  18 dp gap above it: it moves up first, shrinks (min 45 %) only when that is not enough, and glides there in 320 ms. Log: `aod fit` is silent, check by posting a notification.
- **Animated styles** (`AodClockPainter.drawAnimated`): Roll (digits roll up one by one, only changed digits move), Bounce (digits pop in with an overshoot,
  a changed digit pulses), Ring (a ring fills with the minute, sweeps in at the start), Sketch (outline traced stroke by stroke, a changed digit is traced again).
  Entry 1.1 s, minute change 0.7 s, nothing runs between minutes (AOD stays cheap).
- **Styles switches** `thunder_aod_show_date` / `_show_notifications` / `_show_battery` (default 1): on 0 the engine hides the system's own view by name
  (`date`, `notification`+`icon`, `battery`/`charging`) with `setTransitionAlpha(0)`. Best effort; the log line "aod hidden by Styles switches" lists what it hid.
- Settings.System `thunder_aod_clock_style` (0 System = hands off, 1 Classic, 2 Stacked, 3 Thin, 4 Outline, 5 Mono, 6 Analog,
  7 Thunder, 8 Words, **animated:** 9 Roll, 10 Bounce, 11 Ring, 12 Sketch), `thunder_aod_clock_color` (0 White .. 6 Thunder gradient). Written by the Styles app, read live (no restart).
- `AodClockPainter.kt` is the same file as in the Styles app (previews), only the package line differs. Change one, change both.
- Test: `adb shell settings put system thunder_aod_clock_style 7` with the always-on display on, then lock the phone.
- Log tag `ThunderGlass`: "aod clock shown: style=N" and "aod stock clock hidden: View#id, ..." (the exact views that were hidden;
  if the date or icons still vanish, that line says which view took them with it). Failures are caught by `Guard` (never crash SystemUI).
