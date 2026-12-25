package de.drhadrian.oPACServerBridge.log;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Pages of the claim history for {@code /claims history}; pure, safe from any thread. */
public final class HistoryPages {
    private HistoryPages() {
    }

    /**
     * One page: the entries not saved yet ({@code pending}, oldest first) and the saved ones ({@code saved}, newest
     * first, from the start) together, newest first, without the same entry twice (one may be saved while it is
     * still in the queue).
     *
     * @return up to {@code size + 1} entries of that page; one more than {@code size} means there is a next page
     */
    public static List<HistoryEntry> page(HistoryQuery query, Collection<HistoryEntry> pending,
                                          List<HistoryEntry> saved, int page, int size) {
        List<HistoryEntry> waiting = new ArrayList<>();
        for (HistoryEntry entry : pending) {
            if (query.matches(entry)) {
                waiting.add(entry);
            }
        }
        Collections.reverse(waiting);
        Set<HistoryEntry> merged = new LinkedHashSet<>(waiting);
        merged.addAll(saved);
        List<HistoryEntry> all = new ArrayList<>(merged);
        all.sort((a, b) -> Long.compare(b.time(), a.time())); // stable: keeps the newest-first order on ties
        int from = Math.min((page - 1) * size, all.size());
        int to = Math.min(from + size + 1, all.size());
        return new ArrayList<>(all.subList(from, to));
    }
}
