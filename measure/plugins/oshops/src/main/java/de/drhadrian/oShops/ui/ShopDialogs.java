package de.drhadrian.oShops.ui;

import de.drhadrian.oShops.Threads;
import de.drhadrian.oShops.command.Permissions;
import de.drhadrian.oShops.config.PluginConfig;
import de.drhadrian.oShops.shop.ItemTypes;
import de.drhadrian.oShops.shop.Shop;
import de.drhadrian.oShops.shop.ShopService;
import de.drhadrian.oShops.text.Msg;
import de.drhadrian.oShops.text.Palette;
import de.drhadrian.oShops.text.Texts;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.action.DialogActionCallback;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.input.SingleOptionDialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickCallback;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.ItemType;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * Buy and setup screens built with Paper's Dialog API (native Minecraft dialogs, no resource pack).
 * <p>
 * Threads (Folia): dialogs are shown on the viewer's thread, and button callbacks (which can come on
 * any thread) are handed to the viewer's thread before they do anything. The shop actions then check
 * that this thread also owns the shop's block.
 */
@SuppressWarnings("UnstableApiUsage")
public final class ShopDialogs {

    private static final int MAX_ITEM_CHOICES = 12;
    private static final ClickCallback.Options ONCE = ClickCallback.Options.builder()
        .uses(1)
        .lifetime(Duration.ofMinutes(10))
        .build();

    private final ShopService service;
    private final Threads threads;
    private final Texts texts;
    private final OpenDialogs open = new OpenDialogs();

    public ShopDialogs(final ShopService service) {
        this.service = service;
        this.threads = service.threads();
        this.texts = service.texts();
    }

    /** Dialogs are rendered for the viewer's language (guideline §5). */
    private static Component tr(final Player viewer, final Component component) {
        return render(component, viewer.locale());
    }

    private Component items(final Player viewer, final int amount, final ItemStack item) {
        return this.texts.items(amount, this.service.names().of(item), viewer.locale());
    }

    // ------------------------------------------------------------------ buying

    public void openBuy(final Player player, final Shop shop) {
        if (!Permissions.has(player, Permissions.BUY)) {
            Texts.send(player, Msg.of("oshops.common.no-permission"), Sounds.ERROR);
            return;
        }
        if (shop.frozen()) {
            Texts.send(player, Msg.of("oshops.shop.frozen"), Sounds.WARN);
            return;
        }
        final ItemStack item = shop.item();
        final ItemStack currency = shop.currency();
        if (!shop.isConfigured() || item == null || currency == null) {
            Texts.send(player, Msg.of("oshops.shop.not-ready", Argument.string("owner", shop.ownerName())), Sounds.ERROR);
            return;
        }
        final int stock = this.service.stockTrades(shop);
        if (stock <= 0) {
            Texts.send(player, Msg.of("oshops.buy.out-of-stock"), Sounds.ERROR);
            return;
        }
        final PluginConfig config = this.service.config();
        final int maxTrades = Math.min(stock, config.maxTradesPerPurchase());

        final List<DialogBody> body = new ArrayList<>();
        body.add(DialogBody.item(this.preview(item, shop.amount()))
            .showDecorations(true)
            .showTooltip(true)
            .description(DialogBody.plainMessage(tr(player, Msg.of("oshops.dialog.buy.offer",
                Argument.component("items", this.items(player, shop.amount(), item)),
                Argument.component("price", this.items(player, shop.price(), currency))))))
            .build());
        body.add(DialogBody.plainMessage(tr(player, Msg.of("oshops.dialog.buy.stock",
            Argument.component("trades", this.texts.number(stock, player.locale()))))));

        final List<DialogInput> inputs = new ArrayList<>();
        if (maxTrades > 1) {
            inputs.add(DialogInput.numberRange("trades", tr(player, Msg.of("oshops.dialog.buy.trades")), 1, maxTrades)
                .step(1f)
                .initial(1f)
                .width(300)
                .build());
        }

        final UUID shopId = shop.id();
        final int revision = shop.revision();
        final ActionButton buy = ActionButton.builder(tr(player, Msg.of("oshops.dialog.buy.confirm")))
            .width(120)
            .action(this.callback(player, (p, response) -> {
                final int trades = maxTrades > 1 ? readInt(response, "trades", 1) : 1;
                this.service.purchase(p, shopId, trades, revision);
            }))
            .build();

        this.show(player, Msg.of("oshops.dialog.buy.title", Argument.string("owner", shop.ownerName())), body, inputs, buy);
    }

    // ------------------------------------------------------------------ setup / editing

