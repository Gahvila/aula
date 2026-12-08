package net.gahvila.aula;

import net.gahvila.aula.boards.BoardManager;
import net.gahvila.aula.config.AulaConfig;
import net.gahvila.aula.core.AulaPermissions;
import net.gahvila.aula.general.commands.AulaAdminCommand;
import net.gahvila.aula.general.commands.FileserverCommand;
import net.gahvila.aula.general.effects.LobbyAtmosphereManager;
import net.gahvila.aula.general.effects.SeasonalDatapackLoader.LoadedAtmosphere;
import net.gahvila.aula.general.effects.SeasonalMapManager;
import net.gahvila.aula.general.events.LobbyEvents;
import net.gahvila.aula.hotbar.HotbarEvent;
import net.gahvila.aula.hotbar.HotbarManager;
import net.gahvila.aula.minigames.kokkikerho.KokkikerhoManager;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.minigames.kokkikerho.command.KokkikerhoCommand;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoLocationManager;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoRegistry;
import net.gahvila.aula.minigames.kokkikerho.listener.KokkikerhoEvents;
import net.gahvila.aula.minigames.kokkikerho.render.KokkikerhoPacketService;
import net.gahvila.aula.rem.RemLobbyManager;
import net.gahvila.aula.serverselector.ServerSelectorCommand;
import net.gahvila.aula.serverselector.ServerSelectorMenu;
import net.gahvila.aula.world.LobbyRegionManager;
import net.gahvila.gahvilacore.i18n.GahvilaLang;
import net.gahvila.gahvilacore.i18n.Language;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.gahvila.gahvilacore.minestom.plugin.GahvilaPlugin;
import net.gahvila.gahvilacore.minestom.plugin.GahvilaPreInitContext;
import net.gahvila.gahvilacore.minestom.plugin.GahvilaServerContext;
import net.gahvila.gahvilacore.minestom.plugin.ServerTelemetry;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.CommandManager;
import net.minestom.server.command.builder.Command;
import net.minestom.server.entity.Player;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.time.Month;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * {@link GahvilaPlugin} entrypoint for the Gahvila Aula lobby &amp; Kokkikerho minigame.
 */
public final class Aula implements GahvilaPlugin {

    private static final ZoneId HELSINKI_ZONE = ZoneId.of("Europe/Helsinki");
    private static final String SEASON_METRIC_KEY = "Season";

    private record PreloadedConfigs(
            KokkikerhoRegistry kokkikerhoRegistry,
            KokkikerhoLocationManager kokkikerhoLocations
    ) {
    }

    private @Nullable AulaConfig config;
    private @Nullable SeasonalMapManager seasonalMapManager;
    private @Nullable CompletableFuture<SeasonalMapManager.PreloadedWorldData> worldPreloadFuture;
    private @Nullable CompletableFuture<BoardManager.BoardPreload> boardsPreloadFuture;
    private @Nullable CompletableFuture<KokkikerhoAchievementManager> achievementsFuture;
    private @Nullable CompletableFuture<PreloadedConfigs> configsFuture;

    private @Nullable GahvilaCoreMinestom core;
    private @Nullable ServerTelemetry telemetry;
    private volatile @Nullable InstanceContainer registeredWorldInstance;
    private @Nullable EventNode<Event> eventNode;
    private final List<Command> registeredCommands = new ArrayList<>();

    private @Nullable Task coldChimneyTask;
    private @Nullable RemLobbyManager remLobbyManager;
    private @Nullable BoardManager boardManager;
    private @Nullable HotbarManager hotbarManager;
    private @Nullable KokkikerhoManager kokkikerhoManager;
    private @Nullable LobbyAtmosphereManager atmosphereManager;
    private @Nullable BiConsumer<UUID, Language> languageChangeListener;

    @Override
    public String getName() {
        return "Aula";
    }

