## Companion manual spot published to the overlay page (2026-12-29)

- **`JawnCompanionOverlay.metrics()` now carries the manual spot**
  (`manualX`/`manualY` in screen dp, `manualUntilMs`, `manualAtMs`) when a
  drag-drop or the menu pin (`position:pin`) holds. `remember()` stamps
  `manual_at` alongside `manual_until` and the stored origin; the pin does
  the same. The overlay page (`companion_overlay.js` in the jawnos repo)
  ranks that spot against the manager page's own manual spot by recency,
  so the person's newest choice is #1 on the phone, and holds it while
  clear. Before this the native manual hold was invisible to the page:
  `metrics.manual` was published but nothing consumed it, and a phone
  drag never reached the page's ranked spots.

## Jawnternet display name (build 1573, 2026-12-28)

- **The own engine is presented as Jawnternet.** The `JawnNativeWebActivity`
  label (`@string/jawn_native_web_label`) reads "Jawnternet" instead of
  "JawnOS native web", and the dashboard engine dropdown's second label is
  "Jawnternet" (was "Jawn-web (own engine)"). Stored values are unchanged
  (`webview` / `jawn-web` in `JawnWebEnginePref`); `jawnternet` is now also
  accepted by `normalize` as an alias and stored canonically as `jawn-web`.
  This is the Android half of job 649's naming (job 653); the activity and
  class names stay technical.

## Web engine choice in the dashboard (build 1571, 2026-12-28)

- **The Open card chooses the engine that opens the JawnOS UI.** A dropdown
  under the "JawnOS UI" button offers WebView/Chrome and the own jawn-web
  engine; the choice persists immediately in the `web_engine` pref
  (`JawnLauncher.getWebEngine`/`setWebEngine`) and defaults to the WebView -
  every absent or unknown value reads as the WebView, so the pilot engine is
  never entered by accident. The pure choice lives in `JawnWebEnginePref`
  (labels included, so the display name can change in one place) with
  `JawnWebEnginePrefTest` in `scripts/t/sensors.t`.
- **The JawnOS UI button and the bare launcher entry honour it.** The button
  opens the chosen activity; the home-screen icon targets
  `JawnWebViewActivity`, which forwards a bare launch (no URL, no trusted or
  show-when-locked extra) to `JawnNativeWebActivity` when the own engine is
  chosen and the house is installed. A launch carrying a destination - a
  notification tap, a deep link, a remote workspace - stays in the WebView,
  because the native host loads the Manager root and would drop it; first-run
  provisioning likewise stays in the WebView.

## Phone settings bridge and phone power profiles (build 1563, 2026-12-27)

- **`device.settings` reads and writes the whitelisted secure settings.**
  `JawnSecureSettings` maps eight names to their Settings namespace and key:
  `refresh_rate` (`secure/peak_refresh_rate`, plus `min_refresh_rate`),
  `min_refresh_rate`, `brightness` (`system/screen_brightness`, scaled
  0..255 from a percent; level only, it does not switch brightness mode),
  `adaptive_brightness` (`system/screen_brightness_mode`, yes/no; this owns
  automatic vs manual mode), `dark_mode` (`secure/ui_night_mode`,
  yes/no), `battery_saver` (`global/low_power`, through the existing
  `batterySaver` path), `private_dns_mode` (`global/private_dns_mode`, off |
  opportunistic | hostname) and `private_dns_hostname`
  (`global/private_dns_specifier`, a dotted hostname only). A name outside the
  table is refused with `unsupported`; a value outside its shape with
  `bad_value`. Each row is still a whitelist: no general settings writer.
