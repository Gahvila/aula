package net.gahvila.aula.minigames.kokkikerho.command;

import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.core.AulaPermissions;
import net.gahvila.aula.minigames.kokkikerho.KokkikerhoManager;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoSpeech;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoLocationManager;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoLocationManager.PickupUpdateResult;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoLoc;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.*;
import net.gahvila.aula.minigames.kokkikerho.model.PickupMode;
import net.gahvila.gahvilacore.i18n.Language;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.CommandSender;
import net.minestom.server.command.builder.Command;
import net.minestom.server.command.builder.arguments.ArgumentType;
import net.minestom.server.command.builder.arguments.ArgumentWord;
import net.minestom.server.command.builder.suggestion.SuggestionEntry;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Minestom command handler for /kokkikerho.
 * Includes built-in /kokkikerho pos1 & pos2 selectors replacing WorldEdit selections.
 */
public class KokkikerhoCommand extends Command {

    private final KokkikerhoManager manager;
    private final AulaPermissions permissions;
    private final Map<UUID, Point> pos1Selections = new ConcurrentHashMap<>();
    private final Map<UUID, Point> pos2Selections = new ConcurrentHashMap<>();

    public KokkikerhoCommand(KokkikerhoManager manager, AulaPermissions permissions) {
        super("kokkikerho");
        this.manager = manager;
        this.permissions = permissions;

        setDefaultExecutor((sender, ctx) -> sendUsage(sender));
        registerPlayerSubcommands();
        registerAdminSubcommands();
    }

    private void sendUsage(CommandSender sender) {
        if (isAdmin(sender, null)) {
            KokkikerhoSpeech.send(sender,
                    "<yellow>Käyttö:</yellow> <white>/kokkikerho</white> "
                            + "<gray><join|leave|top|start|stop|reload|list|pos1|pos2|setorderprinter|addpickup|setstation|settable|...></gray>",
                    "<yellow>Usage:</yellow> <white>/kokkikerho</white> "
                            + "<gray><join|leave|top|start|stop|reload|list|pos1|pos2|setorderprinter|addpickup|setstation|settable|...></gray>");
        } else {
            KokkikerhoSpeech.send(sender,
                    "<yellow>Käyttö:</yellow> <white>/kokkikerho</white> <gray><join | leave | top></gray>",
                    "<yellow>Usage:</yellow> <white>/kokkikerho</white> <gray><join | leave | top></gray>");
        }
    }

    private void registerPlayerSubcommands() {
        // /kokkikerho join [player]
        var joinLit = ArgumentType.Literal("join");
        addSyntax((sender, ctx) -> {
            if (sender instanceof Player player) {
                manager.join(player);
            } else {
                KokkikerhoSpeech.send(sender,
                        "<red>Anna pelaajan nimi: /kokkikerho join <pelaaja></red>",
                        "<red>Specify a player name: /kokkikerho join <player></red>");
            }
        }, joinLit);

        var joinPlayerArg = playerNameArg("player", false);
        addConditionalSyntax(this::isAdmin, (sender, ctx) -> {
            String targetName = ctx.get(joinPlayerArg);
            Player target = findOnlinePlayer(targetName);
            if (target == null) {
                KokkikerhoSpeech.send(sender,
                        "<red>Pelaajaa <white>" + targetName + "</white> ei löytynyt!</red>",
                        "<red>Player <white>" + targetName + "</white> not found!</red>");
                return;
            }
            manager.join(target);
        }, joinLit, joinPlayerArg);

        // /kokkikerho leave [player]
        var leaveLit = ArgumentType.Literal("leave");
        addSyntax((sender, ctx) -> {
            if (sender instanceof Player player) {
                manager.leave(player);
            } else {
                KokkikerhoSpeech.send(sender,
                        "<red>Anna pelaajan nimi: /kokkikerho leave <pelaaja></red>",
                        "<red>Specify a player name: /kokkikerho leave <player></red>");
            }
        }, leaveLit);

        var leavePlayerArg = playerNameArg("player", true);
        addConditionalSyntax(this::isAdmin, (sender, ctx) -> {
            String targetName = ctx.get(leavePlayerArg);
            Player target = findOnlinePlayer(targetName);
            if (target == null) {
                KokkikerhoSpeech.send(sender,
                        "<red>Pelaajaa <white>" + targetName + "</white> ei löytynyt!</red>",
                        "<red>Player <white>" + targetName + "</white> not found!</red>");
                return;
            }
            if (!manager.leave(target, true)
                    && manager.getState() == KokkikerhoManager.MatchState.IN_PROGRESS
                    && manager.isInMatch(target)) {
                KokkikerhoSpeech.send(sender,
                        "<red>Pelaajaa ei voi poistaa kesken pelin. Käytä <white>/kokkikerho stop</white>.</red>",
                        "<red>Cannot remove a player mid-match. Use <white>/kokkikerho stop</white>.</red>");
            }
        }, leaveLit, leavePlayerArg);

        // /kokkikerho top [meals|fastest|coop|worst]
        var topLit = ArgumentType.Literal("top");
        addSyntax((sender, ctx) -> sendTopLeaderboard(sender, KokkikerhoAchievementManager.LeaderboardCategory.MEALS), topLit);

        var catArg = ArgumentType.Word("category");
        catArg.setSuggestionCallback((sender, ctx, suggestion) -> {
            String rem = suggestion.getInput().substring(suggestion.getStart() - 1).toLowerCase(Locale.ROOT);
            for (String c : List.of("meals", "fastest", "coop", "worst")) {
                if (c.startsWith(rem)) {
                    suggestion.addEntry(new SuggestionEntry(c));
                }
            }
        });
        addSyntax((sender, ctx) -> {
            String raw = ctx.get(catArg).toLowerCase(Locale.ROOT);
            KokkikerhoAchievementManager.LeaderboardCategory cat = switch (raw) {
                case "fastest", "time" -> KokkikerhoAchievementManager.LeaderboardCategory.FASTEST;
                case "coop", "fastest_coop" -> KokkikerhoAchievementManager.LeaderboardCategory.FASTEST_COOP;
                case "worst", "failed" -> KokkikerhoAchievementManager.LeaderboardCategory.WORST;
                default -> KokkikerhoAchievementManager.LeaderboardCategory.MEALS;
            };
            sendTopLeaderboard(sender, cat);
        }, topLit, catArg);
    }

