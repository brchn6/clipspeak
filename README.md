# ClipSpeak

A tiny Android app that reads text aloud from any app, at a speed you set.

Tap the floating paperclip bubble (it turns orange), then tap any paragraph on screen: ClipSpeak reads that whole paragraph aloud and stops. Built for listening to long Claude answers, and works in Brave, Chrome and other apps too.

## Usage

| Action | What happens |
|---|---|
| Tap the bubble (blue) | Tap-to-read mode: bubble turns orange, screen gets a faint tint |
| Then tap any paragraph | That paragraph is read aloud (bubble green), then it stops |
| Tap the bubble while orange | Cancel tap-to-read |
| Tap the bubble while green | Stop reading |
| Long-press the bubble | Open the ClipSpeak app |
| "Read what I copied" in the app | Read the clipboard aloud |
| Drag the bubble | Move it |
| Drag the bubble onto the ✕ at the bottom | Hide the paperclip (reader stays on, reads nothing) |
| ClipSpeak tile in Quick Settings | One tap shows or hides the paperclip; opens the app if the reader is off |

**Bubble look:** the default is ClipSpeak's paperclip mascot (blinks while waiting, leans and points when ready, bounces and talks while reading). "My picture..." in the app uses any image from your gallery instead, cropped to a circle with a state-coloured ring. The picker needs no permission; a 256 px copy is kept in the app's private storage (`files/bubble.png`).

Reading speed (0.5x to 3.0x) is set in the ClipSpeak app; "Test this speed" plays a sample. A new speed applies from the next paragraph.

## Turning the reader on

ClipSpeak's reader is an accessibility service: it is the only way Android lets an app see text in other apps.

- **Over adb (no Settings menus):**

  ```bash
  adb shell settings put secure enabled_accessibility_services com.clipspeak/com.clipspeak.ReadService
  adb shell settings put secure accessibility_enabled 1
  ```

  This overwrites the list of enabled accessibility services. If other services are on, read the current value first with `adb shell settings get secure enabled_accessibility_services` and join the entries with `:`.
- **On the phone (Samsung):** Settings -> Accessibility -> Installed apps -> ClipSpeak -> On -> Allow.
- **Installed from a downloaded APK** (not adb), Android 13+: the switch may be greyed out as "Restricted setting". Go to Settings -> Apps -> ClipSpeak -> ⋮ -> Allow restricted settings, then turn it on.

**Hide vs turn off.** Hiding (the ✕ drop target, the tile, or "Hide the paperclip" in the app) only removes the paperclip: the reader stays enabled but idle, and the screen is still only read after a tap on the bubble. One tap on the tile brings it back. Add the tile once: swipe down twice -> pencil (edit) -> drag "ClipSpeak" into the panel, or `adb shell cmd statusbar add-tile com.clipspeak/.ClipTile`.

"Turn off completely" in the app (or the Settings switch, or `adb shell settings delete secure enabled_accessibility_services`) switches the reader off via `disableSelf()`. Turning it back on always takes the Settings switch: Android lets an app switch its own accessibility service off, never on. The app stays installed and keeps your settings either way.

## Privacy and security

- **No internet:** ClipSpeak requests zero permissions, so Android gives it no network access. Check with `aapt2 dump permissions out/ClipSpeak.apk` (prints only the package name).
- **Reads only on your tap:** the screen is read only after you tap the bubble and then a paragraph; accessibility events are ignored.
- **No other app can drive it:** only Android can connect to the service (`BIND_ACCESSIBILITY_SERVICE`), and the clipboard activity is not exported.
- **Nothing logged:** logcat shows only the paragraph length and timing, never the text.
- **Updates must be signed with your key:** see Build. A tampered APK signed with another key cannot install over yours.
- **The voice engine is the one way out:** every paragraph is handed to the phone's default TTS engine. If that engine has internet permission, block its network access (Settings -> Apps -> engine -> Mobile data / allowed networks) once its voices are downloaded.

## How a tap becomes a paragraph

`ReadService.ParagraphFinder` finds the app window under the tap, then the smallest text node at that point.

- **Native apps (Claude):** each paragraph is its own text node, read as is. If a node holds several lines (a bullet list), the character under the finger is located (`EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY`) and only its line is kept: every hard line break starts a new paragraph or bullet.
- **Web pages (Brave/Chrome):** a paragraph is split into pieces at every link. When the tapped piece shares a line with its siblings, ClipSpeak climbs to the container and joins all its pieces. Inside a WebView, container bounds are unreliable, so every node is visited (capped at 6000).
- The service subscribes to all accessibility event types (`res/xml/read_service.xml`, `typeAllMask`): Chromium only builds the page tree for services that do. Events are ignored.

## Download

Grab the APK from the [Releases](https://github.com/brchn6/clipspeak/releases) page, copy it to your phone and open it (allow "Install unknown apps" for your file manager when asked).

## Build (no gradle)

Requires an Android SDK (platform 35 + build-tools 35) and a JDK 17.

```bash
./build.sh                                   # produces out/ClipSpeak.apk
adb install -r --no-incremental out/ClipSpeak.apk
```

Set `ANDROID_HOME` and `JAVA_HOME` if your SDK/JDK live elsewhere.

**Signing key:** `~/.config/clipspeak/debug.keystore` (override with `CLIPSPEAK_KEYSTORE`). It lives outside `out/` because `out/` is wiped on every build. Keep it: an APK signed with a new key cannot update the installed app (you would have to uninstall first). Never commit it.

## Verify on a phone

```bash
adb logcat -c
# tap the bubble, then a paragraph, on the phone
adb logcat -d -s ClipSpeak
```

Expected: `armed`, `search: visited=N best=android.widget.TextView`, `tap X,Y -> paragraph of N chars in M ms`, and after speaking `onDone ...:last`.

## Layout

- `java/com/clipspeak/ReadService.java` - accessibility service: bubble, tap catcher, TTS, paragraph finder
- `java/com/clipspeak/MascotView.java` - the bubble: paperclip mascot drawn in code, or the user's picture; animates per state
- `java/com/clipspeak/ClipTile.java` - Quick Settings tile: show/hide the paperclip
- `res/drawable/ic_tile.xml` - the tile's paperclip icon
- `java/com/clipspeak/MainActivity.java` - settings screen: reader status, speed slider, test button, bubble look
- `java/com/clipspeak/ReaderActivity.java` - briefly takes focus to read the clipboard (Android 10+) for the "Read what I copied" button
- `res/xml/read_service.xml` - accessibility service config
- `res/values/strings.xml` - service description shown in Settings
- `build.sh` - resource compile, javac, dex, align, sign
