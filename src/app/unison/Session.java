package unison;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.audiofx.*;
import android.media.projection.*;
import android.net.nsd.*;
import android.net.wifi.WifiManager;
import android.os.*;
import android.provider.Settings;
import java.io.*;
import java.net.*;
import java.util.*;

/** Runs while music is shared from this phone, or while this phone plays for another. */
public final class Session extends Service {
    static final String SERVICE = "_unison._tcp";

    /** The running session, and who to tell when it changes. Main thread only. */
    static Session now;
    static Runnable screen;
    /** Why the last session ended by itself, or null. */
    static String ended;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean queued;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    // Sharing
    Server server;
    final Map<Integer, Local> locals = new TreeMap<>();
    private MediaProjection projection;
    private volatile AudioRecord record;
    private volatile Player[] players = {};
    private final Map<Integer, Muted> muted = new java.util.concurrent.ConcurrentHashMap<>();
    private BroadcastReceiver sessions;
    private AudioDeviceCallback devices;
    private NsdManager.RegistrationListener advert;
    private volatile double heardAt;
    private double silentSince = Ws.now(), unmutedSince;
    boolean blocked;
    private static final int BATCH = 24;
    private boolean finding;

    // Joining
    Client client;
    Player player;
    String host, state = "connecting";
    int volume = 80;
    private AudioFocusRequest focus;

    /** One output of this phone. */
    static final class Local {
        AudioDeviceInfo device;
        String name;
        boolean on;
        int volume = 80, trim;
        Player player;
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String action = i == null ? "" : String.valueOf(i.getAction());
        boolean fresh = now == null;
        if (action.equals("share") && fresh) {
            now = this;
            foreground("Sharing this phone's music",
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            share(i.getParcelableExtra("consent"));
        } else if (action.equals("join") && fresh) {
            now = this;
            foreground("Playing from " + i.getStringExtra("name"),
                    Build.VERSION.SDK_INT < 29 ? 0 : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            join(i.getStringExtra("host"), i.getIntExtra("port", 0), i.getStringExtra("key"), i.getStringExtra("name"));
        } else if (action.equals("stop") || fresh) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void foreground(String text, int type) {
        ended = null;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("on", "Playing", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, Main.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 0, new Intent(this, Session.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "on").setSmallIcon(R.drawable.waves).setContentTitle(text)
                .setContentIntent(open).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
        if (type == 0) startForeground(1, n);
        else startForeground(1, n, type);
        wake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "unison:play");
        wake.acquire();
        wifi = getApplicationContext().getSystemService(WifiManager.class).createWifiLock(
                Build.VERSION.SDK_INT >= 34 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF, "unison");
        wifi.acquire();
        main.post(this::tick);
    }

    /** Once a second: status that nothing announces. */
    private void tick() {
        if (now != this) return;
        if (client != null && !Double.isNaN(player.error)) {
            double e = Math.round(player.error * 10) / 10.0;
            Client c = client;
            Server.thread("say", () -> c.say("e " + e));
        }
        if (server != null) watch();
        changed();
        main.postDelayed(this::tick, 1000);
    }

    /** Refreshes the screen soon. Safe from any thread. */
    private void changed() {
        main.post(() -> {
            if (queued) return;
            queued = true;
            main.postDelayed(() -> {
                queued = false;
                if (screen != null) screen.run();
            }, 30);
        });
    }

    private void fail(String why) {
        ended = why;
        stopSelf();
    }

    // ---- Sharing ----

    private void share(Intent consent) {
        try {
            server = new Server(Server.PORT, key(this), page(), this::changed);
        } catch (IOException busy) {
            try {
                server = new Server(0, key(this), page(), this::changed);
            } catch (IOException e) {
                fail("Could not open a network port.");
                return;
            }
        }
        AudioManager am = getSystemService(AudioManager.class);
        try {
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, consent);
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    fail("Android ended the sharing. Tap Share to start again.");
                }
            }, main);
            AudioRecord r = new AudioRecord.Builder()
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(48000)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                    .setBufferSizeInBytes(48 * 4 * 200)
                    .setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
                    .build();
            record = r;
            r.startRecording();
            Thread t = new Thread(() -> capture(r), "capture");
            t.setPriority(Thread.MAX_PRIORITY);
            t.start();
        } catch (RuntimeException e) {
            fail("Android refused to share the sound.");
            return;
        }