    /**
     * Opens the setup screen.
     *
     * @param candidates items the owner can choose to sell; one entry means the item is fixed
     */
    public void openSetup(final Player player, final Shop shop, final List<ItemStack> candidates) {
        if (candidates.isEmpty()) {
            Texts.send(player, Msg.of("oshops.setup.empty"), Sounds.WARN);
            return;
        }
        final List<ItemStack> choices = List.copyOf(candidates.subList(0, Math.min(candidates.size(), MAX_ITEM_CHOICES)));
        final PluginConfig config = this.service.config();
        final ItemStack currentItem = shop.item();
        final ItemStack currentCurrency = shop.currency();

        final List<DialogBody> body = new ArrayList<>();
        final List<DialogInput> inputs = new ArrayList<>();

        if (choices.size() == 1) {
            final ItemStack only = choices.getFirst();
            body.add(DialogBody.item(only)
                .showDecorations(false)
                .showTooltip(true)
                .description(DialogBody.plainMessage(tr(player, Msg.of("oshops.dialog.setup.selling",
                    Argument.component("item", this.service.names().of(only))))))
                .build());
        } else {
            final List<SingleOptionDialogInput.OptionEntry> entries = new ArrayList<>();
            for (int i = 0; i < choices.size(); i++) {
                final ItemStack choice = choices.get(i);
                entries.add(SingleOptionDialogInput.OptionEntry.create(Integer.toString(i), this.service.names().of(choice),
                    currentItem != null ? choice.isSimilar(currentItem) : i == 0));
            }
            inputs.add(DialogInput.singleOption("item", tr(player, Msg.of("oshops.dialog.setup.item")), entries).width(300).build());
        }

        if (shop.isConfigured() && currentCurrency != null) {
            body.add(DialogBody.plainMessage(tr(player, Msg.of("oshops.dialog.setup.stats",
                Argument.component("trades", this.texts.number(Math.max(0, this.service.stockTrades(shop)), player.locale())),
                Argument.component("earned", this.items(player, this.service.currencyInShop(shop), currentCurrency))))));
        }
        body.add(DialogBody.plainMessage(tr(player, Msg.of("oshops.dialog.setup.hint"))));

        inputs.add(DialogInput.numberRange("amount", tr(player, Msg.of("oshops.dialog.setup.amount")), 1, config.maxAmountPerTrade())
            .step(1f)
            .initial((float) clamp(shop.amount(), 1, config.maxAmountPerTrade()))
            .width(300)
            .build());

        final List<ItemType> currencies = config.currencies();
        final List<SingleOptionDialogInput.OptionEntry> currencyEntries = new ArrayList<>();
        final ItemType current = currentCurrency == null ? null : currencies.stream()
            .filter(type -> type.getKey().equals(currentCurrency.getType().getKey())).findFirst().orElse(null);
        final ItemType selected = current != null ? current : currencies.getFirst();
        for (final ItemType type : currencies) {
            currencyEntries.add(SingleOptionDialogInput.OptionEntry.create(type.getKey().asString(),
                this.service.names().of(type.createItemStack()), type == selected));
        }
        inputs.add(DialogInput.singleOption("currency", tr(player, Msg.of("oshops.dialog.setup.currency")), currencyEntries).width(300).build());

        inputs.add(DialogInput.numberRange("price", tr(player, Msg.of("oshops.dialog.setup.price")), 1, config.maxPrice())
            .step(1f)
            .initial((float) clamp(shop.price(), 1, config.maxPrice()))
            .width(300)
            .build());

        final UUID shopId = shop.id();
        final ActionButton save = ActionButton.builder(tr(player, Msg.of("oshops.dialog.setup.save")))
            .width(120)
            .action(this.callback(player, (p, response) -> {
                final ItemStack item;
                if (choices.size() == 1) {
                    item = choices.getFirst();
                } else {
                    final int index = parseInt(response.getText("item"), -1);
                    if (index < 0 || index >= choices.size()) {
                        Texts.send(p, Msg.of("oshops.setup.invalid"), Sounds.ERROR);
                        return;
                    }
                    item = choices.get(index);
                }
                final String currencyKey = response.getText("currency");
                final ItemType currency = ItemTypes.parse(currencyKey);
                if (currency == null) {
                    Texts.send(p, Msg.of("oshops.setup.invalid"), Sounds.ERROR);
                    return;
                }
                this.service.configure(p, shopId, item, readInt(response, "amount", -1), currency, readInt(response, "price", -1));
            }))
            .build();

        // History: the shop's own sales, for its owner and for staff (/shop edit).
        final List<ActionButton> extra = new ArrayList<>();
        if (this.service.canSeeSales(player, shop)) {
            extra.add(ActionButton.builder(tr(player, Msg.of("oshops.dialog.setup.history")))
                .width(120)
                .action(this.callback(player, (p, response) -> this.openHistory(p, shopId, 1)))
                .build());
        }
        this.show(player, Msg.of("oshops.dialog.setup.title"), body, inputs, save, extra);
    }

