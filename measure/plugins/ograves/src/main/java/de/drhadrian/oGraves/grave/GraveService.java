package de.drhadrian.oGraves.grave;

import com.destroystokyo.paper.profile.PlayerProfile;
import de.drhadrian.oGraves.Threads;
import de.drhadrian.oGraves.command.Permissions;
import de.drhadrian.oGraves.config.PluginConfig;
import de.drhadrian.oGraves.display.DisplayManager;
import de.drhadrian.oGraves.log.ActionLog;
import de.drhadrian.oGraves.log.BlockLog;
import de.drhadrian.oGraves.storage.GraveRecord;
import de.drhadrian.oGraves.storage.LootRecord;
import de.drhadrian.oGraves.storage.StorageManager;
import de.drhadrian.oGraves.text.Msg;
import de.drhadrian.oGraves.text.Palette;
import de.drhadrian.oGraves.text.Texts;
import de.drhadrian.oGraves.ui.GraveMenus;
import de.drhadrian.oGraves.ui.Sounds;
import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.BlockType;
import org.bukkit.block.Skull;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Levelled;
import org.bukkit.block.data.Rotatable;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.Wall;
import org.bukkit.command.CommandSender;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * Everything graves do: creating them on death, placing and restoring the tombstone, looting,
 * trust, expiry, staff actions and notifications. Storage writes are queued asynchronously by the
 * storage backend.
 *
 * <p>Threads (Paper and Folia): a grave belongs to the region that owns its tombstone's block, and
 * is only changed on that region's thread ({@link #onGraveThread}); a grave in an unloaded chunk has
 * no such thread and is changed right away, its blocks wait for the chunk. Deaths, clicks on the
 * tombstone and chunk loads already arrive there. Commands, the per-second tick, joins, dialogs and
 * the menu of a staff member in another region hand their work to the grave's thread. Items that
 * go to a player in another region are taken out of the grave there, handed to the player's thread,
 * and put back if they can't arrive ({@link HandOver}); the grave can't finish meanwhile. On Paper
 * every thread is the main thread, so all of this runs right away, as before.
 *
 * <p>Every action that changes data checks the permission, the grave's state and whether the
 * storage is writable again at the moment it runs (commands can come from {@code /execute},
 * dialogs and menus can be stale).
 */
public final class GraveService {

    /** How far {@link #target} looks for a tombstone. */
    public static final int TARGET_RANGE = 8;
    private static final long MINUTE = 60_000L;
    private static final List<BlockFace> ROTATIONS = List.of(
        BlockFace.SOUTH, BlockFace.SOUTH_SOUTH_WEST, BlockFace.SOUTH_WEST, BlockFace.WEST_SOUTH_WEST,
        BlockFace.WEST, BlockFace.WEST_NORTH_WEST, BlockFace.NORTH_WEST, BlockFace.NORTH_NORTH_WEST,
        BlockFace.NORTH, BlockFace.NORTH_NORTH_EAST, BlockFace.NORTH_EAST, BlockFace.EAST_NORTH_EAST,
        BlockFace.EAST, BlockFace.EAST_SOUTH_EAST, BlockFace.SOUTH_EAST, BlockFace.SOUTH_SOUTH_EAST);

    /** How a loot log entry came about. */
    public enum LootKind {
        OWNER("owner"), TRUSTED("trusted"), STAFF("staff"), RESTORE("restore");

        private final String id;

        LootKind(final String id) {
            this.id = id;
        }

        public String id() {
            return this.id;
        }
    }

    private final Plugin plugin;
    private final Threads threads;
    private final Logger logger;
    private final Texts texts;
    private final StorageManager storage;
    private final GraveRegistry registry = new GraveRegistry();
    private final DisplayManager displays;
    /** CoreProtect, or nothing; replaced on reload. */
    private volatile BlockLog blockLog = BlockLog.NONE;
    /** The daily action log files; null in tests that don't need them. */
    private volatile @Nullable ActionLog actions;
    /** Hidden tag on the tombstone's head, so it stays protected even when the storage is locked. */
    private final NamespacedKey markerKey;
    private final GraveMenus menus;
    /**
     * When a finished grave was last given again (by id), so a confirmation that was opened before
     * that (from an older read of the history) can't give the same items a second time.
     */
    private final Map<UUID, Long> restoredAgain = new ConcurrentHashMap<>();
    /** Graves whose tombstone is missing or changed (seen when their chunk loaded), for the integrity check. */
    private final Set<UUID> broken = ConcurrentHashMap.newKeySet();
    /** Items on their way from a grave to a player in another region, by hand-over id. */
    private final Map<UUID, HandOver> handOvers = new ConcurrentHashMap<>();
    private volatile int skippedRows;
    private volatile PluginConfig config;

    /**
     * Items taken out of a grave (already saved without them) on their way to {@code receiver}'s
     * thread. Exactly one side claims it by removing it from {@link #handOvers}: the delivery, or the
     * way back into the grave (the player left, or the plugin is disabled).
     */
    private record HandOver(UUID id, Grave grave, List<GraveItem> items, int xp) {
    }

    public GraveService(final Plugin plugin, final Threads threads, final Texts texts, final PluginConfig config, final StorageManager storage,
                        final DisplayManager displays) {
        this.plugin = plugin;
        this.threads = threads;
        this.logger = plugin.getSLF4JLogger();
        this.texts = texts;
        this.config = config;
        this.storage = storage;
        this.displays = displays;
        this.markerKey = new NamespacedKey(plugin, "grave");
        this.menus = new GraveMenus(this);
    }

    public void reload(final PluginConfig newConfig) {
        this.config = newConfig;
        this.displays.reload(newConfig);
    }

    public PluginConfig config() { return this.config; }
    public GraveRegistry registry() { return this.registry; }
    public Threads threads() { return this.threads; }
    public Texts texts() { return this.texts; }
    public Logger logger() { return this.logger; }
    public StorageManager storage() { return this.storage; }
    public GraveMenus menus() { return this.menus; }
    public DisplayManager displays() { return this.displays; }
    public BlockLog blockLog() { return this.blockLog; }
    public void blockLog(final BlockLog log) { this.blockLog = log; }
    public void actionLog(final @Nullable ActionLog log) { this.actions = log; }

    /** Graves skipped while loading because their stored style or state is unknown. */
    public int skippedRows() { return this.skippedRows; }

    /** Graves whose tombstone is missing or changed. */
    public Set<UUID> brokenGraves() { return Set.copyOf(this.broken); }

    // ================================================================== threads

    /**
     * True if this thread may change the grave: the thread of the region that owns its tombstone, or
     * the global thread while the tombstone's chunk isn't loaded (or its world is gone), since no
     * region owns it then. So exactly one thread changes a grave at any time.
     */
    public boolean onGravesThread(final Grave grave) {
        return grave.base().isLoaded() ? grave.base().ownedHere() : Bukkit.isGlobalTickThread();
    }

    /**
     * Runs {@code task} on the grave's thread ({@link #onGravesThread}): now if this is it, otherwise
     * on that thread's next tick. Checked again when it gets there, since the chunk may have been
     * loaded or unloaded in between.
     */
    public void onGraveThread(final Grave grave, final Runnable task) {
        if (this.onGravesThread(grave)) {
            task.run();
            return;
        }
        final Location at = grave.base().center();
        if (at != null && grave.base().isLoaded()) {
            this.threads.atLocation(at, () -> this.onGraveThread(grave, task));
        } else {
            this.threads.global().execute(() -> this.onGraveThread(grave, task));
        }
    }

    /** {@link #onGraveThread(Grave, Runnable)} for an action with a result: its result when run right here, true when handed over. */
    private boolean onGraveThreadResult(final Grave grave, final BooleanSupplier action) {
        if (this.onGravesThread(grave)) {
            return action.getAsBoolean();
        }
        this.onGraveThread(grave, () -> {
            action.getAsBoolean();
        });
        return true;
    }

    /**
     * Runs {@code task} on the player's thread (now if this is it); {@code gone} runs instead, on some
     * thread, if they left first.
     */
    private void toPlayer(final Player player, final Runnable task, final Runnable gone) {
        if (!player.isOnline()) {
            gone.run();
        } else if (Bukkit.isOwnedByCurrentRegion(player)) {
            task.run();
        } else {
            this.threads.laterOnPlayer(player, task, gone, 0);
        }
    }

    /** Runs {@code task} a tick later on the thread of the region that owns {@code pos}. */
    public void nextTickAt(final BlockPos pos, final Runnable task) {
        final Location at = pos.center();
        if (at != null) {
            this.threads.global().execute(() -> this.threads.atLocation(at, task));
        }
    }

    // ================================================================== storage state

    /**
     * True if data may be changed right now. Otherwise tells {@code who} why (a migration is running,
     * or the storage is locked) and returns false.
     */
    public boolean checkWritable(final @Nullable CommandSender who) {
        if (this.storage.writable()) {
            return true;
        }
        if (who != null) {
            final boolean busy = this.storage.state() == StorageManager.State.MIGRATING;
            Texts.send(who, Msg.of(busy ? "ograves.storage.busy" : "ograves.storage.unavailable"), busy ? Sounds.WARN : Sounds.ERROR);
        }
        return false;
    }

    /** True if stored data can be read (anything but locked). Otherwise tells {@code who}. */
    public boolean checkReadable(final CommandSender who) {
        if (!this.storage.locked()) {
            return true;
        }
        Texts.send(who, Msg.of("ograves.storage.unavailable"), Sounds.ERROR);
        return false;
    }

