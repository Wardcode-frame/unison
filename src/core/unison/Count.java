package unison;

/**
 * Counts how many packets may still wait in a queue that nobody can look into. All it has to go by are questions that
 * overtake whatever waits, one at a time: at least one packet goes out for each that is answered. Answers that come as
 * fast as usual on average mean that nothing waits, because a question would have to wait for a packet as well then. The
 * more they differ anyway, the more an average may be off.
 */
public final class Count {
    /** So many packets may be unaccounted for. */
    public static final int MOST = 60;
    /** So many may wait when it begins. More would have shown before, and it takes a moment to learn. */
    private static final int BEGIN = 40;
    /** Up to which packet all are gone. */
    public int sure;
    /** How many answers in a row came while the music had to wait for them. */
    public int doubts;
    /** How long an answer takes if nothing waits, or 0 if that is not known yet. */
    public double usual;
    /** Whether to ask without a break. */
    public boolean busy;
    /** How far an answer is from that on average. */
    private double spread;
    private double sum, recent;
    private int measured, asked;

    /** Begins after so many packets, and gives back how many are allowed for now. */
    public int begin(int sent) {
        sure = sent - BEGIN;
        return sure + MOST;
    }

    /** Takes an answer from a time when nothing waits. */
    public void measure(double took) {
        if (took * 4 + 40 < usual) sum = measured = 0; // The ones before came from a link that was asleep
        if (measured > 0) took = Math.min(took, usual * 3 + 40);
        if (measured > 0) spread += (Math.abs(took - usual) - spread) / measured;
        sum += took;
        usual = sum / ++measured;
    }

    /** Takes no answer. */
    public void missed() {
        asked = 0;
    }

    /**
     * Takes an answer.
     *
     * @param before how many packets were sent when the question was
     * @param room   how many were allowed then
     * @return how many are allowed now
     */
    public int answer(double took, int before, int room) {
        // Doubts for so long may just mean that it became slower. Stop until nothing can wait any more, and see.
        boolean rests = doubts > 20;
        if (rests && sure < before) {
            sum = measured = 0;
        } else if (rests || usual == 0) {
            measure(took);
            if (measured > 5) doubts = asked = 0;
        }
        // The first one after a break may have been lucky.
        if (busy && usual > 0) recent += (Math.min(took, usual + 40 + 4 * spread) - recent) / Math.min(++asked, 10);
        else asked = 0;
        if (asked > 3 && recent < usual + Math.max(7, Math.min(10, 20 - usual)) + spread / 2) {
            sure = before;
            doubts = 0;
            // What it took with nothing waiting may well come back, so forget that slowly.
            usual += (recent - usual) * (recent < usual ? .01 : .05);
            spread += (Math.min(Math.abs(took - usual), 3 * spread + 5) - spread) * .05;
        } else {
            sure = Math.min(before, sure + 1);
            if (before >= room) doubts++;
        }
        return doubts > 20 ? room : sure + MOST;
    }

    /** Looks how many are sent by now. */
    public void sent(int all) {
        busy = doubts > 20 || all - sure > 20;
    }
}
