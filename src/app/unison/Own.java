package unison;

import android.bluetooth.*;
import android.content.Context;
import android.os.*;
import java.util.*;
import java.util.function.Consumer;

/** Has Android's own music service connect to speakers. Main thread only. */
final class Own implements BluetoothProfile.ServiceListener {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter radio;
    private final Consumer<Map<String, Boolean>> then;
    /** The speakers it is still about. Android only looks for the first, because some phones allow just one at a time. */
    private final List<String> left;
    /** When it was asked for that one last, and how often. */
    private double asked;
    private int times;
    final Map<String, Boolean> answers = new HashMap<>();
    private final boolean once;
    private double end;
    private BluetoothProfile music;
    private boolean done;
    /** Whether this phone does not let apps ask for that, so that it has to be done by hand. */
    boolean refused;

    /**
     * @param once whether to find out who is there, so that not answering is an answer too, instead of trying until
     *             the time is up
     * @param then gets whether each is connected in the end, without those that Android would not ask, and has to close
     *             this when it is no longer needed
     */
    Own(Context c, BluetoothAdapter radio, Collection<String> speakers, int limit, boolean once, Consumer<Map<String, Boolean>> then) {
        this.radio = radio;
        this.then = then;
        this.once = once;
        left = new ArrayList<>(speakers);
        end = Ws.now() + limit;
        if (!radio.getProfileProxy(c.getApplicationContext(), this, BluetoothProfile.A2DP)) refuse();
        main.post(this::look);
    }

    static BluetoothDevice device(BluetoothAdapter radio, String address) {
        StringBuilder b = new StringBuilder(address.toUpperCase(Locale.ROOT));
        for (int i = 10; i > 0; i -= 2) b.insert(i, ':');
        return radio.getRemoteDevice(b.toString());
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
        end = once ? 0 : Ws.now() + 180000;
    }

    private void look() {
        if (done) return;
        if (music != null && !left.isEmpty()) look(left.get(0));
        if (left.isEmpty() || Ws.now() > end) {
            // Those that Android was not asked for by now may well be there.
            if (asked > 0 && !refused) settle(left.get(0), once && Ws.now() - asked < 4000 ? null : false);
            done = true;
            then.accept(answers);
            return;
        }
        main.postDelayed(this::look, 300);
    }

    private void look(String address) {
        BluetoothDevice device = device(radio, address);
        int state = BluetoothProfile.STATE_DISCONNECTED;
        try {
            state = music.getConnectionState(device);
        } catch (RuntimeException e) {
            Log.add("Cannot ask Android about a speaker: " + e);
        }
        double now = Ws.now();
        if (state == BluetoothProfile.STATE_CONNECTED) {
            settle(address, true);
        } else if (state == BluetoothProfile.STATE_DISCONNECTED && now - asked > (once ? 1000 : 3000)) {
            // Android gives up on one that is switched off after five seconds. Whoever refuses sooner is there, and may
            // only not be ready yet.
            if (once && asked > 0 && (now - asked > 4000 || times > 2)) {
                settle(address, now - asked > 4000 ? false : null);
                return;
            }
            asked = now;
            times++;
            Object answer = refused ? null : Phone.call(Phone.hidden(BluetoothA2dp.class, "connect"), music, device);
            if (!refused) Log.add("Asks Android to connect " + device.getName() + ": " + answer);
            if (answer == null && !refused) refuse();
            if (once && Boolean.FALSE.equals(answer)) settle(address, null);
        }
    }

    /** @param there null if that did not show */
    private void settle(String address, Boolean there) {
        left.remove(address);
        asked = times = 0;
        if (there != null) answers.put(address, there);
        Log.add(device(radio, address).getName() + " is there: " + there);
    }

    /** Has Android let go of a speaker. */
    void leave(String address) {
        if (music != null) Log.add("Asks Android to leave " + device(radio, address).getName() + ": " + Phone.call(Phone.hidden(BluetoothA2dp.class, "disconnect"), music, device(radio, address)));
    }

    void close() {
        done = true;
        if (music != null) radio.closeProfileProxy(BluetoothProfile.A2DP, music);
        music = null;
    }
}
