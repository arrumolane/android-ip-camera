# E-bike display serial protocol (V9 Max 48 V, controller label KCQ4V30386SQMV2012G)

Decoded from one guided test with the rear wheel off the ground, 28 Dec 2026.
Items marked "unknown" or "likely" are not confirmed.

## Link
- UART, 9600 baud, 8N1, two one-way lines
- Sniffer: ESP32-C3, GPIO4 = CH1, GPIO5 = CH2, common ground, receive only
- Every packet ends with a checksum: XOR of all bytes before it
- Byte numbers below start at 0

## CH1: controller to display, 14 bytes, about every 96 ms
| Byte | Value | Meaning |
|---|---|---|
| 0 | 02 | Start |
| 1 | 0E | Length (14) |
| 2 | 01 | Fixed, likely packet type |
| 3 | 00 / 04 | Unknown |
| 4 | 40 / 60 | Bit 0x20 = brake (left and right share it) |
| 5 | 40 | Fixed, unknown |
| 6 | 00-32 | Likely motor load (current or power) |
| 7 | 00-14 | Likely motor load, second scale (about byte 6 / 2.5) |
| 8-9 | big-endian | Wheel turn time in ms; 4E20 = stopped |
| 10 | 64 | Fixed, unknown |
| 11-12 | 00 00 | Fixed, unknown |
| 13 | XOR | Checksum |

## CH2: display to controller, 20 bytes, about every 200 ms
| Byte | Value | Meaning |
|---|---|---|
| 0 | 01 | Start |
| 1 | 14 | Length (20) |
| 2-3 | 01 02 | Fixed, unknown |
| 4 | 00 / 05 / 0A / 0F | Assist mode 0 / 1 / 2 / 3 |
| 5-18 | 80 01 00 E4 03 03 00 64 0F 01 86 00 00 0C | Did not change in the test |
| 19 | XOR | Checksum |

The sniffer prints at most 16 bytes per text line, so each CH2 packet shows as two lines.

## Speed
    km/h = wheel circumference (m) x 3600 / turn time (ms)

1.79 m is an estimate, not a measurement. The value can stay frozen after the throttle is
released, so do not rely on it while coasting.

## Power off and on
- No "power off" packet was seen: the lines just go silent, with a few stray bytes
- At power-on the normal packets start right away, in mode 1, with no handshake seen

## Seen to change nothing on these lines
Headlight, horn, left and right turn signals. Pedalling shows only as load and speed.
