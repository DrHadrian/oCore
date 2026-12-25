package de.drhadrian.oShops.command;

import java.util.UUID;

/** A player a command is about, who may be offline (shop owners often are). */
public record ShopOwner(UUID id, String name) {
}
