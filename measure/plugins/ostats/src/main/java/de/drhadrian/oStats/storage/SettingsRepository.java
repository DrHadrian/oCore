package de.drhadrian.oStats.storage;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Players' personal settings (the website will read and write these too). */
public interface SettingsRepository {

    /** Every setting of the player by name (empty when they never changed one). */
    CompletableFuture<Map<String, String>> of(UUID player);

    /** One setting of every player who has it stored, for leaderboards (who left them, who is excluded). */
    CompletableFuture<Map<UUID, String>> valuesOf(String name);

    /** Sets one setting, replacing its old value. */
    CompletableFuture<Void> set(SettingRecord setting);

    CompletableFuture<Long> count();
}
