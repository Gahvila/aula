package net.gahvila.aula.general.commands;

import net.gahvila.aula.boards.BoardManager;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.core.AulaPermissions;
import net.gahvila.gahvilacore.i18n.Language;
import net.gahvila.aula.general.effects.LobbyAtmosphereManager;
import net.gahvila.aula.general.effects.LobbyAtmosphereManager.AuroraMode;
import net.gahvila.aula.general.effects.SeasonalMapManager;
import net.gahvila.aula.general.effects.SeasonalMapManager.Season;
import net.gahvila.aula.hotbar.HotbarManager;
import net.gahvila.aula.rem.RemConfig;
import net.gahvila.aula.rem.RemLobbyManager;
import net.gahvila.gahvilacore.minestom.pets.MinestomPetHummingManager;
import net.gahvila.gahvilacore.pets.impostor.ImpostorDisplayRig;
import net.gahvila.gahvilacore.pets.impostor.ImpostorModelData;
import net.gahvila.aula.world.LobbyRegionManager;
import net.minestom.server.command.CommandSender;
import net.minestom.server.command.builder.Command;
import net.minestom.server.command.builder.arguments.ArgumentType;
import net.minestom.server.command.builder.suggestion.SuggestionEntry;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Minestom port of /adminaula (togglehotbar, aurora, time, season, regions, boards).
 */
public class AulaAdminCommand extends Command {

    private final HotbarManager hotbarManager;
    private final LobbyAtmosphereManager atmosphereManager;
    private final SeasonalMapManager seasonalMapManager;
    private final LobbyRegionManager regionManager;
    private final BoardManager boardManager;
    private final RemLobbyManager remLobbyManager;

    public AulaAdminCommand(
            AulaPermissions permissions,
            HotbarManager hotbarManager,
            LobbyAtmosphereManager atmosphereManager,
            SeasonalMapManager seasonalMapManager,
            LobbyRegionManager regionManager,
            BoardManager boardManager,
            RemLobbyManager remLobbyManager
    ) {
        super("adminaula");
        this.hotbarManager = hotbarManager;
        this.atmosphereManager = atmosphereManager;
        this.seasonalMapManager = seasonalMapManager;
        this.regionManager = regionManager;
        this.boardManager = boardManager;
        this.remLobbyManager = remLobbyManager;

        setCondition((sender, commandString) -> permissions.isAdmin(sender));
        setDefaultExecutor((sender, ctx) -> sendUsage(sender));

        // /adminaula togglehotbar
        addSyntax((sender, ctx) -> {
            if (sender instanceof Player player) {
                hotbarManager.toggleHotbarEnabled(player);
                player.sendMessage("Hotbar: " + hotbarManager.getHotbarEnabled(player));
            }
        }, ArgumentType.Literal("togglehotbar"));

        registerAuroraSubcommands();
        registerTimeSubcommands();
        registerSeasonSubcommands();
        registerRegionSubcommands();
        registerBoardSubcommands();
        registerRemSubcommands();
    }

    private void registerBoardSubcommands() {
        var boardsLit = ArgumentType.Literal("boards");

        addSyntax((sender, ctx) -> {
            boardManager.reload();
            sender.sendMessage(AulaLang.mm(sender,
                    "<green>Taulut ladattiin uudelleen (<white>" + boardManager.getBoards().size() + "</white> taulua).</green>",
                    "<green>Boards reloaded (<white>" + boardManager.getBoards().size() + "</white> boards).</green>"));
        }, boardsLit, ArgumentType.Literal("reload"));

        addSyntax((sender, ctx) -> {
            Language lang = AulaLang.lang(sender);
            sender.sendMessage(AulaLang.mm(lang,
                    "<aqua>Aulan taulut (<white>" + boardManager.getBoards().size() + "</white>):</aqua>",
                    "<aqua>Aula boards (<white>" + boardManager.getBoards().size() + "</white>):</aqua>"));
            for (BoardManager.ActiveBoard b : boardManager.getBoards()) {
                String seasonsStr = (b.def.seasons == null || b.def.seasons.isEmpty())
                        ? AulaLang.pick(lang, "kaikki", "all")
                        : String.join(",", b.def.seasons);
                String extra = "";
                var vp = b.getVideoPlayer();
                if (vp != null) {
                    extra = " <gray>[video=" + vp.getSourceSpec()
                            + ", running=" + vp.isRunning()
                            + (vp.isPaused() ? ", paused" : "") + "]</gray>";
                }
                sender.sendMessage(AulaLang.mm(lang,
                        "  <gray>- <white>" + b.def.id + "</white> (<yellow>" + b.type + "</yellow>, "
                                + b.def.width + "x" + b.def.height + " " + b.geometry.facing()
                                + ", katsojia=" + b.mainDisplay.viewerCount()
                                + ", kaudet=" + seasonsStr + ")</gray>" + extra,
                        "  <gray>- <white>" + b.def.id + "</white> (<yellow>" + b.type + "</yellow>, "
                                + b.def.width + "x" + b.def.height + " " + b.geometry.facing()
                                + ", viewers=" + b.mainDisplay.viewerCount()
                                + ", seasons=" + seasonsStr + ")</gray>" + extra));
            }
        }, boardsLit, ArgumentType.Literal("list"));

        var videoLit = ArgumentType.Literal("video");
        var boardIdArg = ArgumentType.String("boardId");
        var fileArg = ArgumentType.String("file");
        var fpsArg = ArgumentType.Integer("fps").between(1, 30);
        var loopArg = ArgumentType.Boolean("loop");

        addSyntax((sender, ctx) -> sender.sendMessage(toMM(
                boardManager.playVideo(ctx.get(boardIdArg), ctx.get(fileArg), null, null, AulaLang.lang(sender)))),
                boardsLit, videoLit, boardIdArg, ArgumentType.Literal("play"), fileArg);
        addSyntax((sender, ctx) -> sender.sendMessage(toMM(
                boardManager.playVideo(ctx.get(boardIdArg), ctx.get(fileArg), ctx.get(fpsArg), null, AulaLang.lang(sender)))),
                boardsLit, videoLit, boardIdArg, ArgumentType.Literal("play"), fileArg, fpsArg);
        addSyntax((sender, ctx) -> sender.sendMessage(toMM(
                boardManager.playVideo(ctx.get(boardIdArg), ctx.get(fileArg), ctx.get(fpsArg), ctx.get(loopArg), AulaLang.lang(sender)))),
                boardsLit, videoLit, boardIdArg, ArgumentType.Literal("play"), fileArg, fpsArg, loopArg);

        addSyntax((sender, ctx) -> sender.sendMessage(toMM(boardManager.pauseVideo(ctx.get(boardIdArg), AulaLang.lang(sender)))),
                boardsLit, videoLit, boardIdArg, ArgumentType.Literal("pause"));
        addSyntax((sender, ctx) -> sender.sendMessage(toMM(boardManager.resumeVideo(ctx.get(boardIdArg), AulaLang.lang(sender)))),
                boardsLit, videoLit, boardIdArg, ArgumentType.Literal("resume"));
        addSyntax((sender, ctx) -> sender.sendMessage(toMM(boardManager.stopVideo(ctx.get(boardIdArg), AulaLang.lang(sender)))),
                boardsLit, videoLit, boardIdArg, ArgumentType.Literal("stop"));
    }

