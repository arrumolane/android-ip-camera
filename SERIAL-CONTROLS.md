# Serial controls (fork feature)

This fork of [Android IP Camera](https://github.com/DigitallyRefined/android-ip-camera) adds a
**Serial controls** panel to the camera's web page. It lets you drive a microcontroller
(for example an ESP32) plugged into the phone's USB port from anywhere you can open the camera page.

## What it adds

- **USB serial link.** The app talks to a USB CDC serial device through Android's USB host mode.
  No root is needed. It reconnects when the device is replugged.
- **20 preset buttons.** Each has a name and a message. The message can be:
  - **Text**: sent as typed, e.g. `LEFT`
  - **Number**: byte values 0-255 separated by spaces, e.g. `42`
  - **Hex**: byte pairs, e.g. `2A 0D`
  - plus an optional line ending (LF, CR LF or CR).
- **10 readouts.** Each has a name and a key letter. When the device sends a line containing that
  letter followed by a number, the number is shown next to the name.
- **Serial log** with a box for sending one-off text.

Only the main login can use it. The view-only login cannot reach it.

## Bluetooth link

With no USB serial device attached, the app uses Bluetooth LE (Nordic UART Service).
On the first connection Android asks for the passkey set in the ESP32 program.
The ESP32 accepts only the first phone that pairs with it; hold its BOOT button for
3 seconds to forget that phone. When the link drops, the ESP32 returns to pass-through.

Permissions (once, from a PC): `adb shell pm grant com.github.digitallyrefined.androidipcamera <permission>`
with `android.permission.ACCESS_FINE_LOCATION` (Android 11 and older, location must be on) or
`android.permission.BLUETOOTH_SCAN` and `android.permission.BLUETOOTH_CONNECT` (Android 12 and newer).

## Protocol

Plain text, readable in any serial terminal, 115200 baud:

| Direction | Format | Example |
|---|---|---|
| Phone to device | Exactly the button's bytes, plus the chosen line ending | byte `42` |
| Device to phone | Lines of `letter + number` tokens, separated by spaces or commas | `J512 T23.5` |

Other text the device prints is shown in the log and otherwise ignored.

## Advice for the device firmware

- Make each command move a fixed step instead of using start/stop pairs, so a lost message
  cannot leave a motor running.
- Give outputs such as an alarm their own time limit in the firmware.

## HTTP API

| Request | Purpose |
|---|---|
| `GET /serial/state?after=N` | Connection state, readouts, config, and log lines after N |
| `POST /serial/press?id=N` | Send preset button N (0-based) |
| `POST /serial/send?type=text&eol=lf&data=...` | Send a one-off message |
| `POST /serial/config` | Save buttons and readouts (JSON body) |

## Test builds

Every push to the `serial-controls` branch builds an APK and publishes it on this fork's
Releases page under **Serial controls (latest test build)**. These builds are signed with a public
test key, so they are for testing only.
