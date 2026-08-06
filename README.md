# ClipSpeak

A tiny Android app that puts a floating read-aloud bubble on your screen.

Select text in any app (e.g. Brave reading mode), tap **Copy**, then tap the
floating 🔊 bubble - the phone's default TTS engine reads it aloud. Tap the
bubble again to stop. Drag to move.

No accessibility service, no storage or internet permissions. The only
permission is "display over other apps" (one-time grant) for the floating
bubble.

## Why

Brave for Android does not support browser extensions (open feature request
since 2018: brave/brave-browser#4493), so there is no way to get an in-browser
read-aloud button. ClipSpeak provides the same one-button experience at the
system level, using the TTS engine already installed on the phone.

## Download

Grab the ready-made APK from the [Releases](https://github.com/brchn6/clipspeak/releases)
page, copy it to your phone, and open it (enable "Install unknown apps" for
your file manager when prompted). No adb needed.

## Usage

1. Install the APK (see Build) and open ClipSpeak
2. Grant the "display over other apps" permission
3. Tap "Start floating button"
4. In any app: select text -> Copy -> tap the bubble to hear it read aloud

## Build (no gradle)

Requires an Android SDK (platform 35 + build-tools 35) and a JDK 17.

```bash
./build.sh        # produces out/ClipSpeak.apk
adb install -r out/ClipSpeak.apk
```

Set `ANDROID_HOME` and `JAVA_HOME` if your SDK/JDK live elsewhere.

## Layout

- `java/com/clipspeak/MainActivity.java` - bubble overlay, tap/drag handling, TTS lifecycle
- `java/com/clipspeak/ReaderActivity.java` - briefly takes focus to read the clipboard (required on Android 10+) and speaks
- `res/drawable/ic_launcher.png` - launcher icon
- `build.sh` - resource compile, javac, dex, align, sign
