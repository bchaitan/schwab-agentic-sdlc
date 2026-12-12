package dev.agentic.sdlc.graph;

public enum Risk {
    LOW, MEDIUM, HIGH;

    public static Risk max(Risk a, Risk b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    public static Risk parse(String s) {
        if (s == null) return LOW;
        try {
            return Risk.valueOf(s.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return MEDIUM; // unknown risk labels are treated conservatively
        }
    }

    public boolean atLeast(Risk other) {
        return ordinal() >= other.ordinal();
    }
}
