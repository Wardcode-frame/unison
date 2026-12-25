package unison;

import android.app.PendingIntent;
import android.content.*;
import android.hardware.usb.*;
import android.os.Build;
import java.io.*;
import java.net.URL;
import java.net.URLConnection;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/** A Bluetooth adapter in the USB port. Android lets an app drive it once the user has agreed. */
final class Usb implements Bt.Port {
    /** Realtek's file for RTL8761B adapters, from a fixed release of the Linux firmware collection. */
    private static final String FIRMWARE = "https://gitlab.com/kernel-firmware/linux-firmware/-/raw/20260916/rtl_bt/rtl8761bu_fw.bin";
    private static final String SHA256 = "1d7a9597349ad89344fa16c1913d3e39e9a12e966e417ca16871bc79bbe59edb";

    private final File file;
    private final UsbDeviceConnection usb;
    private final UsbInterface face;
    private UsbEndpoint events, in, out;
    private volatile boolean closed;
    private final Queue<UsbRequest> spare = new ConcurrentLinkedQueue<>(), all = new ConcurrentLinkedQueue<>();

    /** The plugged-in adapter, or null. */
    static UsbDevice find(Context c) {
        UsbManager m = c.getSystemService(UsbManager.class);
        if (m == null) return null;
        for (UsbDevice d : m.getDeviceList().values()) if (face(d) != null) return d;
        return null;
    }

