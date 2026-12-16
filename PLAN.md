# SMS Bridge (Android): plan

**SMS Bridge** is a general Android app. It passes each SMS the phone
receives, over Bluetooth Low Energy, to any computer or app that subscribes.

Its first user is the pw-dashboard **Phone OTP → Bluetooth** tab: tests read
one-time codes without a USB cable or USB debugging. The dashboard side is
done (branch `bluetooth-otp`, commit `baf5218`).

**Wi-Fi mode** (section 11, app 1.1.0): the same SMS over TLS on the local
network, held by the dashboard's server instead of a browser tab. Connect
over Wi-Fi is the default.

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

## 11. Wi-Fi mode

Status: **built** (app 1.1.0, pw-dashboard branch `bluetooth-otp`). W1–W7
checked on the Redmi Note 11 (TLS 1.3 with the Keystore key, mDNS, pairing,
wrong and reused codes refused, approval, SMS, ping/pong, Try it and History
through the dashboard); W8 (screen off 10 min, IP change) still to do.
Debug builds only: `am start -n io.github.faizulcse.smsbridge/.MainActivity
--ez openPairing true` opens pairing and logs the code, for scripted checks. Bluetooth stays; Wi-Fi is a second way to
reach the same computers, chosen per computer. Protocol details are in
`PROTOCOL.md` → *Wi-Fi (planned)*.

### 11.1 Why

- **No browser tab needed.** Over Bluetooth the link lives in a Chrome tab
  (Web Bluetooth). Over Wi-Fi the pw-dashboard **server** holds the link, so
  tests get OTPs with every tab closed, including runs started from a
  terminal (the dashboard server must still run).
- **Range and steadiness:** anywhere on the same network, no BLE supervision
  timeouts, no Chrome GATT cache.
- **Not adb:** no Developer options, no Wireless debugging pairing, no port
  that changes on every reboot.

### 11.2 Decisions

| Topic | Decision | Why |
|---|---|---|
| Who is the server | **The phone** listens; the computer connects to it | The dashboard keeps listening on 127.0.0.1 only and opens no port on the Mac |
| Transport | **TLS 1.3 over TCP**, one JSON object per line (`\n`), the same SMS lines as Bluetooth | Android has no WebSocket server and the app takes no third-party libraries; Node (`tls`) and Python (`ssl`) speak it with the standard library. Browsers cannot connect directly: that is fine, the dashboard's server does |
| Port | Any free port, announced over mDNS; the last address is remembered | No fixed port to clash; mDNS finds it again after an IP change |
| Discovery | Android `NsdManager` registers `_smsbridge._tcp` with TXT `v` (protocol), `id` (key fingerprint, first 16 hex), `name` (device) | Platform API; clients find the phone by name, not by IP |
| Fallback | Manual `IP:port` entry on the computer | Some networks block mDNS |
| Phone identity | An EC P-256 key made once in the **Android Keystore** (never leaves the phone), with its self-signed certificate | Clients pin its SHA-256 fingerprint: no certificate authority, no warnings, no man in the middle after pairing |
| Pairing | The app shows a **6-digit code** (2 minutes, one use) and a **check code** (6 characters from the key fingerprint). The computer's screen shows the check code it sees; the user compares both and types the 6 digits | The computer has no camera for a QR code; comparing the check code is what stops a spoofed phone on the network during pairing |
| After pairing | The phone gives the computer a 32-byte **token** (kept on the phone as a SHA-256 hash only) | Each later connection sends the token; Remove in the app revokes it |
| Approval | Same as Bluetooth: the first time a computer pairs, the app asks "Send SMS to <name>?" | One model for both transports |
| Liveness | `ping` / `pong` lines every 15 s; 2 missed = link lost; the client reconnects (1, 2, 4, 8, then every 15 s) | Catches Wi-Fi sleep and roaming fast |
| Backlog | The same one (2 minutes, at most 20), shared with Bluetooth; flushed to whichever approved computer comes first | Nothing new to learn |
| Default transport | **Wi-Fi**, with a **Connect over** setting: Wi-Fi or Bluetooth, one at a time | Wi-Fi needs no browser tab and no Bluetooth; the setting keeps Bluetooth for networks that block phone-to-computer traffic |

