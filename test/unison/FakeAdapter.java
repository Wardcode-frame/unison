package unison;

import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.*;

/** A Bluetooth adapter with speakers in range, as seen from the USB side. Answers like the real thing, on its own thread. */
final class FakeAdapter implements Bt.Port {
    static final class Speaker {
        final byte[] address;
        final String name;
        /** Too old to know "get all capabilities" and delay reports. */
        boolean old;
        /** Misses the first question, and says that it does not know one in a way of its own, like a JBL Clip 3. */
        boolean odd;
        /** How often it was asked what was agreed on, told to pause, and answered when it hung up. */
        volatile int checks, pauses, byes;
        byte[] key;
        int handle, there, media, remote, sdp, starts, missed;
        volatile int replies;
        /** Whether it has heard that music plays, and that it does not. Some stay silent until then. */
        volatile boolean playing, paused;
        /** Opens the remote control's channel just when the other side does. */
        boolean eager;
        /** Whether it then closed the spare one. */
        volatile boolean single;
        /** What was asked about and learnt so far, and how many answers were right. */
        int sought;
        String record, said = "";
        volatile int records;
        /** Everything played. */
        final List<byte[]> packets = new CopyOnWriteArrayList<>();

        Speaker(int n, String name) {
            address = new byte[] {(byte) n, 2, 3, 4, 5, 6};
            this.name = name;
        }
    }

