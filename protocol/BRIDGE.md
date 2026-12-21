# The STRIDE bridge protocol

**Status: implemented, not yet walked with an app.** The bridge firmware is `bridge/ftms-bridge`;
STRIDE's side is `AppLink.kt` (the link), `FtmsCodec.kt` (the bytes) and `AppMode.kt` (the rules
below), wired into the walk as the **App** choice on the start screen. Port and secret are under
Settings → Treadmill → Training app bridge. This describes how a small Bluetooth board (the
"bridge") lets a fitness app drive the treadmill through STRIDE. Everything marked **OBSERVED** was
seen with Runna against the sniffer in `bridge/ftms-sniffer` on 2026-12-20. Everything else is
design and may change.

## Why a bridge

Apps such as Runna and Zwift drive treadmills over Bluetooth FTMS (Fitness Machine Service). The
app is the central and the treadmill is a peripheral. The X22i console's radio cannot advertise, so
it cannot be a peripheral. A separate board with Bluetooth and Wi-Fi plays the peripheral and
relays to STRIDE over the network:

```
app (phone) ⇄ Bluetooth FTMS ⇄ bridge (ESP32-S3) ⇄ Wi-Fi / TCP ⇄ STRIDE ⇄ USB ⇄ board
```

**The bridge is thin.** It owns the Bluetooth link and the GATT table, and nothing else. It does
not interpret commands, keep a model of the treadmill or apply limits. It passes Control Point
writes to STRIDE as raw bytes, and passes STRIDE's values and notifications to the app. All
meaning and all safety rules live in STRIDE, next to the board code that is tested on hardware.
So any board with Bluetooth LE and Wi-Fi can be a bridge, and every bridge behaves the same.

## Transport

- STRIDE listens on TCP. The bridge connects to it. The port is configurable; the default is 5741.
- STRIDE's address is configured on the bridge for now (a DHCP reservation keeps it stable).
  Discovery, such as mDNS, comes later.
- One bridge connection at a time. A second connection is refused while one is authenticated.
- **Framing:** one message per line, UTF-8, `\n`-terminated, fields separated by single spaces.
  Binary values are uppercase hex without separators, e.g. `029001`. Lines are short (well under
  256 bytes). A line that does not parse is logged and ignored; it does not end the connection.
  Text was chosen so a session can be read, and typed, with `nc`.

## Authentication

A shared secret, configured in STRIDE's settings and on the bridge. STRIDE challenges and the
bridge answers with an HMAC, so the secret never crosses the network.

```
STRIDE → bridge   STRIDE <proto> <nonce>        nonce: 16 random bytes, hex
bridge → STRIDE   HELLO <proto> <firmware> <mac>
                  mac = HMAC-SHA256(key = the secret's UTF-8 bytes,
                                    message = the nonce's 16 bytes), hex
STRIDE → bridge   OK
             or   DENY <reason>                 then STRIDE closes the connection
```

`<proto>` is this document's version, currently `1`. If the two differ, STRIDE answers
`DENY version` and says so on screen. Until `OK`, STRIDE ignores everything else, and a
connection that has not authenticated within 5 s is closed.

## Liveness

Any message counts as proof of life. A side that has sent nothing for 1 s sends `HB`. A side that
has heard nothing for 3 s treats the link as lost and closes it.

- STRIDE → bridge: Treadmill Data goes out every second during a walk, so `HB` is only needed
  between walks.
- Bridge → STRIDE: the app's commands are sporadic, so this direction is mostly `HB`.

A TCP connection over Wi-Fi can die without either end being told. Liveness is what makes a lost
link a stopped belt within about 3 s instead of never.

## Messages

### Bridge → STRIDE

| Message | Meaning |
|---|---|
| `HELLO <proto> <firmware> <mac>` | Authentication answer, see above |
| `BLE ADVERTISING` | No app connected; the bridge is advertising |
| `BLE CONNECTED <addr>` | An app connected. `<addr>` is the phone's address as seen (often random) |
| `BLE SUBSCRIBED <uuid> <on\|off>` | The app turned notifications or indications on or off for a characteristic |
| `BLE DISCONNECTED <reason>` | The app's link dropped. `<reason>` is the Bluetooth reason code, hex |
| `CP <bytes>` | The app wrote the Control Point. Raw bytes, undecoded |
| `HB` | Heartbeat |