    private void registerAdminSubcommands() {
        // Every admin subcommand is registered as a dedicated Command with setCondition(this::isAdmin)
        // so Minestom's GraphConverter evaluates the condition on the subcommand literal node itself
        // and completely omits all admin subcommands from non-admin players' DeclareCommandsPacket.

        // /kokkikerho start | stop | reload | list
        addSubcommand(adminSub("start", (sender, ctx) -> manager.forceStart(sender)));
        addSubcommand(adminSub("stop", (sender, ctx) -> manager.forceStop(sender)));
        addSubcommand(adminSub("reload", (sender, ctx) -> {
            manager.reloadConfigs();
            KokkikerhoSpeech.send(sender,
                    "<green>Kokkikerhon JSON-tiedostot ja reseptit ladattiin uudelleen!</green>",
                    "<green>Kokkikerho JSON files and recipes reloaded!</green>");
        }));
        addSubcommand(adminSub("list", (sender, ctx) -> handleList(sender)));

        // /kokkikerho pos1 | pos2 (built-in cuboid selection replacing WorldEdit)
        addSubcommand(adminSub("pos1", (sender, ctx) -> handleSetPos(sender, true)));
        addSubcommand(adminSub("pos2", (sender, ctx) -> handleSetPos(sender, false)));

        // /kokkikerho setorderprinter | clearorderprinter
        addSubcommand(adminSub("setorderprinter", (sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                KokkikerhoSpeech.send(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>");
                return;
            }
            Point target = player.getTargetBlockPosition(6);
            Pos spawnPos = target != null
                    ? new Pos(target.blockX() + 0.5, target.blockY() + 1.05, target.blockZ() + 0.5)
                    : player.getPosition();
            manager.getLocationManager().setOrderPrinter(spawnPos, target);
            KokkikerhoSpeech.send(player,
                    "<green>Tilaustulostimen sijainti asetettiin!</green>",
                    "<green>Order printer location set!</green>");
        }));

        addSubcommand(adminSub("clearorderprinter", (sender, ctx) -> {
            if (manager.getLocationManager().clearOrderPrinter()) {
                KokkikerhoSpeech.send(sender,
                        "<green>Tilaustulostimen sijainti tyhjennettiin!</green>",
                        "<green>Order printer location cleared!</green>");
            } else {
                KokkikerhoSpeech.send(sender,
                        "<yellow>Tilaustulostinta ei ollut asetettu.</yellow>",
                        "<yellow>No order printer was set.</yellow>");
            }
        }));

        // /kokkikerho addpickup / setpickup / replacepickup / removepickup / setpickupnpc
        var ingredientsArg = ingredientsWordArg();
        var modeArg = pickupModeArg();
        var spotIdArg = spotIdWordArg();

        Command addPickupCmd = adminSub("addpickup");
        addPickupCmd.addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleAddOrSetPickup(player, ctx.get(ingredientsArg), ctx.get(modeArg), false);
        }, ingredientsArg, modeArg);
        addSubcommand(addPickupCmd);

        Command setPickupCmd = adminSub("setpickup");
        setPickupCmd.addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleAddOrSetPickup(player, ctx.get(ingredientsArg), ctx.get(modeArg), true);
        }, ingredientsArg, modeArg);
        addSubcommand(setPickupCmd);

        Command replacePickupCmd = adminSub("replacepickup");
        replacePickupCmd.addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleReplacePickup(player, ctx.get(spotIdArg), ctx.get(ingredientsArg), ctx.get(modeArg));
        }, spotIdArg, ingredientsArg, modeArg);
        addSubcommand(replacePickupCmd);

        Command removePickupCmd = adminSub("removepickup", (sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon (tai anna ID).</red>",
                        "<red>Only a player can run this command (or specify an ID).</red>"));
                return;
            }
            handleRemovePickupAtTarget(player);
        });
        removePickupCmd.addSyntax((sender, ctx) -> handleRemovePickupById(sender, ctx.get(spotIdArg)), spotIdArg);
        addSubcommand(removePickupCmd);

        var npcNameArg = ArgumentType.Word("npcName");
        Command setPickupNpcCmd = adminSub("setpickupnpc");
        setPickupNpcCmd.addSyntax((sender, ctx) -> {
            String spotId = ctx.get(spotIdArg);
            String npcName = ctx.get(npcNameArg);
            String value = npcName.equalsIgnoreCase("clear") ? null : npcName;
            if (!manager.getLocationManager().setPickupNpc(spotId, value)) {
                KokkikerhoSpeech.send(sender,
                        "<red>Noutopistettä <white>" + spotId + "</white> ei löytynyt!</red>",
                        "<red>Pickup spot <white>" + spotId + "</white> not found!</red>");
                return;
            }
            if (value == null) {
                KokkikerhoSpeech.send(sender,
                        "<yellow>Noutopisteen <white>" + spotId + "</white> NPC-linkitys poistettu.</yellow>",
                        "<yellow>NPC link removed from pickup spot <white>" + spotId + "</white>.</yellow>");
            } else {
                KokkikerhoSpeech.send(sender,
                        "<green>Noutopiste <white>" + spotId + "</white> linkitetty NPC-hahmoon <yellow>" + value + "</yellow>!</green>",
                        "<green>Pickup spot <white>" + spotId + "</white> linked to NPC <yellow>" + value + "</yellow>!</green>");
            }
        }, spotIdArg, npcNameArg);
        addSubcommand(setPickupNpcCmd);

        // /kokkikerho addstation <type> | removestation
        var stationTypeArg = ArgumentType.Word("stationType");
        stationTypeArg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (KokkikerhoLoc loc : KokkikerhoLoc.values()) {
                suggestion.addEntry(new SuggestionEntry(loc.name()));
            }
        });
        Command addStationCmd = adminSub("addstation");
        addStationCmd.addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleAddStation(player, ctx.get(stationTypeArg));
        }, stationTypeArg);
        addSubcommand(addStationCmd);

        addSubcommand(adminSub("removestation", (sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleRemoveStation(player);
        }));

        // /kokkikerho addworkbench | removeworkbench [id]
        addSubcommand(adminSub("addworkbench", (sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleAddWorkbench(player);
        }));

        var wbIdArg = ArgumentType.Word("workbenchId");
        wbIdArg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (String id : manager.getLocationManager().getWorkbenchRegionIds()) {
                suggestion.addEntry(new SuggestionEntry(id));
            }
        });
        Command removeWbCmd = adminSub("removeworkbench", (sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon (tai anna ID).</red>",
                        "<red>Only a player can run this command (or specify an ID).</red>"));
                return;
            }
            handleRemoveWorkbenchAtTarget(player);
        });
        removeWbCmd.addSyntax((sender, ctx) -> handleRemoveWorkbenchById(sender, ctx.get(wbIdArg)), wbIdArg);
        addSubcommand(removeWbCmd);

        // /kokkikerho addtable <tableId> | removetable <tableId> | setcustomer <tableId> <entityType>
        var newTableIdArg = ArgumentType.Word("tableId");
        var existingTableIdArg = ArgumentType.Word("tableId");
        existingTableIdArg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (String id : manager.getLocationManager().getTableIds()) {
                suggestion.addEntry(new SuggestionEntry(id));
            }
        });
        var entityTypeArg = ArgumentType.Word("entityType");
        entityTypeArg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (EntityType type : EntityType.values()) {
                if (type != EntityType.PLAYER) {
                    suggestion.addEntry(new SuggestionEntry(type.key().value().toUpperCase(Locale.ROOT)));
                }
            }
        });

        Command addTableCmd = adminSub("addtable");
        addTableCmd.addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleAddTable(player, ctx.get(newTableIdArg));
        }, newTableIdArg);
        addSubcommand(addTableCmd);

        Command removeTableCmd = adminSub("removetable");
        removeTableCmd.addSyntax((sender, ctx) -> handleRemoveTable(sender, ctx.get(existingTableIdArg)), existingTableIdArg);
        addSubcommand(removeTableCmd);

        Command setCustomerCmd = adminSub("setcustomer");
        setCustomerCmd.addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi suorittaa tämän komennon.</red>",
                        "<red>Only a player can run this command.</red>"));
                return;
            }
            handleSetCustomer(player, ctx.get(existingTableIdArg), ctx.get(entityTypeArg));
        }, existingTableIdArg, entityTypeArg);
        addSubcommand(setCustomerCmd);
    }

    private Command adminSub(String name) {
        Command sub = new Command(name);
        sub.setCondition(this::isAdmin);
        return sub;
    }

    private Command adminSub(String name, net.minestom.server.command.builder.CommandExecutor defaultExecutor) {
        Command sub = adminSub(name);
        sub.setDefaultExecutor(defaultExecutor);
        return sub;
    }

    private void handleSetPos(CommandSender sender, boolean first) {
        if (!(sender instanceof Player player)) {
            KokkikerhoSpeech.send(sender,
                    "<red>Vain pelaaja voi valita kulmapisteet.</red>",
                    "<red>Only a player can select corner positions.</red>");
            return;
        }
        Point target = player.getTargetBlockPosition(6);
        Point chosen = target != null ? target : player.getPosition();
        String coords = chosen.blockX() + ", " + chosen.blockY() + ", " + chosen.blockZ();
        if (first) {
            pos1Selections.put(player.getUuid(), chosen);
            KokkikerhoSpeech.send(player,
                    "<green>Valinta pos1 asetettu: <white>" + coords + "</white></green>",
                    "<green>Selection pos1 set: <white>" + coords + "</white></green>");
        } else {
            pos2Selections.put(player.getUuid(), chosen);
            KokkikerhoSpeech.send(player,
                    "<green>Valinta pos2 asetettu: <white>" + coords + "</white></green>",
                    "<green>Selection pos2 set: <white>" + coords + "</white></green>");
        }
    }

    private @Nullable Point[] getSelection(Player player) {
        Point p1 = pos1Selections.get(player.getUuid());
        Point p2 = pos2Selections.get(player.getUuid());
        if (p1 == null || p2 == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Valitse ensin alue komennoilla <white>/kokkikerho pos1</white> ja <white>/kokkikerho pos2</white>!</red>",
                    "<red>Select a region first using <white>/kokkikerho pos1</white> and <white>/kokkikerho pos2</white>!</red>");
            return null;
        }
        return new Point[]{p1, p2};
    }

    private void handleAddOrSetPickup(Player player, String rawIngredients, String modeRaw, boolean replace) {
        List<String> ingredients = parseIngredientList(player, rawIngredients);
        if (ingredients == null) return;
        PickupMode mode = parsePickupMode(player, modeRaw);
        if (mode == null) return;
        Point[] sel = getSelection(player);
        if (sel == null) return;

        PickupUpdateResult result = replace
                ? manager.getLocationManager().setOrReplacePickupSpot(sel[0], sel[1], ingredients, mode)
                : manager.getLocationManager().addOrAppendPickupSpot(sel[0], sel[1], ingredients, mode);
        PickupSpotData spot = result.spot();

        String actionFi;
        String actionEn;
        if (replace) {
            actionFi = result.updatedExisting()
                    ? "<green>Raaka-ainepiste <white>#" + spot.id + "</white> korvattiin!</green>"
                    : "<green>Uusi raaka-ainepiste <white>#" + spot.id + "</white> asetettu!</green>";
            actionEn = result.updatedExisting()
                    ? "<green>Pickup spot <white>#" + spot.id + "</white> replaced!</green>"
                    : "<green>New pickup spot <white>#" + spot.id + "</white> set!</green>";
        } else {
            actionFi = result.updatedExisting()
                    ? "<green>Raaka-aineet lisättiin olemassa olevaan pisteeseen <white>#" + spot.id + "</white>!</green>"
                    : "<green>Uusi raaka-ainepiste <white>#" + spot.id + "</white> luotu!</green>";
            actionEn = result.updatedExisting()
                    ? "<green>Ingredients added to existing spot <white>#" + spot.id + "</white>!</green>"
                    : "<green>New pickup spot <white>#" + spot.id + "</white> created!</green>";
        }
        sendPickupDetails(player, actionFi, actionEn, spot);
    }

    private void handleReplacePickup(Player player, String spotId, String rawIngredients, String modeRaw) {
        List<String> ingredients = parseIngredientList(player, rawIngredients);
        if (ingredients == null) return;
        PickupMode mode = parsePickupMode(player, modeRaw);
        if (mode == null) return;

        PickupSpotData spot = manager.getLocationManager().replacePickupSpotById(spotId, ingredients, mode);
        if (spot == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Raaka-ainepistettä ID:llä <white>" + spotId + "</white> ei löytynyt! Näe ID:t komennolla <white>/kokkikerho list</white>.</red>",
                    "<red>Pickup spot with ID <white>" + spotId + "</white> not found! List IDs with <white>/kokkikerho list</white>.</red>");
            return;
        }
        sendPickupDetails(player,
                "<green>Raaka-ainepiste <white>#" + spot.id + "</white> päivitettiin!</green>",
                "<green>Pickup spot <white>#" + spot.id + "</white> updated!</green>",
                spot);
    }

    private void sendPickupDetails(Player player, String headlineFi, String headlineEn, PickupSpotData spot) {
        KokkikerhoSpeech.send(player,
                headlineFi + " <gray>(Raaka-aineet: <white>" + formatIngredients(spot)
                        + "</white>, tila: <yellow>" + spot.mode + "</yellow>, alue: " + formatBounds(spot) + ")</gray>",
                headlineEn + " <gray>(Ingredients: <white>" + formatIngredients(spot)
                        + "</white>, mode: <yellow>" + spot.mode + "</yellow>, bounds: " + formatBounds(spot) + ")</gray>");
        if (spot.getEffectiveIngredientIds().size() > 1 && spot.mode == PickupMode.DIRECT_GIVE) {
            player.sendMessage(AulaLang.mm(player,
                    "<yellow>Huom: Usean raaka-aineen piste avaa pelaajalle automaattisesti GUI-valikon.</yellow>",
                    "<yellow>Note: Multi-ingredient spots automatically open a GUI menu for players.</yellow>"));
        }
    }

    private void handleRemovePickupAtTarget(Player player) {
        Point target = player.getTargetBlockPosition(6);
        if (target == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katso poistettavaa raaka-ainepistettä (max 6 palikkaa) tai anna ID: <white>/kokkikerho removepickup <id></white>.</red>",
                    "<red>Look at the pickup spot to remove (max 6 blocks) or provide an ID: <white>/kokkikerho removepickup <id></white>.</red>");
            return;
        }
        PickupSpotData removed = manager.getLocationManager().removePickupSpotAt(target);
        if (removed == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katsomassasi kuutiossa ei ole raaka-ainepistettä.</red>",
                    "<red>There is no pickup spot at the targeted block.</red>");
            return;
        }
        KokkikerhoSpeech.send(player,
                "<green>Raaka-ainepiste <white>#" + removed.id + "</white> (<gray>" + formatIngredients(removed) + "</gray>) poistettu!</green>",
                "<green>Pickup spot <white>#" + removed.id + "</white> (<gray>" + formatIngredients(removed) + "</gray>) removed!</green>");
    }

    private void handleRemovePickupById(CommandSender sender, String spotId) {
        PickupSpotData removed = manager.getLocationManager().removePickupSpotById(spotId);
        if (removed == null) {
            KokkikerhoSpeech.send(sender,
                    "<red>Raaka-ainepistettä ID:llä <white>" + spotId + "</white> ei löytynyt.</red>",
                    "<red>Pickup spot with ID <white>" + spotId + "</white> not found.</red>");
            return;
        }
        KokkikerhoSpeech.send(sender,
                "<green>Raaka-ainepiste <white>#" + removed.id + "</white> (<gray>" + formatIngredients(removed) + "</gray>) poistettu!</green>",
                "<green>Pickup spot <white>#" + removed.id + "</white> (<gray>" + formatIngredients(removed) + "</gray>) removed!</green>");
    }

    private void handleAddStation(Player player, String stationTypeRaw) {
        KokkikerhoLoc stationType = KokkikerhoLoc.fromInput(stationTypeRaw);
        if (stationType == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Tuntematon asematyyppi! Sallitut: NUOTIO, LEIKKUULAUTA, KATTILA, UUNI, KOKOONPANO.</red>",
                    "<red>Unknown station type! Allowed: NUOTIO, LEIKKUULAUTA, KATTILA, UUNI, KOKOONPANO.</red>");
            return;
        }
        Point target = player.getTargetBlockPosition(6);
        if (target == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katso kuutiota (enintään 6 kuution päässä), jonka haluat sitoa asemaksi!</red>",
                    "<red>Look at a block (within 6 blocks) to bind as a station!</red>");
            return;
        }
        boolean replaced = manager.getLocationManager().addStation(stationType, target);
        String coords = target.blockX() + ", " + target.blockY() + ", " + target.blockZ();
        if (replaced) {
            KokkikerhoSpeech.send(player,
                    "<green>Sijainnin asema päivitettiin tyyppiin <white>" + stationType.getDisplayName(Language.FI)
                            + "</white> (<gray>" + coords + "</gray>)!</green>",
                    "<green>Station updated to <white>" + stationType.getDisplayName(Language.EN)
                            + "</white> (<gray>" + coords + "</gray>)!</green>");
        } else {
            KokkikerhoSpeech.send(player,
                    "<green>Asema <white>" + stationType.getDisplayName(Language.FI)
                            + "</white> lisättiin sijaintiin <gray>" + coords + "</gray>!</green>",
                    "<green>Station <white>" + stationType.getDisplayName(Language.EN)
                            + "</white> added at <gray>" + coords + "</gray>!</green>");
        }
    }

    private void handleRemoveStation(Player player) {
        Point target = player.getTargetBlockPosition(6);
        if (target == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katso poistettavan aseman kuutiota (enintään 6 kuution päässä).</red>",
                    "<red>Look at the station block to remove (within 6 blocks).</red>");
            return;
        }
        StationData removed = manager.getLocationManager().removeStationAt(target);
        if (removed == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katsomassasi kuutiossa ei ole rekisteröityä asemaa.</red>",
                    "<red>There is no registered station at the targeted block.</red>");
            return;
        }
        String coords = target.blockX() + ", " + target.blockY() + ", " + target.blockZ();
        KokkikerhoSpeech.send(player,
                "<green>Asema <white>" + removed.type.getDisplayName(Language.FI)
                        + "</white> poistettiin sijainnista <gray>" + coords + "</gray>!</green>",
                "<green>Station <white>" + removed.type.getDisplayName(Language.EN)
                        + "</white> removed from <gray>" + coords + "</gray>!</green>");
    }

    private void handleAddWorkbench(Player player) {
        Point[] sel = getSelection(player);
        if (sel == null) return;
        WorkbenchRegionData wb = manager.getLocationManager().addWorkbenchRegion(sel[0], sel[1]);
        String bounds = wb.minX + "," + wb.minY + "," + wb.minZ + " -> " + wb.maxX + "," + wb.maxY + "," + wb.maxZ;
        KokkikerhoSpeech.send(player,
                "<green>Kokoonpanoalue <white>#" + wb.id + "</white> tallennettu! (<gray>" + bounds + "</gray>)</green>",
                "<green>Workbench region <white>#" + wb.id + "</white> saved! (<gray>" + bounds + "</gray>)</green>");
    }

    private void handleRemoveWorkbenchAtTarget(Player player) {
        Point target = player.getTargetBlockPosition(6);
        if (target == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katso poistettavaa kokoonpanoaluetta tai anna ID: <white>/kokkikerho removeworkbench <id></white>.</red>",
                    "<red>Look at the workbench region to remove or provide an ID: <white>/kokkikerho removeworkbench <id></white>.</red>");
            return;
        }
        WorkbenchRegionData removed = manager.getLocationManager().removeWorkbenchRegionAt(target);
        if (removed == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katsomassasi kuutiossa ei ole kokoonpanoaluetta.</red>",
                    "<red>There is no workbench region at the targeted block.</red>");
            return;
        }
        KokkikerhoSpeech.send(player,
                "<green>Kokoonpanoalue <white>#" + removed.id + "</white> poistettiin!</green>",
                "<green>Workbench region <white>#" + removed.id + "</white> removed!</green>");
    }

    private void handleRemoveWorkbenchById(CommandSender sender, String id) {
        WorkbenchRegionData removed = manager.getLocationManager().removeWorkbenchRegionById(id);
        if (removed == null) {
            KokkikerhoSpeech.send(sender,
                    "<red>Kokoonpanoaluetta ID:llä <white>" + id + "</white> ei löytynyt.</red>",
                    "<red>Workbench region with ID <white>" + id + "</white> not found.</red>");
            return;
        }
        KokkikerhoSpeech.send(sender,
                "<green>Kokoonpanoalue <white>#" + removed.id + "</white> poistettiin!</green>",
                "<green>Workbench region <white>#" + removed.id + "</white> removed!</green>");
    }

    private void handleAddTable(Player player, String tableId) {
        Point target = player.getTargetBlockPosition(6);
        if (target == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Katso pöytäkuutiota (enintään 6 kuution päässä), johon annokset toimitetaan!</red>",
                    "<red>Look at the table block (within 6 blocks) where dishes are delivered!</red>");
            return;
        }
        boolean updated = manager.getLocationManager().addOrUpdateTableDropOff(tableId, target);
        String coords = target.blockX() + ", " + target.blockY() + ", " + target.blockZ();
        KokkikerhoSpeech.send(player,
                "<green>Pöydän <yellow>#" + tableId + "</yellow> toimituspiste "
                        + (updated ? "päivitettiin" : "asetettiin") + " sijaintiin <gray>" + coords + "</gray>."
                        + (updated ? "" : " Aseta vielä asiakas komennolla <white>/kokkikerho setcustomer " + tableId + " VILLAGER</white>.")
                        + "</green>",
                "<green>Table <yellow>#" + tableId + "</yellow> drop-off "
                        + (updated ? "updated" : "set") + " at <gray>" + coords + "</gray>."
                        + (updated ? "" : " Now set the customer with <white>/kokkikerho setcustomer " + tableId + " VILLAGER</white>.")
                        + "</green>");
    }

    private void handleRemoveTable(CommandSender sender, String tableId) {
        if (manager.getLocationManager().removeTable(tableId)) {
            KokkikerhoSpeech.send(sender,
                    "<green>Pöytä <yellow>#" + tableId + "</yellow> poistettiin!</green>",
                    "<green>Table <yellow>#" + tableId + "</yellow> removed!</green>");
        } else {
            KokkikerhoSpeech.send(sender,
                    "<red>Pöytää <yellow>#" + tableId + "</yellow> ei löytynyt.</red>",
                    "<red>Table <yellow>#" + tableId + "</yellow> not found.</red>");
        }
    }

    private void handleSetCustomer(Player player, String tableId, String entityRaw) {
        String key = entityRaw.trim().toLowerCase(Locale.ROOT);
        if (!key.contains(":")) {
            key = "minecraft:" + key;
        }
        EntityType entityType = EntityType.fromKey(key);
        if (entityType == null || entityType == EntityType.PLAYER) {
            KokkikerhoSpeech.send(player,
                    "<red>Tuntematon olentotyyppi: <white>" + entityRaw + "</white></red>",
                    "<red>Unknown entity type: <white>" + entityRaw + "</white></red>");
            return;
        }
        String normalizedName = entityType.key().value().toUpperCase(Locale.ROOT);
        boolean updated = manager.getLocationManager().setTableCustomer(tableId, player.getPosition(), normalizedName);
        if (!updated) {
            KokkikerhoSpeech.send(player,
                    "<red>Pöytää <yellow>#" + tableId + "</yellow> ei löytynyt! Luo se ensin komennolla <white>/kokkikerho addtable " + tableId + "</white>.</red>",
                    "<red>Table <yellow>#" + tableId + "</yellow> not found! Create it first with <white>/kokkikerho addtable " + tableId + "</white>.</red>");
            return;
        }
        KokkikerhoSpeech.send(player,
                "<green>Pöydän <yellow>#" + tableId + "</yellow> asiakassijainti ja olento (<white>" + normalizedName + "</white>) tallennettu!</green>",
                "<green>Table <yellow>#" + tableId + "</yellow> customer position and entity (<white>" + normalizedName + "</white>) saved!</green>");
    }

    private void handleList(CommandSender sender) {
        Language lang = AulaLang.lang(sender);
        KokkikerhoLocationManager locs = manager.getLocationManager();
        sender.sendMessage(AulaLang.mm(lang,
                "<gold><b>=== Kokkikerho-sijainnit ===</b></gold>",
                "<gold><b>=== Kokkikerho Locations ===</b></gold>"));

        BlockPos printerBlock = locs.getOrderPrinterBlockPos();
        if (locs.getOrderPrinterPos() != null) {
            String blockTextFi = printerBlock != null
                    ? " <gray>(kuutio " + printerBlock.x + "," + printerBlock.y + "," + printerBlock.z + ")</gray>"
                    : "";
            String blockTextEn = printerBlock != null
                    ? " <gray>(block " + printerBlock.x + "," + printerBlock.y + "," + printerBlock.z + ")</gray>"
                    : "";
            sender.sendMessage(AulaLang.mm(lang,
                    "<yellow>Tilaustulostin:</yellow> <green>Asetettu</green>" + blockTextFi,
                    "<yellow>Order printer:</yellow> <green>Set</green>" + blockTextEn));
        } else {
            sender.sendMessage(AulaLang.mm(lang,
                    "<yellow>Tilaustulostin:</yellow> <red>Ei asetettu</red>",
                    "<yellow>Order printer:</yellow> <red>Not set</red>"));
        }

        List<PickupSpotData> spots = locs.getAllPickupSpots();
        sender.sendMessage(AulaLang.mm(lang,
                "<yellow>Raaka-ainepisteet (" + spots.size() + "):</yellow>",
                "<yellow>Pickup spots (" + spots.size() + "):</yellow>"));
        for (PickupSpotData spot : spots) {
            sender.sendMessage(toMM("  <gray>- <white>#" + spot.id + "</white>: [<aqua>" + formatIngredients(spot)
                    + "</aqua>] (<yellow>" + spot.mode + "</yellow>) " + formatBounds(spot) + "</gray>"));
        }

        Collection<StationData> stations = locs.getAllStations();
        sender.sendMessage(AulaLang.mm(lang,
                "<yellow>Asemat (" + stations.size() + "):</yellow>",
                "<yellow>Stations (" + stations.size() + "):</yellow>"));
        for (StationData st : stations) {
            String locText = st.location != null
                    ? st.location.world + " " + st.location.x + "," + st.location.y + "," + st.location.z
                    : AulaLang.pick(lang, "ei sijaintia", "no location");
            sender.sendMessage(toMM("  <gray>- <white>" + st.type.getDisplayName(lang) + "</white>: " + locText + "</gray>"));
        }

        List<WorkbenchRegionData> wbRegions = locs.getAllWorkbenchRegions();
        sender.sendMessage(AulaLang.mm(lang,
                "<yellow>Kokoonpanoalueet (" + wbRegions.size() + "):</yellow>",
                "<yellow>Workbench regions (" + wbRegions.size() + "):</yellow>"));
        for (WorkbenchRegionData wb : wbRegions) {
            sender.sendMessage(toMM("  <gray>- <white>#" + wb.id + "</white>: "
                    + wb.minX + "," + wb.minY + "," + wb.minZ + " -> " + wb.maxX + "," + wb.maxY + "," + wb.maxZ + "</gray>"));
        }

        List<TableData> tables = locs.getAllTables();
        sender.sendMessage(AulaLang.mm(lang,
                "<yellow>Pöydät (" + tables.size() + "):</yellow>",
                "<yellow>Tables (" + tables.size() + "):</yellow>"));
        for (TableData table : tables) {
            String cust = table.customerSlotLocation != null
                    ? "<green>" + (table.customerEntityType != null ? table.customerEntityType : "VILLAGER") + "</green>"
                    : AulaLang.pick(lang, "<red>Ei asiakasta</red>", "<red>No customer</red>");
            String drop = table.dropOffLocation != null
                    ? table.dropOffLocation.x + "," + table.dropOffLocation.y + "," + table.dropOffLocation.z
                    : AulaLang.pick(lang, "ei kuutiota", "no block");
            sender.sendMessage(AulaLang.mm(lang,
                    "  <gray>- <yellow>#" + table.tableId + "</yellow>: toimitus " + drop + ", asiakas: " + cust + "</gray>",
                    "  <gray>- <yellow>#" + table.tableId + "</yellow>: drop-off " + drop + ", customer: " + cust + "</gray>"));
        }
        if (sender instanceof Player player) {
            KokkikerhoSpeech.speakOnly(List.of(player),
                    "Kokkikerho-sijainnit: " + spots.size() + " raaka-ainepistettä, "
                            + stations.size() + " asemaa ja " + tables.size() + " pöytää.",
                    "Kokkikerho locations: " + spots.size() + " pickup spots, "
                            + stations.size() + " stations, and " + tables.size() + " tables.");
        }
    }

    private void sendTopLeaderboard(CommandSender sender, KokkikerhoAchievementManager.LeaderboardCategory category) {
        Language lang = AulaLang.lang(sender);
        String title = switch (category) {
            case MEALS -> AulaLang.pick(lang, "Eniten toimitettuja annoksia", "Most Meals Delivered");
            case FASTEST -> AulaLang.pick(lang, "Nopeimmat toimitukset", "Fastest Deliveries");
            case FASTEST_COOP -> AulaLang.pick(lang, "Nopeimmat yhteistyötoimitukset (Co-op)", "Fastest Co-op Deliveries");
            case WORST -> AulaLang.pick(lang, "Huonoimmat kokit (epäonnistuneet tilaukset)", "Worst Chefs (Failed Orders)");
        };
        boolean isTime = category == KokkikerhoAchievementManager.LeaderboardCategory.FASTEST
                || category == KokkikerhoAchievementManager.LeaderboardCategory.FASTEST_COOP;
        List<KokkikerhoAchievementManager.LeaderboardEntry> top =
                manager.getAchievementManager().getTopEntries(category, 10);

        sender.sendMessage(toMM("<gold><b>Kokkikerho — " + title + "</b></gold>"));
        if (top.isEmpty()) {
            sender.sendMessage(AulaLang.mm(lang,
                    "<gray>Ei vielä tuloksia tässä kategoriassa.</gray>",
                    "<gray>No results in this category yet.</gray>"));
        } else {
            for (int i = 0; i < top.size(); i++) {
                KokkikerhoAchievementManager.LeaderboardEntry entry = top.get(i);
                String valStr = isTime
                        ? KokkikerhoAchievementManager.formatDurationTicks(entry.value())
                        : String.valueOf(entry.value());
                sender.sendMessage(toMM("<yellow>#" + (i + 1) + "</yellow> <white>" + entry.name()
                        + "</white> <gray>-</gray> <#7AD192>" + valStr + "</#7AD192>"));
            }
        }
        if (sender instanceof Player player) {
            int stat = manager.getAchievementManager().getStat(category, player.getUuid());
            int rank = manager.getAchievementManager().getRank(category, player.getUuid());
            String rankStr = rank > 0 ? "#" + rank : "-";
            String valStr = isTime
                    ? KokkikerhoAchievementManager.formatDurationTicks(stat)
                    : String.valueOf(stat);
            sender.sendMessage(AulaLang.mm(lang,
                    "<gray>Sinun sijoituksesi:</gray> <yellow>" + rankStr
                            + "</yellow> <gray>(</gray><#7AD192>" + valStr + "</#7AD192><gray>)</gray>",
                    "<gray>Your rank:</gray> <yellow>" + rankStr
                            + "</yellow> <gray>(</gray><#7AD192>" + valStr + "</#7AD192><gray>)</gray>"));
        }
    }

    // --- Argument helpers ---

    private ArgumentWord playerNameArg(String name, boolean onlyParticipating) {
        var arg = ArgumentType.Word(name);
        arg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (Player p : MinecraftServer.getConnectionManager().getOnlinePlayers()) {
                if (!onlyParticipating || manager.isParticipating(p)) {
                    suggestion.addEntry(new SuggestionEntry(p.getUsername()));
                }
            }
        });
        return arg;
    }

    private ArgumentWord ingredientsWordArg() {
        var arg = ArgumentType.Word("ingredients");
        arg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (String id : manager.getRegistry().getIngredientIds()) {
                suggestion.addEntry(new SuggestionEntry(id));
            }
        });
        return arg;
    }

    private ArgumentWord pickupModeArg() {
        var arg = ArgumentType.Word("mode");
        arg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (PickupMode mode : PickupMode.values()) {
                suggestion.addEntry(new SuggestionEntry(mode.name()));
            }
        });
        return arg;
    }

    private ArgumentWord spotIdWordArg() {
        var arg = ArgumentType.Word("spotId");
        arg.setSuggestionCallback((sender, ctx, suggestion) -> {
            if (!isAdmin(sender, null)) return;
            for (String id : manager.getLocationManager().getPickupSpotIds()) {
                suggestion.addEntry(new SuggestionEntry(id));
            }
        });
        return arg;
    }

    private @Nullable List<String> parseIngredientList(Player player, String rawIngredients) {
        List<String> result = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String part : rawIngredients.split(",")) {
            String id = part.trim();
            if (id.isEmpty()) continue;
            if (manager.getRegistry().getIngredient(id) == null) {
                KokkikerhoSpeech.send(player,
                        "<red>Tuntematon raaka-aine '<white>" + id + "</white>'!</red>",
                        "<red>Unknown ingredient '<white>" + id + "</white>'!</red>");
                return null;
            }
            if (seen.add(id)) {
                result.add(id);
            }
        }
        if (result.isEmpty()) {
            KokkikerhoSpeech.send(player,
                    "<red>Anna vähintään yksi kelvollinen raaka-aine (esim. <white>lohi,liha,poro</white>).</red>",
                    "<red>Provide at least one valid ingredient (e.g. <white>lohi,liha,poro</white>).</red>");
            return null;
        }
        return result;
    }

    private @Nullable PickupMode parsePickupMode(Player player, String modeRaw) {
        PickupMode mode = PickupMode.fromInput(modeRaw);
        if (mode == null) {
            KokkikerhoSpeech.send(player,
                    "<red>Tuntematon noutotapa! Käytä: <white>DIRECT_GIVE</white> tai <white>INVENTORY_GUI</white>.</red>",
                    "<red>Unknown pickup mode! Use: <white>DIRECT_GIVE</white> or <white>INVENTORY_GUI</white>.</red>");
        }
        return mode;
    }

    private static @Nullable Player findOnlinePlayer(String name) {
        for (Player p : MinecraftServer.getConnectionManager().getOnlinePlayers()) {
            if (p.getUsername().equalsIgnoreCase(name)) {
                return p;
            }
        }
        return null;
    }

    private static String formatIngredients(PickupSpotData spot) {
        return String.join(", ", spot.getEffectiveIngredientIds());
    }

    private static String formatBounds(PickupSpotData spot) {
        return spot.minX + "," + spot.minY + "," + spot.minZ
                + " -> " + spot.maxX + "," + spot.maxY + "," + spot.maxZ;
    }

    private boolean isAdmin(CommandSender sender, @Nullable String commandString) {
        return permissions.isAdmin(sender)
                || permissions.hasPermission(sender, AulaPermissions.PERM_KOKKIKERHO_ADMIN);
    }
}
