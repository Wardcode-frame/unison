package unison;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;

/** Links to a host, keeps the clocks aligned and hands over packets stamped in local time. */
final class Client extends Thread {
    interface Events {
        /** One of: connecting, wait, ok, and for good: full, no, end, gone. */
        void state(String s);
        void volume(int v);
        void trim(int ms);
        void audio(short[] pcm, double when);
    }

    /** How long to keep looking for a host that vanished. */
    private static final double PATIENCE = 600000;

    private final String host, name, id;
    private final int port;
    private final Events events;
    private final Clock clock = new Clock();
    private volatile String key;
    private volatile boolean stopped;
    private volatile Socket socket;
    private OutputStream out;
    private boolean linked;

    Client(String host, int port, String key, String name, String id, Events events) {
        super("client");
        this.host = host;
        this.port = port;
        this.key = key;
        this.name = name;
        this.id = id;
        this.events = events;
        setDaemon(true);
    }

    @Override public void run() {
        double seen = Ws.now();
        while (!stopped) {
            events.state("connecting");
            linked = false;
            try {
                if (!session()) return;
            } catch (IOException | RuntimeException e) {
                // Wi-Fi dropped or the host went away: try again shortly.
            } finally {
                Socket s = socket;
                if (s != null) Server.quiet(s);
            }
            if (linked) seen = Ws.now();
            double lost = Ws.now() - seen;
            if (lost > PATIENCE) {
                events.state("gone");
                return;
            }
            try {
                if (!stopped) Thread.sleep(lost < 60000 ? 1000 : 5000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    void close() {
        stopped = true;
        interrupt();
        Socket s = socket;
        if (s != null) Server.quiet(s);
    }

    /** Safe from any thread. Lost messages do not matter: the next connection starts fresh. */
    synchronized void say(String m) {
        try {
            if (out != null) out.write(Ws.text(m, true));
        } catch (IOException e) {
            Server.quiet(socket);
        }
    }

    /** Returns false when the host asked us not to reconnect. */
    private boolean session() throws IOException {
        Socket s = new Socket();
        socket = s;
        if (stopped) return false;
        s.connect(new InetSocketAddress(host, port), 4000);
        s.setTcpNoDelay(true);
        s.setSoTimeout(5000);
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16384));
        OutputStream o = s.getOutputStream();
        o.write(("GET /ws?k=" + URLEncoder.encode(key, "UTF-8") + "&n=" + URLEncoder.encode(name, "UTF-8")
                + "&i=" + URLEncoder.encode(id, "UTF-8")
                + " HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dW5pc29uLXJlY2VpdmVyIQ==\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        if (!Ws.head(in).startsWith("HTTP/1.1 101")) throw new IOException("not a Unison host");
        linked = true;
        clock.reset();
        synchronized (this) {
            out = o;
        }
        try {
            Server.thread("ping", () -> {
                for (int i = 0; !stopped && socket == s && !s.isClosed(); i++) {
                    say("p " + Ws.now());
                    try {
                        Thread.sleep(i < 8 ? 60 : 1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            while (true) {
                Ws f = Ws.read(in, 65535);
                if (f.op == Ws.BINARY) audio(f.data);
                else if (f.op == Ws.CLOSE) return true;
                else if (f.op == Ws.TEXT && !message(f.text().split(" "))) return false;
            }
        } finally {
            synchronized (this) {
                out = null;
            }
        }
    }

    private boolean message(String[] a) {
        switch (a[0]) {
            case "P":
                clock.add(Double.parseDouble(a[1]), Double.parseDouble(a[2]), Ws.now());
                break;
            case "k":
                key = a[1];
                break;
            case "v":
                events.volume(Server.clamp(Integer.parseInt(a[1]), 0, 100));
                break;
            case "d":
                events.trim(Server.clamp(Integer.parseInt(a[1]), -250, 250));
                break;
            case "s":
                events.state(a[1]);
                return a[1].equals("ok") || a[1].equals("wait");
        }
        return true;
    }

    private void audio(byte[] d) {
        ByteBuffer b = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN);
        if (d.length < 16 || b.get() != 1 || !clock.ready()) return;
        b.get();
        int frames = b.getShort() & 0xffff;
        b.getInt();
        double when = b.getDouble();
        if (d.length != 16 + frames * 4 || Double.isNaN(when)) return;
        short[] pcm = new short[frames * 2];
        b.asShortBuffer().get(pcm);
        events.audio(pcm, when - clock.offset());
    }

    /** Host clock minus ours, taken from the recent ping with the shortest round trip. */
    static final class Clock {
        private final double[] rtt = new double[16], off = new double[16];
        private int n;

        void reset() {
            n = 0;
        }

        void add(double sent, double hostTime, double received) {
            if (!(received >= sent)) return;
            rtt[n % 16] = received - sent;
            off[n % 16] = hostTime - (sent + received) / 2;
            n++;
        }

        boolean ready() {
            return n > 2;
        }

        double offset() {
            int best = 0;
            for (int i = 1; i < Math.min(n, 16); i++) if (rtt[i] < rtt[best]) best = i;
            return off[best];
        }
    }
}
