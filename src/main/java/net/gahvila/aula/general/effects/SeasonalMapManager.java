package net.gahvila.aula.general.effects;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.general.effects.SeasonalDatapackLoader.LoadedAtmosphere;
import net.gahvila.gahvilacore.i18n.Language;
import net.gahvila.aula.world.AnvilChunkBoundsScanner;
import net.gahvila.aula.world.BoundedLobbyInstance;
import net.gahvila.aula.world.BoundedLobbyInstance.ChunkBounds;
import net.gahvila.aula.world.WorldEntityLoader;
import net.gahvila.gahvilacore.minestom.world.PolarWorldHelper;
import net.hollowcube.polar.PolarChunk;
import net.hollowcube.polar.PolarLoader;
import net.hollowcube.polar.PolarReader;
import net.hollowcube.polar.PolarSection;
import net.hollowcube.polar.PolarWorld;
import net.kyori.adventure.key.Key;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.CommandSender;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.ChunkLoader;
import net.minestom.server.instance.Clock;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.LightingChunk;
import net.minestom.server.instance.Section;
import net.minestom.server.instance.anvil.AnvilLoader;
import net.minestom.server.instance.block.Block;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import net.minestom.server.world.DimensionType;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Minestom 26.3 runtime seasonal map & atmosphere manager.
 *
 * <p>Loads per-season custom datapacks ({@code datapacks/gahvila_lobby_atmosphere.zip}) into Minestom's
 * {@link DimensionType}, {@link net.minestom.server.world.timeline.Timeline}, and
 * {@link net.minestom.server.world.clock.WorldClock} registries so each season gets its exact
 * {@code min_y}/{@code height}, sky/fog/cloud/ambient/block-light colors, day timeline, and aurora timeline.</p>
 *
 * <ul>
 *   <li>Worlds are loaded from HollowCube Polar ({@code .polar}) files via
 *       {@link PolarWorldHelper#loadPolarOrAnvil(Path, Path, boolean)}, automatically converting
 *       existing Anvil worlds once on first boot.</li>
 *   <li>Same-season {@code /adminaula season resync}: zero-loading-screen in-place chunk hot-swap via
 *       {@link ChunkLoader} ({@link PolarLoader}) + {@link LightingChunk#relight} + {@link Chunk#sendChunk()}.</li>
 *   <li>Cross-season switch ({@code regular} / {@code midway} / {@code snowy}): swaps to a fresh
 *       {@link InstanceContainer} bound to that season's {@link DimensionType} and {@link ChunkLoader}
 *       so clients immediately receive both the new seasonal blocks AND the new seasonal atmosphere/aurora.</li>
 * </ul>
 */
public class SeasonalMapManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(SeasonalMapManager.class);
    private static final ZoneId HELSINKI_ZONE = ZoneId.of("Europe/Helsinki");
    private static final Key OVERWORLD_KEY = Key.key("minecraft", "overworld");

    public enum Season {
        REGULAR("world_regular", "Normaali", "Regular"),
        MIDWAY("world_midway", "Siirtymä", "Midway"),
        SNOWY("world_snowy", "Luminen", "Snowy");

        private final String defaultFolder;
        private final String finnishName;
        private final String englishName;

        Season(String defaultFolder, String finnishName, String englishName) {
            this.defaultFolder = defaultFolder;
            this.finnishName = finnishName;
            this.englishName = englishName;
        }

        public String getDefaultFolder() {
            return defaultFolder;
        }

        public String getFinnishName() {
            return finnishName;
        }

        public String getDisplayName(Language language) {
            return language == Language.EN ? englishName : finnishName;
        }
    }

    private static final class SeasonConfig {
        boolean autoEnabled = true;
        @Nullable String manualOverride = null;
        @Nullable String appliedSeason = null;

        String regularWorld = Season.REGULAR.defaultFolder;
        String midwayWorld = Season.MIDWAY.defaultFolder;
        String snowyWorld = Season.SNOWY.defaultFolder;

        // Finnish seasonal schedule (MM-DD, inclusive)
        String autumnMidwayStart = "10-15";
        String snowyStart = "11-25";
        String springMidwayStart = "03-15";
        String regularStart = "05-01";
    }

    private final Path serverRoot;
    private final Path configFile;
    private final Path boundsCacheFile;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final List<Consumer<InstanceContainer>> instanceChangeListeners = new CopyOnWriteArrayList<>();

    private SeasonConfig config = new SeasonConfig();
    private @Nullable LoadedAtmosphere atmosphere;
    private volatile @Nullable InstanceContainer liveInstance;
    private volatile @Nullable WorldEntityLoader activeEntityLoader;
    private @Nullable Task scheduleTask;
    private volatile boolean swapping = false;
    private final AtomicInteger swapGeneration = new AtomicInteger(0);
    private volatile CompletableFuture<Void> relightFuture = CompletableFuture.completedFuture(null);
    private @Nullable Season activeSeason;

    public SeasonalMapManager(Path serverRoot, Path dataFolder) {
        this.serverRoot = serverRoot;
        this.configFile = dataFolder.resolve("seasonal_map.json");
        this.boundsCacheFile = dataFolder.resolve("chunk_bounds_cache.json");
        loadConfig();
    }

    /**
     * Resolved Polar/Anvil world source for a season or fallback world.
     */
    private record WorldSource(
            Path polarFile,
            @Nullable Path worldRoot,
            @Nullable Path anvilDir
    ) {
        boolean hasPolarFile() {
            return Files.isRegularFile(polarFile);
        }

        boolean hasAnvilDir() {
            return anvilDir != null && Files.isDirectory(anvilDir.resolve("region"));
        }

        boolean isLoadable() {
            return hasPolarFile() || hasAnvilDir();
        }

        String displayLabel() {
            if (hasPolarFile()) {
                return polarFile.toString();
            }
            return String.valueOf(worldRoot != null ? worldRoot : polarFile);
        }
    }

    /**
     * Minestom-independent preloaded Polar world, chunk bounds, and entity/map data for the initial boot world.
     */
    public record PreloadedWorldData(
            Path polarFile,
            @Nullable Path worldRoot,
            @Nullable PolarWorld polarWorld,
            @Nullable AnvilChunkBoundsScanner.ScannedBounds rawBounds,
            @Nullable WorldEntityLoader entityLoader
    ) {
    }

    /**
     * Reads an existing {@code .polar} file (or scans Anvil chunk bounds on first boot before auto-conversion)
     * and entity/map files in parallel without touching {@link MinecraftServer} or {@code InstanceContainer},
     * allowing safe concurrent preloading during {@code MinecraftServer.init()}.
     */
    public @Nullable PreloadedWorldData preloadActiveWorld(Path fallbackWorldDir) {
        Season target = resolveDesiredSeason();
        WorldSource targetSource = resolveWorldSource(serverRoot.resolve(getTemplateFolderName(target)));
        WorldSource activeSource = targetSource != null ? targetSource : resolveWorldSource(fallbackWorldDir);
        if (activeSource == null) {
            return null;
        }

        CompletableFuture<PolarWorld> polarFuture = activeSource.hasPolarFile()
                ? CompletableFuture.supplyAsync(() -> readPolarWorldQuietly(activeSource.polarFile()))
                : CompletableFuture.completedFuture(null);
        CompletableFuture<WorldEntityLoader> entitiesFuture = activeSource.worldRoot() != null
                ? CompletableFuture.supplyAsync(() -> new WorldEntityLoader(activeSource.worldRoot()))
                : CompletableFuture.completedFuture(null);

        PolarWorld preloadedPolar = polarFuture.join();
        AnvilChunkBoundsScanner.ScannedBounds rawBounds;
        if (preloadedPolar != null) {
            rawBounds = AnvilChunkBoundsScanner.scanPolar(preloadedPolar);
        } else if (activeSource.worldRoot() != null) {
            rawBounds = AnvilChunkBoundsScanner.scan(activeSource.worldRoot(), boundsCacheFile);
        } else {
            rawBounds = null;
        }
        return new PreloadedWorldData(
                activeSource.polarFile(),
                activeSource.worldRoot(),
                preloadedPolar,
                rawBounds,
                entitiesFuture.join()
        );
    }

    /**
     * Loads all seasonal atmosphere datapacks into Minestom's registries and creates the initial
     * lobby {@link InstanceContainer} with the active season's {@link DimensionType} and {@link PolarLoader}.
     */
    public LoadedAtmosphere initializeWorld(Path fallbackWorldDir, @Nullable Path fallbackAuroraTimelineJson) {
        return initializeWorld(fallbackWorldDir, fallbackAuroraTimelineJson, null);
    }

    public LoadedAtmosphere initializeWorld(
            Path fallbackWorldDir,
            @Nullable Path fallbackAuroraTimelineJson,
            @Nullable PreloadedWorldData preloaded
    ) {
        Map<Season, WorldSource> seasonSources = new EnumMap<>(Season.class);
        Map<Season, Path> seasonRoots = new EnumMap<>(Season.class);
        for (Season s : Season.values()) {
            Path configured = serverRoot.resolve(getTemplateFolderName(s));
            WorldSource source = resolveWorldSource(configured);
            if (source != null) {
                seasonSources.put(s, source);
                if (source.worldRoot() != null) {
                    seasonRoots.put(s, source.worldRoot());
                }
            } else {
                Path rootOnly = resolveWorldRoot(configured);
                if (rootOnly != null) {
                    seasonRoots.put(s, rootOnly);
                }
            }
        }
        WorldSource fallbackSource = resolveWorldSource(fallbackWorldDir);
        Path resolvedFallbackRoot = fallbackSource != null && fallbackSource.worldRoot() != null
                ? fallbackSource.worldRoot()
                : resolveWorldRoot(fallbackWorldDir);

        this.atmosphere = SeasonalDatapackLoader.loadAll(seasonRoots, resolvedFallbackRoot, fallbackAuroraTimelineJson);

        Season target = resolveDesiredSeason();
        RegistryKey<DimensionType> dimKey = atmosphere.dimensionTypeFor(target);
        WorldSource targetSource = seasonSources.get(target);

        WorldSource activeSource = null;
        ChunkLoader initialLoader = null;
        if (targetSource != null) {
            PolarWorld reusablePolar = canReusePreloadedPolar(preloaded, targetSource) ? preloaded.polarWorld() : null;
            initialLoader = loadChunkLoader(targetSource, dimKey, reusablePolar);
            if (initialLoader != null) {
                activeSource = targetSource;
                this.activeSeason = target;
                this.config.appliedSeason = target.name();
                saveConfig();
                LOGGER.info("[SeasonalMap] Booting directly into season {} ({}, loader={}, dim={})",
                        target.name(), targetSource.displayLabel(), initialLoader.getClass().getSimpleName(), dimKey.key().asString());
            }
        }
        if (initialLoader == null && fallbackSource != null) {
            PolarWorld reusablePolar = canReusePreloadedPolar(preloaded, fallbackSource) ? preloaded.polarWorld() : null;
            initialLoader = loadChunkLoader(fallbackSource, dimKey, reusablePolar);
            if (initialLoader != null) {
                activeSource = fallbackSource;
                LOGGER.info("[SeasonalMap] Template for {} missing; using fallback world {} (loader={}, dim={})",
                        target.name(), fallbackSource.displayLabel(), initialLoader.getClass().getSimpleName(), dimKey.key().asString());
            }
        }
        if (initialLoader == null) {
            LOGGER.warn("[SeasonalMap] No Polar or Anvil world found; starting with empty void world (dim={}).",
                    dimKey.key().asString());
        }

        Path activeWorldRoot = activeSource != null ? activeSource.worldRoot() : null;
        boolean canReusePreload = activeSource != null && canReusePreloadedPolar(preloaded, activeSource);
        ChunkBounds preloadedBounds = (canReusePreload && preloaded.rawBounds() != null && !(initialLoader instanceof PolarLoader))
                ? ChunkBounds.fromScanned(preloaded.rawBounds())
                : null;
        this.liveInstance = createLobbyInstance(dimKey, initialLoader, activeWorldRoot, preloadedBounds);
        if (activeWorldRoot != null) {
            boolean canReuseEntities = preloaded != null && preloaded.entityLoader() != null
                    && activeWorldRoot.equals(preloaded.worldRoot());
            WorldEntityLoader entityLoader = canReuseEntities
                    ? preloaded.entityLoader()
                    : new WorldEntityLoader(activeWorldRoot);
            entityLoader.attach(this.liveInstance);
            this.activeEntityLoader = entityLoader;
        }
        scheduleBoundsPreloadAndRelight(this.liveInstance, swapGeneration.get());
        return this.atmosphere;
    }

    public CompletableFuture<Void> getRelightFuture() {
        return relightFuture;
    }

    /**
     * Asynchronously preloads all bounded lobby chunks and computes full {@link LightingChunk}
     * block/sky lighting off the startup critical path. Ensures maps saved without precomputed
     * {@code BlockLight}/{@code SkyLight} sections (such as edited seasonal templates) render
     * accurate {@code minecraft:light} levels and shadows without adding boot latency.
     */
    private void scheduleBoundsPreloadAndRelight(@Nullable InstanceContainer instance, int expectedGen) {
        if (!(instance instanceof BoundedLobbyInstance bli)) {
            this.relightFuture = CompletableFuture.completedFuture(null);
            return;
        }
        ChunkBounds bounds = bli.getChunkBounds();
        if (bounds == null) {
            this.relightFuture = CompletableFuture.completedFuture(null);
            return;
        }

        CompletableFuture<Void> done = new CompletableFuture<>();
        this.relightFuture = done;
        long startMs = System.currentTimeMillis();

        CompletableFuture.runAsync(() -> {
            try {
                if (swapGeneration.get() != expectedGen) {
                    done.complete(null);
                    return;
                }
                List<CompletableFuture<Chunk>> chunkFutures = new ArrayList<>(bounds.totalArea());
                for (int cx = bounds.minChunkX(); cx <= bounds.maxChunkX(); cx++) {
                    for (int cz = bounds.minChunkZ(); cz <= bounds.maxChunkZ(); cz++) {
                        chunkFutures.add(instance.loadChunk(cx, cz));
                    }
                }
                CompletableFuture.allOf(chunkFutures.toArray(new CompletableFuture[0])).join();
                if (swapGeneration.get() != expectedGen) {
                    done.complete(null);
                    return;
                }

                List<Chunk> loaded = new ArrayList<>(chunkFutures.size());
                for (CompletableFuture<Chunk> future : chunkFutures) {
                    Chunk chunk = future.getNow(null);
                    if (chunk != null && chunk.isLoaded()) {
                        loaded.add(chunk);
                    }
                }
                if (loaded.isEmpty()) {
                    done.complete(null);
                    return;
                }

                List<Chunk> relit = LightingChunk.relight(instance, loaded);
                for (Chunk chunk : relit) {
                    if (chunk instanceof LightingChunk lc) {
                        lc.invalidate();
                    }
                }

                long relightMs = System.currentTimeMillis() - startMs;
                if (!MinecraftServer.isStarted() || instance.getPlayers().isEmpty()) {
                    LOGGER.info("[SeasonalMap] Preloaded & relit {} lobby chunks in {}ms (0 active viewers)",
                            relit.size(), relightMs);
                    done.complete(null);
                    return;
                }
                MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                    try {
                        if (swapGeneration.get() != expectedGen) {
                            return;
                        }
                        int pushed = 0;
                        for (Chunk chunk : relit) {
                            if (chunk.isLoaded() && !chunk.getViewers().isEmpty()) {
                                chunk.sendChunk();
                                pushed++;
                            }
                        }
                        LOGGER.info("[SeasonalMap] Preloaded & relit {} lobby chunks in {}ms ({} active viewed chunks refreshed)",
                                relit.size(), relightMs, pushed);
                    } finally {
                        done.complete(null);
                    }
                });
            } catch (Throwable ex) {
                LOGGER.warn("[SeasonalMap] Background lobby relight failed: {}", ex.getMessage(), ex);
                done.complete(null);
            }
        });
    }

    public void sendActiveWorldMapsTo(Player player) {
        WorldEntityLoader loader = this.activeEntityLoader;
        if (loader != null) {
            loader.sendMapsTo(player);
        }
    }

    public InstanceContainer getActiveInstance() {
        InstanceContainer inst = this.liveInstance;
        if (inst == null) {
            throw new IllegalStateException("SeasonalMapManager.initializeWorld() has not been called yet");
        }
        return inst;
    }

    public void addInstanceChangeListener(Consumer<InstanceContainer> listener) {
        if (listener != null) {
            instanceChangeListeners.add(listener);
        }
    }

    public boolean hasCustomDatapack(Season season) {
        return atmosphere != null && atmosphere.hasCustomDatapack(season);
    }

    private InstanceContainer createLobbyInstance(
            RegistryKey<DimensionType> dimKey,
            @Nullable ChunkLoader loader,
            @Nullable Path worldRoot
    ) {
        return createLobbyInstance(dimKey, loader, worldRoot, null);
    }

    private InstanceContainer createLobbyInstance(
            RegistryKey<DimensionType> dimKey,
            @Nullable ChunkLoader loader,
            @Nullable Path worldRoot,
            @Nullable ChunkBounds preloadedRawBounds
    ) {
        ChunkBounds rawBounds;
        if (preloadedRawBounds != null) {
            rawBounds = preloadedRawBounds;
        } else if (loader instanceof PolarLoader polarLoader) {
            rawBounds = BoundedLobbyInstance.scanNonEmptyPolarChunkBounds(polarLoader.world());
        } else {
            rawBounds = BoundedLobbyInstance.scanNonEmptyAnvilChunkBounds(worldRoot, boundsCacheFile);
        }
        // Expand by 1 chunk border so edge blocks get complete neighbor lighting without void chunk bloat
        ChunkBounds bounded = rawBounds != null ? rawBounds.expand(1) : null;

        InstanceContainer instance;
        if (bounded != null) {
            BoundedLobbyInstance lobby = new BoundedLobbyInstance(dimKey, loader, bounded);
            MinecraftServer.getInstanceManager().registerInstance(lobby);
            instance = lobby;
            LOGGER.info("[SeasonalMap] Bounded lobby chunks to X=[{}..{}] Z=[{}..{}] ({} real + {} lighting-border = {} max chunks)",
                    bounded.minChunkX(), bounded.maxChunkX(),
                    bounded.minChunkZ(), bounded.maxChunkZ(),
                    rawBounds.existingChunks(),
                    bounded.totalArea() - rawBounds.existingChunks(),
                    bounded.totalArea());
        } else {
            instance = MinecraftServer.getInstanceManager().createInstanceContainer(dimKey);
            if (loader != null) {
                instance.setChunkLoader(loader);
            }
        }
        instance.setChunkSupplier(LightingChunk::new);
        Clock defaultClock = instance.defaultClock();
        if (defaultClock != null) {
            defaultClock.pause();
        }
        return instance;
    }

    public void start() {
        if (scheduleTask != null) {
            return;
        }
        // Check calendar season every 5 minutes (6000 ticks)
        this.scheduleTask = MinecraftServer.getSchedulerManager()
                .buildTask(() -> {
                    if (!config.autoEnabled || swapping) {
                        return;
                    }
                    Season desired = resolveDesiredSeason();
                    if (desired != activeSeason && templateExists(desired)) {
                        triggerSwap(desired, null, false);
                    }
                })
                .delay(TaskSchedule.tick(200))
                .repeat(TaskSchedule.tick(6000))
                .schedule();
    }

    public void shutdown() {
        swapGeneration.incrementAndGet();
        if (scheduleTask != null) {
            scheduleTask.cancel();
            scheduleTask = null;
        }
    }

    // --- Public Control API ---

    public boolean isAutoMode() {
        return config.autoEnabled;
    }

    public boolean isSwapping() {
        return swapping;
    }

    public @Nullable Season getAppliedSeason() {
        return activeSeason;
    }

    public Season getCalendarSeason() {
        LocalDate today = LocalDate.now(HELSINKI_ZONE);
        MonthDay md = MonthDay.from(today);
        MonthDay springMidway = parseMonthDay(config.springMidwayStart, MonthDay.of(3, 15));
        MonthDay regular = parseMonthDay(config.regularStart, MonthDay.of(5, 1));
        MonthDay autumnMidway = parseMonthDay(config.autumnMidwayStart, MonthDay.of(10, 15));
        MonthDay snowy = parseMonthDay(config.snowyStart, MonthDay.of(11, 25));

        if (!md.isBefore(snowy) || md.isBefore(springMidway)) {
            return Season.SNOWY;
        }
        if (!md.isBefore(springMidway) && md.isBefore(regular)) {
            return Season.MIDWAY;
        }
        if (!md.isBefore(regular) && md.isBefore(autumnMidway)) {
            return Season.REGULAR;
        }
        return Season.MIDWAY;
    }

    public Season resolveDesiredSeason() {
        if (!config.autoEnabled && config.manualOverride != null) {
            try {
                return Season.valueOf(config.manualOverride.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return getCalendarSeason();
    }

    public String getTemplateFolderName(Season season) {
        return switch (season) {
            case REGULAR -> config.regularWorld;
            case MIDWAY -> config.midwayWorld;
            case SNOWY -> config.snowyWorld;
        };
    }

    public boolean templateExists(Season season) {
        return resolveWorldSource(serverRoot.resolve(getTemplateFolderName(season))) != null;
    }

    public void setAutoMode(CommandSender sender) {
        config.autoEnabled = true;
        config.manualOverride = null;
        saveConfig();
        Season desired = getCalendarSeason();
        Language lang = AulaLang.lang(sender);
        sender.sendMessage(AulaLang.mm(lang,
                "<aqua>Kausikartta:</aqua> <green>AUTO</green> <gray>(kalenterin mukaan: <yellow>"
                        + desired.getDisplayName(lang) + "</yellow>)</gray>",
                "<aqua>Seasonal map:</aqua> <green>AUTO</green> <gray>(by calendar: <yellow>"
                        + desired.getDisplayName(lang) + "</yellow>)</gray>"));
        if (desired != activeSeason) {
            triggerSwap(desired, sender, false);
        }
    }

    public void setManualSeason(Season season, CommandSender sender) {
        config.autoEnabled = false;
        config.manualOverride = season.name();
        saveConfig();
        triggerSwap(season, sender, false);
    }

    public void resyncCurrent(CommandSender sender) {
        Season target = activeSeason != null ? activeSeason : resolveDesiredSeason();
        triggerSwap(target, sender, true);
    }

    public void reloadAndCheck(CommandSender sender) {
        loadConfig();
        Season desired = resolveDesiredSeason();
        Language lang = AulaLang.lang(sender);
        sender.sendMessage(AulaLang.mm(lang,
                "<green>Kausikartan asetukset ladattiin uudelleen.</green> <gray>(tavoite: <yellow>"
                        + desired.getDisplayName(lang) + "</yellow>)</gray>",
                "<green>Seasonal map settings reloaded.</green> <gray>(target: <yellow>"
                        + desired.getDisplayName(lang) + "</yellow>)</gray>"));
        if (desired != activeSeason) {
            triggerSwap(desired, sender, false);
        }
    }

    // --- Live Season / Resync Swap ---

    private void triggerSwap(Season target, @Nullable CommandSender initiator, boolean force) {
        if (swapping) {
            if (initiator != null) {
                initiator.sendMessage(AulaLang.mm(initiator,
                        "<yellow>Kausikartan vaihto on jo käynnissä, odota hetki...</yellow>",
                        "<yellow>A seasonal map swap is already in progress, please wait...</yellow>"));
            }
            return;
        }
        if (!force && target == activeSeason) {
            if (initiator != null) {
                Language lang = AulaLang.lang(initiator);
                initiator.sendMessage(AulaLang.mm(lang,
                        "<yellow>Kausi <white>" + target.getDisplayName(lang) + "</white> on jo käytössä.</yellow>",
                        "<yellow>Season <white>" + target.getDisplayName(lang) + "</white> is already active.</yellow>"));
            }
            return;
        }

        InstanceContainer currentInstance = getActiveInstance();
        RegistryKey<DimensionType> targetDim = atmosphere != null
                ? atmosphere.dimensionTypeFor(target)
                : currentInstance.getDimensionType();

        WorldSource targetSource = resolveWorldSource(serverRoot.resolve(getTemplateFolderName(target)));
        ChunkLoader newLoader = targetSource != null ? loadChunkLoader(targetSource, targetDim, null) : null;
        if (newLoader == null) {
            if (initiator != null) {
                initiator.sendMessage(AulaLang.mm(initiator,
                        "<red>Mallimaailmaa '<white>" + getTemplateFolderName(target) + "</white>' ei löytynyt!</red>",
                        "<red>Template world '<white>" + getTemplateFolderName(target) + "</white>' not found!</red>"));
            }
            return;
        }

        Path templateRoot = targetSource.worldRoot();

        // If switching to a season with a different DimensionType (sky/fog/ambient/aurora datapack),
        // swap to a fresh InstanceContainer with that DimensionType so clients receive the new atmosphere live!
        if (!targetDim.equals(currentInstance.getDimensionType())) {
            swapWithAtmosphereDimension(target, targetDim, templateRoot, newLoader, currentInstance, initiator);
        } else {
            swapChunksInPlace(target, templateRoot, newLoader, currentInstance, initiator);
        }
    }

    private void swapWithAtmosphereDimension(
            Season target,
            RegistryKey<DimensionType> targetDim,
            @Nullable Path templateRoot,
            ChunkLoader newLoader,
            InstanceContainer oldInstance,
            @Nullable CommandSender initiator
    ) {
        final int gen = swapGeneration.incrementAndGet();
        this.swapping = true;
        final long startMs = System.currentTimeMillis();

        if (initiator != null) {
            Language lang = AulaLang.lang(initiator);
            initiator.sendMessage(AulaLang.mm(lang,
                    "<aqua>Vaihdetaan kausikarttaa ja tunnelmaa:</aqua> <yellow>"
                            + target.getDisplayName(lang) + "</yellow> <gray>(" + getTemplateFolderName(target) + ")...</gray>",
                    "<aqua>Switching seasonal map and atmosphere:</aqua> <yellow>"
                            + target.getDisplayName(lang) + "</yellow> <gray>(" + getTemplateFolderName(target) + ")...</gray>"));
        }

        InstanceContainer newInstance = createLobbyInstance(targetDim, newLoader, templateRoot);
        WorldEntityLoader newEntityLoader = templateRoot != null ? new WorldEntityLoader(templateRoot) : null;
        if (newEntityLoader != null) {
            newEntityLoader.attach(newInstance);
        }
        // Copy current world time & aurora clock immediately
        newInstance.setTime(oldInstance.getTime());
        if (atmosphere != null) {
            try {
                Clock oldAurora = oldInstance.clock(atmosphere.auroraClockKey());
                Clock newAurora = newInstance.clock(atmosphere.auroraClockKey());
                newAurora.pause();
                newAurora.time(oldAurora.time());
            } catch (Throwable ignored) {
            }
        }

        // Preload all bounded chunks (or 3x3 around online players for unbounded worlds) and relight async
        // BEFORE moving players so they immediately land on solid, accurately lit terrain with zero dark flash.
        List<CompletableFuture<Chunk>> preloadFutures = new ArrayList<>();
        if (newInstance instanceof BoundedLobbyInstance bli && bli.getChunkBounds() != null) {
            ChunkBounds bounds = bli.getChunkBounds();
            for (int cx = bounds.minChunkX(); cx <= bounds.maxChunkX(); cx++) {
                for (int cz = bounds.minChunkZ(); cz <= bounds.maxChunkZ(); cz++) {
                    preloadFutures.add(newInstance.loadChunk(cx, cz));
                }
            }
        } else {
            List<Player> players = new ArrayList<>(oldInstance.getPlayers());
            Set<Long> requested = new HashSet<>();
            for (Player player : players) {
                Pos pos = player.getPosition();
                int cx = pos.chunkX();
                int cz = pos.chunkZ();
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        long key = (((long) (cx + dx)) << 32) | ((cz + dz) & 0xFFFFFFFFL);
                        if (requested.add(key)) {
                            preloadFutures.add(newInstance.loadChunk(cx + dx, cz + dz));
                        }
                    }
                }
            }
        }

        CompletableFuture<Void> swapRelightDone = new CompletableFuture<>();
        this.relightFuture = swapRelightDone;

        CompletableFuture.allOf(preloadFutures.toArray(new CompletableFuture[0]))
                .thenRunAsync(() -> {
                    if (swapGeneration.get() != gen) {
                        return;
                    }
                    List<Chunk> loaded = new ArrayList<>(preloadFutures.size());
                    for (CompletableFuture<Chunk> f : preloadFutures) {
                        Chunk c = f.getNow(null);
                        if (c != null && c.isLoaded()) {
                            loaded.add(c);
                        }
                    }
                    if (!loaded.isEmpty()) {
                        List<Chunk> relit = LightingChunk.relight(newInstance, loaded);
                        for (Chunk chunk : relit) {
                            if (chunk instanceof LightingChunk lc) {
                                lc.invalidate();
                            }
                        }
                    }
                })
                .whenComplete((ignored, error) -> MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                    try {
                        if (swapGeneration.get() != gen) {
                            MinecraftServer.getInstanceManager().unregisterInstance(newInstance);
                            this.swapping = false;
                            return;
                        }

                        WorldEntityLoader oldLoader = this.activeEntityLoader;
                        if (oldLoader != null) {
                            oldLoader.detach(oldInstance);
                        }
                        this.activeEntityLoader = newEntityLoader;
                        this.liveInstance = newInstance;
                        this.activeSeason = target;
                        this.config.appliedSeason = target.name();
                        saveConfig();

                        for (Consumer<InstanceContainer> listener : instanceChangeListeners) {
                            try {
                                listener.accept(newInstance);
                            } catch (Throwable ex) {
                                LOGGER.warn("[SeasonalMap] Instance change listener error: {}", ex.getMessage(), ex);
                            }
                        }

                        // Move every online player to the new seasonal dimension preserving exact position & orientation
                        List<CompletableFuture<Void>> moves = new ArrayList<>();
                        for (Player player : new ArrayList<>(oldInstance.getPlayers())) {
                            if (player.isOnline()) {
                                moves.add(player.setInstance(newInstance, player.getPosition()));
                            }
                        }

                        CompletableFuture.allOf(moves.toArray(new CompletableFuture[0]))
                                .whenComplete((v, moveErr) -> MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                                    if (oldInstance.getPlayers().isEmpty()) {
                                        MinecraftServer.getInstanceManager().unregisterInstance(oldInstance);
                                    }
                                }));

                        this.swapping = false;
                        long elapsedMs = System.currentTimeMillis() - startMs;
                        LOGGER.info("[SeasonalMap] Switched lobby to season {} (dim={}, {} players moved) in {}ms",
                                target.name(), targetDim.key().asString(), moves.size(), elapsedMs);

                        if (initiator != null) {
                            Language lang = AulaLang.lang(initiator);
                            initiator.sendMessage(AulaLang.mm(lang,
                                    "<green>Kausikartta ja tunnelma vaihdettu:</green> <yellow>"
                                            + target.getDisplayName(lang) + "</yellow> <gray>(" + targetDim.key().asString()
                                            + ", " + elapsedMs + "ms)</gray>",
                                    "<green>Seasonal map and atmosphere switched:</green> <yellow>"
                                            + target.getDisplayName(lang) + "</yellow> <gray>(" + targetDim.key().asString()
                                            + ", " + elapsedMs + "ms)</gray>"));
                        }
                    } finally {
                        swapRelightDone.complete(null);
                    }
                }));
    }

    private void swapChunksInPlace(
            Season target,
            @Nullable Path templateRoot,
            ChunkLoader newLoader,
            InstanceContainer currentInstance,
            @Nullable CommandSender initiator
    ) {
        final int gen = swapGeneration.incrementAndGet();
        this.swapping = true;
        final long startMs = System.currentTimeMillis();

        if (initiator != null) {
            Language lang = AulaLang.lang(initiator);
            initiator.sendMessage(AulaLang.mm(lang,
                    "<aqua>Päivitetään kausikarttaa:</aqua> <yellow>"
                            + target.getDisplayName(lang) + "</yellow> <gray>(" + getTemplateFolderName(target) + ")...</gray>",
                    "<aqua>Updating seasonal map:</aqua> <yellow>"
                            + target.getDisplayName(lang) + "</yellow> <gray>(" + getTemplateFolderName(target) + ")...</gray>"));
        }

        currentInstance.setChunkLoader(newLoader);
        Collection<Chunk> loadedChunks = new ArrayList<>(currentInstance.getChunks());

        record LoadedTemplateChunk(Chunk liveChunk, @Nullable Chunk templateChunk) {
        }

        CompletableFuture.supplyAsync(() -> {
            List<LoadedTemplateChunk> loaded = new ArrayList<>(loadedChunks.size());
            for (Chunk liveChunk : loadedChunks) {
                if (swapGeneration.get() != gen) {
                    return loaded;
                }
                Chunk tpl = null;
                try {
                    tpl = newLoader.loadChunk(currentInstance, liveChunk.getChunkX(), liveChunk.getChunkZ());
                } catch (Exception ex) {
                    LOGGER.warn("[SeasonalMap] Failed reading template chunk ({}, {}): {}",
                            liveChunk.getChunkX(), liveChunk.getChunkZ(), ex.getMessage());
                }
                loaded.add(new LoadedTemplateChunk(liveChunk, tpl));
            }
            return loaded;
        }).whenComplete((batch, error) -> MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
            if (swapGeneration.get() != gen) {
                this.swapping = false;
                return;
            }
            if (error != null || batch == null) {
                this.swapping = false;
                LOGGER.error("[SeasonalMap] Async seasonal chunk load failed", error);
                if (initiator != null) {
                    initiator.sendMessage(AulaLang.mm(initiator,
                            "<red>Kausikartan päivitys epäonnistui!</red>",
                            "<red>Failed to update seasonal map!</red>"));
                }
                return;
            }

            List<Chunk> modified = new ArrayList<>();
            int minY = currentInstance.getCachedDimensionType().minY();
            int height = currentInstance.getCachedDimensionType().height();
            int maxY = minY + height;

            for (LoadedTemplateChunk item : batch) {
                Chunk live = item.liveChunk();
                if (!live.isLoaded()) {
                    continue;
                }
                if (applyTemplateToChunk(live, item.templateChunk(), minY, maxY)) {
                    modified.add(live);
                }
            }

            if (!modified.isEmpty()) {
                List<Chunk> relit = LightingChunk.relight(currentInstance, modified);
                for (Chunk chunk : relit) {
                    chunk.sendChunk();
                }
                for (Chunk chunk : modified) {
                    chunk.sendChunk();
                }
            }

            // Reload world entities & map art for the resynced season
            WorldEntityLoader prevLoader = this.activeEntityLoader;
            if (prevLoader != null) {
                prevLoader.detach(currentInstance);
            }
            WorldEntityLoader.clearWorldEntities(currentInstance);
            if (templateRoot != null) {
                WorldEntityLoader refreshedLoader = new WorldEntityLoader(templateRoot);
                refreshedLoader.attach(currentInstance);
                this.activeEntityLoader = refreshedLoader;
                for (Player p : currentInstance.getPlayers()) {
                    refreshedLoader.sendMapsTo(p);
                }
            } else {
                this.activeEntityLoader = null;
            }

            this.activeSeason = target;
            this.config.appliedSeason = target.name();
            saveConfig();
            this.swapping = false;

            long elapsedMs = System.currentTimeMillis() - startMs;
            LOGGER.info("[SeasonalMap] Hot-swapped {} in {}ms ({} / {} loaded chunks updated)",
                    target.name(), elapsedMs, modified.size(), batch.size());

            if (initiator != null) {
                Language lang = AulaLang.lang(initiator);
                initiator.sendMessage(AulaLang.mm(lang,
                        "<green>Kausikartta päivitetty:</green> <yellow>"
                                + target.getDisplayName(lang) + "</yellow> <gray>(" + modified.size()
                                + " chunkkia päivitetty, " + elapsedMs + "ms)</gray>",
                        "<green>Seasonal map updated:</green> <yellow>"
                                + target.getDisplayName(lang) + "</yellow> <gray>(" + modified.size()
                                + " chunks updated, " + elapsedMs + "ms)</gray>"));
            }
        }));
    }

    private static boolean applyTemplateToChunk(Chunk live, @Nullable Chunk template, int minY, int maxY) {
        boolean changed = false;
        List<Section> liveSections = live.getSections();
        List<Section> tplSections = template != null ? template.getSections() : List.of();
        int sectionCount = liveSections.size();

        for (int s = 0; s < sectionCount; s++) {
            int sectionMinY = minY + (s * 16);
            Section liveSec = liveSections.get(s);
            Section tplSec = s < tplSections.size() ? tplSections.get(s) : null;

            boolean liveEmpty = liveSec.blockPalette().count() == 0;
            boolean tplEmpty = tplSec == null || tplSec.blockPalette().count() == 0;

            if (!liveEmpty || !tplEmpty) {
                for (int y = sectionMinY; y < Math.min(maxY, sectionMinY + 16); y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            Block newBlock = template != null ? template.getBlock(x, y, z) : Block.AIR;
                            Block oldBlock = live.getBlock(x, y, z);
                            if (!oldBlock.equals(newBlock)) {
                                live.setBlock(x, y, z, newBlock);
                                changed = true;
                            }
                        }
                    }
                }
            }

            if (template != null) {
                for (int y = sectionMinY; y < Math.min(maxY, sectionMinY + 16); y += 4) {
                    for (int z = 0; z < 16; z += 4) {
                        for (int x = 0; x < 16; x += 4) {
                            var newBiome = template.getBiome(x, y, z);
                            var oldBiome = live.getBiome(x, y, z);
                            if (!oldBiome.equals(newBiome)) {
                                live.setBiome(x, y, z, newBiome);
                                changed = true;
                            }
                        }
                    }
                }
            }
        }
        return changed;
    }

    // --- Path, Polar & Anvil Helpers ---

    /**
     * Resolves a world directory, transparently unwrapping accidentally double-nested folders
     * (e.g. {@code world_regular/world_regular/dimensions/...}).
     */
    public static @Nullable Path resolveWorldRoot(@Nullable Path folder) {
        if (folder == null || !Files.isDirectory(folder)) {
            return null;
        }
        if (hasWorldContent(folder)) {
            return folder;
        }
        Path fileName = folder.getFileName();
        if (fileName != null) {
            Path nested = folder.resolve(fileName);
            if (Files.isDirectory(nested) && hasWorldContent(nested)) {
                LOGGER.info("[SeasonalMap] Detected nested world folder {}; using inner directory {}", folder, nested);
                return nested;
            }
        }
        return null;
    }

    private static boolean hasWorldContent(Path folder) {
        return hasAnvilRegions(folder)
                || Files.isRegularFile(folder.resolve("world.polar"))
                || Files.isDirectory(folder.resolve("datapacks"))
                || Files.isDirectory(folder.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("entities"))
                || Files.isDirectory(folder.resolve("entities"));
    }

    private static boolean hasAnvilRegions(Path worldRoot) {
        return Files.isDirectory(worldRoot.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region"))
                || Files.isDirectory(worldRoot.resolve("region"));
    }

    private static @Nullable Path resolveAnvilRegionParent(@Nullable Path worldRoot) {
        if (worldRoot == null || !Files.isDirectory(worldRoot)) {
            return null;
        }
        Path modernOverworld = worldRoot.resolve("dimensions").resolve("minecraft").resolve("overworld");
        if (Files.isDirectory(modernOverworld.resolve("region"))) {
            return modernOverworld;
        }
        if (Files.isDirectory(worldRoot.resolve("region"))) {
            return worldRoot;
        }
        return null;
    }

    private static @Nullable WorldSource resolveWorldSource(@Nullable Path configuredPath) {
        if (configuredPath == null) {
            return null;
        }
        Path fileName = configuredPath.getFileName();
        if (fileName == null) {
            return null;
        }
        String nameStr = fileName.toString();
        if (nameStr.toLowerCase(Locale.ROOT).endsWith(".polar")) {
            if (!Files.isRegularFile(configuredPath)) {
                return null;
            }
            String baseName = nameStr.substring(0, nameStr.length() - ".polar".length());
            Path companionRoot = !baseName.isBlank()
                    ? resolveWorldRoot(configuredPath.resolveSibling(baseName))
                    : null;
            return new WorldSource(configuredPath, companionRoot, resolveAnvilRegionParent(companionRoot));
        }

        Path worldRoot = resolveWorldRoot(configuredPath);
        Path anvilDir = resolveAnvilRegionParent(worldRoot);
        Path siblingPolar = configuredPath.resolveSibling(nameStr + ".polar");
        Path innerPolar = worldRoot != null ? worldRoot.resolve("world.polar") : null;

        Path polarFile;
        if (Files.isRegularFile(siblingPolar)) {
            polarFile = siblingPolar;
        } else if (innerPolar != null && Files.isRegularFile(innerPolar)) {
            polarFile = innerPolar;
        } else {
            polarFile = siblingPolar;
        }

        WorldSource source = new WorldSource(polarFile, worldRoot, anvilDir);
        return source.isLoadable() ? source : null;
    }

    private static boolean canReusePreloadedPolar(@Nullable PreloadedWorldData preloaded, WorldSource source) {
        return preloaded != null && preloaded.polarFile().equals(source.polarFile());
    }

    private static @Nullable PolarWorld readPolarWorldQuietly(Path polarFile) {
        try {
            return PolarReader.read(Files.readAllBytes(polarFile));
        } catch (Exception ex) {
            LOGGER.warn("[SeasonalMap] Failed preloading Polar file {}: {}", polarFile, ex.getMessage());
            return null;
        }
    }

    private @Nullable ChunkLoader loadChunkLoader(
            WorldSource source,
            RegistryKey<DimensionType> dimKey,
            @Nullable PolarWorld preloadedPolar
    ) {
        if (preloadedPolar != null) {
            return preparePolarLoader(new PolarLoader(preloadedPolar), dimKey);
        }
        Path anvilFallback = source.anvilDir() != null
                ? source.anvilDir()
                : (source.worldRoot() != null ? source.worldRoot() : serverRoot);
        try {
            ChunkLoader loader = PolarWorldHelper.loadPolarOrAnvil(source.polarFile(), anvilFallback, true);
            if (loader instanceof PolarLoader polarLoader) {
                return preparePolarLoader(polarLoader, dimKey);
            }
            return loader;
        } catch (IOException ex) {
            LOGGER.error("[SeasonalMap] Failed loading Polar/Anvil world '{}' (anvil='{}'): {}",
                    source.polarFile(), anvilFallback, ex.getMessage(), ex);
            return createFallbackAnvilLoader(source.worldRoot());
        }
    }

    /**
     * Aligns an in-memory {@link PolarWorld}'s vertical section slice to the target {@link DimensionType}'s
     * {@code minY}/{@code height} (e.g. converting standard Overworld {@code [-4..19]} sections to Aula's
     * custom {@code min_y=0, height=192} {@code [0..11]} slice without shifting block heights) and enables
     * parallel chunk loading on the resulting {@link PolarLoader}.
     */
    private static PolarLoader preparePolarLoader(PolarLoader loader, RegistryKey<DimensionType> dimKey) {
        PolarWorld world = loader.world();
        DimensionType dim = MinecraftServer.getDimensionTypeRegistry().get(dimKey);
        if (dim != null) {
            int targetMinSection = dim.minY() >> 4;
            int targetMaxSection = ((dim.minY() + dim.height()) >> 4) - 1;
            if (world.minSection() != targetMinSection || world.maxSection() != targetMaxSection) {
                PolarWorld aligned = alignPolarWorldSections(world, targetMinSection, targetMaxSection);
                LOGGER.info("[SeasonalMap] Aligned Polar sections [{}..{}] -> [{}..{}] for dimension {}",
                        world.minSection(), world.maxSection(), targetMinSection, targetMaxSection, dimKey.key().asString());
                loader = new PolarLoader(aligned);
            }
        }
        loader.setParallel(true);
        return loader;
    }

    private static PolarWorld alignPolarWorldSections(PolarWorld src, int targetMinSection, int targetMaxSection) {
        int srcMinSection = src.minSection();
        int dstSectionCount = targetMaxSection - targetMinSection + 1;
        int targetMinY = targetMinSection << 4;
        int targetMaxY = (targetMaxSection + 1) << 4;

        List<PolarChunk> alignedChunks = new ArrayList<>(src.chunks().size());
        for (PolarChunk chunk : src.chunks()) {
            PolarSection[] srcSections = chunk.sections();
            PolarSection[] dstSections = new PolarSection[dstSectionCount];
            for (int i = 0; i < dstSectionCount; i++) {
                int sectionY = targetMinSection + i;
                int srcIdx = sectionY - srcMinSection;
                dstSections[i] = (srcSections != null && srcIdx >= 0 && srcIdx < srcSections.length && srcSections[srcIdx] != null)
                        ? srcSections[srcIdx]
                        : new PolarSection();
            }

            List<PolarChunk.BlockEntity> srcBlockEntities = chunk.blockEntities();
            List<PolarChunk.BlockEntity> dstBlockEntities;
            if (srcBlockEntities == null || srcBlockEntities.isEmpty()) {
                dstBlockEntities = List.of();
            } else {
                dstBlockEntities = new ArrayList<>(srcBlockEntities.size());
                for (PolarChunk.BlockEntity be : srcBlockEntities) {
                    if (be.y() >= targetMinY && be.y() < targetMaxY) {
                        dstBlockEntities.add(be);
                    }
                }
            }

            alignedChunks.add(new PolarChunk(
                    chunk.x(),
                    chunk.z(),
                    dstSections,
                    dstBlockEntities,
                    chunk.heightmaps(),
                    chunk.userData()
            ));
        }

        return new PolarWorld(
                src.version(),
                src.dataVersion(),
                src.compression(),
                (byte) targetMinSection,
                (byte) targetMaxSection,
                src.userData(),
                alignedChunks
        );
    }

    @SuppressWarnings("removal")
    private static @Nullable AnvilLoader createFallbackAnvilLoader(@Nullable Path worldRoot) {
        if (worldRoot == null || !Files.isDirectory(worldRoot)) {
            return null;
        }
        Path modernRegion = worldRoot.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region");
        if (Files.isDirectory(modernRegion)) {
            return new AnvilLoader(worldRoot, OVERWORLD_KEY);
        }
        if (Files.isDirectory(worldRoot.resolve("region"))) {
            return new AnvilLoader(worldRoot);
        }
        return null;
    }

    private void loadConfig() {
        try {
            if (configFile.getParent() != null) {
                Files.createDirectories(configFile.getParent());
            }
            if (Files.exists(configFile)) {
                String json = Files.readString(configFile, StandardCharsets.UTF_8);
                SeasonConfig loaded = gson.fromJson(json, SeasonConfig.class);
                if (loaded != null) {
                    this.config = loaded;
                }
            } else {
                saveConfig();
            }
        } catch (IOException ex) {
            LOGGER.warn("[SeasonalMap] Failed to load {}: {}", configFile, ex.getMessage());
        }
    }

    private void saveConfig() {
        try {
            if (configFile.getParent() != null) {
                Files.createDirectories(configFile.getParent());
            }
            Files.writeString(configFile, gson.toJson(config), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.warn("[SeasonalMap] Failed to save {}: {}", configFile, ex.getMessage());
        }
    }

    private static MonthDay parseMonthDay(String value, MonthDay fallback) {
        if (value == null || !value.contains("-")) {
            return fallback;
        }
        try {
            String[] parts = value.trim().split("-");
            return MonthDay.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        } catch (Exception ignored) {
            return fallback;
        }
    }
}