### 11.3 How the app changes

- **`WifiServer.kt`** (new): `SSLServerSocket` from the Keystore key, one
  thread per client (few clients), reads `hello`/`pair`/`pong`, writes
  `info`/`sms`/`ping`. SMS go through the same `submit()` → per-computer
  delivery tracking (the test dialog reports Wi-Fi computers too).
- **`NsdAnnouncer.kt`** (new): registers and unregisters the service with
  the bridge; re-registers when the network changes.
- **Connect over** (a setting on the main screen, saved in prefs):
  - **Wi-Fi** (the default): the bridge serves computers over Wi-Fi only.
    Bluetooth stays off, so no advertising and no Bluetooth permission
    needed.
  - **Bluetooth**: as before Wi-Fi existed; Wi-Fi off.
  - Never both at once (decided: one transport at a time keeps the setup
    and the status simple).
  - Changing it restarts the bridge with the new choice. Already-paired
    and approved computers stay paired on both transports.
- **Service:** starts the transports that **Connect over** names. Holds a
  `WifiLock` while a Wi-Fi computer is connected so the screen-off phone
  keeps Wi-Fi up. With Wi-Fi chosen but the phone not on Wi-Fi, the status
  card says "Not on Wi-Fi: join a network, or choose Bluetooth" and the
  bridge waits for a network.
- **Screen:**
  - Status card: "Connected" lists computers by transport
    ("Mac · Wi-Fi", "Mac · Bluetooth").
  - **Pair a computer over Wi-Fi**: shows the 6-digit code, the check code
    and a 2-minute countdown.
  - Computers: transport shown; **Remove** also revokes the Wi-Fi token.
  - Address line: `192.168.1.2:41234` for manual entry.
- **Permissions:** `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`,
  `WAKE_LOCK`. No new runtime prompt on Android 13. The foreground service
  keeps type `connectedDevice`.
- **Storage:** paired computers in the existing prefs (id, name, token hash,
  paired at, last seen).

### 11.4 How pw-dashboard changes

| Area | Change | Files |
|---|---|---|
| Source | New `app-wifi` ("Wi-Fi (SMS Bridge app)"); the adb one is shown as "Wi-Fi (adb)". Saved settings keep working | `src/shared/otp.ts` |
| Discovery | Browse `_smsbridge._tcp` (dependency: `multicast-dns`, small, no native code) plus manual `IP:port` | new `src/server/appWifi.ts` |
| Link | `tls.connect` with the fingerprint pinned (`checkServerIdentity`), `hello` with the token, JSON lines in, ping/pong, reconnect loop | `appWifi.ts` |
| Pairing | Routes: list phones found, pair (code), unpair, status. Pairing (phone id, name, fingerprint, token) saved in the data folder with mode 0600: the first secret the dashboard stores | `src/server/app.ts`, new `appWifiPairing.ts` |
| Inbox | Wi-Fi SMS go into the same in-memory inbox as Bluetooth, tagged with the transport, so Try it, Received, History work unchanged | `bt-inbox.ts` → app inbox, `app.ts` |
| Tests | Read app SMS from the dashboard as Bluetooth does; `PW_DASHBOARD_OTP_APP` added, `PW_DASHBOARD_OTP_BT` kept | `src/otp/index.ts` |
| Page | Fourth row in Connections with Pair / Manage, a pairing dialog (phones found, check code, 6-digit code), status banner, Read SMS from option, History and CSV connection value | `PhoneOtpPage.tsx`, `src/web/lib/api.ts` |
| Docs | Setup, security (stored token, same network only), CHANGELOG | `README.md`, `CHANGELOG.md` |

