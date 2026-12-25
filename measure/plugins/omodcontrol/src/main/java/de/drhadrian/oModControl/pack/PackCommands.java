package de.drhadrian.oModControl.pack;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import de.drhadrian.oModControl.check.CheckService;
import de.drhadrian.oModControl.command.Permissions;
import de.drhadrian.oModControl.log.Actor;
import de.drhadrian.oModControl.modrinth.ModrinthException;
import de.drhadrian.oModControl.storage.PackFileRecord;
import de.drhadrian.oModControl.text.Msg;
import de.drhadrian.oModControl.text.Texts;
import de.drhadrian.oModControl.ui.Sounds;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.translation.Argument;
import org.bukkit.command.CommandSender;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.UnaryOperator;

/** {@code /mods pack}: what is in the modpack, and {@code /mods pack build}: the .mrpack file. */
public final class PackCommands {

    private final PackService packs;
    private final CheckService checks;
    private final PackImport importer;
    private final File folder;
    private final File importFolder;
    private final Texts texts;
    private final Executor async;
    private final Logger logger;

    /**
     * @param folder       where built packs are written ({@code plugins/oModControl/packs})
     * @param importFolder where packs to import are put ({@code plugins/oModControl/import})
     */
    public PackCommands(final PackService packs, final CheckService checks, final PackImport importer, final File folder, final File importFolder,
                        final Texts texts, final Executor async, final Logger logger) {
        this.packs = packs;
        this.checks = checks;
        this.importer = importer;
        this.folder = folder;
        this.importFolder = importFolder;
        this.texts = texts;
        this.async = async;
        this.logger = logger;
    }

