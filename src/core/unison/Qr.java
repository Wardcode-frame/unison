package unison;

/** QR codes for text of up to 42 bytes: version 3, medium error correction, one block. */
final class Qr {
    static final int SIZE = 29;
    private static final int DATA = 44, ECC = 26;

    private final boolean[][] dark = new boolean[SIZE][SIZE], fixed = new boolean[SIZE][SIZE];

    /** Rows of modules, true for dark. */
    static boolean[][] encode(String text) {
        byte[] b = Server.bytes(text);
        if (b.length > DATA - 2) throw new IllegalArgumentException("too long");
        int[] code = new int[DATA + ECC];
        // Byte mode (0100), 8-bit length, data, then a zero terminator.
        code[0] = 0x40 | b.length >> 4;
        code[1] = (b.length & 15) << 4;
        for (int i = 0; i < b.length; i++) {
            code[i + 1] |= (b[i] & 255) >> 4;
            code[i + 2] = (b[i] & 15) << 4;
        }
        for (int i = b.length + 2, pad = 0xEC; i < DATA; i++, pad ^= 0xEC ^ 0x11) code[i] = pad;
        ecc(code);
        Qr q = new Qr();
        q.patterns();
        q.fill(code);
        return q.dark;
    }

    private static void ecc(int[] code) {
        int[] gen = new int[ECC];
        gen[ECC - 1] = 1;
        for (int i = 0, root = 1; i < ECC; i++, root = mul(root, 2)) {
            for (int j = 0; j < ECC; j++) gen[j] = mul(gen[j], root) ^ (j + 1 < ECC ? gen[j + 1] : 0);
        }
        for (int i = 0; i < DATA; i++) {
            int f = code[i] ^ code[DATA];
            System.arraycopy(code, DATA + 1, code, DATA, ECC - 1);
            code[DATA + ECC - 1] = 0;
            for (int j = 0; j < ECC; j++) code[DATA + j] ^= mul(gen[j], f);
        }
    }

    private static int mul(int a, int b) {
        int r = 0;
        for (int i = 7; i >= 0; i--) {
            r = r << 1 ^ (r >> 7) * 0x11D;
            r ^= (b >> i & 1) * a;
        }
        return r;
    }

    private void set(int x, int y, boolean on) {
        dark[y][x] = on;
        fixed[y][x] = true;
    }

    private void patterns() {
        for (int i = 0; i < SIZE; i++) {
            set(6, i, i % 2 == 0);
            set(i, 6, i % 2 == 0);
        }
        finder(3, 3);
        finder(SIZE - 4, 3);
        finder(3, SIZE - 4);
        for (int y = -2; y <= 2; y++)
            for (int x = -2; x <= 2; x++) set(22 + x, 22 + y, Math.max(Math.abs(x), Math.abs(y)) != 1);
        // Format bits for medium correction (00) and mask 0 (000): the BCH code of zero, then its XOR mask.
        int bits = 0x5412;
        for (int i = 0; i < 15; i++) {
            boolean on = (bits >> i & 1) != 0;
            if (i < 6) set(8, i, on);
            else if (i < 8) set(8, i + 1, on);
            else if (i == 8) set(7, 8, on);
            else set(14 - i, 8, on);
            if (i < 8) set(SIZE - 1 - i, 8, on);
            else set(8, SIZE - 15 + i, on);
        }
        set(8, SIZE - 8, true);
    }

    private void finder(int cx, int cy) {
        for (int y = -4; y <= 4; y++)
            for (int x = -4; x <= 4; x++) {
                int d = Math.max(Math.abs(x), Math.abs(y)), px = cx + x, py = cy + y;
                if (px >= 0 && px < SIZE && py >= 0 && py < SIZE) set(px, py, d != 2 && d != 4);
            }
    }

    private void fill(int[] code) {
        int i = 0;
        for (int right = SIZE - 1; right > 0; right -= 2) {
            if (right == 6) right = 5;
            boolean up = (right + 1 & 2) == 0;
            for (int v = 0; v < SIZE; v++)
                for (int j = 0; j < 2; j++) {
                    int x = right - j, y = up ? SIZE - 1 - v : v;
                    if (fixed[y][x]) continue;
                    boolean on = i < code.length * 8 && (code[i / 8] >> 7 - i % 8 & 1) != 0;
                    i++;
                    dark[y][x] = on ^ (x + y) % 2 == 0;
                }
        }
    }
}
