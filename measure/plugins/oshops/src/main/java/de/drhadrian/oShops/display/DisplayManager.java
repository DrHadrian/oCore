package de.drhadrian.oShops.display;

import de.drhadrian.oShops.Threads;
import de.drhadrian.oShops.config.PluginConfig;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.text.ItemNames;
import de.drhadrian.oShops.text.Msg;
import de.drhadrian.oShops.text.Texts;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Interaction;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.TextDisplay;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Floating item + text + click hitbox above every shop in a loaded chunk.
 * <p>
 * All entities are non-persistent: they are never written to disk, so a crash or a removed
 * plugin can't leave orphans behind. They are spawned when a chunk loads and removed when it unloads.
 * <p>
 * Threads (Folia): a shop's entities live in its block's region and are spawned, changed and
 * checked on that region's thread. Removing them is safe from any thread (it is handed to each
 * entity's own thread); the tracking map is shared by all regions.
 */
// Not final: tests replace the entity spawning, which MockBukkit can't simulate.
public class DisplayManager {

    private static final double ITEM_Y = 1.3;
    private static final double TEXT_Y = 1.62;
    private static final double HITBOX_Y = 0.9;
    private static final float HITBOX_SIZE = 0.7f;

    private final Plugin plugin;
    private final Threads threads;
    private final Texts texts;
    private final NamespacedKey shopKey;
    private final ItemNames names;
    private final Map<UUID, Entities> displays = new ConcurrentHashMap<>(); // read and changed by every region (Folia)
    private volatile PluginConfig config;
    private Threads.@Nullable Repeating spinTask;
    private volatile float angle; // written by the spin task on the global thread, read when spawning
    /** Whether the server is shutting down (replaced in tests). */
    private volatile BooleanSupplier stopping = DisplayManager::serverStopping;

    private record Entities(ItemDisplay item, TextDisplay text, Interaction hitbox) {
        boolean valid() {
            return this.item.isValid() && this.text.isValid() && this.hitbox.isValid();
        }

        /** Removes all three, each on its own thread (now, where this thread owns it). */
        void remove(final Threads threads) {
            for (final Entity entity : List.of(this.item, this.text, this.hitbox)) {
                threads.onEntity(entity, entity::remove, null);
            }
        }
    }

    public DisplayManager(final Plugin plugin, final Threads threads, final Texts texts, final PluginConfig config, final ItemNames names) {
        this.plugin = plugin;
        this.threads = threads;
        this.names = names;
        this.texts = texts;
        this.config = config;
        this.shopKey = new NamespacedKey(plugin, "shop_id");
    }

    public void reload(final PluginConfig config) {
        this.config = config;
        this.stopSpin();
        if (config.spin()) {
            this.spinTask = this.threads.timer(this::spin, config.spinPeriodTicks(), config.spinPeriodTicks());
        }
    }

    public void stopSpin() {
        if (this.spinTask != null) {
            this.spinTask.cancel();
            this.spinTask = null;
        }
    }

