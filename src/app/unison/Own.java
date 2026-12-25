package unison;

import android.bluetooth.*;
import android.content.Context;
import android.os.*;
import java.util.*;
import java.util.function.*;

/** Has Android's own music service connect to speakers. Main thread only. */
final class Own implements BluetoothProfile.ServiceListener, Runnable {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final BluetoothAdapter radio;
    private final Consumer<Own> then;
    /** The speakers it is still about. Android only looks for the first, because some phones allow just one at a time. */
    private final List<String> left;
    /** When it was asked for that one last, and how often. */
    private double asked;
    private int times;
    /** Whether each is connected or there, without those that Android would not ask. */
    final Map<String, Boolean> answers = new HashMap<>();
    private final boolean once;
    /** The speakers that Android was connected to at the start, those it was asked for, and those it had at any time. */
    private final Set<String> had = new HashSet<>(), tried = new HashSet<>(), were = new HashSet<>();
    /** Whether Android let go of any since, which makes music apps pause. */
    boolean cut;
    private double end;
    /** Android's music service, or null while it is not there, and the last one, which has to be given back. */
    private BluetoothProfile music, last;
    private boolean done, closed;
    /** Whether there was a radio link to the first one since it was asked for. */
    private boolean seen;
    /** Those that Android has to keep away from, because Unison plays to them itself. */
    private final Supplier<List<String>> others;
    /** Whether this phone does not let apps ask for that, so that it has to be done by hand. */
    boolean refused;

    /**
     * @param once whether to find out who is there, so that not answering is an answer too, instead of trying until
     *             the time is up
     * @param then runs once the {@link #answers} are there, and has to close this when it is no longer needed
     */
    Own(Context c, BluetoothAdapter radio, Collection<String> speakers, int limit, boolean once, Supplier<List<String>> others, Consumer<Own> then) {
        this.radio = radio;
        this.then = then;
        this.once = once;
        this.others = others;
        left = new ArrayList<>(speakers);
        end = Ws.now() + limit;
        if (!radio.getProfileProxy(c.getApplicationContext(), this, BluetoothProfile.A2DP)) refuse();
        main.post(this);
    }

    static BluetoothDevice device(BluetoothAdapter radio, String address) {
        return radio.getRemoteDevice(Bt.bytes(address));
    }

    @Override public void onServiceConnected(int profile, BluetoothProfile p) {
        if (closed) radio.closeProfileProxy(profile, p);
        else music = last = p;
        if (once && tried.isEmpty()) for (String address : left) if (state(address) == BluetoothProfile.STATE_CONNECTED) had.add(address);
        were.addAll(had);
        keep();
    }

    @Override public void onServiceDisconnected(int profile) {
        music = null;
    }

    private void refuse() {
        refused = true;
        // There is no point in waiting before the others play, but someone may do it by hand after that.
        end = once ? 0 : Ws.now() + 180000;
    }

    @Override public void run() {
        if (closed) return;
        keep();
        if (music != null && radio.isEnabled()) for (String address : were) cut |= state(address) == BluetoothProfile.STATE_DISCONNECTED;
        if (!done) {
            if (music != null && !left.isEmpty()) look(left.get(0));
            // Whoever is connected already is there, even if this phone does not let apps connect anyone.
            if (once && refused) for (String address : new ArrayList<>(left)) if (state(address) == BluetoothProfile.STATE_CONNECTED) settle(address, true);
            if (left.isEmpty() || Ws.now() > end) {
                // Those that Android was not asked for by now may well be there.
                if (asked > 0 && !refused) settle(left.get(0), once && (seen || Ws.now() - asked < 4000) ? null : false);
                done = true;
                then.accept(this);
            }
        }
        main.postDelayed(this, 300);
    }

    /**
     * Android's own screens connect whatever got a link within the last 35 seconds once Bluetooth is on. More music
     * channels may well end those that play, so stop that before it gets there.
     */
    void keep() {
        for (String address : others.get()) if (state(address) % 3 != 0) leave(address); // Connecting (1) or connected (2)
    }

    /** What Android says about its music connection to a speaker. */
    int state(String address) {
        try {
            if (music != null) return music.getConnectionState(device(radio, address));
        } catch (RuntimeException e) {
            Log.add("Android refuses: " + e);
        }
        return BluetoothProfile.STATE_DISCONNECTED;
    }

    private void look(String address) {
        BluetoothDevice device = device(radio, address);
        int state = state(address);
        double now = Ws.now();
        if (once && asked > 0) seen |= Boolean.TRUE.equals(Phone.call(Phone.hidden(BluetoothDevice.class, "isConnected", 0), device));
        if (state == BluetoothProfile.STATE_CONNECTED) {
            were.add(address);
            settle(address, true);
        } else if (state == BluetoothProfile.STATE_DISCONNECTED && now - asked > (once ? 1000 : 3000)) {
            // Android gives up on one that is switched off after five seconds. Whoever refuses sooner is there, and may
            // only not be ready yet.
            if (once && asked > 0 && (now - asked > 4000 || times > 2)) {
                settle(address, now - asked > 4000 && !seen ? false : null);
                return;
            }
            asked = now;
            times++;
            tried.add(address);
            Object answer = refused ? null : ask("connect", device);
            if (answer == null && !refused) refuse();
            if (once && Boolean.FALSE.equals(answer)) settle(address, null);
        }
    }

    /** @param there null if that did not show */
    private void settle(String address, Boolean there) {
        left.remove(address);
        asked = times = 0;
        seen = false;
        if (there != null) answers.put(address, there);
        Log.add(device(radio, address).getName() + " is there: " + there);
    }

    /** Has Android let go of a speaker. */
    void leave(String address) {
        cut |= were.contains(address);
        if (music != null) ask("disconnect", device(radio, address));
    }

    /** Has Android connect to the same speakers again as at the start, and to no other. */
    void restore() {
        if (!radio.isEnabled() || music == null) return;
        // It may be just about to connect to one, or to let go of another. That does not show yet, so ask in any case.
        for (String address : tried) {
            if (had.contains(address)) continue;
            cut |= !had.isEmpty() || state(address) != BluetoothProfile.STATE_DISCONNECTED;
            leave(address);
        }
        if (cut) for (String address : had) ask("connect", device(radio, address));
    }

    /** Whether the music came from the phone itself at the start. */
    boolean alone() {
        return had.isEmpty();
    }

    private Object ask(String what, BluetoothDevice device) {
        Object answer = Phone.call(Phone.hidden(BluetoothA2dp.class, what, 1), music, device);
        Log.add("Asks Android to " + what + " " + device.getName() + ": " + answer);
        return answer;
    }

    void close() {
        closed = true;
        if (last != null) radio.closeProfileProxy(BluetoothProfile.A2DP, last);
        music = last = null;
    }
}
