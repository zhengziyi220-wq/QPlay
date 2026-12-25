# QPlay 0.12.4 subsequent source changes — 2026-12-25 (no version bump)

- Selectively sync general upstream 0.9.7 fixes: legacy Android ABI access, compatible home button tinting, projection system bars and margins, and diagnostic titles and equal-height buttons.
- Add display recommendations (CarLink) for generic, TS7 and legacy head units. Existing frame rate and codec preferences change only after confirmation; no connection-setting changes.
- Preserve the fork's existing DPI, mode settings, scenic UI, H5 customizations and offline QR safeguards. Upstream transport, network defaults, native SDK and authorization-interface changes are not merged wholesale.
- Refresh README and changelogs. Build configuration (including desugaring and version bump) and ignore rules remain unchanged.

# QPlay 0.12.4 — 2026-12-25

- Offline diagnostic QR compression, chunking, local decoding and explicit preview. QR codes contain a limited summary only; logs are not uploaded.
- Adapted the upstream 0.9.7 diagnostic feature only.

# QPlay 0.12.3 (iCAR03 fork) — 2026-12-18

- **Re-review severe + key medium fixes**: lwIP pending append heap over-read after partial flush fixed (compact before realloc, ASan-covered); AapService boot/ACC/long-screen-off wake now goes through the unified gate (last protocol/boot-loop/dedup) instead of covering the projection page; HiCar wired continuation includes STOPPING (no double-run), pending-race and stale-intent handling, band-change reconnect no longer blocked by wired continuation; CarPlay attachSurface re-applies the latest surface after generation drops, surfaceChanged implemented. CI unit-test gate honestly skips 1 lwIP UDP loopback test that cannot pass where UDP is blocked (reported skipped and verified; run it locally where UDP works).
- **Boot auto-start migration note**: the previous boot-autostart merge may have turned the toggle on by mistake; this release corrects it to off by default. If you previously enabled "boot straight into CarPlay" or HiCar boot auto-open and boot no longer enters projection after upgrading, manually re-enable "boot into last protocol" once in settings; it will not be changed again.

# QPlay 0.12.2 (iCAR03 fork) — 2026-12-18

- **Re-review severe+medium fixes**: boot auto-start migration no longer turns itself on for everyone (explicit values only, untouched defaults off, already-migrated installs corrected); HiCar wireless boot reconnect restored; safe-area huge-number input no longer crashes and migration keeps settings; bundle/AAB without ICCOA dex now fails the build explicitly instead of silently shipping incomplete. CarLife standby state machine, HiCar wired continuation after wireless ends, ICCOA stale init-callback generation, Bluetooth dial receiver disable truly effective, HiCar in-page band button truly reconnects. lwIP pending reordering/close truncation fixed, ephemeral port range probed from the device, UDP rotation no longer evicts live flows; web-display write-timeout slot reclamation and IP refresh; log redaction covers JSON/no-separator forms and diagnostic reports keep structure; carId/bt_mac stability. Mic candidate rotation bounded, ducking covers short-prompt tails, HEVC configure failure tries the next candidate, attachSurface generation-gated. Build: verify no longer blocks unit tests, atomic re-signing, CI fixes, dead CI truly deleted.

# QPlay 0.12.1 (iCAR03 fork) — 2026-12-18

- **Adversarial-review severe+medium fixes**: arbitration races (HiCar Bluetooth auto-dial gated by protocol/mode, CarPlay start/stop generation tokens, ICCOA async callbacks gated, no wired/wireless double-run while connecting, single boot entry, CarLife standby re-arm, pending-dial cleanup); cluster fallback state resets per session and mirror surface rebinds; safe-area input validation and unified storage key; audio-focus release, ducking by playback progress, mic rotation stop-old-first, HEVC probe/decoder consistency; web-display address copyable in settings with connection caps; lwIP loopback port allowlist and UDP proxy cap; pairing code/token no longer logged in plaintext. Build: release without signing keys fails explicitly, missing ICCOA dex fails the build and injection only touches current outputs, re-sign passwords via env, CI runs unit tests with explicit NDK, Robolectric tests run offline with prefetched android-all.

# QPlay 0.12.0 (iCAR03 fork) — 2026-12-18

- **Wired CarLink/HiCar audit fixes**: gear/mode selection can no longer be bypassed — wireless CarLink no longer grabs AOA, HiCar wired detection checks all four conditions (USB drives don't trigger the page, wireless projection isn't hijacked), USB permission no longer double-prompts and already-plugged devices are rescanned, protocol switching is fully mutually exclusive, wireless yields to wired, switching back to CarLink restarts the link automatically, resolution changes restart the link, and wired CarLink is no longer blocked by Bluetooth permission. CarLink frame rate/HEVC now truly take effect on the next connection (no restart; HEVC falls back to H.264 without hardware decode). Car Bluetooth address is fetched through multiple channels with fake addresses filtered (stale fake identities are refreshed; first connection may need re-pairing). Instrument-cluster mirroring is wired up (PixelCopy sampling for CarLink/HiCar; native CarPlay stream takes priority). HiCar settings gained their missing entry points (clarity/frame rate/UI size/fullscreen/audio delay/assistant ducking levels/advertised band/manual Bluetooth address), microphone prefers the built-in mic. The three boot-autostart switches are merged into one "boot into last protocol" toggle. Dead legacy AA rows and fake vehicle-info settings were truly deleted; the right-hand-drive toggle is now really wired to CarPlay.
- Settings entry: Home → Settings → CarPlay/CarLink/HiCar settings.

# QPlay 0.11.0 (iCAR03 fork) — 2026-12-18

