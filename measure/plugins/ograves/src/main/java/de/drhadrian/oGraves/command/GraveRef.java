package de.drhadrian.oGraves.command;

import de.drhadrian.oGraves.grave.Grave;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * A grave named in a command that also accepts finished graves: {@code live} is the grave when it
 * is still active or expired; otherwise only the full {@code id} is known and the grave is read from
 * the history when the command runs.
 */
public record GraveRef(@Nullable Grave live, UUID id) {
}
