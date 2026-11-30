# Airwire

An Android test app that checks whether a phone (made for the Galaxy S25, works on any Android 13+ phone) can **receive BLE data from a computer**.

The phone runs a GATT server and advertises the Airwire service. The computer connects as a BLE central and writes data to it. The phone checks what arrives and replies over notifications, so the computer can confirm each message got through intact.

Why this direction: Python BLE libraries such as `bleak` only support the central role reliably on macOS, while Android handles the peripheral role well. Data still flows computer → phone.

## Phone app

```
gradle assembleDebug      # Gradle 9.x, JDK 17, Android SDK 36
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A prebuilt APK is attached to each GitHub release.

1. Open **Airwire** and allow *Nearby devices*. Turn Bluetooth on if asked.
2. The status shows **Advertising — waiting for the Mac**.
3. When the computer connects, the status turns to **Connected** and shows frames, bytes, live KB/s, MTU, the last message and the last burst report. Everything is also written to the log.

The screen stays on while the app is open. Leaving the app stops the server.

### Bluetooth trace

Every launch writes a full trace to `Android/data/com.ktaolab.airwire/files/airwire-YYYYMMDD-HHMMSS.log`, and **Share log** sends it from the phone. It records:

- the phone, its Bluetooth adapter, bonded devices, and devices that were already connected at launch
- the GATT layout as registered, with attribute handles, and every advertising start or failure
- every connection change, MTU change and PHY change, each with the status code, device type (LE, classic or dual) and bond state
- every write the phone receives (`⇐ WRITE`): request id, with or without response, prepared or not, opcode, and a hex dump; plus the `sendResponse` result
- every CCCD read and write (`⇐ DESC WRITE`), i.e. whether and how the Mac subscribed
- every reply (`⇒ NOTIFY`): the `notifyCharacteristicChanged` return code, then `onNotificationSent` with its status and delay; replies with no callback after 2 s are logged as STUCK

The screen shows the same lines, except per-packet burst writes, which go only to the file.

## Mac script spec

The Mac side is a Python 3.9+ script (suggested name `airwire.py`, using `bleak`). It is not in this repo yet; this section is what it must implement.

### GATT layout

| Item | UUID | Properties |
|---|---|---|
| Service | `25d40001-dd51-4817-bfa7-f1e37516228a` | advertised in the primary ADV packet |
| RX (Mac → phone) | `25d40002-dd51-4817-bfa7-f1e37516228a` | write, write-without-response |
| TX (phone → Mac) | `25d40003-dd51-4817-bfa7-f1e37516228a` | notify (CCCD `0x2902`) |

The phone's device name is in the scan response when it fits. **Find the phone by the service UUID, not by name.** macOS often hides or caches names.

### Framing

Each GATT write or notification is one frame, `[opcode: u8][payload]`. Integers are little-endian. A frame must fit in `MTU − 3` bytes; in bleak, use `char.max_write_without_response_size`. macOS negotiates the MTU on its own, usually 185 or more.

**Mac → phone (write to RX)**

| Op | Name | Payload | Write type |
|---|---|---|---|
| `0x01` | TEXT | UTF-8 chunk, more chunks follow | with response |
| `0x11` | TEXT_END | final UTF-8 chunk (may be empty) | with response |
| `0x02` | PING | opaque bytes, e.g. `u32 id` | without response |
| `0x03` | BURST_START | `u32 count`, `u16 packet_size` | with response |
| `0x04` | BURST_PKT | `u32 seq`, then filler where `frame[i] = (seq + i) & 0xFF` for `i ≥ 5` | without response |
| `0x05` | BURST_END | — | with response |

**Phone → Mac (notify on TX)**

| Op | Name | Payload |
|---|---|---|
| `0x81` | TEXT_ACK | `u32 length`, `u32 crc32` of the reassembled UTF-8 bytes |
| `0x82` | PONG | the PING payload echoed back unchanged |
| `0x85` | BURST_REPORT | 7 × `u32`: `received, expected, corrupt, out_of_order, duplicates, bytes, elapsed_ms` |

Notes:
- A message is split into `TEXT` chunks followed by one `TEXT_END`. Send them with response so they stay in order. Long writes (prepared writes) are also accepted and are treated as a single frame.
- BURST_REPORT is 29 bytes, so it needs an MTU of 32 or more. `elapsed_ms` runs from the first to the last packet, as measured on the phone.
- Subscribe to TX before sending anything; otherwise the Mac drops the replies. Since v0.2 the phone always sends replies, to the device that wrote the frame, and logs `→ TEXT_ACK sent` / `→ BURST_REPORT sent`.

### Commands

| Command | Behaviour |
|---|---|
| `scan [--timeout 10]` | List devices advertising the service, with name, address/UUID and RSSI. |
| `send TEXT` / `send --file PATH` / `send -` (stdin) | Send one message, wait up to 5 s for TEXT_ACK, check that length and CRC32 match, print OK or a mismatch. |
| `chat` | Interactive: each line typed is sent as one message and its ACK is shown. |
| `ping [-n 20]` | Round-trip latency: send `u32 id`, wait for the matching PONG, print min/avg/p95/max and the count of timeouts. |
| `burst [-n 1000] [-s SIZE]` | Throughput and loss. `SIZE` defaults to the largest frame that fits. Send START, then N packets without response, then END, and wait for the REPORT. Print sent vs received, loss %, corrupt, out-of-order, duplicates, phone-side KB/s and Mac-side KB/s. |
| `test` (default) | Full check: connect, 10 pings, a short Unicode message, a ~4 KB multi-chunk message, a 500-packet burst. Print PASS/FAIL per step and exit non-zero on any failure. |

Common options: `--address` to skip scanning, and `--timeout` for scanning and connecting. When a command finishes, disconnect cleanly.

### macOS notes

- The terminal app that runs the script needs Bluetooth access: **System Settings › Privacy & Security › Bluetooth**.
- On macOS, `bleak` gives a CoreBluetooth UUID instead of a MAC address. `--address` must take that UUID.

## Status

| Part | State |
|---|---|
| Android app | v0.4: on an S25 it receives messages; replies not yet confirmed on the Mac (v0.4 adds a full Bluetooth trace to debug this) |
| Mac script | spec only (above) |
