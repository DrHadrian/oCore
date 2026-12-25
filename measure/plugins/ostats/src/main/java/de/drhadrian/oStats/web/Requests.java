package de.drhadrian.oStats.web;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Packs documents into {@code publish} requests of at most {@link WebPublisher#MAX_REQUEST} bytes
 * (a single larger document gets a request of its own):
 *
 * <pre>{"protocol":1,"sync":"…","phase":"…","plugin":"1.1.0",
 *  "put":[{"kind":"player","id":"…","doc":{…}}],"keep":["player:…"],"remove":["account:…"]}</pre>
 *
 * Phases: {@code update} (changes against the website's current sync), or a full sync in one request
 * ({@code full}) or several ({@code full-start}, {@code full-part}…, {@code full-end}). {@code keep}
 * names documents the website already has unchanged; after a full sync it drops every document that
 * was neither put nor kept.
 */
final class Requests {

    private Requests() {
    }

    static List<byte[]> build(final String sync, final boolean full, final String pluginVersion, final List<Documents.Doc> puts,
                              final List<String> keeps, final List<String> removes) {
        final List<Chunk> chunks = new ArrayList<>();
        Chunk current = new Chunk();
        chunks.add(current);
        for (final Documents.Doc doc : puts) {
            final String entry = "{\"kind\":" + Documents.quote(doc.kind()) + ",\"id\":" + Documents.quote(doc.id()) + ",\"doc\":" + doc.json() + "}";
            current = fit(chunks, current, entry.length());
            current.puts.add(entry);
            current.size += entry.length() + 1;
        }
        for (final String key : keeps) {
            final String entry = Documents.quote(key);
            current = fit(chunks, current, entry.length());
            current.keeps.add(entry);
            current.size += entry.length() + 1;
        }
        for (final String key : removes) {
            final String entry = Documents.quote(key);
            current = fit(chunks, current, entry.length());
            current.removes.add(entry);
            current.size += entry.length() + 1;
        }
        final List<byte[]> out = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            final String phase = !full ? "update"
                : chunks.size() == 1 ? "full"
                : i == 0 ? "full-start"
                : i == chunks.size() - 1 ? "full-end"
                : "full-part";
            out.add(chunks.get(i).body(sync, phase, pluginVersion));
        }
        return out;
    }

    /** The chunk the next entry goes into: a new one when it wouldn't fit (a chunk is never left empty). */
    private static Chunk fit(final List<Chunk> chunks, final Chunk current, final int length) {
        if (current.size > 0 && current.size + length > WebPublisher.MAX_REQUEST) {
            final Chunk next = new Chunk();
            chunks.add(next);
            return next;
        }
        return current;
    }

    private static final class Chunk {
        final List<String> puts = new ArrayList<>();
        final List<String> keeps = new ArrayList<>();
        final List<String> removes = new ArrayList<>();
        int size;

        byte[] body(final String sync, final String phase, final String pluginVersion) {
            final StringBuilder out = new StringBuilder(this.size + 200);
            out.append("{\"protocol\":").append(WebPublisher.PROTOCOL)
                .append(",\"sync\":").append(Documents.quote(sync))
                .append(",\"phase\":").append(Documents.quote(phase))
                .append(",\"plugin\":").append(Documents.quote(pluginVersion))
                .append(",\"put\":[").append(String.join(",", this.puts))
                .append("],\"keep\":[").append(String.join(",", this.keeps))
                .append("],\"remove\":[").append(String.join(",", this.removes))
                .append("]}");
            return out.toString().getBytes(StandardCharsets.UTF_8);
        }
    }
}
