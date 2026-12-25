package de.drhadrian.oPACServerBridge.health;

import net.kyori.adventure.text.Component;
import org.jspecify.annotations.Nullable;

/**
 * One line of the startup checks and the {@code status} command. Checks are read-only: they never
 * change data, players or the world. Shared class: keep it identical in all plugins.
 */
public interface HealthCheck {

    /** Lang key suffix: the line's name is {@code <ns>.status.check.<id>}. */
    String id();

    /** Fast checks run on enable and reload; all checks run for the status command. */
    default boolean fast() {
        return true;
    }

    /**
     * True when the check does I/O (database, files); it then runs off the game threads. Other
     * checks run on the thread that started the run, so they may read server state.
     */
    default boolean blocking() {
        return false;
    }

    Result run() throws Exception;

    record Result(State state, Component value, @Nullable Component reason) {

        public static Result ok(final Component value) {
            return new Result(State.OK, value, null);
        }

        public static Result warn(final Component value, final Component reason) {
            return new Result(State.WARN, value, reason);
        }

        public static Result fail(final Component value, final Component reason) {
            return new Result(State.FAIL, value, reason);
        }
    }

    enum State { OK, WARN, FAIL }
}