    // ================================================================== loading

    /** Forgets every loaded grave (before loading from another backend, or when the storage is locked). */
    public void clearLoaded() {
        this.menus.closeEverything();
        this.displays.hideAll();
        for (final Grave grave : List.copyOf(this.registry.all())) {
            this.registry.remove(grave);
        }
        this.broken.clear();
    }

    /** Reads every live grave; completes on the storage thread. */
    public CompletableFuture<List<GraveRecord>> readAll() {
        return this.storage.graves().findLive();
    }

    /** On startup: reads and loads every grave (nothing ticks yet, so waiting for the storage is fine). */
    public void loadAll() {
        this.apply(this.readAll().join());
    }

    /**
     * Replaces the loaded graves with the stored ones. Global thread (or startup); call
     * {@link #showLoaded()} afterwards.
     */
    public void apply(final List<GraveRecord> rows) {
        this.clearLoaded();
        this.skippedRows = 0;
        for (final GraveRecord row : rows) {
            final Grave grave = this.fromRecord(row);
            if (grave != null) {
                this.registry.add(grave);
            }
        }
        final long expired = this.registry.all().stream().filter(g -> !g.isActive()).count();
        this.logger.info("Loaded " + (this.registry.all().size() - expired) + " grave(s)"
            + (expired == 0 ? "." : " and " + expired + " expired grave(s) kept for the staff."));
    }

    private @Nullable Grave fromRecord(final GraveRecord row) {
        final TombstoneStyle style = TombstoneStyle.fromId(row.style());
        final GraveState state = GraveState.fromId(row.state());
        if (style == null || state == null) {
            this.logger.warn("Skipping grave " + row.id() + " with unknown style '" + row.style() + "' or state '" + row.state()
                + "' (stored by a newer version?). It stays in the storage untouched.");
            this.skippedRows++;
            return null;
        }
        final Grave grave = new Grave(row.id(), row.owner(), row.ownerName(), new BlockPos(row.world(), row.x(), row.y(), row.z()),
            row.worldName(), style, row.placedBase(), row.originalBase(), row.originalHead(), row.createdAt(), row.expiresAt());
        try {
            grave.items(GraveItems.decode(row.contents()));
        } catch (final IllegalArgumentException e) {
            this.logger.warn("Grave " + row.id() + " of " + row.ownerName() + " has items that can't be read (" + e.getMessage()
                + "). They are kept unchanged in the storage; the grave can't be looted until this is fixed.");
            grave.unreadableContents(row.contents());
        }
        grave.xp(row.xp());
        grave.snapshot(row.snapshot(), row.snapshotXp());
        grave.state(state);
        grave.placed(row.placed());
        grave.warned(row.warned());
        grave.loadTrusted(Grave.decodeTrusted(row.trusted()));
        return grave;
    }

    /** Validates and shows the graves of every currently loaded chunk, each on its region's thread. */
    public void showLoaded() {
        for (final Grave grave : List.copyOf(this.registry.all())) {
            final Location at = grave.base().center();
            if (at != null && grave.placed() && grave.base().isLoaded()) {
                this.threads.atLocation(at, () -> this.onChunkReady(grave));
            }
        }
    }

    /**
     * Called once the chunk of a grave's tombstone is loaded: shows the text, puts the blocks of an
     * expired grave back (if that couldn't happen while the chunk was unloaded), and repairs a
     * tombstone that a rollback removed. On the thread of the chunk's region.
     */
    public void onChunkReady(final Grave grave) {
        if (this.registry.byId(grave.id()) != grave || !grave.placed() || !grave.base().ownedHere()) {
            return;
        }
        if (!grave.isActive()) {
            if (this.storage.writable() && this.restoreBlocks(grave, null)) {
                this.save(grave);
            }
            return;
        }
        if (this.tombstoneIntact(grave)) {
            this.broken.remove(grave.id());
            this.displays.show(grave);
            return;
        }
        if (this.originalsBack(grave)) {
            // Something (e.g. a CoreProtect rollback) put the original blocks back: build the tombstone again.
            this.registry.unindex(grave);
            this.placeBlocks(grave, this.placedBaseData(grave), null, 0f, ActionLog.AUTOMATIC);
            this.registry.index(grave);
            this.broken.remove(grave.id());
            this.displays.show(grave);
            this.action("GRAVE_REBUILT", null, grave, entry -> { });
            this.logger.info("Rebuilt the tombstone of grave " + grave.id() + " of " + grave.ownerName() + " (its blocks had been reset).");
            return;
        }
        if (this.broken.add(grave.id())) {
            this.logger.warn("The tombstone of grave " + grave.id() + " of " + grave.ownerName() + " at " + grave.base()
                + " is missing or was changed. The items are safe; staff can use /grave restore.");
        }
        this.displays.hide(grave.id());
    }

    private boolean tombstoneIntact(final Grave grave) {
        final Block base = grave.base().block();
        return base != null && isBlock(base, grave.placedBase()) && base.getRelative(BlockFace.UP).getType() == Material.PLAYER_HEAD;
    }

    /** The block key of stored block data: {@code minecraft:stone_brick_wall[up=true]} is {@code minecraft:stone_brick_wall}. */
    static @Nullable NamespacedKey blockKey(final String blockData) {
        final int bracket = blockData.indexOf('[');
        return NamespacedKey.fromString((bracket < 0 ? blockData : blockData.substring(0, bracket)).trim().toLowerCase(Locale.ROOT));
    }

    /** True if the block is of the type the stored block data names (its state may differ). */
    private static boolean isBlock(final Block block, final String blockData) {
        final NamespacedKey key = blockKey(blockData);
        return key != null && block.getType().getKey().equals(key);
    }

    /**
     * Reads stored block data. If a property can't be read (it changed between game versions), the
     * block type's default state is used, so the block itself still comes back; null if even the
     * type is unknown.
     */
    private @Nullable BlockData parse(final String blockData) {
        try {
            return Bukkit.createBlockData(blockData);
        } catch (final IllegalArgumentException e) {
            final NamespacedKey key = blockKey(blockData);
            final BlockType type = key == null ? null : PluginConfig.blockType(key.asString());
            if (type == null) {
                return null;
            }
            this.logger.warn("Could not read all properties of '" + blockData + "', using the default state of " + key + ".");
            return type.createBlockData();
        }
    }

    /** The base block this grave placed: an upper slab or a wall post, as when it was created. */
    private BlockData placedBaseData(final Grave grave) {
        final BlockData data = this.parse(grave.placedBase());
        if (data == null) {
            return this.config.baseBlockData();
        }
        if (data instanceof final Slab slab && grave.style() == TombstoneStyle.SLAB) {
            slab.setType(Slab.Type.TOP);
        }
        if (data instanceof final Wall wall) {
            wall.setUp(true);
        }
        return data;
    }

    private boolean originalsBack(final Grave grave) {
        final Block base = grave.base().block();
        return base != null && base.getBlockData().getAsString().equals(grave.originalBase())
            && base.getRelative(BlockFace.UP).getBlockData().getAsString().equals(grave.originalHead());
    }

    // ================================================================== creating

