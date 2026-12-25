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

# Several Bluetooth speakers

Android's music service (A2DP) plays to one speaker, and while it runs, apps may not open the music channel (PSM 25).
There are two ways around it. Both end in `Bt.java`, which speaks AVDTP, and `Sbc.java`, which encodes 48 kHz joint
stereo at bitpool 51, or 35 with more than two speakers, and lower when a link cannot keep up. Each speaker is delayed
by what it reports, or 200 ms if it reports nothing.

**The phone's own Bluetooth** (`Phone.java`). With Bluetooth off but "Bluetooth scanning" on, Android stops its music
service and keeps the radio running. Unison holds that state with `enableBLE()` and opens the channels itself with
`createL2capSocket(25)`. Neither method is public, so a future Android may take them away.

- Android's app sockets ask for Enhanced Retransmission Mode, which AVDTP does not use. A speaker that lists the mode
  can answer that it wants basic mode, and Android then follows. One that just hangs up cannot be used this way.
- For a speaker that does not list it, Android refuses the socket, and that refusal switches every other socket waiting
  for the same new link to basic mode. So Unison opens three at once: one is refused, two become signals and music.
  The music channel then opens before AVDTP asks for it, which only works if the speaker puts up with that.
- That only works while the link is not up yet, and Android keeps a link for four seconds after its last use. So Unison
  waits for the broadcast that says it is down. On a link that is up, Android refuses the socket without telling the app,
  so every attempt also has a time limit.
- Some speakers accept the music but stay silent until the remote control's channel (AVRCP, PSM 23) says that it plays.
  Unison opens that too, and answers what a speaker asks a music player.
- Android puts a link to sleep five seconds after an app last heard something on it, even while music goes out. The
  speaker then listens only every half second, and so the music comes in pieces. Unison asks each speaker a harmless
  question about twice a second, which stops Android from doing that, and wakes a link that the speaker put to sleep
  within a few seconds.
- Some speakers with only basic mode, such as the JBL Clip 3, refuse the music channel until AVDTP asks for it. By then
  the link is up, so Android does not open it. Such a speaker needs Android's own music service: Unison starts the
  others first, lets Bluetooth come on, and has Android connect that speaker (`Own.java`, with the hidden
  `BluetoothA2dp.connect()`). Channels that are open survive that. Android keeps what the speakers
  answer to itself from then on, so nothing can be stopped, started, connected or woken up, only played to.
- So Unison first looks around with Bluetooth still on. It has Android connect every paired speaker, one after the other.
  One that is switched off takes the radio five seconds, which would be missing once others play, so it is left out.
  Then it asks each speaker for a channel that does not exist (PSM 0x1001). One that lists Enhanced Retransmission Mode
  says no within milliseconds. For one with only basic mode Android says nothing at all, so 2.5 s of silence means that
  it needs Android. If nothing else plays then, or another speaker needs Android too, Unison tries it all the same.
- Android then lets go of the other speakers, hands-free included, or it would go back to one of them when Bluetooth
  comes on. While it is busy with another speaker it can lose the request for the right one and wait 30 seconds for
  nothing, so Unison cancels one that takes 10 seconds and asks again.
- Android forgets a PSM when the last app socket on it closes, even if its own music service uses the number again by
  then. That service could then not connect to any speaker until Bluetooth restarts. So before Bluetooth comes on, Unison
  listens on both PSMs, which keeps them taken, and only lets go once Bluetooth is off again.
- While both play, Android also keeps to itself when a channel is full or free again. An app that ever fills one (200
  packets, about four seconds) could never send on it again. It would not even notice, because Android goes on taking
  its packets, so that speaker would just stay silent until all of them connect again. So Unison counts. It keeps asking
  for the missing channel (PSM 0x1001). Android sends the question ahead of waiting music, but only once the radio has
  room, and then the next packet of music follows. So each refusal means that at least one packet left, and no more than
  60 may be unaccounted for. To have a question for each packet, Unison makes the packets larger the longer the answers
  take, up to 40 ms of music, which lowers the quality a little. (A radio with room for only two packets that tells more
  than 10 ms late that it has room again could let two questions pass for one packet. One with room for a single packet
  lets several pass, so there the count does not help.)
- A speaker that takes longer than about 32 ms to refuse is too slow for that. Only then, refusals that come as fast as
  usual on average count as proof that nothing waits. A radio that is just a little too slow can hide behind those.
- If the doubts last, the music stops until nothing can wait any more, and Unison measures again what is usual. It does
  the same first when a speaker seems slow at the start, because that may just be a busy radio. If the first refusals
  after the music stopped were just as fast, nothing had waited: the radio is busy but keeps up. Then Unison goes by the
  average as well, or the music would stop again and again.
- Unison starts to count before Android asks whether to turn Bluetooth on, because whatever waits in Android's queue when
  Bluetooth comes on counts too.
- After 30 seconds without a refusal Unison gives the speaker up as lost. One that never sent any, not even at the
  start, plays without this limit.
- Android's own screens (SettingsLib) connect a paired speaker whose services they hear about within 35 seconds after it
  got a link, although Unison already plays to it. That happens when Bluetooth comes on. Unison tries to cancel the music
  part as soon as Android announces it, which is usually while it still looks up the speaker's services.
- Otherwise Unison lets go of the channels as soon as Bluetooth starts turning on.

**A USB adapter** (`Usb.java`). Unison moves HCI packets over Android's USB host API, with no root, and does pairing,
L2CAP and the SDP answer itself.
