package unison;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Serves the receiver page and streams audio to up to five linked devices. */
final class Server implements Closeable {
    static final int PORT = 4747, MAX = 5, MAX_WAITING = 5, MAX_SOCKETS = 32;

    final String key;
    private final byte[] page;
    private final Runnable changed;
    private final ServerSocket socket;
    private final List<Peer> peers = new ArrayList<>();
    private final Map<String, int[]> settings = new HashMap<>();
    /** Devices removed by hand. They need a new Allow even though they know the key. */
    private final Set<String> removed = new HashSet<>();
    private final Semaphore sockets = new Semaphore(MAX_SOCKETS);
    private int seq;

    Server(int port, String key, byte[] page, Runnable changed) throws IOException {
        this.key = key;
        this.page = page;
        this.changed = changed;
        socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(port));
        thread("accept", this::accept);
    }

    int port() {
        return socket.getLocalPort();
    }

    synchronized List<Peer> peers() {
        return new ArrayList<>(peers);
    }

    /** Sends one packet to every playing device. {@code when} is the host time to be heard. */
    void send(short[] pcm, int frames, double when) {
        byte[] data = new byte[16 + frames * 4];
        ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 1).put((byte) 0).putShort((short) frames).putInt(seq++).putDouble(when);
        b.asShortBuffer().put(pcm, 0, frames * 2);
        byte[] frame = null;
        for (Peer p : peers()) {
            if (!p.allowed) continue;
            if (frame == null) frame = Ws.frame(Ws.BINARY, data, false);
            p.push(frame);
        }
    }

    @Override public void close() {
        quiet(socket);
        List<Peer> all = peers();
        for (Peer p : all) p.leave("s end");
        try {
            // Time for the goodbye to go out.
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (Peer p : all) quiet(p.socket);
    }

    private void accept() {
        while (!socket.isClosed()) {
            Socket s = null;
            try {
                s = socket.accept();
                if (!sockets.tryAcquire()) {
                    s.close();
                    continue;
                }
                final Socket client = s;
                thread("peer", () -> {
                    try {
                        serve(client);
                    } catch (IOException | RuntimeException e) {
                        // The device left or sent something invalid. Either way it is dropped.
                    } finally {
                        quiet(client);
                        sockets.release();
                    }
                });
            } catch (IOException e) {
                if (s != null) quiet(s);
            }
        }
    }

    private void serve(Socket s) throws IOException {
        s.setSoTimeout(15000);
        s.setTcpNoDelay(true);
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream()));
        OutputStream out = s.getOutputStream();
        String head = Ws.head(in);
        String[] request = head.split(" ", 3);
        String path = request.length == 3 && request[0].equals("GET") ? request[1] : "";
        String wsKey = Ws.header(head, "Sec-WebSocket-Key");
        if (!path.startsWith("/ws?") || wsKey.isEmpty()) {
            boolean ok = path.equals("/") || path.startsWith("/?");
            byte[] body = ok ? page : new byte[0];
            out.write(("HTTP/1.1 " + (ok ? "200 OK" : "404 Not Found")
                    + "\r\nContent-Type: text/html; charset=utf-8\r\nCache-Control: no-store\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
            return;
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                + Ws.accept(wsKey) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        Peer p = new Peer(s, param(path, "n"), param(path, "i"));
        // The key travels in the query, so compare it in constant time.
        p.allowed = MessageDigest.isEqual(bytes(key), bytes(param(path, "k")));
        if (!add(p)) {
            out.write(Ws.text("s full", false));
            out.write(Ws.frame(Ws.CLOSE, new byte[0], false));
            out.flush();
            s.shutdownOutput();
            s.setSoTimeout(2000);
            for (int i = 0; i < 20; i++) Ws.read(in, 1024);
            return;
        }
        try {
            thread("send", () -> p.pump(out));
            p.greet();
            changed.run();
            while (true) {
                Ws f = Ws.read(in, 1024);
                if (f.op == Ws.CLOSE) return;
                if (f.op == Ws.PING) p.push(Ws.frame(Ws.PONG, f.data, false));
                if (f.op == Ws.TEXT) p.message(f.text());
            }
        } finally {
            synchronized (this) {
                peers.remove(p);
            }
            p.gone = true;
            p.queue.clear();
            p.queue.offer(new byte[0]);
            changed.run();
        }
    }

    private synchronized boolean add(Peer p) {
        if (removed.contains(p.id)) p.allowed = false;
        // A device that dropped off Wi-Fi comes back before its old socket times out: replace it.
        for (Peer old : new ArrayList<>(peers)) {
            if (old.id.equals(p.id) && (p.allowed || !old.allowed)) {
                old.leave("s no");
            }
        }
        if (count(p.allowed) >= (p.allowed ? MAX : MAX_WAITING)) return false;
        int[] saved = settings.get(p.id);
        if (saved != null) {
            p.volume = saved[0];
            p.trim = saved[1];
        }
        peers.add(p);
        return true;
    }

    private int count(boolean allowed) {
        int n = 0;
        for (Peer p : peers) if (p.allowed == allowed) n++;
        return n;
    }

    /** One linked device. */
    final class Peer {
        final String name;
        /** Stays the same for one device, so its volume and timing come back with it. */
        private final String id;
        volatile boolean allowed;
        volatile int volume = 80, trim;
        volatile double error = Double.NaN;
        private volatile boolean gone;
        private final Socket socket;
        private final LinkedBlockingDeque<byte[]> queue = new LinkedBlockingDeque<>();

        Peer(Socket s, String name, String id) {
            socket = s;
            this.name = clean(name, "Device");
            this.id = clean(id, s.getInetAddress().getHostAddress() + " " + this.name);
        }

        /** Lets a waiting device in. False when five are already linked. */
        boolean allow() {
            synchronized (Server.this) {
                if (!allowed && count(true) >= MAX) return false;
                allowed = true;
                removed.remove(id);
            }
            greet();
            changed.run();
            return true;
        }

        void volume(int v) {
            volume = clamp(v, 0, 100);
            save();
            say("v " + volume);
        }

        void trim(int ms) {
            trim = clamp(ms, -250, 250);
            save();
            say("d " + trim);
        }

        /** Unlinks the device until it is allowed again. */
        void remove() {
            synchronized (Server.this) {
                if (removed.size() > 100) removed.clear();
                removed.add(id);
            }
            leave("s no");
        }

        /** Says goodbye, so that the device does not come back by itself. */
        private void leave(String goodbye) {
            synchronized (Server.this) {
                peers.remove(this);
            }
            allowed = false;
            queue.clear();
            say(goodbye);
            push(Ws.frame(Ws.CLOSE, new byte[0], false));
            push(new byte[0]);
            changed.run();
        }

        private void save() {
            synchronized (Server.this) {
                if (settings.size() > 100) settings.clear();
                settings.put(id, new int[] {volume, trim});
            }
        }

        private void greet() {
            if (allowed) {
                say("k " + key);
                say("v " + volume);
                say("d " + trim);
            }
            say(allowed ? "s ok" : "s wait");
        }

        private void message(String m) {
            String[] a = m.split(" ");
            if (a.length != 2) return;
            if (a[0].equals("p")) {
                // The time is echoed back, so only accept a number.
                say("P " + Double.parseDouble(a[1]) + " " + Ws.now());
            } else if (a[0].equals("v") && allowed) {
                volume = clamp((int) Double.parseDouble(a[1]), 0, 100);
                save();
                changed.run();
            } else if (a[0].equals("e") && allowed) {
                error = Double.parseDouble(a[1]);
                changed.run();
            }
        }

        private void say(String m) {
            push(Ws.text(m, false));
        }

        private void push(byte[] frame) {
            if (gone) return;
            queue.offer(frame);
            // Over a second behind: this device cannot keep up, so skip old audio instead of drifting.
            if (queue.size() > 60 && frame.length > 1000) {
                for (Iterator<byte[]> i = queue.iterator(); i.hasNext(); ) {
                    if (i.next().length > 1000) {
                        i.remove();
                        break;
                    }
                }
            }
            if (queue.size() > 400) quiet(socket);
        }

        /** Writer thread. An empty array ends it. */
        private void pump(OutputStream out) {
            try {
                for (byte[] f; (f = queue.take()).length > 0; ) out.write(f);
                // The reader closes the socket once the device hangs up, so the goodbye is not lost.
                socket.shutdownOutput();
            } catch (IOException | InterruptedException e) {
                quiet(socket);
            }
        }
    }

    private static String clean(String s, String otherwise) {
        s = s.replaceAll("\\p{C}", "").trim();
        return s.isEmpty() ? otherwise : s.substring(0, Math.min(40, s.length()));
    }

    static String param(String path, String name) {
        for (String kv : path.substring(path.indexOf('?') + 1).split("&")) {
            if (kv.startsWith(name + "=")) {
                try {
                    return URLDecoder.decode(kv.substring(name.length() + 1), "UTF-8");
                } catch (UnsupportedEncodingException | IllegalArgumentException e) {
                    return "";
                }
            }
        }
        return "";
    }

    static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static void quiet(Closeable c) {
        try {
            c.close();
        } catch (IOException e) {
            // Nothing useful to do.
        }
    }

    static Thread thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    static void join(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
