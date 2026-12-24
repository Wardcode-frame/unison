package unison;

/**
 * Counts how many packets may still wait in a queue that nobody can look into. All it has to go by are questions that
 * overtake whatever waits, one at a time: at least one packet goes out for each that is answered. Answers that come as
 * fast as usual on average mean that nothing waits, because a question would have to wait for a packet as well then.
 */
public final class Count {
    /** So many packets may be unaccounted for. */
    public static final int MOST = 80;
    /** Up to which packet all are gone. */
    public int sure;
    /** How many answers in a row came while the music had to wait for them. */
    public int doubts;
    /** How long an answer takes if nothing waits, or 0 if that is not known yet. */
    public double usual;
    /** Whether to ask without a break. */
    public boolean busy;
    private double sum, recent;
    private int measured, asked;

    /** Takes an answer from a time when nothing waits. */
    public void measure(double took) {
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
        boolean rests = doubts > 30;
        if (rests && sure < before) {
            sum = measured = 0;
        } else if (rests || usual == 0) {
            measure(took);
            if (measured > 5) doubts = asked = 0;
        }
        // The first one after a break may have been lucky.
        if (busy && usual > 0) recent += (Math.min(took, usual + 40) - recent) / Math.min(++asked, 10);
        else asked = 0;
        if (asked > 3 && recent < usual + Math.max(6, Math.min(10, 20 - usual))) {
            sure = before;
            doubts = 0;
            usual += (recent - usual) * (recent < usual ? .25 : .05);
        } else {
            sure = Math.min(before, sure + 1);
            if (before >= room) doubts++;
        }
        return doubts > 30 ? room : sure + MOST;
    }

    /** Looks how many are sent by now. */
    public void sent(int all) {
        busy = doubts > 30 || all - sure > 20;
    }
}
