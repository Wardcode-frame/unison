package unison;

import android.media.*;
import android.os.Build;

/** One audio output of this phone. */
final class Speaker implements Player.Out {
    /** Audio sessions of our own, which must never be muted. */
    static final java.util.Set<Integer> SESSIONS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final AudioDeviceInfo device;
    private final AudioTimestamp stamp = new AudioTimestamp();
    private volatile AudioTrack track;
    private volatile float gain = 1;
    private volatile long written;
    private double checked, heard = Double.NaN, heardAt;

    /** @param device where to play, or null to follow the system. */
    Speaker(AudioDeviceInfo device) {
        this.device = device;
    }

    private static boolean bluetooth(AudioDeviceInfo d) {
        return d != null && (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || d.getType() == 26 || d.getType() == 27);
    }

    /** True when Android plays this somewhere other than the device that was asked for. */
    boolean astray() {
        AudioTrack t = track;
        AudioDeviceInfo d = t == null || written < 96000 ? null : t.getRoutedDevice();
        return d != null && device != null && (d.getType() != device.getType()
                || !String.valueOf(d.getProductName()).contentEquals(device.getProductName()));
    }

    private void open() {
        AudioFormat format = new AudioFormat.Builder().setSampleRate(48000)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build();
        int least = AudioTrack.getMinBufferSize(48000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioAttributes.Builder a = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC);
        if (Build.VERSION.SDK_INT >= 29) a.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE);
        AudioTrack t = new AudioTrack.Builder().setAudioFormat(format).setAudioAttributes(a.build())
                .setBufferSizeInBytes(Math.max(least, 120 * 48 * 4)).build();
        if (device != null) t.setPreferredDevice(device);
        SESSIONS.add(t.getAudioSessionId());
        written = 0;
        heard = Double.NaN;
        track = t;
        t.setVolume(gain);
        t.play();
    }

    @Override public void write(short[] pcm, int frames) {
        try {
            if (track == null) open();
            int n = track.write(pcm, 0, frames * 2);
            if (n >= 0) {
                written += n / 2;
                return;
            }
        } catch (RuntimeException e) {
            // The audio system restarted or refused: start over below.
        }
        close();
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override public double next() {
        AudioTrack t = track;
        if (t == null) return Double.NaN;
        double now = Ws.now();
        if (now - checked > 100) {
            checked = now;
            double at = Double.NaN;
            if (t.getTimestamp(stamp) && stamp.framePosition > 0) {
                at = stamp.nanoTime / 1e6 - stamp.framePosition / 48.0;
            } else if (written > 48000) {
                // Some outputs never report timestamps. The play head is close enough to trim by hand.
                at = now - (t.getPlaybackHeadPosition() & 0xffffffffL) / 48.0 + (bluetooth(t.getRoutedDevice()) ? 150 : 30);
            }
            double ahead = at + written / 48.0 - now;
            if (ahead > -50 && ahead < 3000) {
                heard = at;
                heardAt = now;
            }
        }
        return now - heardAt < 2000 ? heard + written / 48.0 : Double.NaN;
    }

    @Override public void gain(float g) {
        gain = g;
        AudioTrack t = track;
        try {
            if (t != null) t.setVolume(g);
        } catch (IllegalStateException e) {
            // Released a moment ago. The next track starts with the new gain.
        }
    }

    @Override public void close() {
        AudioTrack t = track;
        track = null;
        if (t == null) return;
        SESSIONS.remove(t.getAudioSessionId());
        t.release();
    }
}
