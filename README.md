# Unison

Play one phone's music on several speakers at once, in sync, each with its own volume.

## Install

**1. Download:** open [unison.apk](https://github.com/Wardcode-frame/unison/releases/latest/download/unison.apk) on your phone.

**2. Termux:**

```sh
termux-open-url https://github.com/Wardcode-frame/unison/releases/latest/download/unison.apk
```

Then open the file and tap **Install**. Android warns about any app from outside the Play Store, so allow it when asked.

## Use

Open Unison, tap **Share music**, then play your music.

**With one phone:** switch on any mix of the phone's speaker, one Bluetooth speaker and a USB-C or wired output.

**With more devices, up to 5:** connect each extra Bluetooth speaker to its own phone, tablet or laptop on the same
Wi-Fi or hotspot. Tap **Add another phone, tablet or laptop** and scan the code with it. No app needed there, but on
Android it lets the screen turn off.

## Good to know

- **One regular Bluetooth speaker per phone.** Android sends music to only one, and blocks apps from reaching
  a second. LE Audio devices are the exception: turn on *Audio sharing* in the Bluetooth settings.
- **Music apps:** works with YouTube Music, YouTube and any player that allows audio capture. Spotify and
  Chrome block it, and Unison tells you when that happens.
- **Hear an echo?** Some speakers hide their delay. Tap − or + under that device.
- Sharing needs Android 10. Playing along needs Android 8, or any recent browser.
- Sound goes straight to the devices you allow, unencrypted, and never to the internet. Use Wi-Fi you trust.

## Build

`ANDROID_HOME=… ./build.sh test` makes `build/unison.apk` with a JDK, the Android SDK and Node. No Gradle.
How it works: [PROTOCOL.md](PROTOCOL.md).