    private static UsbInterface face(UsbDevice d) {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface f = d.getInterface(i);
            // The second interface of an adapter is for calls and has no bulk endpoints.
            if (f.getInterfaceClass() == 224 && f.getInterfaceSubclass() == 1 && f.getInterfaceProtocol() == 1
                    && f.getEndpointCount() >= 3) return f;
        }
        return null;
    }

    static boolean allowed(Context c, UsbDevice d) {
        return c.getSystemService(UsbManager.class).hasPermission(d);
    }

    static void ask(Context c, UsbDevice d) {
        c.getSystemService(UsbManager.class).requestPermission(d, PendingIntent.getBroadcast(c, 0,
                new Intent("unison.usb").setPackage(c.getPackageName()), Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
    }

    Usb(Context c, UsbDevice d) throws IOException {
        file = new File(c.getFilesDir(), "rtl8761bu");
        face = face(d);
        for (int i = 0; i < face.getEndpointCount(); i++) {
            UsbEndpoint e = face.getEndpoint(i);
            if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_INT) events = e;
            else if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK && e.getDirection() == UsbConstants.USB_DIR_IN) in = e;
            else if (e.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) out = e;
        }
        usb = events == null || in == null || out == null ? null : c.getSystemService(UsbManager.class).openDevice(d);
        if (usb == null || !usb.claimInterface(face, true)) {
            if (usb != null) usb.close();
            throw new IOException("Android did not hand over the adapter. Unplug it and plug it in again.");
        }
    }

    /** Passes on everything the adapter says, until it is unplugged. */
    void read(Bt bt) {
        Thread t = new Thread(() -> {
            Pipe event = new Pipe(2), data = new Pipe(4);
            try {
                boolean ok = true;
                // Several reads wait at once, so nothing is held up while one is being handled.
                for (int i = 0; i < 16; i++) {
                    UsbRequest r = new UsbRequest();
                    UsbEndpoint from = i % 2 == 0 ? events : in;
                    r.initialize(usb, from);
                    // One USB packet each, because adapters do not reliably mark the end of a full-sized one.
                    r.setClientData(new Read(i % 2 == 0 ? event : data, ByteBuffer.allocate(from.getMaxPacketSize())));
                    all.add(r);
                    ok &= r.queue(((Read) r.getClientData()).buffer);
                }
                int empty = 0;
                while (ok && !closed && empty < 1000) {
                    UsbRequest r = usb.requestWait();
                    if (r == null) break;
                    Read got = (Read) r.getClientData();
                    if (got == null) {
                        // A packet to the adapter is on its way. Its request can carry the next one.
                        spare.offer(r);
                        continue;
                    }
                    empty = got.buffer.position() == 0 ? empty + 1 : 0;
                    got.pipe.add(got.buffer);
                    ok = r.queue(got.buffer);
                    for (byte[] packet; (packet = got.pipe.take()) != null; ) {
                        if (got.pipe == event) bt.event(packet);
                        else bt.data(packet);
                    }
                }
            } catch (RuntimeException gone) {
                // Unplugged in the middle of a transfer.
            }
            bt.gone(closed ? null : "The adapter was unplugged.");
            // Android keeps every request that was never collected.
            for (UsbRequest r : all) r.cancel();
            try {
                while (usb.requestWait(200) != null);
            } catch (TimeoutException | RuntimeException done) {
                // That was the last one.
            }
            for (UsbRequest r : all) r.close();
            usb.close();
        }, "usb");
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    private static final class Read {
        final Pipe pipe;
        final ByteBuffer buffer;

        Read(Pipe pipe, ByteBuffer buffer) {
            this.pipe = pipe;
            this.buffer = buffer;
        }
    }

    /** Puts packets back together that arrive in pieces. */
    private static final class Pipe {
        private final int head;
        private byte[] held = {};

        /** @param head size of a packet's header, whose last byte (events) or two (data) give the length */
        Pipe(int head) {
            this.head = head;
        }

        /** Takes the bytes out of a buffer and clears it for the next read. */
        void add(ByteBuffer b) {
            int old = held.length, n = b.position();
            held = Arrays.copyOf(held, old + n);
            System.arraycopy(b.array(), 0, held, old, n);
            b.clear();
        }

        /** The next whole packet, or null if more has to arrive first. */
        byte[] take() {
            if (held.length < head) return null;
            int size = head + (head == 2 ? held[1] & 255 : held[2] & 255 | (held[3] & 255) << 8);
            if (held.length < size) return null;
            byte[] packet = Arrays.copyOf(held, size);
            held = Arrays.copyOfRange(held, size, held.length);
            return packet;
        }
    }

    @Override public void command(byte[] p) throws IOException {
        if (usb.controlTransfer(0x20, 0, 0, 0, p, p.length, 1000) < 0) throw new IOException("unplugged");
    }

    /** Hands over a packet without waiting, so that a slow moment cannot hold up the other speakers. */
    @Override public void data(byte[] p) throws IOException {
        UsbRequest r = spare.poll();
        if (r == null) {
            r = new UsbRequest();
            r.initialize(usb, out);
            all.add(r);
        }
        if (!r.queue(ByteBuffer.wrap(p))) throw new IOException("unplugged");
    }

    @Override public byte[] firmware() throws IOException {
        if (file.exists()) {
            byte[] kept = Files.readAllBytes(file.toPath());
            if (genuine(kept)) return kept;
        }
        byte[] b;
        try {
            URLConnection c = new URL(FIRMWARE).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(15000);
            try (InputStream i = c.getInputStream()) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] part = new byte[8192];
                for (int n; (n = i.read(part)) > 0 && o.size() < 1 << 20; ) o.write(part, 0, n);
                b = o.toByteArray();
            }
        } catch (IOException e) {
            b = new byte[0];
        }
        if (!genuine(b)) throw new IOException("This adapter needs a small file the first time. Connect to the internet, then plug it in again.");
        Files.write(file.toPath(), b);
        return b;
    }

    private static boolean genuine(byte[] b) {
        try {
            StringBuilder s = new StringBuilder();
            for (byte v : MessageDigest.getInstance("SHA-256").digest(b)) s.append(String.format("%02x", v));
            return s.toString().equals(SHA256);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public void close() {
        closed = true;
        // Ends the wait in the reader, which then cleans up.
        usb.releaseInterface(face);
    }
}
