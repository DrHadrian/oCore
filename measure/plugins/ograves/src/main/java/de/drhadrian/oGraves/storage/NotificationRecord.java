package de.drhadrian.oGraves.storage;

import java.util.UUID;

/** A message waiting for an offline player. {@code id} keeps the order; 0 for a new record. */
public record NotificationRecord(long id, UUID player, String message, long createdAt) {

    public NotificationRecord withId(final long newId) {
        return new NotificationRecord(newId, this.player, this.message, this.createdAt);
    }
}