After `OK`, and again whenever it reconnects to STRIDE, the bridge sends its current Bluetooth
state first (`BLE ADVERTISING`, or `BLE CONNECTED` plus its `BLE SUBSCRIBED` lines). STRIDE then
learns that an app is still connected even though the TCP link was lost and restored.

### STRIDE → bridge

| Message | Meaning |
|---|---|
| `STRIDE <proto> <nonce>` | Challenge, see above |
| `OK` / `DENY <reason>` | Authentication result |
| `VALUE <uuid> <bytes>` | Set the value the bridge returns when the app reads `<uuid>`. Sent for every readable characteristic right after `OK`, and again whenever one changes |
| `NOTIFY <uuid> <bytes>` | Send this notification (or indication, for the Control Point) to the app, if it has subscribed. Also updates the value returned on read |
| `HB` | Heartbeat |

The bridge never answers a read by asking STRIDE: it returns the last `VALUE` or `NOTIFY`, so a
read never waits on the network. Before STRIDE has sent a value, a read gets an ATT error.

### The GATT table the bridge serves

The bridge holds the table. STRIDE supplies the contents.

| UUID | Characteristic | Properties | Supplied by STRIDE as |
|---|---|---|---|
| `1826` | Fitness Machine Service | (advertised, with service data: available, treadmill) | — |
| `2ACC` | Fitness Machine Feature | read | `VALUE` |
| `2ACD` | Treadmill Data | notify | `NOTIFY`, every second during a walk |
| `2AD3` | Training Status | read, notify | `VALUE` / `NOTIFY` |
| `2AD4` | Supported Speed Range | read | `VALUE` |
| `2AD5` | Supported Inclination Range | read | `VALUE` |
| `2AD9` | Fitness Machine Control Point | write, indicate | writes → `CP`; responses ← `NOTIFY 2AD9` |
| `2ADA` | Fitness Machine Status | notify | `NOTIFY` |

## What the bridge does on its own

Four things, because each one can only be done at the radio:

0. **It advertises only while STRIDE is reachable** and has supplied the Feature value, so an app
   never connects to a bridge with nothing behind it.

1. **It never drops the app's Bluetooth link because of anything on the network side.**
   *OBSERVED:* Runna does not reconnect mid-workout. After a dropped link it shows "Searching for
   devices…" indefinitely, and only a new workout reconnects. So if the TCP link to STRIDE is lost,
   the bridge keeps the app connected and keeps trying to reach STRIDE.
2. **When the link to STRIDE is lost** (TCP closed, or liveness timeout), the bridge tells the app
   the machine **paused**: Fitness Machine Status `02 02`, then Treadmill Data at speed 0 every
   second. Not "stopped" (`02 01`): *OBSERVED*, Runna ends its workout on `02 01`, and a Wi-Fi
   blip must not end someone's run. STRIDE stops the belt from its side at the same time (see
   below); once it is back, START resumes.
   *OBSERVED* (fake STRIDE killed mid-run): Runna showed the workout paused and still connected;
   the bridge reconnected within 2 s of STRIDE returning and reported Runna still connected; START
   resumed Runna's workout.
3. **Control Point writes while STRIDE is unreachable** are answered at once with result
   `04` (operation failed). Runna ignores responses (*OBSERVED*), but other apps may not.

## What STRIDE does: Bridge mode

Bridge mode ("App" on the start screen, so as not to be confused with 1h8's `Bridge.kt`, the WebView's JavaScript interface) is a walk type next to Casual and HIIT. It is the only mode that listens to the bridge;
outside it, `CP` messages are answered with operation failed, and the belt never moves for an app.

### States

| State | Screen | Belt |
|---|---|---|
| **Waiting** | "Start your training app" (bridge connected, no app yet), or "Bridge not connected" | Stopped. Clock at 0:00 |
| **Ready** | "Training app connected, start your workout in the app" | Stopped |
| **Running** | The usual walk screen, marked as driven by the app | Follows the app |
| **Held** | **"Press START to resume"** and why: stopped by you, or by the safety key | Stopped |
| **Lost** | "Training app disconnected, belt stopped", or "Bridge lost, belt stopped", with **Continue without app** and **End** | Stopped |
| **Ended** | Summary | Stopped |

The phone does not tell the bridge which app is connecting, so the screen says "training app"
rather than a name.

### While running

A Bridge walk is a Casual walk that the app drives:

- **The same walk screen and data** as a Casual walk: time, distance, pace, incline, heart rate,
  the graph. A small "Driven by app" marker says who sets the speed.
