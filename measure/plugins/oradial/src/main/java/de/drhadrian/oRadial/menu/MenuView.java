package de.drhadrian.oRadial.menu;

/**
 * The floating entities of one opened menu, as only its viewer sees them. Every method except
 * {@link #remove()} runs on the viewer's thread.
 */
public interface MenuView {

    /** Lets the entries fly out from the centre (called on the tick after they were spawned). */
    void appear();

    /** Highlights {@code now} and un-highlights {@code previous} (-1: none). */
    void hover(int previous, int now);

    /** Whether this thread owns every entity of the menu (Folia: they are in the viewer's region). */
    boolean owned();

    /**
     * Closes the menu with an animation (on the viewer's thread): the entries pull back to the
     * centre, a chosen one ({@code chosen} >= 0) pulses first. The entities are removed afterwards.
     */
    void dismiss(int chosen);

    /** Removes every entity at once; safe from any thread. */
    void remove();
}
