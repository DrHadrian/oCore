package de.drhadrian.oModControl.command;

import java.util.UUID;

/** A player a command is about, who may be offline or may never have got in (refused at login). */
public record KnownPlayer(UUID id, String name) {
}