    private void registerRegionSubcommands() {
        var regions = ArgumentType.Literal("regions");
        addSyntax((sender, ctx) -> {
            regionManager.load();
            sender.sendMessage(AulaLang.mm(sender,
                    "<green>Alueet ladattiin uudelleen (<white>" + regionManager.getRegions().size() + "</white> aluetta).</green>",
                    "<green>Regions reloaded (<white>" + regionManager.getRegions().size() + "</white> regions).</green>"));
        }, regions, ArgumentType.Literal("reload"));

        addSyntax((sender, ctx) -> {
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan alueet (<white>" + regionManager.getRegions().size() + "</white>):</aqua>",
                    "<aqua>Aula regions (<white>" + regionManager.getRegions().size() + "</white>):</aqua>"));
            for (LobbyRegionManager.Region r : regionManager.getRegions()) {
                sender.sendMessage(toMM("  <gray>- <white>" + r.id + "</white> (p=" + r.priority + ") ["
                        + r.min.x + "," + r.min.y + "," + r.min.z + " .. "
                        + r.max.x + "," + r.max.y + "," + r.max.z + "]</gray>"));
            }
        }, regions, ArgumentType.Literal("list"));
    }

    private void registerAuroraSubcommands() {
        var aurora = ArgumentType.Literal("aurora");
        var secondsArg = ArgumentType.Double("seconds").between(0.0, 120.0);

        registerAuroraMode(aurora, "auto", AuroraMode.AUTO, "<green>AUTO</green>");
        registerAuroraMode(aurora, "off", AuroraMode.OFF, "<red>OFF (0)</red>");
        registerAuroraMode(aurora, "soft", AuroraMode.SOFT, "<green>SOFT (300)</green>");
        registerAuroraMode(aurora, "normal", AuroraMode.NORMAL, "<aqua>NORMAL (600)</aqua>");
        registerAuroraMode(aurora, "storm", AuroraMode.STORM, "<light_purple>STORM (850)</light_purple>");

        var setLit = ArgumentType.Literal("set");
        var tickArg = ArgumentType.Integer("tick").between(0, LobbyAtmosphereManager.TICK_STORM);
        addSyntax((sender, ctx) -> {
            int tick = ctx.get(tickArg);
            atmosphereManager.setCustomTick(tick, 0.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Revontulikello asetettu:</aqua> <yellow>" + tick + "/850</yellow>",
                    "<aqua>Aurora clock set:</aqua> <yellow>" + tick + "/850</yellow>"));
        }, aurora, setLit, tickArg);
        addSyntax((sender, ctx) -> {
            int tick = ctx.get(tickArg);
            double sec = ctx.get(secondsArg);
            atmosphereManager.setCustomTick(tick, sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Revontulikello liukuu:</aqua> <yellow>" + tick + "/850</yellow> <gray>(" + formatSec(sec) + ")</gray>",
                    "<aqua>Aurora clock transitioning:</aqua> <yellow>" + tick + "/850</yellow> <gray>(" + formatSec(sec) + ")</gray>"));
        }, aurora, setLit, tickArg, secondsArg);

        var cycleLit = ArgumentType.Literal("cycle");
        var cycleSecArg = ArgumentType.Double("seconds").between(4.0, 600.0);
        addSyntax((sender, ctx) -> {
            atmosphereManager.startAuroraCycle(20.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Revontulisykli käynnistetty</aqua> <gray>(20s / kierros)</gray>",
                    "<aqua>Aurora cycle started</aqua> <gray>(20s / cycle)</gray>"));
        }, aurora, cycleLit);
        addSyntax((sender, ctx) -> {
            double sec = ctx.get(cycleSecArg);
            atmosphereManager.startAuroraCycle(sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Revontulisykli käynnistetty</aqua> <gray>(" + formatSec(sec) + " / kierros)</gray>",
                    "<aqua>Aurora cycle started</aqua> <gray>(" + formatSec(sec) + " / cycle)</gray>"));
        }, aurora, cycleLit, cycleSecArg);

        addSyntax((sender, ctx) -> sendStatus(sender), aurora, ArgumentType.Literal("status"));
    }

    private void registerAuroraMode(
            net.minestom.server.command.builder.arguments.ArgumentLiteral aurora,
            String literal,
            AuroraMode mode,
            String labelMm
    ) {
        var modeLit = ArgumentType.Literal(literal);
        var secArg = ArgumentType.Double("seconds").between(0.0, 120.0);
        addSyntax((sender, ctx) -> {
            atmosphereManager.setMode(mode, 0.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Revontulet:</aqua> " + labelMm,
                    "<aqua>Aurora:</aqua> " + labelMm));
        }, aurora, modeLit);
        addSyntax((sender, ctx) -> {
            double sec = ctx.get(secArg);
            atmosphereManager.setMode(mode, sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Revontulet:</aqua> " + labelMm + " <gray>(siirtymä " + formatSec(sec) + ")</gray>",
                    "<aqua>Aurora:</aqua> " + labelMm + " <gray>(transition " + formatSec(sec) + ")</gray>"));
        }, aurora, modeLit, secArg);
    }

    private void registerTimeSubcommands() {
        var time = ArgumentType.Literal("time");
        var secArg = ArgumentType.Double("seconds").between(0.0, 120.0);

        registerRealtime(time, "realtime");
        registerRealtime(time, "auto");
        registerTimePreset(time, "dawn", 23_000L, "Aamunkoitto (23000)", "Dawn (23000)");
        registerTimePreset(time, "morning", 1_000L, "Aamu (1000)", "Morning (1000)");
        registerTimePreset(time, "noon", 6_000L, "Keskipäivä (6000)", "Noon (6000)");
        registerTimePreset(time, "day", 6_000L, "Päivä (6000)", "Day (6000)");
        registerTimePreset(time, "sunset", 12_600L, "Auringonlasku (12600)", "Sunset (12600)");
        registerTimePreset(time, "dusk", 13_200L, "Hämärä (13200)", "Dusk (13200)");
        registerTimePreset(time, "night", 15_000L, "Yö (15000)", "Night (15000)");
        registerTimePreset(time, "midnight", 18_000L, "Keskiyö (18000)", "Midnight (18000)");

        var setLit = ArgumentType.Literal("set");
        var ticksArg = ArgumentType.Integer("ticks").between(0, 24_000);
        addSyntax((sender, ctx) -> {
            int ticks = ctx.get(ticksArg);
            atmosphereManager.setWorldTime(ticks, 0.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan aika asetettu:</aqua> <yellow>" + ticks + "</yellow>",
                    "<aqua>Lobby time set:</aqua> <yellow>" + ticks + "</yellow>"));
        }, time, setLit, ticksArg);
        addSyntax((sender, ctx) -> {
            int ticks = ctx.get(ticksArg);
            double sec = ctx.get(secArg);
            atmosphereManager.setWorldTime(ticks, sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan aika liukuu:</aqua> <yellow>" + ticks + "</yellow> <gray>(" + formatSec(sec) + ")</gray>",
                    "<aqua>Lobby time transitioning:</aqua> <yellow>" + ticks + "</yellow> <gray>(" + formatSec(sec) + ")</gray>"));
        }, time, setLit, ticksArg, secArg);

        var cycleLit = ArgumentType.Literal("cycle");
        var cycleSecArg = ArgumentType.Double("seconds").between(5.0, 600.0);
        addSyntax((sender, ctx) -> {
            atmosphereManager.startTimeCycle(30.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Vuorokausisykli käynnistetty</aqua> <gray>(30s / vuorokausi)</gray>",
                    "<aqua>Day/night cycle started</aqua> <gray>(30s / day)</gray>"));
        }, time, cycleLit);
        addSyntax((sender, ctx) -> {
            double sec = ctx.get(cycleSecArg);
            atmosphereManager.startTimeCycle(sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Vuorokausisykli käynnistetty</aqua> <gray>(" + formatSec(sec) + " / vuorokausi)</gray>",
                    "<aqua>Day/night cycle started</aqua> <gray>(" + formatSec(sec) + " / day)</gray>"));
        }, time, cycleLit, cycleSecArg);

        addSyntax((sender, ctx) -> sendStatus(sender), time, ArgumentType.Literal("status"));
    }

    private void registerRealtime(net.minestom.server.command.builder.arguments.ArgumentLiteral time, String literal) {
        var lit = ArgumentType.Literal(literal);
        var secArg = ArgumentType.Double("seconds").between(0.0, 120.0);
        addSyntax((sender, ctx) -> {
            atmosphereManager.setRealtime(0.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan aika palautettu:</aqua> <green>REALTIME (Europe/Helsinki)</green>",
                    "<aqua>Lobby time restored:</aqua> <green>REALTIME (Europe/Helsinki)</green>"));
        }, time, lit);
        addSyntax((sender, ctx) -> {
            double sec = ctx.get(secArg);
            atmosphereManager.setRealtime(sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan aika palaa reaaliaikaan</aqua> <gray>(" + formatSec(sec) + ")</gray>",
                    "<aqua>Lobby time returning to realtime</aqua> <gray>(" + formatSec(sec) + ")</gray>"));
        }, time, lit, secArg);
    }

    private void registerTimePreset(
            net.minestom.server.command.builder.arguments.ArgumentLiteral time,
            String literal,
            long ticks,
            String labelFi,
            String labelEn
    ) {
        var lit = ArgumentType.Literal(literal);
        var secArg = ArgumentType.Double("seconds").between(0.0, 120.0);
        addSyntax((sender, ctx) -> {
            atmosphereManager.setWorldTime(ticks, 0.0);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan aika:</aqua> <yellow>" + labelFi + "</yellow>",
                    "<aqua>Lobby time:</aqua> <yellow>" + labelEn + "</yellow>"));
        }, time, lit);
        addSyntax((sender, ctx) -> {
            double sec = ctx.get(secArg);
            atmosphereManager.setWorldTime(ticks, sec);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Aulan aika liukuu:</aqua> <yellow>" + labelFi + "</yellow> <gray>(" + formatSec(sec) + ")</gray>",
                    "<aqua>Lobby time transitioning:</aqua> <yellow>" + labelEn + "</yellow> <gray>(" + formatSec(sec) + ")</gray>"));
        }, time, lit, secArg);
    }

    private void registerSeasonSubcommands() {
        var season = ArgumentType.Literal("season");
        addSyntax((sender, ctx) -> seasonalMapManager.setAutoMode(sender), season, ArgumentType.Literal("auto"));
        addSyntax((sender, ctx) -> seasonalMapManager.setManualSeason(Season.REGULAR, sender), season, ArgumentType.Literal("regular"));
        addSyntax((sender, ctx) -> seasonalMapManager.setManualSeason(Season.MIDWAY, sender), season, ArgumentType.Literal("midway"));
        addSyntax((sender, ctx) -> seasonalMapManager.setManualSeason(Season.SNOWY, sender), season, ArgumentType.Literal("snowy"));
        addSyntax((sender, ctx) -> seasonalMapManager.resyncCurrent(sender), season, ArgumentType.Literal("resync"));
        addSyntax((sender, ctx) -> seasonalMapManager.reloadAndCheck(sender), season, ArgumentType.Literal("reload"));
        addSyntax((sender, ctx) -> sendSeasonStatus(sender), season, ArgumentType.Literal("status"));
        addSyntax((sender, ctx) -> sender.sendMessage(AulaLang.mm(sender,
                "<yellow>Karttojen muokkaus tapahtuu erillisellä rakennuspalvelimella. "
                        + "Kopioi päivitetty kausikarttakansio ja suorita <white>/adminaula season resync</white>.</yellow>",
                "<yellow>Maps are edited on a separate build server. "
                        + "Copy the updated seasonal world folder and run <white>/adminaula season resync</white>.</yellow>"
        )), season, ArgumentType.Literal("edit"));
    }

    private void sendSeasonStatus(CommandSender sender) {
        Language lang = AulaLang.lang(sender);
        Season applied = seasonalMapManager.getAppliedSeason();
        Season calendar = seasonalMapManager.getCalendarSeason();
        String modeStr = seasonalMapManager.isAutoMode() ? "<green>AUTO</green>" : "<yellow>MANUAL</yellow>";
        sender.sendMessage(AulaLang.mm(lang,
                "<aqua>Kausikartta:</aqua> <white>tila=</white>" + modeStr
                        + " <gray>|</gray> <white>käytössä=</white><yellow>" + (applied != null ? applied.getDisplayName(lang) : "tuntematon")
                        + "</yellow> <gray>|</gray> <white>kalenteri=</white><yellow>" + calendar.getDisplayName(lang)
                        + "</yellow>"
                        + (seasonalMapManager.isSwapping() ? " <gold>(vaihto käynnissä...)</gold>" : ""),
                "<aqua>Seasonal map:</aqua> <white>mode=</white>" + modeStr
                        + " <gray>|</gray> <white>active=</white><yellow>" + (applied != null ? applied.getDisplayName(lang) : "unknown")
                        + "</yellow> <gray>|</gray> <white>calendar=</white><yellow>" + calendar.getDisplayName(lang)
                        + "</yellow>"
                        + (seasonalMapManager.isSwapping() ? " <gold>(swapping...)</gold>" : "")));
        for (Season s : Season.values()) {
            String folder = seasonalMapManager.getTemplateFolderName(s);
            boolean ok = seasonalMapManager.templateExists(s);
            boolean hasPack = seasonalMapManager.hasCustomDatapack(s);
            String statusStr = ok
                    ? (hasPack ? "<green>OK + datapack</green>" : "<green>OK</green>")
                    : AulaLang.pick(lang, "<red>puuttuu</red>", "<red>missing</red>");
            sender.sendMessage(toMM("  <gray>- <white>" + s.name().toLowerCase(Locale.ROOT)
                    + "</white> (" + folder + "): " + statusStr + "</gray>"));
        }
    }

    private void registerRemSubcommands() {
        var remLit = ArgumentType.Literal("rem");

        addSyntax((sender, ctx) -> {
            sendRemStatus(sender);
            sender.sendMessage(AulaLang.mm(sender,
                    "<gray>Komennot: <white>/adminaula rem <status|here|toggle|anim|lod|scale|lighting|depth|shadow|sound|whistle|anticlip|reload></white></gray>",
                    "<gray>Commands: <white>/adminaula rem <status|here|toggle|anim|lod|scale|lighting|depth|shadow|sound|whistle|anticlip|reload></white></gray>"));
        }, remLit);

        addSyntax((sender, ctx) -> sendRemStatus(sender), remLit, ArgumentType.Literal("status"));

        addSyntax((sender, ctx) -> {
            if (!(sender instanceof Player player)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Vain pelaaja voi asettaa Remin sijainnin.</red>",
                        "<red>Only a player can set Rem's home position.</red>"));
                return;
            }
            Pos p = player.getPosition();
            remLobbyManager.teleportHomeHere(p);
            Pos actual = remLobbyManager.getCurrentPos();
            sender.sendMessage(AulaLang.mm(sender,
                    String.format(Locale.ROOT, "<green>Remin kotipaikka asetettu:</green> <white>%.2f, %.2f, %.2f</white>",
                            actual.x(), actual.y(), actual.z()),
                    String.format(Locale.ROOT, "<green>Rem's home position set:</green> <white>%.2f, %.2f, %.2f</white>",
                            actual.x(), actual.y(), actual.z())));
        }, remLit, ArgumentType.Literal("here"));

        addSyntax((sender, ctx) -> {
            boolean enabled = remLobbyManager.toggleEnabled();
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Rem:</aqua> " + (enabled ? "<green>PÄÄLLÄ</green>" : "<red>POIS PÄÄLTÄ</red>"),
                    "<aqua>Rem:</aqua> " + (enabled ? "<green>ON</green>" : "<red>OFF</red>")));
        }, remLit, ArgumentType.Literal("toggle"));

        var animArg = ArgumentType.Word("mode").from(
                "auto", "idle", "idle_long", "walk", "sleep", "nap", "emote", "heavy_melee", "slide", "jump", "boop"
        );
        addSyntax((sender, ctx) -> {
            String anim = ctx.get(animArg);
            if (remLobbyManager.setForcedAnimation(anim)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<aqua>Remin animaatio:</aqua> <yellow>" + anim + "</yellow>",
                        "<aqua>Rem animation:</aqua> <yellow>" + anim + "</yellow>"));
            } else {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Tuntematon animaatio. Sallitut: auto, idle, idle_long, walk, sleep, nap, emote, heavy_melee, slide, jump, boop</red>",
                        "<red>Unknown animation. Allowed: auto, idle, idle_long, walk, sleep, nap, emote, heavy_melee, slide, jump, boop</red>"));
            }
        }, remLit, ArgumentType.Literal("anim"), animArg);

        var lodArg = ArgumentType.Word("level").from("auto", "0", "1", "2");
        addSyntax((sender, ctx) -> {
            String lod = ctx.get(lodArg);
            if (remLobbyManager.setForcedLod(lod)) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<aqua>Remin LOD-taso:</aqua> <yellow>" + remLobbyManager.getConfig().forcedLod + "</yellow>",
                        "<aqua>Rem LOD level:</aqua> <yellow>" + remLobbyManager.getConfig().forcedLod + "</yellow>"));
            } else {
                sender.sendMessage(AulaLang.mm(sender,
                        "<red>Tuntematon LOD-taso. Sallitut: auto, 0, 1, 2</red>",
                        "<red>Unknown LOD level. Allowed: auto, 0, 1, 2</red>"));
            }
        }, remLit, ArgumentType.Literal("lod"), lodArg);

        var scaleArg = ArgumentType.Float("value").between(0.1f, 5.0f);
        addSyntax((sender, ctx) -> {
            float sc = ctx.get(scaleArg);
            remLobbyManager.setScale(sc);
            sender.sendMessage(AulaLang.mm(sender,
                    String.format(Locale.ROOT, "<aqua>Remin skaala:</aqua> <yellow>%.2f</yellow>", sc),
                    String.format(Locale.ROOT, "<aqua>Rem scale:</aqua> <yellow>%.2f</yellow>", sc)));
        }, remLit, ArgumentType.Literal("scale"), scaleArg);

        addSyntax((sender, ctx) -> {
            boolean dyn = remLobbyManager.toggleDynamicLighting();
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Remin yövalaistus (hohtavat silmät & lyhty):</aqua> "
                            + (dyn ? "<green>PÄÄLLÄ</green>" : "<yellow>TÄYSI KIRKKAUS</yellow>"),
                    "<aqua>Rem night lighting (glowing eyes & lantern):</aqua> "
                            + (dyn ? "<green>ON</green>" : "<yellow>FULLBRIGHT</yellow>")));
        }, remLit, ArgumentType.Literal("lighting"));

        var depthArg = ArgumentType.Float("relief").between(0.0f, 1.0f);
        addSyntax((sender, ctx) -> {
            float d = ctx.get(depthArg);
            remLobbyManager.setDepthRelief(d);
            sender.sendMessage(AulaLang.mm(sender,
                    String.format(Locale.ROOT, "<aqua>Remin 2.5D-syvyys:</aqua> <yellow>%.2f</yellow>", d),
                    String.format(Locale.ROOT, "<aqua>Rem 2.5D depth:</aqua> <yellow>%.2f</yellow>", d)));
        }, remLit, ArgumentType.Literal("depth"), depthArg);

        addSyntax((sender, ctx) -> {
            boolean sh = remLobbyManager.toggleGroundShadow();
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Remin maavarjo:</aqua> " + (sh ? "<green>PÄÄLLÄ</green>" : "<red>POIS</red>"),
                    "<aqua>Rem ground shadow:</aqua> " + (sh ? "<green>ON</green>" : "<red>OFF</red>")));
        }, remLit, ArgumentType.Literal("shadow"));

        addSyntax((sender, ctx) -> {
            boolean snd = remLobbyManager.toggleSounds();
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Remin äänet:</aqua> " + (snd ? "<green>PÄÄLLÄ</green>" : "<red>POIS</red>"),
                    "<aqua>Rem sounds:</aqua> " + (snd ? "<green>ON</green>" : "<red>OFF</red>")));
        }, remLit, ArgumentType.Literal("sound"));

        registerRemWhistleSubcommand(remLit, "whistle");
        registerRemWhistleSubcommand(remLit, "hum");

        var antiClipLit = ArgumentType.Literal("anticlip");
        var antiClipPartArg = ArgumentType.Word("part").from(
                "all", "walls", "tail", "floor", "feet", "ceiling", "balloon", "core", "body"
        );
        addSyntax((sender, ctx) -> {
            boolean on = remLobbyManager.toggleAntiClipPart("all");
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Remin seinä/lattia anti-clip:</aqua> " + (on ? "<green>PÄÄLLÄ</green>" : "<red>POIS</red>"),
                    "<aqua>Rem wall/floor anti-clip:</aqua> " + (on ? "<green>ON</green>" : "<red>OFF</red>")));
        }, remLit, antiClipLit);
        addSyntax((sender, ctx) -> {
            String part = ctx.get(antiClipPartArg);
            boolean on = remLobbyManager.toggleAntiClipPart(part);
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Remin anti-clip (" + part + "):</aqua> " + (on ? "<green>PÄÄLLÄ</green>" : "<red>POIS</red>"),
                    "<aqua>Rem anti-clip (" + part + "):</aqua> " + (on ? "<green>ON</green>" : "<red>OFF</red>")));
        }, remLit, antiClipLit, antiClipPartArg);

        addSyntax((sender, ctx) -> {
            remLobbyManager.reload();
            sender.sendMessage(AulaLang.mm(sender,
                    "<green>Remin asetukset (config/aula/rem.json) ja kappaleet (config/aula/rem_songs/) ladattiin uudelleen.</green>",
                    "<green>Rem config (config/aula/rem.json) and songs (config/aula/rem_songs/) reloaded.</green>"));
        }, remLit, ArgumentType.Literal("reload"));
    }

    private void registerRemWhistleSubcommand(
            net.minestom.server.command.builder.arguments.ArgumentLiteral remLit,
            String literal
    ) {
        var subLit = ArgumentType.Literal(literal);
        var songArg = ArgumentType.StringArray("song");
        songArg.setSuggestionCallback((sender, ctx, suggestion) -> {
            suggestion.addEntry(new SuggestionEntry("random"));
            suggestion.addEntry(new SuggestionEntry("list"));
            suggestion.addEntry(new SuggestionEntry("stop"));
            for (String name : remLobbyManager.getHumSongNames()) {
                suggestion.addEntry(new SuggestionEntry(name));
            }
        });

        addSyntax((sender, ctx) -> handleRemWhistle(sender, null), remLit, subLit);
        addSyntax((sender, ctx) -> {
            String[] parts = ctx.get(songArg);
            String query = parts != null ? String.join(" ", parts).trim() : null;
            handleRemWhistle(sender, query);
        }, remLit, subLit, songArg);
    }

    private void handleRemWhistle(CommandSender sender, @Nullable String query) {
        if (query != null && (query.equalsIgnoreCase("list") || query.equalsIgnoreCase("lista"))) {
            List<String> songs = remLobbyManager.getHumSongNames();
            if (songs.isEmpty()) {
                sender.sendMessage(AulaLang.mm(sender,
                        "<yellow>Remillä ei ole ladattuja kappaleita kansiossa config/aula/rem_songs/.</yellow>",
                        "<yellow>Rem has no loaded songs in config/aula/rem_songs/.</yellow>"));
            } else {
                sender.sendMessage(AulaLang.mm(sender,
                        "<aqua>Remin kappaleet (" + songs.size() + "):</aqua> <white>"
                                + String.join("<gray>, </gray>", songs) + "</white>",
                        "<aqua>Rem songs (" + songs.size() + "):</aqua> <white>"
                                + String.join("<gray>, </gray>", songs) + "</white>"));
            }
            return;
        }
        if (query != null && (query.equalsIgnoreCase("stop") || query.equalsIgnoreCase("seis"))) {
            boolean stopped = remLobbyManager.stopWhistle();
            sender.sendMessage(AulaLang.mm(sender,
                    stopped ? "<aqua>Rem lopetti viheltelyn.</aqua>" : "<gray>Rem ei viheltele juuri nyt.</gray>",
                    stopped ? "<aqua>Rem stopped humming.</aqua>" : "<gray>Rem is not humming right now.</gray>"));
            return;
        }
        if (!remLobbyManager.getConfig().enabled) {
            sender.sendMessage(AulaLang.mm(sender, "<red>Rem on pois päältä.</red>", "<red>Rem is disabled.</red>"));
            return;
        }
        if (!remLobbyManager.getConfig().soundsEnabled) {
            sender.sendMessage(AulaLang.mm(sender,
                    "<red>Remin äänet ovat pois päältä (/adminaula rem sound).</red>",
                    "<red>Rem sounds are disabled (/adminaula rem sound).</red>"));
            return;
        }
        if (remLobbyManager.getHumSongCount() == 0) {
            sender.sendMessage(AulaLang.mm(sender,
                    "<red>Kansiossa config/aula/rem_songs/ ei ole kappaleita.</red>",
                    "<red>No songs found in config/aula/rem_songs/.</red>"));
            return;
        }

        boolean isRandom = (query == null || query.isBlank()
                || query.equalsIgnoreCase("random") || query.equalsIgnoreCase("satunnainen"));
        if (!isRandom && remLobbyManager.findHumSong(query) == null) {
            sender.sendMessage(AulaLang.mm(sender,
                    "<red>Tuntematon kappale:</red> <white>" + query
                            + "</white> <gray>(saatavilla: " + String.join(", ", remLobbyManager.getHumSongNames()) + ")</gray>",
                    "<red>Unknown song:</red> <white>" + query
                            + "</white> <gray>(available: " + String.join(", ", remLobbyManager.getHumSongNames()) + ")</gray>"));
            return;
        }

        MinestomPetHummingManager.HumSong played = remLobbyManager.triggerWhistle(query);
        if (played != null) {
            sender.sendMessage(AulaLang.mm(sender,
                    "<aqua>Rem alkoi vihellellä:</aqua> <yellow>" + played.displayName()
                            + "</yellow> <gray>(" + played.key() + ")</gray>",
                    "<aqua>Rem started humming:</aqua> <yellow>" + played.displayName()
                            + "</yellow> <gray>(" + played.key() + ")</gray>"));
        } else {
            sender.sendMessage(AulaLang.mm(sender,
                    "<yellow>Rem ei voi soittaa GMUS-kappaletta ilman GahvilaCore-soitinta tai aktiivista maailmaa.</yellow>",
                    "<yellow>Rem cannot play a GMUS song without GahvilaCore's player or an active world.</yellow>"));
        }
    }

    private void sendRemStatus(CommandSender sender) {
        Language lang = AulaLang.lang(sender);
        RemConfig cfg = remLobbyManager.getConfig();
        ImpostorModelData model = remLobbyManager.getModel();
        Pos pos = remLobbyManager.getCurrentPos();
        ImpostorDisplayRig.Telemetry tel = remLobbyManager.getTelemetry();

        String modelDesc = model != null ? model.describeSummary() : "none";
        String viewerByLod = "-";
        int pktPerViewer = 0;
        int pktTotal = 0;
        if (tel != null) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < tel.viewersByLod().length; i++) {
                if (i > 0) sb.append('/');
                sb.append("L").append(i).append('=').append(tel.viewersByLod()[i]);
            }
            viewerByLod = sb.toString();
            pktPerViewer = tel.packetsPerSecPerViewer();
            pktTotal = tel.packetsPerSecTotal();
        }

        sender.sendMessage(AulaLang.mm(lang,
                String.format(Locale.ROOT,
                        "<aqua>Rem-tila:</aqua> %s <gray>|</gray> <white>tila=</white><yellow>%s</yellow> <gray>(anim=%s, lod=%s)</gray>"
                                + " <gray>|</gray> <white>pos=</white><yellow>%.2f, %.2f, %.2f</yellow>",
                        cfg.enabled ? "<green>PÄÄLLÄ</green>" : "<red>POIS</red>",
                        remLobbyManager.getState().name(),
                        cfg.forcedAnimation,
                        cfg.forcedLod,
                        pos.x(), pos.y(), pos.z()),
                String.format(Locale.ROOT,
                        "<aqua>Rem status:</aqua> %s <gray>|</gray> <white>state=</white><yellow>%s</yellow> <gray>(anim=%s, lod=%s)</gray>"
                                + " <gray>|</gray> <white>pos=</white><yellow>%.2f, %.2f, %.2f</yellow>",
                        cfg.enabled ? "<green>ON</green>" : "<red>OFF</red>",
                        remLobbyManager.getState().name(),
                        cfg.forcedAnimation,
                        cfg.forcedLod,
                        pos.x(), pos.y(), pos.z())));
        sender.sendMessage(AulaLang.mm(lang,
                String.format(Locale.ROOT,
                        "  <gray>katsojat=</gray><yellow>%d</yellow> <gray>(%s, rajat %.0f/%.0f/%.0fm)</gray>"
                                + " <gray>|</gray> <gray>2.5D LODs=</gray><white>%s</white>"
                                + " <gray>|</gray> <gray>paketit=</gray><green>%d/s</green> <gray>(yht %d/s)</gray>",
                        remLobbyManager.getViewerCount(),
                        viewerByLod,
                        cfg.lod1Distance,
                        cfg.lod2Distance,
                        cfg.viewDistance,
                        modelDesc,
                        pktPerViewer,
                        pktTotal),
                String.format(Locale.ROOT,
                        "  <gray>viewers=</gray><yellow>%d</yellow> <gray>(%s, ranges %.0f/%.0f/%.0fm)</gray>"
                                + " <gray>|</gray> <gray>2.5D LODs=</gray><white>%s</white>"
                                + " <gray>|</gray> <gray>packets=</gray><green>%d/s</green> <gray>(total %d/s)</gray>",
                        remLobbyManager.getViewerCount(),
                        viewerByLod,
                        cfg.lod1Distance,
                        cfg.lod2Distance,
                        cfg.viewDistance,
                        modelDesc,
                        pktPerViewer,
                        pktTotal)));
        ImpostorDisplayRig.WorldLight wl = remLobbyManager.getLastSampledLight();
        String bestFriend = remLobbyManager.getBestFriendName();
        String friendPartFi = bestFriend != null
                ? " <gray>|</gray> <gray>kaveri=</gray><light_purple>" + bestFriend + "</light_purple>"
                : "";
        String friendPartEn = bestFriend != null
                ? " <gray>|</gray> <gray>friend=</gray><light_purple>" + bestFriend + "</light_purple>"
                : "";
        String activeHum = remLobbyManager.getActiveHumSongName();
        String humPartFi = activeHum != null ? " <gray>(soi: </gray><aqua>" + activeHum + "</aqua><gray>)</gray>" : "";
        String humPartEn = activeHum != null ? " <gray>(playing: </gray><aqua>" + activeHum + "</aqua><gray>)</gray>" : "";
        sender.sendMessage(AulaLang.mm(lang,
                String.format(Locale.ROOT,
                        "  <gray>valot=</gray>%s <gray>(B%d/S%d)</gray> <gray>|</gray> <gray>anticlip=</gray>%s"
                                + " <gray>|</gray> <gray>äänet=</gray>%s <gray>|</gray> <gray>varjo=</gray>%s"
                                + " <gray>|</gray> <gray>mieliala=</gray><aqua>%s</aqua> <gray>(väsymys %.0f%%)</gray>%s"
                                + " <gray>|</gray> <gray>lämpöpaikat=</gray><gold>%d</gold> <gray>|</gray> <gray>ovet=</gray><gold>%d</gold>"
                                + " <gray>|</gray> <gray>biisit=</gray><gold>%d</gold>%s <gray>|</gray> <gray>skaala=</gray><yellow>%.2f</yellow>",
                        cfg.dynamicLighting ? "<green>yö+hohto</green>" : "<yellow>täysi</yellow>",
                        wl.blockLight(),
                        wl.skyLight(),
                        cfg.antiClipEnabled ? "<green>päällä</green>" : "<red>pois</red>",
                        cfg.soundsEnabled ? "<green>päällä</green>" : "<red>pois</red>",
                        cfg.groundShadow ? "<green>päällä</green>" : "<red>pois</red>",
                        remLobbyManager.getMood().name(),
                        remLobbyManager.getSleepiness(),
                        friendPartFi,
                        remLobbyManager.getWarmSpotCount(),
                        remLobbyManager.getInteractableDoorCount(),
                        remLobbyManager.getHumSongCount(),
                        humPartFi,
                        cfg.scale),
                String.format(Locale.ROOT,
                        "  <gray>lights=</gray>%s <gray>(B%d/S%d)</gray> <gray>|</gray> <gray>anticlip=</gray>%s"
                                + " <gray>|</gray> <gray>sounds=</gray>%s <gray>|</gray> <gray>shadow=</gray>%s"
                                + " <gray>|</gray> <gray>mood=</gray><aqua>%s</aqua> <gray>(sleepiness %.0f%%)</gray>%s"
                                + " <gray>|</gray> <gray>warmspots=</gray><gold>%d</gold> <gray>|</gray> <gray>doors=</gray><gold>%d</gold>"
                                + " <gray>|</gray> <gray>songs=</gray><gold>%d</gold>%s <gray>|</gray> <gray>scale=</gray><yellow>%.2f</yellow>",
                        cfg.dynamicLighting ? "<green>night+glow</green>" : "<yellow>full</yellow>",
                        wl.blockLight(),
                        wl.skyLight(),
                        cfg.antiClipEnabled ? "<green>on</green>" : "<red>off</red>",
                        cfg.soundsEnabled ? "<green>on</green>" : "<red>off</red>",
                        cfg.groundShadow ? "<green>on</green>" : "<red>off</red>",
                        remLobbyManager.getMood().name(),
                        remLobbyManager.getSleepiness(),
                        friendPartEn,
                        remLobbyManager.getWarmSpotCount(),
                        remLobbyManager.getInteractableDoorCount(),
                        remLobbyManager.getHumSongCount(),
                        humPartEn,
                        cfg.scale)));
    }

    private void sendUsage(CommandSender sender) {
        sender.sendMessage(AulaLang.mm(sender,
                "<aqua>AulaAdmin komennot:</aqua> "
                        + "<white>/adminaula</white> <gray><togglehotbar | aurora | time | season | regions | boards | rem></gray>",
                "<aqua>AulaAdmin commands:</aqua> "
                        + "<white>/adminaula</white> <gray><togglehotbar | aurora | time | season | regions | boards | rem></gray>"));
    }

    private void sendStatus(CommandSender sender) {
        long time = atmosphereManager.getCurrentLobbyTimeMod24k();
        sender.sendMessage(AulaLang.mm(sender,
                "<aqua>Aula-tila:</aqua> <white>aika=</white><yellow>" + atmosphereManager.getTimeMode()
                        + " (" + time + ")</yellow> <gray>|</gray> <white>revontulet=</white><yellow>" + atmosphereManager.getMode()
                        + "</yellow> <gray>(</gray><#7AD192>" + atmosphereManager.getCurrentTick() + "/850, "
                        + atmosphereManager.getIntensityPercent() + "%</#7AD192><gray>)</gray>",
                "<aqua>Lobby status:</aqua> <white>time=</white><yellow>" + atmosphereManager.getTimeMode()
                        + " (" + time + ")</yellow> <gray>|</gray> <white>aurora=</white><yellow>" + atmosphereManager.getMode()
                        + "</yellow> <gray>(</gray><#7AD192>" + atmosphereManager.getCurrentTick() + "/850, "
                        + atmosphereManager.getIntensityPercent() + "%</#7AD192><gray>)</gray>"));
    }

    private static String formatSec(double seconds) {
        if (Math.abs(seconds - Math.rint(seconds)) < 0.05) {
            return ((int) Math.rint(seconds)) + "s";
        }
        return String.format(Locale.ROOT, "%.1fs", seconds);
    }
}
