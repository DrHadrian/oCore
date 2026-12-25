package de.drhadrian.oGraves.display;

import de.drhadrian.oGraves.Threads;
import de.drhadrian.oGraves.config.PluginConfig;
import de.drhadrian.oGraves.grave.Grave;
import de.drhadrian.oGraves.grave.GraveService;
import de.drhadrian.oGraves.grave.TombstoneStyle;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Texts;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Rotatable;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.TextDisplay;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * What a grave shows with entities: the floating text above it (owner's name and time left) and,
 * for the {@code headstone} style, the stone model made of block displays (see {@link HeadstoneModel}).
 * <p>
 * All entities are non-persistent: they are never written to disk, so a crash or a removed plugin
 * can't leave orphans behind. They are spawned when a chunk loads and removed when it unloads. The
 * text is translatable, so every player reads it in their own language.
 * <p>
 * Threads (Folia): a grave's entities live in its tombstone's region and are spawned, changed and
 * checked on that region's thread. Removing them is safe from any thread (it is handed to each
 * entity's own thread); the tracking map is shared by all regions. Same as oShops.
 */
// Not final: tests replace the entity spawning, which MockBukkit can't simulate.
public class DisplayManager {

    /** Above the head (which ends half a block above its block's bottom). */
    private static final double TEXT_Y = 1.75;
    /** The stone is seen from as far as a block would be (1.0 = 64 blocks). */
    private static final float MODEL_VIEW_RANGE = 1.5f;

    private final Threads threads;
    private final Texts texts;
    private final NamespacedKey graveKey;
    private final Map<UUID, Shown> shown = new ConcurrentHashMap<>(); // read and changed by every region (Folia)
    private volatile PluginConfig config;
    /** Whether the server is shutting down (replaced in tests). */
    private volatile BooleanSupplier stopping = DisplayManager::serverStopping;

    /** What is shown for one grave; the text is null when floating text is off, the model empty for other styles. */
    private record Shown(@Nullable TextDisplay text, @Nullable Component content, List<Display> model) {

        /** Removes every entity, each on its own thread (now, where this thread owns it). */
        void remove(final Threads threads) {
            if (this.text != null) {
                final TextDisplay entity = this.text;
                threads.onEntity(entity, entity::remove, null);
            }
            for (final Display part : this.model) {
                threads.onEntity(part, part::remove, null);
            }
        }

        boolean owns(final Entity entity) {
            return this.text == entity || this.model.stream().anyMatch(part -> part == entity);
        }
    }

    public DisplayManager(final Plugin plugin, final Threads threads, final Texts texts, final PluginConfig config) {
        this.threads = threads;
        this.texts = texts;
        this.config = config;
        this.graveKey = new NamespacedKey(plugin, "grave_id");
    }

    public void reload(final PluginConfig newConfig) {
        this.config = newConfig;
    }

    /**
     * Spawns or refreshes what a grave whose tombstone is in a loaded chunk shows. On the grave's
     * thread (its tombstone's region); elsewhere it does nothing, the next refresh there catches up.
     */
    public void show(final Grave grave) {
        if (!grave.placed() || !grave.isActive() || !grave.base().isLoaded()) {
            this.hide(grave.id());
            return;
        }
        if (!grave.base().ownedHere()) {
            return;
        }
        final Location base = grave.base().center();
        if (base == null) {
            return;
        }
        final Shown current = this.shown.get(grave.id());

        List<Display> model = current == null ? List.of() : current.model();
        if (grave.style() == TombstoneStyle.HEADSTONE) {
            if (model.isEmpty() || !model.stream().allMatch(Entity::isValid)) {
                model.forEach(Entity::remove);
                model = this.spawnModel(grave, base);
            }
        } else if (!model.isEmpty()) {
            model.forEach(Entity::remove);
            model = List.of();
        }

        TextDisplay text = current == null ? null : current.text();
        Component content = current == null ? null : current.content();
        if (this.config.showText()) {
            final Component wanted = this.text(grave);
            if (text != null && text.isValid()) {
                if (!Objects.equals(content, wanted)) {
                    DisplayText.set(text, wanted);
                    content = wanted;
                }
            } else {
                if (text != null) {
                    text.remove();
                }
                text = this.spawn(grave.id(), base.clone().add(0, TEXT_Y, 0), wanted);
                content = wanted;
            }
        } else if (text != null) {
            text.remove();
            text = null;
            content = null;
        }

        if (text == null && model.isEmpty()) {
            this.shown.remove(grave.id());
        } else {
            this.shown.put(grave.id(), new Shown(text, content, model));
        }
    }

    public void hide(final UUID graveId) {
        final Shown current = this.shown.remove(graveId);
        if (current != null) {
            current.remove(this.threads);
        }
    }

    /**
     * Removes every text and stone. While the server stops they are only forgotten: they are never
     * saved, so they vanish with the shutdown, and Folia can't remove entities from its shutdown thread
     * (it throws there).
     */
    public void hideAll() {
        if (this.stopping.getAsBoolean()) {
            this.shown.clear();
            return;
        }
        for (final UUID id : List.copyOf(this.shown.keySet())) {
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
    void stoppingCheck(final BooleanSupplier check) {
        this.stopping = check;
    }

    public Set<UUID> shownIds() {
        return Set.copyOf(this.shown.keySet());
    }

    /** Removes any tagged entity we don't track (left over from a crash or an older version). */
    public void removeStray(final Entity entity) {
        final String raw = entity.getPersistentDataContainer().get(this.graveKey, PersistentDataType.STRING);
        if (raw == null) {
            return;
        }
        if (this.shown.values().stream().noneMatch(s -> s.owns(entity))) {
            entity.remove();
        }
    }

    /** The text: translatable, so each player reads it in their language; numbers use the server language. */
    protected Component text(final Grave grave) {
        return Msg.of("ograves.display.text",
            Argument.string("owner", grave.ownerName()),
            Argument.component("time", this.texts.timeLeft(grave, this.texts.defaultLocale())));
    }

    protected TextDisplay spawn(final UUID graveId, final Location at, final Component text) {
        final World world = at.getWorld();
        final float viewRange = this.config.viewRange();
        return world.spawn(at, TextDisplay.class, e -> {
            this.prepare(e, graveId, viewRange);
            e.setBillboard(Display.Billboard.CENTER);
            e.setAlignment(TextDisplay.TextAlignment.CENTER);
            e.setLineWidth(200);
            e.setShadowed(true);
            e.setDefaultBackground(true);
            e.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(0.6f), new AxisAngle4f()));
            e.text(text);
        });
    }

    /**
     * Builds the headstone around the barrier block, turned the same way as the head on top of it.
     * Every part stands on the block's centre with the head's yaw, so the parts turn together.
     */
    protected List<Display> spawnModel(final Grave grave, final Location base) {
        final World world = base.getWorld();
        final Block head = base.getBlock().getRelative(BlockFace.UP);
        final float headYaw = head.getBlockData() instanceof final Rotatable rotatable ? GraveService.yaw(rotatable.getRotation()) : 0f;
        final float yaw = HeadstoneModel.modelYaw(headYaw);
        final Location at = new Location(world, base.getX(), base.getBlockY(), base.getZ(), yaw, 0f);
        final List<Display> parts = new ArrayList<>();
        try {
            for (final HeadstoneModel.Part part : HeadstoneModel.PARTS) {
                final BlockData data = Bukkit.createBlockData(part.block());
                parts.add(world.spawn(at, BlockDisplay.class, e -> {
                    this.prepare(e, grave.id(), MODEL_VIEW_RANGE);
                    e.setBlock(data);
                    e.setTransformation(new Transformation(
                        new Vector3f(part.x() / 16f, part.y() / 16f, part.z() / 16f), new AxisAngle4f(),
                        new Vector3f(part.width() / 16f, part.height() / 16f, part.depth() / 16f), new AxisAngle4f()));
                }));
            }
            final float scale = HeadstoneModel.textScale(HeadstoneModel.engravingLength(grave.ownerName()));
            parts.add(world.spawn(at, TextDisplay.class, e -> {
                this.prepare(e, grave.id(), MODEL_VIEW_RANGE);
                e.setBillboard(Display.Billboard.FIXED);
                e.setAlignment(TextDisplay.TextAlignment.CENTER);
                e.setLineWidth(200);
                e.setShadowed(false);
                e.setSeeThrough(false);
                e.setDefaultBackground(false);
                e.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
                // Just in front of the stone's face, so it reads like letters cut into it.
                e.setTransformation(new Transformation(
                    new Vector3f(0, HeadstoneModel.textBottom(scale), HeadstoneModel.FRONT / 16f + 0.004f), new AxisAngle4f(),
                    new Vector3f(scale), new AxisAngle4f()));
                e.text(HeadstoneModel.engraving(grave.ownerName()));
            }));
        } catch (final RuntimeException e) {
            parts.forEach(Entity::remove); // all or nothing; the next tick tries again
            throw e;
        }
        return List.copyOf(parts);
    }

    /** Settings every entity of ours gets: not saved, can't be hurt, tagged with the grave. */
    private void prepare(final Display display, final UUID graveId, final float viewRange) {
        display.setPersistent(false);
        display.setInvulnerable(true);
        display.setSilent(true);
        display.getPersistentDataContainer().set(this.graveKey, PersistentDataType.STRING, graveId.toString());
        display.setViewRange(viewRange);
        display.setShadowRadius(0f);
    }

    /** The grave id an entity of ours belongs to, or null. */
    public @Nullable UUID graveIdOf(final Entity entity) {
        final String raw = entity.getPersistentDataContainer().get(this.graveKey, PersistentDataType.STRING);
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (final IllegalArgumentException e) {
            return null;
        }
    }
}