- **No argument reads every row.** `device.settings` with no `name` answers
  `{supported, granted, settings:{refresh_rate, brightness, dark_mode,
  battery_saver, private_dns_mode, private_dns_hostname}}`; `name` alone reads
  one row into `value`; `name` plus `value` writes it and returns the readback.
  The refresh mode is `auto` (peak 0), `standard` (60 Hz) or `high` (the
  panel's largest `Display.Mode` rate). Without `WRITE_SECURE_SETTINGS` a read
  still answers and a write refuses with `permission_denied`.
- **The house's phone power profiles write them.** `lib/JawnOS/Domain/PhoneSettings.pm`
  wraps the method (`refresh_rate_phone_set`, `brightness_phone_set`,
  `dark_mode_phone_set`, `battery_saver_phone_set`, `private_dns_phone_set`)
  and `phone_profile_apply` writes a profile: performance raises the rate and
  brightness, balanced keeps the standard rate at 70%, power saver drops the
  rate, dims to 40%, turns the night filter and Android Battery saver on. See
  `t/2231-phone-profiles.t` and `JawnSecureSettingsTest`.

## Phone media state for the idle saver guard (build 1562, 2026-12-27)

- **`device.state` reports media playing.** `DeviceService.deviceState()` adds
  `media_playing` from `AudioManager.isMusicActive()`, so the house's idle
  power saver stands down while audio or video plays and restarts the
  screen-off clock when playback stops. Build 1562 / 0.118.564.

## Phone Battery saver bridge (build 1560, 2026-12-27)

- **Power's idle saver can turn Android Battery saver on and off.** `DeviceService`
  answers `power.battery_saver`: `{enabled: true|false}` writes
  `Settings.Global.LOW_POWER` and no argument reads
  `PowerManager.isPowerSaveMode()` into `battery_saver`. It needs
  `WRITE_SECURE_SETTINGS` (declared in the manifest; grant it once with
  `adb shell pm grant com.jawnos.app android.permission.WRITE_SECURE_SETTINGS`
  when the install lacks it) and answers
  `{ok:false, supported:true, error:"permission_denied"}` otherwise. The
  house's Power idle saver calls it after the screen has been off for the
  chosen minutes and restores the prior state when the screen wakes.

## The speech bubble anchors to the soft keyboard (build 1547, 2026-12-24)

- **With the keys up, the bubble takes the search row's strip.** `placeBubble`
  checks the keyboard's IME height (`bubbleImeHeight` or `imeHeightPx`): while
  it is up the bubble spans the glass between 10dp side margins, its foot rests
  on the keyboard top edge and its tail is dropped, matching the WebUI's lifted
  search row. It returns to its 300dp panel beside his face when the keyboard
  closes. The geometry is pure (`JawnCompanionBubble.bubbleAnchoredWidth`,
  `bubbleAnchoredTop`, pinned by `JawnCompanionBubbleTest` and
  `scripts/t/companion-voice.t`).
- **Why it flashed.** The old clamped beside-the-face placement re-measured and
  re-positioned the wrapping bubble as the keyboard animated; the fixed strip
  keeps the width and tail stable while the glass resizes, so the bubble no
  longer loops or flashes.

## The native web pilot: the Rust web engine's page view on the phone (build 1548, 2026-12-24)

- **A SurfaceView renders a jawn-web page.** `JawnNativeWebActivity` hosts a
  `SurfaceView` and drives the Rust web engine's Android host (A8) through
  `JawnWebEngine` / `libjawn_web_android.so`. The activity fetches the house
  Manager page with the app's own cookie and house trust, loads it into the
  engine as first-party content and presents frames only when the page changes
  (the engine is damage-driven; the activity ticks `present` at 250 ms).
- **A8.2 content process.** When the engine exports the `jawn_web_android_content_*`
  symbols and the staged guest binary `libjawn_web_host.so` sits in the native
  library directory, `JawnNativeWebActivity` attaches the Surface to the
  content-process host (`JawnWebEngine.contentAttach/contentLoad`), ticks
  `contentPump`/`contentStep`/`contentPresent`, forwards touch as pointer
  input and logs the guest's crash/relaunch JSON; the launch intent's boolean
  `content_process` extra forces the choice, and a build or guest without the
  ABI keeps the in-process host.
- **The engine arrives as a third cdylib, behind the same shim pattern.**
  `JawnWebAndroidJni.cpp` is compiled into the existing `libjawnaudio.so`
  (`CMakeLists.txt`) like `JawnNativeUiJni.cpp`, dlopen()s
  `libjawn_web_android.so` through the runtime-first loader
  (`JawnEngineLib.h`), and exports `Java_com_jawnos_app_JawnWebEngine_*` for the
  core page host, touch, IME, lifecycle and the A8 parity surface
  (notifications, runtime permissions, the file chooser, accessibility, Back,
  display metrics). A build without the library answers 0 with the error string.
- **The app's own bridges back the page.** `JawnWebBridgeHost` maps the
  engine's validated `jawnos.android.call` JNI class names onto the app's
  existing bridge objects (`JawnWebBridges` builds them for the activity), so
  SMS, contacts, camera, location, phone, network, sensors, NFC, speech, scan,
  VPN and biometrics are the same implementations the WebView exposes.
- **Notifications use the app's own path.** `JawnWebNotifyHost` posts through
  `JawnNotify`'s channel/group/icon naming, the `JawnWebIntent` house gate and
  `JawnNotifyReceiver`'s content intent. A notice destination is kept only
  under `/manager` and never escapes it with `..`.
- **Hardware Back follows the app's order.** The engine hides the soft
  keyboard, then honours a page's `windowFullViewportBack()`, then pops session
  history (firing `popstate`), then exits the activity. Display facts
  (`DisplayMetrics`, rotation, insets) reach the engine through
  `setDisplay`. The activity is exported for the pilot; the WebUI stays the
  normal app.

## The native Clock screen pilot on the phone (build 1544, 2026-12-23)

- **A SurfaceView renders the Rust engine's Clock.** `JawnNativeClockActivity`
  hosts a `SurfaceView` and calls the engine through `JawnNativeUi` /
  `libjawn_ui.so` (the `jawn-ui` crate's Android C ABI). The scene is the first
  native Manager screen: large Eastern time, date, next/ringing alarm and
  running timer countdowns, with a Refresh button. The WebUI stays the normal
  app; the activity is exported for the slice-2 pilot.
- **The state comes from the existing route.** The activity fetches
  `/manager/clock/state` with the app's own cookie and house trust, hands the
  JSON line to the engine, and refreshes every 15 s; the engine ticks the local
  clock and only repaints when the rendered state changes.
- **The engine arrives as a second cdylib.** `JawnNativeUiJni.cpp` is compiled
  into the existing `libjawnaudio.so` shim (the same pattern as
  `JawnAudioEngineJni.cpp`), dlopen()s `libjawn_ui.so` and exports
  `Java_com_jawnos_app_JawnNativeUi_*`. A build without the library answers 0
  with the error string instead of throwing. Touch presses are forwarded to the
  scene; tapping Refresh refetches the state.
- **A stale session remints itself.** If the route answers 401/403 the activity
  clears the unreadable `president` cookie and retries once from the ticket,
  which is what lets a standalone native screen work after the jawn master
  restarts. The activity hides the system bars so the scene owns the full
  surface.

## Fling opens the panel at 250 ms, shared history character, and a steady bubble while the keyboard opens (build 1543, 2026-12-22)

- **A fling is under 250 ms.** `JawnCompanionBubble.isFling` now uses the
  shorter 250 ms window (matching the WebUI and GTK widget), so a slow drag is
  a placement again.
- **The native panel and bubble join the shared thread.** `JawnCompanionOverlay`
  reads the character the page reports in its layout and sends it with
  `/manager/thejawn/thread` and `/manager/help/act`, so the panel and the
  native bubble fallback show and write the same `thejawn_bubble` conversation
  as the WebUI and GTK.
- **The bubble stays steady while the keyboard resizes it.** `placeBubble`
  uses the card's fixed content width (instead of the window width minus the
  moving tail padding) and coalesces layout/inset placement passes, so the
  keyboard opening no longer feeds a resize loop that made the bubble flash.
- `JawnCompanionBubbleTest` pins the 250 ms threshold.

## The phone long-presses and drags at the gaze point (build 1538, 2026-12-20)

- **`pointer.click` takes a right button.** With `button` as `right`,
  `JawnAccessibilityService.pointerClick` holds the point for 650 ms instead of
  the 60 ms left tap, so apps see a long-press; the reply names `button: right`.
- **`pointer.drag` replays a drag as one gesture.** `DeviceService` answers
  `pointer.drag` (`x`/`y` start and `to_x`/`to_y` end normalized screen
  fractions) through `JawnAccessibilityService.pointerDrag`, which draws a line
  stroke from the grab point to the drop point in 700 ms and leaves the gaze
  dot at the destination. Both gestures share `dispatchGazeGesture` and keep the
  gaze dot shown.

## The phone taps at the gaze point (build 1537, 2026-12-20)

- **`pointer.click` taps the screen with the accessibility service.**
  `DeviceService` answers `pointer.click` (`x`/`y` as normalized screen
  fractions) through `JawnAccessibilityService.pointerClick`: it shows the gaze
  dot at that point and dispatches a 60 ms tap gesture for it, returning `ok`,
  the pixels and the full display size. The service metadata now declares
  `canPerformGestures`; `service_not_enabled` still means the accessibility
  service is off.
- **Dwell click uses it.** With `health/eye_click` on, the Manager's gaze route
  calls `pointer.click` for `click=1` instead of declining; `pointer.move`
  still moves the gaze dot, and the phone ignores edge-push wheel events.

## The listening ring follows the Active mode and turns green on understanding (build 1536, 2026-12-20)

- **Only Active mode animates the ring.** Calm and Idle keep the listening dot
  and ring solid, still changing colour as he listens (yellow, orange while
  hearing, green once he understands the words). The phone's native
  `ListeningView` follows the companion status from the layout report and
  `companion?state=1`; the ring stops redrawing itself while solid.
- **A understood phrase keeps a green ring.** On the phone the final phrase
  turns the ring green and leaves it on through the Guide turn until the answer
  settles (`finishGuide` hides it or reopens the mic for the next converse
  turn). Dismissing the bubble drops the pending green ring too.

## Reconcile suggestions in the bubble, and the bubble fits above the keyboard (build 1534, 2026-12-19)

- **Record / Dismiss from the speech bubble.** After a Reconcile context action,
  `JawnCompanionOverlay` renders the returned suggestions inside the bubble
  (title, detail and their action chips) and posts Record/Dismiss to
  `/manager/accessibility/suggestions/act`, redrawing the list as items are
  handled. The context action also forwards the card's `account`.
- **The bubble keeps its top while the keyboard is up.** The bubble content
  sits in a `BubbleScrollView` capped to the glass between the top margin and
  the keyboard's top (`JawnCompanionBubble.bubbleMaxContent`), and the bubble
  window uses `SOFT_INPUT_ADJUST_NOTHING`, so the system no longer pans the
  window up and clips the context chips and Reconcile button.

## The phone drops the listening chimes (build 1533, 2026-12-19)

- **No chime into the open microphone.** The phone's listening claim and
  release stay, but the wake/done chime is gone: `JawnChime` is removed and
  `JawnCompanionOverlay` no longer plays it on a double-tap, wake-word grant or
  stop. A tone through the phone's own speaker landed in the microphone it was
  opening and masked the first command. The watch and deck keep their
  (now softer) two-note chime.

## The phone claims the listening room and plays the wake/done chimes (build 1530, 2026-12-19)

- **The phone is a listener in the house's voice arbitration.** Double-tap
  listening posts `action=claim` (with its persistent per-device id, `kind=phone`
  and `explicit=1`) to `/manager/sound/wake/claim`, renews on each turn of a
  conversation, and posts `action=release` on stop or "bye jawn". A wake listener
  elsewhere receives `yield` and stays silent; a deliberate phone tap takes the
  room from a passive wake.
- **The phone plays the same two-tone chime as the watch and deck.** The new
  `JawnChime` synthesizes A5 (880 Hz, 95 ms) then E6 (1319 Hz, 65 ms) for the
  listening chime and the pair reversed for unlistening, on the sonification
  usage. It plays once when a listening session opens and once when it closes.

## Native Guide panel runs page actions and multi-step loops (build 1529, 2026-12-19)

- **The floating panel matches the WebUI's action loop.** `JawnCompanionOverlay`
  now runs the six-step `/manager/help/act` loop with the repeat guard, stop
  rules and friendly/staged/verified/terminal handling. Browser-only actions
  use the shared page bridge (`/manager/help/page_action`, then poll
  `/manager/help/page_result`), with `/manager/help/verb` as the server
  fallback. `JawnCompanionBubble.panelStop` and its test pin the stop rules.

## The listener ring stands alone and the bubble cross only dismisses (build 1527, 2026-12-19)

- **Double tap starts listening with only the ring.** `startListening()` no
  longer opens or repaints the speech bubble: it arms the native recognizer,
  hides any bubble the person had open, and leaves the pulsing ring and dot as
  the whole listening indicator. The bubble stays a separate surface.
- **Closing the bubble leaves the microphone on.** The bubble's cross now only
  dismisses the bubble (and settles a server line); it no longer calls
  `stopNativeListening()`, and `hideBubble()` no longer clears `voiceConverse`,
  so a close during double-tap converse keeps listening and the next answer
  still reopens the mic. The second double tap or "bye jawn" is the stop. The
  same rule now holds in the WebUI companion and the GTK widget. Build 1527.


## The native Guide panel floats on the shared conversation (build 1528, 2026-12-19)

- **Fling or tap the open icon and the Guide panel floats over any app.**
  `JawnCompanionOverlay` adds a native overlay Guide panel (header, scrollable
  history, composer and Send) instead of launching the WebView activity. A
  quick throw (the same under-500 ms, 80dp fling rule as the WebUI/GTK) returns
  the face to where the throw began and toggles the panel; the bubble's open
  icon and the shared menu's Chat row open the same panel. The panel loads the
  shared `thejawn_bubble` thread from `/manager/thejawn/thread?limit=20` and
  sends turns to `/manager/help/act`; server actions run through
  `/manager/help/verb`. `JawnCompanionBubble.isFling` and its test pin the
  gesture rule.

## A browser page offers the website context actions (build 1525, 2026-12-19)

- **Website context on Android.** The tap context reads the first http(s) URL
  from the foreground app's accessibility title/text (the browser address bar),
  so a page in a phone browser offers Use data as a measure and Save this data
  like the WebUI's Web window. The measure opener is handed that URL and site
  app, opens the page in a real Web window when none is open, and then starts
  its measure toggle.

## Circle-to-look works over other apps; accessibility screenshots and CSRF (build 1524, 2026-12-19)

- **Overlay requests carry the CSRF mark.** The native house HTTP helper now
  sends `X-Requested-With: XMLHttpRequest`, so cookie-authenticated POSTs from
  the floating Jawn (circle look/read/translate/detect, context, bubble ack,
  and the rest of the phone bridges) are no longer refused as CSRF before the
  route runs.
- **Accessibility reads the app beneath the overlay.** Circle text and the
  tap context walk the application windows top-down and skip the overlay
  windows, so a circle drawn with the circle Activity or the floating face
  finds the page's text instead of the overlay's own empty tree. The region
  box is widened by an 18 dp margin and the image mask is dilated to match, so
  letters at the edge of a phone-case-assisted circle are not cut off.
- **Accessibility screenshot first.** When no text is found, circle-to-look
  takes the frame through `AccessibilityService.takeScreenshot` (API 30+) and
  crops/masks it on the device, avoiding the share-screen prompt and working
  while the manager page is not on screen; MediaProjection remains the
  fallback. A new Web window can also be opened from the context site URL when
  Use data as a measure is tapped with no Web window open.

## The phone brings the WebView forward to open the real web measure picker (build 1523, 2026-12-19)

- **Web measure no longer depends on the manager page already being on screen.**
  The native bubble's Web measure action brings `JawnWebViewActivity` forward
  (or uses the page while it is focused) and calls the page's own
  `window.jawnosWebMeasureOpen()` helper once the manager page is resumed or
  loaded, waiting out the page load with a few retries. The helper restores and
  raises the Web window (even behind another or minimized) and starts the
  window's real `#web_measure_toggle` picker, instead of only clicking a toggle
  that happened to have a non-null `offsetParent` in the already-visible page.
  The native result shows "Choose the value to measure on the page." when the
  picker opened, or the Web hint when no website window exists. `JawnThejawn`
  parses the JS status values and `JawnThejawnTest` pins them.

## The phone circle captures, acts on context, and shares the bubble thread (build 1521, 2026-12-19)

- **Circle capture is capture-first.** `JawnCircleActivity` and
  `JawnCompanionOverlay` post `op=capture` to `/manager/sound/wake/look`, keep
  the masked PNG base64 or accessibility text in memory, and open the native
  bubble with Read / Copy / Screenshot / Translate / Detect chips; no model
  call runs until the person picks an action. Detect/Read/Translate post the
  same route with `op=...`; Read speaks through `/manager/assistant/say` when
  the response sets `speak`. Copy uses `ClipboardManager` (text) or a cache
  file behind the existing `.jawnupdates` FileProvider (image). Screenshot
  searches `/manager/thejawn/apps/suggest` and saves through
  `/manager/thejawn/capture/save`, omitting `app` for Camera.
- **A tap asks the server what the front window is.**
  `JawnAccessibilityService.context` now reports the tracked app label and any
  selected text; the bubble posts `/manager/thejawn/context` and renders its
  label/actions, executing reconcile, transcript and selection
  save/translate/read through `/manager/thejawn/context/act`. Web measure opens
  the manager page's measure toggle when it is on screen; web save writes the
  selection to Notes.
- **The bubble and Guide share `thejawn_bubble` across devices.** Opening by
  tap loads `/manager/thejawn/thread?limit=6` and shows the last pair (and the
  pair before) from the synced archive, keeping the local exchange as fallback;
  circle capture never enters the thread, and the poll/mirror do not overwrite
  a capture bubble. `JawnThejawn` and `JawnThejawnTest` pin the pure
  form/URL/confirmation rules in `scripts/t/sensors.t`.

## The phone bubble polls the server row and settles a closed line (build 1520, 2026-12-18)

- **The floating Jawn now hears the initiative bubble row on Android.**
  `JawnCompanionOverlay` polls `GET /manager/thejawn/bubble` while the overlay
  is up (5s while a bubble shows, 60s otherwise; a failed fetch does not set
  the at-load baseline and retries in 10s), suppresses the baseline line that
  was already waiting when he appeared, and pops only a line that arrives
  after load. It shows the line in the native bubble with the same rules as
  the WebUI and GTK widget: More like this / Less often and thumbs for `rest`
  and `agenda`, none for a `notice`; an agenda line whose stamped `character`
  is not the face on screen is stale and stays down. An unsolicited line is
  not focusable, does not raise the keyboard, and idle-hides after 10s unless
  touched or typed in; chat stays sticky. **×** posts
  `/manager/thejawn/bubble/ack` `{op: "seen", id}` so every surface settles
  (the fix for a notice coming back), and a verdict posts `accept`/`dismiss`.
  The closed/showing id is remembered as dismissed so the next poll cannot
  resurrect a notice (which has no verdict id); a tap toggles the bubble as
  before and shows the last server line when it is newer than the last
  exchange. The pure gate (`fresh`, `characterStale`, `verdictsFor`,
  `shouldShowPolled`, `pollDelayMs`) is `JawnCompanionBubble`, pinned by
  `JawnCompanionBubbleTest` in `scripts/t/sensors.t`.

## The phone listens for a chirp every slot (build 1515, 2026-12-18)

- **`JawnChirpService` now has a continuous listener.** `com.jawnos.app.JAWN_CHIRP`
  with `op=listen` (and, for parsing, `--es key <hex>`) starts it; `op=stop`
  ends it. It waits for the next 2-second boundary, opens one 48 kHz mono
  recorder 100 ms early, records a 2.1 s window (100 ms lead + exactly one
  slot, so it ends on the next boundary), scans 0-400 ms, verifies the frame
  and merges the neighbour row. The next window keeps the previous one's last
  100 ms as its lead, so consecutive windows meet on the boundary and every
  slot is heard; the recorder stays open for the life of the listener and is
  released on stop. A one-shot `capture` or `play` arriving while the
  listener owns the service is refused (`stop` it first); with no listener
  running the one-shot path behaves exactly as before.
- **A busy microphone pauses it, it does not end it.** A call, another
  recorder or a live Studio USB take releases the stream and retries in five
  seconds; the recorder object is reused until then and released on stop.
  Without a key it records nothing: the notification and status say it is
  idle, and the key is held in memory only, never written or logged.
- **`JawnChirpSlots` is the slot maths on a plain JVM**: `nextBoundary`,
  `windowStart`/`waitMs` (100 ms lead), `windowSlot`, `windowSamples`,
  `leadSamples` and the 2100 ms window. `JawnChirpSlotsTest` pins it and runs
  with the parser tests.
- **The listen status** (the caller's `status` path, or
  `files/chirp_listen.json` by default) reports `listening`, `cycles`,
  `heard`/`heard_total`, `neighbours` and the last verified `origin`, `roles`,
  `state`, `slot`, `direct`/`relayed` and `quality`.

## The phone parses a chirp and keeps a neighbour table (build 1512, 2026-12-17)

- **`JawnChirpFrame` is the on-device ultrasonic parser.** It mirrors
  `lib/JawnOS/Domain/ChirpTransport.pm` (48 kHz, 18.5-20 kHz tones, 12 ms
  symbol, 8 ms gap, preamble `0,3,0,1`, two bits per symbol, one-byte length)
  and `Chirp.pm` (13-byte big-endian header, 4-byte origin HMAC-SHA256, a
  4-byte link tag on a relayed frame). `JawnChirpFrameTest` synthesizes PCM,
  scans it, verifies the MAC with a test key, and refuses a wrong key and a
  relayed frame as evidence of proximity.
- **`JawnChirpService.captureTake` parses the take it just recorded** and
  merges a verified frame into `files/chirp_neighbours.json` (mode 0600):
  `origin`, `roles`, `state`, `slot`, `heard_at`, `until`, `direct_until`,
  `relayed`, `quality`. Only a non-relayed frame whose slot is within ±2 of
  the current slot sets `direct_until`; a stale direct frame, like a relayed
  one, stays member-only. The status JSON gains `heard` and `neighbours`;
  play and capture otherwise behave as before.
- **The derived key is an explicit input.** The app has no reachable house
  secret (the BLE token is a different key), so a capture takes the derived
  key (`HMAC-SHA256("jawnos/chirp/v1", house_secret)`, 32 bytes as hex) as
  `--es key <hex>` on `com.jawnos.app.JAWN_CHIRP`; without it the capture
  still records and reports `heard: 0`. TODO: deliver the derived key from the
  host that already holds the secret.

## Five security fixes (build 1505, 2026-12-17)

- **Autofill never takes a web origin from a non-browser.** `JawnAutofillService`
  sends `origin` only when the structure's package is one of the manager's
  trusted browsers (`JawnAutofillScope`, the same list as
  `%credential_browser_app`); any other app stays scoped by its package, so a
  fake form cannot ask for a bank's saved login or poison it on save.
  `JawnAutofillScopeTest` pins the rule.
- **The house certificate is pinned.** `JawnHouseTls` accepts a manager leaf
  only when it matches `server/fullchain.pem` or `server/peer-fullchain.pem`;
  loopback keeps the permissive path, and no pin falls back to the platform CA
  store, never trust-all. Applied to the autofill client, the phone/home/browser/
  updater clients, and the WebView's SSL-error handler. `JawnHouseTlsTest`
  covers the pure decisions.
- **The BLE bridge requires a token.** `JawnBleService` writes
  `$HOME/.jawn/ble.token` (mode 600) and refuses every connection until a
  `{"cmd":"hello","token":...}` line matches; status and commands come only
  after it. `scripts/jawn-bt` sends the hello (with a legacy fallback for an
  older app). `JawnBleTokenTest` and t/153/t/486 cover it. **The app update and
  the tree's `jawn-bt` must both reach a device**, or the bridge is unavailable
  (not open) until they do.
- **The device bridge fails closed.** If the token cannot be created or read,
  `DeviceService` stops before binding instead of accepting an empty token;
  comparison is constant-time (`JawnBridgeToken`). `JawnBridgeTokenTest`.
- **House-only receivers require the signature permission.** `JawnMmsReceiver`
  and `JawnClockReceiver` now require
  `com.jawnos.app.permission.JAWN_INTERNAL`, so another app cannot forge an MMS
  download or ring/dismiss an alarm. `JawnClockSound` also refuses a sound path
  outside the jawn folder. `scripts/t/device-capabilities.t` pins both.

## A parked socket no longer starves the bridge (build 1502, 2026-12-17)

- **A connection is a thread, so a fixed pool capped clients, not work.** The
  bridge served every connection on one of eight fixed threads, and a
  connection holds its thread for as long as its client keeps the socket - the
  manager keeps one open per worker. A few idle sockets plus one slow call
  filled the pool, and everybody else queued: on the phone ten calls in a row
  were lost over about thirty seconds, then a burst of answers, which the
  Configure panel showed as "phone bridge unavailable" while the app was
  healthy (and it was the reason one sensor's reading surfaced under another
  sensor's key).
- **The pool grows, the connections are capped.** `JawnBridgeClients` runs
  connections on a cached pool and admits 32 at once; a connection over the
  limit is closed immediately rather than queued, so its caller learns the
  bridge is full as fast as a timeout would tell it. `JawnBridgeClientsTest`
  pins both halves on a plain JVM - twelve parked connections all run, and a
  thirteenth is still served - and the test fails against the old fixed pool.
- **The stable release is not debuggable any more**, so `adb run-as` probes
  (`app_migrate.pl`, the device probes) no longer read the app's files on a
  stable build; the bridge token is the app's own. Use a working build for
  those probes.

## Working and stable products from one codebase (build 1500, 2026-12-17)

- **Two build types, one version.** `release` is the stable product:
  `debuggable false`, `SHIPPED true`, `CHANNEL "stable"`. A new `working` build
  type (`initWith release`, `debuggable true`, `SHIPPED false`,
  `CHANNEL "working"`, the release signing config when `keystore.properties`
  exists) has the same applicationId and versionName and keeps minify/proguard.
  `debug` stays `SHIPPED false` and reads `CHANNEL "stable"`, so it never looks
  like working. No version bump: `1500` / `0.118.502` is the unreleased
  security build.
- **The updater never crosses channels.** `JawnUpdateChannel` maps a channel to
  the staged APK name - `jawnos-app-<vc>-<vn>.apk` for stable,
  `jawnos-working-<vc>-<vn>.apk` for working - and `JawnUpdater.newestRelease`
  compiles that pattern from `BuildConfig.CHANNEL`, so a working build cannot
  offer a stable APK or the reverse. The mapping is JVM-pure and pinned by
  `JawnUpdateChannelTest`.
- **Stable refuses adb tailnet/permission provisioning.** `JawnWakeReceiver`
  gates `JAWN_TAILNET` and `JAWN_PERMISSIONS` on `!BuildConfig.SHIPPED` and logs
  the refusal; a stable build therefore never accepts a caller-supplied
  `control_url` or `auth_key`. The working build keeps the documented adb
  provisioning (it is debuggable for `adb run-as`), and `JAWN_WAKE` is unchanged.

**Behaviour change:** the stable build is no longer debuggable, so `adb run-as`
maintenance targets the working build; the two products stage under separate APK
names and update independently.

## Validate WebView destinations and lock the notify receiver (build 1500, 2026-12-17)

- **A hostile `EXTRA_URL` can no longer ride the launcher.** `JawnWebViewActivity`
  added every JavaScript bridge to the `WebView` and loaded `EXTRA_URL` without
  checking it; the exported `.JawnUiLauncher` alias let any installed app start it
  with a `javascript:`/`data:`/`file:` URL or an arbitrary host, and `houseHost`
  came from that URL so `onReceivedSslError` trusted the attacker's certificate.
  A pure helper, `JawnWebUrl`, accepts only http(s) URLs whose host is the
  configured domain, the manager host or loopback. `onCreate`/`onNewIntent`
  ignore a URL it rejects and fall through to the destination; `onReceivedSslError`
  and `inHouse` use the same check instead of a `houseHost` taken from the URL
  (the field is gone).
- **Bridges follow the house (or the token's peer), not every page.**
  `attachBridges()`/`detachBridges()` bind and remove the whole set;
  `HouseClient.onPageStarted` keeps them for a house/loopback page or the one
  peer host a valid `launchTrusted` token named (`trustedExtraHost`), and
  detaches them for any other main frame (a sponsor link, a hostile redirect).
  That same trust scopes `inHouse` and the self-signed certificate bypass;
  `JawnNetwork` stays local-only (`isLocalHost`, never the peer host).
- **In-app launches keep a one-time token.** A peer's Manager is a different
  host, so `JawnWebViewActivity.launchTrusted()` mints a random token, holds it
  in a process-local set and puts it in `EXTRA_TRUSTED`; the activity accepts
  `EXTRA_URL` when the token matches and is removed, records that URL's host as
  `trustedExtraHost` for the instance, and otherwise requires the house gate.
  External apps cannot read the token, so the exported alias is no weaker.
  `JawnRemoteBridge` uses it, so a remote workspace keeps its bridges and its
  self-signed certificate; a redirect to any other host loses both. The
  Headscale/tailscale approval URL
  (`JawnTailnetService.notifyLogin`, `JawnDashboardActivity.openTailnetLogin`)
  is the control server's, not the house, so it opens in the bridgeless
  `JawnBrowserActivity`; notification and live-update URLs stay on the host gate.
- **The notify receiver is signature-gated.** `JawnNotifyReceiver` is exported
  and built a `PendingIntent` from a caller-supplied `url`, so any app could post
  a trusted-looking notice that opened its page. A signature permission,
  `com.jawnos.app.permission.JAWN_INTERNAL`, now protects it (jawn's
  `notification_sender` broadcasts as the app's own UID, so the app holds it);
  API 34+ also checks `getSentFromUid`, and the receiver drops a `url` the gate
  rejects. `JawnWakeReceiver` keeps no permission so adb can still reach it.
- `JawnWebUrl` is JVM-pure and pinned by `JawnWebUrlTest` (allowed house/loopback
  http(s); `javascript:`, `data:`, `file:`, `intent:`, `//host`, `user@host` and
  arbitrary hosts rejected). The device's trusted hosts come from
  `JawnWebGuard`, kept apart so the helper stays testable.

**Behaviour change:** an `EXTRA_URL` from another app on a host that is not the
house is ignored, so a deep link to an outside host no longer loads in the
bridged view. In-app launches that need an outside host use `launchTrusted`, and
the tailnet approval page opens in the app browser. Version `1500` / `0.118.502`.

## Triggers: arm only one-shot sensors, and take them from the location service (build 1497, 2026-12-17)

- **A special-trigger sensor cannot be armed.** `requestTriggerSensor` takes a
  one-shot sensor only, and tilt detector reports
  `REPORTING_MODE_SPECIAL_TRIGGER` on the Samsungs, so every snapshot of it
  answered `"armed": false`. It is read through a listener now - a normal
  stream that may time out, as the step detector (also special-trigger) always
  was. It answers `timeout` when the phone has not been tilted, the snapshot
  still flags it `trigger: true`, and the page names it in its trigger list, so
  Configure's "Waiting for motion" word did not change.
- **The location service owns the one-shot sensors.** It arms significant
  motion, tilt and pick-up for the GPS motion watch and holds them at rest, and
  the platform allows one trigger listener per sensor, so `sensor.read` and
  `sensor.snapshot` answered `trigger_unavailable` for significant motion and
  pick-up for as long as the watch was up - which is always. They now call
  `JawnLocationService.releaseTriggers()` before arming, and the existing
  `rearmTriggers()` in `finally` puts the watch back. The release is
  synchronous so it cannot race the arm.
- **The decision is a pure helper.** `JawnSensorSpecs.armsTrigger(mode, type)`
  is pinned by `JawnSensorSpecsTest`: one-shot arms, special-trigger does not,
  the mode beats the type list, and with no mode reported the two one-shot
  gestures stand in. `sensorIsTrigger` stays the wire flag ("only reports on an
  event"), so `sensor.list` is unchanged.

## Fifteen device capabilities: media, presence, identity, ambient surfaces (build 1498, 2026-12-17)

Fifteen capabilities landed together on the device bridge. Every verb is additive; older callers keep the previous behaviour.

- **Media session and hardware controls.** `JawnMedia` is the one playback owner behind `media.player`; it carries a `MediaSession` (metadata, playback state, audio focus) and `JawnMediaBrowserService` exposes the session to the Assistant and the car. New verbs `media.nowplaying`, `media.control` (`play|pause|stop|toggle|next|prev|seek`). One clip has no queue, so `next`/`prev` are transport-shaped no-ops.
- **BLE presence and companion devices.** `JawnBlePresence`/`JawnBlePresenceService` run a low-power filtered scan (no GPS) and cue `ble_presence_check`; `JawnCompanionActivity`/`JawnCompanionService` pair watches/bands. An empty filter is refused (`filters_required`) so a scan can never match every advertiser. Verbs `ble.presence_start|stop|status`, `ble.associate`, `ble.associations`.
- **Widgets and tiles.** `JawnDashboardWidget` and `JawnQuickWidget` are RemoteViews cards; `JawnListenTileService` and `JawnHouseTileService` are QS tiles. The exported receivers take no payload, so no other app can set the status line; `JawnWidgets.setStatus` is the only writer.
- **Health Connect and activity transitions.** `JawnHealth` reads steps, heart rate, sleep, distance and calories (`health.*`), with `JawnHealthActivity` for the permission screen. `JawnActivityRecognition`/`JawnActivityReceiver` deliver walk/run/cycle/still/vehicle transitions (`activity.*`) and cue `activity_check`. A broadcast's whole transition burst is kept in order with a stable `burst_id` (`activity.status` returns `burst` and `burst_id`), so the house applies every event once instead of losing all but the last; the newest event still rides as `last` for the current-motion answer. Both check routes are follow-ups in the Perl tree; a missing route answers 404 and is logged only.
- **Passkeys and StrongBox.** `JawnPasskeys`/`JawnCredentialActivity` use `androidx.credentials` (Android 14+) for create/get passkeys (`auth.passkey_*`); `auth.strongbox_available` reports the keystore feature and `JawnBiometricKey` falls back from StrongBox to the TEE. A non-null `origin` still requires the app to be associated with that web origin (asset links) or a privileged build; omitting it is the working path.
- **Notification policy, not a role.** `NotificationAssistantService` is `@SystemApi` and cannot be bound by a sideloaded app, so no component is declared. `JawnNotificationPolicy` keeps the usable half on the existing listener: the 1.5 s debounce cue and an optional ranking-gated snooze policy. The `notification.assistant_*` verbs answer `supported:false, reason:"notification_assistant_is_system_api"`.
- **Self-managed house calls.** `JawnConnectionService`/`JawnConnection`/`JawnVoip` register a `CAPABILITY_SELF_MANAGED` account and expose `voip.*`. No media transport yet. An outgoing `placeCall` requires `confirm:true` and a verified self-managed account; otherwise it refuses, so a bug cannot dial the SIM.
- **NFC badge and reader mode.** `JawnHceService` emulates one custom non-payment AID (`F04A41574E4F5301`) from `jawn_nfc_hce`; `JawnNfcReaderActivity` reads tags in reader mode. Payment AIDs are not claimed. Card tokens are never logged.
- **Dock dream and second display.** `JawnDreamService` is a local clock/status screen saver (optional WebView via `jawn_dream_url`); `JawnDisplays`/`JawnDisplayActivity` list and launch on USB-C/HDMI displays (`display.*`).
- **Device owner appliance mode.** `JawnDeviceAdminReceiver`/`JawnDeviceOwner` expose `device.owner_*` for lock-task, silent grants, CA install and reboot, every mutating verb gated on `isDeviceOwnerApp`. Provision deliberately: `adb shell dpm set-device-owner com.jawnos/.app.JawnDeviceAdminReceiver`. Nothing auto-provisions.
- **Playback capture with consent.** `JawnPlaybackCapture` records media/game/unknown audio through MediaProjection (never voice calls), reports RMS/peak, and reuses `JawnCaptureService` for the Android 14 FGS. `audio.playback_capture`.
- **Generic USB host bridge.** `JawnUsb`/`JawnUsbReceiver` enumerate devices and expose permission/open/bulk/control/close (`usb.*`), capped at 64 KiB and with no serial logging.
- **On-device OCR.** `JawnOcr` uses the unbundled ML Kit text recognizer (`image.ocr`, `image.ocr_base64`); the first call may answer `model_downloading`.
- **UWB ranging.** `JawnUwb` reports adapter/capabilities and runs a guarded API 36 ranging session (`uwb.*`). UWB is rare hardware; older or absent devices answer `supported:false`.
- **Live update progress.** `JawnLiveUpdate` posts Android 16 `Notification.ProgressStyle` notices with a plain-progress fallback below 36 (`notification.progress_*`).

Dependencies added: `androidx.health.connect:connect-client:1.1.0`, `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3`, `androidx.credentials:credentials:1.3.0`, `com.google.android.gms:play-services-mlkit-text-recognition:19.0.0`; guava is forced to `31.1-jre` for Health Connect's coroutines edge. Version `1498` / `0.118.500`.

## Playback capture with consent (build 1497, 2026-12-16)

- **The phone's own media, not its microphone.** `JawnPlaybackCapture` builds
  an `AudioPlaybackCaptureConfiguration` that matches `USAGE_MEDIA`,
  `USAGE_GAME` and `USAGE_UNKNOWN` only, then reads 16 kHz mono PCM16 through
  `AudioRecord` for `duration_ms` (default 250, clamped 100..5000) and reports
  RMS and peak dBFS plus the sample count. `out` writes a RIFF/WAV at the same
  rate through a `.part` + rename. The whole class is API 29+; older devices get
  `error:"unsupported"` and never a crash.
- **Consent is the platform's.** The existing screen-capture trampoline keeps
  its token private for one frame, so playback gets its own translucent
  `JawnPlaybackCaptureActivity` (declared in the manifest) that asks
  `MediaProjectionManager.createScreenCaptureIntent()` and hands the result to
  `JawnPlaybackCapture`. `JawnCaptureService` is reused on Android 14+ (a
  `mediaProjection` FGS must be in the foreground before `getMediaProjection`),
  with a `jawn_playback` channel whose notification says "listening to this
  phone's media" rather than the screen-capture wording. A granted projection
  is reused for 120 s after the last capture and then released - and the FGS
  stopped - even with no further bridge call; the system's projection callback
  drops it immediately on revocation.
- **Two bridge verbs.** `audio.playback_capture` takes `{duration_ms?, out?}`
  and answers `{ok:true, rms_dbfs, peak_dbfs, duration_ms, elapsed_ms, samples,
  sample_rate, channels, usages, out?}` or `{ok:false, error:...}` with
  `permission_denied`, `consent_required` (also returned while the consent
  dialog is open), or `unsupported`, plus `no_audio` when the mix is silent.
  The first call opens the consent dialog and answers `consent_required`; the
  next one records. `audio.playback_capture_status` reports `available`,
  `permission`, `consent_granted`/`consent_pending`, the session idle window and
  the last error.
- **Privacy limits are the platform's, and documented in the source.** A source
  app may opt out of capture, DRM/protected audio is not captured, and voice
  communication is never matched (the bridge never records a call). The bridge
  reports levels, not audio; neither the log nor the result carries samples.
- Not covered by a JVM test: the consent dialog, the projection and the audio
  HAL need a device. The duration clamp is the only pure part.


## The sensor vocabulary is pinned, and an idle bridge stays idle (build 1496, 2026-12-17)

- **The type table and the snapshot keys are testable.** The bridge's
  vocabulary - `typeName`, `normType`, `requiredPermission`, `typeFromSpec` and
  the default (key, type) list - lived as private statics on `DeviceService`,
  where no test could reach them. They are `JawnSensorSpecs` now; `DeviceService`
  keeps the JSON face and the sensor plumbing. `JawnSensorSpecsTest` pins every
  default key to its type's own name, so a key the house stores cannot be
  renamed or dropped by accident, and it covers the duplicate suffix (`light_2`),
  an unknown name, and numeric and named specs.
- **A phone with no rotation vector stays idle.** `JawnSensors` builds its
  handler in the constructor instead of a field initializer, so a context with
  no sensor service (a null one in the test) leaves the bridge unavailable
  rather than throwing. `JawnSensorsTest` pins `available() == false`,
  `start() == false`, `heading() == -1` and a safe `stop()`/`destroy()` - the
  page hides the compass on exactly that answer.

## A native heading bridge for the manager page (build 1492, 2026-12-16)

- **One listener, read each frame.** `JawnSensors` keeps a single
  `TYPE_ROTATION_VECTOR` listener at 20 ms while `start()` is wanted, exposes
  the latest clockwise heading through `heading()`, and reports
  `available() == false` when the phone has no such sensor. `onPause` stops it
  and `onResume` puts it back, so a backgrounded view costs no sensor; the
  bridge's `destroy()` is called from `onDestroy`. The Travel compass reads it
  once a frame, so the manager's device socket is no longer polled for a live
  heading.
- **The screen's rotation is remapped.** The rotation vector is in the
  device's natural frame; `read()` remaps its axes with
  `SensorManager.remapCoordinateSystem` from `Display.getRotation()`, so the
  azimuth is the top of the screen in landscape and portrait alike.
- **The frame maths is pinned, and it folds 360 to 0.**
  `JawnSensors.displayAxes` names the signed device axes for each rotation and
  `JawnSensors.wrapHeading` lands the azimuth in 0..360.
  `app/src/test/java/com/jawnos/app/JawnSensorsTest.java` drives both through a
  full turn in every rotation, on a plain JVM in about a second
  (`perl scripts/t/sensors.t`). It caught the heading reporting **360.0** where
  a compass means 0: an azimuth a hair below zero wraps to 360 once 360 is
  added, so the top of the range now folds to zero.
- **The manager view registers it too.** The full-screen manager is
  `JawnWebViewActivity` (the `.JawnUiLauncher` alias), not `JawnAppActivity`;
  `JawnSensors` is registered beside `JawnLocation` in both activities, under
  `window.JawnSensors`. Without the WebView registration the page fell back to
  the bridge and could stall for seconds between readings.

## Geofence hints through the official API (build 1487, 2026-12-16)

- **`GeofencingClient`, not `addProximityAlert`.** The 1486 hint used the
  platform's deprecated proximity-alert entry point. `JawnGeofenceManager` now
  registers the saved-place circles with Play Services `GeofencingClient`
  (ENTER/EXIT, two-minute notification responsiveness, the 100-fence cap) and
  skips the hint entirely when Google Play services is unavailable
  (`GoogleApiAvailability`), when `ACCESS_FINE_LOCATION` or
  `ACCESS_BACKGROUND_LOCATION` is missing, or below API 29. The hint remains a
  trigger only: `JawnGeofenceReceiver` reads `GeofencingEvent` and asks for one
  real GPS fix, and the server still requires `provider:"gps"`. The server's
  `gps_hold` is the fallback, so a device with no Play services loses the early
  wake, not the place or the battery saving.

## Hold-aware GPS beats and saved-place wake hints (build 1486, 2026-12-16)

- **A server hold can absorb motion the last fix already covers.** The Perl tree
  writes `~/.president/gps_hold`
  (`{"at":<fix ms>,"until":<ms>,"inside":<bool>,"nearest_m":<int>,
  "reason":"plate"|"travel","pace_s":<int>}`). `JawnLocationService`
  `readHold()` validates it (both `at` and `until` numeric) and
  `needsFreshFix()` now asks in this order: no motion watch -> fix; no valid
  prior GPS fix -> fix; older than the 6 h `STILL_REFIX_MS` -> fix (the absolute
  drift guard is never overridden); no motion since the last fix -> still
  heartbeat; otherwise, when the hold is unexpired (`until > now`) and was
  computed against this fix or a newer one (`at >= fix_time - 5 s`), publish the
  `still:true` heartbeat instead of powering GNSS. Motion that the hold does not
  cover still gets a real fix, and a hold is advisory only: the fix time is
  never rewritten.
- **Saved places are a wake hint, and never a place.** `JawnGeofenceManager`
  reads `~/.president/gps_geofences`
  (`{"at":<ms>,"circles":[{"key":"home:abc12345","lat":..,"lon":..,
  "radius_m":200}]}`) and registers up to 100 circles with the platform's own
  geofencing entry point, `LocationManager.addProximityAlert` (the public SDK
  has no `android.app.Geofence`/`GeofencingRequest`; those are Play services
  classes, and no Play dependency was added). The file's mtime plus an FNV-1a
  hash gate re-registration, the check runs at most once a minute, and it is
  skipped below API 29, without `ACCESS_FINE_LOCATION`, or without
  `ACCESS_BACKGROUND_LOCATION` (logged). `JawnGeofenceReceiver` debounces to one
  event a minute and calls `JawnLocationService.sample()` for one real GPS fix,
  guarded by the person's location on/off choice; it never writes
  `location.json`. The server still requires `provider:"gps"` before
  `navigation_automation` acts, so a geofence cannot invent a place.
- **A sensor snapshot cannot leave motion detection dead.** `DeviceService`
  arms one-shot trigger sensors (significant motion, tilt, pick-up) and cancels
  them when it finishes, and the platform allows one trigger listener per
  sensor, so a snapshot/read can displace the location service's listener.
  `JawnLocationService.rearmTriggers()` puts them back before the snapshot/read
  returns (posted to the service's main thread), and the service's own listener
  still re-arms in its callback; the step counter was never affected.

## Sensor bridge: per-key readings, trigger sensors, presence (unreleased, 2026-12-16)

- **Every snapshot key gets its own reading.** `sensorSnapshot()` keyed events
  by `event.sensor.getId()`, and this Samsung build answers `getId()` = 0 for
  all 35 sensors, so every event landed on the key registered last
  (`significant_motion` reported `type_name:"light"` and the other 13 keys timed
  out). It now registers **one `SensorEventListener` per key** with the key
  captured in a final local and unregisters each one with its own `Sensor` in
  `finally`; a shared listener would need an `IdentityHashMap<Sensor,String>`,
  never a handle map. `handle` stays in `sensor.list` for reference only: rows
  are told apart by type and name, and `sensor.read` still resolves by numeric
  type, type name or name substring.
- **Trigger sensors are armed, not listened to.** Significant motion (17), tilt
  detector (22), wake/glance/pick-up/wrist-tilt gestures (23/24/25/26) and any
  sensor reporting `ONE_SHOT`/`SPECIAL_TRIGGER` go through
  `requestTriggerSensor(TriggerEventListener, Sensor)` and are cancelled in
  `finally`; step detector (18) stays a listener because it delivers a value
  per step. `sensor.read` waits at most `timeout_ms` for `onTrigger` and then
  answers `{error:"timeout", trigger:true, waiting:true, present:true}` (or
  `trigger_unavailable` if arming fails); `sensor.snapshot` never blocks on
  them, it arms each one and answers
  `{error:"waiting", trigger:true, waiting:true, armed:true}` immediately, so a
  snapshot no longer spends its whole timeout on event-driven sensors.
- **Presence and permission travel with every answer.** `sensor.list` rows add
  `permission_granted` (`ACTIVITY_RECOGNITION` for step counter/detector,
  `BODY_SENSORS` for heart rate), `reporting_mode`
  (`continuous`/`on_change`/`one_shot`/`special_trigger`) and `trigger`. Every
  snapshot key carries `present` (sensor-list / `getDefaultSensor` lookup) and,
  where a runtime permission applies, `permission_granted`, keeping
  `sensor_unavailable` (absent), `permission_denied` (not granted), `timeout`
  (present, no event) and `waiting` (present trigger) distinct. Trigger keys are
  not listed in `missing`; they are present.
- **Wider default key list, and a caller's own.** The default snapshot keeps the
  existing house sensors and adds ambient temperature (13), relative humidity
  (12), step detector (18), magnetic field / gyroscope / accelerometer
  uncalibrated (14/16/35), orientation (3), geomagnetic rotation vector (20),
  stationary detect (29), motion detect (30), pose 6DoF (28) and hinge angle
  (36); an absent one answers `sensor_unavailable`. `sensor.snapshot` also takes
  an optional `keys` array of numeric types and/or type names and answers with a
  `keys` array of the keys it used. Every previous field and error value stays;
  the new ones are additive.
- **`permissions.open`.** Dispatch adds `permissions.open` (alias
  `app.permissions`), which starts the existing `JawnPermissionsActivity` with
  `FLAG_ACTIVITY_NEW_TASK` and answers `{opened:true}` or
  `{opened:false, error}` - the Configure page uses it to send a person to the
  `ACTIVITY_RECOGNITION` grant. No new activity was added.

## Motion-gated GPS and early wake release (build 1484, 2026-12-16)

- **Resting GPS only powers up when the phone moved or the fix is old.**
  `JawnLocationService` watches low-power wake-up trigger sensors
  (`TYPE_SIGNIFICANT_MOTION`, `TYPE_TILT_DETECTOR`, `TYPE_PICK_UP_GESTURE`,
  re-armed on every trigger) plus a best-effort `TYPE_STEP_COUNTER` listener
  (only when `ACTIVITY_RECOGNITION` is granted); any trigger marks
  `movedSinceFix`. At the resting scheduled beat, a fresh one-shot GPS fix is
  requested only when there is no valid GPS fix in `~/.president/location.json`,
  motion has happened since the last fresh fix, the prior actual GPS fix is
  older than 6 hours (`STILL_REFIX_MS` drift safety), or no motion sensor could
  be registered (fallback to always fixing). Otherwise the beat publishes a
  `still:true` heartbeat that reuses the last valid GPS latitude/longitude/
  accuracy, keeps the original fix `time` and sets `fix_time`, `fix_age_ms`,
  updated `elapsedMs` and `sampled`, and still names `provider:"gps"` /
  `status:"fix"`. Fresh fixes still clear `movedSinceFix` only once a fix is
  actually published; `fixPending()` exposes whether a one-shot request is in
  flight (25 s timeout). The service never uses network or fused providers.
- **The scheduled wake releases as soon as the manager is idle.** The fixed
  ~43 s minimum wait is gone; `JawnScheduledWakeReceiver` still takes the
  partial wake lock, touches `wake_ready`, re-arms, and renews while a peer
  `sync_pull` or `wake_hold` lease is active (45 s lock timeout, 5 min hard
  cap, music lock respected). It now releases once `utility_idle` is newer than
  the wake and any pending fresh fix has landed or the 20 s `FIX_WAIT_MS`
  elapsed; screen-on no longer extends the hold. Beat cadence and alarm
  scheduling are unchanged.

## Sensor, Wi-Fi, device-state and audio-level bridge (build 1483, 2026-12-16)

- **The phone's public sensors speak over the device bridge.** `DeviceService`
  adds `sensor.list` (`{sensors:[{type, type_name, name, vendor, version,
  handle, max_range, resolution, power, min_delay_us, max_delay_us,
  permission, wakeup}]}`, all `SensorManager` sensors sorted by type then name,
  no permission needed), `sensor.read` (`{type:int|string, name?, timeout_ms?}`
  resolved by numeric type, Android/friendly type name or name substring;
  returns `{ok, type, type_name, name, values, accuracy, timestamp_ns,
  elapsed_ms, wall_ms}` or `{error:"timeout"|"sensor_unavailable"|
  "permission_denied", ...}`), and `sensor.snapshot` (simultaneous listeners for
  light, proximity, pressure, accelerometer, linear acceleration, gravity,
  gyroscope, rotation vector, game rotation vector, magnetic field, step
  counter, device orientation, tilt detector, pick-up gesture and significant
  motion; `{captured_at, readings:{key:reading}, missing:[key]}` with
  `permission_denied`/`sensor_unavailable`/`timeout` entries per key; every
  listener unregistered in finally). Vendor Samsung `SSENSOR` sensors are not
  depended on.
- **Wi-Fi, device state and one-shot microphone level.** `wifi.info` answers
  `{available, ssid, bssid, rssi, link_speed_mbps, frequency_mhz, ip}` (empty
  strings/zeroes when the permission is absent), `wifi.scan` (optional `limit`)
  answers `{networks:[{ssid, bssid, rssi, capabilities, frequency}], error?}`
  best effort without sleeping, `device.state` answers `{screen_on, locked,
  orientation, battery_saver, thermal_status, ringer_mode, audio_route:[{type,
  name, type_name, connected}], headphones, bluetooth_audio, usb_audio}` from
  the standard Power/Keyguard/Display/Audio managers, and `audio.level`
  (optional `duration_ms`, default 250, clamped 100..1000) records 16 kHz mono
  PCM16 on demand and returns `{rms_dbfs, peak_dbfs, duration_ms, permission}`
  or `{error:"permission_denied", permission:"android.permission.RECORD_AUDIO"}`,
  releasing the `AudioRecord` in finally.
- **Permissions and location delta.** Manifest gains
  `android.permission.ACTIVITY_RECOGNITION` (step counter/detector, API 29+),
  and `JawnPermissionsActivity.runtimePermissions()` requests it for API 29+
  (its status list shows it); `NEARBY_WIFI_DEVICES` was already declared.
  `location.current` keeps its existing fields and adds `altitude`,
  `has_altitude`, `speed`, `bearing` and `vertical_accuracy` when the fix
  carries them.

## Realtime phone notification filing, native call records, Budget share target (unreleased, 2026-12-16)

- **Notifications ask the house immediately.** `JawnNotificationListener`
  overrides `onNotificationPosted` (both signatures), skips our own package
  (`com.jawnos`), and debounces bursts on the main looper (1.5 s trailing) into
  one `JawnPhoneBridge.notifyHouse(app, "notification")` call.
  `notifyHouse` now maps `mms` -> `mms_list_check`, `notification` ->
  `notification_check`, else `sms_list_check`, keeping the president cookie,
  `trustHouse` TLS handling, worker thread and failure logging.
- **Finished calls file natively, without double-filing.** `JawnPhoneBridge`
  adds authenticated `postAppointment(Context, JSONObject)` (form-urlencoded
  POST to `/manager/appointment/writer`, 2 s connect / 6 s read, `trustHouse`
  + `presidentCookie`, errors via `JawnLog.append`) and JS bridge
  `JawnPhone.appointment(json)` returning `"ok"` when queued on a worker or a
  short error. `recordCall(... gateway)` still persists into `CALLS_LOG`, then
  atomically (under a shared `CALLS_LOCK` also used by `takeCalls`) detaches
  the record and POSTs `/manager/phone/call` with `event=log`, `timestamp`,
  `number`, `direction`, `started`, `ended`, `answered=yes|no`, `gateway`;
  on failure, non-200, JSON `{ok:0}` or any non-JSON (e.g. gated) answer it is
  re-appended to `CALLS_LOG` for the Phone page fallback; `postAppointment`
  likewise refuses a non-JSON answer. `notifyRing` is unchanged.
- **Share target stages files for Budget.** New exported translucent
  `JawnShareActivity` (`SEND` / `SEND_MULTIPLE` for PDF, CSV, plain text,
  `video/*`, octet-stream; label "JawnOS Budget") reads `EXTRA_STREAM`
  (single, list, ClipData fallback) or `EXTRA_TEXT`, sanitizes names, prefixes
  `<epoch>-`, copies into `files/home/.jawn/share_inbox` (max 5 files, 200 MB
  each; text capped 1 MB) on a worker thread, then opens `JawnAppActivity`
  with `EXTRA_APP="budget"`. No version bump or APK build yet.

## Circle-to-look prefers accessibility text (build 1480, 2026-12-16)

- **Circled regions read the accessibility tree first.** When
  `JawnAccessibilityService` is connected with config `enabled` and not
  `paused` and the active package is not in `blocked_packages`, the new
  `regionText(Context, minX, minY, maxX, maxY)` walks the active window's
  nodes, collects text/contentDescription from nodes whose screen bounds
  intersect the drawn box (deduped, capped 6000 chars, `redact_fields`
  withholding password/editable node text, never logged) and returns empty
  when the tree is unavailable/empty/blocked/redacted so callers fall back.
  Both `JawnCircleActivity` and `JawnCompanionOverlay.circleLook` POST it to
  `/manager/sound/wake/look` as `text` plus `shape` (same route contract as
  the image path) and fall back to the existing WebView/MediaProjection
  screenshot path if the text POST fails or yields no text. The assistant
  screenshot path is unchanged.

## Accessibility context, actions, privacy gates and audit (build 1478, 2026-12-16)

- **On-demand context and actions over the device bridge.** `DeviceService`
  adds `accessibility.context` (active-window probe-like read: `captured_at`,
  `service_connected`, `package`, `window_title`, `line_count`, `text`,
  `nodes`, optional `screenshot_b64` on API 30+) and `accessibility.action`
  (`click`, `set_text`, `scroll_forward`, `scroll_backward`, `back`, `home`,
  `recents`; node actions traverse the active root and interactive windows,
  matching exact text/contentDescription or `resource_id`, `set_text` sends
  `ACTION_SET_TEXT` without logging the value, global actions use
  `performGlobalAction`). Context never stores a snapshot or updates status;
  actions never throw and answer `{ok, action, matched|error}`.
- **Privacy and retention config.** `normalizeConfig` gains `paused` (default
  false: events/capture do nothing), `blocked_packages` (trimmed, deduped, max
  100, each capped 200 chars; never captured, probed, context-read, or acted
  on), `redact_fields` (default true: password/editable node text and
  descriptions withheld in capture, probe and context), `retention_minutes`
  (0..10080, default 0; old snapshots pruned on capture and every snapshot
  read) and `audit_keep` (1..500, default 50). Existing fields, defaults and
  clamps are unchanged.
- **Metadata-only audit ring.** Prefs key `audit` holds
  `{at, package, mode, ok, error}` entries (never screen text) for capture
  attempts/errors, context reads and action attempts, trimmed to
  `audit_keep`. `DeviceService` exposes it as `audit` in
  `accessibility.get/set/status` via `JawnAccessibilityService.auditSummaries`.

## Accessibility installed-apps bridge (build 1476, 2026-12-16)

- **The Configure pill's tracked-app package is a dropdown on the phone.**
  `accessibility.apps` on `DeviceService` answers
  `{apps:[{package,label}]}` from `JawnAccessibilityService.installedApps`
  (`PackageManager.queryIntentActivities` for MAIN/LAUNCHER, own package
  excluded, sorted by label). The manifest's existing MAIN/LAUNCHER `<queries>`
  makes every launcher app visible on Android 11+. No other capture change.

## Accessibility snapshot bridge + app account (build 1474, 2026-12-16)

- **Full latest snapshot for the house ledger check.** `DeviceService`
  answers `accessibility.snapshot` with `JawnAccessibilityService.latestSnapshot`
  (`{found, snapshot:{at, package, label, mode, window_title, line_count,
  text}}` filtered by optional `package`/`mode`, full text from the stored
  snapshot ring). Tracked-app config normalization now keeps an optional
  `account` string so an app can name its ledger account (Libro's snapshot
  maps to `libro_chequing`). No other capture change.

## Assistant re-show launches again (build 1473, 2026-12-16)

- **Every assistant show is a fresh invocation.** Android reuses one
  `JawnAssistantSession` for later long-presses (the device logs show
  `onShow` with no new `onNewSession`), but `launched` stayed true from the
  first one, so every later show returned from `launchAssistant` and the
  session sat until the system hid it — nothing appeared. `onShow` now resets
  the launch guard and any stale screenshot (and cancels a pending
  screenshot-grace callback); `onHide` resets them too. Reading a bitmap from
  the args Bundle uses `Bundle.get` so non-Parcelable keys no longer log
  wrong-type warnings.

## Assistant long-press lands in the native converse (build 1472, 2026-12-16)

- **The default-assistant gesture starts the face's own converse.** The
  assistant entry (`JawnAssistantActivity`) now calls the same native
  `startListening()` path a double tap on the overlay face runs, instead of
  opening the manager page and injecting the Guide conversation; the bubble
  comes up on "Listening…" with the ring and mic at once, from any app.
- **The session uses `startVoiceActivity`.** `JawnAssistantSession` now
  launches the assist activity through the VoiceInteractionSession door the
  system expects (with the old `startActivity` as fallback), so a long-press
  assistant trigger from the background is not dropped by activity-launch
  restrictions.

## Accessibility service groundwork and device bridge (build 1470, 2026-12-16)

- **A configurable accessibility service, no ingestion yet.**
  `JawnAccessibilityService` (`res/xml/jawn_accessibility.xml`, manifest entry
  `.app.JawnAccessibilityService`) listens to window state/content changes,
  ignores its own package (`com.jawnos`) and only captures apps named in its
  config unless an explicit probe asks. Config lives in SharedPreferences
  `jawn_accessibility` key `config`:
  `{enabled, capture_text, screenshot_fallback, debounce_ms (default 600,
  clamped 100..10000), max_nodes (default 400, clamped 50..2000),
  keep_snapshots (default 10), apps:[{package, label, mode:
  "ledger"|"transcript"|"selection"|"probe"}]}`. Events debounce per package
  on the main looper, then a worker traverses the active window into bounded
  nodes `{text, description, view_id, class, bounds, clickable, editable,
  password}` (password nodes skipped, empty nodes omitted) and compact
  deduplicated text capped ~12000 chars. Snapshots go to key `snapshots`
  (text capped 8000) and status to key `status` (`last_at`, `last_package`,
  `last_label`, `last_mode`, `event_count`, `last_error`). Screen text is
  never logged. This only captures - no ingestion or readers are wired yet.
- **DeviceService exposes the config and a probe.**
  `accessibility.get` / `accessibility.status` return
  `{service_connected, service_enabled, config, status, snapshots}` where
  snapshots are summaries without full text (`at`, `package`, `label`,
  `mode`, `window_title`, `line_count`, `preview` first 300 chars);
  `accessibility.set` accepts `args.config` as a JSON object or JSON string,
  normalizes/saves it and returns the same shape (live service refreshes its
  info); `accessibility.open_settings` opens
  `Settings.ACTION_ACCESSIBILITY_SETTINGS` and answers `{opened:true}`.
  `accessibility.probe` dumps the active window regardless of the configured
  app list as `{captured_at, service_connected, package, window_title,
  line_count, text, nodes}`; when the service is off it answers `ok:true` with
  `result:{service_connected:false, error:"service_not_enabled", ...}`, and a
  window error is `result.error` (`no_active_window`). Optional args
  `screenshot:true` (API 30+) adds `screenshot_b64` (JPEG) or
  `screenshot_error` without dropping the node dump. The permissions screen
  gains an "Accessibility service (read screens)" button.

## JawnOS can be the default assistant, and circle-to-see works anywhere (agent/assistant-circle)

- **The assistant role.** `JawnAssistantService` (+ session/recognition
  services, `res/xml/voice_interaction_service.xml`) makes JawnOS listable
  as Android's digital assistant app, beside the incumbent (e.g. Firefox
  on the S24 FE). The dashboard's new Assistant card shows the role state
  (`JawnAssistantRole`) and asks through the system role dialog — nothing
  is taken silently. Invocation (`ACTION_ASSIST`, the session's
  `onShow`, or the recognition stub) lands in `JawnAssistantActivity`,
  which shows the companion overlay and opens its conversation via the
  new public `JawnCompanionOverlay.converseFromAssistant()`; a screenshot
  the system hands the session is looked at via `lookAtAssistScreenshot`.
  Listening itself stays in the overlay/WebUI recorder — the recognition
  service only routes there.
- **Circle anywhere, not just in the WebUI.** The face-drag circle used to
  snapshot only the manager WebView (`page.draw()`), so circled from
  another app it looked at our hidden page. It now checks the page is
  actually on screen and otherwise falls back to `JawnScreenCapture`
  (MediaProjection, consent hosted by `JawnCapturePermissionActivity`),
  cropping/masking the frame in `lookAtScreenCrop`. The dashboard's
  "Circle to search" launches the new full-screen `JawnCircleActivity`,
  which captures the app underneath on completion and looks at the
  circled crop. Secure/DRM surfaces capture black, as everywhere.
  On-device fixes (S24 FE, Android 16): capture now runs the
  `JawnCaptureService` mediaProjection foreground service Android 14+
  requires before `getMediaProjection` (without it the grant throws
  SecurityException); the session's screenshot no longer rides the
  launch intent (binder size cap — the static holder carries it); the
  assistant settings gear lands on the dashboard via
  `JawnAssistantSettingsActivity`; and a "Jawn circle" Quick Settings
  tile (`JawnCircleTileService`, added by the user to the QS panel)
  opens the circle surface over any app. The FGS start is async, so the
  grant path now awaits startForeground off the main thread before
  getMediaProjection; and each frame ends its projection/FGS after
  delivery (one capture, one consent) instead of leaving the ongoing
  notification up. The assist chain itself
  (KEYCODE_ASSIST → session → activity → Guide conversation) verified
  working on the S24 FE; Samsung supplies no screenshot to the session.

## A superseded answer cannot land twice (build 1465, 2026-12-16)

- **The mirror paints only fresh replies.** Its pair-change test fired the
  moment the panel appended a new user line — painting the *previous*
  guide answer under the new question, so a slow first answer ("how much
  money do I have?") repeated under each follow-up. The panel (and, in
  `~/jawnos`, `assistantGuideStep` itself) now keys on the reply: a guide
  line paints only when its text or node is new, a user-line-first beat
  paints "Thinking…", and a panel answer landing while a native turn owns
  the bubble is dropped, not displayed. The panel step chain carries a
  per-turn token (`guide_token`) so a superseded turn's steps neither
  paint nor speak.

## The bubble watches the conversation live, and Ask hears (build 1462, 2026-12-16)

- **The bubble mirrors wherever the conversation is.** A mirror poll runs
  for as long as the bubble stands open, reading one page snapshot: the
  page bubble's pair and the Guide panel's last user/guide lines. Every
  change paints into the native bubble at once — intermediate tool-step
  replies, streamed panel answers, follow-ups asked in the panel — instead
  of ending the watch at the first reply text. A turn now settles when its
  reply holds stable across polls, not at its first line.
- **Ask hears in one shot; double tap converses.** With the entry empty,
  Ask starts a one-shot listen (typed words still send, and tapping Ask
  while hearing stops it). The listening ring comes up with the ask, on
  the recogniser and recorder paths alike. Double tap is the panel's
  Converse: the bubble stays up saying "Listening…", each settled answer
  reopens the mic, and a second double tap, the bubble close, or
  "bye jawn" ends it. The panel (⤢) converse is mirrored the same way.

## A thinking bubble can no longer lock its own composer (build 1460, 2026-12-16)

- **Ask and the IME send key stay live while the Guide thinks.** The native
  bubble used to set a busy flag, disable Ask and swallow the IME action
  until the reply poll finished — and that poll only advanced while its
  `evaluateJavascript` callbacks kept firing, so a slow or stranded turn
  (a multi-step money lookup, a page reload) left "Thinking…" on screen
  with every way to ask again dead. Each send now carries a generation:
  a new question supersedes the thinking one (the page's chat sequence
  discards the old turn; the generation discards late native replies). A
  15s hint says the question can be replaced, and a 60s watchdog posted
  before any page work ends the turn gracefully and cancels the page
  turn's sequence, whatever callbacks never arrive. The native HTTP
  fallback also moved off the UI thread — it used to block there for up
  to 30s, freezing keyboard taps outright — and carries the previous
  exchange so follow-ups keep their context on that path.

## The overlay comes home and opens with a canned greeting (build 1433, 2026-12-15)

- **A displaced overlay returns to its ranked spots.** When an in-app window
  pushes the phone overlay off its spot, the overlay page remembers where it
  stood; every layout report then re-checks the ranked spots (#1 manual pin
  first, then the earned areas) and glides home to the first one that clears,
  including when the window closed entirely. The page's `{manual, areas}`
  spots report is now normalised into the ranked list the placement rules
  take. A drag or a number 1 pin cancels the return, as before.
- **Opening the speech bubble asks nobody anything.** The bubble opens with a
  canned greeting picked locally by the hour (mirroring the WebUI and GTK
  pools), instead of a fixed line; typed questions still run through the
  Guide exactly as before. Build 1433.

## A peer workspace opens in the app's own manager (build 1418, 2026-12-14)

- **A remote workspace stays in the app.** `JawnRemote.open(url)` starts
  `JawnWebViewActivity` with the peer's ticket URL, so a phone opens another
  house's Manager full-screen instead of handing the URL to the system browser.
  The manager page calls the bridge when present; an older install keeps the
  in-place fallback. Build 1418.

## The phone companion is a real overlay (build 1421, 2026-12-14)

- **Jawn floats in his own Android window.** `JawnCompanionOverlay` puts a
  small transparent `TYPE_APPLICATION_OVERLAY` WebView on the glass and loads
  the manager's `/manager/sound/wake/companion` page: the same rig, wardrobe,
  mood, character and active/calm/idle life as the page companion. The manager
  page stops drawing its own face while the window is up (`jawnosCompanionOverlay`),
  but keeps reporting its in-app windows and usual spots, so the overlay steps
  off a window with the desktop widget's own placement rules. It is draggable,
  remembers where it was left, and takes a touch only on the face. One tap
  opens a focusable speech bubble whose turn runs in the page's own Guide
  (model, context, actions) with the voice listener. A double tap starts the
  listener and draws the listening ring and badge; the full Guide conversation
  opens from the menu's Open WebUI row. A long press opens the same shared
  context menu the web and desktop Jawns read: status, surface, the number 1
  position, change outfit, listening, open and quit. The Desktop overlay row
  switches to this app overlay, not a bubble; WebUI Jawn returns to the page;
  Adaptive keeps the page's Jawn while the app is in front and shows this
  overlay whenever its window is not focused.
  Back closes the workspaces switcher before it walks history, so the phone's
  taskbar and dock are never trapped behind a panel. A
  screen off pauses the WebView; a Health change reaches it on a slow reading
  without a reload. The face's drag range is the whole display, not the area
  left after the system bars, so it reaches every edge. The speech bubble is
  now the WebUI's bubble natively: the same 300dp panel, line border, radius,
  shadow and tail placed beside or above/below the face, top-right open/close
  controls, person/reply chat bubbles, composer and Ask / More like
  this / Less often pills, with Ask beside the entry (build 1451). The listening view is the WebUI's top-right dot and
  pulsing ellipse ring with the orange, faster hearing state, no text badge.
  Opening the bubble leaves the face where he was left (build 1432 briefly
  brought face and bubble to the top of the glass for the keyboard).
  placeBubble hangs the bubble beside him, tail at his mouth; while the soft
  keyboard is up, IME window insets clamp the usable bottom to the keyboard's
  top, re-placing live on open/close, so the bubble rests just above the keys
  with the Ask entry tappable. Closing the bubble keeps the last exchange;
  reopening shows it again. Build 1447 / 0.118.449.

## The launcher mark is the cleaned flat J (build 1397, 2026-12-11)

- **Every density's glyph is regenerated from the house's cleaned desktop
  mark** (`jawnos/scripts/clean_splash_logo.py --android-icons`), into the
  exact bounding boxes the scanned icons used, so placement does not move:
  adaptive foregrounds, legacy black squares and their round masks all wear
  the same flat yellow J with no scan flecks or fringe. Build 1397.

## The tailnet key and server are committed before the start (build 1388, 2026-12-06)

- **A fresh join cannot race the service start.** `JawnWakeReceiver` (the adb
  broadcast), the Dashboard Join dialog, and
  `JawnTailnetController.setKey`/`setControlUrl` wrote the preference with
  `apply()` and started the service immediately; they now `commit()` first, so
  the Go backend reads the key and server from a completed write. Build 1388.

## The runtime pin check and the installer cannot swap at once (builds 1385-1386, 2026-12-06)

- **The installer waits for the start-time pin check.** `JawnInstaller` decided
  "the prefix is missing" from a window in which `JawnRuntime.sync` had renamed
  `files/usr` aside during a swap; it could then delete and reinstall the prefix
  under the running sync and leave no marker. It now awaits
  `JawnRuntime.awaitForStart` before the check.
- **A first-run install is verified before the live prefix moves.** `install`
  downloads and checks the archive first, unpacks into the staging prefix and
  swaps under the same update lock as `sync`. A failed download no longer
  removes the runtime.
- **An interrupted tree reset is repaired from the local `.git`.** A kill
  during `reset --hard` can leave `perl/` and `lib/` deleted while the tree
  still has its objects. `JawnFirstRun` now runs `git checkout -f HEAD -- .`
  before asking the network, so the next launch restores the tree offline.
  Build 1386.

## The embedded tailnet rides Tailscale 1.106.4 (build 1383, 2026-12-06)

- **One network event replaces the DNS/gateway pokes.** libtailscale 1.106.4
  removed `Libtailscale.onDNSConfigChanged` and `onGatewayChanged`, and the
  `AppContext.getPlatformDNSConfig` method they fed. `JawnTailnetService` now
  sends `Libtailscale.onAndroidNetworkChanged(interface, handle, gateway,
  dnsConfig)` from `applyUnderlying`, and `JawnTailnetNetwork.dnsConfig` builds
  the base resolver string from the physical link. Sending the event with an
  empty interface is also how the Go netmon clears stale routing when the
  physical network goes away. `tools/build_tailscale_aar.sh` clones the
  1.106.4 tag (and checks the built `shortStamp`), so a rebuild reproduces this
  AAR. Build 1383.

## A delivered message asks the house immediately (build 1380, 2026-12-02)

- **No more waiting for the timer.** The SMS_DELIVER receiver and both MMS
  download receivers call `JawnPhoneBridge.notifyHouse`, which asks the
  manager's `/manager/configure/sms_list_check` or `mms_list_check` route as
  soon as the message is in the store. The house files the row and pushes it
  to Chat; the utility job is only the fallback when the house cannot be
  reached.

## The MMS addresses are a list, not characters (build 1379, 2026-12-02)

- **The bridge passes `String[]`.** `JawnSms.mms` built `new Message(text,
  digits)`, and the library's single-string constructor split the address
  string into characters, so a self-send landed in a new system thread and a
  group could never be more than one. Split the house's space-separated list
  and pass the array: one number is one recipient, two are one group MMS.

## The inbound MMS receivers are in the app package (build 1378, 2026-12-02)

- **A WAP push no longer crashes the app.** `JawnMmsPush` and `JawnMmsReceiver`
  live in `com.jawnos.app`, but the manifest named `.JawnMmsPush` and
  `.JawnMmsReceiver`, which resolve to `com.jawnos.JawnMmsPush`; every inbound
  picture message threw `ClassNotFoundException` and killed the process. The
  manifest now names `.app.JawnMmsPush` and `.app.JawnMmsReceiver`.

  `reject` and manual-decline paths never post. Build 1301.

## Deltas round X+2 (who carries the call, and the screen at the ear)

- **Hold follows the screened call, not the audio route.**
  `JawnInCallService.audioState` now reads the call's own `Trip`: Hold is
  offered exactly when the reception flow answered the call (`trip.ivr`) and
  the gateway is still carrying it (`trip.gateway`). The route was never the
  right question - a screened call can read as the phone's route while the
  gateway holds the line, and an ordinary headset reads exactly like the
  gateway. `onGateway()` takes the same two facts. The note line says which of
  the three cases turned it off: no screened record, a call the house is not
  screening, or a screened call that is no longer on the gateway.
- **"Connect phone" is offered only while the gateway carries the call.**
  `Audio.connectOffered` is the same `trip.ivr && trip.gateway` test, and
  `connectPhone` now says "the call is already on this phone" instead of moving
  audio that is already home. On the in-call screen the button is hidden on a
  call the house never screened, and dimmed with `The call is already on this
  phone.` in the note line once the call is home. The Bluetooth control is the
  reverse move: taking the call home clears the gateway flag, stops hold music
  and cancels the gateway; handing it to the adapter the house named sets the
  flag again, so Hold and "Connect phone" come back. Another headset is not the
  gateway and does not set it.
- **The display goes dark at the ear.** `JawnInCallActivity` reads
  `Sensor.TYPE_PROXIMITY` (SENSOR_DELAY_UI) only while a call is up
  (`STATE_ACTIVE`/`DIALING`/`CONNECTING`; not while ringing), and holds a
  `PROXIMITY_SCREEN_OFF_WAKE_LOCK` plus a `PARTIAL_WAKE_LOCK` while the sensor
  reads near - the stock dialer pair, so the display sleeps against the face
  and the process still runs the 400 ms tick. `FLAG_KEEP_SCREEN_ON` is dropped
  for that window. Away from the face, and on call end or `onDestroy`, both
  locks are released, the sensor is unregistered and the flag comes back.
  `WAKE_LOCK` was already in the manifest; no permission was added. Build 1302.

## Deltas round X+3 (voicemail from the call screen)

- **The in-call screen can send a screened caller to the house's voicemail.**
  A `Voicemail` cell joins the call-up grid, under WebRTC/Hold, and shares
  Hold's shape: it posts `POST /manager/sco/voicemail` through
  `JawnPhoneBridge.scoVoicemail` (form-urlencoded `text`, the president cookie,
  the same 2 s connect / 6 s read timeouts as `scoHold`) from a worker thread,
  and it is enabled exactly when `Audio.gatewayCarried` - the same
  `trip.ivr && trip.gateway` test Hold uses. The gateway plays the greeting and
  records the message; the app never hangs up, moves no audio and leaves the
  gateway flag alone, so the call stays up as it was. A press on a call that is
  not on the gateway says why in the note line instead of posting. The reply
  paints the note line: `the caller is on the house voicemail - recording now`
  on `{ok:1}`, and `Voicemail: <the gateway's error>` on `{ok:0}` (no call up,
  already recording) - shown, not retried. A successful send also clears the
  screen's `holdOn`, because the gateway stops its music before the greeting.
  Build 1303.

## Deltas round X+4 (voicemail from the screening panel, and the toggle back)

- **The screening panel offers "Send to voicemail", not "Connect me".**
  `JawnScreenFace.Panel` no longer opens `/phone?connect=me`: the phone
  carrying a screened call must not connect the caller to itself. The
  full-width button now posts the same `POST /manager/sco/voicemail` the
  in-call screen's Voicemail control uses (`JawnPhoneBridge.scoVoicemail`,
  worker thread), and it follows the same rule - only a screened,
  gateway-carried call has one, computed from `JawnInCallService.audioState`
  on every repaint. The reply is painted in the panel's own note line
  (`the caller is on the house voicemail - recording now`, or the gateway's
  error) and outranks the transcript hint until the face goes; a successful
  send clears `holdOn` because the greeting replaces the music. The call is
  never hung up, and **Connect phone** and **Disconnect** are unchanged.
- **Connect phone is a toggle, so the in-call screen is never a dead end.**
  `JawnInCallService.connectPhone` still takes a gateway-carried call home
  (`JawnIvrAudio.restore` + `restoreAudio`, flags cleared, gateway cancelled,
  hold music off) and now hides the screening face with it. Called on a call
  that is already home, the same method runs `sendToGateway`: it re-applies
  the answer-time route (`routeCallToGateway`, so the named Hands-Free
  adapter, Telecom's Bluetooth route, the SCO link and its retries), sets the
  trip's `gateway` flag again with `setGatewayCarried(true)`, keeps hold music
  off, and raises `JawnScreenFace` again - Hold and Voicemail come back with
  it. With no Bluetooth device the call stays put and the note line says why.
  `Audio.connectWhy` now carries the state sentence in both directions, so
  the screen's one note line reads "The house gateway is carrying this call -
  Connect phone brings it home." or "The call is on this phone - Send to
  gateway hands it back to the house."; the control reads **Connect phone** on
  the gateway and **Send to gateway** once home, and it is never dimmed. Hold
  and Voicemail stay lit while the gateway carries and dim (with that line as
  the reason) only while the call is home. Build 1304.

## Deltas round X+5 (the screen tells the truth about who has the call)

- **Conference follows the call, not the route.** `Audio.conference` is read
  from Telecom's `Call.Details` on every repaint: merge or swap when the
  platform names the capability, a non-empty `getConferenceableCalls()` when it
  names a partner, and `CAPABILITY_SUPPORT_HOLD` on a call that is up (active,
  holding, connecting or dialing). Nothing in it looks at the gateway,
  `trip.gateway` or the audio route, so a call on the phone - the case where a
  conference usually starts - offers it. `Audio.swap` is carried alongside
  `merge`, and `joinConference` swaps only when swap is the capability it has;
  otherwise a call with no partner says `no second call to merge yet - answer
  or place one first` instead of a dead or wrongly-dispatched button.
- **Bluetooth is a route picker and never claims the house.** `toggleBluetooth`
  no longer calls `setGatewayCarried(true)`; a Bluetooth route is indistinguishable
  from any other headset, so the control moves the audio, then reads the route
  back after 600 ms and paints `audio on <name>`, `Bluetooth: Telecom would not
  move the audio` (or `... (the house gateway is not connected)`). Moving off
  Bluetooth still brings the call home, clears the trip's gateway flag, stops
  hold music and cancels the gateway. Only **Send to gateway** establishes
  carriage.
- **Send to gateway proves the move before it lights Hold.** `sendToGateway`
  applies `routeCallToGateway()`, polls `CallAudioState` for up to 4 s until
  Telecom's route is Bluetooth on the exact adapter the house named (address
  from `JawnIvrAudio.gateway`, falling back to `AudioManager`'s communication
  device when Telecom names none), then probes the house with the new
  `JawnPhoneBridge.scoState` (`GET /manager/sco/status`, reading `state`/`flow`;
  carrying is `state == in_call`). Only `answered && carrying` sets the trip
  flag and raises the screening face. A gateway that does not answer, or answers
  with any other state, leaves the flag false, says
  `the gateway did not answer - the call stays on this phone` (or the state it
  did report) and brings the audio home instead of leaving the caller on a
  silent link.
- **Voicemail's reply is surfaced verbatim, including how the request failed.**
  `JawnPhoneBridge.scoVoicemail` returns a typed `ScoReply` (`body` + `failure`)
  instead of a bare string: a non-200 body is read too, because the gateway can
  put its refusal there. `JawnInCallService.voicemailResult` paints
  `Voicemail: <the gateway's error>` for `{ok:0,error}`, the success sentence
  for `{ok:1}`, `the gateway's reply could not be read as JSON (<why>)` for a
  body that is not JSON, `the house refused it without saying why (<status>)`
  for a JSON answer that names no error, and `the house did not answer
  (timeout)` / `the house answered <code>` when the request itself failed. Both
  the in-call screen and the screening panel use it. `Audio.voicemailOffered` is
  exactly `screened && trip.gateway` - the same rule as Hold - and enables the
  button there and on the panel. Build 1305.

### Round X+5, second pass (same three rules, two sharpenings)

- **Conference reads Telecom's capability report for the call.** Android keeps
  it on `Call.Details` (`CAPABILITY_MERGE_CONFERENCE` / `..._SWAP_CONFERENCE`;
  `Call` has no `can()` on this SDK), so `Audio.merge`/`swap` come from
  `details.can(...)` - the report `Call.can()` is named for. It is taken from
  one `current` snapshot and never consults the audio route or `trip.gateway`,
  so a call on the phone offers conference exactly when the platform allows it.
- **The voicemail note names the half that failed.** An unreadable body says
  `could not be read as JSON`, a JSON refusal with no `error` says so, and both
  carry the request's own status (`the house answered <code>`) when there was
  one. A `{ok:0,error}` still surfaces the gateway's words unchanged. Nothing
  is retried. Build 1307.

- **The tailnet control URL is an admin field, not a build constant.** The
  dashboard's Tailnet card stores `control_url` in the `jawn_tailnet` prefs;
  the service refuses to start without an `https://` URL and reports
  `needs_server`. The adb provisioning broadcast also accepts `control_url`.
  Build 1309.

- **The Gate fallback re-arms after a real manager load.** `JawnWebViewActivity`
  kept `gateFallback` set for the life of the activity after the first ticket
  handover, so the next lapsed session (the cookieless first request a woken
  WebView sends) went straight to the splash, with Try again as the only way
  out. A manager page that is not the Gate now clears the flag, so every lapse
  gets its own ticket handover and the splash stays the escape hatch for a
  ticket that can no longer sign in. Build 1310.

## Deltas round X+6 (the house's Silence is king)

- **One native authority, every audio path secondary.** `JawnSilence` keeps the
  state and the pre-silence snapshot in SharedPreferences. While it is on, every
  audio stream except `STREAM_VOICE_CALL` is at zero, the ringer is silent, and
  the interruption filter is `none` when the app holds DND access. The call
  stream is deliberately untouched: it is the Hands-Free link the receptionist's
  IVR travels on. `JawnApplication` attaches and re-applies at every process
  start, so a restart or an APK update cannot quietly undo it.
- **The page pushes the state, and the last state survives a closed page.**
  `JawnPhoneBridge.setFacts` reads `silence` (top level or under `ivr`) and
  applies it; `window.JawnPhone.setSilence` is the immediate path the manager's
  `silence.js` uses on a change, so a phone does not wait for the five-minute
  sync. The facts now carry `routes` as well as `silence`, and a change refreshes
  the phone facts at once.
- **No page needs to be open, in either direction.** The manager's alarm pass
  reconciles the house against the open silent appointment and calls the device
  bridge's `silence.set` (`DeviceService`). That method is the off switch as much
  as the on switch: while no appointment owns the house the pass keeps telling
  the phone off (throttled to once a minute), so a missed push or a cold start
  cannot leave the phone applying a stale silence snapshot forever. Build 1313.
- **Alarm, timer, media, speech and notification are gated.**
  `JawnClockSound.play` returns before creating a player, never raises the alarm
  stream, and re-asserts silence after restoring a stream;
  `DeviceService.media` and `speech` answer `{silent:true}` without starting a
  player or the TTS engine; `notificationPost`, `JawnNotifyReceiver`, and the
  alarm notifier use the quiet channel/path and no vibration. An alarm still
  draws its face and card; it just cannot make a sound.
- **The manager's volume directive is not above silence.** `DeviceService.volume`
  ignores a write to any stream but the call stream while the house is quiet.
  `JawnSilence.enter` stops the app's own clip and speech players, and a stopped
  alarm cannot restore a raised stream past the re-assert.
- **Calls route to the receptionist, whoever is calling.**
  `JawnPhoneBridge.ivrFlowFor` answers `ivr` before numbers or relationships, and
  `ivrEnabled` is true while silence is on, so `JawnInCallService` screens the
  call and routes it to the gateway. A gateway that is not there still leaves the
  call silent rather than ringing through. Build 1311.

## Deltas round X+7 (the alarm face is the overlay's, and a skipped day stays skipped)

- **The alarm face no longer depends on USE_FULL_SCREEN_INTENT.**
  `JawnClockNotifier` uses `Settings.canDrawOverlays` as the durable grant:
  Android 14+ resets the full-screen-intent special access on every APK update
  for a sideloaded build (the "alarms over lock screen" permission that had to
  be switched on again each time), while the overlay app-op persists. The
  overlay is also the background-activity-start exemption that lets the face
  open while the screen is on and unlocked, which a full-screen intent does not
  do. When the overlay is missing the ring notification offers it; the
  full-screen intent stays a logged bonus.
- **The face is asked for in every screen state.** `showAlarmFace` replaces
  `startOverLockScreen` and starts `JawnClockAlarmActivity` without the old
  "locked or asleep only" condition, so an alarm during ordinary use comes to
  the front instead of waiting in the notification drawer.
- **A queued wake is checked against the schedule before it rings.**
  `JawnClockReceiver.staleWake` compares the exact-alarm wake's `at`/`uuid`
  with `clock_alarm.json`, which jawn rewrites whenever the next alarm moves.
  A Skip, Dismiss, edit or another machine's change leaves the armed wake in
  AlarmManager; the stale one is now ignored, so a skipped day cannot still
  sound. The half-hour notice gets the same check.
- **Skip requests are queued.** `skipToday` writes one `clock_skip.d/<id>.json`
  per tap (renamed from `.tmp`) as well as the legacy `clock_skip.json`, so two
  Skips a moment apart cannot overwrite each other.
- **Exact alarms degrade, never vanish.** `JawnClockAlarm.setWake` checks
  `canScheduleExactAlarms()` on Android 12+ and falls back to
  `setAndAllowWhileIdle` (late but doze-surviving) instead of failing to arm.
  The permissions screen names overlay as the alarm grant, adds the
  "Alarms & reminders" page, and marks the full-screen intent optional.
- **One permission prompt per update.** `JawnDashboardActivity` compares the
  installed versionCode with `audited_version_code`; if the overlay or
  notifications were lost in an update it opens the grant screen once for that
  version. Build 1314.

## Deltas round X+8 (the alarm stays until it is answered)

- **A ring is answered, or stops after five minutes.** `clock_alarm_ring_length`
  is 300000 in jawn, so the alarm worker keeps the ring and its card that long
  and then clears both; the phone honours the guard it is sent. Dismiss or
  Snooze still ends it at once, and `JawnClockSound` records `ringing` for the
  face and closes that face when the local guard runs out.
- **Home cannot hide the ringing face.** `JawnClockAlarmActivity.reassertFace`
  asks for the screen back from `onUserLeaveHint` and `onStop` while the sound
  is still ringing and the display is interactive. The re-show carries the full
  ring payload and a `resume=1` extra, so `onNewIntent` keeps the math problem
  and an answer already given; a rebuilt face still knows its alarm.
- **Volume down is a snooze.** The activity consumes `KEYCODE_VOLUME_DOWN` and
  calls the same `snooze()` the tap does, including the math/NFC gate, so the
  key cannot walk around a gate.
- **The sound stops when the house says so, even if the broadcast was lost.**
  While an alarm plays, `JawnClockSound` polls `~/.president/clock_rings.json`
  every two seconds and stops when this alarm is marked stopped (the record
  must carry `stopped >= started`; an absent record is not a stop). This is the
  safety net for a frozen or missed `JAWN_CLOCK_DISMISSED`.
- **A dismiss cannot re-arm the moment that just ended.** `ACTION_DISMISSED`
  reads `clock_alarm.json` and only re-arms a schedule more than a minute in
  the future; otherwise it cancels the pending wake and lets `ACTION_SYNC`
  bring the real next alarm.

## Deltas round X+9 (the ring keeps its sound, and an alarm buzzes)

- **The ring no longer silences itself.** `JawnClockSound.play` started the
  ring-record watcher before it created the main-thread `Handler` the watcher
  posts through, so every real ring (loop + uuid) threw a
  `NullPointerException`, was caught as a failed play, and called `stop()`:
  the face showed and the alarm was mute. The handler now exists before the
  watcher, the ramp or the guard starts, and `startWatch` makes one if it is
  ever called without it.
- **An alarm buzzes while it rings.** `startVibration` runs a repeating
  `USAGE_ALARM` waveform until `stop()`. A silent ringer suppresses the
  notification channel's vibration, and a routed-away audio stream can hide
  the sound, so the haptic is the alarm's own backstop. It is cancelled with
  the sound: Dismiss, Snooze, the guard, or the house's ring record.

## Deltas round X+10 (the phone's own low-latency audio path)

- **Studio can open the phone's native stream, and the page is told what it
  was granted.** `window.JawnAudioOboe` (`JawnAudioOboe.java`, registered in
  `JawnWebViewActivity`) is a thin JNI bridge to
  `app/src/main/cpp/JawnAudioOboe.cpp`. The native half opens an Oboe duplex
  at 48 kHz with `PerformanceMode::LowLatency`, an `Unprocessed` input preset
  and `Exclusive` sharing falling back to `Shared` per stream, then reports
  `getSharingMode()`, `getPerformanceMode()`, the sample rate, frames per
  burst, buffer size in frames, xrun count, the granted input/output channel
  counts and a running frame count as JSON. Oboe no longer exposes
  `Direction::FullDuplex`, so the duplex is its own recipe, followed here: an
  input stream read from the output stream's data callback, the input drained
  once at start, and a fixed input buffer allocated before the stream runs -
  no allocation or lock in the callback. The monitoring path applies the
  page's gain and nothing else; there is no audio policy in Java.
- **The microphone grant is the only permission step.** `start` asks for
  `RECORD_AUDIO` once through the activity when it is missing and answers
  `waiting:true`; the request resumes when the prompt is answered, and the
  page reads the outcome from `stats()`. A navigation or `onDestroy` stops the
  stream, so no page inherits a live microphone. `usb.host` is declared
  optional, because a class-compliant interface arrives through Android's
  audio HAL; the app never claims the device itself, so there is no USB
  permission prompt.
- **Oboe 1.11.0 arrives through prefab.** `com.google.oboe:oboe` in
  `app/build.gradle`, `prefab true`, `externalNativeBuild` at
  `src/main/cpp/CMakeLists.txt` with CMake 3.22.1, and the existing
  arm64-v8a-only `abiFilters` unchanged. The slice is monitoring and reporting
  only: no take is written to disk yet, and audio focus is not requested.
  Build 1333.
- **The monitor follows the media stream.** `window.JawnAudioOboe.volume('70')`
  reads or sets `STREAM_MUSIC`, and a 250 ms watch copies that level into the
  native stream. An exclusive (MMAP) output bypasses the system mixer, so the
  callback multiplies by the level itself; a shared stream already gets it from
  the mixer, and `stats()` says which path with `systemVolume` and
  `systemVolumeApplied`. The page's monitoring gain stays separate. Build 1335.

## Deltas round X+11 (each app's notice stands on its own)

- **A notice's app names its channel, group and icon.** `JawnNotify.java` maps
  the `app` jawn already sends (`mailbox`, `clock`, `market`, ...) to a channel
  named for the app ("Mail"), a group key (`jawn:mailbox`) and one of the new
  monochrome `ic_notify_*` drawables (`ic_notify_mail`, `ic_notify_clock`, ...),
  with `ic_new_session` as the house fallback. `DeviceService.notificationPost`
  and the `JawnNotifyReceiver` fallback both use it, so mail no longer shares
  the automatic JawnOS bundle and no longer wears the house mark in the status
  bar. Android still attributes the posting package, so the header and badge
  remain JawnOS.
- **A second waiting notice gets an app-named header.** `JawnNotify` posts a
  group summary titled with the app ("Mail" with "New notifications") while two or more of its
  notices are waiting; with one it removes the summary so the notice shows on
  its own. A dismissed notice carries a delete intent that prunes a summary
  left without children, and `notification.remove` prunes too. The per-app
  channels are new ids, so a person's existing `jawn_notifications` sound and
  importance apply to app-less notices only: the app channels start at their
  defaults and are theirs to tune.
- **Home tiles wear the count.** `JawnHomeActivity` reads the live notices per
  app from the house's own `notifications` table (read-only, the same rows the
  taskbar clears) and badges the JawnOS row. An app with notices that the start
  menu does not list gets its own tile, so an appointment app's start/stop
  stands with its own count, and the tile wears the newest notice's picture
  when it has one (read straight from the house's public tree). A shared stock
  picture or a sealed photo falls back to a distinct colour and initials, so
  every appointment app still has its own tile.
- **A sealed photo reaches the notification, not the disk.** `Notify.pm`
  decrypts the app's sealed `main_image` in memory (openssl with the passphrase
  in the environment, then magick through a pipe) and carries the JPEG to the
  app as `large_icon_b64`; `DeviceService.notificationPost` decodes it for the
  notification's large icon. The `.enc` stays sealed on disk: no `.thumbs`
  entry and no temporary output are written. Build 1349.

## The IVR order follows the gateways' beacons (build 1489, 2026-12-16)

- **`ivrCandidatesByBeacon`.** Before the answer-time loop, a screened call
  runs one 1.2 s BLE scan for the candidates' adapter names
  (`jawnos-table`, `jawnos-vivotop`). A candidate whose advertisement is seen
  is tried before one that is not, strongest RSSI first; an unseen candidate
  keeps its place in the house's order after the seen ones. This is the
  advertisement RSSI, not the connected Hands-Free link's (the connection's
  channel and power control read about 20 dB differently on the same watch),
  and the scan is skipped for the older single machine. If Bluetooth or the
  scan permission is unavailable, the house's order stands.
  `JawnPhoneBridge.orderByRssi` is the pure ordering rule;
  `JawnPhoneBridgeBeaconTest` covers it. Build 1489.

## Deltas round X+12 (the ranked IVR list)

- **A screened call is answered on the first gateway that is ready.**
  `JawnPhoneBridge.Gateway`, `ivrGateways()` and `ivrCandidates()` read the
  house's `phone.ivr_machines` list in its saved order; an absent list keeps the
  older single `ivr_machine`/`ivr_bluetooth` pair. `JawnInCallService.screenWhenGatewayReady`
  tries each enabled candidate in turn: it must be online and advertising the
  crew's `ivr` ability, be paired with this phone with its Hands-Free link open,
  and answer the status probe. The first that does is recorded on the trip
  (`gatewayMachine`/`gatewayBluetooth`), named the caller's flow, answered and
  routed. If none is ready the call rings through and the normal screen shows -
  it is never answered into silence. An older house that names no machine keeps
  its old behaviour: it is answered on its Bluetooth adapter alone, with no live
  probe, so a gateway the old code never armed cannot start ringing calls
  through. Build 1351.
- **Every gateway request names the machine.** `scoFlow`, `scoStatus`,
  `scoState`, `scoHold`, `scoVoicemail`, `scoRtc` and `cancelGateway` carry the
  chosen signatorial, so the screening face, hold, the WebRTC bridge, voicemail
  and the hand-back ask the machine that answered rather than the house's older
  default. The call record carries `gateway`, and the page posts it to
  `/manager/phone/call`, so the transcript is filed from that machine's live
  status; a local `.jsonl` is read only when the gateway is this machine.

## Deltas round X+13 (silence rings a call through without a sound)

- **A screened call no gateway can take still rings through silently.**
  `JawnSilence.quietRing(Context)` re-applies the live silence under the same
  lock as `set()`/`reassert()` - every stream but the call at zero, the ringer
  silent, and the interruption filter `none` when DND access is held, which is
  also what stops the call's vibration - at the moment the call is left
  ringing, so a ringer or a volume restored elsewhere in the meantime cannot
  make it audible or shake the phone. It acts only while silence is on, never
  turns it on, never touches `STREAM_VOICE_CALL`, and returns whether it acted.
  `JawnInCallService.screenWhenGatewayReady` calls it in the no-candidate
  branch, before `showScreen()`, and logs
  `ivr: no gateway can answer; ringing through silently` only when it acted:
  with silence off the ring path is unchanged. Build 1352.

## Deltas round X+14 (the Studio take's Rust Oboe engine)

- **The Rust engine reaches Java through a shim, not JNI symbols.**
  `engine/src/oboe_device.rs` exports a plain C ABI
  (`jawn_audio_start/stop/status/free`), so `app/src/main/java/com/jawnos/app/JawnAudioEngine.java`
  cannot bind to it with `native` methods. The new
  `app/src/main/cpp/JawnAudioEngineJni.cpp` is compiled into the existing
  `libjawnaudio.so` (the library `JawnAudioOboe` already loads), `dlopen()`s
  `libjawn_audio.so`, resolves the four functions with `dlsym`, and exports
  `Java_com_jawnos_app_JawnAudioEngine_*`. `JawnAudioEngine` therefore loads
  `jawnaudio` (the shim), never `jawn_audio`, and a build missing either
  library answers `{"ok":0,"error":...}` instead of throwing. The engine ABI
  and its default (no-C++) feature set are untouched.
- **A take survives the page.** `app/src/main/java/com/jawnos/app/JawnAudioService.java`
  is the process anchor: a foreground service typed
  `microphone|connectedDevice` that starts the Rust take, holds a
  `PARTIAL_WAKE_LOCK` (released in `onDestroy`) and closes the WAV by stopping
  the engine, which joins its worker. `RECORD_AUDIO` is checked before the
  microphone type is claimed; without it the service refuses with a sentence
  and never goes foreground. Capture alone needs no audio focus, so there is
  no `AudioFocusRequest`; the monitoring half will add one. The manifest entry
  is `.app.JawnAudioService`, `exported=false`, `stopWithTask=false`.
- **The Rust library is staged, never built by Gradle.**
  `perl scripts/build_engine.pl --android --out-dir .../app/src/main/jniLibs`
  writes `app/src/main/jniLibs/arm64-v8a/libjawn_audio.so` (gitignored);
  Gradle's default `jniLibs` source set packages it beside `libjawnaudio.so`.
  `app/build.gradle` keeps `useLegacyPackaging true` and gains only a comment:
  no cargo task, no linked dependency on the Rust library. Build 1353.
- **The local embedding server is staged the same way.**
  `~/jawnos/releases/native-bins/arm64-v8a/libbin_llama.so` (a static
  llama.cpp `llama-server`) is packed with the other runtime bins, and
  `runtime-bins.txt` links `bin/llama-server` to it. No Gradle task builds it;
  `scripts/app_build.pl` copies the manifest. Build 1405.

## Deltas round X+15 (the native take's page bridge)

- **The page can start, watch and stop a native take.**
  `app/src/main/java/com/jawnos/app/JawnAudioEngineBridge.java` is
  `window.JawnAudioEngine`: `load()` reports whether the engine is in the
  build plus its backends JSON and best-effort writes that JSON to
  `/sdcard/Download/jawnos-native-backends.json`; `start(deviceId, seconds,
  out)` parses the page's strings defensively (falling back to the HAL's input
  and 600 s) and hands them to `JawnAudioService`; `stop()` joins the engine,
  returns its final report, then tears the service down; `status()`,
  `devices()` (every input, USB flagged) and `backends()` answer the engine's
  own JSON. A missing library or a bad argument is `{"ok":0,"error":...}`,
  never an exception in the page.
- **The backends report is an optional JNI symbol.**
  `JawnAudioEngineJni.cpp` adds `jawn_audio_backends` to its `dlopen`ed
  engine, outside the required-symbol check: an older `libjawn_audio.so`
  still answers `start`/`stop`/`status`, and `nativeBackends` says
  `this engine build has no backends report` instead of failing to load.
  `JawnAudioEngine.backends()` follows the same fail-closed rule as the rest.
- **A take leaves its report beside the WAV.**
  `JawnAudioService.endTake()` writes the final JSON to `<take>.json` with a
  `FileWriter` before it clears the path, so the build gate can pull the
  report over adb without the page. The manifest entry and `exported=false`
  are unchanged.
- **The control is injected, not baked into Studio.**
  `JawnWebViewActivity` registers the bridge beside `JawnAudioOboe` and, from
  the existing `onPageFinished`/`evaluateJavascript` path (no second
  `WebViewClient`), puts a small bottom-right panel on `/manager/studio`: an
  input picker (USB marked), a seconds field, Start/Stop and a status line.
  It is idempotent, guarded by pathname and bridge presence, labels itself
  through `window.jawnosT` when available, and prints the backends JSON and
  the final report (`sharing`, `performance`, `rate`, `frames`, `buffer`,
  `xruns`, `frames_captured`, `peak`, `take`). It polls `status()` every
  second and calls `stop()` exactly once when the take ends or fails.
- **Only null means "no WAV".** `JawnAudioEngine.start` now passes `out`
  through unchanged; the engine treats a null pointer as "no WAV", so the
  previous empty-string substitution was a path, not silence. Build 1354.

## Deltas round X+16 (the native take reaches the real Studio window)

- **The engine's C++ runtime is promoted before it is opened.**
  `JawnAudioEngineJni.cpp` `engine()` preloads `libc++_shared.so` with
  `RTLD_NOW | RTLD_GLOBAL` (logging, not failing, if it is absent) before
  `dlopen("libjawn_audio.so")`. The Rust cdylib statically links Oboe's C++
  and leaves `__cxa_pure_virtual`, `_Znwm`, `__cxa_throw` and the rest
  undefined; `System.loadLibrary` had loaded the STL outside the global lookup
  scope, so the engine's `dlopen` failed with
  `cannot locate symbol "__cxa_pure_virtual"`. The optional
  `jawn_audio_backends` handling is unchanged.
- **The panel follows the Studio window, not a URL.** The manager serves
  `/manager/studio` as the window JSON (`{"html":...}`), so the panel now
  returns on that route and on `/manager/studio/…`, and instead runs on the
  manager shell. A `MutationObserver` watches for `#studio` (or
  `.window[data-app="studio"]`) and shows the fixed panel only while that
  window is visible, hiding it when it goes away. The idempotent guard and the
  take timer are unchanged; a take keeps running while the panel is hidden.
- **The gate always gets a backends file.** `JawnAudioEngineBridge.load()`
  writes the error JSON to `/sdcard/Download/jawnos-native-backends.json` when
  even the shim is missing, not only when the engine loads. Build 1355.

## Deltas round X+17 (the engine carries its own C++ runtime)

- **The Android engine links libc++_shared.** The 1355 global preload was not
  enough: Android does not promote an already-loaded STL into the global
  lookup scope, so `dlopen("libjawn_audio.so")` still failed on
  `__cxa_pure_virtual`. `scripts/build_engine.pl --android` in the jawnos tree
  now sets `CARGO_ENCODED_RUSTFLAGS` with `-Wl,--no-as-needed -lc++_shared`, so
  the rebuilt cdylib lists `libc++_shared.so` in `NEEDED` and resolves its C++
  symbols from its own dependency graph. `t/428-oboe-backend.t` pins both
  flags. The staged arm64 library keeps `jawn_audio_backends`, and the shim's
  global preload stays as a harmless best-effort guard. Build 1356.

## Deltas round X+18 (the take's Channel plan and the fixture)

- **A take can run one Channel.** `JawnAudioEngine.startPlan(deviceId,
  seconds, out, plan)` calls the engine's additive `jawn_audio_start_plan`;
  `fixturePlan()` returns the engine's own `jawn_audio_fixture_plan` bytes.
  A null/empty plan is the unchanged raw path, and the JNI shim resolves both
  symbols as optional so an older engine still starts a raw take.
  `JawnAudioService` carries `EXTRA_PLAN`; the four-argument `start` delegates
  with an empty plan.
- **The native panel can choose the strip.** *Take through* offers *Raw (no
  strip)* and *Tone + delay fixture*; the fixture option is disabled with a
  sentence when the engine does not carry the plan. The status block lists the
  report's `plan`, so the sidecar says `tone+delay` when the fixture ran.
  Build 1358.

## Deltas round X+19 (the round-trip probe reaches the panel)

- **The duplex probe is exported and reaches the page.**
  `JawnAudioEngine.roundTrip(deviceIn, deviceOut)` calls the engine's additive
  `jawn_audio_roundtrip`; the JNI shim resolves it as optional like
  `jawn_audio_backends`, so an older engine answers a sentence instead of
  failing to load. Device ids below zero mean the HAL's default.
- **The probe runs off the WebView's thread.**
  `JawnAudioEngineBridge.roundtrip()` starts a daemon worker thread and returns
  the started sentence; `roundtripStatus()` is polled until the engine's report
  replaces it. The bridge also writes the result to
  `/sdcard/Download/jawnos-native-roundtrip-<stamp>.json` (best effort) and
  adds its `file` key to the returned JSON.
- **The panel has a Round trip section.** `outputs()` lists
  `AudioManager.GET_DEVICES_OUTPUTS` with USB outputs flagged, beside the
  existing `devices()` inputs. *Round trip input*, *Round trip output*,
  *Measure round trip* and a result line show `round_trip_ms` /
  `round_trip_frames`, both granted sharing/performance modes, buffers, xruns
  and both device ids, so the result names what produced it. Build 1359.

## Deltas round X+20 (the direct-USB P0 gate)

- **A Java-only probe asks whether the app can own the UM2.** `JawnUsbProbe`
  (`probe()` / `status()`) finds vendor `0x08bb` / product `0x2902` (falling
  back to any attached device with a `USB_CLASS_AUDIO` interface), asks for USB
  permission through a dynamic, `RECEIVER_NOT_EXPORTED` receiver and a
  package-scoped `FLAG_IMMUTABLE` `PendingIntent`, then opens the device. It
  force-claims each AudioControl and AudioStreaming interface
  (`claimInterface(iface, true)` - the `USBDEVFS_DISCONNECT_CLAIM` that must
  detach `snd-usb-audio` / the Android USB audio HAL), selects every
  isochronous alternate setting >= 1 with `setInterface`, and sends the UAC1
  48000 Hz `SET_CUR` / `GET_CUR` SAMPLING_FREQ_CONTROL to each isochronous
  endpoint, with the interface recipient as the fallback. Every claim is
  released and the connection closed in `finally`, so the tablet's own audio
  returns.
- **The result is a file the gate can read.** The probe writes
  `/sdcard/Download/jawnos-usb-probe-<yyyyMMdd-HHmmss>.json` with `ok`, `state`,
  `device`, `permission`, `interfaces`, `claims`, `alt_sets`, `set_cur`,
  `get_cur`, `released` and `errors`; `ok` is true only when a force-claim and
  a 48000 `GET_CUR` both succeeded. It is a claim/alt/control gate, not an
  audio path: `UsbRequest` cannot queue the UM2's isochronous transfers.
- **The bridge and the Studio panel carry it.**
  `JawnAudioEngineBridge.usbProbe()` / `usbProbeStatus()` back a USB probe
  section below Round trip in the injected panel; the button starts the probe
  and its result line polls while the permission dialog is up. `androidx.core`
  moves to 1.13.1 for
  `ContextCompat.registerReceiver(..., RECEIVER_NOT_EXPORTED)`. Build 1361.

## Deltas round X+21 (the rate control at the 48 kHz alt)

- **The probe selects one alternate, not the last one enumerated.** The P0 run
  walked every AudioStreaming alt and left OUT alt 6 / IN alt 18 active; the
  UAC1 rate request was refused there (`SET_CUR -1`; OUT read 32000 Hz, IN read
  a shifted 12,288,000). `JawnUsbProbe` now picks the alt whose isochronous
  endpoint carries the 48 kHz / 16-bit / 2-channel packet - 192 bytes out, 196
  in on the UM2's full-speed 1 ms frame, i.e. alt 1 on both interfaces - calls
  `setInterface` once, and leaves it active. `selected` records each streaming
  interface's chosen alt and endpoint addresses.
- **Three ordered attempts, raw bytes kept.** At that alt the probe runs, per
  isochronous endpoint: the endpoint recipient (`0x22` SET_CUR / `0xA2`
  GET_CUR, `wIndex` = endpoint), then the interface recipient (`0x21`/`0xA1`,
  `wIndex` = interface id), then the alt-0 endpoint fallback (switching the
  interface back to alt 0 and restoring the chosen alt afterwards). Every
  attempt lands in `rate_attempts` with its alt, recipient, SET_CUR return,
  GET_CUR return and the raw 3 bytes as hex - `hz` alone was ambiguous.
  `ok` is true when a claim held and any GET_CUR decodes to 48000; the old
  `set_cur` / `get_cur` arrays carry the same rows. Build 1362.

## Deltas round X+22 (the USB take is anchored)

- **The take now has a foreground service and a wake lock.** A direct-USB take
  keeps a `UsbDeviceConnection` and hands its fd to the Rust engine, but the
  process could be backgrounded or the screen could sleep and end it.
  `JawnUsbAudioService` starts foreground with
  `microphone|connectedDevice` (falling back to `connectedDevice` alone when
  RECORD_AUDIO is missing, so a USB-only take still anchors), holds a
  `PARTIAL_WAKE_LOCK`, and offers the same Stop action as the HAL take. It
  never touches `JawnAudioEngine` itself.
- **A separate service, not a USB mode** in `JawnAudioService`: the HAL
  service's `onDestroy` stops the engine and owns the HAL take's fields, so
  merging the two would make every lifecycle branch mode-dependent. With two
  services, each take's teardown is isolated; `JawnAudioService.onDestroy`
  now skips its engine stop when the USB holder is live.
- **One holder, one connection.** `JawnUsbAudio.shared(Context)` is the
  process-wide singleton; both `JawnAudioEngineBridge` and the anchor service
  reach it, so the service can never open a second connection. The open path
  is unchanged: permission → open → force-claim → alt selection → `usbStart`;
  stop is still engine-first (`JawnAudioEngine.stop()` then release/close).
  A setup that fails before holding drops the anchor (re-checked briefly so
  it cannot race a take that starts in the same instant).
- **The panel summary** now also shows `underruns_out_start`, `monitor_ms` and
  `out_rate` from the engine's new report keys; the raw JSON is unchanged.

## Deltas round X+23 (the USB take is first, and its deadline finalizes)

- **The direct-USB take is the first thing in the panel.** The section order is
  now: *Studio audio* (main) → *USB take (direct)* → *Native take (Android
  audio)* → Round trip → USB probe → HAL status. The HAL block gains the hint
  "Uses Android's audio path, not the UM2 direct path." This is the fix for a
  session that started the HAL take three times because the USB Start sat below
  the fold.
- **The USB section names the device.** A line `id="jawn_usb_take_device"` and a
  small Refresh button show the attached USB audio device (vendor/product and
  whether USB permission is granted) or "no USB audio input is attached". It is
  fed by `JawnUsbAudio.describe()` / `JawnAudioEngineBridge.usbAudioDevice()`,
  which enumerate exactly as `findDevice()` does (an AudioStreaming interface
  with an isochronous IN endpoint) and open/claim nothing.
- **The HAL input list re-enumerates on appearance.** `syncPanel` detects the
  hidden→visible transition of the Studio window and refills the HAL input
  select (preserving the chosen id), so a device plugged after page load
  appears. The USB device line is refreshed at the same moment.
- **A take that reaches its `seconds` deadline now finalizes.** While a take is
  held, a worker (`jawn-usb-expiry`) polls the engine status every 500 ms. When
  the status is a final report (no `state`, or any state other than
  started/detecting/opening/requesting), it runs the same release/close/report
  path as a user stop, then drops the foreground anchor. A one-shot `finalized`
  flag claimed under the existing locks makes a Stop tap at the same instant
  return the first finalizer's report instead of finalizing twice. The
  engine-first order on a user stop is unchanged.

## Deltas round X+24 (USB monitor depth and the direct round trip)

- **The engine's two new entry points reach Java and the panel.**
  `JawnAudioEngine.usbDepth(...)` / `roundTripUsb(...)` wrap
  `jawn_audio_set_usb_depth` and `jawn_audio_roundtrip_usb`; the JNI shim
  resolves both with `dlsym` as optional, so an older engine still loads and
  answers a sentence. The JS bridge exposes `usbDepth(...)` for the panel.
- **The USB probe now measures the direct round trip.** After the existing
  `usb_iso` gate, `JawnUsbProbe` picks the first chosen isochronous OUT and IN
  endpoints (from the chosen alts, never a hardcoded number), calls
  `roundTripUsb(..., 1500)` on the open connection's fd, and stores the parsed
  JSON under `usb_roundtrip`. No OUT endpoint is
  `{"ok":false,"error":"no isochronous audio output on the chosen alt"}`. It
  needs a patch cable OUT→IN; failures stay in the report and never abort it.
- **"USB take (direct)" gets a monitor buffer.** A `Monitor buffer (ms)` select
  (`jawn_usb_take_buffer`, 8/4/2/1, default 8) sets the depth immediately before
  `usbTake`: `inPackets = outPackets = ms`, `outUrbs = 1`,
  `inUrbs = clamp(round(32/ms), 1, 8)` — so 8→4×8, 4→8×4, 2→8×2, 1→8×1. A
  refusal is printed in the result line and the take does not start. The take
  summary also shows `in_delivery_ms` beside `monitor_ms`.

## Deltas round X+25 (the monitor pacing fields)

- **The take summary shows the monitor's headroom.** `describeUsbTake` adds
  `fill_max` (`monitor_fill_max_ms`) and `fifo` (`high_water_ms`) beside
  `monitor_ms`/`in_delivery_ms`/`underruns_out_start`/`out_rate`; the raw JSON
  is unchanged. Engine v0.1.3846 carries the pacing fix; the APK stages that
  `.so`.

## Deltas round X+26 (OUT has a two-URB floor)

- **The monitor label is the true runway.** The engine clamps OUT URBs to 2, so
  the panel now sends `outUrbs=2`, `outPackets=max(1,round(ms/2))`: 8 ms →
  in 4×8 / out 2×4, 4 → 8×4 / 2×2, 2 → 8×2 / 2×1. The 1 ms option is gone
  (the floor is 2 ms); `monitor_ms` in the report is authoritative. `inPackets`
  stays `ms`, `inUrbs` stays `clamp(round(32/ms),1,8)`.
- **The summary shows the send side.** `sent` (`out_ms`) and `lag`
  (`out_lag_ms`) join `monitor_ms`/`in_delivery_ms`/`fill_max`/`fifo`/
  `underruns_out_start`/`out_rate`; raw JSON unchanged.

## Deltas round X+27 (the keyboard's own recogniser)

- **The input method is given `window.JawnSpeech`.** `JawnImeService` adds the
  same bridge the dock and the Guide have, at the `JawnIme` interface
  (`onCreateInputView`, before the page parses), and releases it in `onDestroy`
  beside the WebView. The manager already renders `data-transcribe-service` on
  the keyboard page, so the attribute that once resolved to no bridge now
  reaches the phone's own recogniser; the bridge's state and result callbacks
  feed the page's existing dispatcher.
- **`JawnSpeech` works from a Service.** It takes a `Context` instead of an
  `Activity`: work is posted through a main-thread
  `Handler(Looper.getMainLooper())` rather than `Activity.runOnUiThread`, and
  the recognizer is created with that Context. The activity path's permission
  ask is unchanged; a Service - which cannot raise the system dialog - reports
  `window.jawnSpeechState('error','permission')` at start so the page falls back
  to its recorder. `onPermissionResult` still answers the activity's ask.
  Build 1372.

## Deltas round X+28 (native TTS to a file)

- **The device bridge can synthesise speech to a WAV file.** `DeviceService`
  adds `speech.synth` beside `speech.speak` (`text`, an absolute `.wav`
  `path`, optional `language`/`rate`/`pitch`/`voice`): it shares the one
  TextToSpeech engine through `ensureTts`, calls `synthesizeToFile` under a
  unique utterance id and waits on an `UtteranceProgressListener` with a 15 s
  `CountDownLatch` bound - engine error, a stop and the timeout each throw,
  and a failed synthesis deletes its partial file. The path is accepted only
  inside `getFilesDir()`, canonicalised, so `/data/data/...` and
  `/data/user/0/...` agree; any other absolute path or a `..` traversal is
  refused and parent directories are created. Success answers
  `{ok:true, path, bytes}` for the caller to read and transcode. It is
  deliberately not gated on Silence: it writes bytes rather than making a
  sound, and the speech plays on the requesting device (the watch's homebase
  phone cannot run piper). A `synthLock` serialises concurrent syntheses,
  `ttsLock` is held only to mutate the engine and submit - never while
  waiting, so `silenceNow()` cannot block behind a synthesis - and
  `speech()` now takes the same lock around its mutations and `speak`, so
  speak and synth cannot race. Build 1375.

## Deltas round X+29 (an answered alarm never starts)

- **Dismiss cancels a start that is still waiting for the moment.** The exact
  wake runs five seconds early, so `JawnClockReceiver` used to post a delayed
  `JawnClockSound.play` it could not take back: a Dismiss in that window stopped
  nothing, then the queued start rang for the five-minute guard (the house had
  already skipped the fire, so `clock_rings.json` never named it). The wait now
  lives in `JawnClockSound.playAt`, and `stop()` removes it. `dismiss(uuid)`
  also remembers the answer for 15 seconds, so a late `JAWN_CLOCK_RING` cannot
  start the same ring, and every Dismiss/Snooze/Skip path - the face, the
  notification, the Clock app's route and the relayed broadcast - calls it.
- **The ring-record watch ticks every second.** `WATCH_MS` is 1000 ms, so a
  missed dismiss broadcast is noticed within a tick rather than two.
- **0% is a mute, not one notch.** `setAlarmVolume` no longer rounds a zero up
  to the first alarm step, and the player's fallback gain may be zero. Build
  1381.

## Deltas round X+30 (Back reaches the page again)

- **Predictive back had silently taken Back from every custom handler.**
  At targetSdk 36 the predictive-back dispatcher is on by default, so the
  system finishes the activity itself and `onBackPressed()` is never called:
  Back in the JawnOS view left the app (or landed on the admin panel)
  instead of leaving a whole-glass window, and the same applied to
  `JawnAppActivity`, `JawnBrowserActivity`, `JawnHomeActivity`'s swallowed
  Back, screening, the ringing alarm and the lock face. Those seven
  activities now declare `android:enableOnBackInvokedCallback="false"`, so
  their existing handlers run again; the predictive animation is the only
  casualty, and these faces never had a use for it.
- **The desk view asks the page before walking history.**
  `JawnWebViewActivity.onBackPressed` now evaluates the page's
  `windowFullViewportBack()` (after the soft-keyboard check, as
  `JawnAppActivity` already did through `jawnosAppBack`): a window given the
  whole glass leaves it on that press, and only an unspent press walks the
  WebView history or finishes. Build 1407.

## Deltas round X+31 (circle to look)

- **Drawing a circle while dragging the overlay face looks at that area.**
  The native drag tracks its pointer trail: at 90 degrees of heading sweep
  a glass-wide drawing layer shows the trail and the fitted circle, and at
  330 degrees the circle's bounding box is captured from the manager page,
  sent to `/manager/sound/wake/look`, and the vision answer is shown in the
  speech bubble. The same gesture and thresholds live in the WebUI and GTK
  companions. A manual drop/pin also now holds indefinitely (the pin's
  span) instead of expiring after 30 s. Builds 1437-1438.

## Deltas round X+32 (circle to look: shape-aware masking)

- **The drawn shape is classified and everything outside it is blacked
  out.** A closed drag trail is now classified as a circle, ellipse, square
  or rectangle (ellipse fit error plus bounding-box corner visits, mirrored
  in the WebUI and GTK companions). The Android snapshot masks outside the
  trail polygon to black before sending, and names the shape to
  `/manager/sound/wake/look`; the server likewise masks the WebUI grab to
  the drawn outline and errors instead of ever sending the full screen.
  Build 1448.

## Deltas round X+33 (circle to look: sloppy shapes classify)

- **Hand-drawn rectangles no longer need straight lines.** The shape
  classifier now compares each trail point's mean distance to the ideal
  rectangle perimeter against the ideal ellipse and takes the closer one,
  instead of a strict ellipse-fit error plus corner visits: a wobbly,
  rounded-corner rectangle reads as a rectangle (and draws as one) where
  before it drew the fitted circle. Mirrored in the WebUI and GTK
  companions.

## Deltas round X+34 (overlay face vs soft keyboard; snapshot layer restore)

- **The floating face steps clear of the soft keyboard.** The manager
  activity's insets listener now reports the IME height to the overlay
  (its own window gets no IME insets, and the page's visual viewport does
  not shrink for a native keyboard): while the keyboard is up the face
  parks just above the keys and returns to its spot when it closes; the
  face clamp also keeps the IME foot. A deliberate drop while the keyboard
  is up is the new spot.
- **The circle snapshot restores the manager page's layer type.** Leaving
  the page in SOFTWARE layer after the off-screen draw could blank its
  hardware canvases (the wallpaper) until reload; the previous layer type
  is restored at once and the page is nudged to repaint its backdrop.
- **The keyboard restore actually restores — then holds.** The IME poll no
  longer includes its own last forwarded height in the max, so closing the
  keyboard brings the computed height back to 0 and the face returns to
  its pre-keyboard spot (the dodged height was sticky and never decayed).
  Automatic avoid moves hold off while dodged and for a few seconds after
  a restore, so the restored spot is where he lands; a manual drop while
  the keyboard is up remains his new spot.
## Deltas round X+35 (companion menu: Activity/Size on the phone; menu presses are not taps)

- **The overlay's long-press menu gains the Size rows.** The shared spec's
  Activity (was Status) and Size (the Intelligence Guide pill's six sizes)
  groups render here as headed sections; the Size tick comes from the
  companion reading, and choosing one posts
  `health/thejawn_companion_size`, resizes the window immediately at
  the phone's size for the name, and reloads the overlay page only
  once the post has landed (a timed reload raced the post and re-read
  the old size). The fallback spec carries the same groups.
- **Menu presses are not taps on him.** Opening the menu cancels a tap
  still waiting out its double-tap beat, and a tap while the menu stands
  open only puts the menu away, so neither opens the speech bubble.
  Mirrored in the WebUI companion and the GTK widget.

## Deltas round X+36 (bars toggle repair; calmer IME poll)

- **Bars toggle and heat (regression repair).** The manager window returns
  to edge-to-edge with manual bar padding (the fits-system-windows change
  for keyboard insets never delivered insets on-device and broke the
  bars toggle). `immersive()` shows the bars through the modern insets
  controller and hides them with the legacy immersive flags (each alone
  left one bar pinned on the phone). The overlay IME poll no longer
  re-arms the decor animation callback on every idle beat (insets-
  dispatch churn) and backs off to a 2.5s cadence while no keyboard is
  up; the reflection field is cached instead of looked up per beat.

## Deltas round X+37 (keyboard dodge: clear of the focused row; drags reach the foot)

- **The dodge parks clear of the focused field's row.** Parking just above
  the keys landed the face on the manager's open search row (it rides at
  `--soft_kb_h`, cancel at its right end — his usual bottom-right). On the
  first dodge beat the overlay now asks the manager page for the focused
  element's row top (the `#search_entanglement` row when the field rides
  in it) and steps above the whole row; the reply is dropped if a manual
  drop or the keyboard closing beat it.
