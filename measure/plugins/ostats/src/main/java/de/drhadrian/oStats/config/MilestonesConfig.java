package de.drhadrian.oStats.config;

import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.StatCatalog;
import org.bukkit.configuration.ConfigurationSection;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Snapshot of milestones.yml: the switches and every milestone and community goal. Invalid
 * entries are reported (key, bad value) and left out; invalid switches use their default.
 *
 * @param enabled          everything at once
 * @param types            each type's switch
 * @param communityMinutes how often community goals are checked
 * @param milestones       the personal milestones, in file order
 * @param goals            the community goals, in file order
 * @param problems         what was wrong in the file, for the config check
 */
public record MilestonesConfig(boolean enabled, Map<Milestone.Type, Boolean> types, int communityMinutes, List<Milestone> milestones,
                               List<Milestone> goals, List<ConfigProblem> problems) {

    public static final String FILE = "milestones.yml";
    /** The layout version this plugin writes and reads. */
    public static final int CURRENT_VERSION = 1;
    public static final int DEFAULT_COMMUNITY_MINUTES = 5;
    /** Ids in the file: no dots (they would be read as nested keys). */
    private static final Pattern ID = Pattern.compile("[a-z0-9-]{1,64}");
    private static final Set<String> MILESTONE_KEYS = Set.of("type", "stat", "value", "announce", "icon", "enabled");
    private static final Set<String> GOAL_KEYS = Set.of("stat", "value", "icon", "enabled");

    public MilestonesConfig {
        types = Map.copyOf(types);
        milestones = List.copyOf(milestones);
        goals = List.copyOf(goals);
        problems = List.copyOf(problems);
    }

    /** No milestones at all (the file can't be read). */
    public static MilestonesConfig none(final List<ConfigProblem> problems) {
        return new MilestonesConfig(false, Map.of(), DEFAULT_COMMUNITY_MINUTES, List.of(), List.of(), problems);
    }

    /** Whether the milestone counts now: every switch on the way is on, and its stat is counted. */
    public boolean active(final Milestone milestone, final PluginConfig config) {
        if (!this.enabled || !this.types.getOrDefault(milestone.type(), true) || !milestone.enabled()) {
            return false;
        }
        final String setting = StatCatalog.settingOf(milestone.stat());
        return setting == null || config.enabled(setting);
    }

    /** The personal milestones that count now, in file order. */
    public List<Milestone> active(final PluginConfig config) {
        return this.milestones.stream().filter(m -> this.active(m, config)).toList();
    }

    /** The community goals that count now, in file order. */
    public List<Milestone> activeGoals(final PluginConfig config) {
        return this.goals.stream().filter(m -> this.active(m, config)).toList();
    }

    /**
     * Reads and validates milestones.yml.
     *
     * @param knownItem whether an item id ({@code minecraft:diamond}) exists, for icons
     */
    public static MilestonesConfig load(final ConfigurationSection yaml, final Logger logger, final Predicate<String> knownItem) {
        final ConfigReader r = new ConfigReader(yaml, logger, FILE);
        final List<ConfigProblem> extra = new ArrayList<>();
        final int version = yaml.getInt(ConfigFile.VERSION_KEY, CURRENT_VERSION);
        if (version > CURRENT_VERSION) {
            final ConfigProblem newer = ConfigProblem.newer(FILE, version, CURRENT_VERSION);
            extra.add(newer);
            logger.warn(newer.message());
        }
        final boolean enabled = r.bool("enabled", true);
        final Map<Milestone.Type, Boolean> types = new EnumMap<>(Milestone.Type.class);
        for (final Milestone.Type type : Milestone.Type.values()) {
            types.put(type, r.bool("types." + type.id(), true));
        }
        final int minutes = r.integer("community-check-minutes", DEFAULT_COMMUNITY_MINUTES, 1, 60);
        final Parser parser = new Parser(r, logger, extra, knownItem);
        final List<Milestone> milestones = parser.section(yaml.getConfigurationSection("milestones"), "milestones", false);
        final List<Milestone> goals = parser.section(yaml.getConfigurationSection("community"), "community", true);
        final List<ConfigProblem> problems = new ArrayList<>(r.problems());
        problems.addAll(extra);
        return new MilestonesConfig(enabled, types, minutes, milestones, goals, problems);
    }

    /** Reads the entries of one section. */
    private record Parser(ConfigReader reader, Logger logger, List<ConfigProblem> extra, Predicate<String> knownItem) {

        List<Milestone> section(final @Nullable ConfigurationSection section, final String path, final boolean community) {
            final List<Milestone> out = new ArrayList<>();
            if (section == null) {
                return out;
            }
            for (final String id : section.getKeys(false)) {
                final Milestone milestone = this.entry(section, path, id, community);
                if (milestone != null) {
                    out.add(milestone);
                }
            }
            return out;
        }

        private void unknown(final String key) {
            final ConfigProblem problem = ConfigProblem.unknown(FILE, key);
            this.extra.add(problem);
            this.logger.warn(problem.message());
        }

        private @Nullable Milestone entry(final ConfigurationSection section, final String path, final String id, final boolean community) {
            final String key = path + "." + id;
            final ConfigurationSection entry = section.getConfigurationSection(id);
            if (!ID.matcher(id).matches() || entry == null) {
                this.reader.problem(key, entry == null ? section.get(id) : id,
                    "an id of lowercase letters, digits and - with value: and the other settings below it", "(skipped)");
                return null;
            }
            for (final String setting : entry.getKeys(false)) {
                if (!(community ? GOAL_KEYS : MILESTONE_KEYS).contains(setting)) {
                    this.unknown(key + "." + setting);
                }
            }
            final Milestone.Type type;
            if (community) {
                type = Milestone.Type.COMMUNITY;
            } else {
                final String rawType = this.reader.string(key + ".type", "");
                type = Milestone.Type.parse(rawType);
                if (type == null || type == Milestone.Type.COMMUNITY) {
                    this.reader.problem(key + ".type", rawType, "playtime, days, streaks or stats", "(skipped)");
                    return null;
                }
            }
            final String stat;
            if (type.stat() != null) {
                if (entry.contains("stat")) {
                    this.reader.problem(key + ".stat", entry.get("stat"), "nothing: " + type.id() + " milestones always count "
                        + type.stat(), type.stat());
                }
                stat = type.stat();
            } else {
                stat = this.reader.string(key + ".stat", "");
                if (StatCatalog.get(stat) == null) {
                    this.reader.problem(key + ".stat", stat, "a stat name like mining.diamonds (see the README)", "(skipped)");
                    return null;
                }
            }
            final StatCatalog.Definition definition = StatCatalog.get(stat);
            final long factor = definition == null ? 1 : Milestone.factor(definition.unit());
            final Object rawValue = entry.get("value");
            final long value = rawValue instanceof Integer || rawValue instanceof Long ? ((Number) rawValue).longValue() : -1;
            if (value < 1 || value > Long.MAX_VALUE / factor) {
                this.reader.problem(key + ".value", rawValue, "a whole number from 1 ("
                    + (definition == null ? "a count" : Milestone.unitName(definition.unit())) + ")", "(skipped)");
                return null;
            }
            boolean everyone = community;
            if (!community) {
                final String announce = this.reader.string(key + ".announce", "player");
                if (announce.equals("everyone")) {
                    everyone = true;
                } else if (!announce.equals("player")) {
                    this.reader.problem(key + ".announce", announce, "player or everyone", "player");
                }
            }
            String icon = null;
            if (entry.contains("icon")) {
                icon = this.reader.string(key + ".icon", "");
                if (icon.indexOf(':') < 0) {
                    icon = "minecraft:" + icon;
                }
                if (!this.knownItem.test(icon)) {
                    this.reader.problem(key + ".icon", entry.get("icon"), "an item like diamond", "the stat's icon");
                    icon = null;
                }
            }
            final boolean enabled = this.reader.bool(key + ".enabled", true);
            return new Milestone(id, type, stat, value * factor, everyone, icon, enabled);
        }
    }
}
