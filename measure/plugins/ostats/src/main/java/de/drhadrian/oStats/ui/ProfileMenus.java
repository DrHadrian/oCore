package de.drhadrian.oStats.ui;

import de.drhadrian.oStats.Threads;
import de.drhadrian.oStats.command.Access;
import de.drhadrian.oStats.command.KnownPlayer;
import de.drhadrian.oStats.command.Permissions;
import de.drhadrian.oStats.config.PluginConfig;
import de.drhadrian.oStats.stats.Biomes;
import de.drhadrian.oStats.stats.Leaderboards;
import de.drhadrian.oStats.stats.ListType;
import de.drhadrian.oStats.stats.Milestone;
import de.drhadrian.oStats.stats.MilestoneService;
import de.drhadrian.oStats.stats.Period;
import de.drhadrian.oStats.stats.PlayerSettings;
import de.drhadrian.oStats.stats.PlayerView;
import de.drhadrian.oStats.stats.Privacy;
import de.drhadrian.oStats.stats.StatCatalog;
import de.drhadrian.oStats.stats.StatCategory;
import de.drhadrian.oStats.stats.StatKeys;
import de.drhadrian.oStats.stats.TrackingService;
import de.drhadrian.oStats.stats.VanillaCollector;
import de.drhadrian.oStats.storage.MilestoneRecord;
import de.drhadrian.oStats.storage.PlayerRecord;
import de.drhadrian.oStats.storage.StorageException;
import de.drhadrian.oStats.storage.StorageManager;
import de.drhadrian.oStats.text.Msg;
import de.drhadrian.oStats.text.Palette;
import de.drhadrian.oStats.text.Texts;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.translation.Argument;
import net.kyori.adventure.translation.GlobalTranslator;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.BlockType;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemType;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The profile: a chest GUI with the player's head, the stat pages, the full vanilla lists, the
 * biomes, the leaderboards, comparing with another player and the player's settings (guideline §6):
 * gray glass filler, the fixed navigation row, every click cancelled (the listener), names and lore
 * rendered for the viewer's locale.
 *
 * <p>Stats are read when the profile opens (in the background); moving between pages uses that
 * copy. Leaderboards and the other player's stats for a compare are read when their page opens.
 * Only switched-on stats are shown. Privacy and permissions are checked when something opens and
 * again on every click that shows someone else's data.
 *
 * <p>Threads (Paper and Folia): everything here runs on the global thread that owns oStats' state
 * (Paper: the main thread). What touches the viewer (opening, changing or closing their inventory,
 * sounds) is handed to the viewer's own thread; an open inventory is only ever changed there. A page
 * is rendered into the menu's canvas first and copied into the inventory on the viewer's thread.
 */
public final class ProfileMenus {

    public static final int SIZE = 54;
    /** Item area of paged lists (five rows). */
    public static final int PAGE_SIZE = 45;
    /** Navigation row positions (guideline §6): back 0, previous 2, close 4, next 6 within the bottom row. */
    public static final int BACK = 45;
    public static final int PREVIOUS = 47;
    public static final int CLOSE = 49;
    public static final int NEXT = 51;
    /** Extra navigation-row slots of the leaderboards and the compare: your rank, and the period switch. */
    public static final int OWN_RANK = 48;
    public static final int PERIOD = 53;

    static final int HEAD = 4;
    /** Category items in the third row, symmetric around the middle. */
    static final int[] CATEGORY_SLOTS = {19, 20, 21, 23, 24, 25};
    /** The same with a seventh category (Shops, with oShops installed): the whole row. */
    static final int[] SEVEN_CATEGORY_SLOTS = {19, 20, 21, 22, 23, 24, 25};
    static final int LISTS = 31;
    /** Fourth row of the main page: Milestones | All vanilla stats | Community goals. */
    static final int MILESTONES = 29;
    static final int COMMUNITY = 33;
    /** Fifth row of the main page: Leaderboards | Settings | Compare. */
    static final int TOPS = 38;
    static final int SETTINGS = 40;
    static final int COMPARE = 42;
    /** Where a page's items go: the middle of rows 2 to 4. */
    static final int[] GRID = {10, 11, 12, 13, 14, 15, 16, 19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34};
    static final int SETTING_DISTANCE = 13;
    /** The privacy switches on the settings page, in {@link Privacy} order. */
    static final int[] PRIVACY_SLOTS = {29, 30, 32, 33};
    /** The same with the fifth switch (shop stats, with oShops installed). */
    static final int[] FIVE_PRIVACY_SLOTS = {29, 30, 31, 32, 33};
    /** The Earned and Spent buttons on the Shops page (third row of the grid). */
    static final int[] SHOP_LIST_SLOTS = {29, 33};
    /** The compare page's heads: you on the left, the other player on the right. */
    static final int COMPARE_ME = 0;
    static final int COMPARE_VS = 4;
    static final int COMPARE_OTHER = 8;
    /** Where "loading" and "nothing here" items go. */
    static final int MIDDLE = 22;

    /** The pages. */
    public enum Page { MAIN, CATEGORY, LISTS, LIST, BIOMES, SETTINGS, TOPS, TOPS_CATEGORY, BOARD, PICK, COMPARE, COMPARE_CATEGORY, MILESTONES,
        COMMUNITY }

    /** What a slot does when clicked; {@code shift} is a shift-click. */
    @FunctionalInterface
    public interface Button {
        void click(Player viewer, boolean shift);
    }

    /** A compare of the viewer with another player. {@code back}: the page Back returns to (null: no Back). */
    record Comparison(KnownPlayer other, PlayerView mine, PlayerView theirs, @Nullable Page back) {
    }

    /** One open profile. Identifies our inventories (never matched by title) and holds what its buttons do. */
    public static final class Menu implements InventoryHolder {
        final KnownPlayer target;
        final boolean own;
        final PlayerView view;
        /** Whether Back may lead to the main page (opened as a profile, or the viewer may open their profile). */
        final boolean profile;
        Page page = Page.MAIN;
        StatCategory category = StatCategory.PLAYTIME;
        ListType list = ListType.MINED;
        String boardStat = StatKeys.PLAYTIME_ACTIVE;
        /** The leaderboard's period. */
        Period period = Period.ALL_TIME;
        Leaderboards.@Nullable Board board;
        /** The compare's period. */
        Period comparePeriod = Period.ALL_TIME;
        @Nullable Comparison comparison;
        int index;
        final Map<Integer, Button> buttons = new HashMap<>();
        /** The inventory shown now; read on the viewer's thread too (Folia). */
        private volatile @Nullable Inventory inventory;
        /** What the next render shows; only touched on the global thread, copied to the inventory on the viewer's. */
        private ItemStack[] canvas = new ItemStack[SIZE];

        Menu(final KnownPlayer target, final boolean own, final PlayerView view, final boolean profile) {
            this.target = target;
            this.own = own;
            this.view = view;
            this.profile = profile;
        }

        public Page page() {
            return this.page;
        }

        public KnownPlayer target() {
            return this.target;
        }

        /** The other player of the compare shown, if any. */
        public @Nullable KnownPlayer compared() {
            return this.comparison == null ? null : this.comparison.other();
        }

        /** The leaderboard's period. */
        public Period period() {
            return this.period;
        }

        public Period comparePeriod() {
            return this.comparePeriod;
        }

        public String boardStat() {
            return this.boardStat;
        }

        void set(final int slot, final ItemStack item) {
            this.canvas[slot] = item;
        }

        @Override
        public Inventory getInventory() {
            if (this.inventory == null) {
                throw new IllegalStateException("menu not built yet");
            }
            return this.inventory;
        }
    }

    private final TrackingService tracking;
    private final Leaderboards boards;
    private final MilestoneService milestones;
    private final Texts texts;
    private final VanillaCollector collector;
    private final Biomes biomes;
    private final Executor mainThread;
    private final Logger logger;
    /** Read on the viewers' threads too (clicks, Folia). */
    private final Map<UUID, Menu> open = new ConcurrentHashMap<>();
    private final Threads threads;

