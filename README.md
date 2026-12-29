# ClipSpeak

A tiny Android app that reads text aloud from any app, at a speed you set.

Tap the floating paperclip bubble (it turns orange), then press any paragraph on screen: it lights up in highlighter yellow, so you see exactly what will be read. Slide your finger to light up more paragraphs, lift it, and ClipSpeak reads the lit text aloud and stops. Built for listening to long Claude answers, and works in Brave, Chrome and other apps too.

## Usage

| Action | What happens |
|---|---|
| Tap the bubble (blue) | Ready to read: bubble turns orange, screen gets a faint tint |
| Then press a paragraph | It lights up: this is what will be read |
| Slide your finger, still pressing | Every paragraph from the first to the one under your finger lights up (a tick for each) |
| Slide back onto the bubble, then lift | Cancel: the bubble shows a red ✕ and nothing is read. Slide off it again to get the selection back |
| Lift your finger | The lit text is read aloud (bubble green), then it stops |
| While it reads | The paragraph being spoken stays lit and follows scrolling; music is turned down and comes back up at the end |
| Lock the phone | The bubble goes away until you unlock. A reading in progress goes on |
| Just tap a paragraph | Same as press and lift: that one paragraph lights up and is read |
| Tap the bubble while orange | Cancel |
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
- **Reads only on your tap:** the screen is read only after you tap the bubble (when it turns orange, and once more when your finger goes down), to know where the paragraphs are. When the bubble leaves orange, only the paragraphs you picked are kept, until they have been read. While reading, the position of the paragraph being spoken is asked for five times a second, to keep it lit; the rest of the screen is not read. Accessibility events are ignored.
- **Not on the lock screen:** the bubble is removed when the screen turns off and returns after unlocking, so nobody holding the locked phone can have its screen read aloud.
- **No other app can drive it:** only Android can connect to the service (`BIND_ACCESSIBILITY_SERVICE`), and the clipboard activity is not exported.
- **Nothing logged:** logcat shows only paragraph counts, lengths and timing, never the text.
- **Updates must be signed with your key:** see Build. A tampered APK signed with another key cannot install over yours.
- **The voice engine is the one way out:** every paragraph is handed to the phone's default TTS engine. If that engine has internet permission, block its network access (Settings -> Apps -> engine -> Mobile data / allowed networks) once its voices are downloaded.

## How a press becomes a highlight

`ReadService.ScreenText` reads the screen on a background thread: it copies the accessibility tree of every app window once, then turns the copy into a list of paragraphs, each with its text and its rectangle, in reading order. The read runs when the bubble turns orange, so the first press lights up at once, and again when the finger goes down, in case the screen changed. A quick tap waits for that second read.

- **Pressing and sliding:** the paragraph under the finger is the smallest rectangle holding the point (or the nearest within 24dp). The pick runs from the paragraph the finger went down on to the one it is on now, in reading order. Buttons and pictures that only carry a description are skipped in between. `HighlightView` paints the picked rectangles as one mark.
- **Native apps (Claude):** each paragraph is its own text node. If a node holds several lines (a bullet list), the position of every character is asked for (`EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY`) and each hard line break starts a new paragraph or bullet. Labels placed side by side on a line (a row of buttons) are joined.
- **Web pages (Brave/Chrome):** a paragraph is split into pieces at every link, and neighbouring blocks can overlap by a few pixels. Chromium tells each node's CSS display and its unclipped top and bottom in the node extras: neighbouring pieces are joined into one paragraph until a block (`block`, `list-item`, `table-row`, ...) starts, provided two of them sit on one line. Inside a WebView container bounds are unreliable, so no subtree is skipped.
- A read stops after 20000 nodes or 1.5 s and keeps what it has (logged as `cut short`).
- The service subscribes to all accessibility event types (`res/xml/read_service.xml`, `typeAllMask`): Chromium only builds the page tree for services that do. Events are ignored.

## Over music

For as long as it reads, ClipSpeak holds Android's audio focus with `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`: the music app is asked to play quietly, and to come back when the reading ends or is stopped. How far it goes down is up to the music app (SoundCloud drops to a tenth); some apps, mostly podcast players, pause instead. A call or a voice note stops the reading. A new song does not: it is turned down as well. Notification beeps change nothing. No permission is needed.

The focus request is deliberately not marked as speech. On a Samsung A73 with Android 16, a request with `CONTENT_TYPE_SPEECH` was granted but the music app was never told (`dumpsys audio`: `notified: false`), so the music stayed loud.

Check it with music playing, before and during a reading: `adb shell dumpsys media.audio_flinger` lists each track's `L Vol` / `R Vol`. SoundCloud goes from `1.000000` to `0.099998` and back.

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
# tap the bubble, then press a paragraph and slide over the next one, on the phone
adb logcat -d -s ClipSpeak
```

Expected: `armed`, `screen: N paragraphs, M nodes in T ms` (twice: when armed and when the finger goes down), `lift X,Y -> 2 paragraphs, C chars`, `audio focus granted`, `chunk 1/2 done`, `chunk 2/2 done`, `reading over`. Sliding back to cancel logs `slid back to the bubble: cancelled`; locking logs `locked: bubble away`. While the finger is down, the picked paragraphs are covered by a yellow mark with an orange edge.

The same over adb, with the screen on and unlocked (coordinates for a 1080x2400 screen with the bubble at its default place):

```bash
adb shell input tap 956 582                    # the bubble
adb shell input swipe 300 700 300 1200 3000    # press, slide for 3 s, lift
adb exec-out screencap -p > mid.png            # run during the slide to see the mark
```

## Layout

- `java/com/clipspeak/ReadService.java` - accessibility service: bubble, press-and-slide sheet with the highlight (`HighlightView`), TTS, screen reader (`ScreenText`)
- `java/com/clipspeak/MascotView.java` - the bubble: paperclip mascot drawn in code, or the user's picture; animates per state
- `java/com/clipspeak/ClipTile.java` - Quick Settings tile: show/hide the paperclip
- `res/drawable/ic_tile.xml` - the tile's paperclip icon
- `java/com/clipspeak/MainActivity.java` - settings screen: reader status, speed slider, test button, bubble look
- `java/com/clipspeak/ReaderActivity.java` - briefly takes focus to read the clipboard (Android 10+) for the "Read what I copied" button
- `res/xml/read_service.xml` - accessibility service config
- `res/values/strings.xml` - service description shown in Settings
- `build.sh` - resource compile, javac, dex, align, sign