- **A drag in flight is no longer fenced out of the keyboard's band.** The
  face clamp applied the IME floor to every clamp, including the drag's,
  so the bottom-right spot was unreachable while the keys were up (or
  while a stale IME estimate lingered). While his finger is down the IME
  floor does not apply, and a drop made while the keyboard is up suppresses
  the dodge until the keyboard next closes instead of being hauled back
  up on the next poll beat.
- **The WebView's IME animation callback reports dismissal.** Its
  animation end at zero now sets `imeDismissed` (and progress above 50
  clears it), mirroring the decor callback, so the poll's focused-field
  estimate cannot resurrect the keyboard zone over a still-focused field
  after the keys were put away with back/chevron.

## Deltas round X+38 (keyboard dodge: the undodge actually lands)

- **The estimate can no longer resurrect the keyboard zone.** The poll's
  focused-field estimate re-added its 40% zone on the beat after any
  authoritative 0 (unless an animation-end callback had set
  `imeDismissed`), undoing the restore within a second, so the face stayed
  parked above the keys until dragged home by hand. The poll now tracks
  whether any seeing source (bubble/metrics IME, visible display frame,
  root or activity window insets) reports the keyboard up: the frame
  source having seen the keyboard before and now reporting the glass
  whole marks the estimate dismissed, as does — WebUI-style — a probe of
  the manager page finding no visible text field focused while he stands
  dodged on the estimate alone. Either way the restore to his
  pre-keyboard spot fires and sticks.

