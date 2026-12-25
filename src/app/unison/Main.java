package unison;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.projection.*;
import android.net.Uri;
import android.net.nsd.*;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.util.*;

/** The only screen. Views are built in code, which keeps the app small and quick to open. */
public final class Main extends Activity {
    private LinearLayout page;
    private String shape;
    /** Each updates one live part of the current layout. */
    private final List<Runnable> live = new ArrayList<>();
    private final Map<String, NsdServiceInfo> hosts = new TreeMap<>();
    private NsdManager.DiscoveryListener search;
    private String note;
    /** Whether the link code is showing. */
    private boolean linking;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Logs.keep(this);
        page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(12), dp(20), dp(24));
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);
        if (b == null) link(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        link(i);
    }

    /** Opens unison://ip:port/key, which the receiver page offers on Android. */
    private void link(Intent i) {
        Uri u = i.getData();
        if (u == null || u.getHost() == null || u.getPort() < 0) return;
        String key = u.getLastPathSegment();
        if (Session.now != null) Session.now.quit();
        // Let the old session finish before the new one starts.
        page.postDelayed(() -> join(u.getHost(), u.getPort(), key == null ? "" : key, "your other phone"), 200);
    }

    @Override protected void onStart() {
        super.onStart();
        Session.screen = this::render;
        shape = null;
        render();
    }

    @Override protected void onStop() {
        super.onStop();
        Session.screen = null;
        search(false);
    }

    // ---- Actions ----

    private void share() {
        note = null;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(Build.VERSION.SDK_INT >= 33
                    ? new String[] {Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[] {Manifest.permission.RECORD_AUDIO}, 1);
            return;
        }
        MediaProjectionManager m = getSystemService(MediaProjectionManager.class);
        startActivityForResult(Build.VERSION.SDK_INT >= 34
                ? m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : m.createScreenCaptureIntent(), 1);
    }

    private BluetoothAdapter radio() {
        return Session.radio(this);
    }

    /** Plays to every paired speaker, which takes switching Android's own Bluetooth off. */
    private void several() {
        BluetoothAdapter radio = radio();
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, 2);
        } else if (!radio.isEnabled()) {
            bluetooth(3);
        } else if (Session.now != null) {
            Session.now.start();
        }
    }

    /** Asks what the session is waiting for. Only the visible screen may. */
    private void ask(Session s) {
        int what = s.asking;
        s.asking = 0;
        if (what == Session.OFF && !radio().isEnabled()) {
            s.cancel(); // Too late
            return;
        }
        if (what == Session.ON) {
            bluetooth(what);
            return;
        }
        try {
            if (what == Session.SCANNING) startActivity(new Intent("android.settings.LOCATION_SCANNING_SETTINGS"));
            else startActivityForResult(new Intent("android.bluetooth.adapter.action.REQUEST_DISABLE"), what);
        } catch (ActivityNotFoundException | SecurityException e) {
            s.unable();
        }
    }

    /** Switches Android's own Bluetooth off and on again, see {@link Phone#hold}. */
    private void restart() {
        startActivityForResult(new Intent("android.bluetooth.adapter.action.REQUEST_DISABLE"), 7);
    }

    /** Reminds of that if it did not happen. */
    private void worn(LinearLayout to) {
        if (radio() == null || !Phone.worn(radio())) return;
        text(to, "Restart Bluetooth before you close Unison, or other speakers may not connect to this phone later.", 14, R.color.text, true);
        button(to, "Restart Bluetooth", false, v -> restart());
    }

    /** Offers to switch Android's own Bluetooth on. */
    private void bluetooth(int code) {
        startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), code);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        if (results.length == 0) return;
        if (code == 2) {
            if (results[0] == PackageManager.PERMISSION_GRANTED) several();
            else toast("Unison needs this permission to reach your speakers.");
            return;
        }
        if (results[0] == PackageManager.PERMISSION_GRANTED) {
            share();
        } else if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            // Android will not ask again, so go where it can be switched on.
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        } else {
            note = "Unison needs the audio permission to hear your music app. It never uses the microphone.";
            redraw();
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        Log.add("Answer to question " + code + ": " + (result == RESULT_OK ? "yes" : "no"));
        Session s = Session.now;
        if (code == Session.OFF) {
            if (s != null && s.greeting && result == RESULT_OK) {
                s.several();
                return;
            }
            if (s != null && s.greeting) s.cancel();
            // It went off for nothing.
            if (result == RESULT_OK) bluetooth(4);
        } else if (code == 3) {
            if (result == RESULT_OK) several();
        } else if (code == 7) {
            Session.dark |= result == RESULT_OK;
            if (result == RESULT_OK) bluetooth(4);
            else redraw();
        } else if (code == 4) {
            if (result == RESULT_OK) Session.dark = false;
            redraw();
        } else if (code == Session.ON) {
            if (result == RESULT_OK) Session.dark = false;
            else if (s != null) s.calm();
        } else if (result == RESULT_OK && data != null) {
            startForegroundService(new Intent(this, Session.class).setAction("share").putExtra("consent", data));
        }
    }

    private void join(String host, int port, String key, String name) {
        note = null;
        startForegroundService(new Intent(this, Session.class).setAction("join")
                .putExtra("host", host).putExtra("port", port).putExtra("key", key).putExtra("name", name));
    }

    private void resolve(NsdServiceInfo found) {
        note = "Connecting…";
        redraw();
        getSystemService(NsdManager.class).resolveService(found, new NsdManager.ResolveListener() {
            @Override public void onResolveFailed(NsdServiceInfo i, int e) {
                runOnUiThread(() -> {
                    note = "Could not reach that phone. Check that both are on the same Wi-Fi.";
                    redraw();
                });
            }

            @Override public void onServiceResolved(NsdServiceInfo i) {
                runOnUiThread(() -> {
                    if (Session.now == null) join(i.getHost().getHostAddress(), i.getPort(), "", found.getServiceName());
                });
            }
        });
    }

    /** Looks for phones that are sharing, only while the start screen is visible. */
    private void search(boolean on) {
        if (on == (search != null)) return;
        NsdManager nsd = getSystemService(NsdManager.class);
        if (!on) {
            NsdManager.DiscoveryListener s = search;
            search = null;
            hosts.clear();
            try {
                nsd.stopServiceDiscovery(s);
            } catch (IllegalArgumentException e) {
                // It never started.
            }
            return;
        }
        search = new NsdManager.DiscoveryListener() {
            private void update(Runnable r) {
                runOnUiThread(() -> {
                    if (search != this) return;
                    r.run();
                    render();
                });
            }

            @Override public void onServiceFound(NsdServiceInfo i) {
                update(() -> hosts.put(i.getServiceName(), i));
            }

            @Override public void onServiceLost(NsdServiceInfo i) {
                update(() -> hosts.remove(i.getServiceName()));
            }

            @Override public void onDiscoveryStarted(String t) {}
            @Override public void onDiscoveryStopped(String t) {}
            @Override public void onStartDiscoveryFailed(String t, int e) {}
            @Override public void onStopDiscoveryFailed(String t, int e) {}
        };
        nsd.discoverServices(Session.SERVICE, NsdManager.PROTOCOL_DNS_SD, search);
    }

    // ---- Screen ----

    private void redraw() {
        shape = null;
        render();
    }

    /** Rebuilds only when the layout itself changes, so sliders survive being dragged. */
    private void render() {
        Session s = Session.now;
        StringBuilder b = new StringBuilder().append(radio() != null && Phone.worn(radio()));
        String address = null;
        List<Server.Peer> peers = Collections.emptyList();
        if (s == null) {
            b.append("idle").append(hosts.keySet()).append(Session.ended).append(Usb.find(this) != null)
                    .append(Session.dark);
        } else if (s.server != null) {
            address = s.address();
            peers = s.server.peers();
            b.append(address).append(s.synced()).append(s.blocked).append(s.hearing());
            for (Map.Entry<Integer, Session.Local> l : s.locals.entrySet()) {
                b.append(l.getKey()).append(l.getValue().on);
                Bt.Sink k = l.getValue().sink;
                if (k != null) b.append(k.state).append(k.problem);
            }
            b.append(Usb.find(this) != null).append(s.trouble()).append(s.mixing).append(s.greeting).append(s.found()).append(s.hint).append(s.joining).append(s.failed)
                    .append(s.own != null && s.own.refused);
            if (s.bt != null) {
                b.append(s.bt.ready).append(s.bt.scanning).append(s.bt.deaf);
                for (Bt.Sink k : s.bt.found) b.append(k.name);
            }
            for (Server.Peer p : peers) b.append(System.identityHashCode(p)).append(p.allowed);
        } else {
            b.append("join").append(s.state);
        }
        search(s == null);
        if (!b.toString().equals(shape)) {
            shape = b.toString();
            page.removeAllViews();
            live.clear();
            if (s == null) idle();
            else if (s.server != null) sharing(s, address, peers);
            else joined(s);
        }
        for (Runnable r : live) r.run();
        if (s != null && s.asking != 0) ask(s);
    }

    private void idle() {
        linking = false;
        text(page, "Unison", 34, R.color.text, true);
        text(page, "One song on several speakers, each with its own volume.", 16, R.color.dim, false);
        String message = note != null ? note : Session.ended;
        if (message != null) text(card(), message, 15, R.color.text, false);
        if (radio() != null && radio().isEnabled()) Session.dark = false;
        if (Session.dark) {
            button(page, "Turn Bluetooth back on", true, v -> bluetooth(4));
        }
        worn(page);

        if (Build.VERSION.SDK_INT >= 29) {
            LinearLayout c = card();
            text(c, "Share this phone's music", 20, R.color.text, true);
            text(c, "Android will ask to record audio and share the screen, because music counts as part of the screen. "
                    + "Unison takes only the sound, never the picture or the microphone.", 14, R.color.dim, false);
            if (Usb.find(this) != null) text(c, "Your Bluetooth adapter is plugged in. Add speakers to it after you share.", 14, R.color.dim, false);
            button(c, "Share music", true, v -> share());
        }

        LinearLayout c = card();
        text(c, "Play music from another phone", 20, R.color.text, true);
        if (hosts.isEmpty()) {
            text(c, "Looking for phones sharing on this Wi-Fi… You can also scan the code on the other phone with your camera.",
                    14, R.color.dim, false);
        }
        for (NsdServiceInfo h : hosts.values()) button(c, h.getServiceName(), false, v -> resolve(h));
        logs();
    }

    private void logs() {
        button(page, "Logs", false, v -> startActivity(new Intent(this, Logs.class)));
    }

    private void sharing(Session s, String address, List<Server.Peer> peers) {
        text(page, "Sharing", 34, R.color.text, true);
        text(page, s.blocked ? "This app does not let other apps hear its sound. Try another music app."
                : !s.hearing() ? "Now play something in your music app."
                : s.synced() ? "Music is playing in sync."
                : "Finding your music app… If this stays, close that app and open it again.",
                16, R.color.dim, false);

        for (Server.Peer p : peers) {
            if (p.allowed) continue;
            LinearLayout c = card();
            text(c, p.name + " wants to play your music", 18, R.color.text, true);
            LinearLayout row = row(c);
            button(row, "Allow", true, v -> {
                if (!p.allow()) Toast.makeText(this, "Five devices are already linked.", Toast.LENGTH_LONG).show();
            });
            button(row, "Not now", false, v -> p.remove());
        }

        boolean broken = s.trouble() != null;
        if (broken) adapter(s);
        for (Session.Local l : s.locals.values()) {
            if (l.sink == null ? !s.synced() : broken) continue;
            LinearLayout c = card();
            LinearLayout row = row(c);
            Switch on = new Switch(this);
            on.setText(l.name);
            on.setTextSize(18);
            on.setTypeface(Typeface.DEFAULT_BOLD);
            on.setTextColor(getColor(R.color.text));
            on.setMinHeight(dp(48));
            on.setChecked(l.on);
            on.setOnCheckedChangeListener((v, checked) -> {
                l.on = l.chosen = checked;
                if (l.sink != null && s.bt instanceof Phone && !s.bt.deaf) {
                    // Only so many can be connected, so make room.
                    if (checked) s.bt.connect(l.sink);
                    else s.bt.disconnect(l.sink);
                }
                s.outputs();
            });
            row.addView(on, new LinearLayout.LayoutParams(0, -2, 1));
            if (l.sink != null && !(s.bt instanceof Phone)) {
                TextView gap = text(row, "", 13, R.color.dim, false);
                gap.setWidth(dp(12));
                small(row, "✕", "Forget " + l.name, v -> s.bt.remove(l.sink));
            }
            if (!l.ready() && (l.on || !(s.bt instanceof Phone))) {
                boolean busy = l.sink.state == Bt.State.CONNECTING;
                text(c, busy ? "Connecting…" : l.sink.problem == null ? "Not connected" : l.sink.problem, 14, R.color.dim, false);
                if (s.bt.deaf) button(c, "Reconnect", true, v -> several());
                else if (l.sink.picky && !s.mixing && !s.busy()) button(c, "Let it join", true, v -> s.mix(l.sink));
                else if (!busy && !l.sink.picky && s.bt.ready) button(c, "Connect", false, v -> s.bt.connect(l.sink));
                continue;
            }
            if (!l.on) continue;
            slider(c, l.name, () -> l.volume, v -> {
                l.volume = v;
                if (l.player != null) l.player.volume(v);
            });
            trim(c, l.name, () -> l.trim, v -> {
                l.trim = Server.clamp(v, -250, 250);
                if (l.player != null) l.player.trim(l.trim);
                render();
            });
        }
        if (!broken) adapter(s);
        button(page, "Bluetooth settings", false, v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));

        int linked = 0;
        for (Server.Peer p : peers) if (p.allowed) linked++;
        for (Server.Peer p : peers) {
            if (!p.allowed) continue;
            LinearLayout c = card();
            LinearLayout row = row(c);
            TextView name = text(row, p.name, 18, R.color.text, true);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            small(row, "✕", "Remove " + p.name, v -> p.remove());
            TextView status = text(c, "", 13, R.color.dim, false);
            live.add(() -> status.setText(Double.isNaN(p.error) ? "Linked" : Math.abs(p.error) < 5 ? "In sync" : "Syncing…"));
            slider(c, p.name, () -> p.volume, p::volume);
            trim(c, p.name, () -> p.trim, p::trim);
        }

        if (linked < Server.MAX && !linking) {
            button(page, "Add another phone, tablet or laptop", false, v -> {
                linking = true;
                redraw();
                page.post(() -> ((ScrollView) page.getParent()).fullScroll(View.FOCUS_DOWN));
            });
        } else if (linked < Server.MAX) {
            LinearLayout c = card();
            text(c, linked == 0 ? "Link a device" : "Link another device", 20, R.color.text, true);
            if (address == null) {
                text(c, "Connect to Wi-Fi or turn on this phone's hotspot first.", 15, R.color.dim, false);
            } else {
                String url = "http://" + address + ":" + s.server.port() + "/#" + s.server.key;
                text(c, "On the same Wi-Fi, scan this with any phone, tablet or laptop. It then plays through whatever Bluetooth "
                        + "speaker it is connected to.", 14, R.color.dim, false);
                View code = new Code(this, Qr.encode(url));
                code.setContentDescription("Link code");
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(linked == 0 ? 220 : 150), dp(linked == 0 ? 220 : 150));
                lp.gravity = Gravity.CENTER_HORIZONTAL;
                lp.topMargin = dp(14);
                c.addView(code, lp);
                button(c, "Send link instead", false, v -> startActivity(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), null)));
            }
        }

        logs();
        button(page, "Stop sharing", false, v -> {
            boolean deaf = s.bt != null && s.bt.deaf;
            s.quit();
            if (deaf) restart();
            else if (Session.dark && !radio().isEnabled()) bluetooth(4);
        });
    }

    /** Everything about playing to more Bluetooth speakers than Android allows. */
    private void adapter(Session s) {
        android.hardware.usb.UsbDevice d = Usb.find(this);
        if (d == null) {
            if (radio() == null) return;
            LinearLayout c = card();
            text(c, "Several Bluetooth speakers", 20, R.color.text, true);
            String solo = !s.joining && !s.failed ? s.hint
                    : s.own != null && s.own.refused ? "This phone does not let Unison connect the last speaker. Do it in the Bluetooth settings below."
                    : s.joining ? "Connecting the last speaker…"
                    : "The last speaker did not answer. Turn it on, and disconnect it from other phones.";
            if (solo != null) text(c, solo, 14, R.color.text, true);
            if (s.failed) button(c, "Try again", true, v -> s.join());
            if (s.bt == null) {
                text(c, "Play to all speakers paired with this phone. Android's own Bluetooth goes off meanwhile, so watches, "
                        + "earbuds and calls disconnect from it.", 14, R.color.dim, false);
                if (s.greeting) text(c, s.found().isEmpty() ? "Looking for your speakers…" : "Looking for your speakers… Found " + s.found() + ".", 14, R.color.text, true);
                else if (!s.joining) button(c, "Use my paired speakers", true, v -> several());
                worn(c);
            } else {
                text(c, s.trouble() != null ? s.trouble() : s.bt.deaf ? "Android's own Bluetooth plays to one of the speakers, and Unison to the others."
                        : s.bt.ready ? "Android's own Bluetooth is off while Unison uses it." : "Getting ready…",
                        14, R.color.dim, false);
                if (s.bt.deaf) button(c, "Connect all speakers again", false, v -> several());
                button(c, "Back to normal Bluetooth", false, v -> {
                    boolean deaf = s.bt != null && s.bt.deaf;
                    s.normal();
                    if (deaf) restart();
                    else if (radio().isEnabled()) redraw();
                    else bluetooth(4);
                });
            }
            return;
        }
        if (s.bt != null && s.bt.ready && s.bt.sinks.size() >= Bt.MAX) return;
        LinearLayout c = card();
        text(c, s.trouble() != null ? "Bluetooth adapter" : "Add a Bluetooth speaker", 20, R.color.text, true);
        if (!Usb.allowed(this, d)) {
            button(c, "Use the plugged-in adapter", true, v -> Usb.ask(this, d));
        } else if (s.bt == null || !s.bt.ready) {
            text(c, s.trouble() != null ? s.trouble() : "Starting the adapter…", 14, R.color.dim, false);
        } else {
            text(c, "Put the speaker in pairing mode, and disconnect it from this phone's own Bluetooth.", 14, R.color.dim, false);
            for (Bt.Sink k : s.bt.found) if (!k.name.isEmpty()) button(c, k.name, true, v -> s.bt.add(k));
            if (s.bt.scanning) text(c, "Searching…", 14, R.color.dim, false);
            else button(c, "Search", false, v -> s.bt.scan());
        }
    }

    private void joined(Session s) {
        text(page, "Playing from", 16, R.color.dim, false);
        text(page, s.host, 34, R.color.text, true);
        text(page, s.state.equals("ok") ? "Connected. You can turn the screen off."
                : s.state.equals("wait") ? "Tap Allow on the other phone." : "Connecting…", 16, R.color.dim, false);
        LinearLayout c = card();
        text(c, "Volume", 18, R.color.text, true);
        slider(c, "this device", () -> s.volume, s::volume);
        button(c, "Bluetooth settings", false, v -> startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)));
        logs();
        button(page, "Stop", false, v -> s.quit());
    }

    // ---- Pieces ----

    private interface Get {
        int get();
    }

    private interface Set {
        void set(int v);
    }

    static int dp(int v) {
        return Math.round(v * android.content.res.Resources.getSystem().getDisplayMetrics().density);
    }

    static TextView text(ViewGroup parent, String s, int size, int color, boolean bold) {
        TextView t = new TextView(parent.getContext());
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(parent.getContext().getColor(color));
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(3), 0, dp(3));
        parent.addView(t);
        return t;
    }

    private static GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(14), dp(18), dp(14));
        c.setBackground(shape(getColor(R.color.card), 22));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(14);
        page.addView(c, lp);
        return c;
    }

    private LinearLayout row(ViewGroup parent) {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(r, new LinearLayout.LayoutParams(-1, -2));
        return r;
    }

    private static Button press(ViewGroup parent, String label, boolean filled, View.OnClickListener l) {
        Context c = parent.getContext();
        int ink = c.getColor(R.color.ink);
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        b.setTextColor(filled ? c.getColor(R.color.card) : ink);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33888888),
                shape(filled ? ink : ink & 0xffffff | 0x1f000000, 24), null));
        b.setOnClickListener(l);
        parent.addView(b);
        return b;
    }

    static void button(LinearLayout parent, String label, boolean filled, View.OnClickListener l) {
        Button b = press(parent, label, filled, l);
        b.setTextSize(16);
        boolean across = parent.getOrientation() == LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(across ? 0 : -1, dp(50), across ? 1 : 0);
        lp.topMargin = dp(12);
        if (across && parent.getChildCount() > 1) lp.leftMargin = dp(10);
        b.setLayoutParams(lp);
    }

    private void small(LinearLayout parent, String label, String description, View.OnClickListener l) {
        Button b = press(parent, label, false, l);
        b.setContentDescription(description);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(48), dp(48)));
    }

    private void slider(LinearLayout parent, String name, Get get, Set set) {
        SeekBar bar = new SeekBar(this);
        bar.setMax(100);
        bar.setContentDescription("Volume of " + name);
        bar.setPadding(dp(14), dp(14), dp(14), dp(14));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int v, boolean user) {
                if (user) set.set(v);
            }

            @Override public void onStartTrackingTouch(SeekBar b) {}
            @Override public void onStopTrackingTouch(SeekBar b) {}
        });
        live.add(() -> {
            if (!bar.isPressed()) bar.setProgress(get.get());
        });
        parent.addView(bar, new LinearLayout.LayoutParams(-1, dp(48)));
    }

    /** Speakers often hide some of their delay, so each device can be nudged by ear. */
    private void trim(LinearLayout parent, String name, Get get, Set set) {
        LinearLayout r = row(parent);
        small(r, "−", name + " earlier", v -> set.set(get.get() - 10));
        TextView t = text(r, "", 13, R.color.dim, false);
        t.setGravity(Gravity.CENTER);
        t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        small(r, "+", name + " later", v -> set.set(get.get() + 10));
        live.add(() -> {
            int ms = get.get();
            t.setText(ms == 0 ? "Echo? Nudge the timing" : Math.abs(ms) + " ms " + (ms < 0 ? "earlier" : "later"));
        });
    }

    private static final class Code extends View {
        private final boolean[][] dark;
        private final Paint paint = new Paint();

        Code(Context c, boolean[][] dark) {
            super(c);
            this.dark = dark;
        }

        @Override protected void onDraw(Canvas canvas) {
            // Scanners need a light background and a four module margin, in dark mode too.
            canvas.drawColor(Color.WHITE);
            float m = getWidth() / (dark.length + 8f);
            for (int y = 0; y < dark.length; y++)
                for (int x = 0; x < dark.length; x++)
                    if (dark[y][x]) canvas.drawRect((x + 4) * m, (y + 4) * m, (x + 5) * m + .5f, (y + 5) * m + .5f, paint);
        }
    }
}