    // ------------------------------------------------------------------ sales history

    /** Sales per page in the history dialog. */
    public static final int HISTORY_PAGE = 10;

    /**
     * The shop's own sales, newest first, ten per page with Previous/Next page and Close. Read from
     * the storage, then shown on the player's thread.
     */
    public void openHistory(final Player player, final UUID shopId, final int page) {
        final Shop shop = this.service.registry().byId(shopId);
        if (shop == null) {
            Texts.send(player, Msg.of("oshops.shop.gone"), Sounds.ERROR);
            return;
        }
        if (!this.service.canSeeSales(player, shop)) {
            Texts.send(player, Msg.of("oshops.common.no-permission"), Sounds.ERROR);
            return;
        }
        if (!this.service.checkReadable(player)) {
            return;
        }
        final String owner = shop.ownerName();
        final Component location = this.texts.location(shop.anchor());
        this.service.salesPage(shopId, page, HISTORY_PAGE).whenComplete((result, error) -> {
            if (error != null) {
                this.service.logger().error("Could not read the sales history of shop " + shopId + " for " + player.getName(), error);
                Texts.send(player, Msg.of("oshops.staff.storage-error"), Sounds.ERROR); // safe from any thread
                return;
            }
            this.threads.onPlayer(player, () -> this.runSafely(player, () -> this.showHistory(player, shopId, owner, location, result)));
        });
    }

    private void showHistory(final Player player, final UUID shopId, final String owner, final Component location,
                             final ShopService.SalesPage result) {
        final java.util.Locale locale = player.locale();
        final List<Component> lines = new ArrayList<>();
        lines.add(Msg.of("oshops.dialog.history.header", Argument.string("owner", owner), Argument.component("location", location),
            Argument.component("page", this.texts.number(result.page(), locale))));
        if (result.rows().isEmpty()) {
            lines.add(Msg.of(result.page() == 1 ? "oshops.dialog.history.empty" : "oshops.dialog.history.no-more"));
        }
        for (final de.drhadrian.oShops.storage.TransactionRecord row : result.rows()) {
            lines.add(Msg.of("oshops.dialog.history.entry",
                Argument.component("time", this.texts.time(row.time(), locale)),
                Argument.string("buyer", row.buyerName()),
                Argument.component("items", this.texts.items(row.itemAmount(), this.service.storedItemName(row.item()), locale)),
                Argument.component("price", this.texts.items(row.priceTotal(), this.service.storedItemName(row.currency()), locale))));
        }
        final List<DialogBody> body = List.of(DialogBody.plainMessage(tr(player, Component.join(
            net.kyori.adventure.text.JoinConfiguration.newlines(), lines)), 400));

        final List<ActionButton> pages = new ArrayList<>();
        if (result.page() > 1) {
            pages.add(ActionButton.builder(tr(player, Msg.of("oshops.common.previous-page"))).width(120)
                .action(this.callback(player, (p, response) -> this.openHistory(p, shopId, result.page() - 1)))
                .build());
        }
        if (result.hasNext()) {
            pages.add(ActionButton.builder(tr(player, Msg.of("oshops.common.next-page"))).width(120)
                .action(this.callback(player, (p, response) -> this.openHistory(p, shopId, result.page() + 1)))
                .build());
        }
        final ActionButton close = ActionButton.builder(tr(player, Msg.of("oshops.common.close-button"))).width(120)
            .action(this.callback(player, (p, response) -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        final Component title = tr(player, Msg.of("oshops.dialog.history.title").color(Palette.PRIMARY)
            .decorate(net.kyori.adventure.text.format.TextDecoration.BOLD));
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(title)
                .canCloseWithEscape(true)
                .pause(false)
                .body(body)
                .build())
            .type(pages.isEmpty() ? DialogType.notice(close) : DialogType.multiAction(pages, close, pages.size())));
        this.open.opened(player);
        Threads.forPlayer(player, () -> {
            player.showDialog(dialog);
            player.playSound(Sounds.OPEN);
        });
    }

    // ------------------------------------------------------------------ helpers

    private void show(final Player player, final Component title, final List<DialogBody> body,
                      final List<DialogInput> inputs, final ActionButton confirm) {
        this.show(player, title, body, inputs, confirm, List.of());
    }

