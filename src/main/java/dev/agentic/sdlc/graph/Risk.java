package dev.agentic.sdlc.graph;

/** Assessed risk of a stage's output. Drives approval policies and auto-approve ceilings. */
public enum Risk {
    LOW, MEDIUM, HIGH;

    /**
     * @param a first risk
     * @param b second risk
     * @return the higher of the two
     */
    public static Risk max(Risk a, Risk b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    /**
     * Parses a risk label leniently.
     *
     * @param s label such as "low" or "HIGH"; {@code null} means LOW
     * @return the risk, or MEDIUM for unknown labels (treated conservatively)
     */
    public static Risk parse(String s) {
        if (s == null) return LOW;
        try {
            return Risk.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return MEDIUM; // unknown risk labels are treated conservatively
        }
    }

    /**
     * @param other risk to compare against
     * @return true if this risk is the same as or higher than {@code other}
     */
    public boolean atLeast(Risk other) {
        return ordinal() >= other.ordinal();
    }
}
