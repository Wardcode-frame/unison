# Unison wire protocol (v1)

The host phone captures whatever is playing and serves it on the local network, port 4747.
Receivers are the Unison app or any browser. Both speak the same WebSocket protocol.

- `GET /` returns the receiver page. The share link is `http://<ip>:4747/#<key>`.
- `GET /ws?k=<key>&n=<url-encoded device name>&i=<id>` upgrades to a WebSocket.
  The id is random and kept by the device, so its volume and trim come back with it.
  Without a valid key the connection waits until the host taps **Allow**.

All times are milliseconds on the host's monotonic clock, as decimal numbers.

## Text messages (space separated)

| From | Message | Meaning |
|---|---|---|
| receiver | `p <t0>` | Clock ping, `t0` is the receiver's own clock |
| host | `P <t0> <t1>` | Ping reply, `t1` is the host clock |
| host | `s ok` / `s wait` / `s full` / `s no` / `s end` | Playing / waiting for Allow / 5 devices already linked / removed / sharing stopped |
| host | `k <key>` | Sent once allowed. Use it when reconnecting |
| host | `v <0-100>` | Set volume. Gain is `(v/100)^2` |
| receiver | `v <0-100>` | Volume changed on the receiver |
| host | `d <-250..250>` | Sync trim in ms. Positive plays later |
| receiver | `e <ms>` | Current sync error, about once a second. Positive is late |

Pings are answered while waiting for Allow too. The host drops a device that is silent for 15 s.

After `s full`, `s no` or `s end` the host closes the socket and the receiver must not reconnect by itself.

## Audio (binary, little endian)

| Offset | Type | Meaning |
|---|---|---|
| 0 | u8 | `1` |
| 1 | u8 | Reserved |
| 2 | u16 | Frame count (normally 960 = 20 ms) |
| 4 | u32 | Sequence number, +1 per packet |
| 8 | f64 | Host time at which the first frame should be **heard** |
| 16 | s16[] | Interleaved stereo PCM, 48 kHz |

Packets are sent about 700 ms before they should be heard. A receiver estimates the clock
offset from the ping with the lowest round trip, subtracts its own output latency, and holds
sync by resampling by at most 0.5 %. Errors above 60 ms are fixed with a jump.

# Bluetooth speakers on a USB adapter

This part is ordinary Bluetooth, spoken by Unison itself because Android's own stack plays to one speaker only.
`Usb.java` moves HCI packets over Android's USB host API, with no root. `Bt.java` does pairing, L2CAP, the SDP answer
and AVDTP. `Sbc.java` encodes 48 kHz joint stereo at bitpool 51, or 35 with more than two speakers, and lower when a
link cannot keep up. Each speaker is delayed by what it reports, or 200 ms if it reports nothing.
