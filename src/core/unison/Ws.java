package unison;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/** The small part of RFC 6455 that Unison needs. */
final class Ws {
    static final int TEXT = 1, BINARY = 2, CLOSE = 8, PING = 9, PONG = 10;

    int op;
    byte[] data;

    static String accept(String key) {
        try {
            byte[] sha = MessageDigest.getInstance("SHA-1").digest(
                    (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(sha);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** One complete unfragmented frame. Clients must mask; an all-zero mask is valid and free. */
    static byte[] frame(int op, byte[] data, boolean mask) {
        int n = data.length, head = n < 126 ? 2 : 4;
        if (n > 65535) throw new IllegalArgumentException("frame too long");
        byte[] out = new byte[head + (mask ? 4 : 0) + n];
        out[0] = (byte) (0x80 | op);
        out[1] = (byte) ((mask ? 0x80 : 0) | (n < 126 ? n : 126));
        if (head == 4) {
            out[2] = (byte) (n >> 8);
            out[3] = (byte) n;
        }
        System.arraycopy(data, 0, out, out.length - n, n);
        return out;
    }

    static byte[] text(String s, boolean mask) {
        return frame(TEXT, s.getBytes(StandardCharsets.UTF_8), mask);
    }

    static Ws read(DataInputStream in, int max) throws IOException {
        Ws f = new Ws();
        int a = in.readUnsignedByte(), b = in.readUnsignedByte(), n = b & 127;
        if (n == 126) n = in.readUnsignedShort();
        else if (n == 127) throw new IOException("frame too long");
        if ((a & 0x80) == 0 || n > max) throw new IOException("bad frame");
        byte[] mask = new byte[4];
        if ((b & 0x80) != 0) in.readFully(mask);
        f.op = a & 15;
        f.data = new byte[n];
        in.readFully(f.data);
        for (int i = 0; i < n; i++) f.data[i] ^= mask[i & 3];
        return f;
    }

    String text() {
        return new String(data, StandardCharsets.UTF_8);
    }

    /** Reads an HTTP head up to the blank line, one byte at a time so no frame bytes are swallowed. */
    static String head(InputStream in) throws IOException {
        StringBuilder s = new StringBuilder();
        while (s.length() < 8192) {
            int c = in.read();
            if (c < 0) throw new EOFException();
            s.append((char) c);
            if (c == '\n' && s.length() > 3 && s.charAt(s.length() - 3) == '\n') return s.toString();
        }
        throw new IOException("head too long");
    }

    static String header(String head, String name) {
        for (String line : head.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) return line.substring(i + 1).trim();
        }
        return "";
    }

    static double now() {
        return System.nanoTime() / 1e6;
    }
}