## Deltas round X+39 (keyboard dodge: X+38 mechanisms can only undodge)

- **Regression repair.** X+38's frame dismissal could suppress the poll
  estimate before the first dodge of an episode (the frame flag was never
  reset, and on-device the estimate is the source that actually dodges),
  leaving him parked on the keys; and the focus probe treated any
  non-`'1'` reply, null included, as "field gone". Both mechanisms now
  only ever undodge: the frame dismissal requires a dodge in flight and
  its flag resets when the IMM goes inactive, the probe requires an exact
  `'0'` reply, and the poll re-forwards 0 to a dodge left in flight so
  automatic moves are never blocked indefinitely.

## Deltas round X+40 (keyboard dodge: a dismissal cannot outlive its episode)

- **Regression repair.** A dismissal learned in one keyboard episode
  (the focus probe seeing no field focused, e.g. search cancelled) stayed
  set and suppressed the poll estimate — on-device the only reporting
  source — in every later episode, so he stopped dodging from the second
  opening on. Dismissals now remember how they were learned
  (`dismissedByFocusGone`): a focus-gone dismissal is rearmed by a later
  probe seeing a field focused again, while a dismissal learned with the
  field still focused (back/chevron, frame, animation end) sticks until
  a real opening signal, so the estimate cannot resurrect the zone. A
  probe reply that never lands times out after 3s instead of wedging the
  probe for the session.