    /**
     * Turns the death drops into a grave, if this death gets one: not with keepInventory, not when
     * nothing (or only experience) would drop, not in the void, not without the loot permission, and
     * not while the storage is unavailable. Otherwise the drops stay untouched (vanilla).
     */
    public @Nullable Grave handleDeath(final PlayerDeathEvent event) {
        final Player player = event.getPlayer();
        final List<ItemStack> drops = event.getDrops();
        drops.removeIf(stack -> stack == null || stack.isEmpty());
        if (event.getKeepInventory() || drops.isEmpty() || event.getDamageSource().getDamageType() == DamageType.OUT_OF_WORLD
            || !Permissions.has(player, Permissions.LOOT)) {
            return null;
        }
        if (!this.storage.writable()) {
            this.logger.warn("No grave for " + player.getName() + ": the storage is " + this.storage.state() + ". Their items dropped.");
            this.notCreated(player, drops, "storage-unavailable");
            this.later(player, Msg.of("ograves.grave.unavailable"));
            return null;
        }
        final Location at = player.getLocation();
        final World world = at.getWorld();
        final UUID worldId = world.getUID();
        final PlacementFinder.Spot spot = PlacementFinder.find(at.getBlockX(), at.getBlockY(), at.getBlockZ(), world.getMinHeight(),
            world.getMaxHeight(), this.config.searchRadius(),
            // Only blocks of this region (Folia: the death's thread can't touch another region's blocks; such spots count as no room).
            (x, y, z) -> this.registry.at(new BlockPos(worldId, x, y, z)) == null && Bukkit.isOwnedByCurrentRegion(world, x >> 4, z >> 4)
                && BlockRules.replaceable(world.getBlockAt(x, y, z)));
        if (spot == null) {
            this.logger.warn("No room for a grave for " + player.getName() + " at " + world.getName() + " " + at.getBlockX() + ", "
                + at.getBlockY() + ", " + at.getBlockZ() + ". Their items dropped.");
            this.notCreated(player, drops, "no-room");
            this.later(player, Msg.of("ograves.grave.no-room"));
            return null;
        }

        // Remember which slot every dropped stack came from, so the owner gets it back in the same place.
        final PlayerInventory inventory = player.getInventory();
        final ItemStack[] slots = new ItemStack[GraveItem.RESTORABLE_SLOTS];
        for (int i = 0; i < slots.length; i++) {
            slots[i] = inventory.getItem(i);
        }
        final boolean[] used = new boolean[slots.length];
        final List<GraveItem> items = new ArrayList<>(drops.size());
        for (final ItemStack drop : drops) {
            int slot = GraveItem.NO_SLOT;
            for (int i = 0; i < slots.length; i++) {
                final ItemStack there = slots[i];
                if (!used[i] && there != null && !there.isEmpty() && there.getAmount() == drop.getAmount() && there.isSimilar(drop)) {
                    used[i] = true;
                    slot = i;
                    break;
                }
            }
            items.add(new GraveItem(slot, drop.clone()));
        }

        final Block base = world.getBlockAt(spot.x(), spot.y(), spot.z());
        final BlockData baseData = this.config.baseBlockData();
        if (baseData instanceof final Waterlogged waterlogged && base.getBlockData() instanceof final Levelled water
            && base.getType() == Material.WATER && water.getLevel() == 0) {
            waterlogged.setWaterlogged(true); // looks natural under water; the water comes back afterwards anyway
        }
        final long now = System.currentTimeMillis();
        final Grave grave = new Grave(UUID.randomUUID(), player.getUniqueId(), player.getName(), BlockPos.of(base), world.getName(),
            this.config.style(), baseData.getAsString(), base.getBlockData().getAsString(),
            base.getRelative(BlockFace.UP).getBlockData().getAsString(), now, now + this.config.expiryMinutes() * MINUTE);
        grave.items(items);
        grave.xp(event.getDroppedExp());
        grave.snapshot(GraveItems.encode(items), event.getDroppedExp());
        try {
            this.placeBlocks(grave, baseData, player.getPlayerProfile(), at.getYaw(), player.getName());
            this.registry.add(grave);
            this.save(grave);
        } catch (final RuntimeException e) {
            // Undo, so the items aren't both in a grave and on the ground; the caller lets them drop.
            this.registry.remove(grave);
            this.restoreBlocks(grave, player);
            throw e;
        }

        // From here on the grave exists: the drops are cleared, nothing below may lose them.
        drops.clear();
        event.setDroppedExp(0);
        this.displays.show(grave);
        this.action("GRAVE_CREATED", player, grave, entry -> entry.items("items", GraveItems.stacks(grave.items())).with("xp", grave.xp()));
        this.logger.info("Created grave " + grave.id() + " for " + player.getName() + " (" + player.getUniqueId() + ") at " + world.getName()
            + " " + spot.x() + ", " + spot.y() + ", " + spot.z() + " with " + grave.itemCount() + " item(s) and " + grave.xp() + " xp.");
        this.later(player, Msg.of("ograves.grave.created",
            Argument.component("location", this.clickableLocation(player, grave)),
            Argument.component("time", this.texts.duration(Duration.ofMinutes(this.config.expiryMinutes()), player.locale()))));
        return grave;
    }

    /** Sends a message one tick later on the player's thread, so it appears after the death message; dropped if they left. */
    private void later(final Player player, final Component message) {
        this.threads.laterOnPlayer(player, () -> player.sendMessage(message), null, 1);
    }

    /** The grave's location; clickable (teleport) for staff who may teleport. */
    public Component clickableLocation(final CommandSender viewer, final Grave grave) {
        final Component location = this.texts.location(grave);
        if (viewer instanceof Player && Permissions.has(viewer, Permissions.TP) && grave.placed()) {
            return location.color(Palette.PRIMARY)
                .clickEvent(ClickEvent.runCommand("/grave tp " + grave.id()))
                .hoverEvent(HoverEvent.showText(Msg.of("ograves.list.click-tp")));
        }
        return location;
    }

    /**
     * Builds the tombstone: the base block and the player head above it. The head carries the
     * grave id as a hidden tag. The replaced blocks are logged in CoreProtect.
     */
    private void placeBlocks(final Grave grave, final BlockData baseData, final @Nullable PlayerProfile profile, final float yaw,
                             final String actor) {
        final Block base = grave.base().block();
        if (base == null) {
            return;
        }
        final Block head = base.getRelative(BlockFace.UP);
        final BlockState oldBase = base.getState();
        final BlockState oldHead = head.getState();
        base.setType(baseData.getMaterial(), false); // the type first, so the block's state matches right away
        base.setBlockData(baseData, false);
        grave.placed(true); // from now on restoreBlocks can undo this
        final BlockData headData = Material.PLAYER_HEAD.createBlockData();
        if (headData instanceof final Rotatable rotatable) {
            rotatable.setRotation(rotation(yaw));
        }
        head.setType(Material.PLAYER_HEAD, false); // creates the head's block entity
        head.setBlockData(headData, false);
        final BlockState state = head.getState();
        if (state instanceof final Skull skull) {
            try {
                final PlayerProfile skin = profile != null ? profile : Bukkit.createProfile(grave.owner(), grave.ownerName());
                skull.setProfile(ResolvableProfile.resolvableProfile(skin));
            } catch (final RuntimeException e) {
                // The head works without a skin (it shows the default one).
                this.logger.debug("Could not set the head skin of grave " + grave.id() + ": " + e);
            }
            skull.getPersistentDataContainer().set(this.markerKey, PersistentDataType.STRING, grave.id().toString());
            skull.update(true, false);
        }
        this.logReplaced(actor, oldBase, base);
        this.logReplaced(actor, oldHead, head);
    }

    /** Tells the block logger that {@code actor} replaced {@code before} with what {@code block} is now (air is never "placed" or "removed"). */
    private void logReplaced(final String actor, final BlockState before, final Block block) {
        final BlockLog log = this.blockLog;
        if (!before.getType().isAir()) {
            log.removed(actor, before);
        }
        if (!block.getType().isAir()) {
            log.placed(actor, block.getState());
        }
    }

    /** The 16-step head rotation closest to the direction the player was facing. */
    static BlockFace rotation(final float yaw) {
        final float normalized = ((yaw % 360f) + 360f) % 360f;
        return ROTATIONS.get(Math.round(normalized / 22.5f) % 16);
    }

    /** The yaw a head rotation stands for (0 = south, 90 = west); 0 for faces that aren't a head rotation. */
    public static float yaw(final BlockFace rotation) {
        final int index = ROTATIONS.indexOf(rotation);
        return index < 0 ? 0f : index * 22.5f;
    }

    /**
     * Puts the original blocks back and removes the tombstone, if its chunk is loaded and this thread
     * owns it. Blocks that are no longer ours (changed by something else) are left alone. Returns true if done.
     */
    private boolean restoreBlocks(final Grave grave, final @Nullable CommandSender who) {
        final String actor = actorName(who);
        if (!grave.placed()) {
            return true;
        }
        if (!grave.base().ownedHere()) {
            return false;
        }
        final Block base = grave.base().block();
        if (base == null) {
            return false;
        }
        final Block head = base.getRelative(BlockFace.UP);
        if (head.getType() == Material.PLAYER_HEAD) {
            this.restoreBlock(head, grave.originalHead(), actor);
        } else {
            this.logger.warn("The head of grave " + grave.id() + " at " + grave.head() + " was already gone; left as is.");
        }
        if (isBlock(base, grave.placedBase())) {
            this.restoreBlock(base, grave.originalBase(), actor);
        } else {
            this.logger.warn("The base block of grave " + grave.id() + " at " + grave.base() + " was already changed; left as is.");
        }
        this.registry.unindex(grave);
        grave.placed(false);
        this.broken.remove(grave.id());
        this.displays.hide(grave.id());
        return true;
    }

    private void restoreBlock(final Block block, final String original, final String actor) {
        BlockData data = this.parse(original);
        if (data == null) {
            this.logger.warn("The original block '" + original + "' at " + BlockPos.of(block) + " no longer exists in the game, using air.");
            data = Material.AIR.createBlockData();
        }
        final BlockState before = block.getState();
        block.setType(data.getMaterial(), false); // the type first, so the block's state matches right away
        block.setBlockData(data, true);
        this.logReplaced(actor, before, block);
    }

    /**
     * Restores the blocks now, or as soon as the chunk is loaded (it is loaded for that, if the world
     * exists). {@code who} took the tombstone away; null: nobody in particular (#oGraves).
     */
    private void restoreBlocksSoon(final Grave grave, final @Nullable CommandSender who) {
        if (this.restoreBlocks(grave, who)) {
            return;
        }
        final World world = grave.base().bukkitWorld();
        if (world == null) {
            return; // the world is gone; /grave cleanup removes such graves
        }
        final Location at = grave.base().center();
        world.getChunkAtAsync(grave.base().x() >> 4, grave.base().z() >> 4).thenAccept(chunk -> {
            if (!this.plugin.isEnabled() || at == null) {
                return;
            }
            // The future may complete on any thread: the blocks are changed on their region's thread.
            this.threads.atLocation(at, () -> {
                final boolean registered = this.registry.byId(grave.id()) == grave;
                if (this.restoreBlocks(grave, who) && registered) {
                    this.save(grave);
                }
            });
        });
    }

    /** True if this block is (part of) a tombstone that carries our hidden tag; works without the storage. */
    public boolean isMarked(final Block block) {
        final Block head = block.getType() == Material.PLAYER_HEAD ? block : block.getRelative(BlockFace.UP);
        if (head.getType() != Material.PLAYER_HEAD) {
            return false;
        }
        return head.getState(false) instanceof final TileState tile
            && tile.getPersistentDataContainer().has(this.markerKey, PersistentDataType.STRING);
    }