    public ProfileMenus(final TrackingService tracking, final Leaderboards boards, final MilestoneService milestones, final Texts texts,
                        final VanillaCollector collector, final Biomes biomes, final Executor mainThread, final Threads threads, final Logger logger) {
        this.threads = threads;
        this.tracking = tracking;
        this.boards = boards;
        this.milestones = milestones;
        this.texts = texts;
        this.collector = collector;
        this.biomes = biomes;
        this.mainThread = mainThread;
        this.logger = logger;
    }

    private PluginConfig config() {
        return this.tracking.config();
    }

    private static KnownPlayer self(final Player viewer) {
        return new KnownPlayer(viewer.getUniqueId(), viewer.getName());
    }

    // ================================================================== opening and closing

    /**
     * Reads the target's stats in the background and opens their profile for the viewer. The
     * caller checked the permission; it is checked again here, together with the target's privacy.
     */
    public void open(final Player viewer, final KnownPlayer target) {
        final boolean own = viewer.getUniqueId().equals(target.id());
        if (!Permissions.has(viewer, own ? Permissions.PROFILE : Permissions.OTHERS)) {
            Texts.send(viewer, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return;
        }
        this.start(viewer, "open the profile of " + target.name(), this.tracking.view(target.id()), view -> {
            if (!this.present(viewer, target, own, view)) {
                return null;
            }
            final Access.Result access = Access.view(viewer, viewer.getUniqueId(), target.id(), this.config(), view.settings(), Permissions.PROFILE);
            if (!this.allowed(viewer, access, "ostats.privacy.profile-hidden", target)) {
                return null;
            }
            return new Menu(new KnownPlayer(target.id(), nameOf(view, target)), own, view, true);
        });
    }

    /** Opens a leaderboard ({@code /profile top}); Back leads to the other boards. */
    public void openBoard(final Player viewer, final Leaderboards.Key key) {
        if (!Permissions.has(viewer, Permissions.TOP)) {
            Texts.send(viewer, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return;
        }
        final StatCatalog.Definition definition = StatCatalog.get(key.stat());
        this.start(viewer, "open the leaderboard of " + key.stat(), this.tracking.view(viewer.getUniqueId()), view -> {
            final Menu menu = new Menu(self(viewer), true, view, Permissions.has(viewer, Permissions.PROFILE));
            menu.page = Page.BOARD;
            menu.boardStat = key.stat();
            menu.period = key.period();
            if (definition != null) {
                menu.category = definition.category();
            }
            return menu;
        });
    }

    /** Compares the viewer with another player ({@code /profile compare}); nothing to go back to. */
    public void compare(final Player viewer, final KnownPlayer other) {
        if (!Permissions.has(viewer, Permissions.COMPARE)) {
            Texts.send(viewer, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return;
        }
        if (other.id().equals(viewer.getUniqueId())) {
            Texts.send(viewer, Msg.of("ostats.privacy.compare-self"), Sounds.ERROR);
            return;
        }
        final CompletableFuture<PlayerView> mine = this.tracking.view(viewer.getUniqueId());
        final CompletableFuture<PlayerView> theirs = this.tracking.view(other.id());
        this.start(viewer, "compare with " + other.name(), mine.thenCombine(theirs, Pair::new), pair -> {
            final Comparison comparison = this.comparison(viewer, other, pair.mine(), pair.theirs(), null);
            if (comparison == null) {
                return null;
            }
            final Menu menu = new Menu(self(viewer), true, pair.mine(), Permissions.has(viewer, Permissions.PROFILE));
            menu.page = Page.COMPARE;
            menu.comparison = comparison;
            return menu;
        });
    }

    private record Pair(PlayerView mine, PlayerView theirs) {
    }

    /** The name oStats has stored (current), or the one the caller knew. */
    private static String nameOf(final PlayerView view, final KnownPlayer fallback) {
        final PlayerRecord record = view.record();
        return record == null ? fallback.name() : record.name();
    }

    /** Waits for {@code load}, builds the menu (null: nothing to open, the viewer was told why) and opens it. */
    private <T> void start(final Player viewer, final String what, final CompletableFuture<T> load, final Function<T, @Nullable Menu> build) {
        if (this.tracking.storage().state() == StorageManager.State.LOCKED) {
            Texts.send(viewer, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
            return;
        }
        load.whenComplete((value, error) -> this.mainThread.execute(() -> {
            if (!viewer.isOnline()) {
                return;
            }
            if (error != null) {
                this.failed(viewer, what, error);
                return;
            }
            final Menu menu;
            try {
                menu = build.apply(value);
            } catch (final RuntimeException e) {
                this.failed(viewer, what, e);
                return;
            }
            if (menu == null) {
                return;
            }
            final Inventory inventory = Bukkit.createInventory(menu, SIZE, this.title(menu, viewer.locale()));
            menu.inventory = inventory;
            this.render(viewer, menu);
            this.open.put(viewer.getUniqueId(), menu);
            this.show(viewer, menu, inventory, true, Sounds.OPEN);
        }));
    }

    private void failed(final Player viewer, final String what, final Throwable error) {
        this.logger.error("Could not " + what + " for " + viewer.getName() + " (" + viewer.getUniqueId() + "): "
            + StorageException.reason(error), error);
        Texts.send(viewer, Msg.of("ostats.common.internal-error"), Sounds.ERROR);
    }

    /** False (and the viewer is told) when oStats has no data about the target. */
    private boolean present(final Player viewer, final KnownPlayer target, final boolean own, final PlayerView view) {
        if (view.record() != null) {
            return true;
        }
        Texts.send(viewer, own ? Msg.of("ostats.playtime.no-data-own")
            : Msg.of("ostats.playtime.no-data", Argument.string("player", target.name())), null);
        return false;
    }

    /** False (and the viewer is told why) unless access is allowed. */
    private boolean allowed(final Player viewer, final Access.Result access, final String privateKey, final KnownPlayer target) {
        return switch (access) {
            case ALLOWED -> true;
            case NO_PERMISSION -> {
                Texts.send(viewer, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
                yield false;
            }
            case PRIVATE -> {
                Texts.send(viewer, Msg.of(privateKey, Argument.string("player", target.name())), Sounds.ERROR);
                yield false;
            }
        };
    }

    /** The compare, or null (the viewer was told why) when it isn't possible. */
    private @Nullable Comparison comparison(final Player viewer, final KnownPlayer other, final PlayerView mine, final PlayerView theirs,
                                            final @Nullable Page back) {
        if (!this.present(viewer, self(viewer), true, mine) || !this.present(viewer, other, false, theirs)) {
            return null;
        }
        final KnownPlayer named = new KnownPlayer(other.id(), nameOf(theirs, other));
        if (!this.allowed(viewer, Access.compare(viewer, this.config(), theirs.settings()), "ostats.privacy.not-comparable", named)) {
            return null;
        }
        return new Comparison(named, mine, theirs, back);
    }

    /**
     * The menu shown in this inventory, if it's one of ours for this viewer. Compared by identity
     * with the inventory our {@link Menu} holder created.
     */
    public @Nullable Menu showing(final Player viewer, final Inventory top) {
        final Menu menu = this.open.get(viewer.getUniqueId());
        return menu != null && menu.inventory == top ? menu : null;
    }

    /** A click on a slot of an open menu: runs its button, if it has one. */
    public void click(final Player viewer, final Menu menu, final int slot, final boolean shift) {
        final Button button = menu.buttons.get(slot);
        if (button != null) {
            button.click(viewer, shift);
        }
    }

    /** Closes the viewer's menu if one of ours is open. */
    public void closeFor(final Player viewer) {
        final Menu menu = this.open.remove(viewer.getUniqueId());
        if (menu == null) {
            return;
        }
        final Inventory shown = menu.inventory;
        this.threads.onPlayer(viewer, () -> {
            if (shown != null && viewer.getOpenInventory().getTopInventory() == shown) {
                viewer.closeInventory();
            }
        });
    }

    /** On reload, disable and storage migration. */
    public void closeEverything() {
        for (final UUID id : List.copyOf(this.open.keySet())) {
            final Player viewer = Bukkit.getPlayer(id);
            if (viewer != null) {
                this.closeFor(viewer);
            }
        }
        this.open.clear();
    }

    /** The inventory was closed by the client. */
    public void closed(final UUID viewerId, final Menu menu) {
        this.open.remove(viewerId, menu);
    }

    /** The viewer left: forget them. */
    public void forget(final UUID viewerId) {
        this.open.remove(viewerId);
    }

    public boolean isOpen(final UUID viewerId) {
        return this.open.containsKey(viewerId);
    }

    // ================================================================== moving between pages

    private void go(final Player viewer, final Menu menu, final Page page) {
        menu.page = page;
        menu.index = 0;
        this.redraw(viewer, menu, Sounds.CLICK);
    }

    private void turn(final Player viewer, final Menu menu, final int delta) {
        menu.index = Math.max(0, menu.index + delta);
        this.redraw(viewer, menu, Sounds.CLICK);
    }

    /** Page titles differ, so a page change opens a new inventory with the same holder. */
    private void redraw(final Player viewer, final Menu menu, final @Nullable Sound sound) {
        final Inventory next = Bukkit.createInventory(menu, SIZE, this.title(menu, viewer.locale()));
        menu.inventory = next;
        this.render(viewer, menu);
        this.open.put(viewer.getUniqueId(), menu); // the old page's close event doesn't match the new inventory
        this.show(viewer, menu, next, true, sound);
    }

    /** Draws the current page again into the inventory that is open (no new window), e.g. after something loaded. */
    private void refresh(final Player viewer, final Menu menu, final @Nullable Sound sound) {
        final Inventory shown = menu.inventory;
        this.render(viewer, menu);
        if (shown != null) {
            this.show(viewer, menu, shown, false, sound);
        }
    }

    /**
     * Puts what was rendered into {@code inventory} (and opens it) on the viewer's own thread: an
     * inventory a player has open is only changed there (Folia). Skipped when the viewer moved on.
     */
    private void show(final Player viewer, final Menu menu, final Inventory inventory, final boolean openIt,
                      final @Nullable Sound sound) {
        final ItemStack[] contents = menu.canvas.clone();
        this.threads.onPlayer(viewer, () -> {
            if (this.open.get(viewer.getUniqueId()) != menu || menu.inventory != inventory) {
                return; // closed, or another page was opened in the meantime
            }
            if (!openIt && viewer.getOpenInventory().getTopInventory() != inventory) {
                return;
            }
            inventory.setContents(contents);
            if (openIt) {
                viewer.openInventory(inventory);
            }
            if (sound != null) {
                viewer.playSound(sound);
            }
        });
    }

    /** Where Back leads from the current page; null: no Back button. */
    private @Nullable Page parent(final Menu menu) {
        return switch (menu.page) {
            case MAIN -> null;
            case LIST -> menu.list.shop() ? Page.CATEGORY : Page.LISTS; // the shop lists are on the Shops page
            case BIOMES -> Page.CATEGORY; // the Exploring page
            case TOPS_CATEGORY -> Page.TOPS;
            case BOARD -> Page.TOPS_CATEGORY;
            case COMPARE -> menu.comparison == null ? null : menu.comparison.back();
            case COMPARE_CATEGORY -> Page.COMPARE;
            case CATEGORY, LISTS, SETTINGS, TOPS, PICK, MILESTONES, COMMUNITY -> menu.profile ? Page.MAIN : null;
        };
    }

    private Component title(final Menu menu, final Locale locale) {
        final Component title = switch (menu.page) {
            case MAIN -> menu.own ? Msg.of("ostats.menu.title-own")
                : Msg.of("ostats.menu.title", Argument.string("player", menu.target.name()));
            case CATEGORY, TOPS_CATEGORY, COMPARE_CATEGORY -> Msg.of("ostats.category." + menu.category.id());
            case LISTS -> Msg.of("ostats.menu.lists");
            case LIST -> Msg.of("ostats.list." + menu.list.id());
            case BIOMES -> Msg.of("ostats.menu.biomes");
            case SETTINGS -> Msg.of("ostats.menu.settings");
            case TOPS -> Msg.of("ostats.menu.leaderboards");
            case BOARD -> Msg.of("ostats.menu.board-title", Argument.component("stat", statName(menu.boardStat)),
                Argument.component("period", periodName(this.boardPeriod(menu))));
            case PICK -> Msg.of("ostats.menu.pick-title");
            case MILESTONES -> Msg.of("ostats.milestone.button");
            case COMMUNITY -> Msg.of("ostats.milestone.community-button");
            case COMPARE -> Msg.of("ostats.compare.title", Argument.string("player",
                menu.comparison == null ? "" : menu.comparison.other().name()));
        };
        // Default inventory title colour, no prefix (guideline §6).
        return GlobalTranslator.render(title.color(null), locale);
    }

    // ================================================================== rendering

    /** Draws the current page into the menu's canvas and sets its buttons (global thread). */
    private void render(final Player viewer, final Menu menu) {
        menu.buttons.clear();
        menu.canvas = new ItemStack[SIZE];
        for (int slot = 0; slot < SIZE; slot++) {
            menu.set(slot, filler());
        }
        final Locale locale = viewer.locale();
        switch (menu.page) {
            case MAIN -> this.renderMain(viewer, menu, locale);
            case CATEGORY -> this.renderCategory(viewer, menu, locale);
            case LISTS -> this.renderLists(menu, locale);
            case LIST -> this.renderList(menu, locale);
            case BIOMES -> this.renderBiomes(menu, locale);
            case SETTINGS -> this.renderSettings(viewer, menu, locale);
            case TOPS -> this.renderTops(menu, locale);
            case TOPS_CATEGORY -> this.renderTopsCategory(menu, locale);
            case BOARD -> this.renderBoard(viewer, menu, locale);
            case PICK -> this.renderPick(viewer, menu, locale);
            case COMPARE -> this.renderCompare(viewer, menu, locale);
            case COMPARE_CATEGORY -> this.renderCompareCategory(viewer, menu, locale);
            case MILESTONES -> this.renderMilestones(viewer, menu, locale);
            case COMMUNITY -> this.renderCommunity(viewer, menu, locale);
        }
        final Page parent = this.parent(menu);
        if (parent != null) {
            this.button(menu, BACK, button(Material.ARROW, Msg.of("ostats.common.back-button"), List.of(), locale), p -> this.go(p, menu, parent));
        }
        this.button(menu, CLOSE, button(Material.BARRIER, Msg.of("ostats.common.close-button"), List.of(), locale), p -> {
            Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK));
            this.closeFor(p);
        });
    }

    private void button(final Menu menu, final int slot, final ItemStack item, final Consumer<Player> action) {
        this.button(menu, slot, item, (Button) (p, shift) -> action.accept(p));
    }

    private void button(final Menu menu, final int slot, final ItemStack item, final Button action) {
        menu.set(slot, item);
        menu.buttons.put(slot, action);
    }

    /**
     * Waits for {@code future} and hands the result to {@code then} on the global thread, if the
     * viewer still has this menu open. Errors are logged; the viewer is told.
     */
    private <T> void whenLoaded(final Player viewer, final Menu menu, final String what, final CompletableFuture<T> future,
                                final BiConsumer<Player, T> then) {
        future.whenComplete((value, error) -> this.mainThread.execute(() -> {
            if (!viewer.isOnline() || this.open.get(viewer.getUniqueId()) != menu) {
                return;
            }
            if (error != null) {
                if (this.tracking.storage().locked()) {
                    Texts.send(viewer, Msg.of("ostats.storage.unavailable"), Sounds.ERROR);
                } else {
                    this.failed(viewer, what, error);
                }
                this.closeFor(viewer);
                return;
            }
            try {
                then.accept(viewer, value);
            } catch (final RuntimeException e) {
                this.failed(viewer, what, e);
                this.closeFor(viewer);
            }
        }));
    }

    private String distanceUnit(final Player viewer) {
        return this.tracking.setting(viewer.getUniqueId(), TrackingService.DISTANCE_UNIT, this.config().distanceUnit());
    }

    private Component value(final Player viewer, final StatCatalog.Definition definition, final long value) {
        return this.texts.value(definition.unit(), value, viewer.locale(), this.distanceUnit(viewer));
    }

    /** "Name: value" lore line. */
    private static Component line(final Component label, final Component value) {
        return Msg.of("ostats.menu.line", Argument.component("name", label), Argument.component("value", value));
    }

    private static Component statName(final String key) {
        return Msg.of("ostats.stat." + key);
    }

    private static Component periodName(final Period period) {
        return Msg.of("ostats.menu." + period.id());
    }

    private boolean shown(final StatCatalog.Definition definition) {
        return this.config().enabled(definition.setting());
    }

    /**
     * The categories that have at least one switched-on stat; Shops only with oShops installed and
     * when the viewer may see the player's shop stats ({@code shops}).
     */
    private List<StatCategory> categories(final boolean shops) {
        final List<StatCategory> out = new ArrayList<>();
        for (final StatCategory category : StatCategory.values()) {
            if ((shops || category != StatCategory.SHOPS) && StatCatalog.of(category).stream().anyMatch(this::shown)) {
                out.add(category);
            }
        }
        return out;
    }

    /** Whether the viewer may see the shop stats of the player whose settings these are. */
    private boolean shopsVisible(final Player viewer, final UUID target, final Map<String, String> targetSettings) {
        return Access.shops(viewer, viewer.getUniqueId(), target, this.config(), targetSettings);
    }

    /** The vanilla lists that are switched on (the shop lists are on the Shops page). */
    private List<ListType> lists() {
        final List<ListType> out = new ArrayList<>();
        for (final ListType type : ListType.values()) {
            if (type.vanilla() && this.config().enabled(type.setting())) {
                out.add(type);
            }
        }
        return out;
    }

    /** The category buttons in the third row (main page, compare). */
    private void categoryButtons(final Menu menu, final List<StatCategory> categories, final Page target,
                                 final Function<StatCategory, List<Component>> lore, final Locale locale) {
        final int[] slots = categories.size() > CATEGORY_SLOTS.length ? SEVEN_CATEGORY_SLOTS : CATEGORY_SLOTS;
        for (int i = 0; i < categories.size() && i < slots.length; i++) {
            final StatCategory category = categories.get(i);
            final List<Component> lines = new ArrayList<>(lore.apply(category));
            if (!lines.isEmpty()) {
                lines.add(Component.empty());
            }
            lines.add(Msg.of("ostats.menu.click-to-open"));
            this.button(menu, slots[i], button(category.icon(), Msg.of("ostats.category." + category.id()), lines, locale), p -> {
                menu.category = category;
                this.go(p, menu, target);
            });
        }
    }

    // ---------------------------------------------------------------- main page

    private void renderMain(final Player viewer, final Menu menu, final Locale locale) {
        final PlayerView view = menu.view;
        menu.set(HEAD, head(menu.target, Component.text(menu.target.name(), Palette.HL), this.summary(view, locale), locale));

        this.categoryButtons(menu, this.categories(this.shopsVisible(viewer, menu.target.id(), view.settings())), Page.CATEGORY, category -> {
            final List<Component> lore = new ArrayList<>();
            for (final StatCatalog.Definition definition : StatCatalog.of(category)) {
                if (lore.size() == 4) {
                    break;
                }
                if (this.shown(definition) && !definition.key().startsWith(StatCatalog.DEATHS_BY)) {
                    lore.add(line(statName(definition.key()), this.value(viewer, definition, view.value(definition.key(), Period.ALL_TIME))));
                }
            }
            return lore;
        }, locale);
        final List<Milestone> personal = this.milestones.active();
        if (!personal.isEmpty()) {
            final long reached = personal.stream().filter(m -> view.milestones().containsKey(m.id())).count();
            this.button(menu, MILESTONES, button(Material.NETHER_STAR, Msg.of("ostats.milestone.button"),
                List.of(Msg.of("ostats.milestone.button-lore", Argument.component("count", this.texts.number(reached, locale)),
                    Argument.component("total", this.texts.number(personal.size(), locale))), Component.empty(),
                    Msg.of("ostats.menu.click-to-open")), locale),
                p -> this.go(p, menu, Page.MILESTONES));
        }
        if (!this.milestones.activeGoals().isEmpty()) {
            this.button(menu, COMMUNITY, button(Material.BEACON, Msg.of("ostats.milestone.community-button"),
                List.of(Msg.of("ostats.milestone.community-button-lore"), Component.empty(), Msg.of("ostats.menu.click-to-open")), locale),
                p -> this.go(p, menu, Page.COMMUNITY));
        }
        if (!this.lists().isEmpty()) {
            this.button(menu, LISTS, button(Material.BOOKSHELF, Msg.of("ostats.menu.lists"),
                List.of(Msg.of("ostats.menu.lists-lore"), Component.empty(), Msg.of("ostats.menu.click-to-open")), locale),
                p -> this.go(p, menu, Page.LISTS));
        }
        if (Permissions.has(viewer, Permissions.TOP) && !this.boards.stats().isEmpty()) {
            this.button(menu, TOPS, button(Material.GOLD_INGOT, Msg.of("ostats.menu.leaderboards"),
                List.of(Msg.of("ostats.menu.leaderboards-lore"), Component.empty(), Msg.of("ostats.menu.click-to-open")), locale),
                p -> this.go(p, menu, Page.TOPS));
        }
        if (menu.own) {
            this.button(menu, SETTINGS, button(Material.COMPARATOR, Msg.of("ostats.menu.settings"),
                List.of(Msg.of("ostats.menu.settings-lore"), Component.empty(), Msg.of("ostats.menu.click-to-open")), locale),
                p -> this.go(p, menu, Page.SETTINGS));
            if (Permissions.has(viewer, Permissions.COMPARE)) {
                this.button(menu, COMPARE, button(Material.SPYGLASS, Msg.of("ostats.menu.compare"),
                    List.of(Msg.of("ostats.menu.compare-lore-own"), Component.empty(), Msg.of("ostats.menu.click-to-open")), locale),
                    p -> this.go(p, menu, Page.PICK));
            }
        } else if (Access.compare(viewer, this.config(), view.settings()) == Access.Result.ALLOWED) {
            this.button(menu, COMPARE, button(Material.SPYGLASS, Msg.of("ostats.menu.compare"),
                List.of(Msg.of("ostats.menu.compare-lore", Argument.string("player", menu.target.name())), Component.empty(),
                    Msg.of("ostats.menu.click-to-open")), locale),
                p -> this.startCompare(p, menu, menu.target, menu.view, Page.MAIN));
        }
    }

    /** The head's lore: playtime, days, streak, first and last seen. */
    private List<Component> summary(final PlayerView view, final Locale locale) {
        final PlayerRecord record = view.record();
        final List<Component> lore = new ArrayList<>();
        if (this.config().enabled(StatKeys.PLAYTIME_ACTIVE)) {
            lore.add(line(statName(StatKeys.PLAYTIME_ACTIVE), this.texts.duration(view.total(StatKeys.PLAYTIME_ACTIVE), locale)));
        }
        if (this.config().enabled(StatKeys.DAYS_PLAYED)) {
            lore.add(line(statName(StatKeys.DAYS_PLAYED), this.texts.number(view.total(StatKeys.DAYS_PLAYED), locale)));
        }
        if (this.config().enabled(StatKeys.STREAK)) {
            lore.add(line(statName(StatKeys.STREAK), this.texts.number(view.currentStreak(), locale)));
        }
        if (record != null) {
            lore.add(line(Msg.of("ostats.menu.first-seen"), this.texts.date(record.firstSeen(), locale)));
            lore.add(line(Msg.of("ostats.menu.last-seen"),
                view.online() ? Msg.of("ostats.menu.online") : this.texts.date(record.lastSeen(), locale)));
        }
        return lore;
    }

    // ---------------------------------------------------------------- a category

    private void renderCategory(final Player viewer, final Menu menu, final Locale locale) {
        final PlayerView view = menu.view;
        final List<ItemStack> items = new ArrayList<>();
        final List<@Nullable Consumer<Player>> actions = new ArrayList<>();
        boolean causesDone = false;
        for (final StatCatalog.Definition definition : StatCatalog.of(menu.category)) {
            if (!this.shown(definition)) {
                continue;
            }
            final String key = definition.key();
            if (key.startsWith(StatCatalog.DEATHS_BY)) {
                if (!causesDone) {
                    causesDone = true;
                    items.add(this.deathCauses(view, locale));
                    actions.add(null);
                }
                continue;
            }
            if (key.equals("explore.biomes")) {
                items.add(this.biomesItem(view, locale));
                actions.add(p -> this.go(p, menu, Page.BIOMES));
                continue;
            }
            if (key.equals("explore.dimensions")) {
                items.add(this.dimensionsItem(view, locale));
                actions.add(null);
                continue;
            }
            final List<Component> lore = new ArrayList<>();
            lore.add(line(Msg.of("ostats.menu.all-time"), this.value(viewer, definition, view.value(key, Period.ALL_TIME))));
            if (key.equals("explore.advancements") && this.collector.advancementCount() > 0) {
                lore.set(0, line(Msg.of("ostats.menu.all-time"), Msg.of("ostats.menu.of",
                    Argument.component("value", this.texts.number(view.total(key), locale)),
                    Argument.component("total", this.texts.number(this.collector.advancementCount(), locale)))));
            }
            if (definition.daily()) {
                lore.add(line(Msg.of("ostats.menu.week"), this.value(viewer, definition, view.week(key))));
                lore.add(line(Msg.of("ostats.menu.month"), this.value(viewer, definition, view.month(key))));
            }
            items.add(info(definition.icon(), statName(key), lore, locale));
            actions.add(null);
        }
        for (int i = 0; i < items.size() && i < GRID.length; i++) {
            final Consumer<Player> action = actions.get(i);
            if (action == null) {
                menu.set(GRID[i], items.get(i));
            } else {
                this.button(menu, GRID[i], items.get(i), action);
            }
        }
        if (menu.category == StatCategory.SHOPS) {
            this.shopListButtons(menu, locale);
        }
    }

    /** Earned and Spent on the Shops page (third row), like the vanilla lists. */
    private void shopListButtons(final Menu menu, final Locale locale) {
        int i = 0;
        for (final ListType type : List.of(ListType.EARNED, ListType.SPENT)) {
            if (this.config().enabled(type.setting())) {
                this.button(menu, SHOP_LIST_SLOTS[i++], this.listButton(menu, type, locale), p -> {
                    menu.list = type;
                    this.go(p, menu, Page.LIST);
                });
            }
        }
    }

    /** A list's button: how many entries and their total. */
    private ItemStack listButton(final Menu menu, final ListType type, final Locale locale) {
        final List<PlayerView.Entry> entries = menu.view.entries(type.prefix());
        final long total = entries.stream().mapToLong(PlayerView.Entry::value).sum();
        final List<Component> lore = List.of(
            line(Msg.of("ostats.menu.entries"), this.texts.number(entries.size(), locale)),
            line(Msg.of("ostats.menu.total"), this.texts.number(total, locale)),
            Component.empty(),
            Msg.of("ostats.menu.click-to-open"));
        return button(type.icon(), Msg.of("ostats.list." + type.id()), lore, locale);
    }

    private ItemStack deathCauses(final PlayerView view, final Locale locale) {
        final List<Component> lore = new ArrayList<>();
        for (final PlayerView.Entry entry : view.entries(StatCatalog.DEATHS_BY)) {
            lore.add(line(Msg.of("ostats.cause." + entry.id()), this.texts.number(entry.value(), locale)));
        }
        if (lore.isEmpty()) {
            lore.add(Msg.of("ostats.menu.nothing-yet"));
        }
        return info(Material.WITHER_ROSE, Msg.of("ostats.menu.death-causes"), lore, locale);
    }

    private ItemStack biomesItem(final PlayerView view, final Locale locale) {
        final List<String> all = this.biomes.all();
        final long visited = view.entries(StatCatalog.BIOME).size();
        final Component count = all.isEmpty() ? this.texts.number(visited, locale) : Msg.of("ostats.menu.of",
            Argument.component("value", this.texts.number(visited, locale)), Argument.component("total", this.texts.number(all.size(), locale)));
        return button(Material.GRASS_BLOCK, statName("explore.biomes"),
            List.of(line(Msg.of("ostats.menu.visited"), count), Component.empty(), Msg.of("ostats.menu.click-to-open")), locale);
    }

    private ItemStack dimensionsItem(final PlayerView view, final Locale locale) {
        final Set<String> visited = new LinkedHashSet<>();
        view.entries(StatCatalog.DIMENSION).forEach(e -> visited.add(e.id()));
        final List<Component> lore = new ArrayList<>();
        long known = 0;
        for (final String dimension : StatCatalog.DIMENSIONS) {
            final boolean seen = visited.contains(dimension);
            known += seen ? 1 : 0;
            lore.add(Msg.of(seen ? "ostats.menu.dimension-visited" : "ostats.menu.dimension-missing",
                Argument.component("dimension", Msg.of("ostats.dimension." + dimension))));
        }
        lore.addFirst(line(Msg.of("ostats.menu.visited"), Msg.of("ostats.menu.of",
            Argument.component("value", this.texts.number(known, locale)),
            Argument.component("total", this.texts.number(StatCatalog.DIMENSIONS.size(), locale)))));
        lore.add(1, Component.empty());
        return info(Material.END_PORTAL_FRAME, statName("explore.dimensions"), lore, locale);
    }

    // ---------------------------------------------------------------- the vanilla lists

    private void renderLists(final Menu menu, final Locale locale) {
        final List<ListType> lists = this.lists();
        for (int i = 0; i < lists.size() && i < GRID.length; i++) {
            final ListType type = lists.get(i);
            this.button(menu, GRID[i + 7], this.listButton(menu, type, locale), p -> {
                menu.list = type;
                this.go(p, menu, Page.LIST);
            });
        }
    }

    private void renderList(final Menu menu, final Locale locale) {
        final List<PlayerView.Entry> entries = menu.view.entries(menu.list.prefix());
        if (entries.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.nothing-yet"), List.of(), locale));
            return;
        }
        final int first = this.page(menu, entries.size(), locale);
        for (int slot = 0; slot < PAGE_SIZE && first + slot < entries.size(); slot++) {
            final PlayerView.Entry entry = entries.get(first + slot);
            final Component name = menu.list.entities() ? entityName(entry.id()) : materialName(entry.id(), menu.list == ListType.MINED);
            final ItemStack icon = menu.list.entities() ? entityIcon(entry.id()) : materialIcon(entry.id());
            menu.set(slot, info(icon, name,
                List.of(line(Msg.of("ostats.list." + menu.list.id()), this.texts.number(entry.value(), locale))), locale));
        }
    }

    /** Clamps the page index for {@code count} entries, adds the page buttons and returns the first entry's index. */
    private int page(final Menu menu, final int count, final Locale locale) {
        final int pages = Math.max(1, (count + PAGE_SIZE - 1) / PAGE_SIZE);
        menu.index = Math.min(menu.index, pages - 1);
        if (menu.index > 0) {
            this.button(menu, PREVIOUS, button(Material.ARROW, Msg.of("ostats.common.previous-page"), List.of(), locale),
                p -> this.turn(p, menu, -1));
        }
        if (menu.index < pages - 1) {
            this.button(menu, NEXT, button(Material.ARROW, Msg.of("ostats.common.next-page"), List.of(), locale),
                p -> this.turn(p, menu, 1));
        }
        return menu.index * PAGE_SIZE;
    }

    // ---------------------------------------------------------------- biomes

    private void renderBiomes(final Menu menu, final Locale locale) {
        final List<String> visited = new ArrayList<>();
        menu.view.entries(StatCatalog.BIOME).forEach(e -> visited.add(StatCatalog.BIOME + e.id()));
        visited.sort(null);
        final List<String> missing = new ArrayList<>(this.biomes.all());
        missing.removeAll(visited);
        final List<String> all = new ArrayList<>(visited);
        all.addAll(missing);
        if (all.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.nothing-yet"), List.of(), locale));
            return;
        }
        final int first = this.page(menu, all.size(), locale);
        for (int slot = 0; slot < PAGE_SIZE && first + slot < all.size(); slot++) {
            final String stat = all.get(first + slot);
            final boolean seen = first + slot < visited.size();
            menu.set(slot, info(seen ? Material.FILLED_MAP : Material.MAP,
                Component.translatable(Biomes.translationKey(stat)),
                List.of(Msg.of(seen ? "ostats.menu.biome-visited" : "ostats.menu.biome-missing")), locale));
        }
    }

    // ---------------------------------------------------------------- settings

    private void renderSettings(final Player viewer, final Menu menu, final Locale locale) {
        final String unit = this.distanceUnit(viewer);
        final String other = "km".equals(unit) ? "blocks" : "km";
        final List<Component> lore = List.of(
            line(Msg.of("ostats.settings.current"), Msg.of("ostats.settings.unit-" + unit)),
            Component.empty(),
            Msg.of("ostats.settings.click-to-switch", Argument.component("unit", Msg.of("ostats.settings.unit-" + other))));
        this.button(menu, SETTING_DISTANCE, button(Material.COMPASS, Msg.of("ostats.settings.distance"), lore, locale),
            p -> this.change(p, menu, TrackingService.DISTANCE_UNIT, other));

        final Map<String, String> settings = this.tracking.settings(viewer.getUniqueId());
        final List<Privacy> switches = this.privacySwitches();
        final int[] slots = switches.size() > PRIVACY_SLOTS.length ? FIVE_PRIVACY_SLOTS : PRIVACY_SLOTS;
        for (int i = 0; i < switches.size() && i < slots.length; i++) {
            final Privacy privacy = switches.get(i);
            final Privacy.Rule rule = this.config().rule(privacy);
            final boolean on = privacy.on(rule, settings);
            final Component state = Msg.of(on ? "ostats.privacy.state-on" : "ostats.privacy.state-off");
            final Component name = Msg.of("ostats.privacy." + privacy.id());
            final Component description = Msg.of("ostats.privacy." + privacy.id() + "-lore");
            if (rule.locked()) {
                // Shown, but greyed out: the server decides.
                menu.set(slots[i], item(new ItemStack(Material.LIGHT_GRAY_DYE), name, Palette.MUTED,
                    List.of(description, Component.empty(), line(Msg.of("ostats.privacy.locked"), state)), locale));
                continue;
            }
            final List<Component> switchLore = List.of(description, Component.empty(), Msg.of("ostats.privacy.now", Argument.component("state", state)),
                Msg.of(on ? "ostats.privacy.click-off" : "ostats.privacy.click-on"));
            this.button(menu, slots[i], button(on ? Material.LIME_DYE : Material.GRAY_DYE, name, switchLore, locale),
                p -> this.change(p, menu, privacy.setting(), Boolean.toString(!on)));
        }
    }

    /** The privacy switches shown: the shop one only with oShops installed. */
    private List<Privacy> privacySwitches() {
        final List<Privacy> out = new ArrayList<>();
        for (final Privacy privacy : Privacy.values()) {
            if (privacy != Privacy.HIDE_SHOPS || this.config().shops()) {
                out.add(privacy);
            }
        }
        return out;
    }

    /** Changes one of the viewer's own settings (re-checked at the click) and shows the page again. */
    private void change(final Player viewer, final Menu menu, final String setting, final String value) {
        if (!menu.own || !viewer.getUniqueId().equals(menu.target.id())) {
            return;
        }
        if (!PlayerSettings.allowed(this.config(), setting, value)) {
            return; // e.g. locked since the page was drawn (reload); the website checks the same
        }
        if (!this.tracking.setSetting(viewer.getUniqueId(), setting, value)) {
            final boolean busy = this.tracking.storage().state() == StorageManager.State.MIGRATING;
            Texts.send(viewer, Msg.of(busy ? "ostats.storage.busy" : "ostats.storage.unavailable"), busy ? Sounds.WARN : Sounds.ERROR);
            return;
        }
        this.refresh(viewer, menu, Sounds.SUCCESS);
    }

    // ---------------------------------------------------------------- leaderboards

    private void renderTops(final Menu menu, final Locale locale) {
        final List<StatCategory> categories = new ArrayList<>();
        final List<StatCatalog.Definition> stats = this.boards.stats();
        for (final StatCategory category : StatCategory.values()) {
            if (stats.stream().anyMatch(d -> d.category() == category)) {
                categories.add(category);
            }
        }
        if (categories.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.nothing-yet"), List.of(), locale));
            return;
        }
        this.categoryButtons(menu, categories, Page.TOPS_CATEGORY, category -> List.of(), locale);
    }

    private void renderTopsCategory(final Menu menu, final Locale locale) {
        int i = 0;
        for (final StatCatalog.Definition definition : this.boards.stats()) {
            if (definition.category() != menu.category || i >= GRID.length) {
                continue;
            }
            final List<Component> lore = new ArrayList<>();
            if (Leaderboards.fewestFirst(definition.key())) {
                lore.add(Msg.of("ostats.menu.fewest-first", Argument.component("time",
                    this.texts.duration(this.config().fewestMinMillis(Period.ALL_TIME), locale))));
                lore.add(Component.empty());
            }
            lore.add(Msg.of("ostats.menu.open-board"));
            this.button(menu, GRID[i++], button(definition.icon(), statName(definition.key()), lore, locale), p -> {
                menu.boardStat = definition.key();
                menu.period = Period.ALL_TIME;
                menu.board = null;
                this.go(p, menu, Page.BOARD);
            });
        }
    }

    /** The board's period: the chosen one, or all time for stats without history. */
    private Period boardPeriod(final Menu menu) {
        final StatCatalog.Definition definition = StatCatalog.get(menu.boardStat);
        return definition != null && definition.daily() ? menu.period : Period.ALL_TIME;
    }

    private void renderBoard(final Player viewer, final Menu menu, final Locale locale) {
        final StatCatalog.Definition definition = StatCatalog.get(menu.boardStat);
        final Leaderboards.Key key = new Leaderboards.Key(menu.boardStat, this.boardPeriod(menu));
        if (definition == null || !this.boards.available(key)) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.nothing-yet"), List.of(), locale));
            return;
        }
        if (definition.daily()) {
            final Period next = menu.period.next();
            this.button(menu, PERIOD, button(Material.CLOCK, Msg.of("ostats.menu.period", Argument.component("period", periodName(menu.period))),
                List.of(Msg.of("ostats.menu.period-lore", Argument.component("period", periodName(next)))), locale), p -> {
                    menu.period = next;
                    menu.board = null;
                    menu.index = 0;
                    this.redraw(p, menu, Sounds.CLICK);
                });
        }
        final Leaderboards.Board board = menu.board;
        if (board == null || !board.key().equals(key)) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.loading"), List.of(), locale));
            this.whenLoaded(viewer, menu, "load the leaderboard of " + key.stat(), this.boards.board(key), (p, loaded) -> {
                if (menu.page == Page.BOARD && key.equals(new Leaderboards.Key(menu.boardStat, this.boardPeriod(menu)))) {
                    menu.board = loaded;
                    this.refresh(p, menu, null);
                }
            });
            return;
        }
        final List<Leaderboards.Entry> top = board.top();
        if (top.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.board-empty"), List.of(), locale));
        } else {
            final int first = this.page(menu, top.size(), locale);
            final boolean mayCompare = Permissions.has(viewer, Permissions.COMPARE);
            for (int slot = 0; slot < PAGE_SIZE && first + slot < top.size(); slot++) {
                final Leaderboards.Entry entry = top.get(first + slot);
                final boolean me = entry.id().equals(viewer.getUniqueId());
                final List<Component> lore = new ArrayList<>();
                lore.add(line(statName(definition.key()), this.value(viewer, definition, entry.value())));
                lore.add(Component.empty());
                lore.add(Msg.of("ostats.menu.click-profile"));
                if (mayCompare && !me) {
                    lore.add(Msg.of("ostats.menu.shift-compare"));
                }
                final KnownPlayer player = new KnownPlayer(entry.id(), entry.name());
                this.button(menu, slot, head(player, Msg.of("ostats.menu.board-entry", Argument.component("rank", this.texts.number(entry.rank(), locale)),
                    Argument.string("player", entry.name())), lore, locale), (p, shift) -> {
                        if (shift && mayCompare && !me) {
                            this.startCompare(p, menu, player, null, Page.BOARD);
                        } else {
                            this.open(p, player); // plays OPEN, or ERROR when not allowed
                        }
                    });
            }
        }
        menu.set(OWN_RANK, this.standing(viewer, definition, board, locale));
    }

    /** The viewer's own place on the board (also outside the top, and when they aren't shown). */
    private ItemStack standing(final Player viewer, final StatCatalog.Definition definition, final Leaderboards.Board board, final Locale locale) {
        final Leaderboards.Standing standing = board.standing(viewer.getUniqueId());
        final Component name;
        final List<Component> lore = new ArrayList<>();
        if (standing.rank() != null) {
            name = Msg.of("ostats.menu.your-rank", Argument.component("rank", this.texts.number(standing.rank(), locale)));
            lore.add(line(statName(definition.key()), this.value(viewer, definition, standing.value())));
            if (!board.shown(viewer.getUniqueId())) {
                lore.add(Msg.of("ostats.menu.rank-private")); // left the leaderboards or excluded: only they see it
            }
        } else if (standing.needsPlaytime()) {
            name = Msg.of("ostats.menu.not-ranked");
            lore.add(Msg.of("ostats.menu.needs-playtime", Argument.component("time", this.texts.duration(board.minPlaytime(), locale))));
        } else {
            name = Msg.of("ostats.menu.not-ranked");
        }
        return head(self(viewer), name, lore, locale);
    }

    // ---------------------------------------------------------------- compare

    /** Online players the viewer may compare with, by name. */
    private List<Player> comparable(final Player viewer) {
        final List<Player> out = new ArrayList<>();
        for (final Player other : Bukkit.getOnlinePlayers()) {
            if (!other.equals(viewer) && canSee(viewer, other)
                && Access.compare(viewer, this.config(), this.tracking.settings(other.getUniqueId())) == Access.Result.ALLOWED) {
                out.add(other);
            }
        }
        out.sort(Comparator.comparing(p -> p.getName().toLowerCase(Locale.ROOT)));
        return out;
    }

    /** Whether the viewer can see the other player (vanish plugins); read from the global thread, so a failure counts as not. */
    private static boolean canSee(final Player viewer, final Player other) {
        try {
            return viewer.canSee(other);
        } catch (final RuntimeException e) {
            return false;
        }
    }

    private void renderPick(final Player viewer, final Menu menu, final Locale locale) {
        final List<Player> players = this.comparable(viewer);
        if (players.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.pick-empty"), List.of(), locale));
            return;
        }
        final int first = this.page(menu, players.size(), locale);
        for (int slot = 0; slot < PAGE_SIZE && first + slot < players.size(); slot++) {
            final Player other = players.get(first + slot);
            final KnownPlayer player = new KnownPlayer(other.getUniqueId(), other.getName());
            this.button(menu, slot, head(player, Component.text(other.getName(), Palette.HL), List.of(Msg.of("ostats.menu.pick-lore")), locale),
                p -> this.startCompare(p, menu, player, null, Page.PICK));
        }
    }

    /** Reads what the compare needs ({@code theirs} when already read), checks it is allowed and shows it. */
    private void startCompare(final Player viewer, final Menu menu, final KnownPlayer other, final @Nullable PlayerView theirs, final Page back) {
        if (other.id().equals(viewer.getUniqueId())) {
            Texts.send(viewer, Msg.of("ostats.privacy.compare-self"), Sounds.ERROR);
            return;
        }
        if (!Permissions.has(viewer, Permissions.COMPARE)) {
            Texts.send(viewer, Msg.of("ostats.common.no-permission"), Sounds.ERROR);
            return;
        }
        final CompletableFuture<PlayerView> mine = this.tracking.view(viewer.getUniqueId());
        final CompletableFuture<PlayerView> otherView = theirs != null ? CompletableFuture.completedFuture(theirs) : this.tracking.view(other.id());
        this.whenLoaded(viewer, menu, "compare with " + other.name(), mine.thenCombine(otherView, Pair::new), (p, pair) -> {
            final Comparison comparison = this.comparison(p, other, pair.mine(), pair.theirs(), back);
            if (comparison == null) {
                return;
            }
            menu.comparison = comparison;
            menu.comparePeriod = Period.ALL_TIME;
            this.go(p, menu, Page.COMPARE);
        });
    }

    private void comparePeriodButton(final Menu menu, final Locale locale) {
        final Period next = menu.comparePeriod.next();
        this.button(menu, PERIOD, button(Material.CLOCK, Msg.of("ostats.menu.period", Argument.component("period", periodName(menu.comparePeriod))),
            List.of(Msg.of("ostats.menu.period-lore", Argument.component("period", periodName(next)))), locale), p -> {
                menu.comparePeriod = next;
                this.refresh(p, menu, Sounds.CLICK);
            });
    }

    private void renderCompare(final Player viewer, final Menu menu, final Locale locale) {
        final Comparison c = menu.comparison;
        if (c == null) {
            return;
        }
        menu.set(COMPARE_ME, head(self(viewer), Component.text(viewer.getName(), Palette.HL), this.summary(c.mine(), locale), locale));
        menu.set(COMPARE_VS, info(Material.SPYGLASS, Msg.of("ostats.compare.title", Argument.string("player", c.other().name())),
            List.of(), locale));
        menu.set(COMPARE_OTHER, head(c.other(), Component.text(c.other().name(), Palette.HL), this.summary(c.theirs(), locale), locale));
        this.categoryButtons(menu, this.categories(this.shopsVisible(viewer, c.other().id(), c.theirs().settings())), Page.COMPARE_CATEGORY,
            category -> List.of(), locale);
        this.comparePeriodButton(menu, locale);
    }

    private void renderCompareCategory(final Player viewer, final Menu menu, final Locale locale) {
        final Comparison c = menu.comparison;
        if (c == null) {
            return;
        }
        int i = 0;
        boolean causesDone = false;
        for (final StatCatalog.Definition definition : StatCatalog.of(menu.category)) {
            if (!this.shown(definition) || i >= GRID.length) {
                continue;
            }
            final String key = definition.key();
            if (key.startsWith(StatCatalog.DEATHS_BY)) {
                if (!causesDone) {
                    causesDone = true;
                    menu.set(GRID[i++], this.compareCauses(c, locale));
                }
                continue;
            }
            final Period period = definition.daily() ? menu.comparePeriod : Period.ALL_TIME;
            final long mine = c.mine().value(key, period);
            final long theirs = c.theirs().value(key, period);
            final List<Component> lore = List.of(
                periodName(period),
                Msg.of("ostats.compare.you", Argument.component("value", this.value(viewer, definition, mine)),
                    Argument.component("arrow", arrow(key, mine, theirs))),
                Msg.of("ostats.compare.other", Argument.string("player", c.other().name()),
                    Argument.component("value", this.value(viewer, definition, theirs))));
            menu.set(GRID[i++], info(definition.icon(), statName(key), lore, locale));
        }
        this.comparePeriodButton(menu, locale);
    }

    /** Death causes of both players (all time: causes have no history). */
    private ItemStack compareCauses(final Comparison c, final Locale locale) {
        final List<Component> lore = new ArrayList<>();
        lore.add(periodName(Period.ALL_TIME));
        lore.add(Msg.of("ostats.compare.causes-header", Argument.string("player", c.other().name())));
        for (final String cause : StatCatalog.DEATH_CAUSES) {
            final String key = StatCatalog.DEATHS_BY + cause;
            final long mine = c.mine().total(key);
            final long theirs = c.theirs().total(key);
            if (mine == 0 && theirs == 0) {
                continue;
            }
            lore.add(Msg.of("ostats.compare.cause", Argument.component("name", Msg.of("ostats.cause." + cause)),
                Argument.component("you", this.texts.number(mine, locale)), Argument.component("arrow", arrow(key, mine, theirs)),
                Argument.component("other", this.texts.number(theirs, locale))));
        }
        if (lore.size() == 2) {
            lore.add(Msg.of("ostats.menu.nothing-yet"));
        }
        return info(Material.WITHER_ROSE, Msg.of("ostats.menu.death-causes"), lore, locale);
    }

    /** ▲ green when you're better, ▼ red when worse; for neutral stats only more or less; = when equal. */
    static Component arrow(final String stat, final long mine, final long theirs) {
        if (mine == theirs) {
            return Msg.of("ostats.compare.same");
        }
        return switch (StatCatalog.better(stat)) {
            case MORE -> Msg.of(mine > theirs ? "ostats.compare.better" : "ostats.compare.worse");
            case LESS -> Msg.of(mine < theirs ? "ostats.compare.better" : "ostats.compare.worse");
            case NEUTRAL -> Msg.of(mine > theirs ? "ostats.compare.more" : "ostats.compare.less");
        };
    }

    // ---------------------------------------------------------------- milestones

    /** The milestone's icon: its own from milestones.yml, else its stat's. */
    private static ItemStack icon(final Milestone milestone) {
        if (milestone.icon() != null) {
            final ItemType type = itemType(milestone.icon());
            if (type != null && type != ItemType.AIR) {
                return type.createItemStack();
            }
        }
        final StatCatalog.Definition definition = StatCatalog.get(milestone.stat());
        return new ItemStack(definition == null ? Material.NETHER_STAR : definition.icon());
    }

    /** Reached milestones get the enchanted look. */
    private static ItemStack glint(final ItemStack stack) {
        final ItemMeta meta = stack.getItemMeta();
        meta.setEnchantmentGlintOverride(true);
        stack.setItemMeta(meta);
        return stack;
    }

    private Component reachedLine(final long when, final Locale locale) {
        return when == MilestoneRecord.BEFORE ? Msg.of("ostats.milestone.reached-earlier")
            : Msg.of("ostats.milestone.reached-on", Argument.component("date", this.texts.date(when, locale)));
    }

    private void renderMilestones(final Player viewer, final Menu menu, final Locale locale) {
        final Map<String, Long> reached = menu.view.milestones();
        final List<Milestone> ordered = new ArrayList<>(this.milestones.active());
        // Reached first, newest first ("earlier" ones after the dated ones), then the rest in file order.
        ordered.sort(Comparator.comparingLong((Milestone m) -> reached.containsKey(m.id()) ? -reached.get(m.id()) - 1 : 1));
        if (ordered.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.nothing-yet"), List.of(), locale));
            return;
        }
        final String unit = this.distanceUnit(viewer);
        final int first = this.page(menu, ordered.size(), locale);
        for (int slot = 0; slot < PAGE_SIZE && first + slot < ordered.size(); slot++) {
            final Milestone milestone = ordered.get(first + slot);
            final Long when = reached.get(milestone.id());
            final List<Component> lore = new ArrayList<>();
            if (when != null) {
                lore.add(this.reachedLine(when, locale));
            } else {
                final StatCatalog.Definition definition = StatCatalog.get(milestone.stat());
                final long value = Math.min(menu.view.total(milestone.stat()), milestone.threshold());
                lore.add(Msg.of("ostats.milestone.progress",
                    Argument.component("value", definition == null ? this.texts.number(value, locale) : this.value(viewer, definition, value)),
                    Argument.component("total", definition == null ? this.texts.number(milestone.threshold(), locale)
                        : this.value(viewer, definition, milestone.threshold()))));
            }
            if (milestone.everyone()) {
                lore.add(Msg.of("ostats.milestone.everyone"));
            }
            final ItemStack icon = icon(milestone);
            menu.set(slot, info(when != null ? glint(icon) : icon,
                MilestoneAnnouncer.name(milestone, this.texts, locale, unit), lore, locale));
        }
    }

    private void renderCommunity(final Player viewer, final Menu menu, final Locale locale) {
        final List<Milestone> goals = this.milestones.activeGoals();
        if (goals.isEmpty()) {
            menu.set(MIDDLE, info(Material.PAPER, Msg.of("ostats.menu.nothing-yet"), List.of(), locale));
            return;
        }
        final Map<String, Long> reached = this.milestones.goalsReached();
        final Map<String, Long> progress = this.milestones.goalProgress();
        final String unit = this.distanceUnit(viewer);
        final int first = this.page(menu, goals.size(), locale);
        for (int slot = 0; slot < PAGE_SIZE && first + slot < goals.size(); slot++) {
            final Milestone goal = goals.get(first + slot);
            final Long when = reached.get(goal.id());
            final List<Component> lore = new ArrayList<>();
            if (when != null) {
                lore.add(this.reachedLine(when, locale));
            } else if (progress.containsKey(goal.id())) {
                final StatCatalog.Definition definition = StatCatalog.get(goal.stat());
                final long value = Math.min(progress.get(goal.id()), goal.threshold());
                lore.add(Msg.of("ostats.milestone.community-progress",
                    Argument.component("value", definition == null ? this.texts.number(value, locale) : this.value(viewer, definition, value)),
                    Argument.component("total", definition == null ? this.texts.number(goal.threshold(), locale)
                        : this.value(viewer, definition, goal.threshold()))));
            } else {
                lore.add(Msg.of("ostats.milestone.community-pending"));
            }
            final ItemStack icon = icon(goal);
            menu.set(slot, info(when != null ? glint(icon) : icon, MilestoneAnnouncer.name(goal, this.texts, locale, unit),
                lore, locale));
        }
    }

    // ================================================================== items

    static ItemStack filler() {
        final ItemStack pane = new ItemStack(Material.GRAY_STAINED_GLASS_PANE);
        final ItemMeta meta = pane.getItemMeta();
        meta.displayName(Component.empty());
        meta.setHideTooltip(true);
        pane.setItemMeta(meta);
        return pane;
    }

    /** A button: name in primary, lore in muted, no italics, rendered for the viewer. */
    private static ItemStack button(final Material material, final Component name, final List<Component> lore, final Locale locale) {
        return item(new ItemStack(material), name, Palette.PRIMARY, lore, locale);
    }

    /** An item that only shows something: name in hl. */
    private static ItemStack info(final Material material, final Component name, final List<Component> lore, final Locale locale) {
        return item(new ItemStack(material), name, Palette.HL, lore, locale);
    }

    private static ItemStack info(final ItemStack stack, final Component name, final List<Component> lore, final Locale locale) {
        return item(stack, name, Palette.HL, lore, locale);
    }

    private static ItemStack item(final ItemStack stack, final Component name, final TextColor color, final List<Component> lore,
                                  final Locale locale) {
        final ItemMeta meta = stack.getItemMeta();
        // Msg gives every message the base text colour: names and lore set theirs explicitly (values keep <hl>).
        meta.displayName(render(name.color(color), locale));
        meta.lore(lore.stream().map(line -> render(line.color(Palette.MUTED), locale)).toList());
        stack.setItemMeta(meta);
        return stack;
    }

    /** Item names and lore aren't re-rendered per viewer, so they are rendered here, without italics. */
    private static Component render(final Component component, final Locale locale) {
        return GlobalTranslator.render(component, locale).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack head(final KnownPlayer player, final Component name, final List<Component> lore, final Locale locale) {
        final ItemStack stack = new ItemStack(Material.PLAYER_HEAD);
        if (stack.getItemMeta() instanceof final SkullMeta skull) {
            skull.setPlayerProfile(Bukkit.createProfile(player.id(), player.name()));
            stack.setItemMeta(skull);
        }
        return item(stack, name, Palette.HL, lore, locale);
    }

    private static @Nullable ItemType itemType(final String id) {
        final NamespacedKey key = NamespacedKey.fromString(id);
        return key == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.ITEM).get(key);
    }

    /** The item of a block or item list entry; blocks without an item (crops, wall torches) show as paper. */
    private static ItemStack materialIcon(final String id) {
        final ItemType type = itemType(id);
        return type == null || type == ItemType.AIR ? new ItemStack(Material.PAPER) : type.createItemStack();
    }

    private static Component materialName(final String id, final boolean block) {
        final NamespacedKey key = NamespacedKey.fromString(id);
        if (key != null) {
            if (block) {
                final BlockType blockType = RegistryAccess.registryAccess().getRegistry(RegistryKey.BLOCK).get(key);
                if (blockType != null) {
                    return Component.translatable(blockType.translationKey());
                }
            }
            final ItemType itemType = itemType(id);
            if (itemType != null) {
                return Component.translatable(itemType.translationKey());
            }
        }
        return Component.text(id);
    }

    private static ItemStack entityIcon(final String id) {
        final ItemType egg = itemType(id + "_spawn_egg");
        return egg == null ? new ItemStack(Material.NAME_TAG) : egg.createItemStack();
    }

    private static Component entityName(final String id) {
        final NamespacedKey key = NamespacedKey.fromString(id);
        final EntityType type = key == null ? null : RegistryAccess.registryAccess().getRegistry(RegistryKey.ENTITY_TYPE).get(key);
        return type == null ? Component.text(id) : Component.translatable(type.translationKey());
    }
}
