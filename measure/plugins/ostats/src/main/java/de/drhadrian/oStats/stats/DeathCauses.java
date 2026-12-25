package de.drhadrian.oStats.stats;

import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.NamespacedKey;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * Groups a death into one of {@link StatCatalog#DEATH_CAUSES}: killed by a player or a mob (also
 * with a projectile), otherwise by the kind of damage. Unknown damage types (datapacks, new
 * versions) count as {@code other}.
 */
public final class DeathCauses {

    /** Vanilla damage type names to groups. */
    private static final Map<String, String> BY_TYPE = Map.ofEntries(
        Map.entry("fall", "fall"), Map.entry("fly_into_wall", "fall"), Map.entry("stalagmite", "fall"),
        Map.entry("in_fire", "fire"), Map.entry("on_fire", "fire"), Map.entry("lava", "fire"), Map.entry("hot_floor", "fire"),
        Map.entry("campfire", "fire"),
        Map.entry("drown", "drowning"),
        Map.entry("explosion", "explosion"), Map.entry("player_explosion", "explosion"), Map.entry("fireworks", "explosion"),
        Map.entry("bad_respawn_point", "explosion"),
        Map.entry("out_of_world", "void"), Map.entry("outside_border", "void"),
        Map.entry("starve", "starvation"),
        Map.entry("in_wall", "suffocation"), Map.entry("cramming", "suffocation"),
        Map.entry("freeze", "freezing"),
        Map.entry("magic", "magic"), Map.entry("indirect_magic", "magic"), Map.entry("wither", "magic"),
        Map.entry("dragon_breath", "magic"),
        Map.entry("lightning_bolt", "lightning"));

    private DeathCauses() {
    }

    public static String of(final DamageSource source) {
        final Entity causing = source.getCausingEntity();
        if (causing instanceof Player) {
            return "player";
        }
        if (causing instanceof LivingEntity) {
            return "mob";
        }
        final NamespacedKey key = keyOf(source.getDamageType());
        return ofType(key == null ? null : key.getKey());
    }

    /** The group of a damage type name (without namespace), or {@code other}. */
    public static String ofType(final @Nullable String type) {
        return type == null ? "other" : BY_TYPE.getOrDefault(type, "other");
    }

    private static @Nullable NamespacedKey keyOf(final DamageType type) {
        try {
            return RegistryAccess.registryAccess().getRegistry(RegistryKey.DAMAGE_TYPE).getKey(type);
        } catch (final RuntimeException e) {
            return null;
        }
    }
}
