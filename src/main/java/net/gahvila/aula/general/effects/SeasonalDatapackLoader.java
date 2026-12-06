package net.gahvila.aula.general.effects;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.gahvila.aula.general.effects.SeasonalMapManager.Season;
import net.kyori.adventure.key.Key;
import net.minestom.server.MinecraftServer;
import net.minestom.server.codec.Result;
import net.minestom.server.codec.Transcoder;
import net.minestom.server.registry.DynamicRegistry;
import net.minestom.server.registry.HolderSet;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.registry.RegistryTag;
import net.minestom.server.registry.RegistryTranscoder;
import net.minestom.server.world.DimensionType;
import net.minestom.server.world.clock.WorldClock;
import net.minestom.server.world.timeline.Timeline;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Loads custom Minecraft 26.3 atmosphere datapacks (such as {@code datapacks/gahvila_lobby_atmosphere.zip})
 * from each seasonal world folder and registers per-season {@link WorldClock}, {@link Timeline}, and
 * {@link DimensionType} entries into Minestom's dynamic registries before instances are created.
 *
 * <p>Because Minestom automatically transmits all custom registry entries to clients during the
 * Configuration phase, every client receives each season's exact {@code min_y}/{@code height},
 * visual environment attributes (sky, fog, cloud, ambient light, block light tint), custom
 * {@code day} timeline, and {@code gahvila:aurora} timeline without needing unsafe vanilla overrides.</p>
 */
