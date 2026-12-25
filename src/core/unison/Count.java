package unison;

/**
 * Counts how many packets may still wait in a queue that nobody can look into. All it has to go by are questions that
 * overtake whatever waits, one at a time: at least one packet goes out for each that is answered. So as long as the
 * packets are large enough that there is a question for each, the count alone proves that they left.
 *
 * <p>Some speakers answer too slowly for that. Only for them, answers that come as fast as usual on average mean that
 * nothing waits. That is a guess, because a radio that is a little too slow can hide behind a slow answer. So it has to
 * know for sure what is usual, from a time when nothing waited.
 */
public final class Count {
    /** So many packets may be unaccounted for. */
    private static final int MOST = 60;
    /** So many may wait when it begins, and when the speaker seemed slow, which may just have been a busy radio. */
    private static final int BEGIN = 25, LATE = 100;
    /** The time between an answer and the next question, until it is measured. */
    private static final int BREAK = 5;
    /** Up to which packet all are gone, and how many were sent when it was last told. */
    private int sure, all;
    /** How many answers in a row came while the music had to wait for them. */
    public int doubts;
    /** How long an answer takes if nothing waits, or 0 if that is not known yet. */
    public double usual;
    /** How many frames fit into a packet. */
    public int most = 15;
    /** Whether to ask without a break. */
    public boolean busy;
    /** How far an answer is from the usual on average, how long the last ones took, and how long each round takes. */
    private double spread, recent, cycle;
    private double sum, off;
    private int measured, asked;
    /** Whether nothing waited for sure when the usual time was measured. */
    private boolean proven;
    /** Whether the radio is so busy that questions take too long, although it keeps up with the music. */
    private boolean tight;
    /** How many answers came since the music rests, and how long the early ones took on average. */
    private int rested;
    private double early;

    /** Begins after so many packets, and gives back how many are allowed for now. */
    public int begin(int sent) {
        sure = sent - (slow() ? LATE : BEGIN);
        return rests() ? sent : sure + MOST;
    }

    /** Takes an answer from a time when nothing should wait. They count from {@link #settle} on. */
    public void measure(double took) {
        if (measured > 0) {
            double mean = sum / measured;
            took = Math.min(took, mean * 3 + 40);
            if (took * 4 + 40 < mean) restart(0); // The ones before came from a link that was asleep
            else off += Math.abs(took - mean);
        }
        if (measured >= 0) sum += took;
        measured++;
    }

    public void settle() {
        if (measured > 0) {
            usual = sum / measured;
            spread = off / measured;
            cycle = usual + BREAK;
        }
        restart(0);
    }

    private void restart(int from) {
        sum = off = 0;
        measured = from;
    }

    /** Takes no answer. */
    public void missed() {
        asked = 0;
    }

    /** Whether the largest packet is over before there can be a question for it. */
    private boolean slow() {
        return usual > most * Sbc.FRAME / 48. - (tight ? 14 : 8);
    }

    /**
     * Doubts for so long may just mean that it became slower, and what seems slow may just have been a busy radio. Then
     * stop until nothing can wait any more, and see.
     */
    private boolean rests() {
        return slow() && !proven || doubts > (slow() ? 20 : 100);
    }

    /**
     * Takes an answer.
     *
     * @param round  how long it was from the question before to this one, or 0 if there was a break
     * @param before how many packets were sent when the question was
     * @param room   how many were allowed then
     * @return how many are allowed now
     */
    public int answer(double took, double round, int before, int room) {
        rested = rests() ? rested + 1 : 0;
        if (rested == 1) early = 0;
        if (rested > 6 && rested < 27) early += Math.min(took, 200) / 20;
        if (rests() && sure < before - 2) { // What keeps the link awake still goes out
            restart(-6); // The radio itself still holds some after the last one left Android
        } else if (rests() || usual == 0) {
            measure(took);
            if (measured > 23) {
                proven = rests();
                double loaded = cycle - BREAK;
                settle();
                // If answers were as fast right after the music stopped, nothing had waited, and those before were fine.
                // They can only have waited for one packet then, and none takes over 21 ms if the radio keeps up.
                tight = proven && doubts > 0 && early < usual + 4 && loaded < usual + 22;
                if (tight) usual = Math.max(usual, loaded);
                doubts = asked = 0;
            }
        }
        if (round > 0 && !rests()) cycle += (Math.min(round, 200) - cycle) * .05;
        // The first one after a break may have been lucky.
        if (busy && usual > 0) recent += (Math.min(took, usual + 40 + 4 * spread) - recent) / Math.min(++asked, 10);
        else asked = 0;
        if (slow() && proven && asked > 3 && recent < usual + 6 + spread / 4) {
            sure = before;
            doubts = 0;
            usual += (recent - usual) * .05;
            spread += (Math.min(Math.abs(took - usual), 3 * spread + 5) - spread) * .05;
        } else {
            sure = Math.min(before, sure + 1);
            if (before >= room) doubts++;
            else if (!slow()) doubts = 0;
        }
        return rests() ? room : sure + MOST;
    }

    /** Whether it is time to ask again, after so many packets. */
    public boolean due(int sent) {
        return rests() || sent - sure > (slow() ? 20 : 5);
    }

    /** Looks how many are sent by now. */
    public void sent(int sent) {
        all = sent;
        busy = due(sent);
    }

    /** How many frames of 2.7 ms each packet should have at least, so that there are not more packets than questions. */
    public int frames() {
        if (slow()) return Math.min(most, 11);
        int left = all - sure;
        int n = (int) Math.ceil(cycle * 48 / Sbc.FRAME) + (left > 45 ? 2 : left > 30 ? 1 : 0);
        return Math.max(8, Math.min(most, n));
    }
}
