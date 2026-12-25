package de.drhadrian.oStats.storage;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** All-time stat values and their daily history. */
public interface StatRepository {

    /**
     * Adds every delta to the player's all-time value and, for daily deltas, to that day's value
     * (one transaction where the backend has them). Missing values start at zero.
     */
    CompletableFuture<Void> add(List<StatDelta> deltas);

    /** Every all-time value of the player (empty for unknown players). */
    CompletableFuture<Map<String, Long>> totals(UUID player);

    /** The sum of the stat's daily values from {@code fromDay} (inclusive, epoch day) on. */
    CompletableFuture<Long> sumSince(UUID player, String stat, int fromDay);

    /** The sums of all of the player's daily values from {@code fromDay} (inclusive) on, by stat. */
    CompletableFuture<Map<String, Long>> sumsSince(UUID player, int fromDay);

    /** Every player's all-time value of one stat (players without a value are left out), for leaderboards. */
    CompletableFuture<Map<UUID, Long>> valuesOf(String stat);

    /** Every player's sum of one stat's daily values from {@code fromDay} (inclusive) on (players without any left out). */
    CompletableFuture<Map<UUID, Long>> sumsOf(String stat, int fromDay);

    /**
     * Replaces the player's all-time value of the stat (0 removes it) and removes that stat's daily
     * history (staff {@code set}/{@code reset}).
     */
    CompletableFuture<Void> set(UUID player, String stat, long value);

    /** Every daily value of the player (for the copy kept before a reset or removal). */
    CompletableFuture<List<DailyRecord>> dailyOf(UUID player);

    /** Removes daily values older than {@code beforeDay}. Returns how many were removed. */
    CompletableFuture<Long> pruneDaily(int beforeDay);

    /** Number of all-time values. */
    CompletableFuture<Long> count();
}
