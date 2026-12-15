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