    /** With {@code extra} buttons between Confirm (first) and Cancel (last). */
    private void show(final Player player, final Component title, final List<DialogBody> body,
                      final List<DialogInput> inputs, final ActionButton confirm, final List<ActionButton> extra) {
        // Cancel also goes through a callback, only so we know the dialog is closed.
        final ActionButton cancel = ActionButton.builder(tr(player, Msg.of("oshops.common.cancel-button"))).width(120)
            .action(this.callback(player, (p, response) -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        final Component styledTitle = tr(player, title.color(Palette.PRIMARY).decorate(net.kyori.adventure.text.format.TextDecoration.BOLD));
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(styledTitle)
                .canCloseWithEscape(true)
                .pause(false)
                .body(body)
                .inputs(inputs)
                .build())
            .type(extra.isEmpty() ? DialogType.confirmation(confirm, cancel)
                : DialogType.multiAction(concat(confirm, extra), cancel, 1 + extra.size())));
        this.open.opened(player);
        Threads.forPlayer(player, () -> {
            player.showDialog(dialog);
            player.playSound(Sounds.OPEN);
        });
    }

    /**
     * Asks before something destructive (guideline: only for data that gets deleted or replaced).
     * Title in primary, Confirm in error colour on the left, Cancel on the right; WARN plays instead
     * of OPEN. Everything is rendered for the viewer's language. Escape and Cancel do nothing.
     */
    public void confirmDestructive(final Player player, final Component title, final Component body, final Runnable onConfirm) {
        final java.util.Locale locale = player.locale();
        final ActionButton confirm = ActionButton.builder(render(Msg.of("oshops.common.confirm-button").color(Palette.ERROR), locale))
            .width(120)
            .action(this.callback(player, (p, response) -> onConfirm.run()))
            .build();
        final ActionButton cancel = ActionButton.builder(render(Msg.of("oshops.common.cancel-button"), locale)).width(120)
            .action(this.callback(player, (p, response) -> Threads.forPlayer(p, () -> p.playSound(Sounds.CLICK))))
            .build();
        final Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(render(title.color(Palette.PRIMARY).decorate(net.kyori.adventure.text.format.TextDecoration.BOLD), locale))
                .canCloseWithEscape(true)
                .pause(false)
                .body(List.of(DialogBody.plainMessage(render(body, locale))))
                .build())
            .type(DialogType.confirmation(confirm, cancel)));
        this.open.opened(player);
        Threads.forPlayer(player, () -> {
            player.showDialog(dialog);
            player.playSound(Sounds.WARN);
        });
    }

    private static Component render(final Component component, final java.util.Locale locale) {
        return net.kyori.adventure.translation.GlobalTranslator.render(component, locale);
    }

    /** Runs a button action; an unexpected error is logged with context and the player gets a short message. */
    void runSafely(final Player player, final Runnable action) {
        try {
            action.run();
        } catch (final RuntimeException e) {
            this.service.logger().error("Error in a dialog button for " + player.getName() + " (" + player.getUniqueId() + ")", e);
            Texts.send(player, Msg.of("oshops.common.internal-error"), Sounds.ERROR);
        }
    }

    /** Which players may still have one of our dialogs open. */
    public OpenDialogs open() {
        return this.open;
    }

    /**
     * Wraps a callback so it only ever runs for the player the dialog was shown to, on that player's
     * thread (callbacks can come on any thread on Folia).
     */
    private DialogAction callback(final Player viewer, final BiConsumer<Player, DialogResponseView> action) {
        final UUID viewerId = viewer.getUniqueId();
        final DialogActionCallback callback = (final DialogResponseView response, final Audience audience) -> {
            if (audience instanceof final Player player && player.getUniqueId().equals(viewerId) && player.isOnline()) {
                this.open.answered(viewerId); // every button closes the dialog
                this.threads.onPlayer(player, () -> this.runSafely(player, () -> action.accept(player, response)));
            }
        };
        return DialogAction.customClick(callback, ONCE);
    }

    private static List<ActionButton> concat(final ActionButton first, final List<ActionButton> rest) {
        final List<ActionButton> all = new ArrayList<>();
        all.add(first);
        all.addAll(rest);
        return all;
    }

    private ItemStack preview(final ItemStack item, final int amount) {
        return item.asQuantity(clamp(amount, 1, item.getMaxStackSize()));
    }

    private static int readInt(final DialogResponseView response, final String key, final int fallback) {
        final Float value = response.getFloat(key);
        if (value == null || value.isNaN() || value.isInfinite()) {
            return fallback;
        }
        return Math.round(value);
    }

    private static int parseInt(final @Nullable String raw, final int fallback) {
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw);
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }

    private static int clamp(final int value, final int min, final int max) {
        return Math.max(min, Math.min(max, value));
    }
}
