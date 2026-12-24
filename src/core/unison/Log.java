package unison;

import java.util.*;

/** What happened in the last ten minutes, to find out why something does not work. Kept in memory only. */
final class Log {
    private static final double KEEP = 600_000;
    /** Far more than ten minutes bring, unless something goes round in circles. */
    private static final int MOST = 6000;
    private static final ArrayDeque<Double> times = new ArrayDeque<>();
    private static final ArrayDeque<String> lines = new ArrayDeque<>();
    private static final Map<String, String> last = new HashMap<>();

    static void add(String what) {
        for (String line : what.split("\n")) {
            // Nobody needs to know which very device this is.
            line = line.replaceAll("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}", "(address)");
            add(Ws.now(), String.format(Locale.ROOT, "%tT.%<tL %s", System.currentTimeMillis(), line));
        }
    }

    /** Notes a value, but only when it is another one than before. */
    static void turn(String what, Object value) {
        synchronized (Log.class) {
            if (String.valueOf(value).equals(last.put(what, String.valueOf(value)))) return;
        }
        add(what + ": " + value);
    }

    static synchronized void add(double at, String line) {
        times.add(at);
        lines.add(line);
        while (lines.size() > MOST) drop();
        lines(at);
    }

    static List<String> lines() {
        return lines(Ws.now());
    }

    static synchronized List<String> lines(double now) {
        while (!times.isEmpty() && now - times.peek() > KEEP) drop();
        return new ArrayList<>(lines);
    }

    private static void drop() {
        times.poll();
        lines.poll();
    }
}
