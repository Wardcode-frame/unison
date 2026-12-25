package unison;

import android.app.*;
import android.bluetooth.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.audiofx.*;
import android.media.projection.*;
import android.net.nsd.*;
import android.net.wifi.WifiManager;
import android.os.*;
import android.provider.Settings;
import android.view.KeyEvent;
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
    private boolean queued, quitting;
    private int ticks;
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
    private double findAt, findWait;
    /** Whether Bluetooth went off for Unison, so that the start screen can offer to turn it on again. */
    static boolean dark;
    private BroadcastReceiver back;
    /** What the screen should ask Android for next, or 0. */
    static final int OFF = 2, ON = 5, SCANNING = 6;
    int asking;
    /** Whether speakers are being got ready, until Bluetooth is off. */
    boolean greeting;
    /** Whether Bluetooth is about to come on for a speaker that only Android can play to, and whether that was offered. */
    boolean mixing;
    private boolean offered;
    /** Whether Android is connecting that speaker, and whether it could not. */
    boolean joining, failed;
    /** That speaker, and the same while Bluetooth is not on yet. */
    private String solo, next;
    volatile Own own;
    /** Why it did not start, for the user, or null. */
    String hint;
    /** The paired speakers, noted before Bluetooth goes off and they can no longer be listed. */
    private String speakers;
    /** Whether it is not certain that only Android can play to {@link #solo}. */
    private boolean guess;
    /** Whether to press play once a speaker is there, because the music app was playing. */
    private boolean resume;
    /** What {@link #replay} is about to do, or null. It outlasts this session. */
    private Runnable replays;
    /** Whether Android keeps the radio awake for Unison, and no {@link Phone} is there yet to end that. */
    private boolean held;
    /** How many still have to let go of the radio, and whether to start when they have. */
    private int leaving;
    private boolean again;
    /** The adapter for more Bluetooth speakers, or null while none is plugged in and allowed. */
    Bt bt;
    private String plugged, refused;
    private boolean searched;
    /** Keys in {@link #locals} from here on are speakers on the adapter, so they come last. */
    private static final int SINKS = 1 << 30;
    private int sinks;

    // Joining
    Client client;
    Player player;
    String host, state = "connecting";
    int volume = 80;
    private AudioFocusRequest focus;

    /** One output of this phone: its own, or a speaker on the adapter. */
    static final class Local {
        AudioDeviceInfo device;
        Bt.Sink sink;
        String name;
        /** {@code chosen} means switched on by hand, so a new connection must not switch it off. */
        boolean on, chosen;
        int volume = 80, trim;
        Player player;
        Speaker speaker;

        boolean ready() {
            return sink == null || sink.state == Bt.State.READY;
        }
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
            quit();
        }
        return START_NOT_STICKY;
    }

    private void foreground(String text, int type) {
        Log.add(text);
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
        if (server != null) {
            adapter();
            watch();
            log();
            if (bt != null && bt.deaf && own != null && !joining) {
                boolean there = own.state(solo) == BluetoothProfile.STATE_CONNECTED;
                if (there == failed) Log.add("Android's speaker: " + there);
                failed = !there;
            }
        }
        changed();
        main.postDelayed(this::tick, 1000);
    }

    /** Notes what is new, and every ten seconds how the speakers do. */
    private void log() {
        BluetoothAdapter radio = radio(this);
        Log.turn("Android's Bluetooth", radio != null && radio.isEnabled() ? "on" : "off");
        Log.turn("Hears music", hearing());
        Log.turn("Music app muted", synced());
        Log.turn("Music app forbids capture", blocked);
        StringBuilder b = new StringBuilder();
        for (Local l : locals.values()) b.append(l.name).append(l.player != null ? " (plays) " : l.on ? " (waits) " : " (off) ");
        Log.turn("Outputs", b);
        Log.turn("Linked devices", server.peers().size());
        if (bt != null && ticks++ % 10 == 0) bt.status();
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
        if (quitting) return;
        Log.add("Stopped: " + why);
        ended = why;
        stopSelf();
    }

    /** Stops because the user asked. Android then ends the capture too, which needs no explaining. */
    void quit() {
        quitting = true;
        Log.add("Stopped by hand");
        stopSelf();
    }

    // ---- Sharing ----

    private void share(Intent consent) {
        try {
            server = new Server(Server.PORT, secret(this, "key"), page(), this::changed);
        } catch (IOException busy) {
            try {
                server = new Server(0, secret(this, "key"), page(), this::changed);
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

    /** Why the adapter cannot be used, or null. */
    String trouble() {
        return bt == null ? refused : bt.problem;
    }

    /** The phone's Bluetooth, or null. Always the same object, see {@link Phone#awake}. */
    static BluetoothAdapter radio(Context c) {
        BluetoothManager m = c.getApplicationContext().getSystemService(BluetoothManager.class);
        return m == null ? null : m.getAdapter();
    }

    /** Plays to every paired speaker, which takes switching Android's own Bluetooth off. */
    void start() {
        if (greeting) return;
        boolean music = resume || hearing() || replays != null;
        main.removeCallbacks(replays);
        replays = null;
        if (bt instanceof Phone) normal();
        else cancel();
        resume = music;
        greeting = true;
        // The last one would otherwise let go of the radio for this one too.
        if (leaving > 0) again = true;
        else ready();
        changed();
    }

    private void ready() {
        BluetoothAdapter radio = radio(this);
        speakers = radio.isEnabled() ? Phone.paired(radio) : "";
        if (speakers.isEmpty()) {
            cancel();
            say("Pair your speakers in the Bluetooth settings first.");
            return;
        }
        Boolean awake = Phone.awake(radio, true);
        Log.add("Several speakers: " + speakers.split("\n").length + " paired, awake: " + awake);
        if (awake == null) {
            unable();
        } else if (!awake) {
            cancel();
            say("Turn on Bluetooth scanning, then come back and try again.");
            asking = SCANNING;
            changed();
        } else {
            held = true;
            greet();
        }
    }

    void unable() {
        cancel();
        say("This phone does not allow that. A USB Bluetooth adapter can play to several speakers.");
    }

    /**
     * Finds out who is there, and which of them only Android can play to, while its Bluetooth is still on. Calling a
     * speaker that is switched off takes the radio five seconds, which would be missing once the others play.
     */
    private void greet() {
        BluetoothAdapter radio = radio(this);
        Set<String> played = kept("played"), known = kept("plain");
        List<String> all = new ArrayList<>();
        for (String line : speakers.split("\n")) all.add(line.split(" ")[0]);
        // Android comes back to the one it connected to last.
        all.sort(Comparator.comparing(known::contains));
        own = new Own(this, radio, all, all.size() * 6000 + 3000, true, this::ours, probe -> {
            Map<String, Boolean> there = probe.answers;
            List<String> maybe = new ArrayList<>(all);
            maybe.removeIf(address -> Boolean.FALSE.equals(there.get(address)));
            if (maybe.size() < 2 || !radio.isEnabled()) {
                String names = found();
                cancel();
                say((names.isEmpty() ? "None of your speakers" : "Only " + names) + " answered. Turn on the others, disconnect them from other phones, and try again.");
                return;
            }
            Server.thread("kinds", () -> {
                Map<String, Integer> plain = new HashMap<>();
                for (String address : maybe) {
                    if (own != probe) return;
                    int likely = known.contains(address) ? 1 : 0;
                    if (there.containsKey(address) && !played.contains(address) && Phone.plain(Own.device(radio, address))) likely += 2;
                    if (likely > 0) plain.put(address, likely);
                }
                main.post(() -> {
                    if (own != probe || !greeting) return;
                    if (!radio.isEnabled()) {
                        cancel();
                        return;
                    }
                    if (!plain.isEmpty()) solo = Collections.max(plain.keySet(), Comparator.comparing(plain::get));
                    guess = solo != null && plain.get(solo) < 3;
                    // The one that Android played to last is also the one it comes back to by itself, so leave the others.
                    for (String address : maybe) if (solo != null && !address.equals(solo)) probe.leave(address);
                    asking = OFF;
                    changed();
                });
            });
        });
    }

    /** The speakers that answered so far, for the user, or nothing. */
    String found() {
        String names = "";
        if (greeting && own != null) for (String line : speakers.split("\n")) if (Boolean.TRUE.equals(own.answers.get(line.split(" ")[0]))) names += (names.isEmpty() ? "" : ", ") + line.split(" ", 3)[2];
        return names;
    }

    /** Forgets whatever was about to happen. */
    void cancel() {
        boolean looked = greeting && own != null;
        if (looked) own.restore();
        boolean paused = looked && resume && own.cut, alone = looked && own.alone();
        greeting = mixing = offered = joining = failed = again = resume = guess = false;
        asking = 0;
        solo = next = hint = null;
        if (own != null) own.close();
        own = null;
        if (held) Phone.awake(radio(this), false);
        held = false;
        if (paused) replay(alone);
        changed();
    }

    private void say(String what) {
        Log.add(what);
        hint = what;
        changed();
    }

    /** Bluetooth is being switched off, so play to the speakers through the phone's own radio. */
    void several() {
        dark = true;
        greeting = held = false;
        // Or someone paused it since. But music apps also pause when Android lets go of a speaker.
        resume &= hearing() || own != null && own.cut;
        if (own != null) own.close();
        // One that is switched off takes ten seconds to give up on, so begin with those that worked before.
        String[] order = speakers.split("\n");
        Set<String> played = kept("played");
        Arrays.sort(order, Comparator.comparing(line -> !played.contains(line.split(" ")[0])));
        Phone[] made = new Phone[1];
        bt = made[0] = new Phone(this, radio(this), String.join("\n", order), () -> main.post(() -> {
            if (quitting || bt != made[0]) return;
            learn();
            outputs();
            for (Bt.Sink s : bt.sinks) {
                // Music apps pause when Bluetooth goes off.
                if (!resume || s.state != Bt.State.READY) continue;
                resume = false;
                replay(false);
            }
        }));
        for (Bt.Sink s : bt.sinks) {
            // There is no need to try what cannot work.
            String address = Bt.hex(s.address);
            s.picky = address.equals(solo);
            s.absent = own != null && Boolean.FALSE.equals(own.answers.get(address));
            s.problem = s.picky ? Phone.PICKY : s.absent ? Phone.ABSENT : null;
            s.trusted = played.contains(address);
        }
        bt.pressed = this::pressed;
        if (back == null) {
            back = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) noisy();
                    if (own != null) own.keep();
                    int state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0);
                    if (state == 0) return; // Only about a speaker
                    if (state == BluetoothAdapter.STATE_ON && next != null) {
                        next = null;
                        join();
                    }
                    if (state == BluetoothAdapter.STATE_TURNING_OFF && joining && bt == null) cancel();
                    if (!(bt instanceof Phone) || state == BluetoothAdapter.STATE_OFF) return;
                    if (bt.deaf) {
                        if (state == BluetoothAdapter.STATE_TURNING_OFF) normal();
                    } else if (state == BluetoothAdapter.STATE_TURNING_ON && mixing) {
                        mixed();
                    } else if (state == BluetoothAdapter.STATE_TURNING_ON || state == BluetoothAdapter.STATE_ON) {
                        // Leave before Android's music service needs the channel.
                        normal();
                    }
                }
            };
            IntentFilter f = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            f.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            registerReceiver(back, f);
        }
        bt.start();
        outputs();
    }

    /** The speakers that turned out to need Android's own music service ("plain"), or that Unison did play to ("played"). */
    private Set<String> kept(String what) {
        return new HashSet<>(getSharedPreferences("unison", MODE_PRIVATE).getStringSet(what, Collections.emptySet()));
    }

    /** Remembers what was learnt about the speakers, and goes on once it is clear which of them are there. */
    private void learn() {
        Set<String> plain = kept("plain"), played = kept("played");
        Bt.Sink one = null;
        for (Bt.Sink s : bt.sinks) {
            String address = Bt.hex(s.address);
            if (s.picky && !s.hasty && !(guess && address.equals(solo))) plain.add(address);
            if (s.picky) played.remove(address);
            if (s.state == Bt.State.READY) plain.remove(address);
            if (s.state == Bt.State.READY) played.add(address);
            // Rather the one that is known to be there.
            if (s.picky && (one == null || address.equals(solo))) one = s;
        }
        if (!plain.equals(kept("plain")) || !played.equals(kept("played"))) {
            getSharedPreferences("unison", MODE_PRIVATE).edit().putStringSet("plain", plain).putStringSet("played", played).apply();
        }
        if (one == null || bt.deaf || offered || busy()) return;
        boolean any = false, other = false;
        for (Bt.Sink s : bt.sinks) {
            any |= s.state == Bt.State.READY;
            other |= s.picky && s != one;
        }
        for (Bt.Sink s : bt.sinks) {
            if (!s.picky || !s.hasty || any && !other) continue;
            // Android can only play to one of them, or nobody else is there. So it is worth a longer try.
            bt.connect(s);
            return;
        }
        if (guess && (other || !any)) {
            // Then it may have been the wrong one, so try it too.
            guess = false;
            bt.connect(one);
        } else {
            mix(one);
        }
    }

    /** Whether a speaker may still turn out to be there. */
    boolean busy() {
        for (Bt.Sink s : bt.sinks) if (s.state == Bt.State.CONNECTING && !s.absent) return true;
        return !bt.ready;
    }

    /**
     * Gets ready for Android's Bluetooth to come back on, for a speaker that only it can play to. The others go on
     * playing then, but no longer hear questions, so all of them have to be started before.
     */
    void mix(Bt.Sink one) {
        if (mixing || busy()) return;
        offered = mixing = true;
        solo = Bt.hex(one.address);
        outputs();
        Bt b = bt;
        Server.thread("mix", () -> {
            boolean all = b.begin();
            if (all) ((Phone) b).hold();
            main.post(() -> {
                if (now != this || bt != b || !mixing) return;
                if (all) {
                    asking = ON;
                    changed();
                } else {
                    Log.add("Not all start");
                    calm();
                }
            });
        });
    }

    /** Leaves it at the speakers that play now. */
    void calm() {
        mixing = false;
        asking = 0;
        if (bt != null) bt.soon = false;
        outputs();
    }

    /** Android's Bluetooth is coming on. */
    private void mixed() {
        Log.add("Android joins in");
        boolean any = false, music = resume || hearing();
        for (Bt.Sink s : bt.sinks) any |= s.state == Bt.State.READY && s.streaming;
        String one = solo;
        if (any) {
            bt.deaf = true; // First, or some would be stopped
            Server.thread("follow", ((Phone) bt)::follow); // Whoever came back since
            calm();
            // None of these can connect any more.
            for (Bt.Sink s : bt.sinks) if (s.state != Bt.State.READY || !s.streaming) bt.remove(s);
            outputs();
        } else {
            normal();
        }
        solo = next = one;
        resume = music;
        joining = true;
    }

    /** Has Android play to its speaker too. */
    void join() {
        if (solo == null) return;
        joining = true;
        failed = false;
        if (own != null) own.close();
        // Calling a speaker that is off holds up the music of the others.
        own = new Own(this, radio(this), Collections.singleton(solo), bt == null ? 45000 : 30000, false, this::ours, keeper -> {
            boolean ok = keeper.answers.containsValue(true);
            if (bt == null) keeper.close();
            joining = false;
            failed = !ok;
            Log.add("Android's speaker: " + ok);
            changed();
            // Music apps may pause when Bluetooth goes off or comes on.
            main.postDelayed(() -> {
                if (own != keeper) return;
                if (resume && !hearing() && plays()) play();
                resume = false;
            }, 3000);
        });
        changed();
    }

    /** The speakers that Unison plays to, so that Android has to stay away from them. */
    private List<String> ours() {
        List<String> all = new ArrayList<>();
        if (bt != null) for (Bt.Sink s : bt.sinks) if (s.state == Bt.State.READY) all.add(Bt.hex(s.address));
        return all;
    }

    /**
     * Android's speaker went away and music apps pause, but the others are still there. Only presses play if the music
     * was playing until then and stops at that very moment, or it would undo what someone did by hand.
     */
    private void noisy() {
        double at = Ws.now();
        Bt b = bt;
        if (b == null || !b.deaf || at - heardAt > 300) return;
        main.postDelayed(() -> {
            if (now == this && bt == b && plays() && synced() && heardAt < at + 1000) play();
        }, 1500);
    }

    /** Whether a Bluetooth speaker is there, Android's or our own, so that music would not come out of the phone. */
    private boolean plays() {
        boolean any = false;
        for (Local l : locals.values()) any |= l.sink != null && l.on && l.ready();
        for (AudioDeviceInfo d : getSystemService(AudioManager.class).getDevices(AudioManager.GET_DEVICES_OUTPUTS)) any |= rank(d.getType()) == 5;
        return any;
    }

    /** Presses play unless the music goes on by itself. It takes a moment to show whether it did pause, or to connect. */
    private void replay(boolean anywhere) {
        Bt b = bt;
        replays = () -> {
            replays = null;
            if ((now == this || now == null) && bt == b && !hearing() && (anywhere || plays())) play();
        };
        main.postDelayed(replays, 5000);
    }

    /** Presses play in the music app. */
    private void play() {
        press(KeyEvent.KEYCODE_MEDIA_PLAY);
    }

    private void press(int key) {
        Log.add("Tells the music app: " + KeyEvent.keyCodeToString(key));
        AudioManager am = getSystemService(AudioManager.class);
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
    }

    /** Someone pressed a button on a speaker. */
    private void pressed(int key) {
        main.post(() -> press(key == Bt.NEXT ? KeyEvent.KEYCODE_MEDIA_NEXT : key == Bt.PREVIOUS ? KeyEvent.KEYCODE_MEDIA_PREVIOUS
                // The speaker goes on playing silence, so with a single button it always says "pause".
                : key == Bt.PLAY || !hearing() ? KeyEvent.KEYCODE_MEDIA_PLAY : KeyEvent.KEYCODE_MEDIA_PAUSE));
    }

    /** Leaves the phone's Bluetooth to Android again. */
    void normal() {
        if (!(bt instanceof Phone)) return;
        Log.add("Back to Android");
        cancel();
        leaving++;
        ((Phone) bt).left = () -> main.post(() -> {
            if (--leaving > 0 || !again) return;
            again = false;
            ready();
        });
        bt.close();
        bt = null;
        outputs();
    }

    /** Starts using an adapter when one is plugged in, and stops when it is gone. */
    private void adapter() {
        android.hardware.usb.UsbDevice d = Usb.find(this);
        if (d != null && !Usb.allowed(this, d)) d = null;
        String name = d == null ? null : d.getDeviceName();
        if (Objects.equals(name, plugged)) return;
        plugged = name;
        cancel();
        if (bt != null) bt.close();
        bt = null;
        refused = null;
        if (d != null) {
            SharedPreferences p = getSharedPreferences("unison", MODE_PRIVATE);
            try {
                Usb usb = new Usb(this, d);
                Bt[] made = new Bt[1];
                made[0] = bt = new Bt(usb, p.getString("speakers", ""), () -> main.post(() -> {
                    if (bt == null || bt != made[0]) return;
                    String speakers = bt.save();
                    if (!speakers.equals(p.getString("speakers", ""))) p.edit().putString("speakers", speakers).apply();
                    // The first time, go straight to looking for speakers.
                    if (bt.ready && !searched && bt.sinks.isEmpty()) {
                        searched = true;
                        bt.scan();
                    }
                    outputs();
                }));
                bt.pressed = this::pressed;
                usb.read(bt);
                bt.start();
            } catch (IOException e) {
                refused = e.getMessage();
            }
        }
        outputs();
    }

    private void mute(int id) {
        // Never silence an app that cannot be captured: nothing would be heard anywhere.
        if (blocked || muted.containsKey(id)) return;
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
            DynamicsProcessing d = null;
            try {
                d = new DynamicsProcessing(Integer.MAX_VALUE, id, null);
                d.setInputGainAllChannelsTo(-200);
                // Without this check a phone that refuses would play the original and the delayed copy.
                if (d.setEnabled(true) != AudioEffect.SUCCESS || !d.hasControl() || !d.getEnabled()) {
                    throw new IllegalStateException("cannot mute");
                }
            } catch (RuntimeException e) {
                if (d != null) d.release();
                ear.release();
                throw e;
            }
            gain = d;
        }

        void release() {
            gain.release();
            ear.release();
        }
    }

    private static Visualizer listen(int id) {
        Visualizer v = new Visualizer(id);
        v.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS);
        if (v.setEnabled(true) == Visualizer.SUCCESS) return v;
        v.release();
        throw new IllegalStateException("cannot listen");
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
     * Session ids come from a counter, so the newest are just below the next id. A wrong pick
     * corrects itself: {@link #watch} searches again when the music is not what was muted.
     */
    private void find() {
        int top = getSystemService(AudioManager.class).generateAudioSessionId();
        List<Integer> found = new ArrayList<>();
        for (int start = top - 8; found.isEmpty() && start > Math.max(0, top - 8 * 2000) && now == this; start -= 8 * BATCH) {
            Visualizer[] ears = new Visualizer[BATCH];
            for (int i = 0; i < BATCH && start - 8 * i > 0; i++) {
                try {
                    if (!muted.containsKey(start - 8 * i) && !Speaker.SESSIONS.contains(start - 8 * i)) ears[i] = listen(start - 8 * i);
                } catch (RuntimeException e) {
                    // Not a session we may listen to.
                }
            }
            SystemClock.sleep(80);
            boolean any = false;
            for (Visualizer v : ears) any |= v != null && loud(v);
            // Look twice, so a passing notification sound is not mistaken for music.
            if (any) SystemClock.sleep(700);
            for (int i = 0; i < BATCH; i++) {
                if (ears[i] == null) continue;
                if (any && loud(ears[i])) found.add(start - 8 * i);
                ears[i].release();
            }
        }
        main.post(() -> {
            if (now != this) return;
            finding = false;
            // Search less and less often while nothing turns up.
            findWait = found.isEmpty() ? Math.min(30000, findWait * 2 + 1000) : 0;
            findAt = Ws.now() + findWait;
            if (found.isEmpty()) return;
            // The music moved to another app, so the old mutes are no longer needed.
            for (Integer old : new ArrayList<>(muted.keySet())) unmute(old);
            for (int id : found) mute(id);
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
        for (Local l : locals.values()) if (l.player != null && l.sink == null) others--;
        if (hearing() || others <= 0) silentSince = Ws.now();
        blocked = others > 0 && Ws.now() - silentSince > 8000;
        if (blocked) {
            // Give the phone its sound back rather than leaving everything silent.
            for (Integer id : new ArrayList<>(muted.keySet())) unmute(id);
        }
        for (Muted m : muted.values()) if (loud(m.ear)) unmutedSince = Ws.now();
        // Sound that comes from none of the muted sessions means another app took over.
        if (Ws.now() - heardAt < 300 && Ws.now() - unmutedSince > (synced() ? 3000 : 0)
                && !finding && Ws.now() > findAt) {
            finding = true;
            Server.thread("find", this::find);
        }
        int playing = 0;
        for (Local l : locals.values()) if (l.player != null && l.sink == null) playing++;
        for (Local l : locals.values()) {
            // Android may not play on two outputs at once. Two copies on one speaker would sound awful.
            if (l.player == null || l.sink != null || playing < 2 || !l.speaker.astray()) continue;
            l.on = false;
            playing--;
            main.post(() -> android.widget.Toast.makeText(this, l.name + " cannot play at the same time on this phone.",
                    android.widget.Toast.LENGTH_LONG).show());
        }
        outputs();
    }

    /** Matches the players to the outputs that exist and are switched on. */
    void outputs() {
        if (quitting) return; // Nobody would stop them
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
            if (l.sink == null ? found.containsKey(l.device.getId()) : bt != null && bt.sinks.contains(l.sink)) continue;
            if (l.player != null) l.player.close();
            i.remove();
            lost |= l.on;
        }
        // A newly connected output takes over, as it would without Unison.
        if (best != 0 && !locals.containsKey(best)) for (Local l : locals.values()) l.on = l.chosen;
        for (AudioDeviceInfo d : found.values()) {
            if (locals.containsKey(d.getId())) continue;
            Local l = new Local();
            l.device = d;
            l.name = d.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ? "This phone's speaker" : String.valueOf(d.getProductName());
            l.on = d.getId() == best;
            locals.put(d.getId(), l);
        }
        if (bt != null) {
            for (Bt.Sink s : bt.sinks) {
                boolean known = false;
                for (Local l : locals.values()) known |= l.sink == s;
                if (known) continue;
                Local l = new Local();
                l.sink = s;
                l.name = s.name;
                // Whoever adds a speaker wants to hear it along with the others.
                l.on = l.chosen = true;
                locals.put(SINKS + sinks++, l);
            }
        }
        boolean any = false;
        for (Local l : locals.values()) any |= l.on;
        // Fall back when a speaker disconnects, but respect all outputs being switched off by hand.
        if (!any && lost && locals.containsKey(best)) locals.get(best).on = true;
        List<Player> active = new ArrayList<>();
        for (Local l : locals.values()) {
            // One that could not be started again goes on in silence.
            boolean on = l.sink != null && (mixing || bt.deaf);
            boolean want = (on || l.on && synced()) && l.ready();
            if (want && l.player == null) {
                l.speaker = l.sink == null ? new Speaker(l.device) : null;
                l.player = new Player(l.sink == null ? l.speaker : l.sink);
                l.player.trim(l.trim);
                l.player.start();
            } else if (!want && l.player != null) {
                l.player.close();
                l.player = null;
            }
            if (l.player == null) continue;
            l.player.volume(l.on && synced() ? l.volume : 0);
            active.add(l.player);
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
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return 5;
            case 30: return 6; // Audio sharing: every LE Audio device at once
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
        client = new Client(address, port, key, name(this), secret(this, "id"), new Client.Events() {
            @Override public void state(String s) {
                main.post(() -> {
                    if (now != Session.this) return;
                    state = s;
                    if (s.equals("full")) fail("Five devices are already linked.");
                    if (s.equals("no")) fail("The other phone removed this device.");
                    if (s.equals("end")) fail("The other phone stopped sharing.");
                    if (s.equals("gone")) fail("Lost the connection to the other phone.");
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
        quitting = true;
        if (now == this) now = null;
        main.removeCallbacksAndMessages(null);
        if (replays != null) main.postDelayed(replays, 5000);
        AudioRecord r = record;
        record = null;
        if (r != null) {
            r.stop();
            r.release();
        }
        if (projection != null) projection.stop();
        if (sessions != null) unregisterReceiver(sessions);
        if (back != null) unregisterReceiver(back);
        cancel();
        if (devices != null) getSystemService(AudioManager.class).unregisterAudioDeviceCallback(devices);
        if (advert != null) {
            try {
                getSystemService(NsdManager.class).unregisterService(advert);
            } catch (IllegalArgumentException e) {
                // Registration never completed.
            }
        }
        for (Player p : players) p.close();
        if (bt != null) bt.close();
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

    /** Random, and kept between runs: "key" lets linked devices come back, "id" tells them apart. */
    static String secret(Context c, String name) {
        SharedPreferences p = c.getSharedPreferences("unison", MODE_PRIVATE);
        String key = p.getString(name, null);
        if (key == null) {
            Random r = new java.security.SecureRandom();
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 10; i++) s.append("abcdefghijkmnpqrstuvwxyz23456789".charAt(r.nextInt(32)));
            key = s.toString();
            p.edit().putString(name, key).apply();
        }
        return key;
    }

    static String name(Context c) {
        String n = Build.VERSION.SDK_INT >= 25 ? Settings.Global.getString(c.getContentResolver(), "device_name") : null;
        return n == null || n.isEmpty() ? Build.MODEL : n;
    }
}
