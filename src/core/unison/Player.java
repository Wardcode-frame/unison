package unison;

import java.util.concurrent.*;

/** Plays timestamped packets on one output so each frame is heard at its exact time. */
final class Player extends Thread {
    static final int RATE = 48, FRAMES = 960;

    interface Out {
        /** Blocks until the frames are queued. */
        void write(short[] pcm, int frames);
        /** Local time at which the next written frame will be heard, or NaN while unknown. */
        double next();
        void gain(float g);
        void close();
    }

    private static final class Packet {
        final short[] pcm;
        final double when;

        Packet(short[] pcm, double when) {
            this.pcm = pcm;
            this.when = when;
        }
    }

    /** Sync error in ms, positive when late. NaN until playing. */
    volatile double error = Double.NaN;
    private volatile int trim;
    private volatile boolean stopped, retune;
    private final Out out;
    private final LinkedBlockingDeque<Packet> queue = new LinkedBlockingDeque<>();
    private final Resampler resampler = new Resampler();
    /** The last frame written, so that cuts can fade out instead of clicking. */
    private short left, right;
    /** Packets left in which small errors are fixed by a jump instead of slowly. */
    private int tight = 150;

    Player(Out out) {
        super("player");
        this.out = out;
        setDaemon(true);
        setPriority(MAX_PRIORITY);
    }

    void offer(short[] pcm, double when) {
        queue.offer(new Packet(pcm, when));
        while (queue.size() > 100) queue.poll();
    }

    /** Perceived loudness is closer to the square of the slider position. */
    void volume(int percent) {
        out.gain(percent * percent / 10000f);
    }

    void trim(int ms) {
        if (ms == trim) return;
        trim = ms;
        retune = true;
    }

    void close() {
        stopped = true;
        interrupt();
    }

    @Override public void run() {
        try {
            boolean playing = false;
            double smooth = 0, expected = 0;
            while (!stopped) {
                double next = out.next();
                // Silence keeps the output running, so its clock stays readable through any gap.
                Packet p = Double.isNaN(next) ? null : queue.poll();
                if (p == null) {
                    hush(240);
                    playing = false;
                    error = Double.NaN;
                    continue;
                }
                double late = next - (p.when + trim);
                int n = p.pcm.length / 2;
                // Packets were lost on the way, or the clock was corrected: line up again at once.
                if (Math.abs(p.when - expected) > 10) playing = false;
                expected = p.when + n / (double) RATE;
                if (!playing) tight = 150;
                if (retune) {
                    retune = false;
                    tight = 150;
                    smooth = late;
                }
                smooth = playing ? smooth + (late - smooth) * .1 : late;
                double limit = !playing ? 0 : tight > 0 ? 8 : 60;
                if (tight > 0) tight--;
                if (Math.abs(smooth) >= limit) {
                    int skip = (int) Math.round(smooth * RATE);
                    // A packet from a wrong clock must not hold up the output.
                    if (skip < -2000 * RATE) {
                        playing = false;
                        continue;
                    }
                    if (skip > 0 && (left | right) != 0) {
                        hush(240);
                        skip += 240;
                    }
                    if (skip >= n) {
                        // Too late to be heard at all.
                        playing = false;
                        continue;
                    }
                    for (int gap = -skip; gap > 0 && !stopped; gap -= FRAMES) hush(Math.min(gap, FRAMES));
                    resampler.reset(Math.max(0, skip));
                    smooth = 0;
                }
                playing = true;
                error = smooth;
                int frames = resampler.run(p.pcm, Math.max(-.005, Math.min(.005, smooth / 2000)));
                out.write(resampler.out, frames);
                if (frames > 0) {
                    left = resampler.out[frames * 2 - 2];
                    right = resampler.out[frames * 2 - 1];
                }
            }
        } finally {
            out.close();
        }
    }

    /** Writes silence, starting with a fade of up to 5 ms from the last sound. */
    private void hush(int frames) {
        short[] pcm = new short[frames * 2];
        int fade = Math.min(240, frames);
        for (int i = 0; i < fade; i++) {
            pcm[i * 2] = (short) (left * (fade - i) / fade);
            pcm[i * 2 + 1] = (short) (right * (fade - i) / fade);
        }
        left = right = 0;
        out.write(pcm, frames);
    }

    /** Cubic resampler for ratios very close to one. State carries over between packets. */
    static final class Resampler {
        short[] out = new short[0];
        private final int[] tail = new int[6];
        private double pos;
        private int fade;

        /** Starts again {@code skip} frames into the next packet, with a 5 ms fade in. */
        void reset(int skip) {
            java.util.Arrays.fill(tail, 0);
            // Three frames of history sit before the packet; output starts on its first frame.
            pos = 3 + skip;
            fade = 240;
        }

        /** {@code speed} above zero plays faster. Returns the number of frames in {@link #out}. */
        int run(short[] in, double speed) {
            int n = in.length / 2, need = (int) (n * 1.01) + 8;
            if (out.length < need * 2) out = new short[need * 2];
            int o = 0;
            double step = 1 + speed;
            // Frame i of the joined input is tail (0..2) then the packet. Needs i-1 .. i+2.
            for (; pos + 2 < n + 3 && o < need; pos += step, o++) {
                int i = (int) pos;
                double t = pos - i;
                for (int c = 0; c < 2; c++) {
                    double a = at(in, i - 1, c), b = at(in, i, c), d = at(in, i + 1, c), e = at(in, i + 2, c);
                    double v = b + .5 * t * (d - a + t * (2 * a - 5 * b + 4 * d - e + t * (3 * (b - d) + e - a)));
                    if (fade > 0) v *= (240 - fade) / 240.0;
                    out[o * 2 + c] = (short) Math.max(-32768, Math.min(32767, Math.round(v)));
                }
                if (fade > 0) fade--;
            }
            for (int k = 0; k < 6; k++) tail[k] = in[in.length - 6 + k];
            pos -= n;
            return o;
        }

        private int at(short[] in, int i, int c) {
            return i < 3 ? tail[Math.max(0, i) * 2 + c] : in[(i - 3) * 2 + c];
        }
    }

    /** Turns jittery capture reads into an even timeline. */
    static final class Stamp {
        private double next = Double.NaN;
        private double least = Double.MAX_VALUE;
        private int count;

        /** Returns the capture time of a block that finished reading at {@code now}. */
        double of(int frames, double now) {
            double length = frames / (double) RATE, late = now - length - next;
            if (Double.isNaN(next) || Math.abs(late) > 200) {
                next = now - length;
                least = Double.MAX_VALUE;
                count = 0;
                late = 0;
            }
            // The least delayed read in each second shows the true clock; follow it gently.
            least = Math.min(least, late);
            double t = next;
            next += length;
            if (++count == 50) {
                next += Math.max(-1, Math.min(1, least));
                least = Double.MAX_VALUE;
                count = 0;
            }
            return t;
        }
    }
}
