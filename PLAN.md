# SMS Bridge (Android): plan

**SMS Bridge** is a general Android app. It passes each SMS the phone
receives, over Bluetooth Low Energy, to any computer or app that subscribes.

Its first user is the pw-dashboard **Phone OTP → Bluetooth** tab: tests read
one-time codes without a USB cable or USB debugging. The dashboard side is
done (branch `bluetooth-otp`, commit `baf5218`).

Nothing in the app is tied to pw-dashboard: no dashboard name, no dashboard
logic. Any program that speaks the protocol below can use it (section 10).

## 1. The protocol (what pw-dashboard already expects)

| Item | Value |
|---|---|
| Role | The phone is the BLE **peripheral** (GATT server); Chrome/Edge on the computer is the central (Web Bluetooth) |
| Advertised service | `184f1a5b-8e3a-49b2-8e9c-1ad5106638aa` (must be in the advertisement: the browser's chooser filters on it) |
| SMS characteristic | `184f1a5b-8e3a-49b2-8e9c-1ad5106638ab`, property **Notify**, with the CCCD descriptor `0x2902` |
| Payload | UTF-8 text: one JSON object per SMS, ending in `\n`, split over as many notifications as the MTU needs |
| JSON | `{"from":"MyBank","body":"Your login code is 482913","at":1765700000000}` |
| Limits | `from` 1–100 characters, `body` up to 2000, `at` ms since 1970 (optional; replaced by the arrival time if more than 5 min off) |

Defined in `src/shared/otp.ts` (`BT_SERVICE`, `BT_SMS_CHARACTERISTIC`,
`BtWireSms`) and read by `src/web/lib/bluetooth.ts`. Any change to the
contract changes both sides together.

Additions planned with the app (the dashboard needs small changes for them, see section 6):

| Item | Value |
|---|---|
| Info characteristic | `184f1a5b-8e3a-49b2-8e9c-1ad5106638ac`, **Read**: `{"app":"sms-bridge","version":"1.0.0","protocol":1,"device":"Pixel 7"}` |

## 2. Decisions

- **Names:**
  - App name on the phone: **SMS Bridge**.
  - Package (application id): `io.github.faizulcse.smsbridge`.
  - Info id: `sms-bridge`.
  - All general, so other projects can use the same app.
- **Where:** its own folder next to pw-dashboard (`GitHub/sms-bridge`), a
  self-contained Gradle project with nothing shared with the dashboard's code.
  It can become its own repository. A protocol change must still be made in
  both projects together.
- **Protocol doc:** `sms-bridge/PROTOCOL.md` (written with milestone 2) is the
  reference for every client. The UUIDs are SMS Bridge's, not
  pw-dashboard's.
- **Language and UI:** Kotlin, Jetpack Compose, one screen. No third-party
  libraries beyond AndroidX/Compose: Bluetooth and SMS use the platform APIs.
- **SDK levels:** `minSdk 26` (Android 8), `targetSdk 36`, `compileSdk 36`.
- **Build:** Gradle wrapper, AGP 8.x, JDK 17. This Mac has all of it:
  Android SDK 36 at `~/Library/Android/sdk`, Corretto 17, Gradle 9.1 and
  Android Studio.
- **Distribution:** a signed APK attached to the GitHub release (sideloaded).
  Not on Google Play: Play allows the SMS permissions only for default SMS
  apps and a short list of exceptions, and a test tool is not one of them.

## 3. How the app works

```
SMS arrives ─▶ SmsReceiver (RECEIVE_SMS broadcast)
                 │  joins multipart messages, applies the app's filter
                 ▼
            OtpBridgeService (foreground service, "connected device")
                 ├─ BleAdvertiser: advertises the service UUID while running
                 ├─ GattServer: service + SMS characteristic (+ Info characteristic)
                 │     tracks which computers subscribed (CCCD written)
                 └─ SendQueue: JSON line ▶ chunks of (MTU − 3) bytes ▶ one notification
                       at a time, the next after onNotificationSent
                 ▼
            Chrome on the computer ▶ dashboard server ▶ receiveOtp in tests
```

Components:

1. **`SmsReceiver`**: a manifest-registered receiver for
   `android.provider.Telephony.SMS_RECEIVED`. It uses
   `Telephony.Sms.Intents.getMessagesFromIntent` and joins the parts by
   sender, takes the timestamp from the first part, and hands
   `{from, body, at}` to the service. If the service is not running, the
   message is dropped and counted ("missed while stopped"): the dashboard
   only wants codes for tests waiting right now.
2. **`OtpBridgeService`**: a foreground service with
   `foregroundServiceType="connectedDevice"` and an ongoing notification
   ("SMS Bridge · connected to MacBook" / "SMS Bridge · waiting for a
   connection"). It owns the advertiser, the GATT server and the queue, and
   exposes its state as a `StateFlow` for the UI.
3. **`GattServer`**:
   - Builds the service: the SMS characteristic (Notify + CCCD) and the
     Info characteristic (Read).
   - Tracks subscribed devices from CCCD writes and the MTU per device
     (`onMtuChanged`; 23 until the computer asks for more).
   - Uses `notifyCharacteristicChanged(device, char, false, bytes)` on
     API 33+ and the old form below that.
4. **`SendQueue`**:
   - Encodes the JSON, then splits the UTF-8 bytes on character boundaries
     into chunks of MTU − 3 bytes.
   - Sends one chunk per `onNotificationSent`, to every subscribed computer.
   - A message that arrives while nobody is subscribed is kept for 2 minutes
     (at most 20 messages) and sent when a computer subscribes, so an SMS
     that comes during a reconnect is not lost.
5. **`BleAdvertiser`**:
   - Advertises with `ADVERTISE_MODE_LOW_LATENCY`, connectable, with the
     128-bit service UUID in the advertisement and the device name in the
     scan response (the 31-byte limit).
   - Restarts after Bluetooth is turned off and on (`ACTION_STATE_CHANGED`).
6. **`MainActivity`** (Compose), one screen:
   - **Status**: Bluetooth on/off, advertising, connected computer(s), SMS
     sent today.
   - **Start / Stop** passing SMS.
   - **Send a test SMS**: queues
     `{"from":"SMS Bridge","body":"Test code 123456"}` so the link can be
     checked without a real SMS. In pw-dashboard it shows in the Received
     list.
   - **Recent**: the last 20 messages sent (sender, time, sent/queued).
     Never the text.
   - **Filter** (optional): only senders containing … (comma-separated),
     and/or only messages with a 4–8 digit number. Default: every SMS.
   - **Permissions**: what is missing, with a button per permission, and the
     battery optimisation exemption.

## 4. Permissions

| Permission | Why | Asked |
|---|---|---|
| `RECEIVE_SMS` | Get SMS as they arrive | at runtime |
| `BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT` (API 31+) | Advertise and run the GATT server | at runtime |
| `BLUETOOTH`, `BLUETOOTH_ADMIN` (`maxSdkVersion 30`) | The same on Android 8–11 | at install |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE` (API 34+) | Keep running with the screen off | at install |
| `POST_NOTIFICATIONS` (API 33+) | The service's notification | at runtime |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | Doze would stop the service | the system dialog, optional |

`<uses-feature android:name="android.hardware.bluetooth_le" android:required="true"/>`.
The app also checks `BluetoothAdapter.isMultipleAdvertisementSupported`: a
few phones cannot be a BLE peripheral, and the app says so plainly.

## 5. Security

Anything within Bluetooth range that connects could otherwise subscribe and
read the SMS, so:

- **Pairing required:** the CCCD of the SMS characteristic is
  `PERMISSION_WRITE_ENCRYPTED`. Subscribing then needs a bonded, encrypted
  link, and the first connection shows the system pairing prompt on both the
  phone and the Mac.
- **Approve each computer:** the first time a bonded computer subscribes,
  the app asks "Send SMS to <name>?", and remembers the answer by device
  address. Forgotten computers are listed and can be removed.
- **Minimal forwarding:** only while the service runs. Messages queued for
  2 minutes at most, nothing stored on disk. The text is never logged
  (Logcat shows sender and length only).
- **Filter** (section 3) to forward only OTP-like messages.

To verify early (milestone 2): that Chrome on macOS handles the pairing
prompt when `startNotifications()` hits an encrypted CCCD. If it does not,
fall back to the in-app approval with a 6-digit code shown in the app and
typed on the dashboard. That needs a write characteristic and a dashboard
change.

## 6. Dashboard changes that come with the app

- Read the Info characteristic after connecting. Show the app version, and
  a warning when `protocol` is newer than the dashboard knows.
- If pairing does not work through Web Bluetooth (section 5), add the code
  prompt.
- Link to the APK on the Bluetooth tab ("Get the Android app").
- README: install steps (allow installs from this source, grant the
  permissions, Start, Connect).

## 7. Milestones

| # | What | Done when |
|---|---|---|
| 1 | Project skeleton: Gradle wrapper, manifest, Compose screen, `./gradlew assembleDebug` | The debug APK installs with `adb install` and opens |
| 2 | Advertising + GATT server + **Send a test SMS** | Dashboard: Connect lists the phone, the test message shows in Received with code 123456 |
| 3 | Chunking + queue + MTU | A 2000-character body arrives whole at MTU 23 and at 185+ (unit test for the chunker; manual check) |
| 4 | `SmsReceiver` + multipart joining + filter | A real SMS (and a 2-part one) reaches the dashboard. **Try it** shows its code |
| 5 | Foreground service, Bluetooth on/off, reconnects | Screen off for 10 min, then an SMS still arrives. Bluetooth toggled: advertising resumes, the dashboard reconnects |
| 6 | Pairing + per-computer approval (section 5) | A second, unapproved computer cannot subscribe |
| 7 | Info characteristic + dashboard changes (section 6) | The Bluetooth tab shows "SMS Bridge 1.0.0" |
| 8 | Release: signing key (kept out of git), `assembleRelease`, APK on the GitHub release, README | A fresh phone installs from the release and passes milestone 4 |
| 9 | End to end | A Playwright test with `receiveOtp` and `source: 'bluetooth'`, started from the dashboard, passes |

## 8. Testing

- **JVM unit tests:**
  - The JSON encoder: escaping, and `from`/`body` limits cut as the
    dashboard expects.
  - The chunker: UTF-8 emoji and Bangla text split only between characters;
    chunks joined equal the input.
  - Multipart joining.
  - The filter.
- **Manual, with the dashboard:**
  - Connect, the test SMS, a real SMS, Try it.
  - Chrome's `chrome://bluetooth-internals` to inspect the service.
  - nRF Connect (on a second phone) to check the advertisement and the
    characteristic without the dashboard.
- **Phones:** at least one Android 14+ device (foreground service types)
  and, if available, one Android 8–11 device (legacy permissions).

## 9. Risks and open points

- **New Android limits on reading OTP SMS:** recent Android versions have
  been tightening apps' access to OTP messages. Check on the target
  Android version, at milestone 4, that a sideloaded app with RECEIVE_SMS
  still gets OTP SMS right away. If it does not:
  - Option 1: use a notification listener (reads the SMS app's
    notifications). It needs the Notification access setting.
  - Option 2: run the app as the default SMS app, on a dedicated test
    phone only.
- **Vendor battery savers** (Xiaomi, Samsung, Oppo): they may kill the
  service despite the exemption. The app links to the vendor's "don't
  optimise" setting when it detects one.
- **Phones without BLE peripheral support:** detected, with a clear
  message; no workaround.
- **Chrome GATT cache:** changing the service layout during development
  may need "Forget" in Chrome's device list, or toggling Bluetooth on the
  Mac.
- **Question for you before building:** which phone(s) and Android
  versions it will run on.

## 10. Using SMS Bridge from other applications

- **Any BLE central can subscribe:**
  - A web page (Web Bluetooth, as pw-dashboard does).
  - Node (`@abandonware/noble`), Python (`bleak`), or another phone.
- **Every client does the same:**
  1. Scan for the service UUID and connect.
  2. Read the Info characteristic to check `protocol`.
  3. Turn on notifications on the SMS characteristic (pairing happens here,
     see section 5).
  4. Collect bytes until `\n` and parse each line as JSON.
- **Approval:** each client computer is approved once in the app (section
  5), so one phone can serve several tools in turn.
- **Several clients at once** all get every SMS.
- **Examples:** `PROTOCOL.md` gets short ones for Web Bluetooth and Python
  (bleak), so another project can start in minutes.
- **Compatibility:** changes to the protocol stay backward compatible within
  a `protocol` number: new JSON fields may appear, and clients ignore fields
  they do not know.
