package de.drhadrian.oGraves.command;

import java.util.UUID;

/** A player a command is about, who may be offline (grave owners often are). */
public record KnownPlayer(UUID id, String name) {
}