    // ================================================================== looting

    /** May this player loot the grave: the owner or a trusted player, with the loot permission, while it's active. */
    public boolean mayLoot(final Player player, final Grave grave) {
        return grave.isActive() && grave.mayLoot(player.getUniqueId()) && Permissions.has(player, Permissions.LOOT);
    }

    /** May this player use the item menu: anyone who may loot, plus staff with the open permission (also expired graves). */
    public boolean mayOpen(final Player player, final Grave grave) {
        return this.mayLoot(player, grave) || Permissions.has(player, Permissions.OPEN);
    }

    /**
     * Right-click: tells the player whose grave it is, or gives the items back (owner and trusted
     * players). One step on the thread that owns both the player and the tombstone (the click's).
     */
    public void quickLoot(final Player player, final Grave grave) {
        if (!this.mayLoot(player, grave)) {
            this.notYours(player, grave);
            return;
        }
        if (!this.checkWritable(player) || this.unreadable(player, grave)) {
            return;
        }
        if (!grave.base().ownedHere() || !Bukkit.isOwnedByCurrentRegion(player)) {
            Texts.send(player, Msg.of("ograves.grave.too-far"), Sounds.ERROR);
            return;
        }
        final boolean owner = grave.isOwner(player);
        final PlayerInventory inventory = player.getInventory();
        final ItemStack[] before = new ItemStack[GraveItem.RESTORABLE_SLOTS];
        for (int i = 0; i < before.length; i++) {
            before[i] = inventory.getItem(i);
        }
        final LootPlanner.Result plan = LootPlanner.plan(before, grave.items(), owner);
        final int xp = grave.xp();
        if (!plan.tookAnything() && xp == 0) {
            Texts.send(player, Msg.of("ograves.loot.inventory-full"), Sounds.ERROR);
            return;
        }
        this.apply(inventory, before, plan.inventory());
        grave.items(plan.remaining());
        if (xp > 0) {
            player.giveExp(xp);
            grave.xp(0);
        }
        if (grave.items().isEmpty()) {
            Texts.send(player, Msg.of(owner ? "ograves.loot.all" : "ograves.loot.all-other", Argument.string("owner", grave.ownerName())),
                Sounds.RECEIVE);
        } else {
            Texts.send(player, Msg.of("ograves.loot.partly",
                Argument.component("count", this.texts.number(grave.itemCount(), player.locale()))), Sounds.RECEIVE);
        }
        this.afterLoot(player, grave, plan.taken(), xp, owner ? LootKind.OWNER : LootKind.TRUSTED);
    }