    final List<Speaker> speakers = new ArrayList<>();
    final List<String> faults = new CopyOnWriteArrayList<>();
    private final ExecutorService radio = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });
    /** A Realtek chip that has not been given its firmware yet. */
    boolean blank;
    final ByteArrayOutputStream firmware = new ByteArrayOutputStream();
    byte[] file;
    volatile boolean closed;
    Bt bt;

    @Override public void command(byte[] c) {
        radio.execute(() -> {
            try {
                obey(c[0] & 255 | (c[1] & 255) << 8, Arrays.copyOfRange(c, 3, c.length));
            } catch (RuntimeException e) {
                faults.add("command " + HexFormat.of().formatHex(c) + ": " + e);
            }
        });
    }

    @Override public void data(byte[] d) {
        radio.execute(() -> {
            try {
                for (Speaker s : speakers) if (s.handle == (d[0] & 255 | (d[1] & 15) << 8)) hear(s, d);
            } catch (RuntimeException e) {
                faults.add("data " + HexFormat.of().formatHex(d) + ": " + e);
            }
        });
    }

    @Override public byte[] firmware() {
        return file;
    }

    @Override public void close() {
        closed = true;
    }

    private static byte[] b(Object... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (Object p : parts) {
            if (p instanceof byte[]) o.writeBytes((byte[]) p);
            else o.write((Integer) p);
        }
        return o.toByteArray();
    }

    private void event(int code, Object... params) {
        byte[] p = b(params);
        bt.event(b(code, p.length, p));
    }

    private void done(int op, Object... params) {
        event(0x0e, 1, op & 255, op >> 8, b(params));
    }

    private Speaker at(byte[] p) {
        for (Speaker s : speakers) if (Arrays.equals(s.address, Arrays.copyOf(p, 6))) return s;
        return null;
    }

    private void obey(int op, byte[] p) {
        if (blank && op != 0x0c03 && op != 0x1001 && op >> 10 != 0x3f) faults.add("used before its firmware: " + Integer.toHexString(op));
        Speaker s = p.length < 6 ? null : at(p);
        switch (op) {
            case 0x1001: // Once its firmware runs, a Realtek chip gives that file's version instead of its own number
                if (blank) done(op, 0, 10, 0x0b, 0, 10, 0x5d, 0, 0x61, 0x87);
                else done(op, 0, 10, 0xc6, 0xdf, 10, 0x5d, 0, 0x22, 0xd9);
                break;
            case 0x1005: done(op, 0, 310 & 255, 310 >> 8, 64, 8, 0, 8, 0); break;
            case 0xfc6d: done(op, 0, 1); break;
            case 0xfc20:
                firmware.write(p, 1, p.length - 1);
                if ((p[0] & 128) != 0) blank = false;
                done(op, 0, p[0] & 255);
                break;
            case 0x0401:
                event(0x0f, 0, 1, 1, 4);
                // One says its name at once. The other has to be asked. A keyboard is not a speaker.
                for (Speaker f : speakers) {
                    if (f.old) event(0x02, 1, f.address, 1, 0, 0, 0x14, 0x04, 0x24, 0, 0);
                    else event(0x2f, 1, f.address, 1, 0, 0x14, 0x04, 0x24, 0, 0, 0xc0, f.name.length() + 1, 9, f.name.getBytes(), new byte[230 - f.name.length()]);
                }
                event(0x22, 1, new byte[] {9, 9, 9, 9, 9, 9}, 1, 0, 0x40, 0x05, 0, 0, 0, 0xc0);
                event(0x01, 0);
                break;
            case 0x0419:
                event(0x0f, 0, 1, 0x19, 4);
                event(0x07, 0, s.address, s.name.getBytes(), new byte[248 - s.name.length()]);
                break;
            case 0x0405:
                event(0x0f, 0, 1, 5, 4);
                if (s == null) event(0x03, 4, 0, 0, Arrays.copyOf(p, 6), 1, 0);
                else event(0x03, 0, s.handle = 0x100 + speakers.indexOf(s), 1, s.address, 1, 0);
                break;
            case 0x0406:
                event(0x0f, 0, 1, 6, 4);
                for (Speaker f : speakers) {
                    if (f.handle == 0 || (f.handle & 255) != p[0]) continue;
                    f.handle = f.there = f.media = f.remote = 0;
                    event(0x05, 0, p[0] & 255, 1, 0x16);
                }
                break;
            case 0x0411:
                event(0x0f, 0, 1, 0x11, 4);
                event(0x17, speakers.get(p[0]).address);
                break;
            case 0x040b: // Known, unless the speaker forgot
                done(op, 0, s.address);
                event(0x06, Arrays.equals(s.key, Arrays.copyOfRange(p, 6, 22)) ? 0 : 6, s.handle & 255, 1);
                break;
            case 0x040c:
                done(op, 0, s.address);
                event(0x31, s.address);
                break;
            case 0x042b:
                done(op, 0, s.address);
                event(0x33, s.address, 1, 2, 3, 0);
                break;
            case 0x042c:
                done(op, 0, s.address);
                s.key = new byte[16];
                new Random().nextBytes(s.key);
                event(0x18, s.address, s.key, 4);
                event(0x06, 0, s.handle & 255, 1);
                break;
            case 0x0413:
                event(0x0f, 0, 1, 0x13, 4);
                event(0x08, 0, p[0] & 255, 1, 1);
                say(speakers.get(p[0]), 1, 2, 99, 4, 0, 1, 0, 0x77, 0); // Asks for SDP right away, as many do
                break;
            default: done(op, 0);
        }
    }

    /** Asks for everything about one kind of service, 40 bytes at a time. */
    private void seek(Speaker s, int kind) {
        s.record = "";
        s.sought = kind;
        say(s, s.sdp, 6, 0, 2, 0, 15, 0x35, 3, 0x19, 0x11, kind, 0, 40, 0x35, 5, 10, 0, 0, 255, 255, 0);
    }

    /** Asks to be told when the music starts or stops. */
    private static byte[] watch() {
        return b(0x10, 0x11, 0x0e, 3, 0x48, 0, 0, 0x19, 0x58, 0x31, 0, 0, 5, 1, 0, 0, 0, 0);
    }

    /** Sends one L2CAP packet, in two pieces to be awkward. */
    private void say(Speaker s, int cid, Object... data) {
        byte[] p = b(data), all = b(p.length & 255, p.length >> 8, cid, 0, p);
        int half = all.length / 2;
        bt.data(b(s.handle & 255, 0x21, half, 0, Arrays.copyOf(all, half)));
        bt.data(b(s.handle & 255, 0x11, all.length - half, 0, Arrays.copyOfRange(all, half, all.length)));
    }

    private final Map<Speaker, ByteArrayOutputStream> partial = new HashMap<>();

    private void hear(Speaker s, byte[] d) {
        event(0x13, 1, s.handle & 255, 1, 1, 0);
        if ((d[1] & 0x30) != 0x10) partial.put(s, new ByteArrayOutputStream());
        partial.get(s).write(d, 4, d.length - 4);
        byte[] p = partial.get(s).toByteArray();
        if (p.length < 4 + (p[0] & 255 | (p[1] & 255) << 8)) return;
        int cid = p[2] & 255;
        p = Arrays.copyOfRange(p, 4, p.length);
        if (cid == 0x81) {
            s.packets.add(p);
        } else if (cid == 0x80) {
            answer(s, p[0] & 0xf0, p[1], p);
        } else if (cid == (s.eager ? 0x78 : 0x82)) {
            String got = HexFormat.of().formatHex(p);
            if (got.startsWith("12")) {
                if (got.equals(s.said)) faults.add("said twice " + got);
                s.said = got.startsWith("12110e0d") ? got : got.replace("0e0f", "0e0d");
            }
            if (got.equals("12110e0f4800001958310000020102") || got.equals("12110e0f4800001958310000020101")) s.playing |= got.endsWith("1");
            else if (got.equals("12110e0d4800001958310000020101") || got.equals("12110e0d4800001958310000020102")) {
                if (got.endsWith("1")) s.playing = true;
                else s.paused = true;
                say(s, s.remote, watch()); // As the standard asks, it has to ask again
            } else if (!got.equals("22110e0c4800001958100000050201001958") && !got.equals("22110e0c48000019581000000403020102")
                    && !got.equals("32110e0cff3007480019 58".replace(" ", "")) && !got.equals("42110e08487f0102") && !got.equals("531234")
                    && !got.equals("62110e0c4800001958200000090100000001006a0000") && !got.equals("72110e09480000195817000000")
                    && !got.equals("82110e09487c4600") && !got.equals("82110e09487cc600") && !got.equals("82110e08487c4100")) {
                faults.add("odd remote control answer " + got);
            } else s.replies++;
        } else if (cid == 0x77) {
            // Only what was asked for, and never more than fits
            String got = HexFormat.of().formatHex(p, 5, p.length);
            if (p[2] == 1) {
                if (!got.equals("0011350f350d0900093508350619110d09010300")) faults.add("odd SDP answer " + got);
                seek(s, 0x0a);
            } else if (p[0] == 3) {
                if (got.equals("00020002000100010001000200")) s.records++;
                else faults.add("odd SDP list " + got);
            } else {
                int n = p[6];
                if (n > 40) faults.add("SDP answer too long");
                s.record += HexFormat.of().formatHex(p, 7, 7 + n);
                if (p[7 + n] == 1) say(s, s.sdp, 6, 0, 3, 0, 16, 0x35, 3, 0x19, 0x11, s.sought, 0, 40, 0x35, 5, 10, 0, 0, 255, 255, 1, (int) p[8 + n]);
                else if (!s.record.startsWith("353a35380900000a0001000" + (s.sought == 0x0a ? "1090001350319110a" : "2090001350319110c"))
                        || !s.record.endsWith("090311090001") || s.record.length() != 120) faults.add("odd SDP record " + s.record);
                else {
                    s.records++;
                    if (s.sought == 0x0a) seek(s, 0x0c);
                    else say(s, s.sdp, 2, 0, 4, 0, 8, 0x35, 3, 0x19, 1, 0, 0, 10, 0);
                }
            }
        } else if (p[0] == 2) { // Opens a channel: the first is for signals, the second for music
            int here = p[4] == 23 ? 0x82 : s.there == 0 ? 0x80 : 0x81;
            if (here == 0x82 && s.eager) say(s, 1, 2, 98, 4, 0, 23, 0, 0x78, 0);
            else if (here == 0x82) s.remote = p[6];
            else if (here == 0x80) s.there = p[6];
            else s.media = p[6];
            say(s, 1, 3, (int) p[1], 8, 0, here, 0, (int) p[6], 0, 0, 0, 0, 0);
            say(s, 1, 4, 50, 8, 0, (int) p[6], 0, 0, 0, 1, 2, 0x7f, 3); // 895 bytes at most
            say(s, 1, 4, 51, 8, 0, (int) p[6], 0, 0, 0, 0x90, 0xfe, 0, 0); // Nonsense, which must do no harm
        } else if (p[0] == 4) {
            int there = p[4] == (byte) 0x80 ? s.there : p[4] == (byte) 0x81 ? s.media : p[4] == (s.eager ? 0x78 : (byte) 0x82) ? s.remote : 0;
            if (there != 0) say(s, 1, 5, (int) p[1], 6, 0, there, 0, 0, 0, 0, 0);
            if (there != 0 && there == s.remote) {
                say(s, there, 0x20, 0x11, 0x0e, 1, 0x48, 0, 0, 0x19, 0x58, 0x10, 0, 0, 1, 2); // What can you do?
                say(s, there, 0x20, 0x11, 0x0e, 1, 0x48, 0, 0, 0x19, 0x58, 0x10, 0, 0, 1, 3);
                say(s, there, 0x30, 0x11, 0x0e, 1, 0xff, 0x30, 7, 255, 255, 255, 255);
                say(s, there, 0x40, 0x11, 0x0e, 0, 0x48, 0x7f, 1, 2); // Nonsense
                say(s, there, 0x50, 0x12, 0x34, 0); // Cut short
                say(s, there, 0x50, 0x12, 0x34, 0, 0, 0); // Another service
                say(s, there, 0x60, 0x11, 0x0e, 1, 0x48, 0, 0, 0x19, 0x58, 0x20, 0, 0, 9, new byte[9]); // What is playing?
                say(s, there, 0x70, 0x11, 0x0e, 0, 0x48, 0, 0, 0x19, 0x58, 0x17, 0, 0, 3, 1, 0, 0x6a);
                for (int key : new int[] {0x46, 0xc6, 0x41}) say(s, there, 0x80, 0x11, 0x0e, 0, 0x48, 0x7c, key, 0);
                say(s, there, watch());
            }
        } else if (p[0] == 6) {
            if (s.eager && p[4] == (byte) 0x82) s.single = true;
            else faults.add("closed a channel");
        } else if (p[0] == 3 && p[1] == 98) {
            if (p[8] != 0) faults.add("remote control refused");
            s.remote = p[4];
            say(s, 1, 4, 52, 4, 0, s.remote, 0, 0, 0);
        } else if (p[0] == 3 && p[1] == 99) {
            if (p[8] != 0) faults.add("SDP refused");
            else say(s, s.sdp = p[4], 6, 0, 1, 0, 13, 0x35, 3, 0x19, 0x11, 0x0a, 2, 0, 0x35, 3, 9, 0, 9, 0);
        }
    }

    private void answer(Speaker s, int label, int what, byte[] p) {
        if ((p[0] & 3) != 0) {
            if ((p[0] & 3) == 2 && what == 8) s.byes++;
            return;
        }
        Object reply = new byte[0];
        switch (what) {
            case 1:
                if (s.odd && s.missed++ == 0) return;
                reply = b(4 | 2, 8, 8, 8, 12, 8); break; // One end that is taken, then two that are free
            case 4:
                s.checks++;
                if (s.odd) {
                    say(s, s.there, label, 0);
                    return;
                }
                reply = b(1, 0);
                break;
            case 9: s.pauses++; break;
            case 12:
                if (s.odd) {
                    say(s, s.there, label, 0);
                    return;
                }
                if (s.old) {
                    say(s, s.there, label | 1, 12);
                    return;
                }
                reply = b(1, 0, 7, 8, 0, 2, 0, 0, 0, 0, 0, 0, 8, 0); // AAC only
                if (p[2] == 12) reply = b(1, 0, 4, 2, 2, 0, 7, 6, 0, 0, 0xff, 0xff, 2, 53, 8, 0);
                break;
            case 2: reply = b(1, 0, 7, 6, 0, 0, 0x3f, 0xff, 2, 35); break;
            case 3:
                if (p[4] != 1 || p[6] != 7 || p[10] != 0x11 || p[11] != 0x15) faults.add("wrong format"); // 48 kHz joint stereo SBC
                say(s, s.there, label | 2, what);
                if (!s.old) say(s, s.there, 0x10, 13, 12, 3000 >> 8, 3000 & 255); // Holds sound for 300 ms
                return;
            case 7: s.starts++; break;
            default:
        }
        say(s, s.there, label | 2, what, reply);
    }

    /** Ends the stream, as some speakers do before they switch off. */
    void hang(Speaker s) {
        radio.execute(() -> say(s, s.there, 0x70, 8, 8));
    }

    void vanish(Speaker s) {
        radio.execute(() -> {
            int h = s.handle;
            s.handle = s.there = s.media = 0;
            speakers.set(speakers.indexOf(s), new Speaker(99, "gone"));
            event(0x05, 0, h & 255, 1, 8);
        });
    }
}