    /** The {@code pack} branch; more subcommands are added to it by the caller. */
    public LiteralArgumentBuilder<CommandSourceStack> tree(final UnaryOperator<Command<CommandSourceStack>> safe) {
        return Commands.literal("pack")
            .requires(source -> Permissions.has(source.getSender(), Permissions.PACK))
            .executes(safe.apply(ctx -> this.info(ctx.getSource().getSender())))
            .then(Commands.literal("build").executes(safe.apply(ctx -> this.build(ctx.getSource().getSender()))))
            .then(Commands.literal("import")
                .executes(safe.apply(ctx -> this.importHelp(ctx.getSource().getSender())))
                .then(Commands.argument("file", StringArgumentType.word())
                    .suggests((ctx, builder) -> {
                        for (final String name : this.importable()) {
                            if (name.toLowerCase(Locale.ROOT).startsWith(builder.getRemainingLowerCase())) {
                                builder.suggest(name);
                            }
                        }
                        return builder.buildFuture();
                    })
                    .executes(safe.apply(ctx -> this.importPack(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "file"))))));
    }

    /** The pack files in the import folder that can be imported, by name. */
    List<String> importable() {
        final String[] names = this.importFolder.list();
        if (names == null) {
            return List.of();
        }
        return java.util.Arrays.stream(names).filter(n -> n.matches(PackImport.NAME_PATTERN)).filter(n -> new File(this.importFolder, n).isFile())
            .sorted().limit(50).toList();
    }

    /** {@code /mods pack import} without a file: where to put one, and which are there. */
    int importHelp(final CommandSender sender) {
        if (deny(sender)) {
            return 0;
        }
        final List<String> names = this.importable();
        sender.sendMessage(Msg.of("omodcontrol.pack.import-help", Argument.string("folder", IMPORT_PATH)));
        sender.sendMessage(names.isEmpty() ? Msg.of("omodcontrol.pack.import-none")
            : Msg.of("omodcontrol.pack.import-files", Argument.string("files", String.join(", ", names))));
        return Command.SINGLE_SUCCESS;
    }

    static final String IMPORT_PATH = "plugins/oModControl/import/";

    int importPack(final CommandSender sender, final String name) {
        if (deny(sender)) {
            return 0;
        }
        final File file = new File(this.importFolder, name);
        if (!name.matches(PackImport.NAME_PATTERN) || !file.isFile()) {
            Texts.send(sender, Msg.of("omodcontrol.pack.import-missing", Argument.string("file", name), Argument.string("folder", IMPORT_PATH)),
                Sounds.ERROR);
            return 0;
        }
        sender.sendMessage(Msg.of("omodcontrol.pack.import-started", Argument.string("file", name)));
        this.importer.run(Actor.of(sender), file).whenComplete((result, error) -> {
            // Chat messages are safe from any thread.
            if (error != null) {
                final Throwable cause = cause(error);
                final String reason;
                if (cause instanceof Mrpack.PackException) {
                    reason = cause.getMessage();
                } else if (cause instanceof PackImport.Busy) {
                    reason = cause.getMessage();
                } else if (cause instanceof ModrinthException) {
                    reason = "Modrinth: " + ModrinthException.reason(cause);
                } else {
                    this.logger.error("Could not import the modpack " + name + " for " + sender.getName(), cause);
                    reason = "an unexpected error, see the server log";
                }
                Texts.send(sender, Msg.of("omodcontrol.pack.import-failed", Argument.string("file", name), Argument.string("reason", reason)),
                    Sounds.ERROR);
                return;
            }
            this.logger.info(sender.getName() + " imported the modpack " + name + ": " + result.imported() + " files.");
            final Locale locale = Texts.localeOf(sender);
            Texts.send(sender, Msg.of("omodcontrol.pack.imported", Argument.string("file", name),
                Argument.component("required", this.texts.number(result.required(), locale)),
                Argument.component("recommended", this.texts.number(result.recommended(), locale))), Sounds.SUCCESS);
            if (result.notOnModrinth() > 0) {
                sender.sendMessage(Msg.of("omodcontrol.pack.import-not-on-modrinth", Argument.component("count", this.texts.number(result.notOnModrinth(), locale))));
            }
            if (result.serverOnly() > 0) {
                sender.sendMessage(Msg.of("omodcontrol.pack.import-server-only", Argument.component("count", this.texts.number(result.serverOnly(), locale))));
            }
            if (result.overrides() > 0) {
                sender.sendMessage(Msg.of("omodcontrol.pack.import-overrides", Argument.component("count", this.texts.number(result.overrides(), locale))));
            }
            final String game = this.checks.settings().gameVersion();
            if (!result.packGame().isEmpty() && !result.packGame().equals(game)) {
                sender.sendMessage(Msg.of("omodcontrol.pack.import-other-game", Argument.string("pack", result.packGame()), Argument.string("game", game)));
            }
            if (!result.packLoader().isEmpty() && this.packs.settings().fabricLoader().isEmpty()) {
                sender.sendMessage(Msg.of("omodcontrol.pack.import-loader-hint", Argument.string("loader", result.packLoader())));
            }
        });
        return Command.SINGLE_SUCCESS;
    }

    /** The exception behind future wrappers. */
    static Throwable cause(final Throwable error) {
        Throwable e = error;
        while ((e instanceof CompletionException || e instanceof java.util.concurrent.ExecutionException) && e.getCause() != null) {
            e = e.getCause();
        }
        return e;
    }

    static boolean deny(final CommandSender sender) {
        if (Permissions.has(sender, Permissions.PACK)) {
            return false;
        }
        Texts.send(sender, Msg.of("omodcontrol.common.no-permission"), Sounds.ERROR);
        return true;
    }

    int info(final CommandSender sender) {
        if (deny(sender)) {
            return 0;
        }
        final Locale locale = Texts.localeOf(sender);
        final PackSettings settings = this.packs.settings();
        final List<PackFileRecord> files = List.copyOf(this.packs.files().values());
        if (files.isEmpty()) {
            sender.sendMessage(Msg.of("omodcontrol.pack.info-empty"));
            return Command.SINGLE_SUCCESS;
        }
        final long required = files.stream().filter(f -> f.client().equals(PackFileRecord.REQUIRED)).count();
        sender.sendMessage(Msg.of("omodcontrol.pack.info-header", Argument.string("name", settings.name()),
            Argument.string("version", this.packs.version())));
        sender.sendMessage(Msg.of("omodcontrol.pack.info-files", Argument.component("required", this.texts.number(required, locale)),
            Argument.component("optional", this.texts.number(files.size() - required, locale))));
        final Component loader = settings.fabricLoader().isEmpty() ? Msg.of("omodcontrol.pack.loader-missing")
            : Component.text(settings.fabricLoader());
        sender.sendMessage(Msg.of("omodcontrol.pack.info-game", Argument.string("game", this.checks.settings().gameVersion()),
            Argument.component("loader", loader)));
        sender.sendMessage(settings.modrinthProject().isEmpty() ? Msg.of("omodcontrol.pack.info-no-publish")
            : Msg.of("omodcontrol.pack.info-publish", Argument.string("project", settings.modrinthProject())));
        if (!this.packs.lastProblem().isEmpty()) {
            sender.sendMessage(Msg.of("omodcontrol.pack.info-problem", Argument.string("problem", this.packs.lastProblem())));
        }
        return Command.SINGLE_SUCCESS;
    }

    /** The pack as it is now, as .mrpack bytes, with the name it is saved under. */
    public record Built(String fileName, byte[] bytes) {
    }

    /** Builds the pack (throws {@link Mrpack.PackException} when it can't be built). */
    public Built bytes() throws Mrpack.PackException {
        final PackSettings settings = this.packs.settings();
        final String version = this.packs.version();
        final List<PackFileRecord> files = List.copyOf(this.packs.files().values());
        if (files.isEmpty()) {
            throw new Mrpack.PackException("the modpack is empty");
        }
        final byte[] bytes = Mrpack.write(new Mrpack.Header(settings.name(), settings.summary(), version, this.checks.settings().gameVersion(),
            settings.fabricLoader()), files);
        return new Built(Mrpack.fileName(settings.name(), version), bytes);
    }

    /** Writes the pack file (atomically, off the game threads); completes with where it went. */
    public CompletableFuture<File> write() {
        final Built built;
        try {
            built = this.bytes();
        } catch (final Mrpack.PackException e) {
            return CompletableFuture.failedFuture(e);
        }
        return CompletableFuture.supplyAsync(() -> {
            final File target = new File(this.folder, built.fileName());
            try {
                Files.createDirectories(this.folder.toPath());
                final Path temp = Files.createTempFile(this.folder.toPath(), built.fileName(), ".tmp");
                try {
                    Files.write(temp, built.bytes());
                    try {
                        Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (final AtomicMoveNotSupportedException e) {
                        Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                } finally {
                    Files.deleteIfExists(temp);
                }
            } catch (final IOException e) {
                throw new CompletionException(new Mrpack.PackException("could not write " + target.getPath() + ": " + e.getMessage(), e));
            }
            return target;
        }, this.async);
    }

    int build(final CommandSender sender) {
        if (deny(sender)) {
            return 0;
        }
        this.write().whenComplete((file, error) -> {
            // Chat messages are safe from any thread.
            if (error != null) {
                final Throwable cause = cause(error);
                if (!(cause instanceof Mrpack.PackException)) {
                    this.logger.error("Could not build the modpack for " + sender.getName(), cause);
                }
                Texts.send(sender, Msg.of("omodcontrol.pack.build-failed", Argument.string("reason", cause.getMessage())), Sounds.ERROR);
                return;
            }
            this.logger.info(sender.getName() + " wrote the modpack to " + file.getPath() + ".");
            Texts.send(sender, Msg.of("omodcontrol.pack.built", Argument.string("file", "plugins/oModControl/packs/" + file.getName())), Sounds.SUCCESS);
        });
        return Command.SINGLE_SUCCESS;
    }
}
