package unison;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * A small Bluetooth stack for a plug-in USB adapter. Android sends music to only one regular Bluetooth
 * speaker; with a radio of its own, Unison can play to several. It does just what that takes: find,
 * pair (HCI), open channels (L2CAP) and stream (AVDTP, the transport below A2DP). {@code Phone} replaces
 * all but the last with the phone's own Bluetooth.
 *
 * <p>The adapter's reader thread calls {@link #event} and {@link #data} and must never wait. Everything
 * that waits for an answer runs on {@link #work}, one step at a time, as adapters expect.
 */
class Bt {
    /** More than this is too much for one adapter's radio. */
    static final int MAX = 4;
    /** How long a speaker holds sound before playing it, when it does not say. */
    private static final double DELAY = 200;
    static final int AVDTP = 25, AVCTP = 23;
    private static final int SDP = 1, PAGE = 0x0405, PAIR = 0x0411, ENCRYPT = 0x0413;

    /** The adapter itself. Each call hands over one whole packet. */
    interface Port {
        void command(byte[] packet) throws IOException;
        void data(byte[] packet) throws IOException;
        /** The file that common Realtek adapters need on every start. */
        byte[] firmware() throws IOException;
        void close();
    }

    enum State {OFF, CONNECTING, READY}

    private final Port port;
    private final Runnable changed;
    /** Hears which button was pressed on a speaker: one of the numbers below. */
    volatile IntConsumer pressed = key -> {};
    static final int PLAY = 0x44, STOP = 0x45, PAUSE = 0x46, NEXT = 0x4b, PREVIOUS = 0x4c;
    private final ScheduledExecutorService work = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "bluetooth");
        t.setDaemon(true);
        return t;
    });

    /** Speakers to keep connected, and those found by the latest scan. */
    final List<Sink> sinks = new CopyOnWriteArrayList<>(), found = new CopyOnWriteArrayList<>();
    volatile boolean ready, scanning;
    /** Why the adapter cannot be used, or null. */
    volatile String problem;

    // Guarded by this.
    volatile boolean gone;
    private boolean closing;
    /** How long to wait for the first answer before asking again. */
    int patience = 6000;
    /** Whether speakers cannot be heard any more, only played to. */
    volatile boolean deaf;
    /** Whether it may become {@link #deaf} at any moment, so that no more may wait in Android than then. */
    volatile boolean soon;
    private boolean inquiring;
    private final ArrayDeque<byte[]> commands = new ArrayDeque<>();
    private int slots = 1, asked;
    private byte[] answer;
    private int room = 27, buffers = 1, credits;
    private int lastId;

    /** @param saved what {@link #save} returned earlier, or "" */
    Bt(Port port, String saved, Runnable changed) {
        this.port = port;
        this.changed = changed;
        for (String line : saved.split("\n")) {
            String[] f = line.split(" ", 3);
            if (f.length < 3 || f[0].length() != 12) continue;
            Sink s = new Sink(bytes(f[0]), f[2]);
            if (f[1].length() == 32) s.key = bytes(f[1]);
            sinks.add(s);
        }
    }

    /** The speakers and their pairing keys, one per line. */
    String save() {
        StringBuilder b = new StringBuilder();
        for (Sink s : sinks) if (!s.forgotten) b.append(hex(s.address)).append(' ').append(s.key == null ? "-" : hex(s.key)).append(' ').append(s.name).append('\n');
        return b.toString();
    }

    void note(Sink s, String what) {
        Log.add(s.name + ": " + what);
    }

    /** Notes how each speaker is doing. */
    synchronized void status() {
        for (Sink s : sinks) {
            if (s.state != State.OFF) note(s, String.format(Locale.ROOT, "%s, %b, %d packets, loudest %.0f%%, volume %.0f%%, %d skipped, %d waiting, held up %.0f ms (%d times), answers in %.0f ms (usually %d, %d doubts), quality %d, up to %d bytes, delay %.0f, remote %b",
                    s.state, s.streaming, s.sequence, s.peak / 327.68, s.gain * 100, s.dropped, s.queue.size(), s.held, s.stuck, s.answered, s.usual, s.doubts, s.pool, s.media == null ? 0 : s.media.mtu, s.delay, s.control != null));
            s.peak = 0;
            s.held = s.answered = 0;
            s.stuck = 0;
        }
    }

    void start() {
        submit(() -> {
            try {
                prepare();
                Log.add("Bluetooth is ready for " + sinks.size() + " speakers");
                for (Sink s : sinks) if (s.problem == null) connect(s);
                ready = true;
            } catch (IOException e) {
                if (!gone) problem = e.getMessage();
                Log.add("Bluetooth cannot start: " + e.getMessage());
            }
            changed.run();
        });
    }

    /** Looks for speakers in pairing mode for about ten seconds. */
    void scan() {
        if (!ready || scanning) return;
        scanning = true;
        found.clear();
        submit(() -> {
            try {
                synchronized (this) {
                    inquiring = true;
                }
                need(command(0x0401, 0x33, 0x8b, 0x9e, 8, 0));
                pause(() -> !inquiring, 14000);
                for (Sink s : found) {
                    if (!s.name.isEmpty()) continue;
                    s.named = false;
                    command(0x0419, s.address, 2, 0, 0, 0);
                    pause(() -> s.named, 6000);
                }
            } catch (IOException e) {
                // Whatever was found so far still counts.
            } finally {
                scanning = false;
                changed.run();
            }
        });
        changed.run();
    }

    /** Pairs with a speaker that was found, and keeps it. */
    void add(Sink s) {
        if (sinks.size() >= MAX || !found.remove(s)) return;
        sinks.add(s);
        // Searching and connecting at once would slow both down.
        synchronized (this) {
            if (inquiring) send(0x0402);
            inquiring = false;
            notifyAll();
        }
        connect(s);
    }

    void connect(Sink s) {
        s.state = State.CONNECTING;
        s.problem = null;
        s.picky = s.absent = false;
        s.tries = 0;
        s.spare = spare();
        submit(() -> open(s));
        changed.run();
    }

    /** Starts all speakers that are ready, even if there is no music now, and returns whether all of them play. */
    final boolean begin() {
        synchronized (this) {
            for (Sink s : sinks) if (s.state == State.READY && !s.streaming) s.ask(Ws.now());
        }
        return pause(() -> {
            for (Sink s : sinks) if (s.state == State.READY && !s.streaming) return false;
            return true;
        }, 2000);
    }

    /** Whether the link to a speaker may fall asleep while music plays, unless something is asked now and then. */
    boolean sleepy() {
        return false;
    }

    /** How often to try again when a speaker does not connect at first. */
    int spare() {
        return 0;
    }

    void remove(Sink s) {
        remove(s, true);
        changed.run();
    }

    /** Lets a speaker go, but keeps it in the list. */
    void disconnect(Sink s) {
        s.picky = false;
        s.problem = null;
        remove(s, false);
        changed.run();
    }

    private synchronized void remove(Sink s, boolean forget) {
        s.state = State.OFF;
        if (s.handle < 0 && s.step == PAGE) send(0x0408, s.address);
        else drop(s);
        // Its last events must still find it.
        if (forget) s.forgotten = true;
        if (forget && s.handle < 0) sinks.remove(s);
    }

    void close() {
        synchronized (this) {
            if (closing) return;
            closing = true;
        }
        for (Sink s : sinks) remove(s, false);
        Thread t = new Thread(() -> {
            pause(() -> {
                for (Sink s : sinks) if (s.handle >= 0) return false;
                return true;
            }, 500);
            gone(null);
            shut();
        }, "bluetooth close");
        t.start();
    }

    /** Lets go of the radio. */
    void shut() {
        port.close();
    }

    /** The adapter was unplugged or stopped working. */
    void gone(String why) {
        synchronized (this) {
            if (gone) return;
            gone = true;
            ready = false;
            problem = why;
            Log.add("Bluetooth let go" + (why == null ? "" : ": " + why));
            for (Sink s : sinks) {
                s.state = State.OFF;
                s.clear(); // Nothing more goes to the adapter
            }
            notifyAll();
        }
        work.shutdown();
        changed.run();
    }

    private void submit(Runnable r) {
        try {
            work.execute(r);
        } catch (RejectedExecutionException e) {
            // Already closed.
        }
    }

    // ---- Commands (HCI) ----

    void prepare() throws IOException {
        need(command(0x0c03));
        byte[] v = need(command(0x1001));
        if (v.length > 8 && word(v, 5) == 0x5d && v[8] >= (byte) 0x87 && v[8] <= (byte) 0x89) {
            // A Realtek chip that has just been plugged in. Once its firmware runs, this is the file's version instead.
            if (word(v, 7) != 0x8761 || word(v, 2) != 0xb) throw new IOException("This adapter's chip is not supported. Try one with an RTL8761B chip.");
            patch();
            need(command(0x0c03));
        }
        byte[] b = need(command(0x1005));
        synchronized (this) {
            room = word(b, 1);
            credits = buffers = word(b, 4);
        }
        if (room == 0 || buffers == 0) throw new IOException("This adapter only supports Bluetooth Low Energy, which speakers do not use.");
        // Old adapters lack some of these, and work without.
        command(0x0c01, 0xff, 0xff, 0xfb, 0xff, 0x07, 0xf8, 0xbf, 0x3d); // hear about pairing
        command(0x0c56, 1); // pair without a PIN
        command(0x0c45, 2); // names in scan results
        command(0x080f, 0, 0); // no power saving or role changes while streaming
        command(0x0c24, 0x0c, 0x02, 0x5a); // be seen as a phone
        command(0x0c13, Arrays.copyOf("Unison".getBytes("UTF-8"), 248));
    }

    /** Loads the part of Realtek's firmware file that fits this chip. */
    private void patch() throws IOException {
        int rom = need(command(0xfc6d))[1] + 1;
        byte[] f = port.firmware();
        int n = word(f, 12);
        for (int i = 0; i < n; i++) {
            if (word(f, 14 + i * 2) != rom) continue;
            int size = word(f, 14 + n * 2 + i * 2), from = word(f, 14 + n * 4 + i * 4) | word(f, 16 + n * 4 + i * 4) << 16;
            // The file's version replaces the last four bytes. A short standard configuration follows.
            byte[] p = join(Arrays.copyOfRange(f, from, from + size - 4), Arrays.copyOfRange(f, 8, 12), 0x55, 0xab, 0x23, 0x87, 0, 0);
            for (int at = 0, index = 0; at < p.length; at += 252, index = index == 0x7f ? 1 : index + 1) {
                int end = Math.min(at + 252, p.length);
                need(command(0xfc20, index | (end == p.length ? 0x80 : 0), Arrays.copyOfRange(p, at, end)));
            }
            return;
        }
        throw new IOException("This adapter's chip is not supported. Try one with an RTL8761B chip.");
    }

    /** Sends a command and waits for its answer, which starts with a status byte. Only on {@link #work}. */
    private synchronized byte[] command(int op, Object... params) throws IOException {
        asked = op;
        answer = null;
        send(op, params);
        if (!pause(() -> answer != null, 5000)) throw new IOException("The adapter does not answer. Unplug it and plug it in again.");
        return answer;
    }

    private static byte[] need(byte[] answer) throws IOException {
        if (answer[0] != 0) throw new IOException("The adapter refused (" + answer[0] + "). Unplug it and plug it in again.");
        return answer;
    }

    private synchronized void send(int op, Object... params) {
        byte[] p = join(params);
        commands.add(join(op, op >> 8, p.length, p));
        flush();
    }

    private void flush() {
        try {
            while (slots > 0 && !commands.isEmpty()) {
                slots--;
                port.command(commands.poll());
            }
        } catch (IOException e) {
            // The reader notices too, and reports it.
        }
    }

    /** Waits for something the reader thread will bring about. False if it took too long. */
    final synchronized boolean pause(BooleanSupplier ok, long ms) {
        double end = Ws.now() + ms;
        try {
            while (!ok.getAsBoolean() && !gone) {
                long left = (long) (end - Ws.now());
                if (left <= 0) return false;
                wait(left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ok.getAsBoolean();
    }

    /** One event from the adapter. */
    void event(byte[] e) {
        try {
            handle(e);
        } catch (RuntimeException broken) {
            // Cut short or malformed. Nothing sensible can be done with it.
        }
    }

    private synchronized void handle(byte[] e) {
        Sink s;
        switch (e[0] & 255) {
            case 0x01: // Scan finished
                inquiring = false;
                break;
            case 0x02: // Found, in three levels of detail
            case 0x22:
                int n = e[2];
                for (int i = 0; i < n; i++) found(Arrays.copyOfRange(e, 3 + i * 6, 9 + i * 6), e[3 + n * (e[0] == 2 ? 9 : 8) + i * 3 + 1], "");
                break;
            case 0x2f:
                String name = "";
                for (int i = 17; i < e.length && e[i] != 0; i += (e[i] & 255) + 1) {
                    if (e[i + 1] == 9 || e[i + 1] == 8 && name.isEmpty()) name = clean(e, i + 2, i + 1 + (e[i] & 255));
                }
                found(Arrays.copyOfRange(e, 3, 9), e[12], name);
                break;
            case 0x03: // Connected, or not
                s = sink(e, 5);
                if (s == null) break;
                if (s.step == PAGE) s.status = e[2] & 255;
                if (e[2] == 0) s.handle = word(e, 3);
                break;
            case 0x05: // Disconnected
                s = sink(word(e, 3));
                if (s != null) lost(s, e[5] & 255);
                break;
            case 0x06: // Paired, or not
                s = sink(word(e, 3));
                if (s != null && s.step == PAIR) s.status = e[2] & 255;
                break;
            case 0x07: // Name
                for (Sink f : found) {
                    if (!Arrays.equals(f.address, Arrays.copyOfRange(e, 3, 9))) continue;
                    f.named = true;
                    if (e[2] == 0) f.name = clean(e, 9, e.length);
                    changed.run();
                }
                break;
            case 0x08: // Encrypted, or not
                s = sink(word(e, 3));
                if (s == null) break;
                s.secret = e[2] == 0 && e[5] != 0;
                if (s.step == ENCRYPT) s.status = s.secret ? 0 : e[2] == 0 ? 0x25 : e[2] & 255;
                break;
            case 0x0e: // A command is done
                slots = e[2];
                if (word(e, 3) == asked) answer = e.length > 5 ? Arrays.copyOfRange(e, 5, e.length) : new byte[1];
                flush();
                break;
            case 0x0f: // A command is under way, or was refused
                slots = e[3];
                if (word(e, 4) == asked) answer = new byte[] {e[2]};
                flush();
                break;
            case 0x13: // Packets left the adapter
                for (int i = 0; i < e[2]; i++) {
                    s = sink(word(e, 3 + i * 4));
                    if (s == null) continue;
                    int done = Math.min(word(e, 5 + i * 4), s.flying);
                    s.flying -= done;
                    credits += done;
                }
                pump();
                break;
            case 0x16: // A speaker from before 2007 asks for a PIN, which is always this
                send(0x040d, Arrays.copyOfRange(e, 2, 8), 4, Arrays.copyOf(new byte[] {'0', '0', '0', '0'}, 16));
                break;
            case 0x17: // Known from before?
                s = sink(e, 2);
                if (s != null && s.key != null) send(0x040b, s.address, s.key);
                else send(0x040c, Arrays.copyOfRange(e, 2, 8));
                break;
            case 0x18: // The key for next time
                s = sink(e, 2);
                if (s == null) break;
                s.key = Arrays.copyOfRange(e, 8, 24);
                changed.run();
                break;
            case 0x31: // No screen or buttons, so nobody has to compare numbers
                send(0x042b, Arrays.copyOfRange(e, 2, 8), 3, 0, 4);
                break;
            case 0x33:
                send(0x042c, Arrays.copyOfRange(e, 2, 8));
                break;
            default:
        }
        notifyAll();
    }

    private void found(byte[] address, int major, String name) {
        if ((major & 31) != 4 || sink(address, 0) != null) return; // Only things that play sound
        for (Sink f : found) {
            if (!Arrays.equals(f.address, address)) continue;
            if (f.name.isEmpty()) f.name = name;
            return;
        }
        found.add(new Sink(address, name));
        changed.run();
    }

    private Sink sink(byte[] b, int at) {
        for (Sink s : sinks) if (Arrays.equals(s.address, Arrays.copyOfRange(b, at, at + 6))) return s;
        return null;
    }

    private Sink sink(int handle) {
        for (Sink s : sinks) if (s.handle == (handle & 0xfff)) return s;
        return null;
    }

    final void lost(Sink s, int why) {
        credits += s.flying;
        boolean was = s.state == State.READY;
        note(s, "lost, reason " + why);
        s.clear();
        if (s.forgotten) sinks.remove(s);
        s.status = why;
        if (was) {
            s.state = State.CONNECTING;
            again(s);
        }
        changed.run();
        pump();
    }

    /** Tries a few times to get a speaker back, but not forever: each try costs the others some radio time. */
    private void again(Sink s) {
        if (gone || deaf || s.tries >= 3) {
            s.state = State.OFF;
            if (deaf) s.problem = "The connection was lost.";
            return;
        }
        try {
            work.schedule(() -> open(s), 2L << s.tries++, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            s.state = State.OFF;
        }
    }

    // ---- Connecting ----

    private void open(Sink s) {
        if (gone || !sinks.contains(s) || s.state != State.CONNECTING) return;
        try {
            link(s);
            stream(s);
            synchronized (this) {
                if (s.handle < 0) throw new IOException("The connection was lost.");
                if (s.state != State.CONNECTING) { // Not wanted any more
                    drop(s);
                    return;
                }
                s.state = State.READY;
                s.picky = false; // It may have been until this try
                s.tries = 0;
                s.problem = null;
            }
            Server.thread("remote", () -> remote(s)); // Some never answer, and others wait to be connected
        } catch (IOException e) {
            synchronized (this) {
                if (s.handle >= 0) {
                    drop(s);
                    pause(() -> s.handle < 0, 3000);
                }
                if (s.state != State.CONNECTING) return;
                s.problem = e.getMessage();
                note(s, "failed: " + s.problem);
                if (s.tries > 0) again(s);
                else if (s.spare-- > 0 && !gone) work.schedule(() -> open(s), 2, TimeUnit.SECONDS);
                else s.state = State.OFF;
            }
        }
        changed.run();
    }

    /** Connects, pairs if needed, and switches encryption on. */
    void link(Sink s) throws IOException {
        for (int attempt = 0; ; attempt++) {
            synchronized (this) {
                s.clear();
                s.status = -1;
                s.step = PAGE;
            }
            need(command(PAGE, s.address, 0x18, 0xcc, 2, 0, 0, 0, 0));
            pause(() -> s.status >= 0, 12000);
            if (s.handle < 0) {
                s.step = 0;
                throw new IOException("Not found. Turn the speaker on, and disconnect it from other phones.");
            }
            command(0x0c37, s.handle, s.handle >> 8, 0x40, 0x1f); // notice a lost speaker within 5 s
            int result = secure(s, PAIR, s.handle, s.handle >> 8);
            // Some speakers do this themselves.
            if (result == 0 && !s.secret) result = secure(s, ENCRYPT, s.handle, s.handle >> 8, 1);
            if (result == 0) return;
            boolean forgotten = s.key != null && (result == 5 || result == 6);
            if (forgotten) s.key = null;
            if (s.handle >= 0) {
                send(0x0406, s.handle, s.handle >> 8, 0x13);
                pause(() -> s.handle < 0, 3000);
            }
            if (!forgotten || attempt > 0) throw new IOException("Could not pair. Put the speaker in pairing mode and try again.");
        }
    }

    /** Runs one step of pairing and returns its result: 0 when it worked. */
    private int secure(Sink s, int op, Object... params) throws IOException {
        if (s.handle < 0) return s.status;
        s.step = op;
        s.status = -1;
        int refused = command(op, params)[0];
        if (refused != 0) return refused;
        return pause(() -> s.status >= 0, 30000) ? s.status : -1;
    }

    /** Agrees on a format and opens the way for the music. */
    private void stream(Sink s) throws IOException {
        for (int i = 0; s.signal == null && i < 2; i++) {
            Channel c = channel(s, AVDTP);
            // Both sides may have tried at the same moment, in which case the speaker's own attempt counts.
            synchronized (this) {
                if (c != null) s.signal = c;
                notifyAll();
            }
            if (c == null) pause(() -> s.signal != null, 1000);
        }
        Channel signal = s.signal;
        if (signal == null || !pause(() -> signal.open() || signal.refused, 5000) || signal.refused) throw new IOException("This does not seem to be a speaker.");
        byte[] ends = null;
        for (int waited = 0; ends == null && waited < 7500; waited += patience) ends = ask(s, 1); // Some miss the first question
        for (int i = 0; ends != null && i + 1 < ends.length; i += 2) {
            // Audio, receiving, not in use.
            if ((ends[i] & 2) != 0 || (ends[i + 1] & 0xf8) != 8) continue;
            int end = ends[i] & 0xfc;
            byte[] c = ask(s, 12, end);
            if (c == null) c = ask(s, 2, end);
            if (c == null) continue;
            boolean usable = false, delays = false;
            int least = 2, most = 53;
            for (int k = 0; k + 1 < c.length; k += 2 + (c[k + 1] & 255)) {
                if (c[k] == 8) delays = true;
                if (c[k] != 7 || c[k + 1] < 6 || k + 7 >= c.length || c[k + 2] != 0 || c[k + 3] != 0) continue;
                usable = (c[k + 4] & 0x11) == 0x11 && (c[k + 5] & 0x15) == 0x15;
                least = Math.max(least, c[k + 6] & 255);
                most = Math.min(most, c[k + 7] & 255);
            }
            if (!usable || most < least) continue;
            byte[] format = {7, 6, 0, 0, 0x11, 0x15, (byte) least, (byte) most};
            if (ask(s, 3, end, 4, 1, 0, format, delays ? new byte[] {8, 0} : new byte[0]) == null) continue;
            if (ask(s, 6, end) == null) break;
            Channel media = channel(s, AVDTP);
            if (media == null) break;
            s.end = end;
            s.least = least;
            s.most = s.pool = Math.max(least, Math.min(51, most));
            s.media = media;
            return;
        }
        throw new IOException(refusal());
    }

    /** Opens the remote control's channel. Some speakers stay silent until they hear there that music plays. */
    private void remote(Sink s) {
        if (s.control != null) return;
        try {
            channel(s, AVCTP);
        } catch (IOException e) {
            // Most play without.
        }
        note(s, s.control != null ? "remote control open" : "no remote control");
        changed.run();
    }

    /** What to tell the user about a speaker that takes no music. */
    String refusal() {
        return "This speaker refused to play.";
    }

    // ---- Channels (L2CAP) ----

    static final class Channel {
        final int psm, here;
        int there, mtu = 672;
        boolean accepted, agreed, refused;
        /** For the remote control: which question to answer when the music starts or stops, or -1, and what was said last. */
        int watching = -1, said;

        Channel(int psm, int here) {
            this.psm = psm;
            this.here = here;
        }

        boolean open() {
            return accepted && agreed && !refused;
        }
    }

    Channel channel(Sink s, int psm) throws IOException {
        Channel c;
        synchronized (this) {
            if (s.handle < 0) return null;
            c = new Channel(psm, s.free());
            if (psm == AVCTP) {
                if (s.control != null) return s.control; // The speaker was faster
                s.control = c; // Its first question may come at once
            }
            s.channels.put(c.here, c);
            signal(s, 2, id(), psm, 0, c.here, 0);
        }
        if (pause(() -> c.open() || c.refused || s.handle < 0, 8000) && c.open()) return c;
        synchronized (this) {
            // If the speaker takes it after all, that is answered by closing it.
            if (s.channels.remove(c.here, c) && c.there != 0) signal(s, 6, id(), c.there, c.there >> 8, c.here, 0);
            if (s.control == c) s.control = null;
        }
        return null;
    }

    private int id() {
        return lastId = lastId % 250 + 1;
    }

    private void signal(Sink s, int code, int id, Object... params) {
        byte[] p = join(params);
        packet(s, 1, join(code, id, p.length, p.length >> 8, p));
    }

    /** One piece of data from the adapter. */
    synchronized void data(byte[] d) {
        try {
            Sink s = sink(word(d, 0));
            if (s == null) return;
            if ((d[1] & 0x30) != 0x10) s.partial = new ByteArrayOutputStream();
            if (s.partial == null) return;
            s.partial.write(d, 4, d.length - 4);
            byte[] p = s.partial.toByteArray();
            if (p.length < 4 || p.length < 4 + word(p, 0)) return;
            s.partial = null;
            int cid = word(p, 2);
            p = Arrays.copyOfRange(p, 4, 4 + word(p, 0));
            if (cid == 1) {
                for (int at = 0; at + 4 <= p.length; at += 4 + word(p, at + 2)) {
                    control(s, p[at], p[at + 1], Arrays.copyOfRange(p, at + 4, at + 4 + word(p, at + 2)));
                }
            } else {
                Channel c = s.channels.get(cid);
                if (c != null && c.psm == SDP) describe(s, c, p);
                else if (c != null && c.psm == AVCTP) avrcp(s, c, p);
                else if (c != null && c != s.media) avdtp(s, c, p);
            }
        } catch (RuntimeException broken) {
            // Cut short or malformed.
        }
        notifyAll();
    }

    private void control(Sink s, int code, int id, byte[] p) {
        Channel c;
        switch (code) {
            case 2: // The speaker opens a channel
                int psm = word(p, 0), there = word(p, 2);
                boolean known = psm == SDP || psm == AVCTP || psm == AVDTP;
                if (!known || psm == AVDTP && (s.signal != null || s.opening()) || psm == AVCTP && s.control != null && s.control.open()) {
                    signal(s, 3, id, 0, 0, there, there >> 8, known ? 4 : 2, 0, 0, 0);
                    break;
                }
                c = new Channel(psm, s.free());
                s.channels.put(c.here, c);
                c.there = there;
                if (psm == AVDTP) s.signal = c;
                if (psm == AVCTP) {
                    if (s.control != null) s.control.refused = true; // Both sides tried at once, and one is enough
                    s.control = c;
                }
                signal(s, 3, id, c.here, 0, there, there >> 8, 0, 0, 0, 0);
                configure(s, c);
                break;
            case 3: // Our channel was accepted, refused, or will take a moment
                c = s.channels.get(word(p, 2));
                if (c == null && word(p, 4) == 0) signal(s, 6, id(), p[0], p[1], p[2], p[3]); // Not wanted any more
                if (c == null || word(p, 4) == 1) break;
                if (word(p, 4) != 0) {
                    c.refused = true;
                    break;
                }
                c.there = word(p, 0);
                configure(s, c);
                break;
            case 4: // How the speaker wants it
                c = s.channels.get(word(p, 0));
                if (c == null) break;
                int result = 0;
                byte[] instead = {};
                for (int i = 4; i + 1 < p.length; i += 2 + (p[i + 1] & 255)) {
                    if (p[i] == 1) c.mtu = word(p, i + 2);
                    if (p[i] == 4 && p[i + 2] != 0) {
                        result = 1;
                        instead = new byte[] {4, 9, 0, 0, 0, 0, 0, 0, 0, 0, 0};
                    } else if (p[i] > 7) { // Unknown. Negative ones may be ignored.
                        result = 3;
                        instead = new byte[] {p[i], 0};
                    }
                }
                signal(s, 5, id, c.there, c.there >> 8, p[2] & 1, 0, result, 0, instead);
                if (result == 0 && (p[2] & 1) == 0) c.agreed = true;
                break;
            case 5: // Our wishes were heard
                c = s.channels.get(word(p, 0));
                if (c == null) break;
                if (word(p, 4) == 0) c.accepted = true;
                else if (word(p, 4) != 4) c.refused = true;
                break;
            case 6: // The speaker closes a channel
                signal(s, 7, id, p);
                c = s.channels.remove(word(p, 0));
                if (c == null) break;
                c.refused = true;
                if (c == s.control) s.control = null;
                else if (c == s.signal || c == s.media) drop(s);
                break;
            case 8: // Are you there?
                signal(s, 9, id, p);
                break;
            case 10: // What can you do?
                if (p[0] == 2) signal(s, 11, id, 2, 0, 0, 0, 0, 0, 0, 0);
                else if (p[0] == 3) signal(s, 11, id, 3, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0);
                else signal(s, 11, id, p[0], 0, 1, 0);
                break;
            default:
        }
    }

    private void configure(Sink s, Channel c) {
        signal(s, 4, id(), c.there, c.there >> 8, 0, 0, 1, 2, 672, 672 >> 8);
    }

    void drop(Sink s) {
        if (s.handle >= 0) send(0x0406, s.handle, s.handle >> 8, 0x13);
    }

    /** Queues one packet for a speaker, cut to the adapter's size. */
    synchronized void packet(Sink s, int cid, byte[] p) {
        if (s.handle < 0) return;
        p = join(p.length, p.length >> 8, cid, cid >> 8, p);
        for (int at = 0; at < p.length; at += room) {
            int n = Math.min(room, p.length - at);
            s.queue.add(join(s.handle, s.handle >> 8 | (at == 0 ? 0x20 : 0x10), n, n >> 8, Arrays.copyOfRange(p, at, at + n)));
        }
        pump();
    }

    /** Hands packets to the adapter while it has room, in turns, so one bad link cannot starve the rest. */
    private void pump() {
        int links = 0;
        for (Sink s : sinks) if (s.handle >= 0) links++;
        int share = Math.max(2, buffers / Math.max(1, links));
        try {
            for (boolean any = true; any && credits > 0; ) {
                any = false;
                for (Sink s : sinks) {
                    if (credits == 0 || s.flying >= share || s.queue.isEmpty()) continue;
                    port.data(s.queue.poll());
                    credits--;
                    s.flying++;
                    any = true;
                }
            }
        } catch (IOException e) {
            // The reader notices too, and reports it.
        }
    }

    /** What this is: a source of music (A2DP), and a player that buttons can control (AVRCP). Each part starts with its number. */
    private static final byte[][][] RECORDS = {{
        {0, 0, 10, 0, 1, 0, 1},
        {0, 1, 0x35, 3, 0x19, 0x11, 0x0a},
        {0, 4, 0x35, 16, 0x35, 6, 0x19, 1, 0, 9, 0, AVDTP, 0x35, 6, 0x19, 0, AVDTP, 9, 1, 3},
        {0, 9, 0x35, 8, 0x35, 6, 0x19, 0x11, 0x0d, 9, 1, 3},
        {3, 0x11, 9, 0, 1},
    }, {
        {0, 0, 10, 0, 1, 0, 2},
        {0, 1, 0x35, 3, 0x19, 0x11, 0x0c},
        {0, 4, 0x35, 16, 0x35, 6, 0x19, 1, 0, 9, 0, AVCTP, 0x35, 6, 0x19, 0, 0x17, 9, 1, 2},
        {0, 9, 0x35, 8, 0x35, 6, 0x19, 0x11, 0x0e, 9, 1, 3},
        {3, 0x11, 9, 0, 1},
    }};
    /** What each of them is found by. */
    private static final List<List<Integer>> NAMES = Arrays.asList(Arrays.asList(0x110a, 0x110d, 0x0100, 0x19), Arrays.asList(0x110c, 0x110e, 0x0100, 0x17));

    /** Answers a speaker that asks what this is (SDP). */
    private void describe(Sink s, Channel c, byte[] q) {
        // Which services it looks for, how much it can take, and which parts it wants.
        int at = q[0] == 4 ? 9 : 7 + q[6], most = big(q, at), count = 0;
        byte[] found = {}, lists = {};
        for (int r = 0; r < RECORDS.length; r++) {
            boolean ours = q[0] == 4 && big(q, 5) == 1 && big(q, 7) == r + 1;
            for (int i = 5; q[0] != 4 && i + 2 < at; i++) ours |= q[i] == 0x19 && NAMES.get(r).contains(big(q, i + 1));
            if (!ours) continue;
            count++;
            found = join(found, 0, 1, 0, r + 1);
            if (q[0] == 2) continue;
            byte[] list = {};
            int end = at + 4 + q[at + 3];
            for (byte[] part : RECORDS[r]) {
                for (int i = at + 4; i < end; i += q[i] == 10 ? 5 : 3) {
                    int id = big(part, 0), from = big(q, i + 1);
                    if (id < from || id > (q[i] == 10 ? big(q, i + 3) : from)) continue;
                    list = join(list, 9, part);
                    break;
                }
            }
            lists = join(lists, 0x35, list.length, list);
        }
        byte[] a;
        if (q[0] == 2) {
            a = join(0, count, 0, count, found, 0);
        } else {
            if (q[0] == 6 || count == 0) lists = join(0x35, lists.length, lists);
            // What does not fit follows when it asks again.
            int end = at + 4 + q[at + 3], from = q[end] == 0 ? 0 : q[end + 1] & 255, to = Math.min(lists.length, from + most);
            a = join(0, to - from, Arrays.copyOfRange(lists, from, to), to < lists.length ? new byte[] {1, (byte) to} : new byte[1]);
        }
        packet(s, c.there, join(q[0] + 1, q[1], q[2], a.length >> 8, a.length, a));
    }

    private static int big(byte[] b, int at) {
        return (b[at] & 255) << 8 | b[at + 1] & 255;
    }

    // ---- Streams (AVDTP) ----

    /** Asks a speaker something and waits for its answer, or null if it says no. */
    private byte[] ask(Sink s, int what, Object... params) throws IOException {
        synchronized (this) {
            s.reply = null;
            if (s.signal == null) throw new IOException("The connection was lost.");
            s.waiting = tell(s, what, params);
            if (!pause(() -> s.waiting < 0 || s.handle < 0, what == 1 ? patience : 6000)) return null;
            if (s.handle < 0) throw new IOException("The connection was lost.");
            return s.reply;
        }
    }

    private int tell(Sink s, int what, Object... params) {
        s.label = s.label + 0x10 & 0xf0;
        packet(s, s.signal.there, join(s.label, what, join(params)));
        return s.label | what << 8;
    }

    /** Whether this only answers the question that keeps the link awake, which would fill the log. */
    final boolean routine(Sink s, byte[] p) {
        int c = s.checking;
        return c >= 0 && p.length > 0 && (p[0] & 0xf0) == (c & 0xf0);
    }

    final void avdtp(Sink s, Channel c, byte[] p) {
        int label = p[0] & 0xf0, type = p[0] & 3, what = p.length > 1 ? p[1] & 0x3f : 0;
        if ((p[0] & 0x0c) != 0) return; // Split messages. None that matter here are long enough.
        if (s.waiting >= 0 && (s.waiting & 0xf0) == label && (type == 1 || what == 0)) {
            // It does not know the question. Some say so in a way that looks like a question of their own.
            s.waiting = -1;
            return;
        }
        if (s.checking >= 0 && (s.checking & 0xf0) == label && (type == 1 || what == 0 || type != 0 && what == s.checking >> 8)) {
            // Even a no shows that the link is awake.
            s.told(s.lag = Ws.now() - s.checked);
            s.checking = -1;
            s.missed = 0;
            return;
        }
        if (type != 0) {
            if (s.waiting == (label | what << 8)) {
                if (type == 2) s.reply = Arrays.copyOfRange(p, 2, p.length);
                s.waiting = -1;
            } else if (what == 7 && s.starting) {
                s.starting = false;
                s.plays(type == 2);
                if (s.streaming) s.asks = -200; // It plays, so from now on be patient, for five minutes
            }
            return;
        }
        Object yes = new byte[0];
        switch (what) {
            case 1:
                yes = new byte[] {(byte) (s.media == null ? 4 : 6), 0};
                break;
            case 2:
            case 12:
                yes = new byte[] {1, 0, 7, 6, 0, 0, 0x11, 0x15, 2, 53};
                break;
            case 3: // The format is being chosen from this side
                packet(s, c.there, join(label | 3, what, 0, 0x13));
                return;
            case 7:
                s.plays(s.media != null);
                break;
            case 9: // It wants quiet, for a phone call perhaps, so leave it alone for a while
                s.askedAt = Ws.now() + 10000;
            case 8:
            case 10:
                s.plays(false);
                break;
            case 13:
                s.delay = Math.min(500, ((p[3] & 255) << 8 | p[4] & 255) / 10.);
                break;
            default:
                packet(s, c.there, join(label | 1, what));
                return;
        }
        packet(s, c.there, join(label | 2, what, yes));
        if (what != 8 && what != 10) return;
        s.askedAt = Ws.now() + 10000;
        Server.thread("hang up", () -> {
            pause(() -> gone, 300); // Let it hear the answer first
            synchronized (this) {
                if (s.signal == c) drop(s);
            }
        });
    }

    // ---- Remote control (AVRCP over AVCTP) ----

    /** Answers what a speaker asks a music player. */
    final synchronized void avrcp(Sink s, Channel c, byte[] p) {
        if (p.length < 3 || (p[0] & 0x0e) != 0) return; // Only whole questions
        int label = p[0] & 0xf0;
        if (big(p, 1) != 0x110e) { // Another service
            packet(s, c.there, join(label | 3, p[1], p[2]));
            return;
        }
        if (p.length < 6) return;
        int what = p[5];
        if (what == 0x30 || what == 0x31) { // What are you? Something that plays.
            remote(s, c, label, 12, 0xff, what, 7, 0x48, what == 0x30 ? new byte[] {0, 0x19, 0x58} : new byte[] {-1, -1, -1});
        } else if (what == 0x7c && p.length > 6 && Arrays.asList(PLAY, STOP, PAUSE, NEXT, PREVIOUS).contains(p[6] & 0x7f)) {
            remote(s, c, label, 9, Arrays.copyOfRange(p, 4, p.length));
            if (p[6] > 0) pressed.accept(p[6]); // Letting go of it is told too
        } else if (what != 0 || p.length < 13 || p[6] != 0 || big(p, 7) != 0x1958) {
            remote(s, c, label, 8, Arrays.copyOfRange(p, 4, p.length));
        } else {
            int pdu = p[9], of = p.length > 13 ? p[13] : 0, status = s.streaming ? 1 : 2;
            if (pdu == 0x10 && of == 2) player(s, c, label, 12, pdu, 2, 1, 0, 0x19, 0x58);
            else if (pdu == 0x10 && of == 3) player(s, c, label, 12, pdu, 3, 2, 1, 2);
            else if (pdu == 0x30) player(s, c, label, 12, pdu, -1, -1, -1, -1, -1, -1, -1, -1, status);
            else if (pdu == 0x31 && of == 1) {
                c.watching = label;
                player(s, c, label, 15, pdu, 1, c.said = status);
            } else if (pdu == 0x31 && of == 2) player(s, c, label, 15, pdu, 2, new byte[8]);
            else if (pdu == 0x20) player(s, c, label, 12, pdu, 1, 0, 0, 0, 1, 0, 0x6a, 0, 0); // An empty title
            else if (pdu == 0x11) player(s, c, label, 12, pdu, 0); // No settings
            else if (pdu == 0x17 || pdu == 0x18) player(s, c, label, 9, pdu);
            else player(s, c, label, 10, pdu, pdu == 0x31 ? 1 : 0);
        }
    }

    private void player(Sink s, Channel c, int label, int kind, int pdu, Object... params) {
        byte[] p = join(params);
        remote(s, c, label, kind, 0x48, 0, 0, 0x19, 0x58, pdu, 0, p.length >> 8, p.length, p);
    }

    private void remote(Sink s, Channel c, int label, int kind, Object... rest) {
        packet(s, c.there, join(label | 2, 0x11, 0x0e, kind, join(rest)));
    }

    /** One speaker. As a {@link Player.Out} it plays whatever it is given while it is connected. */
    final class Sink implements Player.Out {
        final byte[] address;
        volatile String name;
        volatile State state = State.OFF;
        /** What went wrong last, for the user, or null. */
        volatile String problem;
        volatile byte[] key;

        // Guarded by Bt.this.
        volatile int handle = -1;
        private volatile int status;
        private volatile boolean forgotten;
        private boolean named, secret, starting;
        int spare;
        /** Whether only Android's own music service can play to it. */
        volatile boolean picky;
        /** Whether that is only a guess, after a short try. */
        volatile boolean hasty;
        /** Whether it did not answer at all the last time. */
        volatile boolean absent;
        /** Whether it is known to work. */
        boolean trusted;
        /** Whether it played since it connected. */
        boolean played;
        private int asks, step, tries, flying, label, waiting = -1, end, least;
        /** The question that keeps the link awake, or -1, how many in a row had no answer, and how long the last one took. */
        private volatile int checking = -1;
        private int missed;
        private double checked, lag;
        private byte[] reply;
        private final Map<Integer, Channel> channels = new HashMap<>();
        Channel signal;
        private Channel media;
        volatile Channel control;
        final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        private ByteArrayOutputStream partial;

        // Playing. Only the player's thread touches the encoder.
        volatile boolean streaming;
        private volatile double delay = DELAY, origin = Double.NaN;
        private volatile long written;
        private volatile float gain = 1;
        private float level;
        /** The loudest sample since the last look. */
        private volatile int peak;
        private volatile double askedAt;
        int sequence;
        private int most, pool, filled, frames, length, time, even;
        private final Sbc sbc = new Sbc();
        private final float[] block = new float[Sbc.FRAME * 2];
        private final byte[] out = new byte[1100];
        /** Packets the radio had no time for. */
        volatile int dropped;
        private double eased;
        /** The longest that the radio held up the music, and took for an answer, since the last look. */
        volatile double held;
        private volatile double answered;
        /** How often either took long, and how many answers there were. */
        volatile int stuck;
        /** How long answers take in the middle, and how many of them came while the music had to wait for them. */
        int usual, doubts;
        /** How many frames a packet should have at least while {@link #deaf}. */
        volatile int few = 8;

        Sink(byte[] address, String name) {
            this.address = address;
            this.name = name;
        }

        void clear() {
            handle = -1;
            asks = flying = missed = 0;
            askedAt = 0;
            waiting = checking = -1;
            streaming = starting = secret = played = false;
            delay = DELAY;
            for (Channel c : channels.values()) c.refused = true;
            channels.clear();
            signal = media = control = null;
            queue.clear();
            partial = null;
        }

        /** Guarded by Bt.this. */
        private void plays(boolean on) {
            if (streaming != on) note(this, on ? "plays" : "stops");
            streaming = on;
            played |= on;
            Channel c = control;
            int status = on ? 1 : 2;
            if (c == null || c.watching < 0 || c.said == status) return;
            player(this, c, c.watching, 13, 0x31, 1, c.said = status);
            c.watching = -1; // It has to ask again
        }

        /** A number that no channel has. */
        private int free() {
            int cid = 0x40;
            while (channels.containsKey(cid)) cid++;
            return cid;
        }

        /** Asks it to play. */
        private void ask(double now) {
            askedAt = now;
            checking = -1;
            starting = true;
            tell(this, 7, end);
        }

        private boolean opening() {
            for (Channel c : channels.values()) if (c.psm == AVDTP && !c.refused) return true;
            return false;
        }

        /** One at a time, because the last player may not be done yet when the next one starts. */
        @Override public synchronized void write(short[] pcm, int n) {
            if (!streaming) {
                origin = Double.NaN;
                synchronized (Bt.this) {
                    if (state == State.READY && signal != null && Ws.now() - askedAt > 1500) {
                        if (asks++ == 4) {
                            state = State.OFF;
                            problem = refusal();
                            drop(this);
                            changed.run();
                        } else {
                            ask(Ws.now());
                        }
                    }
                }
                rest(n / 48.);
                return;
            }
            double now = Ws.now();
            if (sleepy()) stir(now);
            // The first sound, or the first after a hold-up too long for the speaker to bridge.
            if (Double.isNaN(origin) || origin + written / 48. < now - 150) {
                written = filled = frames = 0;
                length = 13;
                origin = now;
            }
            int top = peak;
            for (int i = 0; i < n; i++) {
                top = Math.max(top, Math.max(Math.abs(pcm[i * 2]), Math.abs(pcm[i * 2 + 1])));
                level += Math.max(-.002f, Math.min(.002f, gain - level));
                block[filled * 2] = pcm[i * 2] * level;
                block[filled * 2 + 1] = pcm[i * 2 + 1] * level;
                if (++filled == Sbc.FRAME) {
                    filled = 0;
                    encode();
                }
            }
            peak = top;
            written += n;
            // Stay one packet ahead of real time, so each leaves just before its first sample is due.
            rest(origin + written / 48. - Ws.now() - 20);
        }

        /**
         * Keeps the link awake. Android puts it to sleep five seconds after an app last heard something on it, music
         * or not, and speakers may ask for that too. Then it wakes up only every half second, and so does the music.
         * Whatever an app sends on a channel that was answered last wakes it up again.
         */
        private void stir(double now) {
            // Android notes at most once a second that a channel is quiet, and only then does the next question count.
            // Ask sooner if the last answer was as late as that of a sleeping link.
            double since = now - checked;
            if (since < (deaf ? 500 : checking >= 0 ? 1500 : missed > 2 ? 5000 : lag > 120 ? 250 : 500)) return;
            synchronized (Bt.this) {
                if (signal == null || waiting >= 0) return;
                if (checking >= 0 && !deaf) missed++;
                checked = now;
                // What was agreed on? Harmless, and allowed at any time. So is asking what there is, if it ignores that.
                checking = missed > 2 ? tell(this, 1) : tell(this, 4, end);
            }
        }

        /** How many frames fit into a packet at the lowest quality. */
        final int largest() {
            Channel c = media;
            return c == null ? 15 : Math.max(1, Math.min(15, (Math.min(1017, c.mtu) - 13) / Sbc.length(least)));
        }

        private void encode() {
            Channel c = media;
            if (c == null) { // Lost just now. The rest of this packet has nowhere to go.
                frames = 0;
                length = 13;
                return;
            }
            int fits = Math.min(1017, c.mtu);
            // With small packets there would be more of them than Phone can keep an eye on.
            while (frames == 0 && pool > least && length + (deaf || soon ? few : 1) * Sbc.length(pool) > fits) pool--;
            if (frames == 0) even = pool; // One quality for a whole packet
            length += sbc.encode(block, even, out, length);
            // 1017 bytes fill the largest radio packet.
            if (++frames < 15 && length + Sbc.length(even) <= fits) return;
            byte[] head = join(0x80, 0x60, sequence >> 8, sequence, time >> 24, time >> 16, time >> 8, time, 0, 0, 0, 1, frames);
            sequence++;
            time += frames * Sbc.FRAME;
            System.arraycopy(head, 0, out, 0, 13);
            synchronized (Bt.this) {
                if (c != media) {
                    // Lost since.
                } else if (queue.size() > 12) {
                    // The radio cannot keep up: skip this one, and send a little less from now on.
                    dropped++;
                    ease(24);
                } else {
                    packet(this, c.there, Arrays.copyOf(out, length));
                    int playing = 0;
                    for (Sink s : sinks) if (s.streaming) playing++;
                    int top = playing > 2 ? Math.max(least, Math.min(most, 35)) : most;
                    pool = Math.min(top, sequence % 500 == 0 && !(deaf && Ws.now() - eased < 30000) ? pool + 4 : pool);
                }
            }
            frames = 0;
            length = 13;
        }

        /** Notes how long an answer took. */
        final void told(double ms) {
            answered = Math.max(answered, ms);
        }

        /** Sends a little less from now on. */
        final void ease(int to) {
            if (Ws.now() - eased < 250) return;
            eased = Ws.now();
            pool = Math.max(Math.min(pool, Math.max(to, least)), pool - 6);
        }

        private void rest(double ms) {
            if (ms <= 0) return;
            try {
                Thread.sleep((long) ms, (int) (ms % 1 * 999999));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Override public double next() {
            double o = origin;
            return streaming ? o + written / 48. + delay : Double.NaN;
        }

        @Override public void gain(float g) {
            gain = g;
        }

        /** Stops the music. The speaker stays connected. */
        @Override public void close() {
            synchronized (Bt.this) {
                origin = Double.NaN;
                if (deaf) return; // It could not be started again
                if ((streaming || starting) && signal != null) tell(this, 9, end);
                starting = false;
                plays(false);
                askedAt = 0;
            }
        }
    }

    // ---- Bytes ----

    private static int word(byte[] b, int at) {
        return b[at] & 255 | (b[at + 1] & 255) << 8;
    }

    /** Joins numbers, as one byte each, and byte arrays. */
    static byte[] join(Object... parts) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (Object p : parts) {
            if (p instanceof byte[]) b.write((byte[]) p, 0, ((byte[]) p).length);
            else b.write(((Number) p).intValue());
        }
        return b.toByteArray();
    }

    private static String clean(byte[] b, int from, int to) {
        int end = from;
        while (end < to && b[end] != 0) end++;
        return new String(b, from, end - from, java.nio.charset.StandardCharsets.UTF_8).replaceAll("\\p{Cntrl}", " ").trim();
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte v : b) s.append(Character.forDigit(v >> 4 & 15, 16)).append(Character.forDigit(v & 15, 16));
        return s.toString();
    }

    static byte[] bytes(String hex) {
        byte[] b = new byte[hex.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return b;
    }
}
