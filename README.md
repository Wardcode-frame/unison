# Unison

Play one phone's music on up to 5 more devices at once, in sync, each with its own volume.

## Install

**1. Download:** open [unison.apk](https://github.com/Wardcode-frame/unison/releases/latest/download/unison.apk) on your phone.

**2. Termux:**

```sh
termux-open-url https://github.com/Wardcode-frame/unison/releases/latest/download/unison.apk
```

Then open the file and tap **Install**. Android warns about any app from outside the Play Store, so allow it when asked.

## Use

1. Connect each Bluetooth speaker to its own phone, tablet or laptop, all on the same Wi-Fi or hotspot.
2. On the phone with the music, open Unison and tap **Share music**.
3. Scan the code with the other devices. No app needed there, but on Android it lets the screen turn off.
4. Play your music.

## Good to know

- **One Bluetooth device per phone.** Android does not let apps play to two at once. With LE Audio
  headphones, try *Audio sharing* in the Bluetooth settings.
- **Music apps:** works with YouTube Music, YouTube and any player that allows audio capture. Spotify and
  Chrome block it, and Unison tells you when that happens.
- **Hear an echo?** Some speakers hide their delay. Tap − or + under that device.
- Sharing needs Android 10. Playing along needs Android 8, or any recent browser.
- Sound goes straight to the devices you allow, unencrypted, and never to the internet. Use Wi-Fi you trust.

## Build

`ANDROID_HOME=… ./build.sh test` makes `build/unison.apk` with a JDK, the Android SDK and Node. No Gradle.
How it works: [PROTOCOL.md](PROTOCOL.md).
