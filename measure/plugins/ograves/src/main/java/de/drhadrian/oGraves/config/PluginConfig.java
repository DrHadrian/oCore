package de.drhadrian.oGraves.config;

import de.drhadrian.oGraves.grave.TombstoneStyle;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockType;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.Wall;
import org.bukkit.configuration.file.FileConfiguration;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.List;
import java.util.Locale;

/**
 * Snapshot of config.yml values. Rebuilt on reload.
 *
 * @param defaultLocale     language for stored text (notifications for offline players)
 * @param prefixName        display name in the chat prefix ({@code Graves »}); plain text
 * @param style             how new tombstones are built
 * @param wallBlock         the wall used by the {@code wall} style
 * @param slabBlock         the slab used by the {@code slab} style
 * @param expiryMinutes     how long a grave lasts (real time)
 * @param warningMinutes    how long before expiry the owner is warned (0 = never)
 * @param searchRadius      how far around the death spot a tombstone may move when the spot itself can't be used
 * @param showText          floating text (owner, time left) above graves
 * @param viewRange         view range multiplier for the floating text (1.0 = 64 blocks)
 * @param notifyLooted      tell the owner when someone else takes items from their grave
 * @param notifyExpiring    warn the owner shortly before a grave expires
 * @param notifyExpired     tell the owner when a grave expired
 * @param notifyRestored    tell the owner when staff gave the items back
 * @param lootParticles     a small soul particle puff when a grave is looted
 * @param logCoreProtect    {@code logging.coreprotect}: log graves to CoreProtect (if installed)
 * @param logFiles          {@code logging.files}: one line per action in logs/YYYY-MM-DD.log
 * @param logHistory        {@code logging.history}: keep the loot history and finished graves
 * @param keepDays          {@code logging.keep-days}: delete log files, loot entries and finished graves older than this; 0 keeps them
 * @param problems          invalid values found while loading, for the status check
 */
public record PluginConfig(
    Locale defaultLocale,
    String prefixName,
    TombstoneStyle style,
    BlockType wallBlock,
    BlockType slabBlock,
    int expiryMinutes,
    int warningMinutes,
    int searchRadius,
    boolean showText,
    float viewRange,
    boolean notifyLooted,
    boolean notifyExpiring,
    boolean notifyExpired,
    boolean notifyRestored,
    boolean lootParticles,
    boolean logCoreProtect,
    boolean logFiles,
    boolean logHistory,
    int keepDays,
    List<ConfigProblem> problems
) {

    public static final int DEFAULT_EXPIRY_MINUTES = 180;
    public static final int DEFAULT_WARNING_MINUTES = 15;
    /** One year: anything longer is surely a typo. */
    public static final int MAX_EXPIRY_MINUTES = 525_600;

    public PluginConfig {
        problems = List.copyOf(problems);
    }

    /** The base block for new graves, ready to place (a barrier for the headstone, a top slab for the slab style). */
    public BlockData baseBlockData() {
        if (this.style == TombstoneStyle.HEADSTONE) {
            return BlockType.BARRIER.createBlockData();
        }
        if (this.style == TombstoneStyle.SLAB) {
            final BlockData data = this.slabBlock.createBlockData();
            if (data instanceof final Slab slab) {
                slab.setType(Slab.Type.TOP);
            }
            return data;
        }
        final BlockData data = this.wallBlock.createBlockData();
        if (data instanceof final Wall wall) {
            wall.setUp(true);
        }
        return data;
    }

    /**
     * Reads and validates config.yml. Invalid values are reported (key, bad value, default used)
     * and replaced by their default; see {@link #problems()}.
     */
    public static PluginConfig load(final FileConfiguration c, final Logger logger) {
        final ConfigReader r = new ConfigReader(c, logger, "config.yml");

        final String rawLocale = r.string("default-locale", "de").trim();
        Locale defaultLocale = Locale.GERMAN;
        if (rawLocale.matches("[A-Za-z]{2,3}([_-][A-Za-z]{2})?")) {
            defaultLocale = Locale.forLanguageTag(rawLocale.replace('_', '-'));
        } else {
            r.problem("default-locale", rawLocale, "a language code like de, en or de_DE", "de");
        }
        String prefixName = r.string("prefix-name", "Graves").trim();
        if (prefixName.isEmpty() || prefixName.length() > 32) {
            r.problem("prefix-name", prefixName, "1 to 32 characters", "'Graves'");
            prefixName = "Graves";
        }

        final String rawStyle = r.string("tombstone.style", "headstone");
        TombstoneStyle style = TombstoneStyle.fromId(rawStyle);
        if (style == null) {
            r.problem("tombstone.style", rawStyle, "headstone, wall or slab", "headstone");
            style = TombstoneStyle.HEADSTONE;
        }
        final BlockType wall = block(r, "tombstone.wall-block", "stone_brick_wall", Wall.class, "a wall block, like stone_brick_wall");
        final BlockType slab = block(r, "tombstone.slab-block", "stone_brick_slab", Slab.class, "a slab block, like stone_brick_slab");

        final int expiry = r.integer("expiry.minutes", DEFAULT_EXPIRY_MINUTES, 1, MAX_EXPIRY_MINUTES);
        int warning = r.integer("expiry.warning-minutes", DEFAULT_WARNING_MINUTES, 0, MAX_EXPIRY_MINUTES);
        if (warning >= expiry) {
            final int fallback = Math.min(DEFAULT_WARNING_MINUTES, expiry - 1);
            r.problem("expiry.warning-minutes", warning, "less than expiry.minutes (" + expiry + ")", fallback);
            warning = fallback;
        }

        return new PluginConfig(
            defaultLocale,
            prefixName,
            style,
            wall,
            slab,
            expiry,
            warning,
            r.integer("tombstone.search-radius", 3, 0, 8),
            r.bool("display.text", true),
            (float) r.decimal("display.view-range", 0.5, 0.05, 4.0),
            r.bool("notifications.looted", true),
            r.bool("notifications.expiring", true),
            r.bool("notifications.expired", true),
            r.bool("notifications.restored", true),
            r.bool("effects.loot-particles", true),
            r.bool("logging.coreprotect", true),
            r.bool("logging.files", true),
            r.bool("logging.history", true),
            r.integer("logging.keep-days", 0, 0, 36_500),
            r.problems());
    }

    /** A block of the given kind from the block registry, or the default (with a reported problem). */
    private static BlockType block(final ConfigReader r, final String key, final String def, final Class<? extends BlockData> kind,
                                   final String expected) {
        final String raw = r.string(key, def);
        final BlockType type = blockType(raw);
        if (type != null && kind.isInstance(type.createBlockData())) {
            return type;
        }
        r.problem(key, raw, expected, def);
        final BlockType fallback = blockType(def);
        if (fallback == null) {
            throw new IllegalStateException("The default block " + def + " is missing from the block registry");
        }
        return fallback;
    }

    /** The block type for a name like {@code stone_brick_wall} or {@code minecraft:stone_brick_wall}, through the block registry. */
    public static @Nullable BlockType blockType(final @Nullable String name) {
        if (name == null || name.isBlank() || name.length() > 128) {
            return null;
        }
        final NamespacedKey key = NamespacedKey.fromString(name.trim().toLowerCase(Locale.ROOT));
        if (key == null) {
            return null;
        }
        return RegistryAccess.registryAccess().getRegistry(RegistryKey.BLOCK).get(key);
    }
}