- **STRIDE does not drive the belt itself.** Heart-rate zone control, plan steps and coach speed
  suggestions are off; two drivers would fight. Heart rate is still shown and recorded.
- **The on-screen and console speed and incline controls still work.** A change made with them is
  a hand change (rule 7).
- **The clock follows the walk:** it starts at the app's Start, stops while Held or Lost, and the
  walk ends at the app's Stop, or at End.
- **After Lost,** Continue without app turns it into an ordinary Casual walk from where it stands;
  End goes to the summary.
- **The summary and History** are a Casual walk's, recorded as their own kind ("App"), so walks
  driven by an app's plan aren't compared with your own Casual walks for records.

### Rules

1. **The safety key, the console STOP and the screen STOP always win.** Any of them puts the walk
   in **Held**. In Held, the app's speed commands never move the belt and are not taken as the
   speed to resume at; only START, on the console or the screen, resumes, at the speed the belt had
   before the stop, until the app sends a new one.
   *OBSERVED:* Runna answers a safety key or a pause with "speed 1.0 km/h". Obeyed literally, that
   would restart a belt the person had just stopped. After START it sends incline 0 % and 1.6 km/h
   within a second, so the resumed speed is brief either way.
2. **While Running, the app's speed, incline and Stop are obeyed as sent,** clamped to the board's
   limits; a clamp is logged. *OBSERVED:* Runna never reads the incline range, and pauses by
   sending 1.0 km/h, which is obeyed as a 0.6 mph crawl. (Whether to turn the app's own pause into
   a real stop is deferred until the mode has seen some use.)
3. **The app's Start (`07`) starts the belt** from Ready, at the first speed it sends (or the
   board's minimum until one arrives). From Held it does not: that is rule 1.
4. **The app's Stop (`08 01`) stops the belt and ends the walk** (Ended). *OBSERVED:* Runna ends a
   workout with 1.0 km/h, then Stop. The app's Pause (`08 02`) puts the walk in Held.
5. **Losing the app stops the belt.** `BLE DISCONNECTED`, a closed TCP link or a liveness timeout
   moves a Running or Held walk to **Lost**, belt stopped. Runna won't come back mid-workout, so
   carrying on would be a belt running for an app that has gone.
6. **No control handshake is required.** *OBSERVED:* Runna never sends Request Control (`00`) and
   never subscribes to Control Point indications. STRIDE still answers `00` with success and
   answers every command with a Control Point response, for apps that do.
7. **Changes made by hand are reported, not fought.** Speed or incline set on the console or the
   screen while Running is sent as Fitness Machine Status `05` / `06`. *OBSERVED:* Runna accepts
   these without overriding them. It does re-send incline 0 % and 1.6 km/h after a console START.
8. **Training Status reports the app's workout, not the belt.** Idle until the app's Start, Manual
   Mode (`0D`) until its Stop or until the app is lost, then Idle again. *OBSERVED:* Runna only
   starts against a machine reporting Idle; it refused while the sniffer reported Manual Mode, and
   started at once on Idle.
9. **Events the app should hear about** go out as Fitness Machine Status:
   - screen STOP or console STOP (Held): **paused by the user, `02 02`**;
   - End: **stopped by the user, `02 01`**;
   - safety key: **also paused by the user, `02 02`**, not `03`. *OBSERVED* (2026-12-20, on the
     treadmill): on `03` Runna raises a safety-key dialog that FTMS has no way to clear. After the
     key was back and STRIDE resumed, Runna resumed too (it said "resuming" and sent its speed) but
     the dialog stayed up until the workout was ended. STRIDE's own screen still names the key, and still wants it back and acknowledged;
   - START: started or resumed by the user, `04`.

   *OBSERVED:* Runna answers `02 01` by ending its workout (it sends Stop), and answers `02 02`
   or `03` by pausing (1.0 km/h). After `04` it sends incline 0 % and 1.6 km/h, which are obeyed:
   the app's speed is honoured (the owner, 2026-12-20), even where it is slower than the walk was. So a stop that STRIDE means to be resumable must be reported as
   a pause.

## Open questions

- Whether the app's 1.0 km/h pause should become a real stop (STRIDE rule 2).
- How the secret gets onto the bridge beyond the serial console (`set secret`, stored in NVS).
- Discovery instead of a configured address.
- Other apps (Zwift, Kinomap) may use the control handshake and read the ranges; worth a sniffer
  session each before claiming support.
