package unison;

import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Shows the last ten minutes of {@link Log} as they grow, and saves them to a file. */
public final class Logs extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private List<String> lines = new ArrayList<>();
    private final BaseAdapter rows = new BaseAdapter() {
        @Override public int getCount() {
            return lines.size();
        }

        @Override public Object getItem(int i) {
            return lines.get(i);
        }

        @Override public long getItemId(int i) {
            return i;
        }

        @Override public View getView(int i, View old, ViewGroup parent) {
            TextView t = old != null ? (TextView) old : new TextView(Logs.this);
            t.setTypeface(Typeface.MONOSPACE);
            t.setTextSize(11);
            t.setTextColor(getColor(R.color.text));
            t.setText(lines.get(i));
            return t;
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setFitsSystemWindows(true);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(Main.dp(20), Main.dp(12), Main.dp(20), Main.dp(12));
        Main.text(top, "Logs", 34, R.color.text, true);
        Main.text(top, "The last 10 minutes, or since Unison started. They hold this phone's model and the names of your speakers, "
                + "and stay on this phone unless you send them.", 14, R.color.dim, false);
        LinearLayout row = new LinearLayout(this);
        top.addView(row);
        Main.button(row, "Download", true, v -> {
            try {
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                        .putExtra(Intent.EXTRA_TITLE, String.format(Locale.ROOT, "unison-%tF-%<tH%<tM.txt", new Date())), 1);
            } catch (ActivityNotFoundException e) {
                toast("This phone has no place to save files. Copy the logs instead.");
            }
        });
        Main.button(row, "Copy", false, v -> {
            try {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Unison logs", all()));
                toast("Copied. Paste them where you want to send them.");
            } catch (RuntimeException e) {
                toast("Too much to copy. Download them instead.");
            }
        });
        page.addView(top);
        ListView list = new ListView(this);
        list.setAdapter(rows);
        list.setDivider(null);
        list.setPadding(Main.dp(20), 0, Main.dp(20), 0);
        // Follows the newest line unless you scrolled up.
        list.setTranscriptMode(ListView.TRANSCRIPT_MODE_NORMAL);
        list.setStackFromBottom(true);
        page.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(page);
    }

    @Override protected void onStart() {
        super.onStart();
        show();
    }

    private void show() {
        List<String> now = Log.lines();
        if (!now.equals(lines)) {
            lines = now;
            rows.notifyDataSetChanged();
        }
        main.postDelayed(this::show, 1000);
    }

    @Override protected void onStop() {
        super.onStop();
        main.removeCallbacksAndMessages(null);
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (result != RESULT_OK || data == null) return;
        Uri to = data.getData();
        byte[] all = all().getBytes(StandardCharsets.UTF_8);
        // Some places are on the internet, so do not hold up the screen.
        Server.thread("save", () -> {
            String how = "Saved.";
            try (OutputStream o = getContentResolver().openOutputStream(to)) {
                o.write(all);
            } catch (IOException | RuntimeException e) {
                how = "Could not save the logs. Try another folder.";
            }
            String said = how;
            main.post(() -> toast(said));
        });
    }

    private String all() {
        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            // This app is installed.
        }
        return String.format(Locale.ROOT, "Unison %s, %s %s, Android %s (%s), %tF %<tT%n%n", version, Build.MANUFACTURER, Build.MODEL,
                Build.VERSION.RELEASE, Build.ID, new Date()) + String.join("\n", Log.lines()) + "\n";
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    // ---- Crashes ----

    private static boolean kept;

    /** Keeps the logs when Unison crashes, and brings them back at the next start. */
    static void keep(Context c) {
        if (kept) return;
        kept = true;
        File f = new File(c.getFilesDir(), "crash.txt");
        try {
            double age = System.currentTimeMillis() - f.lastModified();
            if (f.exists()) for (String line : Files.readAllLines(f.toPath())) Log.add(Ws.now() - age, line);
        } catch (IOException | RuntimeException e) {
            // Then without.
        }
        f.delete();
        Thread.UncaughtExceptionHandler next = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                Log.add("CRASH in " + t.getName() + ": " + android.util.Log.getStackTraceString(e));
                Files.write(f.toPath(), Log.lines());
            } catch (IOException | RuntimeException again) {
                // Nothing more to be done.
            }
            if (next != null) next.uncaughtException(t, e);
        });
    }
}
