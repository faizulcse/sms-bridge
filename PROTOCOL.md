# SMS Bridge protocol (version 1)

SMS Bridge is an Android app. It passes every SMS the phone receives to any
Bluetooth Low Energy client that subscribes. The phone is the **peripheral**
(GATT server) and your program is the **central**.

## GATT layout

| Item | UUID | Properties |
|---|---|---|
| Service (in the advertisement) | `184f1a5b-8e3a-49b2-8e9c-1ad5106638aa` | primary |
| SMS characteristic | `184f1a5b-8e3a-49b2-8e9c-1ad5106638ab` | Notify (CCCD `0x2902`) |
| Info characteristic | `184f1a5b-8e3a-49b2-8e9c-1ad5106638ac` | Read |

The device name is in the scan response.

## SMS characteristic

- Each SMS is one UTF-8 JSON object followed by `\n`:
  `{"from":"MyBank","body":"Your login code is 482913","at":1765700000000}`
- It is split over as many notifications as needed (MTU − 3 bytes each),
  only between characters. Collect the bytes until `\n`, then parse the line.
- Fields:
  - `from`: 1–100 UTF-16 units.
  - `body`: up to 2000 UTF-16 units.
  - `at`: when the phone received it, in ms since 1970.
- Ignore fields you do not know: new ones may be added within a protocol
  version.

## Info characteristic

`{"app":"sms-bridge","version":"1.0.0","protocol":1,"device":"Redmi Note 11"}`.
Warn the user if `protocol` is higher than the version you were written for.

## Access

- The first time a client turns on notifications, the phone asks
  "Send SMS to <name>?". Nothing is sent until the user taps Allow. The answer
  is remembered by the client's Bluetooth address.
- With **Require Bluetooth pairing** on in the app, the CCCD needs an
  encrypted link: turning on notifications triggers pairing.
- SMS that arrive while no approved client listens are kept for 2 minutes
  (at most 20), then sent to the next client that subscribes.

## Wi-Fi

App 1.1.0 and later (see `PLAN.md` section 11), when **Connect over** is
Wi-Fi (the default). Same SMS lines as Bluetooth, over TLS on the local network.
The phone is the server.

### Finding the phone

- mDNS service `_smsbridge._tcp` with TXT records:
  - `v`: protocol version (`1`).
  - `id`: first 16 hex of the SHA-256 fingerprint of the phone's certificate.
  - `name`: the device name (`Redmi Note 11`).
- Or the `IP:port` the app shows.

### Connection

- TLS 1.3. The certificate is self-signed: check its SHA-256 fingerprint
  against the one you saved at pairing (or, before pairing, against the
  check code the user compares), not against a certificate authority.
- Then UTF-8 JSON objects, one per line ending in `\n`, both ways. Every
  object has a `type`. Ignore types and fields you do not know.

| Direction | Line | When |
|---|---|---|
| client → phone | `{"type":"pair","code":"482913","name":"Office Mac"}` | First time. `code` is the 6-digit code the app shows (2 minutes, one use, 5 tries) |
| phone → client | `{"type":"paired","id":"c1f0…","token":"<base64url, 32 bytes>"}` | The code was right. Keep `token` secret; the app now asks the user to allow the computer |
| client → phone | `{"type":"hello","token":"…","name":"Office Mac"}` | Every later connection, first line |
| phone → client | `{"type":"info","app":"sms-bridge","version":"1.1.0","protocol":1,"device":"Redmi Note 11","approved":true}` | After `paired` or a valid `hello`. `approved` false: wait, SMS come once the user allows |
| phone → client | `{"type":"sms","from":"MyBank","body":"Your login code is 482913","at":1765700000000}` | Each SMS, same fields and limits as over Bluetooth |
| both | `{"type":"ping"}` → `{"type":"pong"}` | The phone pings every 15 s; 2 missed pongs close the link. Clients may ping too |
| phone → client | `{"type":"error","code":"unauthorized"}` | Bad or revoked token, wrong or expired code; the socket closes. Other codes: `pairing_closed`, `too_many_tries`, `protocol` |

### Access

- Pairing needs the code on the phone's screen, and the user's Allow
  (like the Bluetooth approval). **Remove** in the app revokes the token.
- The backlog (2 minutes, at most 20) is shared with Bluetooth.

## Examples

Web Bluetooth (Chrome or Edge, from a click):

```js
const SERVICE = '184f1a5b-8e3a-49b2-8e9c-1ad5106638aa';
const device = await navigator.bluetooth.requestDevice({ filters: [{ services: [SERVICE] }] });
const service = await (await device.gatt.connect()).getPrimaryService(SERVICE);
const info = await service.getCharacteristic('184f1a5b-8e3a-49b2-8e9c-1ad5106638ac');
console.log(new TextDecoder().decode(await info.readValue()));
const sms = await service.getCharacteristic('184f1a5b-8e3a-49b2-8e9c-1ad5106638ab');
const decoder = new TextDecoder();
let pending = '';
sms.addEventListener('characteristicvaluechanged', (e) => {
  pending += decoder.decode(e.target.value, { stream: true });
  let nl;
  while ((nl = pending.indexOf('\n')) >= 0) {
    console.log(JSON.parse(pending.slice(0, nl)));
    pending = pending.slice(nl + 1);
  }
});
await sms.startNotifications();
```

Python ([bleak](https://github.com/hbldh/bleak)):

```python
import asyncio, json
from bleak import BleakClient, BleakScanner

SERVICE = "184f1a5b-8e3a-49b2-8e9c-1ad5106638aa"
SMS = "184f1a5b-8e3a-49b2-8e9c-1ad5106638ab"
INFO = "184f1a5b-8e3a-49b2-8e9c-1ad5106638ac"

async def main():
    device = await BleakScanner.find_device_by_filter(lambda d, ad: SERVICE in ad.service_uuids)
    async with BleakClient(device) as client:
        print((await client.read_gatt_char(INFO)).decode())
        buf = bytearray()
        def on_data(_, data: bytearray):
            buf.extend(data)
            while b"\n" in buf:
                line, _, rest = buf.partition(b"\n")
                buf[:] = rest
                print(json.loads(line.decode()))
        await client.start_notify(SMS, on_data)
        await asyncio.Event().wait()

asyncio.run(main())
```