public final class SeasonalDatapackLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger(SeasonalDatapackLoader.class);

    public static final Key AURORA_CLOCK_KEY = Key.key("gahvila", "aurora");

    private static final String PATH_DIM_OVERWORLD = "data/minecraft/dimension_type/overworld.json";
    private static final String PATH_TIMELINE_DAY = "data/minecraft/timeline/day.json";
    private static final String PATH_TIMELINE_AURORA = "data/gahvila/timeline/aurora.json";
    private static final String PATH_TAG_IN_OVERWORLD = "data/minecraft/tags/timeline/in_overworld.json";

    public record LoadedAtmosphere(
            RegistryKey<WorldClock> auroraClockKey,
            Map<Season, RegistryKey<DimensionType>> dimensionTypesBySeason,
            Set<Season> seasonsWithDatapack
    ) {
        public RegistryKey<DimensionType> dimensionTypeFor(@Nullable Season season) {
            if (season != null) {
                RegistryKey<DimensionType> key = dimensionTypesBySeason.get(season);
                if (key != null) {
                    return key;
                }
            }
            return dimensionTypesBySeason.values().stream().findFirst().orElse(DimensionType.OVERWORLD);
        }

        public boolean hasCustomDatapack(Season season) {
            return seasonsWithDatapack.contains(season);
        }
    }

    private SeasonalDatapackLoader() {
    }

    /**
     * Registers {@code gahvila:aurora} clock and decodes all available seasonal atmosphere datapacks.
     * Must be called AFTER {@code MinecraftServer.init(...)} and BEFORE creating any {@code InstanceContainer}.
     */
    public static LoadedAtmosphere loadAll(
            Map<Season, @Nullable Path> seasonWorldRoots,
            @Nullable Path fallbackWorldRoot,
            @Nullable Path fallbackAuroraTimelineJson
    ) {
        // 1. Register the custom 'gahvila:aurora' WorldClock (shared across all seasons)
        DynamicRegistry<WorldClock> clockRegistry = MinecraftServer.getWorldClockRegistry();
        RegistryKey<WorldClock> auroraClockKey = clockRegistry.getKey(AURORA_CLOCK_KEY);
        if (auroraClockKey == null) {
            auroraClockKey = clockRegistry.register(AURORA_CLOCK_KEY, WorldClock.create());
            LOGGER.info("[Datapack] Registered custom WorldClock '{}'", AURORA_CLOCK_KEY.asString());
        }

        RegistryTranscoder<JsonElement> transcoder = new RegistryTranscoder<>(Transcoder.JSON, MinecraftServer.process());
        DynamicRegistry<Timeline> timelineRegistry = MinecraftServer.getTimelineRegistry();
        DynamicRegistry<DimensionType> dimensionRegistry = MinecraftServer.getDimensionTypeRegistry();

        Map<Season, RegistryKey<DimensionType>> dimTypes = new EnumMap<>(Season.class);
        Set<Season> loadedSeasons = EnumSet.noneOf(Season.class);

        // 2. Load each season's datapack from <seasonWorldRoot>/datapacks/
        for (Season season : Season.values()) {
            Path worldRoot = seasonWorldRoots.get(season);
            if (worldRoot == null) {
                continue;
            }
            DatapackSource pack = findAtmosphereDatapack(worldRoot);
            if (pack == null) {
                continue;
            }
            RegistryKey<DimensionType> registeredDim = registerFromDatapack(
                    season.name().toLowerCase(Locale.ROOT),
                    pack,
                    transcoder,
                    timelineRegistry,
                    dimensionRegistry
            );
            if (registeredDim != null) {
                dimTypes.put(season, registeredDim);
                loadedSeasons.add(season);
            }
        }

        // 3. If no seasonal datapack was found, try fallback world datapack or standalone aurora_timeline.json
        RegistryKey<DimensionType> fallbackDim = null;
        if (dimTypes.isEmpty() && fallbackWorldRoot != null) {
            DatapackSource pack = findAtmosphereDatapack(fallbackWorldRoot);
            if (pack != null) {
                fallbackDim = registerFromDatapack("default", pack, transcoder, timelineRegistry, dimensionRegistry);
            }
        }

        if (dimTypes.isEmpty() && fallbackDim == null
                && fallbackAuroraTimelineJson != null && Files.isRegularFile(fallbackAuroraTimelineJson)) {
            try {
                String json = Files.readString(fallbackAuroraTimelineJson, StandardCharsets.UTF_8);
                RegistryKey<Timeline> auroraTl = decodeAndRegisterTimeline(
                        Key.key("gahvila", "aurora"), json, transcoder, timelineRegistry);
                if (auroraTl != null) {
                    DimensionType base = dimensionRegistry.get(DimensionType.OVERWORLD);
                    if (base != null) {
                        List<RegistryKey<Timeline>> combined = collectBaseOverworldTimelines(timelineRegistry, null, auroraTl);
                        DimensionType custom = DimensionType.builder(base)
                                .timelines(HolderSet.direct(combined))
                                .build();
                        fallbackDim = dimensionRegistry.register(Key.key("gahvila", "lobby_default"), custom);
                        LOGGER.info("[Datapack] Loaded standalone aurora timeline from {} into gahvila:lobby_default",
                                fallbackAuroraTimelineJson);
                    }
                }
            } catch (Exception ex) {
                LOGGER.warn("[Datapack] Failed reading fallback aurora timeline {}: {}",
                        fallbackAuroraTimelineJson, ex.getMessage());
            }
        }

        // 4. Fill any missing season entries with a valid fallback DimensionType
        RegistryKey<DimensionType> defaultFill = fallbackDim != null
                ? fallbackDim
                : dimTypes.values().stream().findFirst().orElse(DimensionType.OVERWORLD);
        for (Season season : Season.values()) {
            dimTypes.putIfAbsent(season, defaultFill);
        }

        return new LoadedAtmosphere(auroraClockKey, Map.copyOf(dimTypes), Set.copyOf(loadedSeasons));
    }

    private static @Nullable RegistryKey<DimensionType> registerFromDatapack(
            String suffix,
            DatapackSource pack,
            RegistryTranscoder<JsonElement> transcoder,
            DynamicRegistry<Timeline> timelineRegistry,
            DynamicRegistry<DimensionType> dimensionRegistry
    ) {
        try {
            RegistryKey<Timeline> customDayKey = null;
            String dayJson = pack.readText(PATH_TIMELINE_DAY);
            if (dayJson != null) {
                customDayKey = decodeAndRegisterTimeline(
                        Key.key("gahvila", "day_" + suffix), dayJson, transcoder, timelineRegistry);
            }

            RegistryKey<Timeline> customAuroraKey = null;
            String auroraJson = pack.readText(PATH_TIMELINE_AURORA);
            if (auroraJson != null) {
                customAuroraKey = decodeAndRegisterTimeline(
                        Key.key("gahvila", "aurora_" + suffix), auroraJson, transcoder, timelineRegistry);
            }

            String tagJson = pack.readText(PATH_TAG_IN_OVERWORLD);
            List<RegistryKey<Timeline>> resolvedTimelines = resolveOverworldTimelines(
                    tagJson, timelineRegistry, customDayKey, customAuroraKey);

            String dimJson = pack.readText(PATH_DIM_OVERWORLD);
            DimensionType baseDim;
            if (dimJson != null) {
                JsonElement element = JsonParser.parseString(dimJson);
                Result<DimensionType> decoded = DimensionType.REGISTRY_CODEC.decode(transcoder, element);
                if (decoded instanceof Result.Ok<DimensionType>(DimensionType dim)) {
                    baseDim = dim;
                } else if (decoded instanceof Result.Error<DimensionType>(String err)) {
                    LOGGER.warn("[Datapack] Failed to decode {} in {}: {}", PATH_DIM_OVERWORLD, pack.label(), err);
                    baseDim = dimensionRegistry.get(DimensionType.OVERWORLD);
                } else {
                    baseDim = dimensionRegistry.get(DimensionType.OVERWORLD);
                }
            } else {
                baseDim = dimensionRegistry.get(DimensionType.OVERWORLD);
            }

            if (baseDim == null) {
                return null;
            }

            DimensionType finalDim = DimensionType.builder(baseDim)
                    .timelines(HolderSet.direct(resolvedTimelines))
                    .build();

            Key dimKey = Key.key("gahvila", "lobby_" + suffix);
            RegistryKey<DimensionType> registered = dimensionRegistry.register(dimKey, finalDim);
            LOGGER.info("[Datapack] Registered {} from {} (minY={}, height={}, timelines={})",
                    dimKey.asString(), pack.label(), finalDim.minY(), finalDim.height(), resolvedTimelines.size());
            return registered;
        } catch (Exception ex) {
            LOGGER.warn("[Datapack] Error loading atmosphere datapack {}: {}", pack.label(), ex.getMessage(), ex);
            return null;
        }
    }

    private static @Nullable RegistryKey<Timeline> decodeAndRegisterTimeline(
            Key key,
            String json,
            RegistryTranscoder<JsonElement> transcoder,
            DynamicRegistry<Timeline> timelineRegistry
    ) {
        JsonElement element = JsonParser.parseString(json);
        Result<Timeline> decoded = Timeline.REGISTRY_CODEC.decode(transcoder, element);
        if (decoded instanceof Result.Ok<Timeline>(Timeline timeline)) {
            return timelineRegistry.register(key, timeline);
        } else if (decoded instanceof Result.Error<Timeline>(String message)) {
            LOGGER.warn("[Datapack] Failed to decode timeline {}: {}", key.asString(), message);
        }
        return null;
    }

    private static List<RegistryKey<Timeline>> resolveOverworldTimelines(
            @Nullable String tagJson,
            DynamicRegistry<Timeline> timelineRegistry,
            @Nullable RegistryKey<Timeline> customDayKey,
            @Nullable RegistryKey<Timeline> customAuroraKey
    ) {
        if (tagJson == null) {
            return collectBaseOverworldTimelines(timelineRegistry, customDayKey, customAuroraKey);
        }
        LinkedHashSet<RegistryKey<Timeline>> resolved = new LinkedHashSet<>();
        try {
            JsonObject obj = JsonParser.parseString(tagJson).getAsJsonObject();
            JsonArray values = obj.getAsJsonArray("values");
            if (values != null) {
                for (JsonElement el : values) {
                    if (!el.isJsonPrimitive()) continue;
                    String entry = el.getAsString().trim();
                    if (entry.startsWith("#")) {
                        Key tagKey = Key.key(entry.substring(1));
                        RegistryTag<Timeline> tag = timelineRegistry.getTag(tagKey);
                        if (tag != null) {
                            for (RegistryKey<Timeline> k : tag) {
                                resolved.add(substituteTimelineKey(k, customDayKey, customAuroraKey));
                            }
                        }
                    } else {
                        Key rawKey = Key.key(entry);
                        if (rawKey.equals(Key.key("minecraft", "day")) && customDayKey != null) {
                            resolved.add(customDayKey);
                        } else if (rawKey.equals(Key.key("gahvila", "aurora")) && customAuroraKey != null) {
                            resolved.add(customAuroraKey);
                        } else {
                            RegistryKey<Timeline> existing = timelineRegistry.getKey(rawKey);
                            if (existing != null) {
                                resolved.add(existing);
                            }
                        }
                    }
                }
            }
        } catch (Exception ex) {
            LOGGER.warn("[Datapack] Failed parsing {}: {}", PATH_TAG_IN_OVERWORLD, ex.getMessage());
            return collectBaseOverworldTimelines(timelineRegistry, customDayKey, customAuroraKey);
        }
        if (customAuroraKey != null) {
            resolved.add(customAuroraKey);
        }
        return new ArrayList<>(resolved);
    }

    private static List<RegistryKey<Timeline>> collectBaseOverworldTimelines(
            DynamicRegistry<Timeline> timelineRegistry,
            @Nullable RegistryKey<Timeline> customDayKey,
            @Nullable RegistryKey<Timeline> customAuroraKey
    ) {
        LinkedHashSet<RegistryKey<Timeline>> resolved = new LinkedHashSet<>();
        RegistryTag<Timeline> baseTag = timelineRegistry.getTag(Key.key("minecraft", "in_overworld"));
        if (baseTag != null) {
            for (RegistryKey<Timeline> k : baseTag) {
                resolved.add(substituteTimelineKey(k, customDayKey, customAuroraKey));
            }
        }
        if (customDayKey != null) {
            resolved.add(customDayKey);
        }
        if (customAuroraKey != null) {
            resolved.add(customAuroraKey);
        }
        return new ArrayList<>(resolved);
    }

    private static RegistryKey<Timeline> substituteTimelineKey(
            RegistryKey<Timeline> key,
            @Nullable RegistryKey<Timeline> customDayKey,
            @Nullable RegistryKey<Timeline> customAuroraKey
    ) {
        if (customDayKey != null && key.key().equals(Key.key("minecraft", "day"))) {
            return customDayKey;
        }
        if (customAuroraKey != null && key.key().equals(Key.key("gahvila", "aurora"))) {
            return customAuroraKey;
        }
        return key;
    }

    // --- Datapack Discovery (ZIP or Directory) ---

    private static @Nullable DatapackSource findAtmosphereDatapack(Path worldRoot) {
        Path datapacksDir = worldRoot.resolve("datapacks");
        if (!Files.isDirectory(datapacksDir)) {
            return null;
        }

        // 1. Prefer gahvila_lobby_atmosphere.zip or directory if present
        Path preferredZip = datapacksDir.resolve("gahvila_lobby_atmosphere.zip");
        if (Files.isRegularFile(preferredZip)) {
            DatapackSource src = new ZipDatapackSource(preferredZip);
            if (src.hasAtmosphereContent()) {
                return src;
            }
        }
        Path preferredDir = datapacksDir.resolve("gahvila_lobby_atmosphere");
        if (Files.isDirectory(preferredDir)) {
            DatapackSource src = new DirDatapackSource(preferredDir);
            if (src.hasAtmosphereContent()) {
                return src;
            }
        }

        // 2. Otherwise scan all zips / subdirectories in datapacks/
        try (Stream<Path> stream = Files.list(datapacksDir)) {
            List<Path> candidates = stream.sorted().toList();
            for (Path candidate : candidates) {
                DatapackSource src = null;
                if (Files.isRegularFile(candidate) && candidate.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip")) {
                    src = new ZipDatapackSource(candidate);
                } else if (Files.isDirectory(candidate)) {
                    src = new DirDatapackSource(candidate);
                }
                if (src != null && src.hasAtmosphereContent()) {
                    return src;
                }
            }
        } catch (IOException ex) {
            LOGGER.warn("[Datapack] Failed scanning {}: {}", datapacksDir, ex.getMessage());
        }
        return null;
    }

    private interface DatapackSource {
        String label();

        @Nullable String readText(String relativePath) throws IOException;

        default boolean hasAtmosphereContent() {
            try {
                return readText(PATH_DIM_OVERWORLD) != null
                        || readText(PATH_TIMELINE_AURORA) != null
                        || readText(PATH_TIMELINE_DAY) != null;
            } catch (IOException ignored) {
                return false;
            }
        }
    }

    private record ZipDatapackSource(Path zipPath) implements DatapackSource {
        @Override
        public String label() {
            return zipPath.toString();
        }

        @Override
        public @Nullable String readText(String relativePath) throws IOException {
            try (ZipFile zip = new ZipFile(zipPath.toFile())) {
                ZipEntry entry = zip.getEntry(relativePath);
                if (entry == null || entry.isDirectory()) {
                    return null;
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
    }

    private record DirDatapackSource(Path dirPath) implements DatapackSource {
        @Override
        public String label() {
            return dirPath.toString();
        }

        @Override
        public @Nullable String readText(String relativePath) throws IOException {
            Path target = dirPath.resolve(relativePath);
            if (!Files.isRegularFile(target)) {
                return null;
            }
            return Files.readString(target, StandardCharsets.UTF_8);
        }
    }
}