- **Hongqi H5 wired adaptation**: the wired CarPlay entry was previously not connected at all (runtime hard-coded wireless). The Home CarPlay wireless/USB selector and Settings → CarPlay settings → Connection method now truly control wired/wireless (independent preference, no cross-talk with CarLink; switching mid-session reconnects automatically). Wired identification drops wireless components and uses USB interface 3; plugging in an iPhone (Apple VID) opens the CarPlay projection page automatically without stealing the permission prompt. Default vehicle identity is now "Hongqi H5 / FAW Hongqi" (switchable back to QPlay in settings; iPhone may need "Forget This Car" and re-pairing after an identity change). Cluster secondary-display selection recognises H5 display names and prefers 1920×720, overlay first with fallback. Screen physical width/UI scale/projection frame rate settings are wired (defaults 200mm/1.0×/60). Audio: music buffer default 300→100ms adjustable, new standard navigation-ducking level (music at 65%, new default), vehicle audio-bus mapping toggle, microphone prefers built-in mic. CarPlay Bluetooth address uses HiCar's multi-channel auto-fetch instead of a fake address. New "boot straight into CarPlay" (off by default; needs overlay permission).
- Settings entry: Home → Settings → CarPlay settings (connection method/vehicle identity/boot-straight-in at the top).

# QPlay 0.10.1 (iCAR03 fork) — 2026-12-18

- **Fix: CarPlay settings entry unreachable (0.10.0 regression)**. The HEVC/safe-area/cluster/audio-focus/microphone/vehicle-signal/web-display settings added in 0.10.0 lived on the mode-settings page, but the settings root had no entry card. Settings root now has a "Mode settings" section: **Home → Settings → CarPlay settings** (all of the above) and CarLink settings; the diagnostics export page got its entry too (Settings → Diagnostics). Mode-settings toolbar back now returns to the previous level instead of exiting entirely.

# QPlay 0.10.0 (iCAR03 fork) — 2026-12-18

- **Hongqi H5 package portable items fully wired (except the log-upload server)**: HEVC negotiation (probes hardware/software decode, on by default, auto-fallback to H.264); native instrument-cluster stream (off by default, advertised only with a secondary display, falls back to mirroring after 6s without stream); audio focus + navigation ducking (two levels, safety timeout); microphone (needs record permission) with silent self-check rotating input sources, gain and level test; AAC-ELD microphone encoding negotiation (probes encoder, falls back to Opus/LPCM); safe-area editor (saved per resolution); vehicle signals (off by default, CarProperty speed/gear/outside temperature, GPS speed fill); diagnostics (ncm_dump pcapng capture, log rotation + drop counter, 10-minute read-only diagnostic session); steering-wheel keys forwarded to CarPlay; Baseline Profile; LAN web display (off by default, token auth). HVAC has no generic data source and was not faked.

# QPlay 0.9.0 (iCAR03 fork) — 2026-12-18

- **Wired CarPlay dual-mode auto policy (modelled on the Hongqi H5 package)**: wired network method gained an "Auto" gear as the new default (existing user-space/TUN choices are kept). Auto prefers TUN when VPN authorisation is already granted or the hidden prepareVpn privileged path succeeds; without authorisation it **does not pop the VPN consent dialog** and silently falls back to lwIP user-space. Note TUN occupies Android's single VPN slot and may displace proxy apps — pick "user-space stack (no VPN)" manually if that matters. Manual TUN still raises the normal VPN consent dialog. Connection status and logs show the actual mode (TUN/lwIP) and fallback reason.
- **USB self-grant + hidden prepareVpn (privileged paths, need system signature/priv-app)**: before requesting USB permission, reflection calls `UsbManager.grantPermission` at all four call sites (iPhone, CH341, CarLink plug monitor, CarLife AOA); Auto/TUN reflect hidden `prepareVpn` + `setVpnPackageAuthorization` before building TUN. **On normal installs MANAGE_USB/CONTROL_VPN are unavailable and both silently degrade** to the original flow; they only take effect when QPlay is preinstalled as a priv-app with allowlisting.

# QPlay 0.8.2 – 0.8.9 (iCAR03 fork) — 2026-12-17/18

