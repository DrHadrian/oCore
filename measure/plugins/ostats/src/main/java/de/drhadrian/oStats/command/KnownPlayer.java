package de.drhadrian.oStats.command;

import java.util.UUID;

/** A player a command is about, who may be offline (most players are, most of the time). */
public record KnownPlayer(UUID id, String name) {
}
