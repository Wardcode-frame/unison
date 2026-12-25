package unison;

import android.bluetooth.*;
import android.content.*;
import android.net.LocalSocket;
import android.util.Property;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * This phone's own Bluetooth, playing to several speakers at once.
 *
 * <p>Android keeps apps off the music channel while its own music service runs, and that one plays to a
 * single speaker. With Bluetooth switched off but kept awake for scanning, the service is gone while the
 * radio still works, and the channel is free. Pairing stays in Android's hands.
 */
final class Phone extends Bt {
    /** Android's number for "off, but awake". */
    private static final int AWAKE = 15;
    /** What to say about a speaker that only Android's own music service can play to. */
    static final String PICKY = "This speaker needs Android's own Bluetooth. It joins once the others are connected.";
    static final String ABSENT = "Not found. Turn the speaker on, and disconnect it from other phones.";
    /** See {@link #hold}. Also guards the next two: whether that was needed, and who uses the radio. */
    private static final List<BluetoothServerSocket> held = new ArrayList<>();
    private static boolean worn;
    private static Phone current;
    private static BroadcastReceiver off;
    /** For a speaker without a limit, while others have one. */
    private static final int FREE = Integer.MAX_VALUE - 1;
    /** No speaker refuses a channel within so many milliseconds, so that was Android itself. */
    private static final int FAST = 2;
    /** What to do once the radio is free again. */
    volatile Runnable left;
    private final BluetoothAdapter radio;
    private final Map<Sink, Link> links = new HashMap<>();
    private final Context context;
    /** The speakers that played with both channels opened at once, because they only know the plain mode. */
    private final Set<Sink> plain = new HashSet<>();
    /** The speakers with a radio link, and those that seem to have had one since the last try began. */
    private final Set<String> up = new HashSet<>(), seen = new HashSet<>();
    /** Whether this phone tells about radio links. */
    private boolean tells;
    private final BroadcastReceiver acl = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null) return;
            // Bluetooth Low Energy (2), which speakers use for their own app, does not count. Not all phones tell.
            int kind = i.getIntExtra("android.bluetooth.device.extra.TRANSPORT", 0);
            boolean on = i.getAction().endsWith("ACL_CONNECTED");
            for (Sink s : sinks) if (hex(s.address).equalsIgnoreCase(d.getAddress().replace(":", ""))) note(s, "radio link " + (on ? "up" : "down") + ", kind " + kind);
            if (kind == 2) return;
            synchronized (Phone.this) {
                if (on) seen.add(d.getAddress());
                // Nothing else tells once Android's music service is back.
                if (!on && deaf) for (Link l : new ArrayList<>(links.values())) if (l.device.equals(d)) l.close();
                if (kind == 1) {
                    tells = true;
                    if (on) up.add(d.getAddress());
                    else up.remove(d.getAddress());
                }
                Phone.this.notifyAll();
            }
        }
    };

    Phone(Context context, BluetoothAdapter radio, String speakers, Runnable changed) {
        super(null, speakers, changed);
        this.context = context.getApplicationContext(); // It has to outlive the service for a moment
        this.radio = radio;
        patience = 2500;
        synchronized (held) {
            current = this;
        }
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        // The same, as some versions of Android call it while Bluetooth is off.
        f.addAction("android.bluetooth.adapter.action.BLE_ACL_CONNECTED");
        f.addAction("android.bluetooth.adapter.action.BLE_ACL_DISCONNECTED");
        this.context.registerReceiver(acl, f);
    }

    /** The speakers paired with this phone, in the form the constructor wants. Only while Bluetooth is on. */
    static String paired(BluetoothAdapter radio) {
        StringBuilder b = new StringBuilder();
        for (BluetoothDevice d : radio.getBondedDevices()) {
            // 110b is what every device that plays music calls that service.
            if (!Arrays.toString(d.getUuids()).contains("0000110b-")) continue;
            b.append(d.getAddress().replace(":", "").toLowerCase(Locale.ROOT)).append(" - ").append(d.getName()).append('\n');
        }
        return b.toString();
    }

    /**
     * Asks Android to keep the radio awake for this app once Bluetooth is off, or no longer. Always use the
     * same adapter object, because Android tells them apart.
     *
     * @return whether it will, or null if this phone cannot do any of this
     */
    static Boolean awake(BluetoothAdapter radio, boolean on) {
        Method m = hidden(BluetoothAdapter.class, on ? "enableBLE" : "disableBLE", 0);
        return m == null || hidden(BluetoothDevice.class, "createL2capSocket", 1) == null ? null : (Boolean) call(m, radio);
    }

    /** Finds a method that Android has but does not list for apps, by its name and how much it takes, or null. */
    static Method hidden(Class<?> c, String name, int count) {
        try {
            for (Method m : Property.of(Class.class, Method[].class, "DeclaredMethods").get(c)) {
                if (m.getName().equals(name) && m.getParameterCount() == count) return m;
            }
        } catch (RuntimeException e) {
            // Not on this phone.
        }
        return null;
    }

    /**
     * Whether a connected speaker knows only the plain mode, which Android does not offer apps. Asks for a channel that
     * no speaker has: one that knows the other mode says so at once, and for one that does not, Android stays silent.
     */
    static boolean plain(BluetoothDevice d) {
        double took = ping(d, 2500);
        // Without a link Android has to make one first, and does not stay silent then.
        if (took > 300) took = ping(d, 2500);
        Log.add(d.getName() + " refuses after " + Math.round(took));
        return took < 0;
    }

    private static BluetoothSocket socket(BluetoothDevice d, int psm) {
        return (BluetoothSocket) call(hidden(BluetoothDevice.class, "createL2capSocket", 1), d, psm);
    }

    /** How long a speaker takes to refuse a channel that no speaker has, or -1 if nothing comes back in time. */
    private static double ping(BluetoothDevice d, int limit) {
        BluetoothSocket b = socket(d, 0x1001);
        if (b == null) return 0;
        double start = Ws.now();
        double[] took = {-1};
        Thread t = Server.thread("ping", () -> {
            try {
                b.connect();
            } catch (IOException | RuntimeException e) {
                // That is the answer.
            }
            took[0] = Ws.now() - start;
        });
        Server.join(t, limit);
        double answer = t.isAlive() ? -1 : took[0];
        Server.quiet(b);
        return answer;
    }

    static Object call(Method m, Object on, Object... args) {
        try {
            return m.invoke(on, args);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.add("Android refuses: " + (e.getCause() == null ? e : e.getCause()));
            return null;
        }
    }

    /**
     * Keeps the numbers of both channels taken before Android's music service comes back. Android forgets a number
     * when the last app lets go of it, even if its own service uses the same one by then, and that could not connect to
     * any speaker until Bluetooth restarts. So this has to last until Bluetooth is off again.
     */
    void hold() {
        soon = true;
        follow();
        List<BluetoothServerSocket> made = new ArrayList<>();
        Method listen = hidden(BluetoothAdapter.class, "listenUsingInsecureL2capOn", 1);
        for (int psm : new int[] {AVDTP, AVCTP}) {
            BluetoothServerSocket b = listen == null ? null : (BluetoothServerSocket) call(listen, radio, psm);
            if (b != null) made.add(b);
        }
        Log.add("Keeps channels: " + made.size());
        watch(context, radio);
        synchronized (held) {
            if (current == this) {
                held.addAll(made);
                made.clear();
                worn = true;
            }
        }
        shut(made);
    }

    /** Keeps an eye on all speakers until neither {@link #soon} nor {@link #deaf}. */
    void follow() {
        List<Link> all;
        synchronized (this) {
            all = new ArrayList<>(links.values());
        }
        for (Link l : all) l.watch();
    }

    /** Notices when Bluetooth goes off, for as long as the app runs. Static, so that it does not keep a session alive. */
    private static void watch(Context app, BluetoothAdapter radio) {
        if (off != null) return;
        off = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                free(null, radio);
            }
        };
        app.registerReceiver(off, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
    }

    /** Ends {@link #hold}, if Bluetooth is off and only this one, or none, uses the radio. */
    private static void free(Phone by, BluetoothAdapter radio) {
        if (radio.getState() != BluetoothAdapter.STATE_OFF) return;
        List<BluetoothServerSocket> old;
        synchronized (held) {
            if (current != by) return;
            old = new ArrayList<>(held);
            held.clear();
            worn = false;
        }
        shut(old);
    }

    private static void shut(List<BluetoothServerSocket> all) {
        for (BluetoothServerSocket b : all) Server.quiet(b);
    }

    /** Whether Android's Bluetooth should restart before this app ends, see {@link #hold}. */
    static boolean worn(BluetoothAdapter radio) {
        boolean on = radio.isEnabled(); // Not while locked, because it may take a moment
        synchronized (held) {
            return worn && current == null && on;
        }
    }

    @Override void prepare() throws IOException {
        Method state = hidden(BluetoothAdapter.class, "getLeState", 0);
        for (int i = 0; !gone && !Objects.equals(state == null ? null : call(state, radio), AWAKE); i++) {
            if (i == 60) throw new IOException("Android did not free its Bluetooth. Turn Bluetooth on and try again.");
            pause(() -> false, 250);
        }
        free(this, radio); // Of the last time
    }

    @Override void link(Sink s) throws IOException {
        int playing = 0;
        for (Sink o : sinks) if (o.state == State.READY) playing++;
        if (playing >= MAX) throw new IOException("Up to " + MAX + " speakers can play at once. Switch one off first.");
        Link l = new Link(s);
        boolean known;
        synchronized (this) {
            s.clear();
            links.put(s, l);
            if (!l.linked()) seen.remove(l.device.getAddress());
            known = plain.contains(s);
        }
        try {
            double start = Ws.now();
            if (known || !l.open(1, AVDTP)) {
                boolean there;
                synchronized (this) {
                    there = known || l.silent || seen.contains(l.device.getAddress());
                }
                // A speaker that does not answer at all takes five seconds.
                s.absent = !there && Ws.now() - start > 4500;
                if (s.absent) throw new IOException(ABSENT);
                boolean first = there && !known && !s.trusted;
                for (Sink o : sinks) if (o.picky) first = false;
                if (first) {
                    // Nearly always one that only Android can play to. Trying any longer costs the others radio time.
                    if (!l.open(1, AVDTP, 3000)) {
                        s.hasty = s.trusted = true; // So the next time it gets all it takes
                        throw picky(s);
                    }
                    l.start();
                    return;
                }
                s.hasty = false;
                // Android asks for a transfer mode that this speaker does not know, and gives up. That also makes it
                // use the plain mode for whatever else is waiting for the same link, so once the link is down, let
                // the channels for signals and music wait behind a third.
                l.settle();
                // The remote control needs the same. Leave it out the second time, in case it is what bothers the speaker.
                if (s.spare > 0) Server.thread("remote", () -> l.open(2, AVCTP));
                l.open(3, AVDTP);
                l.queued = true;
            }
            l.start();
        } catch (IOException e) {
            l.close();
            throw e;
        }
    }

    /** Leaves a speaker to Android. */
    private IOException picky(Sink s) {
        s.picky = true;
        s.spare = 0;
        return new IOException(PICKY);
    }

    @Override void note(Sink s, String what) {
        super.note(s, what);
        // For a computer, after: adb shell setprop log.tag.Unison DEBUG
        if (android.util.Log.isLoggable("Unison", android.util.Log.DEBUG)) android.util.Log.d("Unison", s.name + ": " + what);
    }

    @Override int spare() {
        return 1;
    }

    @Override boolean sleepy() {
        return true;
    }

    @Override Channel channel(Sink s, int psm) throws IOException {
        Link l;
        synchronized (this) {
            l = links.get(s);
        }
        if (l == null) return null;
        if (psm == AVCTP) {
            l.open(1, AVCTP);
            return s.control;
        }
        if (s.signal != null) {
            if (l.open.size() < 2) {
                // Android refuses another one to a speaker with only the plain mode, unless it can wait for the link.
                // If the link is fine, the speaker itself refused the one that did wait, and would do so again.
                if (l.queued && !l.closed && (l.linked() || s.spare == 0)) {
                    throw picky(s);
                }
                if (l.queued || !l.open(1, AVDTP)) throw new IOException(refusal());
                l.listen(l.open.get(1));
            }
        }
        // The number says which socket.
        Channel c = new Channel(psm, 0);
        c.there = s.signal == null ? 0 : 1;
        c.mtu = l.open.get(c.there).getMaxTransmitPacketSize();
        c.accepted = c.agreed = true;
        return c;
    }

    @Override synchronized void packet(Sink s, int cid, byte[] p) {
        Link l = links.get(s);
        if (l == null || l.closed) return;
        if (cid != 1 && !(cid == 0 && s.streaming && p[1] == 4)) note(s, "> " + hex(p));
        (cid == 2 ? l.answers : cid == 0 ? l.signals : s.queue).add(join(cid, p));
        notifyAll();
    }

    @Override String refusal() {
        return "This speaker could not play through the phone's own Bluetooth. A USB Bluetooth adapter may work.";
    }

    @Override synchronized void drop(Sink s) {
        Link l = links.get(s);
        if (l != null) l.close();
    }

    @Override void shut() {
        for (Sink s : sinks) drop(s);
        synchronized (held) {
            if (current == this) current = null;
        }
        free(null, radio);
        awake(radio, false);
        context.unregisterReceiver(acl);
        if (left != null) left.run();
    }

    /** The connection to one speaker. */
    private final class Link {
        final Sink s;
        final BluetoothDevice device;
        /** First the one for signals, then the one for music. */
        final List<BluetoothSocket> open = new CopyOnWriteArrayList<>();
        /** Whether both of these were opened at once. */
        boolean together;
        /** Whether its channels had to be opened while the link was down. */
        boolean queued;
        /** Whether Android left a question for a channel unanswered. */
        volatile boolean silent;
        // Guarded by the outer class.
        /** What to say on the remote control's channel, and on the one for signals. */
        final ArrayDeque<byte[]> answers = new ArrayDeque<>(), signals = new ArrayDeque<>();
        private final List<BluetoothSocket> sockets = new ArrayList<>();
        volatile boolean closed;
        /** How many music packets went out, and up to which number they may. */
        private volatile int sent, room = Integer.MAX_VALUE;
        private boolean watched;
        /** Where the speaker answered. */
        private BluetoothSocket heard;

        Link(Sink s) {
            this.s = s;
            device = radio.getRemoteDevice(s.address);
        }

        /** Opens so many channels at the same moment. False if none succeeded. */
        boolean open(int n, int psm) {
            // Finding a speaker takes up to five seconds, and a channel to one that is linked much less.
            return open(n, psm, linked() ? 6000 : 15000);
        }

        boolean open(int n, int psm, int limit) {
            // Both guarded by the outer class. Whatever is still waiting when time is up must not open later.
            Set<BluetoothSocket> waiting = new HashSet<>();
            int[] opened = {0};
            for (int i = 0; i < n; i++) {
                BluetoothSocket b = socket(device, psm);
                if (b == null) continue;
                synchronized (Phone.this) {
                    if (closed) return false;
                    sockets.add(b);
                    waiting.add(b);
                }
            }
            List<BluetoothSocket> all;
            synchronized (Phone.this) {
                all = new ArrayList<>(waiting);
            }
            for (BluetoothSocket b : all) {
                Server.thread("connect", () -> {
                    double start = Ws.now();
                    String how = "open";
                    try {
                        b.connect();
                        narrow(b);
                    } catch (IOException | RuntimeException e) {
                        how = String.valueOf(e.getMessage());
                    }
                    note(s, "channel " + psm + " after " + Math.round(Ws.now() - start) + " ms: " + how);
                    boolean keep;
                    synchronized (Phone.this) {
                        keep = waiting.remove(b) && how.equals("open") && !closed;
                        if (keep) opened[0]++;
                        if (keep && psm == AVDTP) open.add(b);
                        else if (keep) keep = control(b);
                        Phone.this.notifyAll();
                    }
                    if (!keep) Server.quiet(b);
                });
            }
            pause(() -> closed || waiting.isEmpty() || opened[0] > 0, limit);
            pause(() -> closed || waiting.isEmpty() || opened[0] == 0, 2500); // The others follow at once, or not at all
            synchronized (Phone.this) {
                all = new ArrayList<>(waiting);
                waiting.clear();
            }
            // Android does not always tell that it refused one, so it would wait forever.
            for (BluetoothSocket b : all) {
                if (!closed) note(s, "channel " + psm + " never answered");
                silent = true;
                Server.quiet(b);
            }
            synchronized (Phone.this) {
                return !closed && opened[0] > 0;
            }
        }

        /** Takes a channel for the remote control, unless there is one. Speakers may ask at once, and wait for no answer long. */
        private boolean control(BluetoothSocket b) {
            if (s.control != null) return false;
            Channel c = new Channel(AVCTP, 0);
            c.there = 2;
            c.accepted = c.agreed = true;
            s.control = c;
            answers.clear();
            Server.thread("remote answers", () -> send(answers, b, c));
            Server.thread("remote", () -> {
                read(b, p -> {
                    if (s.control == c) avrcp(s, c, p);
                });
                synchronized (Phone.this) {
                    if (s.control == c) s.control = null; // The music plays on
                    Phone.this.notifyAll();
                }
                Server.quiet(b);
            });
            return true;
        }

        /** Whether the radio link to the speaker is up. */
        boolean linked() {
            synchronized (Phone.this) {
                return up.contains(device.getAddress());
            }
        }

        /** Waits until the link is down. Android keeps it for four seconds after its last use, by either side. */
        void settle() {
            boolean known;
            synchronized (Phone.this) {
                known = tells;
            }
            boolean down = known ? pause(() -> closed || !linked(), 20000) : pause(() -> closed, 9000);
            pause(() -> closed, 500); // The speaker needs a moment too
            note(s, "link down: " + (known ? down : "unknown"));
        }

        /**
         * Finds out whether the speaker keeps up while {@link #deaf}. Android tells its own music service then that a
         * channel is full or free again, so an app that ever fills one (200 packets) could never send on it again, and it
         * would not notice: Android goes on taking its packets.
         */
        void watch() {
            synchronized (Phone.this) {
                if (watched) return;
                watched = true;
            }
            // One with only the plain mode never answers this. A single miss may just be a bad moment.
            Count count = new Count();
            double end = Ws.now() + 8000; // Others wait for this
            for (int i = 0, n = 0; !closed && n < 24 && Ws.now() < end && i - n < (n > 0 ? 4 : 2); i++) {
                double t = ping(device, 2500);
                if (n < 2 || t < FAST) note(s, "refuses after " + Math.round(t));
                if (t < FAST) continue;
                n++;
                count.measure(t);
            }
            count.settle();
            note(s, "usually " + Math.round(count.usual));
            s.few = count.frames();
            Server.thread("ping", () -> {
                double answered = 0, last = 0;
                int late = 0, missed = 0;
                boolean begun = false, ever = count.usual > 0;
                while (true) {
                    synchronized (Phone.this) {
                        if (closed || !soon && !deaf) {
                            watched = false;
                            room = Integer.MAX_VALUE;
                            Phone.this.notifyAll();
                            return;
                        }
                    }
                    int before = sent;
                    if (answered == 0) answered = Ws.now();
                    // One that never answered, not even three times more, cannot be watched. So it plays without a limit.
                    boolean free = !ever && missed > 2;
                    if (free || !begun) {
                        begun = !free;
                        count.most = s.largest();
                        int most = count.begin(before);
                        allow(free ? FREE : most);
                    }
                    double now = Ws.now(), round = count.busy && last > 0 ? now - last : 0;
                    last = now;
                    // A single one may just get lost, so ask again soon.
                    double t = ping(device, late > 0 ? 2000 : 700);
                    if (t < FAST) {
                        missed++;
                        count.missed();
                        last = 0;
                        // A link that is gone ends by itself after 20 seconds. One that stays without a word is no use.
                        if (deaf && !free && Ws.now() - answered > 30000) {
                            note(s, "never answered");
                            close();
                        }
                    } else {
                        free = false;
                        ever = true;
                        answered = Ws.now();
                        allow(count.answer(t, round, before, room));
                    }
                    late = t < Math.max(50, count.usual * 2) && t >= FAST ? 0 : late + 1;
                    synchronized (Phone.this) {
                        s.told(t < FAST ? 2000 : t);
                        s.usual = (int) count.usual;
                        if (count.doubts > 0) s.doubts++;
                        if (late > 1) s.ease(35);
                    }
                    count.sent(sent);
                    s.few = count.frames();
                    if (free) pause(() -> closed, 3000);
                    else if (count.busy) pause(() -> closed, 3); // Android needs a moment to pass on the next packet
                    else pause(() -> closed || count.due(sent), 1000);
                }
            });
        }

        private void allow(int packets) {
            synchronized (Phone.this) {
                room = packets;
                Phone.this.notifyAll();
            }
        }

        /** Keeps little under way, so that a bad moment makes a short gap instead of a lasting delay. */
        private void narrow(BluetoothSocket b) {
            try {
                for (Field f : Property.of(Class.class, Field[].class, "DeclaredFields").get(BluetoothSocket.class)) {
                    if (!f.getName().equals("mSocket")) continue;
                    f.setAccessible(true);
                    ((LocalSocket) f.get(b)).setSendBufferSize(8192);
                }
            } catch (IOException | ReflectiveOperationException | RuntimeException e) {
                // It plays without this too.
            }
        }

        void start() throws IOException {
            while (open.size() > 2) Server.quiet(open.remove(2));
            together = open.size() == 2;
            for (BluetoothSocket b : open) listen(b);
            // The speaker takes the first to arrive for signals. Ask what it can do to learn which that was.
            for (int i = 0; together && i < 2 && heard == null; i++) {
                open.get(i).getOutputStream().write(new byte[] {0, 1});
                pause(() -> closed || heard != null, 1500);
            }
            synchronized (Phone.this) {
                if (closed || open.isEmpty() || together && heard == null) {
                    throw new IOException("Could not connect. Turn the speaker off and on, and try again.");
                }
                if (together && heard == open.get(1)) Collections.swap(open, 0, 1);
                s.handle = 0;
            }
            Server.thread("signals", () -> send(signals, null, null));
            Server.thread("speaker", () -> send(s.queue, null, null)).setPriority(Thread.MAX_PRIORITY);
        }

        /** Hears what the speaker says on one of the two channels, until it is closed. */
        void listen(BluetoothSocket b) {
            Server.thread("listen", () -> {
                read(b, p -> {
                    if (heard == null) heard = b;
                    Phone.this.notifyAll();
                    // Some ask something at once. It has to wait until it is clear which channel is which.
                    pause(() -> closed || s.signal != null, 5000);
                    if (b == open.get(0) && s.signal != null && !closed) avdtp(s, s.signal, p);
                    Phone.this.notifyAll();
                });
                close();
            });
        }

        /** Hands over what arrives, with the outer class locked, until the channel is closed. */
        private void read(BluetoothSocket b, Consumer<byte[]> to) {
            byte[] in = new byte[1024];
            try {
                for (int n; (n = b.getInputStream().read(in)) >= 0; ) {
                    byte[] p = Arrays.copyOf(in, n);
                    if (open.isEmpty() || b != open.get(0) || !routine(s, p)) note(s, "< " + hex(p));
                    synchronized (Phone.this) {
                        try {
                            if (!closed) to.accept(p);
                        } catch (RuntimeException e) {
                            note(s, "nonsense: " + e);
                        }
                    }
                }
            } catch (IOException e) {
                note(s, "channel ended: " + e.getMessage());
            }
        }

        /** Sends what is queued for one channel. Each has its own thread, so that none waits for another. */
        private void send(ArrayDeque<byte[]> queue, BluetoothSocket remote, Channel c) {
            try {
                while (true) {
                    byte[] p = null;
                    synchronized (Phone.this) {
                        while (!closed && (c == null || s.control == c) && (p = queue.poll()) == null) Phone.this.wait();
                    }
                    if (p == null) break;
                    double start = Ws.now();
                    synchronized (Phone.this) {
                        // Too early for an answer, so wait for the first one.
                        if (deaf && room == Integer.MAX_VALUE) room = sent;
                    }
                    if (queue == s.queue) pause(() -> closed || sent < room, Long.MAX_VALUE / 2);
                    synchronized (Phone.this) {
                        // Nobody hears the answer to a signal then, and the music comes first.
                        if (queue != s.queue && deaf && sent >= room) continue;
                        sent++; // All that leaves for this speaker counts
                    }
                    (remote != null ? remote : open.get(p[0])).getOutputStream().write(p, 1, p.length - 1);
                    double took = Ws.now() - start;
                    if (queue != s.queue) continue;
                    synchronized (Phone.this) {
                        s.held = Math.max(s.held, took);
                        if (took > 100) s.stuck++;
                    }
                }
            } catch (IOException | InterruptedException | RuntimeException e) {
                note(s, (remote == null ? "" : "remote ") + "channel broke: " + e.getMessage());
            }
            if (remote == null) close();
            else Server.quiet(remote); // Its reader notices
        }

        void close() {
            synchronized (Phone.this) {
                if (closed) return;
                closed = true;
                // Next time, begin with what worked.
                if (together && s.played) plain.add(s);
                else plain.remove(s);
                for (BluetoothSocket b : sockets) Server.quiet(b);
                links.remove(s, this);
                if (s.handle >= 0) lost(s, 0);
                Phone.this.notifyAll();
            }
        }
    }
}