## Deltas round X+41 (the IME's URL row)

- **The input method reports a URL field.** `JawnImeService.fieldMetaJson` adds
  `url`, true only for a text editor with Android's `TYPE_TEXT_VARIATION_URI`
  (a browser's address bar); `JawnImeFields.isUrlVariation` is the pure gate,
  covered by `JawnImeFieldsTest` in `scripts/t/sensors.t`. The manager's keyboard
  page uses it to show the URL row (`/`, `www.`, Go) in place of the calculator
  and hide keys. Build 1512.

## Deltas round X+42 (messages when JawnOS is not the default app)

- **Reading the phone's message store without the SMS role.** Android sends
  `SMS_DELIVER` and `WAP_PUSH_DELIVER` to the default messaging app only; every
  other app with `RECEIVE_SMS` gets `SMS_RECEIVED` and can still read the shared
  telephony store with `READ_SMS`. `JawnSmsReceivedReceiver` listens for
  `SMS_RECEIVED`, `DeviceService` observes `content://sms` and `content://mms`
  for the rows the default app writes, and a five-minute catch-up plus a
  process-start check ask the house to read while JawnOS is not the default.
  `JawnPermissionsActivity` now requests `RECEIVE_SMS` alongside `READ_SMS`
  (which the store read needs).
- **Missed messages are fetched since the last read.** `DeviceService.sms.list`
  and `mms.list` take `since` / `after_id` and return rows after that cursor,
  oldest first; the house keeps `sms_read_cursor` / `mms_read_cursor` in its
  mail settings (seeded from the newest filed row on first use) and pages until
  it has caught up. The SMS row now carries its provider `id` too.

## Deltas round X+43 (sent picture messages when another app holds the SMS role)

- **The bridge reads the sent MMS box too.** Android keeps a picture message
  sent through another messaging app in the shared provider's sent box
  (`MESSAGE_BOX_SENT`), which `mms.list` had excluded by filtering to the
  inbox. It now reads both boxes, adds a `type` (`inbox`/`sent`) to each row,
  and names the recipient (TO) for a sent copy instead of the sender (FROM).
  `JawnMms` holds that choice as a pure helper covered by `JawnMmsTest`. The
  house files a sent row as `status=sent`, signed by the house author, without
  the new-mail arrival or read-aloud, so a picture sent via the stock app joins
  the conversation as the house's own copy.

## Deltas round X+44 (always-on wake word on the phone)

- **The phone listens for the wake word in a foreground service.** `JawnWakeService`
  runs the same microWakeWord gate the watch, deck and desktop use: the native
  `jawnwake` library carries the shared `micro_features` front-end (16 kHz, 30 ms
  window, 10 ms step, 40 channels, PCAN), the TFLite Java runtime runs the same
  `hey_jawn`/`jawn_do`/`vad` models as assets, and the five-window cutoff and
  one-pole high pass match `desktop/wakeword`. The service holds the `microphone`
  FGS type, writes the same `voice-state.json` the Sound page reads, and the
  house starts/stops/configures it through `JAWN_WAKE_WORD` (`op=start|stop`,
  mode, preference, cutoff, state path).
- **A wake hands the microphone to the companion, not to itself.** On a detection
  the service releases AudioRecord, pauses itself and calls
  `JawnCompanionOverlay.startFromWakeWord` with the model probability. The
  overlay makes a passive claim (explicit=0) carrying the probability and the
  per-device preference; a `yield` drops the turn silently and re-arms the
  gate, while a `go` plays the listening chime and opens the recognizer. The
  gate stays paused through the listening/conversation turn and re-arms on the
  unlistening chime.
- **Per-device preference rides the claim.** The phone claim, the desktop
  listener and the page carry `preference` (`auto`, `prefer`, `avoid`); the
  arbiter ranks explicit action, then preference, then focused surface,
  closeness, capability, onset and id. The Sound page's Voice section has the
  same dropdown and drives the app service on a phone.

## Deltas round X+45 (eye-tracking gaze cursor on the phone)

- **The phone can move a gaze cursor with the eyes.** `DeviceService` gains
  `pointer.move` (`x`/`y` as normalized screen fractions) and `pointer.hide`;
  `JawnAccessibilityService` draws a small yellow dot in a
  `TYPE_ACCESSIBILITY_OVERLAY` window (the accessibility service's own window,
  no draw-over permission needed) and hides it after 2.5 s without a move or
  when eye tracking stops. The service declares no gesture capability yet; the
  cursor only moves.
- **The calibration knows the real display.** `JawnWebViewActivity` registers
  `window.JawnDisplay.metrics()`, returning the full display in physical pixels
  plus the WebView's own location and size, so the page maps calibration dots to
  true screen fractions between the system bars. `DeviceService` also answers
  `display.metrics` for the Manager's gaze route and diagnostics.
- `JawnPointerMath` is the pure fraction-to-pixel clamp, pinned by
  `JawnPointerMathTest` in `scripts/t/sensors.t`.


## Deltas round X+46 (assigning an unknown number updates the phone's address book)

- **The phone's address book can be written from the bridge.** `JawnContactWrite`
  adds a named number to an existing contact holding that name (or already
  holding the number) or creates a local contact with the name and a mobile
  number. `DeviceService` exposes it as `contact.save`, and `window.JawnContacts`
  exposes `save(name, number)` for the Chat page. The number is matched on the
  last ten digits, and a contact already holding it is left alone.
- **WRITE_CONTACTS is declared and requested.** The manifest, the dashboard
  Permissions list and the contacts bridge ask for it beside READ_CONTACTS, so
  assigning an unknown sms number to a person can update the phone too.

## Deltas round X+18 (runtime engine part)

- **The Android engines can update without an APK reinstall.** `scripts/runtime_engine_part.pl`
  in the jawnos tree packs `libjawn_audio.so` and `libjawn_ui.so` as the optional `engine`
  runtime part (`jawnrt-aarch64-engine-<version>.zip`) and pins it in `jawnrt.json`.
  `JawnRuntime` now reads the newest local/cached `jawnrt.json` and refreshes it from the fixed
  `releases` tag in the background, so a new part pin needs no APK update; a staged archive in
  the house's `releases/` dir is preferred over a download when its sha256 matches.
- **The JNI shims load the runtime part first.** `JawnEngineLib.h` copies
  `$PREFIX/lib/libjawn_audio.so` / `libjawn_ui.so` into a memfd and calls
  `android_dlopen_ext(ANDROID_DLEXT_USE_LIBRARY_FD)` (the linker skips its namespace path check
  for tmpfs fds); a missing library or symbol falls back to the APK's `nativeLibraryDir` copy.
  `JawnAudioEngine` and `JawnNativeUi` pass `JawnConstants.TERMUX_LIB_PREFIX_DIR_PATH` before
  first use.