    @Override
    public String getVersion() {
        Package pkg = getClass().getPackage();
        String impl = pkg != null ? pkg.getImplementationVersion() : null;
        return impl != null && !impl.isBlank() ? impl : "4.0";
    }

    @Override
    public void onPreInit(GahvilaPreInitContext ctx) {
        Path serverRoot = ctx.getServerRoot();
        Path dataFolder = ctx.getDataDirectory();
        ExecutorService executor = ctx.getBootExecutor();

        AulaConfig loadedConfig = AulaConfig.loadOrCreate(dataFolder.resolve("config.json"));
        this.config = loadedConfig;

        SeasonalMapManager smm = new SeasonalMapManager(serverRoot, dataFolder);
        this.seasonalMapManager = smm;
        Path fallbackWorldDir = serverRoot.resolve(loadedConfig.liveWorldFolder);

        this.worldPreloadFuture = CompletableFuture.supplyAsync(
                () -> smm.preloadActiveWorld(fallbackWorldDir), executor);
        this.boardsPreloadFuture = CompletableFuture.supplyAsync(
                () -> BoardManager.preload(dataFolder.resolve("boards")), executor);
        this.achievementsFuture = CompletableFuture.supplyAsync(
                () -> new KokkikerhoAchievementManager(dataFolder), executor);
        this.configsFuture = CompletableFuture.supplyAsync(() -> {
            KokkikerhoRegistry kr = new KokkikerhoRegistry(dataFolder);
            kr.loadConfigOnly();
            KokkikerhoLocationManager kl = new KokkikerhoLocationManager(dataFolder);
            kl.load();
            return new PreloadedConfigs(kr, kl);
        }, executor);
    }