- **0.8.2**: wired CarPlay truly VPN-free by default via an lwIP 2.2.1 user-space IPv6 stack (no consent dialog, no TUN, doesn't displace proxy apps); TUN kept as a settings option; native load failure on pre-Android-7 units prompts switching back to TUN.
- **0.8.3–0.8.8**: "E · scenic ambience" UI redesign (full-screen sunset-coast backdrop, frosted-glass controls), home hierarchy slimming, landscape two-pane layout with vertical fill for tall/short landscape.
- **0.8.9**: HiCar head-unit Bluetooth address auto-acquisition channels completed (system settings → known properties → vendor property table → BluetoothAdapter with fake-address filtering), with the source shown on the home screen.

# QPlay 0.3.0 – 0.8.1 (iCAR03 fork)

English entries were not kept for these releases; the full history is in the Chinese changelog (CHANGELOG-zh.md, also shipped in the APK). Highlights: HiCar became the third connection mode (0.5.6–0.5.8, wireless validated on device), CarPlay wireless/wired implementation and old-Android compatibility work, ICCOA SDK dex injection hardening for old head units, and USB plug-in auto-launch aligned with CarLink 2.0 (0.7.16–0.8.1).

# MiAuto 0.2.9.5 (iCAR03 fork) — 2026-11-29

- **投屏页绿色状态栏修复:** iCAR 03 的 `StatusBarWindowView` 是 `DISPLAY_OVERLAY`, `FLAG_FULLSCREEN` 压不住底色。投屏页原来继承 `AppTheme`, 系统重绘状态栏时按 `colorPrimary=brand_teal (#009688)` 画出 72px 绿条盖在投屏顶部, 久了 `StatusContentWindowView` 还会整屏铺开。现在投屏页用独立的 `ProjectionTheme` (透明 status/navigation bar), 代码里也显式设透明; 离开页面恢复 `da_background`, 桌面不留残留。

# MiAuto 0.2.9.4 (iCAR03 fork) — 2026-11-28

- **Home-screen actions reorganised (user request):** Settings, Check for updates and Car home now sit together in one equal-width row below the IP / phone-setup cards — no button stranded in the top-right or right half. Disconnect moved to its own row below (still shown only while connected).
- **"Check for updates" is now a first-class home-screen button**, wired to the shared UpdatePromptController (session gate / progress dialog / download + verify + install).
- **README rewritten (EN + zh-CN)** around the current iCAR 03 build: Wi-Fi Direct requirement, on-screen IP:5555, paired hotspot-tool entries, phone setup guides, in-app updater, and an explicit "uninstall the old version first" upgrade note.

# MiAuto 0.2.9.3 (iCAR03 fork) — 2026-11-28

- **Bundled hotspot-off tool updated to v1.0** (`com.icar03.hotspot`), which adds the same
  "Open system hotspot settings" button as MiAuto's home screen. The two entries are now a
  matched pair; the tool's offline build script was ported to the current toolchain (D8 + aapt2).
- **Home layout follows a consistent app spec:** the status area no longer uses `0dp + weight`
  inside the ScrollView (which broke measurement once content grew); the IP and phone-setup
  cards now span the full width as an equal-width pair instead of being crammed into the left
  column; control heights are a uniform 48dp, button rows align, and spacing follows an 8dp grid.
# MiAuto 0.2.9.2 (iCAR03 fork) — 2026-11-28

- **Home screen now shows the head unit's own WiFi (station) IP with adb port 5555** —
  no extra tool needed to find `adb connect <ip>:5555`. Shown in both orientations.
- **Hotspot notice is advisory only, never a blocker.** Car-hotspot mode treats an on
  hotspot as the expected state (no more "turn it off" deadlock); WiFi Direct only
  suggests turning it off as a tip. An "Open system hotspot settings" button was added
  next to the hotspot-off tool as a manual fallback for ROMs the bundled tool cannot handle.
- **Home screen gains phone setup guidance:** OPPO / generic wireless and Xiaomi CarWith
  paths (Bluetooth → pair → hotspot off → connect), plus a note that any Android phone
  can connect in principle.
- **Settings → Connection setup now warns iCAR03 users** to pick Wi-Fi Direct: wireless
  connection to the car hotspot is unavailable on this unit pending a later update.
- **Removed the Diagnostics entry** from Settings (feature unused on iCAR03).
# MiAuto 0.2.9.1 (iCAR03 fork) — 2026-11-26

- **Fix: the projection page hung on "Connecting to your phone…" after unplugging the
  USB cable** (regression in 0.2.9). The new "Waiting for USB cable" (AwaitingUsb) phase
  was not wired into the projection page's session-ended collector, which only exits on
  Disconnected / Idle. AwaitingUsb now exits the page like the other two: unplug returns
  to the standby screen, the next plug-in reopens the projection automatically.
# MiAuto 0.2.9 (iCAR03 fork) — 2026-11-26

- **Fix: the wired tab silently fell back to wireless advertising after a restart.**
  0.2.8's strict channel mutex only held for the moment the tab was tapped: after an
  app/car restart the SDK init path advertised unconditionally again, so Xiaomi CarWith
  (which prefers an existing wireless session) kept using wireless even with the cable
  plugged in. Every advertising exit now shares one `usbLinkPreferred` gate — first
  advertise after init, `reAdvertise()`, the 30 s pairing watchdog, the 5 s fallback
  broadcast/rescue and delayed re-advertises. In wired mode `enableUsbDeviceDetection(true)`
  stays on, so the cable is the only way in; unplugging stops the session.
- **New "Waiting for USB cable" state** for the wired tab (start, channel switch and after
  unplug), replacing the misleading "waiting for your phone" / "disconnected + Connect".
- **Default cast resolution is back to 2K** (1080p still selectable; change needs a
  reconnect) and the home card gains a **30/60 fps** cast shortcut.
# MiAuto 0.2.7 (iCAR03 fork) — 2026-11-17

- **New: USB wired projection (fallback channel, plug & play).** Enables the ICCOA
  SDK's built-in AOA wired link (`enableUsbDeviceDetection`, never turned on before):
  plugging the phone into the car's data port connects automatically — no pairing code,
  no 2.4/5 GHz radio time, and no 2–3.5 Mbps phone-side encoder cap, so 1080p60 runs
  smooth (verified on the car). USB detection stays always-on and parallel to the
  wireless broadcast — wireless (Wi-Fi Direct / hotspot) remains the primary channel,
  wired the backup. The home card gains a **Wireless / USB cable** tab that remembers
  the choice and only swaps the guidance text; switching tabs never toggles a link.
- **Fix: mirror page hung on "Connecting to your phone" after unplugging the cable.**
  A USB session drop used to take the wireless "abnormal disconnect → re-advertise"
  path, pinning the phase at Advertising so the projection page never saw the
  disconnect and the screen froze. A USB-channel disconnect now ends the session:
  advertising stops, the projection page falls back to the standby screen, and USB
  detection is re-armed so plugging the cable back reconnects on its own.
- **Fix: car launcher status bar vanished while projecting** (introduced in 0.2.3).
  The CAN key bridge kept `setting_global_fullscreen_tencentiot = 1` for the whole
  session — that bit is WeCar's "Tencent IoT fullscreen" switch, which hides the
  system status bar globally. It is now set only while the projection page is visible
  and restored on leave; cold start also clears any leftover bit from a killed process.
- **New: one-tap hotspot name & password read from the car.** Reflection first; when
  the ROM's signature permission blocks it, the accessibility helper reads the system
  hotspot page and fills the fields automatically.
- **Dead settings removed:** BYD channel diagnostics and "audio queue capacity" (no
  consumer in ICCOA-only builds). The projection surface now advertises a fixed frame
  rate hint matching the cast fps setting.
- **Two APK flavors from CI:** fullscreen (default, `resizeableActivity=false`) and
  floating (`-Pfloating=true`, ROM docked window, keeps the bottom bar).
# MiAuto 0.2.2 (iCAR03 fork) — 2026-11-16

- **UI refresh (head-unit feel).** Settings list goes card-based: every row is now a
  rounded card (20dp, hairline stroke, unified padding rhythm), category headers tighter
  (accent color, 0.12 letter spacing), list margins aligned with cards; the accent moves
  to a modern saturated blue (light #1D5FD6→#2563EB, night #A6C8FF→#8FB3FF), background
  cleaner (#EEF2F9→#F3F5F9), borders one step softer; home card and dialogs share 24dp
  corners; home right column drops the redundant big icon and demotes hint text
  (15sp→14sp). All colors still flow through the da_* theming tokens, day/night updated
  in lockstep.
- 0.2.1 steering-wheel forwarding / 60fps / HEVC / 5GHz unchanged, pending in-car check.
# MiAuto 0.2.1 (iCAR03 fork) — 2026-11-16

- **Added: iCAR03 steering wheel media keys forwarding.** The WeCar ROM dispatches steering
  wheel media keys to the most recently active system MediaSession — and MiAuto, after its
  ICCOA-only cleanup, holds none, so during casting the keys reached nobody (no track skips,
  no lyric changes). New `SteeringWheelKeyForwarder` owns a foreground MediaSession declaring
  `STATE_PLAYING` while the ICCOA session is up, and forwards each press through the existing
  `CommManager.sendKey` pipeline (remapping, Bluetooth-side routing and de-duplication all
  still apply); released on disconnect so keys return to the system. Long-press repeats are
  swallowed. Settings → General → "Steering wheel keys" toggle, default on, effective on save.
  The projection screen now logs every raw key press (`adb logcat -s MiAuto`) to help map
  non-standard head-unit codes.
- **Added: cast frame rate setting (default 60).** cast_fps was adb-only; now visible and
  editable in Settings → Video → "Cast frame rate" (15/30/60). Drop to 30 on low-end units
  suffering audio starvation or bandwidth congestion.
- **Added: H.265/HEVC cast video (default on) + 5GHz channel allowlist.** UCarConfig now
  declares `setSupportHevc(cast_hevc)` and `setAllowed5gChannels(36..48, 149..165)` (matching
  Carlink defaults): HEVC lowers bitrate at equal quality; the 5GHz allowlist keeps P2P from
  being locked to 2.4GHz. Both take effect after an app restart.
- **Repo move:** in-app update source, release-page links and the About screen source link
  now point at the iCAR03 fork `gitee.com/deku772/MiAuto` (forked from guo-zhc/MiAuto;
  upstream credits kept on the About screen).
- **Inherited from this fork:** WeCar ROM fullscreen (`resizeableActivity=false`); UCAR SDK
  audio buffering fix (constant 1.0x speed, 500ms waterline, full-buffer underrun recovery).
# MiAuto 0.2.0 — 2026-11-06

- **Fixed: the hotspot gate locked itself up — connections kept failing until the app was killed and reopened.**
  In 0.1.15 the gate was evaluated once, inside `onInitSuccess()`. If the hotspot was off at that
  instant, `doAdvertise()` returned early and that process never reached `startAdvertise()` again;
  `advertisingArmed` stayed false, so the 30-second watchdog also returned immediately. Turning the
  hotspot on afterwards only refreshed the UI (deliberately, never auto-starting the link), so the
  SDK emitted no advertisement at all. Reproduced on a real device on 2026-11-06 at 18:43: the phone
  connected over BLE and dropped roughly every 5.6 s with a "connection failed" prompt; killing and
  reopening the app connected on the first attempt.
- **Fixed: the 5-second fallback rescue mistook "waiting for the user to tap Connect" for an SDK failure.**
  New pure policy `com.miauto.app.FallbackRescuePolicy` (5 unit tests): when the SDK is ready but the
  gate deliberately blocked advertising it returns `SKIP_GATE_BLOCKED` and does not emit the legacy BLE
  advertisement that has no GATT services behind it. SDK init failure or an exception still returns
  `RESCUE`, preserving the safety net that lets a phone discover the car at all.
- **Fixed: the fallback advertiser faked an "advertising" UI.** It used to reuse `canAdvertise()`'s
  side effects, rewriting `WaitingForHotspot` / `HotspotReady` into `Advertising`; the home screen
  then hid the Connect button, dismissed the guidance dialog and toasted "starting the link".
  It now goes through `canAdvertiseForFallback()`: hotspot check only, no phase change, no dialog;
  when blocked it merely returns the UI to the waiting state.
- **Fixed: Connect button missing once the hotspot was ready.** `IcocaBridge.refreshHotspotReadiness()`
  now uses `isAdvertisingArmed` (whether the SDK ever started the link) as the source of truth: while
  no link has started and there is no stopped/live session, the UI is pulled back to "Car hotspot
  ready" with the Connect button visible. It still **never starts the link automatically** and never
  touches the user's hotspot switch.
- **Wording.** The "Waiting for the car hotspot" hint no longer promises an automatic resume; it now
  says "come back and tap Connect", synchronised across all six locales (zh-CN / zh-TW / en / es / ru / ar).
- **Unchanged behaviour.** The hotspot switch still belongs to the user; MiAuto neither starts the link
  on a hotspot event nor switches the hotspot on or off.
- **Validation.** All 701 unit tests pass (including 5 new ones); the release APK has the ICCOA SDK dex
  injected and is re-signed with the release key.
- **Known limitations (carried over from 0.1.15).** After tapping Connect the SDK may still call
  `stopTethering` and fail to recreate the hotspot (10003); MIUI's own "turn hotspot off automatically"
  is unrelated; car-hotspot mode still requires one manual tap on Connect.

# MiAuto 0.1.15 — 2026-10-30

- **New: car-hotspot gate.** In Car hotspot mode, **every** BLE advertising attempt first checks that
  the device hotspot is on. When it is off the car advertises nothing, the standby screen holds at
  "Waiting for the car hotspot" and a dialog sends the user to the system hotspot settings — instead
  of letting the phone discover the car and then fail silently during Wi-Fi admission (10003/10008).
  Wi-Fi Direct mode probes nothing. The rule is a pure policy, `com.miauto.app.AdvertiseGate`, with
  unit tests; the check sits where the SDK actually emits (inside `doAdvertise()` and the fallback
  advertiser), so first start, manual connect, refresh pairing and the 30-second re-advertise are all
  covered.
- **New: the hotspot switch belongs to the user again.** MiAuto no longer starts the link on a hotspot
  event: once the hotspot is up the screen shows "Car hotspot ready" and advertising waits for a
  manual tap on Connect. No code path switches the hotspot on or off, and the never-implemented
  "Turn hotspot on automatically" toggle is gone from both settings screens (all six languages).
- **Fixed: ~30 s delay before the "hotspot is off" prompt.** `connect()` used to write "advertising"
  back *after* `resumeLink()`, overwriting the waiting state the gate had just set and producing a
  false "gate passed" transition that dismissed the queued dialog; the phase is now set first and the
  gate has the last word, so the prompt shows within ~200 ms.
- **Fixed: hotspot credential injection ran too late.** After the hotspot comes up the fields are now
  injected immediately (plus one retry at 200 ms) instead of after an 800 ms debounce, so the SDK no
  longer decides "the current soft AP can't be used" and runs `stopTethering` on the user's hotspot.
- **Fixed: the watchdog re-advertised without permission.** A new "advertising is armed" flag gates
  the 30-second idle re-advertise on having actually advertised, and a gate-blocked attempt no
  longer schedules the timer at all.
- **Known limitation.** After the user taps Connect, if the SDK still judges the hotspot unusable it
  turns it off and tries to recreate it (a third-party app cannot, so the attempt ends in 10003).
  That is SDK-internal; this release lowers the odds by injecting earlier but cannot remove it.

# MiAuto 0.1.14 — 2026-10-25

- **New: portrait screen orientation.** Settings → Basic → "Screen orientation" now offers three options (System default / Landscape / Portrait). The setting only affects the **canvas order reported to the ICCOA SDK** — portrait reports short-side-first, landscape keeps long-side-first, System default passes the current window through — and never rotates the app's own UI. The rule lives in a pure policy, `com.miauto.app.ScreenSizePolicy`, shared by every reporting path and covered by unit tests.
- **Orientation changes are session-level.** The canvas (UCarConfig's screen/video dimensions) is baked in when the SDK initialises and cannot change at runtime, so changing the setting while projecting prompts "reconnect to apply" (disconnect now, or keep the current session and apply on the next disconnect); with no live session the next connection simply negotiates the new canvas.
- **Fixed: "System default" ignored a screen rotation between sessions.** Reconnecting from the standby screen took the `reAdvertise()` shortcut, which replays the old config — so after rotating the tablet and reconnecting, the phone still encoded the old canvas. Manual connect now re-measures the screen first, and when the measured canvas differs from the one baked into the SDK (or a pending orientation re-init is owed) the SDK is torn down and re-initialised so this connection negotiates the real direction. `start()`'s re-advertise branch applies the same check. The decision itself is a pure function (`ScreenSizePolicy.needsRenegotiation`) with unit tests; an unchanged canvas still resumes instantly.
- **Fixed: false rejections in the in-app updater's signature pre-check.** On QCX Android 10 `getPackageArchiveInfo` does not backfill `signingInfo`, so a downloaded APK read as zero certificates and a normal update was blocked as a key mismatch. The archive path now falls back to `GET_SIGNATURES`; the comparison itself is a pure function with unit tests.
- **Known limitations.** (1) Changing the orientation mid-session takes effect on the next connection, not instantly — the settings page offers to disconnect right away. (2) Whether the phone's CarWith accepts a portrait-encoded canvas has not been verified on a real car; if it only renders a landscape canvas, the picture will be cropped or scaled on a portrait panel.

# MiAuto 0.1.13 — 2026-10-25

- **Fixed: NPE spam from the SDK's car-icon decode.** The SDK's `BitmapUtil` blindly compressed the result of `BitmapFactory.decodeResource`; since this build injects only the SDK dex and never merges its resources, the icon resource id never resolves, the decode returns null, and every key negotiation logged a `Bitmap.compress` NullPointerException inside `receivedClientHello`. An app-side class with the same fully-qualified name (`com.ucar.vehiclesdk.util.BitmapUtil`) now shadows the broken original — the app dex precedes the injected `classesN.dex` in the class-loader order — falls back to a bundled default icon (`assets/ic_ucar_default.png`), and degrades cleanly when both paths fail. A ProGuard keep rule stops R8 from stripping the class, since only the injected SDK calls it at runtime.
- **New: hotspot conflict guidance on the Wi-Fi Direct card.** When the connection page detects the car hotspot is ON (the `CarHotspotStatus` three-level probe), it now explains that the hotspot occupies the wireless radio and can break Wi-Fi Direct pairing (error 10003/10008), and offers a shortcut into the system tethering settings — a third-party app cannot turn a system hotspot off by itself. An UNKNOWN probe state is treated as off and blocks nothing.
- **Hotspot-mode explanation; upgrade guidance lives in the release notes.** The "Car hotspot" option text now states plainly that the mode still links to the phone over Wi-Fi Direct (P2P): the phone cannot reach the internet through the hotspot and will not show a connected-Wi-Fi notice; data rides a local network for a more stable link, at the cost of turning the hotspot on manually. Both wireless-mode instruction texts end with a save-and-restart reminder. The upgrade steps themselves — clear the app's existing data after installing, delete the old pairing record on the phone and pair again, and restart after switching modes — are documented in the release notes (`docs/releases/v0.1.13.md`) rather than shown in-app; a top-of-page "update notice" was prototyped for this release and removed before shipping.

# MiAuto 0.1.12 — 2026-10-25

- **AP and P2P are now hard-exclusive.** Selecting "Car hotspot" in the connection settings turns on `supportSoftAP` and turns off `supportP2P`; anything else does the reverse. The two flags are exact opposites by construction, so they can never both be on. A leftover `both` preference is folded at startup into `ap` (when usable hotspot credentials exist) or `p2p`, with a log line saying so.
- **"Car hotspot" mode: known limitation and workaround.** If the phone is already associated with the head unit's hotspot when the connection is triggered, CarWith's state machine skips the join step — it considers the path up and never opens the TCP socket the head unit is waiting on, so the session dies after 20 s with `key negotiation not finished` (`10008`). **Workaround (verified on device): turn off auto-reconnect / auto-join for the head unit's hotspot in the phone's Wi‑Fi settings.** With the phone not already attached, the AP link comes up normally. The root cause sits in CarWith's join gate on the phone and cannot be fixed from the app side: a third‑party app cannot tear down or rebuild the system hotspot (`getSoftApConfiguration` throws `SecurityException` from API 28, `getHardwareAddress()` returns the placeholder `02:00:00:00:00:00` on Android 11+, and `/proc/net/arp` / `ip link` / `dumpsys wifi` expose no AP BSSID). Forcing a rebuild instead of reusing only makes it worse — `stopTethering` genuinely kills the hotspot and the rebuild then fails with `softAp is created failed` (`10003`); that experiment was run and reverted.
- **Stale-client accept-watchdog compensation for AP mode (experimental).** When the phone joined the head unit's hotspot *before* the session started (the normal auto-reconnect-on-ignition case), the SDK's 20 s accept watchdog never disarms because nobody listens to the client list, and it kills the session with `10008`. Once negotiation starts, the app now (a) registers a `SoftApCallback` via reflection to get the authoritative client list — the SDK never registers one on the hotspot-reuse branch — and (b) polls a fallback probe that combines the neighbor tables with real ICMP pings via `/system/bin/ping` (`InetAddress.isReachable` is useless in a regular app: without `CAP_NET_RAW` it degrades to TCP/7 and always fails). When either channel confirms a live client, the app mirrors the SDK's client-connected branch: disarm the watchdog and emit the "client connected" notification so the session comes up. If nothing is detected, the app does not intervene and behavior is unchanged.
- **`wlan0` added to the tether-interface candidate list** (`ApServiceInjector`). Single-radio head units with hotspot/STA exclusivity can hang the AP off `wlan0` once Wi‑Fi is off; the injector only runs when `transport=ap`, i.e. with STA already down, so a scanned `wlan0` is necessarily the AP interface rather than the STA one.

# MiAuto 0.1.11.1 — 2026-10-23

- A **"5 GHz only" switch** (Settings → Basic → the "CarWith casting" section, off by default). On this path the P2P group belongs to Xiaomi's UCar SDK, which resets the operating channel to 0 (pick one automatically) and takes no band argument from the app. Turning the switch on does two things: before a group exists it asks the hidden `setWifiP2pChannels` for a 5 GHz operating channel, and once the group is up it reads `p2p0`'s actual frequency, stopping the session with a home-screen prompt when it landed on 2.4 GHz — stopping, not reconnecting, so there is no reject-and-retry loop.
- **The request half is best effort, and the measurement half is what actually works.** On the tablet this was tested against (Android 14) the request always comes back `refused (reason=0)`: AOSP does not allow changing the operating channel while a group exists, and UCar then wipes the restriction with its own `set channel to 0`. So a "request did not take effect" line is normal whenever a group is present, and the switch's guarantee is the post-hoc check.
- The restriction lives in the supplicant and outlives this process, so it is given back on all three exits — the switch being turned off, a 2.4 GHz session being stopped, and a full stop — rather than following the unit into whatever else it uses Wi-Fi Direct for.

# MiAuto 0.1.11 — 2026-10-23

- The app can now update itself in place. A "Check for updates" entry in the Info section of Settings reads the project's Gitee releases page, compares the newest published version with the installed one, and offers that release's APK; a red dot on the entry marks an available update. The entry is gated on the projection session: a silent install restarts the process, and restarting mid-link is the one thing this app must never do, so neither the entry nor the prompt is reachable while a session is live — and the gate is re-checked between download and install, not only at the tap, because a download takes half a minute and the driver may start projecting in between.
- Two sources, one contract. The releases HTML page is the default (no token, no rate limit) and the release API is the fallback when the page yields nothing usable; both reduce to the same list under narrow, audited rules — the exact expected attachment name `MiAuto-<version>.apk` wins, debug builds and source archives are excluded, and a page whose structure changed produces a diagnostic log with the byte count, the candidates found and why each was skipped, instead of a silent "no update".
- A download is verified before it is installable. The APK streams to disk while its SHA-256 is computed, is checked against the checksum published beside it, and only then is atomically renamed into place; a 64 MB ceiling and a free-space pre-check keep a hijacked or broken response from filling the partition. Before installing, the candidate's signing certificate is compared with the running app's — the checksum proves the file matches the repository, not that the key is right, and a wrong key is exactly the `INSTALL_FAILED_UPDATE_INCOMPATIBLE` case that used to surface only after a 15 MB download.
- Installation prefers the privileged path (root or Shizuku, `pm install -r`, output parsed for Success/Failure), retries from `/data/local/tmp` on ROMs that hide the app's external files dir from shell, and finally falls back to the system installer — with a toast explaining which path failed and why, instead of an unexplained jump to a system screen. Signature parsing and `pm install` run on a worker thread; only the root/Shizuku authorization prompt is posted back to the main thread, so a slow authorization cannot ANR the settings page.
- Automatic checking is opt-in (`adb shell settings put global miauto_update_check 1`, default off; the manual entry always works). When on it runs once per cold start after a 30 s delay, at most every 24 h, and backs off up to 7 days after repeated failures. `settings put global miauto_update_source api` switches the fallback source on demand.

# MiAuto 0.1.10.1 — 2026-10-22

- The BYD HUD gate's package allow-list is now injected by the build instead of living as a Kotlin literal inside `BydStandaloneHudOutput`. It used to test the upstream package names only, so after this fork changed its application ID the gate refused the fork's own release build and Channel A could never open. The list now lives in `app/build.gradle.kts`, is injected into `BuildConfig`, and a release build whose identity drifts from the list fails instead of silently disabling the channel. Debug variants are deliberately absent: they are never installed in a car, and the gate has to keep refusing them.
- Channels B and C are no longer written off because a component probe did not answer. They close only when the factory receiver package is genuinely missing; a probe that finds nothing is logged as information rather than as a failure, so the diagnostics stopped calling a working setup broken.
- The BYD diagnostics now print the device and the decision itself, and the instrument-cluster line is split in two so "no secondary screen" can be told apart from "has one but does not share it".
- The CarServer property service moved to the debug variant; release builds no longer ship it.

# MiAuto 0.1.10 — 2026-10-22

- The three day/night decision chains (app theme, CarWith projection forwarding, Android Auto monochrome filter) are now one pure policy. They used to be three separate `when` blocks, and two of them quietly returned `false` (= day) whenever a reading was missing — so on a head unit with no light sensor "light sensor" silently meant "always day", and without `car_mode` "headlight ILL+" did the same. What users saw was simply "the setting does nothing". "This time, could it be evaluated at all?" is now an explicit flag: when it cannot be evaluated, no value is produced and the theme falls back to dark by rule — one rule is predictable.
- Fixed "sunrise/sunset is selected but never switches (stuck dark)". The cause was not the astronomy, it was the coordinate rule: the old rule demanded a fix no older than 10 minutes, and the CarWith build has no location source at all (GPS sampling only ever started when Android Auto connected), so there were never coordinates and never a switch. Even with GPS added, a car parked overnight would have been judged coordinate-less the next morning. Now any past fix (of any age, same rule as "by area") or an explicitly set fixed point is enough, and location sampling starts and stops with the link. The built-in default coordinate (Chengdu) no longer counts as usable — accepting it would trade "never switches" for "switches at the wrong time": by longitude, Beijing is off by roughly 49 minutes.
- The head unit's day/night state is now reported to the phone: during a session `notifySwitchDayOrNight` forwards it and the phone follows (on by default, disable with `settings put global miauto_daynight_forward 0`). A read-only diagnostic sampler (every 5 s, logging changes to day/night-related keys across the three `Settings` tables) helps identify which signal this particular car actually uses; forcing a value still requires an explicit adb command.
- Added a light skin: every UI colour is now a paired theme token (`da_*`, one set in `values/`, one in `values-night/`), and dark mode is pixel-identical to before. `da_*` previously existed only in its dark values, which is why the home screen stayed dark in light mode; the status and navigation bars now follow the theme too (they were hardcoded black with white icons, which reads as a black strip on a light screen).
- Day/night evaluation no longer takes three separate coordinate reads every 5 seconds, nor walks all three `Settings` tables every 5 seconds on a head unit that is simultaneously decoding 30 fps. The diagnostic full-table rescan runs every 30 s; forwarding only reads a few keys.

# MiAuto 0.1.9 — 2026-10-21

- Reconnecting after an abnormal drop is now cleaner and faster. The car no longer starts re-advertising the instant it sees `CAST_DISCONNECTED`; it waits for the paired `DISCONNECTED` that carries the real reason, so a phone-side or user-initiated disconnect no longer triggers a spurious re-advertise that collides with a still-tearing-down Wi-Fi Direct group (the source of the `10003` / `10008` retry storms and the ~80 s recovery in the on-car log). A 3-second safety net reconnects on its own if that follow-up callback never arrives, so a link is never left hanging.
- Wireless bring-up failures (`10003` / `10006` / `10008`) now back off exponentially (1.2 → 2.4 → 4.8 → 8 s, capped) instead of re-advertising at a fixed interval, giving the radio time to rebuild the group. Other failures keep the familiar fixed pace, and a successful link resets the backoff.
- Fixed the music audio dropouts, at their actual source. The head unit asks the SDK for per-stream audio attributes and was answering "no opinion", which makes every stream fall back to one shared set of defaults — and the SDK keys its audio-focus bookkeeping on those attributes, so phone notifications and music were tracked as a single focus holder. When a notification finished, it released "the" focus and music was left dropping every frame, silent until a watchdog intervened (measured: five such gaps in one on-car log, 42 s total, the longest 12.5 s). Each source now declares its own focus identity, so no chime can silence the music behind it. Non-music sources ask for a duckable transient rather than a plain one, because the SDK genuinely pauses the music track on a plain transient loss, and resuming a deep-buffer track is itself audible. Navigation and assistant streams additionally declare the matching *playback* usage so the head unit's own routing table can send them down its reserved path; that table is unreadable from an app on API 29, so the value is overridable with one adb command and the identity actually applied is logged on every player creation. A correction to the note left in 0.1.9, which claimed this route was a dead end: it was the *choice of value* that failed (a notification asking for permanent focus evicts music permanently), not the route.
- Fixed choppy navigation voice and notification tones. The SDK pins every non-music stream's pre-buffer to the bottom of its allowed range (100 ms) and the phone never sends a larger value for them, so a single sentence refills repeatedly — measured 52 refill waits and 12 discarded leading frames across 11 guidance sentences, while music, which the phone does drive up to 300 ms, never refilled at all. Guidance and notification buffering are now raised to 250 ms (this tier only accepts 100-300 ms and silently drops anything outside it, which is why the range is asserted); music and call audio are untouched. Not covered: ringtones, system sounds and the assistant run the same path but had no on-car samples this round.
- The audio watchdog now distinguishes how focus went away. `AUDIOFOCUS_ABANDONED` means the app released it itself — there is no other holder to wait out — so it re-arms after ~1 s instead of the 4 s grace kept for genuine loss and refusals, where grabbing too early would just evict the car's own radio or navigation. Self-released focus was 67% of the measured silence.
- An audio-topology snapshot is logged whenever a session starts: output devices and their types, whether any independent audio bus exists, which volume groups are actually present, and the speakerphone state. The usage-to-amplifier-path table lives entirely below the app and its channel count is not queryable on API 29, while the diagnostic report only carries app-level logs — without this, adapting the navigation path on a head unit is guesswork.
- Known residual: call audio still shares music's focus key. Untouched deliberately — changing it engages the SDK's call mode and MediaSession, which needs a real in-car call to validate. Also worth knowing: splitting the identities takes MiAuto from one entry in the audio-focus stack to as many as five, and a chime now genuinely requests transient focus. If a head unit reports "the radio stutters when notifications play", this is where to look, and the fix is to let that one stream fall back to the shared state — not to revert the split.
- Fixed the projection screen jumping back to MiAuto's home page by itself, and MiAuto walking in front of unrelated head-unit screens. The Bluetooth auto-start receiver re-raised the home screen on *every* ACL reconnect of the already-paired phone — the link flaps, and one on-car report contains 25 of them, eight inside a single minute, with the mirror going to `onPause` 17–60 ms after seven. Home screen and mirror live in separate tasks, so raising one simply covered the other. Auto-start still wakes the service on every event as before, but only raises a screen when no projection is on screen and no other auto-start has done so within the past minute. Its existing "already connected" guard was the reason this never fired: it checks the Android Auto connection, which an ICCOA-only build never reports. The Wi-Fi auto-start path shares the same gate and the same cooldown: it reaches the same screen through a full-screen-intent notification (the one route past Android 10's background-launch block), and it is re-run by the very service the Bluetooth event wakes, so two separate windows would have let them fire back to back. The home screen also records now who brought it forward, since a relaunch used to leave no trace in a report at all.
- Following the phone to its launcher (`PHONE_GO_HOME`) is now filtered instead of obeyed unconditionally. The phone re-announces that state about a second after every surface re-bind, so the car and the driver fought over the screen — mirror, launcher, tap, mirror. A report within 5 seconds of a re-bind is treated as that echo, and further ones are ignored for 10 seconds after the car has acted on one; the phone's `BACK_TO_FOREGROUND` counterpart, previously discarded outright, now ends the followed-home state so the next genuine press works immediately. Known cost, accepted deliberately: a Home press within 5 seconds of the picture coming up can be swallowed.

# MiAuto 0.1.8.1 — 2026-10-18

- Fixed a frozen picture after switching back and forth between the projection screen and the rest of the app in quick succession: the deferred re-bind posted on return kept running after the page was left, re-attaching the cast to a surface that was about to be destroyed, and the pause that followed then failed and made the SDK rebuild the decoder (which waits for the phone's next keyframe). The re-bind now runs only while the page is really in the foreground and is cancelled on leave; as a safety net, one re-bind is forced if no picture arrives for about 8 seconds.
- After coming back to the projection screen, the last frame is kept until the phone really delivers a new one. The placeholder is now removed when the projected surface actually shows a picture, not when a timer expires, so there is no maximum hold time left to run out. Until now, a phone that was asleep or sitting on its launcher stopped encoding, the placeholder was dropped on schedule, and the blank surface below it showed through.
- The "restoring the picture" notice is dismissed together with the placeholder at that moment.
- A link dropped by the network now removes the placeholder at once, so the previous session's picture is not left on the screen.
- The last-frame placeholder is cached at the projected picture's native resolution instead of being downscaled, so the first frame on the way back is no longer soft: a 2880x1800 picture used to be stored as 1920x1200 and then stretched 1.5x to fill the screen. If memory is tight the capture falls back to half size, and only gives up on the placeholder if even that fails.
- Resolution and screen density are now read from the system at run time; no screen width or height is hardcoded any more. The negotiated size used to default to 1920x720 and the reported DPI was a fixed 320 with the physical/logical roles inverted, so on a head unit with a different panel the phone encoded for the wrong canvas (stretched picture, offset touches). When the values cannot be read the link retries instead of falling back to a "typical" number, and nothing is cached — every call asks the system again.

# MiAuto 0.1.8 — 2026-10-17

- Coming back to the projection screen no longer shows a black gap: the last frame is kept while the surface is re-attached, and the live picture fades in over it. What is left of the gap depends on when the phone next encodes a frame and cannot be removed from the car side.
- Steering-wheel media keys reach the phone again (previous / next track, play-pause), and a single press no longer sends two opposite actions.
- Disconnecting stays disconnected: the car stops advertising, so the phone cannot slip back in on its own. Links dropped by the network still reconnect automatically.
- Fixed "connected, the phone is playing, but the car is silent": audio focus is taken as soon as the session starts and is tracked per audio type.
- Low-end head units: a fallback legacy BLE advertiser, Wi-Fi Direct / local hotspot and USB pairing, and diagnostic report export that works down to Android 9.
- During projection the car holds a Wi-Fi low-latency lock and a partial CPU wake lock; the frame rate defaults to 30 fps on low-end head units.

Other head units and sustained performance are not guaranteed.

# MiAuto 0.1.1 — 2026-10-13

- Wording only; behaviour is identical to 0.1.0. ICCOA CarLink is a standard jointly initiated by Xiaomi, OPPO and vivo, so the home screen, the About and Support screens, the legal notice and the documentation now name Xiaomi CarWith, OPPO Car+ and vivo Jovi InCar together instead of Xiaomi alone.
- The legal notice on the home screen now also explains what ICCOA CarLink is: a jointly initiated in-car connectivity standard whose phone-side front ends are CarWith, Car+ and Jovi InCar.
- Added Traditional Chinese home-screen strings, which did not exist before, so a zh-TW device used to show the English ones.

# MiAuto 0.1.0 — 2026-10-13

- First MiAuto release: a head unit app that brings Xiaomi CarWith, OPPO Car+ and vivo Jovi InCar to the car, built on DiAuto Pro and Open Headunit.
- The phone protocol is ICCOA CarLink instead of Android Auto. The car pairs with a phone over Bluetooth and Wi-Fi (Wi-Fi Direct or a local hotspot), or over USB.
- Installs as its own package (com.miauto.app), so it can sit side by side with DiAuto on the same head unit.
- MiAuto branding throughout: a glass-style MA launcher icon and splash screen, its own app name, and its own About and Support screens.
- Car-friendly home screen showing the CarLink pairing code, with connection, diagnostics, auto-connect, display and performance, and permission settings.
- Diagnostic report export, automatic reconnect, and the inherited DiAuto and Open Headunit UI and theme.
- All inherited translations are available, including Simplified and Traditional Chinese.

Other head units and sustained performance are not guaranteed.
