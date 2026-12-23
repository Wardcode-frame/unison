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
        clock();
        stamp();
        for (double drift : new double[] {0, 100e-6, -100e-6}) sync(drift);
        recovers();
        losses();
        trims();
        linking();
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

    static final class Log implements Client.Events {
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

    static Client link(Server s, String key, String name, Log log) {
        Client c = new Client("127.0.0.1", s.port(), key, name, "id " + name, log);
        c.start();
        return c;
    }

    static void linking() throws Exception {
        Server s = new Server(0, "secret", "<page>".getBytes(), () -> {});
        HttpURLConnection h = (HttpURLConnection) new URL("http://127.0.0.1:" + s.port() + "/").openConnection();
        check(new String(h.getInputStream().readAllBytes()).equals("<page>"), "page");
        check(((HttpURLConnection) new URL("http://127.0.0.1:" + s.port() + "/x").openConnection()).getResponseCode() == 404, "404");

        Log[] logs = new Log[7];
        Client[] clients = new Client[7];
        for (int i = 0; i < 5; i++) clients[i] = link(s, "secret", "Speaker " + i, logs[i] = new Log());
        for (int i = 0; i < 5; i++) {
            Log l = logs[i];
            eventually(() -> l.state.equals("ok") && l.volume == 80, "linked");
        }
        // Each volume is its own.
        for (Server.Peer p : s.peers()) p.volume(10 * (p.name.charAt(8) - '0'));
        for (int i = 0; i < 5; i++) {
            Log l = logs[i];
            int want = 10 * i;
            eventually(() -> l.volume == want, "separate volume");
        }
        // A sixth is turned away for good.
        clients[5] = link(s, "secret", "Speaker 5", logs[5] = new Log());
        eventually(() -> logs[5].state.equals("full") && !clients[5].isAlive(), "sixth refused");

        // A wrong key waits, hears nothing, and cannot take a sixth place either.
        clients[6] = link(s, "guess", "Stranger", logs[6] = new Log());
        eventually(() -> logs[6].state.equals("wait"), "stranger waits");
        Thread.sleep(300); // Eight quick pings settle the clock.
        for (int i = 0; i < 5; i++) s.send(tone(0), 960, Ws.now() + 700);
        for (int i = 0; i < 5; i++) {
            Log l = logs[i];
            eventually(() -> l.packets == 5 && Math.abs(l.lead - 700) < 50, "audio reaches everyone");
        }
        check(logs[6].packets == 0, "audio leaked to a stranger");
        Server.Peer stranger = peer(s, "Stranger");
        check(!stranger.allow(), "sixth allowed");

        // Removing one makes room, and the removed one stays away.
        peer(s, "Speaker 0").remove();
        eventually(() -> logs[0].state.equals("no") && !clients[0].isAlive(), "removed");
        clients[0] = link(s, "secret", "Speaker 0", logs[0] = new Log());
        eventually(() -> logs[0].state.equals("wait"), "removed device needs a new Allow");
        clients[0].close();
        check(stranger.allow(), "allowed after a place opened");
        eventually(() -> logs[6].state.equals("ok") && logs[6].volume == 80, "stranger let in");

        // A receiver's own volume change reaches the host and survives a reconnect.
        clients[1].say("v 33");
        eventually(() -> peer(s, "Speaker 1").volume == 33, "volume from receiver");
        clients[1].close();
        eventually(() -> s.peers().size() == 4, "left");
        clients[1] = link(s, "secret", "Speaker 1", logs[1] = new Log());
        eventually(() -> logs[1].volume == 33, "volume remembered");

        // Another device with the same name keeps its own settings.
        clients[1].close();
        eventually(() -> s.peers().size() == 4, "left again");
        Log twin = new Log();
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
}
