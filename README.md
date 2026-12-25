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

**Several Bluetooth speakers from one phone:** pair them in the Bluetooth settings, as usual, and turn them on. In Unison,
tap **Use my paired speakers** and allow what Android asks. Up to 4 speakers play at once. Android's own Bluetooth is off
meanwhile, so watches, earbuds and calls disconnect from it. Unison offers to turn it back on when you stop; if you
stop from the notification, open Unison or the Bluetooth settings to do so.

Some speakers, such as the JBL Clip 3, only work with Android's own Bluetooth. Unison notices, asks to turn Bluetooth back
on, and lets one of them join the others by itself. Afterwards it asks to restart Bluetooth once. If you skip that and
other speakers no longer connect, turn Bluetooth off and on.

**The phone's speaker, a USB-C or wired output and one Bluetooth speaker** also mix freely, with Bluetooth left on.

**With more devices, up to 5:** connect each extra Bluetooth speaker to its own phone, tablet or laptop on the same
Wi-Fi or hotspot. Tap **Add another phone, tablet or laptop** and scan the code with it. No app needed there, but on
Android it lets the screen turn off.

## Good to know

- **A speaker stays silent or does not connect?** Open **Logs** in Unison and download or copy them for an
  [issue](https://github.com/Wardcode-frame/unison/issues). They cover the last 10 minutes and hold your phone's model,
  the speakers' names and what they answered.
- **Not every speaker allows this.** Unison tells you when one refuses. It may still play through a USB
  Bluetooth adapter (about $10) in the phone, with a Realtek RTL8761B chip, such as the TP-Link UB500. Plug it in, tap
  **Share music**, put the speaker in pairing mode and tap its name. Skip no-name "CSR" sticks: many are faulty copies.
- **First time only:** Android may send you to turn on *Bluetooth scanning*. An adapter needs a 44 KB driver file, which
  Unison downloads.
- Playing to several Bluetooth speakers at once is so far tested only with simulated speakers on Android 17.
- **LE Audio devices** can do this without Unison: turn on *Audio sharing* in the Bluetooth settings.
- **Music apps:** works with YouTube Music, YouTube and any player that allows audio capture. Spotify and
  Chrome block it, and Unison tells you when that happens.
- **Hear an echo?** Some speakers hide their delay. Tap − or + under that device.
- Sharing needs Android 10. Playing along needs Android 8, or any recent browser.
- Sound goes straight to the devices you allow, and never to the internet. Over Wi-Fi it is unencrypted, so use
  a network you trust.

## Build

`ANDROID_HOME=… ./build.sh test` makes `build/unison.apk` with a JDK, the Android SDK and Node. No Gradle.
How it works: [PROTOCOL.md](PROTOCOL.md).