Unchanged: `receiveOtp` / `waitForOtp` / `smsMark`, OTP settings fields,
History, USB, adb Wi-Fi and Bluetooth.

### 11.5 Security

- Encrypted always (TLS 1.3); the phone's key never leaves the Keystore.
- Only paired, approved computers get SMS; an unknown or revoked token gets
  `{"type":"error","code":"unauthorized"}` and the socket closes.
- Pairing needs the code shown on the phone (2 minutes, one use, 5 wrong
  tries end it). The check code comparison guards against a spoofed phone on
  the network; the plan accepts the risk of a user who skips it on a hostile
  network, and the README says so.
- The token on the computer is a secret: stored 0600 in the dashboard's data
  folder, never logged, never sent to the browser.
- The phone listens only while the bridge runs and Wi-Fi mode is on.

### 11.6 Milestones

| # | What | Done when |
|---|---|---|
| W1 | Keystore key + `SSLServerSocket` + `info` line | `openssl s_client -connect <phone>:<port>` completes TLS 1.3 and shows the fingerprint the app shows |
| W2 | mDNS announcement | `dns-sd -B _smsbridge._tcp` on the Mac lists the phone; it comes back after Wi-Fi off/on |
| W3 | Pairing + token + approval | A Python script pairs with the code, reconnects with the token; a wrong token is refused; Remove revokes |
| W4 | SMS lines + ping/pong + delivery tracking + backlog | The test SMS reaches the script; the dialog says Sent; Wi-Fi off on the Mac: the dialog says why it failed |
| W5 | Screen: **Connect over** (Wi-Fi default, or Bluetooth), pairing view, transport in status and Computers | Screenshots on the Redmi; switching Connect over restarts the bridge on the chosen transports |
| W6 | Dashboard: discovery, pairing dialog, link, inbox | Pair from Connections; Try it shows the test code with every other tab closed |
| W7 | Dashboard: source, settings, History, banner, docs | A Playwright test with `receiveOtp` and `source: 'app-wifi'`, started from the dashboard, passes with no dashboard tab open |
| W8 | Robustness | Screen off 10 min, phone IP change, dashboard restart: the link comes back by itself and an SMS still arrives |

### 11.7 Risks and open points

- **Keystore key for a TLS server:** checked (W1): a custom
  `X509ExtendedKeyManager` serves the AndroidKeyStore key; TLS 1.3 works
  with Node's `tls`.
- **Client isolation:** office and guest Wi-Fi often block phone↔computer
  traffic; nothing to do but say so (and fall back to Bluetooth or USB).
- **Doze and HyperOS:** Wi-Fi may sleep with the screen off. The `WifiLock`,
  the battery exemption and the Xiaomi settings already in the app should
  hold; W8 checks it.
- **mDNS blocked:** manual `IP:port`; the dashboard also tries the last known
  address first.
- **Android 17 local network permission:** apps targeting it will need a
  runtime permission for LAN access. Not needed at `targetSdk 36`; revisit
  when raising it.
- **Bluetooth after Stop and Start (checked 2026-12-16, Redmi + MacBook):**
  the phone comes back with a new Bluetooth address, which a Mac (so Chrome)
  does not recognise unless the two are paired. Paired, the Mac does find it
  again, but it also asks for a classic Bluetooth pairing at once, which the
  phone shows as a notification; unanswered for 30 s, Android drops the
  whole pairing. So pairing stays off by default and Bluetooth needs one
  Connect after the app restarts; Wi-Fi comes back by itself. Kept: a paired
  computer's subscription survives Stop and Start (`pairedSubscribed`).
- **Decided:** Wi-Fi is the default transport; **Connect over** lets the
  user choose Bluetooth instead. Never both at once.
- **Existing installs** start on Wi-Fi too after the update: a Bluetooth
  user chooses Bluetooth once (approved computers are kept).
