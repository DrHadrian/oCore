package de.drhadrian.oPACServerBridge.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Adds top-level options that are missing from an admin's config.yml, copied with their comments from the bundled
 * default. Existing values and comments are never touched.
 */
public final class ConfigUpdater {
    private static final Pattern TOP_LEVEL_KEY = Pattern.compile("^([A-Za-z0-9_-]+):.*");

    private ConfigUpdater() {
    }

    /** @return the keys that were added (empty if nothing was missing) */
    public static List<String> addMissing(Path adminFile, String bundledText) throws IOException {
        String current = Files.readString(adminFile);
        Map<String, String> bundled = blocks(bundledText);
        Map<String, String> existing = blocks(current);
        List<String> added = new ArrayList<>();
        StringBuilder append = new StringBuilder();
        for (Map.Entry<String, String> entry : bundled.entrySet()) {
            if (!existing.containsKey(entry.getKey())) {
                append.append('\n').append(entry.getValue()).append('\n');
                added.add(entry.getKey());
            }
        }
        if (!added.isEmpty()) {
            String separator = current.endsWith("\n") ? "" : "\n";
            Files.writeString(adminFile, current + separator + append);
        }
        return added;
    }

    /** Splits a config into its top-level keys, each with the comment lines directly above it. */
    static Map<String, String> blocks(String text) {
        String[] lines = text.split("\\R", -1);
        List<Integer> keyLines = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (TOP_LEVEL_KEY.matcher(lines[i]).matches()) {
                keyLines.add(i);
            }
        }
        int[] starts = new int[keyLines.size()];
        for (int n = 0; n < starts.length; n++) {
            int start = keyLines.get(n);
            int floor = n == 0 ? 0 : keyLines.get(n - 1) + 1;
            while (start > floor && lines[start - 1].startsWith("#")) {
                start--;
            }
            starts[n] = start;
        }
        Map<String, String> result = new LinkedHashMap<>();
        for (int n = 0; n < starts.length; n++) {
            int end = n + 1 < starts.length ? starts[n + 1] : lines.length;
            StringBuilder block = new StringBuilder();
            for (int i = starts[n]; i < end; i++) {
                block.append(lines[i]).append('\n');
            }
            String key = TOP_LEVEL_KEY.matcher(lines[keyLines.get(n)]).replaceFirst("$1");
            result.put(key, block.toString().stripTrailing());
        }
        return result;
    }
}
