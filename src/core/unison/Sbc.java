package unison;

/**
 * Encodes 48 kHz stereo to SBC, the format every Bluetooth speaker understands: 8 subbands,
 * 16 blocks, joint stereo, loudness allocation. One frame holds {@link #FRAME} samples per channel.
 */
final class Sbc {
    static final int FRAME = 128;
    /** First half of the standard's 80 filter coefficients, times 1e10. The rest mirrors it. */
    private static final int[] HALF = {
        0, 1565754, 3432564, 5546202, 8239195, 11399251, 14764017, 17837173, 20118254, 21037199, 19945455, 16165628,
        9021545, -1788054, -16497310, -34971745, 56594947, 80294116, 104584443, 127472335, 146525263, 159045603,
        162208471, 153184106, 129371806, 88575754, 29240844, -49157802, -146404076, -261098752, -390751381, -531873032,
        679989431, 829847578, 975753918, 1111966890, 1232645480, 1332644150, 1407535050, 1453898470, 1469550680};
    private static final double[] WINDOW = new double[80];
    private static final double[][] COS = new double[8][16];
    /** How much less each subband matters to the ear, at 48 kHz. */
    private static final int[] OFFSET = {-4, 0, 0, 0, 0, 0, 1, 2};

    static {
        for (int i = 0; i < 80; i++) WINDOW[i] = HALF[Math.min(i, 80 - i)] / (i == 48 || i == 64 ? -1e10 : 1e10);
        for (int b = 0; b < 8; b++) for (int k = 0; k < 16; k++) COS[b][k] = StrictMath.cos((b + .5) * (k - 4) * Math.PI / 8);
    }

    private final double[][] past = new double[2][80];
    private final double[][][] bands = new double[2][16][8];
    private byte[] out;
    private int at, used;

    static int length(int bitpool) {
        return 12 + (8 + 16 * bitpool + 7) / 8;
    }

    /** Encodes {@link #FRAME} interleaved samples into {@code to} and returns the length. */
    int encode(float[] pcm, int bitpool, byte[] to, int offset) {
        for (int c = 0; c < 2; c++) {
            double[] x = past[c];
            for (int block = 0; block < 16; block++) {
                System.arraycopy(x, 0, x, 8, 72);
                for (int i = 0; i < 8; i++) x[7 - i] = pcm[(block * 8 + i) * 2 + c];
                double[] y = new double[16];
                for (int i = 0; i < 80; i++) y[i & 15] += WINDOW[i] * x[i];
                for (int b = 0; b < 8; b++) {
                    double sum = 0;
                    for (int k = 0; k < 16; k++) sum += COS[b][k] * y[k];
                    bands[c][block][b] = sum;
                }
            }
        }
        int[][] scale = new int[2][8];
        int join = 0;
        for (int b = 0; b < 8; b++) {
            double left = 0, right = 0, mid = 0, side = 0;
            for (int k = 0; k < 16; k++) {
                double l = bands[0][k][b], r = bands[1][k][b];
                left = Math.max(left, Math.abs(l));
                right = Math.max(right, Math.abs(r));
                mid = Math.max(mid, Math.abs(l + r) / 2);
                side = Math.max(side, Math.abs(l - r) / 2);
            }
            scale[0][b] = scale(left);
            scale[1][b] = scale(right);
            // Channels that are alike cost fewer bits as middle and side. The top band must stay as it is.
            if (b < 7 && scale(mid) + scale(side) < scale[0][b] + scale[1][b]) {
                join |= 128 >> b;
                scale[0][b] = scale(mid);
                scale[1][b] = scale(side);
                for (int k = 0; k < 16; k++) {
                    double l = bands[0][k][b], r = bands[1][k][b];
                    bands[0][k][b] = (l + r) / 2;
                    bands[1][k][b] = (l - r) / 2;
                }
            }
        }
        int[][] bits = share(scale, bitpool);

        out = to;
        at = offset;
        used = 0;
        java.util.Arrays.fill(to, offset, offset + length(bitpool), (byte) 0);
        put(0x9c, 8);
        put(0xfd, 8);
        put(bitpool, 8);
        put(0, 8);
        put(join, 8);
        for (int c = 0; c < 2; c++) for (int b = 0; b < 8; b++) put(scale[c][b], 4);
        int crc = crc(crc(crc(0x0f, to[offset + 1]), to[offset + 2]), to[offset + 4]);
        for (int i = 5; i < 13; i++) crc = crc(crc, to[offset + i]);
        to[offset + 3] = (byte) crc;
        for (int k = 0; k < 16; k++) {
            for (int c = 0; c < 2; c++) {
                for (int b = 0; b < 8; b++) {
                    int n = bits[c][b];
                    if (n == 0) continue;
                    int levels = (1 << n) - 1;
                    int q = (int) Math.floor((bands[c][k][b] / (2 << scale[c][b]) + 1) * levels / 2);
                    put(Math.max(0, Math.min(levels - 1, q)), n);
                }
            }
        }
        return length(bitpool);
    }

    /** The smallest n for which every sample is below 2^(n+1). */
    private static int scale(double peak) {
        int n = 0;
        while (n < 15 && peak >= 2 << n) n++;
        return n;
    }

    private static int crc(int crc, byte b) {
        crc ^= b & 255;
        for (int i = 0; i < 8; i++) crc = (crc & 128) != 0 ? crc << 1 & 255 ^ 0x1d : crc << 1;
        return crc;
    }

    /** Shares out the bits exactly as the decoder will, following the standard's section 12.6.3. */
    private static int[][] share(int[][] scale, int bitpool) {
        int[][] need = new int[2][8], bits = new int[2][8];
        int slice = 0;
        for (int c = 0; c < 2; c++) {
            for (int b = 0; b < 8; b++) {
                int n = scale[c][b] - OFFSET[b];
                need[c][b] = n = scale[c][b] == 0 ? -5 : n > 0 ? n / 2 : n;
                slice = Math.max(slice, n);
            }
        }
        int count = 0, more = 0;
        slice++;
        do {
            slice--;
            count += more;
            more = 0;
            for (int[] n : need) for (int v : n) more += v == slice + 1 ? 2 : v > slice + 1 && v < slice + 16 ? 1 : 0;
        } while (count + more < bitpool);
        if (count + more == bitpool) {
            count += more;
            slice--;
        }
        for (int c = 0; c < 2; c++) for (int b = 0; b < 8; b++)
            bits[c][b] = need[c][b] < slice + 2 ? 0 : Math.min(need[c][b] - slice, 16);
        for (int b = 0; b < 8; b++) {
            for (int c = 0; c < 2 && count < bitpool; c++) {
                if (bits[c][b] >= 2 && bits[c][b] < 16) {
                    bits[c][b]++;
                    count++;
                } else if (need[c][b] == slice + 1 && bitpool > count + 1) {
                    bits[c][b] = 2;
                    count += 2;
                }
            }
        }
        for (int b = 0; b < 8; b++) {
            for (int c = 0; c < 2 && count < bitpool; c++) {
                if (bits[c][b] < 16) {
                    bits[c][b]++;
                    count++;
                }
            }
        }
        return bits;
    }

    private void put(int value, int bits) {
        for (int i = bits - 1; i >= 0; i--) {
            out[at] |= (value >> i & 1) << 7 - used;
            if (++used == 8) {
                used = 0;
                at++;
            }
        }
    }
}