    @Override
    public void onEnable(GahvilaServerContext ctx) {
        Path serverRoot = ctx.getServerRoot();
        Path dataFolder = ctx.getDataDirectory();

        if (this.config == null || this.seasonalMapManager == null) {
            ExecutorService fallbackExec = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "Aula-Fallback-PreInit");
                t.setDaemon(true);
                return t;
            });
            try {
                onPreInit(new GahvilaPreInitContext() {
                    @Override public Path getServerRoot() { return serverRoot; }
                    @Override public Path getPluginsDirectory() { return ctx.getPluginsDirectory(); }
                    @Override public Path getDataDirectory() { return dataFolder; }
                    @Override public ExecutorService getBootExecutor() { return fallbackExec; }
                    @Override public org.slf4j.Logger getLogger() { return ctx.getLogger(); }
                });
            } finally {
                fallbackExec.shutdown();
            }
        }

        this.core = ctx.getCore();
        this.telemetry = ctx.getTelemetry();

        ctx.registerPermissionSuggestions(AulaPermissions.ALL_PERMISSIONS);
        AulaPermissions permissions = new AulaPermissions(ctx.getPermissions());

        AulaConfig cfg = this.config;
        SeasonalMapManager smm = this.seasonalMapManager;
        Path fallbackWorldDir = serverRoot.resolve(cfg.liveWorldFolder);
        Path fallbackAuroraTimeline = (cfg.auroraTimelineFile != null && !cfg.auroraTimelineFile.isBlank())
                ? dataFolder.resolve(cfg.auroraTimelineFile)
                : null;

        LoadedAtmosphere atmosphere = smm.initializeWorld(
                fallbackWorldDir,
                fallbackAuroraTimeline,
                worldPreloadFuture != null ? worldPreloadFuture.join() : null
        );
        InstanceContainer initialInstance = smm.getActiveInstance();
        this.registeredWorldInstance = initialInstance;
        core.registerWorld("aula", initialInstance);
        smm.start();

        telemetry.registerStatusMetric(SEASON_METRIC_KEY, () ->
                smm.getAppliedSeason() != null ? smm.getAppliedSeason().name() : "DEFAULT");

        LobbyRegionManager regionManager = new LobbyRegionManager(dataFolder);
        regionManager.load();

        this.atmosphereManager = new LobbyAtmosphereManager(
                smm::getActiveInstance,
                atmosphere.auroraClockKey()
        );
        atmosphereManager.start();

        this.coldChimneyTask = startColdChimneyScheduler(smm::getActiveInstance);

        this.hotbarManager = new HotbarManager(cfg, regionManager);
        ServerSelectorMenu serverSelectorMenu = new ServerSelectorMenu();
        serverSelectorMenu.setTelemetry(telemetry);

        PreloadedConfigs preloaded = configsFuture != null ? configsFuture.join() : null;
        KokkikerhoRegistry kokkikerhoRegistry = preloaded != null
                ? preloaded.kokkikerhoRegistry()
                : new KokkikerhoRegistry(dataFolder);
        if (preloaded == null) {
            kokkikerhoRegistry.loadConfigOnly();
        }
        kokkikerhoRegistry.registerMinestomRecipes();

        KokkikerhoLocationManager kokkikerhoLocations = preloaded != null
                ? preloaded.kokkikerhoLocations()
                : new KokkikerhoLocationManager(dataFolder);
        if (preloaded == null) {
            kokkikerhoLocations.load();
        }
        KokkikerhoPacketService kokkikerhoPackets = new KokkikerhoPacketService();

        this.kokkikerhoManager = new KokkikerhoManager(
                initialInstance,
                dataFolder,
                hotbarManager,
                kokkikerhoRegistry,
                kokkikerhoLocations,
                kokkikerhoPackets,
                core,
                achievementsFuture != null ? achievementsFuture.join() : null,
                cfg.logKokkikerhoMatches
        );
        hotbarManager.setKokkikerhoManager(kokkikerhoManager);
        hotbarManager.scheduleHotbarChecker();

        this.boardManager = new BoardManager(
                dataFolder,
                regionManager,
                kokkikerhoManager,
                smm,
                boardsPreloadFuture != null ? boardsPreloadFuture.join() : BoardManager.preload(dataFolder.resolve("boards"))
        );
        boardManager.getVelocityCounts().setTelemetry(telemetry);

        this.remLobbyManager = new RemLobbyManager(dataFolder, cfg, smm::getActiveInstance, regionManager, core);

        smm.addInstanceChangeListener(newInstance -> {
            InstanceContainer prev = this.registeredWorldInstance;
            if (prev != null && prev != newInstance && core != null) {
                core.getWorldResolver().unregisterWorld(prev);
            }
            this.registeredWorldInstance = newInstance;
            if (newInstance != null && core != null) {
                core.registerWorld("aula", newInstance);
            }
            atmosphereManager.onInstanceSwapped();
            kokkikerhoManager.setLobbyWorld(newInstance);
            boardManager.onSeasonOrInstanceSwapped();
            remLobbyManager.onInstanceSwapped(newInstance);
        });

        // Run after GahvilaCore's anti-exploit (-200) and command-normalize (-100),
        // and strictly before GahvilaCore's default eventNode (0: pose sitting, music blocks) & spawn-config (500).
        this.eventNode = EventNode.all("aula").setPriority(-10);
        serverSelectorMenu.register(eventNode);
        new KokkikerhoEvents(kokkikerhoManager).register(eventNode);
        boardManager.initializeAndRegister(eventNode);
        remLobbyManager.register(eventNode);
        remLobbyManager.start();
        new HotbarEvent(hotbarManager, core, serverSelectorMenu).register(eventNode);
        new LobbyEvents(smm, regionManager, permissions, hotbarManager, kokkikerhoManager, cfg, remLobbyManager)
                .register(eventNode);
        MinecraftServer.getGlobalEventHandler().addChild(eventNode);

        registerCommand(new ServerSelectorCommand(serverSelectorMenu));
        registerCommand(new FileserverCommand());
        registerCommand(new AulaAdminCommand(
                permissions,
                hotbarManager,
                atmosphereManager,
                smm,
                regionManager,
                boardManager,
                remLobbyManager
        ));
        registerCommand(new KokkikerhoCommand(kokkikerhoManager, permissions));

        this.languageChangeListener = (uuid, lang) -> MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
            Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
            if (player == null || !player.isOnline()) {
                return;
            }
            if (hotbarManager != null) {
                hotbarManager.refreshHotbar(player);
            }
            if (kokkikerhoManager != null) {
                kokkikerhoManager.onPlayerLanguageChanged(player);
            }
            if (boardManager != null) {
                boardManager.onPlayerLanguageChanged(player);
            }
        });
        GahvilaLang.addChangeListener(languageChangeListener);
    }

    @Override
    public void onDisable() {
        if (languageChangeListener != null) {
            GahvilaLang.removeChangeListener(languageChangeListener);
            languageChangeListener = null;
        }
        if (telemetry != null) {
            telemetry.unregisterStatusMetric(SEASON_METRIC_KEY);
            telemetry = null;
        }
        if (coldChimneyTask != null) {
            coldChimneyTask.cancel();
            coldChimneyTask = null;
        }
        if (eventNode != null) {
            try {
                MinecraftServer.getGlobalEventHandler().removeChild(eventNode);
            } catch (Throwable ignored) {
            }
            eventNode = null;
        }
        CommandManager commands = MinecraftServer.getCommandManager();
        for (Command cmd : registeredCommands) {
            try {
                commands.unregister(cmd);
            } catch (Throwable ignored) {
            }
        }
        registeredCommands.clear();

        if (remLobbyManager != null) {
            remLobbyManager.shutdown();
            remLobbyManager = null;
        }
        if (boardManager != null) {
            boardManager.shutdown();
            boardManager = null;
        }
        if (hotbarManager != null) {
            hotbarManager.shutdown();
            hotbarManager = null;
        }
        if (kokkikerhoManager != null) {
            kokkikerhoManager.shutdown();
            kokkikerhoManager = null;
        }
        if (atmosphereManager != null) {
            atmosphereManager.shutdown();
            atmosphereManager = null;
        }
        if (seasonalMapManager != null) {
            seasonalMapManager.shutdown();
            seasonalMapManager = null;
        }
        if (core != null && registeredWorldInstance != null) {
            core.getWorldResolver().unregisterWorld(registeredWorldInstance);
            registeredWorldInstance = null;
        }
        core = null;
    }

    private void registerCommand(Command command) {
        MinecraftServer.getCommandManager().register(command);
        registeredCommands.add(command);
    }

    private static Task startColdChimneyScheduler(Supplier<InstanceContainer> instanceSupplier) {
        ParticlePacket smokePacket = new ParticlePacket(
                Particle.CAMPFIRE_COSY_SMOKE,
                false,
                false,
                -27.0, 77.5, -24.0,
                0f, 1f, 0f,
                0.05f,
                10
        );
        final Month[] cachedMonth = {null};
        final long[] cachedMonthAtMs = {0L};
        return MinecraftServer.getSchedulerManager().buildTask(() -> {
            InstanceContainer lobbyInstance = instanceSupplier.get();
            if (lobbyInstance == null || lobbyInstance.getPlayers().isEmpty()) {
                return;
            }
            long nowMs = System.currentTimeMillis();
            Month currentMonth = cachedMonth[0];
            if (currentMonth == null || (nowMs - cachedMonthAtMs[0]) >= 60_000L) {
                currentMonth = ZonedDateTime.now(HELSINKI_ZONE).getMonth();
                cachedMonth[0] = currentMonth;
                cachedMonthAtMs[0] = nowMs;
            }
            if (currentMonth == Month.NOVEMBER || currentMonth == Month.DECEMBER || currentMonth == Month.JANUARY) {
                lobbyInstance.sendGroupedPacket(smokePacket);
            }
        }).repeat(TaskSchedule.tick(20)).schedule();
    }
}