        // Music apps announce their audio session so equalisers can attach. Attaching a mute instead
        // silences the original, which cannot be delayed, while the capture still hears it.
        sessions = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                int id = i.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
                if (id <= 0) return;
                if (AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION.equals(i.getAction())) unmute(id);
                else mute(id);
                watch();
            }
        };
        IntentFilter f = new IntentFilter(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        f.addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(sessions, f, RECEIVER_EXPORTED);
        else registerReceiver(sessions, f);

        devices = new AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(AudioDeviceInfo[] d) {
                outputs();
            }

            @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] d) {
                outputs();
            }
        };
        am.registerAudioDeviceCallback(devices, main);

        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name(this));
        info.setServiceType(SERVICE);
        info.setPort(server.port());
        advert = new NsdManager.RegistrationListener() {
            @Override public void onRegistrationFailed(NsdServiceInfo i, int e) {}
            @Override public void onUnregistrationFailed(NsdServiceInfo i, int e) {}
            @Override public void onServiceRegistered(NsdServiceInfo i) {}
            @Override public void onServiceUnregistered(NsdServiceInfo i) {}
        };
        getSystemService(NsdManager.class).registerService(info, NsdManager.PROTOCOL_DNS_SD, advert);
    }

    private void capture(AudioRecord r) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO);
        Player.Stamp stamp = new Player.Stamp();
        while (record == r) {
            short[] pcm = new short[Player.FRAMES * 2];
            int n = r.read(pcm, 0, pcm.length);
            if (n != pcm.length) {
                if (record == r) main.post(() -> fail("The sound capture stopped. Tap Share to start again."));
                return;
            }
            double when = stamp.of(Player.FRAMES, Ws.now()) + 700;
            for (short s : pcm) {
                if (s != 0) {
                    heardAt = Ws.now();
                    break;
                }
            }
            server.send(pcm, Player.FRAMES, when);
            for (Player p : players) p.offer(pcm, when);
        }
    }

    private void mute(int id) {
        if (muted.containsKey(id)) return;
        try {
            muted.put(id, new Muted(id));
            unmutedSince = Ws.now();
        } catch (RuntimeException e) {
            // Not supported here. The phone then plays the original directly.
        }
    }

    /** Silences one session, and listens to what it would have played. */
    private static final class Muted {
        final Visualizer ear;
        final DynamicsProcessing gain;

        Muted(int id) {
            ear = listen(id);
            try {
                gain = new DynamicsProcessing(Integer.MAX_VALUE, id, null);
                gain.setInputGainAllChannelsTo(-200);
                gain.setEnabled(true);
            } catch (RuntimeException e) {
                ear.release();
                throw e;
            }
        }

        void release() {
            gain.release();
            ear.release();
        }
    }

    private static Visualizer listen(int id) {
        Visualizer v = new Visualizer(id);
        v.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS);
        v.setEnabled(true);
        return v;
    }

    /** Whether a session is making sound (louder than -70 dB). */
    private static boolean loud(Visualizer v) {
        Visualizer.MeasurementPeakRms m = new Visualizer.MeasurementPeakRms();
        try {
            return v.getMeasurementPeakRms(m) == Visualizer.SUCCESS && m.mPeak > -7000;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Finds the session that is playing when no app announced one, by listening to recent sessions.
     * Session ids come from a counter, so the newest are just below the next id.
     */
    private void find() {
        int top = getSystemService(AudioManager.class).generateAudioSessionId(), found = 0;
        for (int start = top - 8; found == 0 && start > Math.max(0, top - 8 * 2000) && now == this; start -= 8 * BATCH) {
            Visualizer[] ears = new Visualizer[BATCH];
            for (int i = 0; i < BATCH && start - 8 * i > 0; i++) {
                try {
                    if (!muted.containsKey(start - 8 * i) && !Speaker.SESSIONS.contains(start - 8 * i)) ears[i] = listen(start - 8 * i);
                } catch (RuntimeException e) {
                    // Not a session we may listen to.
                }
            }
            SystemClock.sleep(80);
            for (int i = 0; i < BATCH; i++) {
                if (ears[i] == null) continue;
                if (loud(ears[i])) found = start - 8 * i;
                ears[i].release();
            }
        }
        int id = found;
        main.post(() -> {
            if (now != this) return;
            finding = false;
            if (id == 0) return;
            // The music moved to another app, so the old mutes are no longer needed.
            for (Integer old : new ArrayList<>(muted.keySet())) unmute(old);
            mute(id);
            watch();
        });
    }

    private void unmute(int id) {
        Muted e = muted.remove(id);
        if (e != null) e.release();
    }

    /** True while this phone's own sound goes through Unison, so it can be delayed and mixed. */
    boolean synced() {
        return !muted.isEmpty();
    }

    /** True if sound arrived in the last few seconds. */
    boolean hearing() {
        return Ws.now() - heardAt < 3000;
    }

    /** Notices apps that forbid capture: they play, yet only silence arrives. */
    private void watch() {
        int others = 0;
        for (AudioPlaybackConfiguration c : getSystemService(AudioManager.class).getActivePlaybackConfigurations()) {
            if (c.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA) others++;
        }
        for (Local l : locals.values()) if (l.player != null) others--;
        if (hearing() || others <= 0) silentSince = Ws.now();
        boolean was = blocked;
        blocked = others > 0 && Ws.now() - silentSince > 8000;
        if (blocked && !was) {
            // Give the phone its sound back rather than leaving everything silent.
            for (Integer id : new ArrayList<>(muted.keySet())) unmute(id);
        }
        for (Muted m : muted.values()) if (loud(m.ear)) unmutedSince = Ws.now();
        // Sound that comes from none of the muted sessions means another app took over.
        if (Ws.now() - heardAt < 300 && Ws.now() - unmutedSince > (synced() ? 3000 : 0) && !finding) {
            finding = true;
            Server.thread("find", this::find);
        }
        outputs();
    }

    /** Matches the players to the outputs that exist and are switched on. */
    void outputs() {
        if (server == null) return;
        Map<Integer, AudioDeviceInfo> found = new HashMap<>();
        Map<String, Boolean> names = new HashMap<>();
        int best = 0, rank = -1;
        for (AudioDeviceInfo d : getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            int r = rank(d.getType());
            if (r < 0 || names.put(d.getType() + "/" + d.getProductName(), true) != null) continue;
            found.put(d.getId(), d);
            if (r > rank) {
                rank = r;
                best = d.getId();
            }
        }
        boolean lost = false;
        for (Iterator<Local> i = locals.values().iterator(); i.hasNext(); ) {
            Local l = i.next();
            if (found.containsKey(l.device.getId())) continue;
            if (l.player != null) l.player.close();
            i.remove();
            lost |= l.on;
        }
        // A newly connected output takes over, as it would without Unison.
        if (best != 0 && !locals.containsKey(best)) for (Local l : locals.values()) l.on = false;
        for (AudioDeviceInfo d : found.values()) {
            if (locals.containsKey(d.getId())) continue;
            Local l = new Local();
            l.device = d;
            l.name = d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ? "This phone's speaker" : String.valueOf(d.getProductName());
            l.on = d.getId() == best;
            locals.put(d.getId(), l);
        }
        boolean any = false;
        for (Local l : locals.values()) any |= l.on;
        // Fall back when a speaker disconnects, but respect all outputs being switched off by hand.
        if (!any && lost && locals.containsKey(best)) locals.get(best).on = true;
        List<Player> active = new ArrayList<>();
        for (Local l : locals.values()) {
            boolean want = l.on && synced();
            if (want && l.player == null) {
                l.player = new Player(new Speaker(l.device));
                l.player.volume(l.volume);
                l.player.trim(l.trim);
                l.player.start();
            } else if (!want && l.player != null) {
                l.player.close();
                l.player = null;
            }
            if (l.player != null) active.add(l.player);
        }
        players = active.toArray(new Player[0]);
        changed();
    }

    /** Which output the system would pick, highest first. Below zero is not for music. */
    private static int rank(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return 0;
            case AudioDeviceInfo.TYPE_HDMI: return 1;
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL: return 2;
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return 3;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET: return 4;
            case AudioDeviceInfo.TYPE_HEARING_AID:
            case 26: // BLE headset
            case 27: // BLE speaker
            case 30: // BLE broadcast
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return 5;
            default: return -1;
        }
    }

    /** The address other devices use, or null when there is no local network. */
    String address() {
        String best = null;
        int rank = 0;
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint()) continue;
                String name = n.getName();
                int r = name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") ? 3
                        : name.startsWith("eth") || name.startsWith("rndis") ? 2 : name.startsWith("rmnet") ? 0 : 1;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (r > rank && a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        rank = r;
                        best = a.getHostAddress();
                    }
                }
            }
        } catch (SocketException e) {
            // Treated as no network.
        }
        return best;
    }

    // ---- Joining ----

    private void join(String address, int port, String key, String name) {
        host = name;
        player = new Player(new Speaker(null));
        player.volume(volume);
        player.start();
        AudioManager am = getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS) fail("Another app started playing here.");
                    else if (now == this) player.volume(change > 0 ? volume : 0);
                }, main).build();
        am.requestAudioFocus(focus);
        client = new Client(address, port, key, name(this), new Client.Events() {
            @Override public void state(String s) {
                main.post(() -> {
                    if (now != Session.this) return;
                    state = s;
                    if (s.equals("full")) fail("Five devices are already linked.");
                    if (s.equals("no")) fail("The other phone removed this device.");
                    changed();
                });
            }

            @Override public void volume(int v) {
                main.post(() -> {
                    volume = v;
                    player.volume(v);
                    changed();
                });
            }

            @Override public void trim(int ms) {
                player.trim(ms);
            }

            @Override public void audio(short[] pcm, double when) {
                player.offer(pcm, when);
            }
        });
        client.start();
    }

    /** Volume changed on this device. */
    void volume(int v) {
        volume = v;
        player.volume(v);
        Client c = client;
        Server.thread("say", () -> c.say("v " + v));
    }

    @Override public void onDestroy() {
        if (now == this) now = null;
        main.removeCallbacksAndMessages(null);
        AudioRecord r = record;
        record = null;
        if (r != null) {
            r.stop();
            r.release();
        }
        if (projection != null) projection.stop();
        if (sessions != null) unregisterReceiver(sessions);
        if (devices != null) getSystemService(AudioManager.class).unregisterAudioDeviceCallback(devices);
        if (advert != null) {
            try {
                getSystemService(NsdManager.class).unregisterService(advert);
            } catch (IllegalArgumentException e) {
                // Registration never completed.
            }
        }
        for (Player p : players) p.close();
        for (Muted e : muted.values()) e.release();
        if (server != null) {
            Server s = server;
            Server.thread("close", s::close);
        }
        if (client != null) {
            Client c = client;
            Server.thread("close", c::close);
        }
        if (player != null) player.close();
        if (focus != null) getSystemService(AudioManager.class).abandonAudioFocusRequest(focus);
        if (wake != null) wake.release();
        if (wifi != null) wifi.release();
        if (screen != null) screen.run();
    }

    private byte[] page() throws IOException {
        try (InputStream in = getAssets().open("index.html")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    /** Kept between runs so linked devices can come back by themselves. */
    static String key(Context c) {
        SharedPreferences p = c.getSharedPreferences("unison", MODE_PRIVATE);
        String key = p.getString("key", null);
        if (key == null) {
            Random r = new java.security.SecureRandom();
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 10; i++) s.append("abcdefghijkmnpqrstuvwxyz23456789".charAt(r.nextInt(32)));
            key = s.toString();
            p.edit().putString("key", key).apply();
        }
        return key;
    }

    static String name(Context c) {
        String n = Build.VERSION.SDK_INT >= 25 ? Settings.Global.getString(c.getContentResolver(), "device_name") : null;
        return n == null || n.isEmpty() ? Build.MODEL : n;
    }
}
