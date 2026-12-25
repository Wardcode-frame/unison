package unison;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Plain main method, no framework: the whole suite runs in about a second. */
public final class Tests {
    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        frames();
        qr();
        log();
        clock();
        stamp();
        for (double drift : new double[] {0, 100e-6, -100e-6}) sync(drift);
        recovers();
        losses();
        trims();
        linking();
        sbc();
        counts();
        bluetooth();
        awake();
        firmware();
        System.out.println("java: all passed in " + (System.nanoTime() - start) / 1000000 + " ms");
        System.exit(0);
    }

    static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }

    static void eventually(BooleanSupplier ok, String what) throws Exception {
        for (int i = 0; i < 400 && !ok.getAsBoolean(); i++) Thread.sleep(5);
        check(ok.getAsBoolean(), what);
    }

    static void log() {
        double now = Ws.now();
        Log.add(now - 700_000, "too old");
        Log.add(now - 500_000, "older");
        Log.add("one 0A:1b:2c:3d:4e:5f\ntwo");
        Log.turn("Music", true);
        Log.turn("Music", true);
        Log.turn("Music", false);
        List<String> l = Log.lines();
        check(l.size() == 5 && l.get(0).equals("older") && l.get(1).endsWith(" one (address)") && l.get(2).endsWith(" two")
                && l.get(3).endsWith(" Music: true") && l.get(4).endsWith(" Music: false"), "log: " + l);
        check(Log.lines(now + 599_000).size() == 4 && Log.lines(now + 700_000).isEmpty(), "the log forgets after ten minutes");
        for (int i = 0; i < 7000; i++) Log.add("again");
        check(Log.lines().size() == 6000, "the log stays small");
    }

    static void frames() throws Exception {
        check(Ws.accept("dGhlIHNhbXBsZSBub25jZQ==").equals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), "RFC 6455 accept example");
        for (int n : new int[] {0, 125, 126, 3856}) {
            for (boolean mask : new boolean[] {false, true}) {
                byte[] d = new byte[n];
                new Random(n).nextBytes(d);
                Ws f = Ws.read(in(Ws.frame(Ws.BINARY, d, mask)), 65535);
                check(f.op == Ws.BINARY && Arrays.equals(f.data, d), "frame of " + n);
            }
        }
        // The masked "Hello" from RFC 6455 section 5.7.
        byte[] hello = {(byte) 0x81, (byte) 0x85, 0x37, (byte) 0xfa, 0x21, 0x3d, 0x7f, (byte) 0x9f, 0x4d, 0x51, 0x58};
        check(Ws.read(in(hello), 10).text().equals("Hello"), "masked frame");
        try {
            Ws.read(in(Ws.frame(Ws.TEXT, new byte[2000], true)), 1024);
            check(false, "oversized frame accepted");
        } catch (java.io.IOException expected) {
        }
        check(Server.param("/ws?k=a%20b&n=%E2%99%AB", "n").equals("♫"), "url decoding");
    }

    static java.io.DataInputStream in(byte[] b) {
        return new java.io.DataInputStream(new java.io.ByteArrayInputStream(b));
    }

    /** Pinned to a code that was checked with a real decoder (see test/qr.swift). */
    static void qr() {
        StringBuilder s = new StringBuilder();
        for (boolean[] row : Qr.encode("http://192.168.100.100:4747/#abcdefghjk")) for (boolean b : row) s.append(b ? '1' : '0');
        String hash = Integer.toHexString(s.toString().hashCode());
        check(hash.equals("4c6e359c"), "qr changed: " + hash);
    }

    static void clock() {
        Client.Clock c = new Client.Clock();
        // Host is 5000 ms ahead. Slow replies are lopsided and must be ignored.
        for (int i = 0; i < 16; i++) c.add(i * 100, i * 100 + 5000 + (i == 7 ? 1 : 40), i * 100 + (i == 7 ? 2 : 45));
        check(c.ready() && Math.abs(c.offset() - 5000) < .01, "clock offset " + c.offset());
    }

    static void stamp() {
        Player.Stamp s = new Player.Stamp();
        Random r = new Random(1);
        double worst = 0, last = 0;
        for (int i = 0; i < 3000; i++) {
            double t = s.of(960, 1000 + (i + 1) * 20 + r.nextDouble() * 15);
            if (i > 1500) worst = Math.max(worst, Math.abs(t - (1000 + i * 20)));
            check(i == 0 || t > last, "time went backwards");
            last = t;
        }
        check(worst < 3, "capture timeline off by " + worst);
    }

    /** An output whose clock drifts, fed 700 ms ahead like the real thing. Runs in virtual time. */
    static final class Fake implements Player.Out {
        final double rate, latency;
        final List<short[]> heard = new ArrayList<>();
        final TreeMap<Double, Long> times = new TreeMap<>();
        long written;
        double jump;
        int sent, total, lost = -1;
        Player player;
        Runnable each = () -> {};

        Fake(double drift, double latency, int total) {
            rate = 48 * (1 + drift);
            this.latency = latency;
            this.total = total;
        }

        public double next() {
            // Real timestamps are noisy by a fraction of a millisecond.
            return written < 4800 ? Double.NaN : written / rate + latency + jump + Math.sin(written) * .3;
        }

        public void write(short[] pcm, int frames) {
            heard.add(Arrays.copyOf(pcm, frames * 2));
            written += frames;
            double now = written / rate + jump;
            while (sent < total && sent * 20 < now) {
                if (sent != lost) player.offer(tone(sent), sent * 20 + 700);
                sent++;
            }
            each.run();
            if (now > total * 20 + 700 + latency) player.close();
        }

        public void gain(float g) {}
        public void close() {}

        short[] all() {
            short[] a = new short[(int) written];
            int o = 0;
            for (short[] h : heard) for (int i = 0; i < h.length; i += 2) a[o++] = h[i];
            return a;
        }

        /** When frame {@code i} really reaches the ear. */
        double time(double i) {
            return i / rate + latency + jump;
        }
    }

    /** 100 Hz, so phase gives position to a few microseconds. */
    static short[] tone(int packet) {
        short[] p = new short[1920];
        for (int i = 0; i < 960; i++) p[i * 2] = p[i * 2 + 1] = (short) Math.round(10000 * Math.sin((packet * 960 + i) * 2 * Math.PI / 480));
        return p;
    }

    /** Difference in ms between when a rising zero crossing near frame {@code from} is heard and when it should be. */
    static double measured(Fake f, short[] a, int from) {
        for (int i = from; i < a.length - 1; i++) {
            if (a[i] < 0 && a[i + 1] >= 0) {
                double at = f.time(i + a[i] / (double) (a[i] - a[i + 1])), e = (at - 700) % 10;
                return e > 5 ? e - 10 : e;
            }
        }
        return Double.NaN;
    }

    static void sync(double drift) {
        Fake f = new Fake(drift, 180, 1500);
        Player p = f.player = new Player(f);
        p.run();
        short[] a = f.all();
        int step = 0, begin = 0;
        while (a[begin] == 0) begin++;
        check(Math.abs(f.time(begin) - 700) < 3, "first sound at " + f.time(begin));
        // A 10000 peak 100 Hz tone moves at most 131 per frame. More is a click.
        for (int i = begin; i < (int) (30000 * f.rate) - 48000; i++) step = Math.max(step, Math.abs(a[i + 1] - a[i]));
        check(step < 145, "click of " + step + " at drift " + drift);
        for (int s = 10; s < 29; s++) {
            double e = measured(f, a, s * 48000);
            check(Math.abs(e) < 1, "off by " + e + " ms after " + s + " s at drift " + drift);
        }
    }

    /** A Bluetooth reconnect shifts the output clock by a quarter second. */
    static void recovers() {
        Fake f = new Fake(0, 100, 900);
        Player p = f.player = new Player(f);
        f.each = () -> {
            if (f.written > 5 * 48000) f.jump = 253;
        };
        p.run();
        for (int s = 8; s < 17; s++) check(Math.abs(measured(f, f.all(), s * 48000)) < 1, "no recovery at " + s);
    }

    /** Lost packets leave a short faded hole, and the next sound is on time again. */
    static void losses() {
        Fake f = new Fake(0, 100, 900);
        f.lost = 400;
        Player p = f.player = new Player(f);
        p.run();
        short[] a = f.all();
        int hole = (int) ((400 * 20 + 700 - 100) * 48), step = 0;
        check(Math.abs(measured(f, a, hole + 1920)) < 1, "late again after a loss");
        for (int i = hole - 9600; i < hole + 48000; i++) step = Math.max(step, Math.abs(a[i + 1] - a[i]));
        check(step < 200, "a loss clicked: " + step);
    }

    static void trims() {
        Fake f = new Fake(0, 100, 900);
        Player p = f.player = new Player(f);
        f.each = () -> {
            if (f.written > 5 * 48000) p.trim(-103);
        };
        p.run();
        double e = measured(f, f.all(), 9 * 48000);
        check(Math.abs(e + 3) < 1, "trim ignored: " + e);
    }

    static final class Heard implements Client.Events {
        volatile String state = "";
        volatile int volume = -1, trim, packets;
        volatile double lead;

        public void state(String s) {
            state = s;
        }

        public void volume(int v) {
            volume = v;
        }

        public void trim(int ms) {
            trim = ms;
        }

        public void audio(short[] pcm, double when) {
            packets++;
            lead = when - Ws.now();
            check(pcm.length == 1920 && pcm[2] == tone(0)[2], "audio damaged");
        }
    }

    static Client link(Server s, String key, String name, Heard log) {
        Client c = new Client("127.0.0.1", s.port(), key, name, "id " + name, log);
        c.start();
        return c;
    }

    static void linking() throws Exception {
        Server s = new Server(0, "secret", "<page>".getBytes(), () -> {});
        HttpURLConnection h = (HttpURLConnection) new URL("http://127.0.0.1:" + s.port() + "/").openConnection();
        check(new String(h.getInputStream().readAllBytes()).equals("<page>"), "page");
        check(((HttpURLConnection) new URL("http://127.0.0.1:" + s.port() + "/x").openConnection()).getResponseCode() == 404, "404");

        Heard[] logs = new Heard[7];
        Client[] clients = new Client[7];
        for (int i = 0; i < 5; i++) clients[i] = link(s, "secret", "Speaker " + i, logs[i] = new Heard());
        for (int i = 0; i < 5; i++) {
            Heard l = logs[i];
            eventually(() -> l.state.equals("ok") && l.volume == 80, "linked");
        }
        // Each volume is its own.
        for (Server.Peer p : s.peers()) p.volume(10 * (p.name.charAt(8) - '0'));
        for (int i = 0; i < 5; i++) {
            Heard l = logs[i];
            int want = 10 * i;
            eventually(() -> l.volume == want, "separate volume");
        }
        // A sixth is turned away for good.
        clients[5] = link(s, "secret", "Speaker 5", logs[5] = new Heard());
        eventually(() -> logs[5].state.equals("full") && !clients[5].isAlive(), "sixth refused");

        // A wrong key waits, hears nothing, and cannot take a sixth place either.
        clients[6] = link(s, "guess", "Stranger", logs[6] = new Heard());
        eventually(() -> logs[6].state.equals("wait"), "stranger waits");
        Thread.sleep(300); // Eight quick pings settle the clock.
        for (int i = 0; i < 5; i++) s.send(tone(0), 960, Ws.now() + 700);
        for (int i = 0; i < 5; i++) {
            Heard l = logs[i];
            eventually(() -> l.packets == 5 && Math.abs(l.lead - 700) < 50, "audio reaches everyone");
        }
        check(logs[6].packets == 0, "audio leaked to a stranger");
        Server.Peer stranger = peer(s, "Stranger");
        check(!stranger.allow(), "sixth allowed");

        // Removing one makes room, and the removed one stays away.
        peer(s, "Speaker 0").remove();
        eventually(() -> logs[0].state.equals("no") && !clients[0].isAlive(), "removed");
        clients[0] = link(s, "secret", "Speaker 0", logs[0] = new Heard());
        eventually(() -> logs[0].state.equals("wait"), "removed device needs a new Allow");
        clients[0].close();
        check(stranger.allow(), "allowed after a place opened");
        eventually(() -> logs[6].state.equals("ok") && logs[6].volume == 80, "stranger let in");

        // A receiver's own volume change reaches the host and survives a reconnect.
        clients[1].say("v 33");
        eventually(() -> peer(s, "Speaker 1").volume == 33, "volume from receiver");
        clients[1].close();
        eventually(() -> s.peers().size() == 4, "left");
        clients[1] = link(s, "secret", "Speaker 1", logs[1] = new Heard());
        eventually(() -> logs[1].volume == 33, "volume remembered");

        // Another device with the same name keeps its own settings.
        clients[1].close();
        eventually(() -> s.peers().size() == 4, "left again");
        Heard twin = new Heard();
        Client other = new Client("127.0.0.1", s.port(), "secret", "Speaker 1", "another id", twin);
        other.start();
        eventually(() -> twin.volume == 80, "own settings");

        // Junk only hurts its sender.
        try (Socket junk = new Socket("127.0.0.1", s.port())) {
            junk.getOutputStream().write("\0\0\r\n\r\n".getBytes());
        }
        clients[2].say("p nonsense");
        eventually(() -> s.peers().size() == 5 && logs[2].state.equals("ok"), "survives junk");
        s.close();
        eventually(() -> twin.state.equals("end") && !other.isAlive(), "told that sharing stopped");
    }

    static Server.Peer peer(Server s, String name) {
        for (Server.Peer p : s.peers()) if (p.name.equals(name)) return p;
        throw new AssertionError("no peer " + name);
    }

    /** Pinned to output that ffmpeg decoded with 63 dB (tone) and 16 dB (white noise) between signal and error. */
    static void sbc() {
        Sbc e = new Sbc();
        java.util.zip.CRC32 sum = new java.util.zip.CRC32();
        Random noise = new Random(1);
        float[] pcm = new float[Sbc.FRAME * 2];
        byte[] out = new byte[200];
        for (int f = 0; f < 60; f++) {
            for (int i = 0; i < Sbc.FRAME; i++) {
                pcm[i * 2] = (float) (12000 * StrictMath.sin((f * Sbc.FRAME + i) * .13));
                pcm[i * 2 + 1] = f < 30 ? pcm[i * 2] : noise.nextInt(20000) - 10000;
            }
            int bitpool = f % 2 == 0 ? 51 : 35, n = e.encode(pcm, bitpool, out, 3);
            check(n == Sbc.length(bitpool) && n == (f % 2 == 0 ? 115 : 83), "SBC frame length");
            check(out[3] == (byte) 0x9c && out[5] == bitpool, "SBC header");
            sum.update(out, 3, n);
        }
        check(sum.getValue() == SBC, "SBC output changed: " + sum.getValue());
    }

    /**
     * Plays a minute over a radio that holds so many packets, one after the other on the air. Each takes 4 ms, but
     * {@code packet} ms from one second to another, and {@code first} ms while it is measured. Unless it holds only one,
     * the radio is a little late to tell that it has room again. Gives back how many packets were skipped in all, and
     * since ten seconds after that, the longest time without one in ms, how many waited in Android's queue at most, and
     * how often there was none for half a second.
     */
    static int[] radio(int answer, int jitter, int learnt, double first, double packet, int from, int to, int buffers, int seed) {
        return radio(answer, jitter, learnt, first, packet, from, to, buffers, 0, seed);
    }

    /** The same, but so many packets wait when it begins. */
    static int[] radio(int answer, int jitter, int learnt, double first, double packet, int from, int to, int buffers, int inside, int seed) {
        Random random = new Random(seed);
        Count c = new Count();
        int late = buffers > 1 ? 5 : 0;
        for (int i = 0; i < 24; i++) {
            // It plays already, so some questions wait for the rest of a packet, or all if the radio cannot keep up.
            double wait = random.nextDouble() < first / 21 ? random.nextDouble() * first : 0;
            if (first > 21) wait += first * (buffers - 1); // The radio is full then
            c.measure(learnt + random.nextInt(jitter + 1) + wait);
        }
        c.settle();
        int sent = 0, held = 0, before = 0, room = c.begin(0), asked = 0, answered = -1, last = 0;
        int skipped = 0, after = 0, pauses = 0, gap = 0, most = 0, start = 0, round = 0;
        boolean waits = false;
        double air = 0, next = 0;
        ArrayDeque<Double> inRadio = new ArrayDeque<>();
        for (int now = 0; now < 60000; now++) {
            while (!inRadio.isEmpty() && inRadio.peek() <= now) inRadio.poll();
            if (now >= next) {
                next += 128 * c.frames() / 48.;
                if (held++ > 13) {
                    held--;
                    skipped++;
                    if (now > to * 1000 + 10000) after++;
                }
            }
            if (now % 500 == 0 && (sent < room || seed % 2 == 0)) { // What keeps the link awake counts too, and may ignore the limit
                sent++;
                inside++;
            }
            if (now == asked) {
                round = c.busy ? now - start : 0;
                start = now;
                before = sent;
                waits = true;
            }
            // The question takes the next free place in the radio, and then a packet does.
            if (waits && inRadio.size() < buffers) {
                waits = false;
                air = Math.max(air, now) + 1;
                inRadio.add(air + late);
                answered = (int) Math.ceil(air) + answer + random.nextInt(jitter + 1);
            }
            for (; !waits && inside > 0 && inRadio.size() < buffers; inside--) {
                air = Math.max(air, now) + (now >= from * 1000 && now < to * 1000 ? packet : 4);
                inRadio.add(air + late);
            }
            if (now == answered) {
                room = c.answer(now - start, round, before, room);
                c.sent(sent);
                asked = now + (c.busy ? 4 : 1000);
            }
            if (asked > now + 4 && c.due(sent)) asked = now + 1;
            for (; held > 0 && sent < room; held--) {
                sent++;
                inside++;
                last = now;
            }
            if (now - last == 500) pauses++;
            gap = Math.max(gap, now - last);
            most = Math.max(most, inside);
        }
        return new int[] {skipped, after, gap, most, pauses};
    }

    static void counts() {
        for (int seed = 0; seed < 5; seed++) {
            int buffers = 2 + seed; // One alone could still fool it, but no phone is known to have so few
            for (int answer : new int[] {5, 12, 20, 45, 60}) {
                for (int jitter : new int[] {0, 8, 16, 30}) {
                    String what = answer + " + " + jitter + " ms, " + seed + ": ";
                    for (int packet : new int[] {4, 15}) {
                        int[] r = radio(answer, jitter, answer, packet, packet, 0, 99, buffers, seed);
                        boolean fast = answer + jitter / 2 + packet / 3 <= 24;
                        check(fast ? r[0] == 0 : r[4] < 3 && r[2] < 13000, "a good radio plays on, after a pause to make sure if "
                            + "it seems slow: " + what + packet + " ms, " + Arrays.toString(r));
                    }
                    if (answer + jitter / 2 > 28) continue; // Too slow to be sure
                    for (int packet : new int[] {22, 25, 30, 36, 40, 60, 200}) {
                        for (int first : new int[] {4, packet}) {
                            int[] r = radio(answer, jitter, answer, first, packet, 10, 40, buffers, seed);
                            check(r[3] < 100, "Android's queue never fills up: " + what + packet + " ms, " + Arrays.toString(r));
                            check(r[1] == 0, "it plays on when the radio is good again: " + what + packet + " ms, " + Arrays.toString(r));
                        }
                        int[] r = radio(answer, jitter, answer, packet, packet, 0, 99, buffers, seed);
                        check(r[3] < 100, "nor if it is bad all the time: " + what + packet + " ms, " + Arrays.toString(r));
                    }
                }
            }
            int[] r = radio(40, 4, 10, 4, 4, 0, 99, buffers, seed);
            check(r[2] < 5000 && r[0] < 150, "a speaker that became slower pauses once: " + Arrays.toString(r));
            r = radio(18, 0, 40, 4, 40, 10, 40, buffers, seed);
            check(r[3] < 100, "one that only seemed slow is counted: " + Arrays.toString(r));
            for (int packet : new int[] {15, 17, 18}) {
                r = radio(24, 4, 24, 4, packet, 0, 99, buffers, seed);
                check(r[4] < 2, "a busy radio that keeps up pauses only once: " + packet + " ms, " + Arrays.toString(r));
            }
            r = radio(16, 2, 16, 20, 20, 0, 99, buffers, seed);
            check(r[4] < 2, "nor does one that only just keeps up: " + Arrays.toString(r));
            r = radio(12, 8, 12, 50, 50, 0, 99, buffers, 190, seed);
            check(r[3] <= 200, "even a nearly full queue does not overflow: " + Arrays.toString(r));
        }
    }

    static void bluetooth() throws Exception {
        FakeAdapter a = new FakeAdapter();
        FakeAdapter.Speaker one = new FakeAdapter.Speaker(1, "New one"), two = new FakeAdapter.Speaker(2, "Old one");
        two.old = true;
        one.eager = true;
        a.speakers.addAll(List.of(one, two));
        Bt bt = a.bt = new Bt(a, "", () -> {});
        List<Integer> buttons = new java.util.concurrent.CopyOnWriteArrayList<>();
        bt.pressed = buttons::add;
        bt.start();
        eventually(() -> bt.ready, "adapter starts: " + bt.problem);
        bt.scan();
        eventually(() -> bt.found.size() == 2 && !bt.scanning, "both speakers and nothing else are found");
        check(bt.found.get(0).name.equals("New one") && bt.found.get(1).name.equals("Old one"), "names");
        for (Bt.Sink s : new ArrayList<>(bt.found)) bt.add(s);
        Bt.Sink first = bt.sinks.get(0), second = bt.sinks.get(1);
        try {
            eventually(() -> first.state == Bt.State.READY && second.state == Bt.State.READY, "both connect");
        } finally {
            check(a.faults.isEmpty(), a.faults.toString());
        }

        first.sequence = second.sequence = 495; // The quality goes up at 500, if it can
        Player loud = new Player(first), quiet = new Player(second);
        loud.volume(100);
        quiet.volume(50);
        loud.start();
        quiet.start();
        eventually(() -> !Double.isNaN(first.next()) && !Double.isNaN(second.next()), "both start");
        // The first said it holds sound for 300 ms. The second said nothing, so 200 ms is assumed.
        check(Math.abs(first.next() - second.next() - 100) < 40, "each speaker's own delay counts");
        eventually(() -> one.packets.size() > 8 && two.packets.size() > 8, "both play");
        eventually(() -> one.playing && two.playing && one.replies == 11 && two.replies == 11, "both hear that music plays");
        check(buttons.equals(List.of(Bt.PAUSE, Bt.PAUSE)), "buttons: " + buttons);
        eventually(() -> one.records == 3 && two.records == 3, "both learn what this is");
        eventually(() -> one.single, "of two remote controls, one is closed");
        for (FakeAdapter.Speaker s : List.of(one, two)) {
            int sequence = -1, time = 0;
            for (byte[] p : s.packets) {
                int q = (p[2] & 255) << 8 | p[3] & 255, t = java.nio.ByteBuffer.wrap(p).getInt(4), n = p[12];
                check(p.length <= 895 && p[0] == (byte) 0x80 && p[13] == (byte) 0x9c, "a packet the speaker can take");
                check(p.length == 13 + n * Sbc.length(p[15]) && p[15] <= (s.old ? 35 : 51), "whole frames within the speaker's limit");
                check(sequence < 0 || q == sequence + 1 && t == time, "even numbering");
                sequence = q;
                time = t + n * Sbc.FRAME;
            }
        }
        quiet.close();
        int before = two.starts;
        eventually(() -> Double.isNaN(second.next()), "one stops");
        check(second.state == Bt.State.READY && !Double.isNaN(first.next()), "and stays connected while the other plays on");
        eventually(() -> two.paused && !one.paused, "and hears that it stopped");
        bt.status();
        String log = String.join("\n", Log.lines());
        check(log.contains("Old one: plays") && log.contains("Old one: READY") && log.contains("loudest 0%") && !log.contains("020304"), "the log tells what happened, without addresses");
        Player again = new Player(second);
        again.start();
        eventually(() -> !Double.isNaN(second.next()) && two.starts > before, "and starts again");

        a.vanish(one);
        eventually(() -> first.state == Bt.State.CONNECTING, "a lost speaker is looked for");
        check(!Double.isNaN(second.next()), "while the other plays on");
        String saved = bt.save();
        bt.close();
        eventually(() -> a.closed && second.state == Bt.State.OFF, "closes");
        check(a.faults.isEmpty(), a.faults.toString());

        // Next time both come back by themselves, even though one has forgotten its key.
        FakeAdapter b = new FakeAdapter();
        b.speakers.addAll(List.of(one, two));
        one.handle = one.there = one.media = two.handle = two.there = two.media = 0;
        one.key = null;
        byte[] key = two.key;
        String[] last = {""};
        Bt next = b.bt = new Bt(b, saved, () -> last[0] = b.bt.save());
        next.start();
        eventually(() -> next.sinks.stream().allMatch(s -> s.state == Bt.State.READY), "both come back");
        check(two.key == key && one.key != null && next.save().split("\n").length == 2, "only the forgetful one pairs again");

        next.remove(next.sinks.get(1));
        check(!next.save().contains("Old one"), "forgotten at once");
        eventually(() -> next.sinks.size() == 1 && last[0].split("\n").length == 1, "and for good");

        // A speaker that disappears in the middle of a long stretch of music
        Bt.Sink left = next.sinks.get(0);
        short[] music = new short[2 * 2000000];
        Arrays.fill(music, (short) -16384);
        eventually(() -> {
            left.write(music, 480);
            return !Double.isNaN(left.next());
        }, "plays");
        Throwable[] crash = {null};
        Thread writer = new Thread(() -> left.write(music, 2000000));
        writer.setUncaughtExceptionHandler((t, e) -> crash[0] = e);
        writer.setDaemon(true);
        int heard = one.packets.size();
        writer.start();
        eventually(() -> one.packets.size() > heard, "plays on");
        next.status();
        check(String.join("\n", Log.lines()).contains("loudest 50%"), "the log tells how loud the music is");
        b.vanish(one);
        eventually(() -> writer.getState() == Thread.State.TIMED_WAITING || !writer.isAlive(), "writes on");
        check(crash[0] == null && left.state == Bt.State.CONNECTING, "a speaker lost while playing: " + crash[0]);
        next.gone("unplugged");
        next.start(); // Unplugged before it could start
        check(next.sinks.get(0).state == Bt.State.OFF && "unplugged".equals(next.problem), "unplugged");
        check(b.faults.isEmpty(), b.faults.toString());
    }

    /** Keeps the links awake, and plays on to speakers that can no longer be heard. */
    static void awake() throws Exception {
        FakeAdapter a = new FakeAdapter();
        FakeAdapter.Speaker one = new FakeAdapter.Speaker(1, "Polite"), two = new FakeAdapter.Speaker(2, "Odd");
        two.odd = two.old = true;
        a.speakers.addAll(List.of(one, two));
        Bt bt = a.bt = new Bt(a, "010203040506 - Polite\n020203040506 - Odd\n", () -> {}) {
            @Override boolean sleepy() {
                return true;
            }
        };
        bt.patience = 100;
        bt.start();
        eventually(() -> bt.sinks.size() == 2 && bt.sinks.stream().allMatch(s -> s.state == Bt.State.READY), "both connect, however odd: " + bt.save());
        check(!bt.sinks.get(0).streaming && bt.begin() && one.starts == 1 && two.starts == 1, "both start before there is music");
        List<Player> players = new ArrayList<>();
        for (Bt.Sink s : bt.sinks) players.add(new Player(s));
        for (Player p : players) p.start();
        eventually(() -> one.checks > 1 && two.checks > 1, "both are kept awake");

        bt.deaf = true;
        int before = one.packets.size();
        players.get(0).close();
        new Player(bt.sinks.get(0)).start();
        eventually(() -> one.packets.size() > before + 5, "plays again");
        check(one.pauses == 0 && one.starts == 1, "without being asked, since it could not answer");
        a.hang(one);
        eventually(() -> one.byes == 1, "a speaker that hangs up gets its answer");
        eventually(() -> bt.sinks.get(0).state == Bt.State.OFF && bt.sinks.get(0).problem != null, "and is not looked for");
        check(bt.sinks.get(1).streaming, "while the other plays on");
        bt.close();
        eventually(() -> a.closed, "closes");
        check(a.faults.isEmpty(), a.faults.toString());
    }

    /** A Realtek adapter gets the part of the file that fits it, with the version and configuration at the end. */
    static void firmware() throws Exception {
        java.nio.ByteBuffer f = java.nio.ByteBuffer.allocate(40000).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        byte[] patch = new byte[33000];
        new Random(5).nextBytes(patch);
        f.put("Realtech".getBytes()).putInt(0x01020304).putShort((short) 2);
        f.putShort((short) 1).putShort((short) 2).putShort((short) 9).putShort((short) patch.length).putInt(100).putInt(200);
        f.position(200);
        f.put(patch);
        FakeAdapter a = new FakeAdapter();
        a.blank = true;
        a.file = f.array();
        Bt bt = a.bt = new Bt(a, "", () -> {});
        bt.start();
        eventually(() -> bt.ready, "starts with firmware");
        java.nio.ByteBuffer want = java.nio.ByteBuffer.allocate(patch.length + 6).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        want.put(patch, 0, patch.length - 4).putInt(0x01020304).put(new byte[] {0x55, (byte) 0xab, 0x23, (byte) 0x87, 0, 0});
        check(Arrays.equals(a.firmware.toByteArray(), want.array()) && a.faults.isEmpty(), "firmware " + a.faults);
        bt.gone(null);
        Bt again = a.bt = new Bt(a, "", () -> {});
        again.start();
        eventually(() -> again.ready || again.problem != null, "starts again");
        check(again.ready && a.firmware.size() == want.capacity(), "the firmware stays until the adapter is unplugged");
    }

    private static final long SBC = 3443827068L;
}
