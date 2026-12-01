# Tier Toggle

Tier Toggle switches on the high-level System UI effects of ColorOS on a phone that OPPO rates as mid-level: live blur in the control centre and other panels, and glass Live Alerts. It needs no root, no computer and no other app.

<p>
  <img src="app/src/main/res/drawable-nodpi/g_effects_on.webp" width="270" alt="Main screen with all effects on">
  <img src="app/src/main/res/drawable-nodpi/g_dev_card.webp" width="270" alt="Developer options card with its off button">
  <img src="app/src/main/res/drawable-nodpi/g_dev_off.webp" width="270" alt="Screen shown while Developer options are off">
</p>

## What it does

| Feature | What changes |
|---|---|
| Live blur in panels | The control centre, notification shade, volume panel and power menu blur whatever is behind them as it moves, instead of showing a frozen picture of the screen. |
| Glass Live Alerts | Live Alerts capsule cards get a blurred glass background instead of a flat one. |
| Turn off Developer options | One button switches Developer options, USB debugging and Wireless debugging off together, with no restart. |
| Recents style (Test section, from 2.4-test) | Switches the recent apps screen between Stacked and Flat. Unlike the effects, this choice stays after a restart. |

The effects stay on until the phone restarts.

Developer options are only needed while you switch the effects on, so you can switch them off again straight away. Apps that check for Developer options or USB debugging, such as some banking and payment apps, then find them off, because they really are off.

## What it does not do

- The home screen, app drawer and recents are not affected. The launcher reads the phone's real level, and changing that needs root.
- Nothing is permanent. A restart of the phone removes the effects, and you switch them on again.
- Nothing is installed into the system. The app does not use root or Shizuku.

## Requirements

- A ColorOS phone with an arm64 processor, on Android 11 or newer.
- Wi-Fi connected while you pair and switch the effects. Android only allows Wireless debugging on Wi-Fi. The app connects to the phone itself (127.0.0.1) and to nothing else.

Tested on one phone only: OPPO Reno 15 Pro Mini (CPH2813) on ColorOS 17 (Android 17). Other OPPO, realme and OnePlus phones may not accept the same switches.

## Install

Download the APK from [Releases](../../releases/latest) and open it on the phone. ColorOS shows its install check first; confirm it.

Version 2.4-test, which adds the Test section, is published as a pre-release on the [Releases](../../releases) page.

## How to use

The **Guide** tab in the app shows the same steps with pictures.

1. **Switch on Developer options.** In Settings open About device, then Version, and tap **Version No.** seven times. Other phones call this line "Build number".
2. **Pair the app.** This is needed the first time only.
   1. In Tier Toggle tap **Start pairing**, then **Open Developer options**.
   2. Open **Wireless debugging**, switch it on and tap **Pair device with pairing code**.
   3. Pull down the notifications and tap **Enter code** on the Tier Toggle notification. If the button is not showing, tap the small arrow on that notification.
   4. Type the 6 digits that Settings shows.
3. **Tap Turn everything on.** The control centre restarts and the phone shows its lock screen. Unlock it.
4. **Tap Turn off Developer options** if you want them off. The effects stay on.

<p>
  <img src="app/src/main/res/drawable-nodpi/g_wireless.webp" width="330" alt="Pair device with pairing code in Settings">
  <img src="app/src/main/res/drawable-nodpi/g_notification.webp" width="330" alt="Tier Toggle notification with the Enter code button">
</p>

The code goes into a notification because the pairing box in Settings closes as soon as you leave Settings.

After a restart of the phone, switch on Developer options and Wireless debugging again, open Tier Toggle and repeat steps 3 and 4. Android keeps the pairing, so no new code should be needed. If the app shows "Pair again", repeat step 2.

## How it works

- **Connection.** The app carries its own ADB client, [libadb-android](https://github.com/MuntashirAkon/libadb-android). It connects to the phone's own Wireless debugging on 127.0.0.1 with a key that is made on the phone and kept in the app's private storage. Pairing with the 6-digit code makes the phone trust that key.
- **Effects.** The app sets two debug properties to `1`, `debug.systemui.gaussblur_level` and `debug.systemui.anim_level`, and makes sure the system setting `system_material_blur_enable` is on. Then it restarts System UI so that it reads them. System UI then behaves as it does on a high-level phone. Debug properties are cleared when the phone restarts.
- **Turning off.** "Turn everything off" puts back the values the app changed and nothing else.
- **Recents style.** The Test section writes the phone setting `key_recent_style` (`stacked` or `tiled`), the same one the launcher's Recent tasks manager page changes. Nothing restarts.
- **Developer options.** The button sets three global settings to `0`: `development_settings_enabled`, `adb_enabled` and `adb_wifi_enabled`. This also ends the app's own connection, so Developer options and Wireless debugging must be on again before the app can change anything.

## Permissions

| Permission | Used for |
|---|---|
| Internet | The local connection to Wireless debugging on the phone itself. |
| Network state | A warning when Wi-Fi is not connected. |
| Notifications, foreground service | The notification that takes the pairing code. |

## What has been tested

Checked on the phone named above, through the real screens:

- pairing through the notification, and connecting again by itself;
- switching the effects on, off and on again, with the values read back;
- Wireless debugging switched off and on again: the app reconnects without a new code;
- the Turn off Developer options button: all three go off with no restart, and the pairing still holds when Developer options are switched on again;
- the recents style buttons (2.4-test): the phone's setting and the recents screen follow in both directions, with no restart.

Not checked: a restart of the phone, entering the code in split screen, and any banking app.

## Build

You need JDK 17 or newer and the Android SDK with platform 36.

```
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

For a signed release build, put a `keystore.properties` file in the project root:

```
storeFile=path/to/your-key.jks
storePassword=your-store-password
keyAlias=your-alias
keyPassword=your-key-password
```

Then run `./gradlew assembleRelease`. Without that file the release build is left unsigned.

The signing key of the published APK is not in this repository. A build signed with another key cannot be installed over the published one; remove the app first.

## Libraries

- [libadb-android](https://github.com/MuntashirAkon/libadb-android) for the ADB connection and pairing
- [Conscrypt](https://github.com/google/conscrypt) for TLS 1.3
- [Bouncy Castle](https://www.bouncycastle.org/) for the app's certificate

Each is used under its own licence.

## Licence

Tier Toggle is free software under the GNU General Public License, version 3. You may use, change and share it, and anything you publish that is built from it must stay under the same licence. See [LICENSE](LICENSE).