    /** "This is Steve's grave." for players who may not loot it. */
    public void notYours(final Player player, final Grave grave) {
        if (!grave.isActive()) {
            Texts.send(player, Msg.of("ograves.grave.expired"), Sounds.ERROR);
        } else if (grave.mayLoot(player.getUniqueId())) {
            Texts.send(player, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
        } else {
            Texts.send(player, Msg.of("ograves.grave.not-yours", Argument.string("owner", grave.ownerName())), Sounds.ERROR);
        }
    }

    private boolean unreadable(final Player player, final Grave grave) {
        if (grave.unreadable()) {
            Texts.send(player, Msg.of("ograves.grave.unreadable"), Sounds.ERROR);
            return true;
        }
        return false;
    }

    /** Opens the item menu (sneak + right-click, or /grave open for staff). */
    public void openMenu(final Player player, final Grave grave) {
        if (!this.mayOpen(player, grave)) {
            this.notYours(player, grave);
            return;
        }
        if (this.unreadable(player, grave)) {
            return;
        }
        this.menus.open(player, grave, 0);
    }

    /**
     * A click on an item in the menu: takes that stack into the player's inventory. Everything is
     * checked again at the moment of the click; {@code shown} must still be the stack at that
     * position (otherwise the menu was stale and is refreshed instead). On the player's thread; a
     * grave in another region (a staff member's menu from afar) hands the stack over in two steps.
     */
    public void takeFromMenu(final Player player, final UUID graveId, final int index, final @Nullable ItemStack shown) {
        final Grave grave = this.registry.byId(graveId);
        if (grave == null) {
            this.menus.closeFor(player);
            Texts.send(player, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return;
        }
        if (!this.mayOpen(player, grave)) {
            this.menus.closeFor(player);
            this.notYours(player, grave);
            return;
        }
        if (!this.checkWritable(player) || this.unreadable(player, grave)) {
            this.menus.closeFor(player);
            return;
        }
        final LootKind kind = grave.isOwner(player) ? LootKind.OWNER
            : grave.mayLoot(player.getUniqueId()) && grave.isActive() ? LootKind.TRUSTED : LootKind.STAFF;
        if (!this.onGravesThread(grave) || !Bukkit.isOwnedByCurrentRegion(player)) {
            final ItemStack expected = shown == null ? null : shown.clone();
            this.onGraveThread(grave, () -> this.handOverFromMenu(player, grave, index, expected, kind));
            return;
        }
        final List<GraveItem> items = grave.items();
        if (index < 0 || index >= items.size() || shown == null || !items.get(index).item().isSimilar(shown)
            || items.get(index).item().getAmount() != shown.getAmount()) {
            this.menus.refresh(grave);
            return;
        }
        final PlayerInventory inventory = player.getInventory();
        final ItemStack[] before = new ItemStack[GraveItem.RESTORABLE_SLOTS];
        for (int i = 0; i < before.length; i++) {
            before[i] = inventory.getItem(i);
        }
        final LootPlanner.Result plan = LootPlanner.plan(before, List.of(items.get(index)), false);
        if (!plan.tookAnything()) {
            Texts.send(player, Msg.of("ograves.loot.inventory-full"), Sounds.ERROR);
            return;
        }
        this.apply(inventory, before, plan.inventory());
        final List<GraveItem> rest = new ArrayList<>(items);
        rest.remove(index);
        rest.addAll(index, plan.remaining());
        grave.items(rest);
        final int xp = grave.xp();
        if (xp > 0) {
            // The experience goes to whoever takes the first item.
            player.giveExp(xp);
            grave.xp(0);
        }
        Threads.forPlayer(player, () -> player.playSound(Sounds.RECEIVE));
        this.afterLoot(player, grave, plan.taken(), xp, kind);
    }

    /**
     * The grave's half of a take from a menu in another region: takes the stack out (saved), then
     * hands it to the player's thread. What doesn't fit, or everything if they left, comes back.
     */
    private void handOverFromMenu(final Player player, final Grave grave, final int index, final @Nullable ItemStack shown,
                                  final LootKind kind) {
        if (this.registry.byId(grave.id()) != grave) {
            this.menus.closeFor(player);
            Texts.send(player, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return;
        }
        if (!this.checkWritable(player)) {
            this.menus.closeFor(player);
            return;
        }
        final List<GraveItem> items = grave.items();
        if (index < 0 || index >= items.size() || shown == null || !items.get(index).item().isSimilar(shown)
            || items.get(index).item().getAmount() != shown.getAmount()) {
            this.menus.refresh(grave);
            return;
        }
        final List<GraveItem> rest = new ArrayList<>(items);
        final GraveItem taken = rest.remove(index);
        final int xp = grave.xp(); // the experience goes to whoever takes the first item
        final HandOver handOver = this.startHandOver(grave, rest, List.of(taken), xp);
        this.toPlayer(player, () -> {
            if (this.handOvers.remove(handOver.id()) == null) {
                return; // already put back (the plugin is being disabled)
            }
            final PlayerInventory inventory = player.getInventory();
            final ItemStack[] before = new ItemStack[GraveItem.RESTORABLE_SLOTS];
            for (int i = 0; i < before.length; i++) {
                before[i] = inventory.getItem(i);
            }
            final LootPlanner.Result plan = LootPlanner.plan(before, handOver.items(), false);
            if (!plan.tookAnything()) {
                Texts.send(player, Msg.of("ograves.loot.inventory-full"), Sounds.ERROR);
                this.onGraveThread(grave, () -> this.endHandOver(handOver, handOver.items(), handOver.xp(), index));
                return;
            }
            this.apply(inventory, before, plan.inventory());
            if (xp > 0) {
                player.giveExp(xp);
            }
            Threads.forPlayer(player, () -> player.playSound(Sounds.RECEIVE));
            final List<ItemStack> got = plan.taken();
            final List<GraveItem> back = plan.remaining();
            this.onGraveThread(grave, () -> {
                final Grave current = this.endHandOver(handOver, back, 0, index);
                if (current != null) {
                    this.afterLoot(player, current, got, xp, kind);
                }
            });
        }, () -> this.returnHandOver(handOver, index));
    }

    /**
     * Takes {@code out} (and {@code xp}) out of the grave, which keeps {@code rest}, and saves it, so
     * the items can never be in the grave and with the player at the same time. Grave's thread.
     */
    private HandOver startHandOver(final Grave grave, final List<GraveItem> rest, final List<GraveItem> out, final int xp) {
        final HandOver handOver = new HandOver(UUID.randomUUID(), grave, List.copyOf(out), xp);
        grave.items(rest);
        grave.xp(grave.xp() - xp);
        grave.handOverStarted();
        this.handOvers.put(handOver.id(), handOver);
        this.save(grave);
        this.menus.refresh(grave);
        return handOver;
    }

    /** The player left before the items arrived: they go back into the grave (on its thread). */
    private void returnHandOver(final HandOver handOver, final int index) {
        if (this.handOvers.remove(handOver.id()) != null) {
            this.onGraveThread(handOver.grave(), () -> this.endHandOver(handOver, handOver.items(), handOver.xp(), index));
        }
    }

    /**
     * Ends a hand-over on the grave's thread: {@code back} and {@code xpBack} go back into the grave
     * (at {@code index}, where they were). Returns the grave as it is loaded now (a reload may have
     * replaced the object), or null if it is gone; then what comes back is dropped at the tombstone
     * instead, so no item is ever deleted.
     */
    private @Nullable Grave endHandOver(final HandOver handOver, final List<GraveItem> back, final int xpBack, final int index) {
        handOver.grave().handOverEnded();
        final Grave current = this.registry.byId(handOver.grave().id());
        if (back.isEmpty() && xpBack == 0) {
            return current;
        }
        if (current == null) {
            this.dropAtGrave(handOver.grave(), back);
            return null;
        }
        final List<GraveItem> items = new ArrayList<>(current.items());
        items.addAll(Math.max(0, Math.min(index, items.size())), back);
        current.items(items);
        current.xp(current.xp() + xpBack);
        this.save(current);
        this.menus.refresh(current);
        return current;
    }

    /** Last resort for items that can't go back into their grave (it is gone): they drop at the tombstone. */
    private void dropAtGrave(final Grave grave, final List<GraveItem> items) {
        final Location at = grave.base().center();
        final List<ItemStack> stacks = GraveItems.stacks(items);
        this.logger.warn("Grave " + grave.id() + " of " + grave.ownerName() + " was gone when " + GraveItems.countStacks(stacks)
            + " item(s) came back to it; they were dropped at " + grave.base() + ".");
        if (at != null) {
            this.threads.atLocation(at, () -> stacks.forEach(stack -> at.getWorld().dropItemNaturally(at, stack)));
        }
    }

    /**
     * On disable: every hand-over that hasn't arrived goes back into its grave right away (Folia:
     * the regions have stopped then, so nothing else can touch the graves), before the storage closes.
     */
    public void returnHandOvers() {
        for (final UUID id : List.copyOf(this.handOvers.keySet())) {
            final HandOver handOver = this.handOvers.remove(id);
            if (handOver != null) {
                this.endHandOver(handOver, handOver.items(), handOver.xp(), Integer.MAX_VALUE);
            }
        }
    }

    /** Writes the slots that changed. */
    private void apply(final PlayerInventory inventory, final ItemStack[] before, final @Nullable ItemStack[] after) {
        for (int i = 0; i < after.length; i++) {
            final ItemStack old = before[i] == null || before[i].isEmpty() ? null : before[i];
            if (!Objects.equals(old, after[i])) {
                inventory.setItem(i, after[i]);
            }
        }
    }

    /** Logs the loot, tells the owner, and removes the grave once it's empty. */
    private void afterLoot(final Player looter, final Grave grave, final List<ItemStack> taken, final int xp, final LootKind kind) {
        this.log(grave, looter.getUniqueId(), looter.getName(), kind, taken, xp);
        if (grave.placed()) {
            // CoreProtect only logs item moves for real containers: the loot shows up as a click on the head.
            final Location head = grave.head().center();
            if (head != null) {
                this.blockLog.interaction(looter.getName(), head.toBlockLocation());
            }
        }
        final boolean emptied = grave.isEmpty();
        this.action("GRAVE_LOOTED", looter, grave, entry -> entry.with("kind", kind.id()).items("items", taken).with("xp", xp)
            .with("emptied", emptied));
        final int count = GraveItems.countStacks(taken);
        if (!grave.isOwner(looter) && this.config.notifyLooted() && count > 0) {
            this.notifyOwner(grave, locale -> Msg.of("ograves.notify.looted",
                Argument.string("player", looter.getName()),
                Argument.component("count", this.texts.number(count, locale)),
                Argument.component("location", this.texts.location(grave))), true, null);
        }
        if (this.config.lootParticles() && grave.placed()) {
            final Location head = grave.head().center();
            if (head != null) {
                head.getWorld().spawnParticle(Particle.SOUL, head.add(0, 0.3, 0), 8, 0.2, 0.2, 0.2, 0.02);
            }
        }
        if (grave.isEmpty() && !grave.handingOver()) {
            this.logger.info(looter.getName() + " emptied grave " + grave.id() + " of " + grave.ownerName() + ".");
            this.finish(grave, GraveState.LOOTED, looter);
        } else {
            this.save(grave);
            this.menus.refresh(grave);
        }
    }

    private void log(final Grave grave, final UUID looter, final String looterName, final LootKind kind, final List<ItemStack> taken,
                     final int xp) {
        if ((taken.isEmpty() && xp == 0) || !this.config.logHistory()) {
            return; // logging.history off: no new loot entries (the action log still has the line)
        }
        final BlockPos at = grave.base();
        this.storage.loots().add(new LootRecord(0, grave.id(), System.currentTimeMillis(), looter, looterName, grave.owner(),
            grave.ownerName(), kind.id(), GraveItems.encodeStacks(taken), GraveItems.countStacks(taken), xp,
            at.world(), at.x(), at.y(), at.z()));
    }

    // ================================================================== action log

    /** The name logged for {@code who}: the player, or {@code #oGraves} for the console and automatic actions (null). */
    static String actorName(final @Nullable CommandSender who) {
        return who == null ? ActionLog.AUTOMATIC : ActionLog.actorName(who);
    }

    /**
     * One line in the action log about {@code grave}, done by {@code who} (null: #oGraves). Nothing
     * happens while {@code logging.files} is off; a failure never stops the action.
     */
    private void action(final String action, final @Nullable CommandSender who, final Grave grave, final Consumer<ActionLog.Entry> fields) {
        final ActionLog log = this.actions;
        if (log == null || !log.enabled()) {
            return;
        }
        try {
            final ActionLog.Entry entry = who == null ? log.automatic(action) : log.entry(action, who);
            entry.at(grave.base()).with("grave", grave.id()).player("owner", grave.ownerName(), grave.owner());
            fields.accept(entry);
            entry.write();
        } catch (final RuntimeException e) {
            this.logger.warn("Could not write the action log line " + action + " for grave " + grave.id() + "; the action itself was done", e);
        }
    }

    /** A death that got no grave although it would have: the items dropped like in vanilla. Logged for "where are my items?". */
    public void notCreated(final Player player, final List<ItemStack> drops, final String reason) {
        final ActionLog log = this.actions;
        if (log == null || !log.enabled()) {
            return;
        }
        try {
            log.entry("GRAVE_NOT_CREATED", player).at(BlockPos.of(player.getLocation().getBlock())).with("reason", reason)
                .items("dropped", drops).write();
        } catch (final RuntimeException e) {
            this.logger.warn("Could not write the action log line GRAVE_NOT_CREATED for " + player.getName(), e);
        }
    }

    // ================================================================== finished graves (history)

    /**
     * Gives a finished grave's items again, as they were at death (its snapshot), to {@code receiver}:
     * for staff after a bug or a dispute. The command asked for confirmation first, since the items
     * were already taken once. Logged like a restore; the grave stays in the history as restored.
     * The items are given on the receiver's thread; if they left first, nothing is given.
     */
    public boolean restoreFinished(final CommandSender actor, final GraveRecord record, final Player receiver) {
        if (!Permissions.has(actor, Permissions.RESTORE)) {
            Texts.send(actor, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        if (!record.finished()) {
            Texts.send(actor, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return false;
        }
        final Long lastRestore = this.restoredAgain.get(record.id());
        if (lastRestore != null && record.finishedAt() < lastRestore) {
            // Two staff members confirmed the same grave: only the first one gives the items.
            Texts.send(actor, Msg.of("ograves.history.restore-stale", Argument.string("owner", record.ownerName())), Sounds.ERROR);
            return false;
        }
        if (!this.checkWritable(actor)) {
            return false;
        }
        final List<GraveItem> items;
        try {
            items = GraveItems.decode(record.snapshot());
        } catch (final IllegalArgumentException e) {
            this.logger.warn("The snapshot of grave " + record.id() + " of " + record.ownerName() + " can't be read: " + e.getMessage());
            Texts.send(actor, Msg.of("ograves.grave.unreadable"), Sounds.ERROR);
            return false;
        }
        // Claimed at once, so two staff members confirming at the same moment (on different threads) can't both give it.
        final long now = System.currentTimeMillis();
        final boolean[] stale = new boolean[1];
        this.restoredAgain.compute(record.id(), (id, last) -> {
            if (last != null && record.finishedAt() < last) {
                stale[0] = true;
                return last;
            }
            return now;
        });
        if (stale[0]) {
            Texts.send(actor, Msg.of("ograves.history.restore-stale", Argument.string("owner", record.ownerName())), Sounds.ERROR);
            return false;
        }
        this.toPlayer(receiver, () -> this.giveFinished(actor, record, receiver, items, now), () -> {
            this.restoredAgain.remove(record.id(), now);
            Texts.send(actor, Msg.of("ograves.history.receiver-left", Argument.string("player", receiver.getName())), Sounds.ERROR);
        });
        return true;
    }

    /** The receiver's half of {@link #restoreFinished}: gives the snapshot, then records the restore. Receiver's thread. */
    private void giveFinished(final CommandSender actor, final GraveRecord record, final Player receiver, final List<GraveItem> items,
                              final long now) {
        final PlayerInventory inventory = receiver.getInventory();
        final ItemStack[] before = new ItemStack[GraveItem.RESTORABLE_SLOTS];
        for (int i = 0; i < before.length; i++) {
            before[i] = inventory.getItem(i);
        }
        final LootPlanner.Result plan = LootPlanner.plan(before, items, record.owner().equals(receiver.getUniqueId()));
        this.apply(inventory, before, plan.inventory());
        final List<ItemStack> droppedStacks = GraveItems.stacks(plan.remaining());
        for (final ItemStack left : droppedStacks) {
            // Never delete items: what doesn't fit lands at the receiver's feet.
            receiver.getWorld().dropItemNaturally(receiver.getLocation(), left);
        }
        final int dropped = droppedStacks.stream().mapToInt(ItemStack::getAmount).sum();
        if (record.snapshotXp() > 0) {
            receiver.giveExp(record.snapshotXp());
        }
        final List<ItemStack> all = GraveItems.stacks(items);
        final BlockPos at = new BlockPos(record.world(), record.x(), record.y(), record.z());
        if (this.config.logHistory()) {
            this.storage.loots().add(new LootRecord(0, record.id(), System.currentTimeMillis(), receiver.getUniqueId(), receiver.getName(),
                record.owner(), record.ownerName(), LootKind.RESTORE.id(), GraveItems.encodeStacks(all), GraveItems.countStacks(all),
                record.snapshotXp(), at.world(), at.x(), at.y(), at.z()));
        }
        final ActionLog log = this.actions;
        if (log != null && log.enabled()) {
            try {
                log.entry("GRAVE_RESTORED", actor).at(at).with("grave", record.id()).player("owner", record.ownerName(), record.owner())
                    .player("receiver", receiver.getName(), receiver.getUniqueId()).with("from", "history").with("was", record.state())
                    .items("items", all).with("xp", record.snapshotXp()).items("dropped", droppedStacks).write();
            } catch (final RuntimeException e) {
                this.logger.warn("Could not write the action log line GRAVE_RESTORED for grave " + record.id(), e);
            }
        }
        // Stays in the history, now as restored by this staff member.
        this.storage.graves().save(new GraveRecord(record.id(), record.owner(), record.ownerName(), record.world(), record.worldName(),
            record.x(), record.y(), record.z(), record.style(), record.placedBase(), record.originalBase(), record.originalHead(),
            record.contents(), record.xp(), record.createdAt(), record.expiresAt(), GraveState.RESTORED.id(), false, record.warned(),
            record.trusted(), record.snapshot(), record.snapshotXp(), now, actorName(actor),
            actor instanceof final Player player ? player.getUniqueId() : null));
        Texts.send(receiver, Msg.of("ograves.staff.restored-to-you", Argument.string("owner", record.ownerName())), Sounds.RECEIVE);
        if (actor != receiver) {
            Texts.send(actor, Msg.of("ograves.staff.restored", Argument.string("owner", record.ownerName()),
                Argument.string("player", receiver.getName())), Sounds.SUCCESS);
        }
        if (dropped > 0) {
            Texts.send(receiver, Msg.of("ograves.staff.dropped", Argument.component("count", this.texts.number(dropped, receiver.locale()))),
                null);
        }
        this.logger.info(actor.getName() + " restored finished grave " + record.id() + " of " + record.ownerName() + " (" + record.state()
            + ") again from its snapshot to " + receiver.getName() + " (" + GraveItems.count(items) + " item(s), " + record.snapshotXp()
            + " xp" + (dropped > 0 ? ", " + dropped + " dropped at their feet" : "") + ").");
    }

    // ================================================================== trust

    /** The grave a trust command is about: the one the player looks at, otherwise their newest active grave. */
    public @Nullable Grave trustTarget(final Player owner) {
        final Grave looked = this.target(owner);
        if (looked != null && looked.isOwner(owner) && looked.isActive()) {
            return looked;
        }
        return this.registry.ofOwner(owner.getUniqueId()).stream().filter(Grave::isActive)
            .max(Comparator.comparingLong(Grave::createdAt)).orElse(null);
    }

    /** Lets {@code target} loot one of the owner's graves. From the owner's thread; changed on the grave's. */
    public boolean trust(final Player owner, final Grave grave, final UUID target, final String targetName) {
        if (!Permissions.has(owner, Permissions.TRUST)) {
            Texts.send(owner, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        return this.onGraveThreadResult(grave, () -> this.trustNow(owner, grave, target, targetName));
    }

    private boolean trustNow(final Player owner, final Grave grave, final UUID target, final String targetName) {
        if (!this.canChangeTrust(owner, grave)) {
            return false;
        }
        if (target.equals(owner.getUniqueId())) {
            Texts.send(owner, Msg.of("ograves.trust.self"), Sounds.ERROR);
            return false;
        }
        if (!grave.trust(target, targetName)) {
            Texts.send(owner, Msg.of("ograves.trust.already", Argument.string("player", targetName)), Sounds.ERROR);
            return false;
        }
        this.save(grave);
        Texts.send(owner, Msg.of("ograves.trust.added", Argument.string("player", targetName),
            Argument.component("location", this.texts.location(grave))), Sounds.SUCCESS);
        final Player online = Bukkit.getPlayer(target);
        if (online != null) {
            Texts.send(online, Msg.of("ograves.trust.received", Argument.string("owner", owner.getName()),
                Argument.component("location", this.texts.location(grave))), Sounds.RECEIVE);
        }
        this.action("GRAVE_TRUSTED", owner, grave, entry -> entry.player("player", targetName, target));
        this.logger.info(owner.getName() + " trusted " + targetName + " (" + target + ") for grave " + grave.id() + ".");
        return true;
    }

    public boolean untrust(final Player owner, final Grave grave, final UUID target, final String targetName) {
        if (!Permissions.has(owner, Permissions.TRUST)) {
            Texts.send(owner, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        return this.onGraveThreadResult(grave, () -> this.untrustNow(owner, grave, target, targetName));
    }

    private boolean untrustNow(final Player owner, final Grave grave, final UUID target, final String targetName) {
        if (!this.canChangeTrust(owner, grave)) {
            return false;
        }
        if (!grave.untrust(target)) {
            Texts.send(owner, Msg.of("ograves.trust.not-trusted", Argument.string("player", targetName)), Sounds.ERROR);
            return false;
        }
        this.save(grave);
        this.menus.closeViewer(grave, target);
        Texts.send(owner, Msg.of("ograves.trust.removed", Argument.string("player", targetName),
            Argument.component("location", this.texts.location(grave))), Sounds.SUCCESS);
        this.action("GRAVE_UNTRUSTED", owner, grave, entry -> entry.player("player", targetName, target));
        this.logger.info(owner.getName() + " no longer trusts " + targetName + " (" + target + ") for grave " + grave.id() + ".");
        return true;
    }

    /** The grave's half of the checks (the permission was checked on the owner's thread). */
    private boolean canChangeTrust(final Player owner, final Grave grave) {
        if (this.registry.byId(grave.id()) != grave) {
            Texts.send(owner, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return false;
        }
        if (!grave.isOwner(owner)) {
            Texts.send(owner, Msg.of("ograves.grave.not-yours", Argument.string("owner", grave.ownerName())), Sounds.ERROR);
            return false;
        }
        if (!grave.isActive()) {
            Texts.send(owner, Msg.of("ograves.grave.expired"), Sounds.ERROR);
            return false;
        }
        return this.checkWritable(owner);
    }

    // ================================================================== expiry

    /**
     * Runs every second on the global thread: hands each grave to its own thread, where it expires,
     * warns its owner and updates its countdown text.
     */
    public void tick() {
        final Set<UUID> shown = this.displays.shownIds();
        for (final UUID id : shown) {
            if (this.registry.byId(id) == null) {
                this.displays.hide(id);
            }
        }
        if (this.registry.isEmpty()) {
            return;
        }
        final long now = System.currentTimeMillis();
        for (final Grave grave : List.copyOf(this.registry.all())) {
            this.onGraveThread(grave, () -> this.tick(grave, now, shown.contains(grave.id())));
        }
    }

    /** One grave's second, on its thread. */
    private void tick(final Grave grave, final long now, final boolean shown) {
        if (this.registry.byId(grave.id()) != grave) {
            return;
        }
        final long warning = this.config.warningMinutes() * MINUTE;
        if (grave.isActive()) {
            if (now >= grave.expiresAt()) {
                this.expire(grave);
            } else if (!grave.warned() && warning > 0 && now >= grave.expiresAt() - warning && this.storage.writable()) {
                grave.warned(true);
                this.save(grave);
                if (this.config.notifyExpiring()) {
                    this.warnOwner(grave);
                }
            }
        }
        if (shown) {
            this.displays.show(grave);
        }
    }

    /** "Your grave at ... expires in 14m 59s." to the owner, if online (a stored warning would be stale); in their language, on their thread. */
    private void warnOwner(final Grave grave) {
        final Player owner = Bukkit.getPlayer(grave.owner());
        if (owner != null) {
            this.threads.onPlayer(owner, () -> Texts.send(owner, Msg.of("ograves.notify.live", Argument.component("message",
                Msg.of("ograves.notify.expiring", Argument.component("location", this.texts.location(grave)),
                    Argument.component("time", this.texts.timeLeft(grave, owner.locale()))))), Sounds.WARN));
        }
    }

    /** Time is up: the tombstone goes, the items stay with the staff. On the grave's thread. */
    public void expire(final Grave grave) {
        if (!grave.isActive() || !this.storage.writable() || grave.handingOver()) {
            return; // tried again next second
        }
        this.menus.closeAll(grave);
        grave.state(GraveState.EXPIRED);
        this.restoreBlocksSoon(grave, null);
        this.save(grave);
        this.action("GRAVE_EXPIRED", null, grave, entry -> entry.items("items", GraveItems.stacks(grave.items())).with("xp", grave.xp()));
        this.logger.info("Grave " + grave.id() + " of " + grave.ownerName() + " expired with " + grave.itemCount() + " item(s) and "
            + grave.xp() + " xp. They are kept for the staff (/grave list expired).");
        if (this.config.notifyExpired()) {
            this.notifyOwner(grave, locale -> Msg.of("ograves.notify.expired",
                Argument.component("location", this.texts.location(grave))), true, Sounds.WARN);
        }
    }

    // ================================================================== staff actions

    /**
     * Gives everything in a grave to a player (the owner by default) and removes the grave. The
     * items are taken out on the grave's thread and given on the receiver's; if the receiver is in
     * another region and leaves before they arrive, they go back into the grave.
     */
    public boolean restore(final CommandSender actor, final Grave grave, final Player receiver) {
        if (!Permissions.has(actor, Permissions.RESTORE)) {
            Texts.send(actor, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        return this.onGraveThreadResult(grave, () -> this.restoreNow(actor, grave, receiver));
    }

    /** What a restore gave: every stack, the experience, and what had to be dropped at the receiver's feet. */
    private record Given(List<ItemStack> all, int items, int xp, List<ItemStack> dropped) {
        int droppedCount() {
            return this.dropped.stream().mapToInt(ItemStack::getAmount).sum();
        }
    }

    private boolean restoreNow(final CommandSender actor, final Grave grave, final Player receiver) {
        if (this.registry.byId(grave.id()) != grave) {
            Texts.send(actor, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return false;
        }
        if (!this.checkWritable(actor)) {
            return false;
        }
        if (grave.unreadable()) {
            Texts.send(actor, Msg.of("ograves.grave.unreadable"), Sounds.ERROR);
            return false;
        }
        if (grave.handingOver()) {
            Texts.send(actor, Msg.of("ograves.grave.busy"), Sounds.WARN);
            return false;
        }
        this.menus.closeAll(grave);
        if (receiver.isOnline() && Bukkit.isOwnedByCurrentRegion(receiver)) {
            final Given given = this.giveRestored(grave, receiver, grave.items(), grave.xp());
            this.restored(actor, grave, receiver, given);
            return true;
        }
        final HandOver handOver = this.startHandOver(grave, List.of(), grave.items(), grave.xp());
        this.toPlayer(receiver, () -> {
            if (this.handOvers.remove(handOver.id()) == null) {
                return; // already put back (the plugin is being disabled)
            }
            final Given given = this.giveRestored(grave, receiver, handOver.items(), handOver.xp());
            this.onGraveThread(grave, () -> {
                final Grave current = this.endHandOver(handOver, List.of(), 0, 0);
                if (current != null) {
                    this.restored(actor, current, receiver, given);
                } else {
                    this.logger.warn("Grave " + grave.id() + " was gone when its restore to " + receiver.getName()
                        + " finished; the items were given.");
                }
            });
        }, () -> {
            this.returnHandOver(handOver, 0);
            Texts.send(actor, Msg.of("ograves.staff.receiver-left", Argument.string("player", receiver.getName())), Sounds.ERROR);
        });
        return true;
    }

    /** The receiver's half of a restore: the items into their inventory (the rest at their feet) and the experience. Receiver's thread. */
    private Given giveRestored(final Grave grave, final Player receiver, final List<GraveItem> items, final int xp) {
        final PlayerInventory inventory = receiver.getInventory();
        final ItemStack[] before = new ItemStack[GraveItem.RESTORABLE_SLOTS];
        for (int i = 0; i < before.length; i++) {
            before[i] = inventory.getItem(i);
        }
        final LootPlanner.Result plan = LootPlanner.plan(before, items, grave.owner().equals(receiver.getUniqueId()));
        this.apply(inventory, before, plan.inventory());
        for (final GraveItem left : plan.remaining()) {
            // Never delete items: what doesn't fit lands at the receiver's feet.
            receiver.getWorld().dropItemNaturally(receiver.getLocation(), left.item());
        }
        if (xp > 0) {
            receiver.giveExp(xp);
        }
        final Given given = new Given(GraveItems.stacks(items), GraveItems.count(items), xp, GraveItems.stacks(plan.remaining()));
        Texts.send(receiver, Msg.of("ograves.staff.restored-to-you", Argument.string("owner", grave.ownerName())), Sounds.RECEIVE);
        if (given.droppedCount() > 0) {
            Texts.send(receiver, Msg.of("ograves.staff.dropped",
                Argument.component("count", this.texts.number(given.droppedCount(), receiver.locale()))), null);
        }
        return given;
    }

    /** The grave's half after the items arrived: logged, reported and finished as restored. Grave's thread. */
    private void restored(final CommandSender actor, final Grave grave, final Player receiver, final Given given) {
        this.log(grave, receiver.getUniqueId(), receiver.getName(), LootKind.RESTORE, given.all(), given.xp());
        if (actor != receiver) {
            Texts.send(actor, Msg.of("ograves.staff.restored", Argument.string("owner", grave.ownerName()),
                Argument.string("player", receiver.getName())), Sounds.SUCCESS);
        }
        if (this.config.notifyRestored() && !grave.owner().equals(receiver.getUniqueId())) {
            this.notifyOwner(grave, locale -> Msg.of("ograves.notify.restored",
                Argument.component("location", this.texts.location(grave)), Argument.string("player", receiver.getName())), true, null);
        }
        final int dropped = given.droppedCount();
        this.logger.info(actor.getName() + " restored grave " + grave.id() + " of " + grave.ownerName() + " to " + receiver.getName()
            + " (" + given.items() + " item(s), " + given.xp() + " xp" + (dropped > 0 ? ", " + dropped + " dropped at their feet" : "") + ").");
        this.action("GRAVE_RESTORED", actor, grave, entry -> entry.player("receiver", receiver.getName(), receiver.getUniqueId())
            .with("from", "grave").items("items", given.all()).with("xp", given.xp()).items("dropped", given.dropped()));
        grave.items(List.of());
        grave.xp(0);
        this.finish(grave, GraveState.RESTORED, actor);
    }

    /** Gives an active grave more time. */
    public boolean extend(final CommandSender actor, final Grave grave, final int minutes) {
        if (!Permissions.has(actor, Permissions.EXTEND)) {
            Texts.send(actor, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        return this.onGraveThreadResult(grave, () -> this.extendNow(actor, grave, minutes));
    }

    private boolean extendNow(final CommandSender actor, final Grave grave, final int minutes) {
        if (this.registry.byId(grave.id()) != grave) {
            Texts.send(actor, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return false;
        }
        if (!grave.isActive()) {
            Texts.send(actor, Msg.of("ograves.staff.extend-expired"), Sounds.ERROR);
            return false;
        }
        if (!this.checkWritable(actor)) {
            return false;
        }
        grave.expiresAt(Math.max(System.currentTimeMillis(), grave.expiresAt()) + minutes * MINUTE);
        grave.warned(false);
        this.save(grave);
        this.displays.show(grave);
        Texts.send(actor, Msg.of("ograves.staff.extended", Argument.string("owner", grave.ownerName()),
            Argument.component("time", this.texts.timeLeft(grave, Texts.localeOf(actor)))), Sounds.SUCCESS);
        this.action("GRAVE_EXTENDED", actor, grave, entry -> entry.with("minutes", minutes).with("expires-at",
            java.time.Instant.ofEpochMilli(grave.expiresAt()).truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
        this.logger.info(actor.getName() + " extended grave " + grave.id() + " of " + grave.ownerName() + " by " + minutes + " minute(s).");
        return true;
    }

    /** Deletes a grave with its items (staff, confirmed before). Changed on the grave's thread. */
    public boolean remove(final CommandSender actor, final Grave grave) {
        if (!Permissions.has(actor, Permissions.REMOVE)) {
            Texts.send(actor, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return false;
        }
        return this.onGraveThreadResult(grave, () -> this.removeNow(actor, grave));
    }

    private boolean removeNow(final CommandSender actor, final Grave grave) {
        if (this.registry.byId(grave.id()) != grave) {
            Texts.send(actor, Msg.of("ograves.grave.gone"), Sounds.ERROR);
            return false;
        }
        if (!this.checkWritable(actor)) {
            return false;
        }
        if (grave.handingOver()) {
            Texts.send(actor, Msg.of("ograves.grave.busy"), Sounds.WARN);
            return false;
        }
        this.logger.info(actor.getName() + " removed grave " + grave.id() + " of " + grave.ownerName() + " at " + grave.worldName() + " "
            + grave.base().x() + ", " + grave.base().y() + ", " + grave.base().z() + " with " + grave.itemCount() + " item(s): "
            + this.describe(grave) + ".");
        this.removed(actor, grave, "remove");
        return true;
    }

    /**
     * Deletes several graves ({@code reason} {@code purge} or {@code cleanup}), each on its own
     * thread. Returns how many, or -1 if the storage isn't writable. A grave whose items are just
     * being handed to a player is skipped (logged); the command can be run again.
     */
    public int removeAll(final CommandSender actor, final Collection<Grave> graves, final String permission, final String reason) {
        if (!Permissions.has(actor, permission)) {
            Texts.send(actor, Msg.of("ograves.common.no-permission"), Sounds.ERROR);
            return -1;
        }
        if (!this.checkWritable(actor)) {
            return -1;
        }
        int removed = 0;
        for (final Grave grave : graves) {
            if (this.registry.byId(grave.id()) == grave) {
                this.onGraveThread(grave, () -> {
                    if (this.registry.byId(grave.id()) != grave || !this.storage.writable()) {
                        return;
                    }
                    if (grave.handingOver()) {
                        this.logger.warn("Did not remove grave " + grave.id() + " of " + grave.ownerName() + " (" + reason
                            + "): its items were just being handed to a player. Run the command again.");
                        return;
                    }
                    this.logger.info(actor.getName() + " removed grave " + grave.id() + " of " + grave.ownerName() + " with "
                        + grave.itemCount() + " item(s): " + this.describe(grave) + ".");
                    this.removed(actor, grave, reason);
                });
                removed++;
            }
        }
        return removed;
    }

    /** "16x minecraft:oak_log, 1x minecraft:diamond_sword" for the log, so removed items stay traceable. */
    private String describe(final Grave grave) {
        final List<String> parts = new ArrayList<>();
        for (final GraveItem item : grave.items()) {
            parts.add(item.item().getAmount() + "x " + item.item().getType().getKey());
        }
        return parts.isEmpty() ? "nothing" : String.join(", ", parts);
    }

    /** A grave deleted by staff: logged with what was lost, then finished as {@code removed}. */
    private void removed(final CommandSender actor, final Grave grave, final String reason) {
        this.action("GRAVE_REMOVED", actor, grave, entry -> entry.with("reason", reason)
            .items("items", GraveItems.stacks(grave.items())).with("xp", grave.xp()));
        this.finish(grave, GraveState.REMOVED, actor);
    }

    /**
     * Takes a grave out of the world for good: menus, text, tombstone (now or when its chunk loads,
     * as {@code who}) and registry. With {@code logging.history} on it stays in the storage as
     * {@code state} (looted, restored or removed) with its snapshot, so staff can see and restore
     * it later ({@code /grave history}); otherwise it is deleted.
     */
    private void finish(final Grave grave, final GraveState state, final @Nullable CommandSender who) {
        this.menus.closeAll(grave);
        this.displays.hide(grave.id());
        this.registry.remove(grave);
        this.broken.remove(grave.id());
        if (grave.placed()) {
            this.restoreBlocksSoon(grave, who);
        }
        if (this.config.logHistory()) {
            this.storage.graves().save(grave.record(state, System.currentTimeMillis(), actorName(who),
                who instanceof final Player player ? player.getUniqueId() : null));
        } else {
            this.storage.graves().delete(grave.id());
        }
    }

    // ================================================================== notifications and joining

    /**
     * Tells the owner about their grave. Online owners get it right away in their language; offline
     * ones, if {@code queueIfOffline}, get it on their next join, stored in the server language.
     */
    public void notifyOwner(final Grave grave, final Function<Locale, Component> message, final boolean queueIfOffline,
                            final @Nullable Sound sound) {
        final Runnable queue = () -> {
            if (queueIfOffline && this.storage.writable()) {
                final Component stored = this.texts.stored(message.apply(this.texts.defaultLocale()));
                this.storage.notifications().add(grave.owner(), MiniMessage.miniMessage().serialize(stored));
            }
        };
        final Player owner = Bukkit.getPlayer(grave.owner());
        if (owner == null) {
            queue.run();
            return;
        }
        // In the owner's language, read on their thread; stored for later if they leave before it arrives.
        this.toPlayer(owner, () -> Texts.send(owner, Msg.of("ograves.notify.live",
            Argument.component("message", message.apply(owner.locale()))), sound), queue);
    }

    /** On join: refreshes the owner name, delivers stored notifications, warns about graves that expire soon. */
    public void onJoin(final Player player) {
        this.updateOwnerName(player);
        this.deliverQueuedNotifications(player);
        if (!this.config.notifyExpiring() || this.config.warningMinutes() <= 0) {
            return;
        }
        final long now = System.currentTimeMillis();
        for (final Grave grave : this.registry.ofOwner(player.getUniqueId())) {
            if (grave.isActive() && grave.expiresAt() - now <= this.config.warningMinutes() * MINUTE) {
                this.warnOwner(grave);
            }
        }
    }

    /** On the player's thread; each grave is renamed on its own thread. */
    private void updateOwnerName(final Player player) {
        if (!this.storage.writable()) {
            return; // updated on the next join
        }
        final String name = player.getName();
        for (final Grave grave : this.registry.ofOwner(player.getUniqueId())) {
            if (!grave.ownerName().equals(name)) {
                this.onGraveThread(grave, () -> {
                    if (this.registry.byId(grave.id()) == grave && this.storage.writable() && !grave.ownerName().equals(name)) {
                        grave.ownerName(name);
                        this.save(grave);
                        this.displays.show(grave);
                    }
                });
            }
        }
    }

    private void deliverQueuedNotifications(final Player player) {
        if (!this.storage.writable()) {
            return; // delivered on the next join
        }
        final UUID id = player.getUniqueId();
        // Completes on the storage thread; delivered on the player's thread, or put back if they left meanwhile.
        this.storage.notifications().take(id).thenAccept(messages -> {
            if (messages.isEmpty() || !this.plugin.isEnabled()) {
                return;
            }
            final Runnable putBack = () -> {
                if (this.storage.writable()) {
                    messages.forEach(m -> this.storage.notifications().add(id, m));
                }
            };
            final Player online = Bukkit.getPlayer(id);
            if (online == null) {
                putBack.run(); // logged out again before delivery
                return;
            }
            this.threads.laterOnPlayer(online, () -> {
                online.sendMessage(Msg.of("ograves.notify.offline-header"));
                for (final String raw : messages) {
                    // Stored as already rendered MiniMessage (server language), never player input.
                    online.sendMessage(Msg.of("ograves.notify.offline-line",
                        Argument.component("message", MiniMessage.miniMessage().deserialize(raw))));
                }
            }, putBack, 0);
        });
    }

    // ================================================================== persistence and lookups

    public void save(final Grave grave) {
        if (!this.storage.writable()) {
            // Every caller checks first; this only guards against new code paths.
            this.logger.warn("Grave " + grave.id() + " was not saved: storage is " + this.storage.state() + ".");
            return;
        }
        this.storage.graves().save(grave.record());
    }

    /** The grave whose tombstone the player is looking at (up to {@value #TARGET_RANGE} blocks), or null. */
    public @Nullable Grave target(final Player player) {
        return this.registry.at(player.getTargetBlockExact(TARGET_RANGE));
    }

    /** Finds a grave by full id or a unique id prefix (at least 4 characters). */
    public @Nullable Grave find(final String idOrPrefix) {
        final String needle = idOrPrefix.toLowerCase(Locale.ROOT);
        if (needle.length() < 4) {
            return null;
        }
        Grave found = null;
        for (final Grave grave : this.registry.all()) {
            final String full = grave.id().toString();
            if (full.equals(needle)) {
                return grave;
            }
            if (full.startsWith(needle)) {
                if (found != null) {
                    return null; // ambiguous
                }
                found = grave;
            }
        }
        return found;
    }

    /** Graves of a player, oldest first. */
    public List<Grave> gravesOf(final UUID owner) {
        return this.registry.ofOwner(owner);
    }

    /**
     * A safe spot next to the tombstone, looking at it, or null if its world isn't loaded. The blocks
     * are only checked when this thread owns them (Folia: another region's blocks can't be read);
     * otherwise the spot is on top of the tombstone.
     */
    public @Nullable Location teleportSpot(final Grave grave) {
        final Location base = grave.base().center();
        if (base == null) {
            return null;
        }
        if (!grave.base().ownedHere()) {
            return base.clone().add(0, 2, 0);
        }
        final World world = base.getWorld();
        for (final BlockFace face : List.of(BlockFace.SOUTH, BlockFace.NORTH, BlockFace.EAST, BlockFace.WEST)) {
            final Block feet = world.getBlockAt(grave.base().x() + face.getModX(), grave.base().y(), grave.base().z() + face.getModZ());
            if (feet.isPassable() && feet.getRelative(BlockFace.UP).isPassable()) {
                final Location spot = feet.getLocation().add(0.5, 0, 0.5);
                spot.setDirection(base.clone().add(0, 1.2, 0).toVector().subtract(spot.clone().add(0, 1.62, 0).toVector()));
                return spot;
            }
        }
        return base.clone().add(0, 2, 0);
    }

    /** Trusted players of all active graves of this owner, for suggestions. */
    public Map<UUID, String> trustedOf(final UUID owner) {
        final Map<UUID, String> out = new java.util.LinkedHashMap<>();
        for (final Grave grave : this.registry.ofOwner(owner)) {
            if (grave.isActive()) {
                out.putAll(grave.trusted());
            }
        }
        return out;
    }
}