    /** Returns the shop id if the entity is one of our display entities. */
    public @Nullable UUID shopIdOf(final Entity entity) {
        final String raw = entity.getPersistentDataContainer().get(this.shopKey, PersistentDataType.STRING);
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Spawns or refreshes the displays of a shop.
     *
     * @param stockTrades how many trades are in stock, or -1 if unknown/unconfigured
     */
    public void show(final Shop shop, final int stockTrades) {
        final Location base = shop.displayBase();
        if (base == null || !shop.anchor().isLoaded()) {
            return;
        }
        if (!Bukkit.isOwnedByCurrentRegion(base)) {
            // Entities are spawned and changed only by the region that owns the shop (Folia).
            this.threads.atLocation(base, () -> this.show(shop, stockTrades));
            return;
        }
        Entities entities = this.displays.get(shop.id());
        if (entities != null && (!entities.valid() || entities.item().getLocation().distanceSquared(base.clone().add(0, ITEM_Y, 0)) > 0.01)) {
            entities.remove(this.threads);
            entities = null;
        }
        if (entities == null) {
            entities = this.spawn(shop, base);
            this.displays.put(shop.id(), entities);
        }
        final ItemStack item = shop.item();
        entities.item().setItemStack(item);
        DisplayText.set(entities.text(), this.text(shop, stockTrades));
    }

    public void hide(final Shop shop) {
        this.hide(shop.id());
    }

    public void hide(final UUID shopId) {
        final Entities entities = this.displays.remove(shopId);
        if (entities != null) {
            entities.remove(this.threads);
        }
    }

    public Set<UUID> shownIds() {
        return Set.copyOf(this.displays.keySet());
    }

    public boolean isHealthy(final UUID shopId) {
        final Entities entities = this.displays.get(shopId);
        return entities != null && entities.valid();
    }

    /**
     * Removes every display. While the server stops they are only forgotten: they are never saved, so
     * they vanish with the shutdown, and Folia can't remove entities from its shutdown thread (it throws
     * there).
     */
    public void hideAll() {
        if (this.stopping.getAsBoolean()) {
            this.displays.clear();
            return;
        }
        for (final UUID id : List.copyOf(this.displays.keySet())) {
            this.hide(id);
        }
    }

    /** True while the server shuts down; false where the server can't tell (test servers). */
    static boolean serverStopping() {
        try {
            return Bukkit.isStopping();
        } catch (final RuntimeException e) {
            return false;
        }
    }

    /** For tests: what tells whether the server is shutting down. */
    public void stoppingCheck(final BooleanSupplier check) {
        this.stopping = check;
    }

    /** Drops tracking for shops whose chunk unloaded; the entities themselves go away with the chunk. */
    public void forget(final Shop shop) {
        this.hide(shop.id());
    }

    /** Removes any tagged entity we don't track (e.g. left over from an older version or a crash). */
    public void removeStray(final Entity entity) {
        final UUID id = this.shopIdOf(entity);
        if (id == null) {
            return;
        }
        final Entities tracked = this.displays.get(id);
        if (tracked == null || (tracked.item() != entity && tracked.text() != entity && tracked.hitbox() != entity)) {
            entity.remove();
        }
    }

    private Entities spawn(final Shop shop, final Location base) {
        final World world = base.getWorld();
        final String id = shop.id().toString();
        final float viewRange = this.config.viewRange();

        final ItemDisplay item = world.spawn(base.clone().add(0, ITEM_Y, 0), ItemDisplay.class, e -> {
            this.common(e, id);
            e.setViewRange(viewRange);
            e.setBillboard(Display.Billboard.FIXED);
            e.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.FIXED);
            e.setTransformation(this.transformation(this.angle));
            e.setShadowRadius(0.15f);
            e.setShadowStrength(0.6f);
        });
        final TextDisplay text = world.spawn(base.clone().add(0, TEXT_Y, 0), TextDisplay.class, e -> {
            this.common(e, id);
            e.setViewRange(viewRange);
            e.setBillboard(Display.Billboard.CENTER);
            e.setAlignment(TextDisplay.TextAlignment.CENTER);
            e.setLineWidth(200);
            e.setShadowed(true);
            e.setDefaultBackground(true);
            e.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(0.6f), new AxisAngle4f()));
        });
        final Interaction hitbox = world.spawn(base.clone().add(0, HITBOX_Y, 0), Interaction.class, e -> {
            this.common(e, id);
            e.setInteractionWidth(HITBOX_SIZE);
            e.setInteractionHeight(HITBOX_SIZE);
            e.setResponsive(true);
        });
        return new Entities(item, text, hitbox);
    }

    private void common(final Entity entity, final String shopId) {
        entity.setPersistent(false);
        entity.setInvulnerable(true);
        entity.setSilent(true);
        entity.getPersistentDataContainer().set(this.shopKey, PersistentDataType.STRING, shopId);
    }

    /**
     * The floating text. Display entities aren't saved, so the text stays translatable and every
     * player sees it in their own language; numbers use the server language (default-locale).
     */
    private Component text(final Shop shop, final int stockTrades) {
        final ItemStack item = shop.item();
        final ItemStack currency = shop.currency();
        final java.util.Locale locale = this.texts.defaultLocale();
        if (shop.frozen()) {
            return Msg.of("oshops.display.frozen", Argument.string("owner", shop.ownerName()));
        }
        if (!shop.isConfigured() || item == null || currency == null) {
            return Msg.of("oshops.display.unconfigured", Argument.string("owner", shop.ownerName()));
        }
        final Component stock = stockTrades > 0
            ? Msg.of("oshops.display.stock", Argument.component("trades", this.texts.number(stockTrades, locale)))
            : Msg.of("oshops.display.out-of-stock");
        return Msg.of("oshops.display.configured",
            Argument.component("items", this.texts.items(shop.amount(), this.names.of(item), locale)),
            Argument.component("price", this.texts.items(shop.price(), this.names.of(currency), locale)),
            Argument.component("stock", stock),
            Argument.string("owner", shop.ownerName()));
    }

    private Transformation transformation(final float angle) {
        final float scale = this.config.itemScale();
        return new Transformation(
            new Vector3f(),
            new AxisAngle4f(angle, 0, 1, 0),
            new Vector3f(scale),
            new AxisAngle4f());
    }

    /** Global thread: every floating item turns a quarter, each on its own region's thread. */
    private void spin() {
        this.angle = (float) ((this.angle + Math.PI / 2) % (Math.PI * 2));
        final Transformation transformation = this.transformation(this.angle);
        final int duration = this.config.spinPeriodTicks();
        for (final Entities entities : this.displays.values()) {
            final ItemDisplay item = entities.item();
            this.threads.onEntity(item, () -> {
                if (!item.isValid()) {
                    return;
                }
                item.setInterpolationDelay(0);
                item.setInterpolationDuration(duration);
                item.setTransformation(transformation);
            }, null);
        }
    }
}
