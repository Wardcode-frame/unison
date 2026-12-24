package unison;

import android.bluetooth.*;
import android.content.*;
import android.net.LocalSocket;
import android.util.Property;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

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
    private final BluetoothAdapter radio;
    private final Map<Sink, Link> links = new HashMap<>();
    private final Context context;
    /** The speakers that only know the plain mode, so that no channel can be added to a link that is up. */
    private final Set<Sink> plain = Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
    /** The speakers with a radio link, and all that had one. */
    private final Set<String> up = new HashSet<>(), seen = new HashSet<>();
    private final BroadcastReceiver acl = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            // Bluetooth Low Energy, which speakers use for their own app, does not count.
            if (d == null || i.getIntExtra("android.bluetooth.device.extra.TRANSPORT", 1) == 2) return;
            synchronized (Phone.this) {
                if (i.getAction().endsWith("ACL_CONNECTED")) {
                    up.add(d.getAddress());
                    seen.add(d.getAddress());
                } else {
                    up.remove(d.getAddress());
                }
                Phone.this.notifyAll();
            }
        }
    };

    Phone(Context context, BluetoothAdapter radio, String speakers, Runnable changed) {
        super(null, speakers, changed);
        this.context = context;
        this.radio = radio;
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        // The same, as some versions of Android call it while Bluetooth is off.
        f.addAction("android.bluetooth.adapter.action.BLE_ACL_CONNECTED");
        f.addAction("android.bluetooth.adapter.action.BLE_ACL_DISCONNECTED");
        context.registerReceiver(acl, f);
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
        Method m = hidden(BluetoothAdapter.class, on ? "enableBLE" : "disableBLE");
        return m == null || hidden(BluetoothDevice.class, "createL2capSocket") == null ? null : (Boolean) call(m, radio);
    }

    /** Finds a method that Android has but does not list for apps, or null. */
    private static Method hidden(Class<?> c, String name) {
        try {
            for (Method m : Property.of(Class.class, Method[].class, "DeclaredMethods").get(c)) {
                // One takes the channel's number, the others nothing.
                if (m.getName().equals(name) && m.getParameterCount() == (name.equals("createL2capSocket") ? 1 : 0)) return m;
            }
        } catch (RuntimeException e) {
            // Not on this phone.
        }
        return null;
    }

    private static Object call(Method m, Object on, Object... args) {
        try {
            return m.invoke(on, args);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    @Override void prepare() throws IOException {
        Method state = hidden(BluetoothAdapter.class, "getLeState");
        for (int i = 0; !gone && !Objects.equals(state == null ? null : call(state, radio), AWAKE); i++) {
            if (i == 60) throw new IOException("Android did not free its Bluetooth. Turn Bluetooth on and try again.");
            pause(() -> false, 250);
        }
    }

    @Override void link(Sink s) throws IOException {
        int playing = 0;
        for (Sink o : sinks) if (o.state == State.READY) playing++;
        if (playing >= MAX) throw new IOException("Up to " + MAX + " speakers can play at once. Switch one off first.");
        Link l = new Link(s);
        synchronized (this) {
            s.clear();
            links.put(s, l);
            if (!l.linked()) seen.remove(l.device.getAddress());
        }
        try {
            double start = Ws.now();
            if (plain.contains(s) || !l.open(1, AVDTP)) {
                boolean there;
                synchronized (this) {
                    there = plain.contains(s) || seen.contains(l.device.getAddress());
                }
                // A speaker that does not answer at all takes five seconds.
                if (!there && Ws.now() - start > 4500) throw new IOException("Not found. Turn the speaker on, and disconnect it from other phones.");
                // Android asks for a transfer mode that this speaker does not know, and gives up. That also makes it
                // use the plain mode for whatever else is waiting for the same link, so once the link is down, let
                // the channels for signals and music wait behind a third.
                l.settle();
                // The remote control needs the same. Leave it out the second time, in case it is what bothers the speaker.
                Thread t = s.spare > 0 ? Server.thread("remote", () -> l.open(2, AVCTP)) : null;
                l.open(3, AVDTP);
                if (t != null) Server.join(t, 15000);
                if (!l.open.isEmpty()) plain.add(s);
            }
            l.start();
        } catch (IOException e) {
            l.close();
            throw e;
        }
    }

    @Override void note(Sink s, String what) {
        super.note(s, what);
        android.util.Log.i("Unison", s.name + ": " + what);
    }

    @Override int spare() {
        return 1;
    }

    @Override Channel channel(Sink s, int psm) throws IOException {
        Link l;
        synchronized (this) {
            l = links.get(s);
        }
        if (l == null) return null;
        if (psm == AVCTP) {
            if (l.remote.isEmpty() && (plain.contains(s) || !l.open(1, AVCTP))) return null;
            Channel c = new Channel(psm, 0);
            c.there = 2;
            synchronized (this) {
                s.control = c;
            }
            l.listen(l.remote.get(0));
            return c;
        }
        if (s.signal != null && l.open.size() < 2) {
            if (plain.contains(s) || !l.open(1, AVDTP)) throw new IOException(refusal());
            l.listen(l.open.get(1));
        }
        // The number says which socket.
        Channel c = new Channel(0, 0);
        c.there = s.signal == null ? 0 : 1;
        c.mtu = l.open.get(c.there).getMaxTransmitPacketSize();
        c.accepted = c.agreed = true;
        return c;
    }

    @Override synchronized void packet(Sink s, int cid, byte[] p) {
        if (s.handle < 0) return;
        if (cid != 1) note(s, "> " + hex(p));
        s.queue.add(join(cid, p));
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
        awake(radio, false);
        context.unregisterReceiver(acl);
    }

    /** The connection to one speaker. */
    private final class Link {
        final Sink s;
        final BluetoothDevice device;
        /** First the one for signals, then the one for music. */
        final List<BluetoothSocket> open = new CopyOnWriteArrayList<>();
        /** The remote control's. */
        final List<BluetoothSocket> remote = new CopyOnWriteArrayList<>();
        /** Those that are not open yet too. Guarded by the outer class, like {@link #closed}. */
        private final List<BluetoothSocket> sockets = new ArrayList<>();
        volatile boolean closed;
        /** Where the speaker answered. */
        private BluetoothSocket heard;

        Link(Sink s) {
            this.s = s;
            device = radio.getRemoteDevice(s.address);
        }

        /** Opens so many channels at the same moment. False if none succeeded. */
        boolean open(int n, int psm) {
            List<BluetoothSocket> to = psm == AVCTP ? remote : open;
            int before = to.size();
            List<Thread> all = new ArrayList<>();
            List<BluetoothSocket> waiting = new CopyOnWriteArrayList<>();
            // Finding a speaker takes up to five seconds, and a channel to one that is linked much less.
            double end = Ws.now() + (linked() ? 6000 : 15000);
            for (int i = 0; i < n; i++) {
                all.add(Server.thread("connect", () -> {
                    BluetoothSocket b = (BluetoothSocket) call(hidden(BluetoothDevice.class, "createL2capSocket"), device, psm);
                    synchronized (Phone.this) {
                        if (b == null || closed) return;
                        sockets.add(b);
                        waiting.add(b);
                    }
                    double start = Ws.now();
                    String how = "open";
                    try {
                        b.connect();
                        narrow(b);
                        if (waiting.remove(b)) to.add(b);
                        else throw new IOException("too late");
                    } catch (IOException | RuntimeException e) {
                        waiting.remove(b);
                        shut(b);
                        how = String.valueOf(e.getMessage());
                    }
                    note(s, "channel " + psm + " after " + Math.round(Ws.now() - start) + " ms: " + how);
                }));
            }
            for (Thread t : all) Server.join(t, (long) Math.max(1, end - Ws.now()));
            // Android does not always tell that it refused one, so it would wait forever.
            for (BluetoothSocket b : waiting) {
                if (!waiting.remove(b)) continue;
                note(s, "channel " + psm + " never answered");
                shut(b);
            }
            return !closed && to.size() > before;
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
                known = plain.contains(s) || seen.contains(device.getAddress());
            }
            boolean down = known ? !linked() || pause(() -> closed || !linked(), 20000) : pause(() -> closed, 9000);
            pause(() -> closed, 500); // The speaker needs a moment too
            note(s, "link down: " + (known ? down : "unknown"));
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
            while (open.size() > 2) shut(open.remove(2));
            if (open.size() == 2) {
                // The speaker takes the first to arrive for signals. Ask what it can do to learn which that was.
                for (BluetoothSocket b : open) listen(b);
                for (int i = 0; i < 2 && heard == null; i++) {
                    open.get(i).getOutputStream().write(new byte[] {0, 1});
                    pause(() -> heard != null, 1500);
                }
                if (heard == open.get(1)) Collections.swap(open, 0, 1);
            } else if (open.size() == 1) {
                listen(open.get(0));
            }
            synchronized (Phone.this) {
                if (closed || open.isEmpty() || open.size() == 2 && heard == null) {
                    throw new IOException("Could not connect. Turn the speaker off and on, and try again.");
                }
                s.handle = 0;
            }
            Server.thread("speaker", this::send).setPriority(Thread.MAX_PRIORITY);
        }

        /** Hears what the speaker says on one channel, until it is closed. */
        void listen(BluetoothSocket b) {
            Server.thread("listen", () -> {
                byte[] in = new byte[1024];
                try {
                    for (int n; (n = b.getInputStream().read(in)) >= 0; ) {
                        note(s, "< " + hex(Arrays.copyOf(in, n)));
                        synchronized (Phone.this) {
                            if (remote.contains(b)) {
                                if (!closed) avrcp(s, Arrays.copyOf(in, n));
                                continue;
                            }
                            if (heard == null) heard = b;
                            if (b == open.get(0) && s.signal != null && !closed) avdtp(s, s.signal, Arrays.copyOf(in, n));
                            Phone.this.notifyAll();
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    // Closed, or nonsense.
                }
                if (remote.contains(b)) {
                    s.control = null; // The music plays on
                    shut(b);
                } else {
                    close();
                }
            });
        }

        private void send() {
            try {
                while (true) {
                    byte[] p = null;
                    synchronized (Phone.this) {
                        while (!closed && (p = s.queue.poll()) == null) Phone.this.wait();
                    }
                    if (p == null) break;
                    try {
                        (p[0] == 2 ? remote.get(0) : open.get(p[0])).getOutputStream().write(p, 1, p.length - 1);
                    } catch (IOException e) {
                        note(s, "channel " + p[0] + " broke: " + e.getMessage());
                        if (p[0] != 2) throw e;
                    }
                }
            } catch (IOException | InterruptedException | RuntimeException e) {
                // Lost.
            }
            close();
        }

        void close() {
            synchronized (Phone.this) {
                if (closed) return;
                closed = true;
                for (BluetoothSocket b : sockets) shut(b);
                links.remove(s, this);
                if (s.handle >= 0) lost(s, 0);
                Phone.this.notifyAll();
            }
        }

        private void shut(BluetoothSocket b) {
            try {
                b.close();
            } catch (IOException e) {
                // Closed already.
            }
        }
    }
}
