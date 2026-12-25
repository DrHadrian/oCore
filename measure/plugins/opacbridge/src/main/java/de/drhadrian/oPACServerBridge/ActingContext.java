package de.drhadrian.oPACServerBridge;

import de.drhadrian.oPACServerBridge.net.Protocol;

import java.util.UUID;

/** Whom a player's map claims are made for. Not persisted: everybody starts as themselves. */
public record ActingContext(int kind, UUID id, String name) {
    public static final ActingContext SELF = new ActingContext(Protocol.CONTEXT_SELF, null, "");

    public boolean isSelf() {
        return kind == Protocol.CONTEXT_SELF;
    }
}
