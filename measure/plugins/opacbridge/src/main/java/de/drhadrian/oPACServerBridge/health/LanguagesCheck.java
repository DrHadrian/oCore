package de.drhadrian.oPACServerBridge.health;

import de.drhadrian.oPACServerBridge.text.Lang;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The loaded languages; warns about what the last load had to fix in admin-edited files (keys
 * added or removed, invalid values replaced by defaults, unreadable or skipped files).
 */
public final class LanguagesCheck implements HealthCheck {

    private final String namespace;
    private final Lang lang;

    public LanguagesCheck(final String namespace, final Lang lang) {
        this.namespace = namespace;
        this.lang = lang;
    }

    @Override
    public String id() {
        return "languages";
    }

    @Override
    public Result run() {
        final List<String> codes = new ArrayList<>();
        for (final Locale locale : this.lang.locales()) {
            codes.add(locale.getCountry().isEmpty() ? locale.getLanguage() : locale.getLanguage() + "_" + locale.getCountry());
        }
        final Component value = Component.text(String.join(", ", codes));
        final List<Lang.FileProblem> problems = this.lang.fileProblems();
        if (problems.isEmpty()) {
            return Result.ok(value);
        }
        final Map<String, List<Component>> byFile = new LinkedHashMap<>();
        for (final Lang.FileProblem problem : problems) {
            final String kind = problem.kind().name().toLowerCase(Locale.ROOT).replace('_', '-');
            byFile.computeIfAbsent(problem.file(), f -> new ArrayList<>()).add(Component.translatable(
                this.namespace + ".status.languages-" + kind, Argument.string("count", String.valueOf(problem.count()))));
        }
        final List<Component> files = new ArrayList<>();
        byFile.forEach((file, parts) -> files.add(Component.translatable(this.namespace + ".status.languages-file",
            Argument.string("file", file), Argument.component("details", Reasons.join(parts, ", ")))));
        return Result.warn(value, Reasons.join(files, " · "));
    }
}
