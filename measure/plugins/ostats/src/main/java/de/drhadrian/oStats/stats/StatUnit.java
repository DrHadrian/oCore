package de.drhadrian.oStats.stats;

/** How a stored value is shown. */
public enum StatUnit {
    /** A plain number. */
    COUNT,
    /** Milliseconds, shown as a duration. */
    DURATION,
    /** Centimetres (vanilla's unit), shown in km/m or blocks, as the viewer chose. */
    DISTANCE,
    /** Vanilla damage points times ten, shown in hearts (one heart = 20). */
    DAMAGE
}
