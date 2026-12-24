package unison;

import android.bluetooth.*;
import android.content.Context;
import android.os.*;
import java.util.function.Consumer;

/** Has Android's own music service connect to a speaker. Main thread only. */
final class Own implements BluetoothProfile.ServiceListener {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter radio;
    private final BluetoothDevice device;
    private final Consumer<Boolean> then;
    private double end;
    private BluetoothProfile music;
    private final int limit;
    private double asked;
    private boolean done;
    /** Whether this phone does not let apps ask for that, so that it has to be done by hand. */
    boolean refused;

    /** @param then what to do once it is connected, or could not be within so many milliseconds */
    Own(Context c, BluetoothAdapter radio, String address, int limit, Consumer<Boolean> then) {
        this.radio = radio;
        this.then = then;
        StringBuilder b = new StringBuilder(address.toUpperCase(java.util.Locale.ROOT));
        for (int i = 10; i > 0; i -= 2) b.insert(i, ':');
        device = radio.getRemoteDevice(b.toString());
        this.limit = limit;
        end = Ws.now() + limit;
        if (!radio.getProfileProxy(c.getApplicationContext(), this, BluetoothProfile.A2DP)) refuse();
        look();
    }

    @Override public void onServiceConnected(int profile, BluetoothProfile p) {
        if (done) radio.closeProfileProxy(profile, p);
        else music = p;
    }

    @Override public void onServiceDisconnected(int profile) {
        music = null;
    }

    private void refuse() {
        refused = true;
        // There is no point in waiting before the others play, but someone may do it by hand after that.
        end = limit < 10000 ? 0 : Ws.now() + 180000;
    }

    private void look() {
        if (done) return;
        int state = BluetoothProfile.STATE_DISCONNECTED;
        try {
            if (music != null) state = music.getConnectionState(device);
        } catch (RuntimeException e) {
            Log.add("Cannot ask Android about a speaker: " + e);
        }
        if (state == BluetoothProfile.STATE_CONNECTED || Ws.now() > end) {
            close();
            then.accept(state == BluetoothProfile.STATE_CONNECTED);
            return;
        }
        // It gives up by itself after a while, for example if the speaker was not ready yet.
        if (music != null && state == BluetoothProfile.STATE_DISCONNECTED && Ws.now() - asked > 3000) {
            asked = Ws.now();
            Object answer = refused ? null : Phone.call(Phone.hidden(BluetoothA2dp.class, "connect"), music, device);
            if (!refused) Log.add("Asks Android to connect a speaker: " + answer);
            if (answer == null && !refused) refuse();
        }
        main.postDelayed(this::look, 300);
    }

    void close() {
        done = true;
        if (music != null) radio.closeProfileProxy(BluetoothProfile.A2DP, music);
        music = null;
    }
}
