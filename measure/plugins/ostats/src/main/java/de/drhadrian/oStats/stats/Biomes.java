package de.drhadrian.oStats.stats;

import de.drhadrian.oStats.storage.StatKey;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.block.Biome;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Biome names as oStats stores them ({@code explore.biome.minecraft.cherry_grove}) and the list of
 * every biome the server has, for "x of y" and the missing ones. {@code minecraft:the_void} isn't
 * counted (it can't be reached normally). Datapack biomes count like vanilla ones.
 */
public final class Biomes {

    private static final NamespacedKey VOID = NamespacedKey.minecraft("the_void");

    private final @Nullable Registry<Biome> registry;

    public Biomes() {
        Registry<Biome> found;
        try {
            found = RegistryAccess.registryAccess().getRegistry(RegistryKey.BIOME);
        } catch (final RuntimeException e) {
            found = null; // no biome registry (test servers): biomes aren't counted
        }
        this.registry = found;
    }

    public boolean available() {
        return this.registry != null;
    }

    /** The stored stat name for a biome, or null when it can't be stored (unknown biome, name too long). */
    public @Nullable String statOf(final Biome biome) {
        if (this.registry == null) {
            return null;
        }
        final NamespacedKey key = this.registry.getKey(biome);
        if (key == null || key.equals(VOID)) {
            return null;
        }
        return statOf(key);
    }

    /** {@code explore.biome.<namespace>.<path>} with {@code /} as {@code .}; null if that isn't a valid stat name. */
    public static @Nullable String statOf(final NamespacedKey key) {
        final String stat = StatCatalog.BIOME + key.getNamespace() + "." + key.getKey().replace('/', '.');
        return StatKey.valid(stat) ? stat : null;
    }

    /** Every countable biome as stored stat names, in registry order. */
    public List<String> all() {
        final List<String> out = new ArrayList<>();
        if (this.registry == null) {
            return out;
        }
        for (final Biome biome : this.registry) {
            final String stat = this.statOf(biome);
            if (stat != null) {
                out.add(stat);
            }
        }
        return out;
    }

    /** The translation key of a stored biome name ({@code biome.minecraft.cherry_grove}). */
    public static String translationKey(final String stat) {
        final String rest = stat.substring(StatCatalog.BIOME.length());
        final int dot = rest.indexOf('.');
        return dot < 0 ? "biome." + rest : "biome." + rest.substring(0, dot) + "." + rest.substring(dot + 1);
    }
}
