# SMS Bridge

An Android app that passes the SMS your phone receives to your computers, so
automated tests can read one-time codes (OTP) without a cable or USB
debugging. It is the phone side of the **Phone OTP** feature in
[pw-dashboard](https://github.com/faizulcse/pw-dashboard), and any program
that speaks its [protocol](PROTOCOL.md) can use it.

- **Wi-Fi** (the default): computers on the same network pair once with a
  6-digit code; the link is encrypted (TLS) and comes back by itself.
- **Bluetooth LE**: for networks that block phone-to-computer traffic; a
  browser tab (Chrome or Edge) connects through Web Bluetooth.

One connection type at a time: choose it under **Connect over**.

## Install

Android 8.0 (API 26) or later. Download
**[the latest APK](https://github.com/faizulcse/sms-bridge/releases/latest/download/app-release.apk)**
([all releases](https://github.com/faizulcse/sms-bridge/releases)), or build
it yourself (see [Build](#build)). Install it by opening the file on the
phone (allow installing from that source), or with `adb install app-release.apk`.

A debug build you made yourself is signed with another key: uninstall it
before installing a release (that also removes its settings and paired
computers).

Open the app and tap **Start**. It asks for:

| Permission | Why |
|---|---|
| Receive SMS | To see each SMS as it arrives (it never reads the inbox) |
| Notifications | The bridge runs as a foreground service with a notification |
| Nearby devices (Bluetooth) | Only when Connect over is Bluetooth |
| Battery optimisation (optional) | So the phone does not stop the bridge in the background |

Then open **Phone settings** in the app: many phones (Xiaomi, Samsung,
OnePlus, Oppo, Vivo, Huawei…) stop apps in the background, and the app
shows what to allow once.

## Connect a computer

### Wi-Fi

1. In the app: **Connect over: Wi-Fi**, **Start**, then **Pair a computer
   over Wi-Fi**. The phone shows a 6-digit code, a check code and its
   address for 2 minutes.
2. On the computer (in pw-dashboard: Phone OTP → Connections → **Wi-Fi
   (app)**): choose the phone, check that the check code matches the phone,
   and type the 6-digit code.
3. On the phone: tap **Allow**.

The phone and the computer must be on the same network, and the network must
let them talk to each other (guest and office Wi-Fi often do not).

### Bluetooth

1. In the app: **Connect over: Bluetooth**, **Start**.
2. On the computer (in pw-dashboard: Phone OTP → Connections →
   **Bluetooth (app)**): **Connect**, pick the phone in the browser's list.
3. On the phone: tap **Allow**.

After **Stop** and **Start** in the app the phone has a new Bluetooth
address: click **Connect** again on the computer.

## Privacy and security

- Only computers you allowed get SMS. **Remove** under Computers revokes one.
- Wi-Fi: TLS with a key made in the phone's Android Keystore; the computer
  pins it. A paired computer proves itself with a token; the phone keeps
  only its SHA-256 hash.
- The app keeps no message text: **Recent** shows senders and times only.
- **Filter** limits what is passed on: only some senders, or only messages
  with a 4–8 digit code.

## Build

JDK 17 and the Android SDK (`local.properties` with `sdk.dir`, or
`ANDROID_HOME`):

```sh
./gradlew testDebugUnitTest assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

A signed release build needs a keystore: copy `keystore.properties.example`
to `keystore.properties` (git ignores it), fill it in, then run
`./gradlew assembleRelease` (`app/build/outputs/apk/release/app-release.apk`).
Without it, the release APK comes out unsigned.

Debug builds also accept two adb shortcuts for scripted checks:
`adb shell am start -n io.github.faizulcse.smsbridge/.MainActivity --ez sendTest true`
(sends a test SMS) and `--ez openPairing true` (opens Wi-Fi pairing and logs
the code). Release builds ignore them.

## Documents

- [PROTOCOL.md](PROTOCOL.md): the Bluetooth and Wi-Fi protocol, for writing
  your own client.
- [PLAN.md](PLAN.md): design notes and what was checked on a real phone.

## License

[MIT](LICENSE)
