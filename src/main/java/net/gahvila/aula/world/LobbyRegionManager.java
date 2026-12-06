package net.gahvila.aula.world;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.potion.Potion;
import net.minestom.server.potion.PotionEffect;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight JSON-backed drop-in replacement for WorldGuard lobby regions ({@code data/regions.json}).
 *
 * <p>Supports cuboid regions with priority-based flag resolution ({@code pvp}, {@code invincible},
 * {@code use}, {@code interact}, {@code sit}, {@code exitAllowed}, {@code fallDamage},
 * {@code denyMessage}, and region-scoped ambient potion {@code effects}).</p>
 */
public final class LobbyRegionManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(LobbyRegionManager.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private final Path regionsFile;
    private volatile List<Region> regions = List.of();
    private volatile List<Region> effectRegions = List.of();
    private volatile Map<String, Region> regionsById = Map.of();
    private final Map<UUID, Set<PotionEffect>> appliedRegionEffects = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastEffectBlockKey = new ConcurrentHashMap<>();

    public LobbyRegionManager(Path dataFolder) {
        this.regionsFile = dataFolder.resolve("regions.json");
    }

    public Path getRegionsFile() {
        return regionsFile;
    }

    public void load() {
        try {
            if (regionsFile.getParent() != null) {
                Files.createDirectories(regionsFile.getParent());
            }
            RegionsConfig loaded;
            if (Files.notExists(regionsFile)) {
                loaded = createDefaultRegionsConfig();
                Files.writeString(regionsFile, GSON.toJson(loaded), StandardCharsets.UTF_8);
                LOGGER.info("[Regions] Created default {} with {} regions.", regionsFile, loaded.regions.size());
            } else {
                String json = Files.readString(regionsFile, StandardCharsets.UTF_8);
                loaded = GSON.fromJson(json, RegionsConfig.class);
                if (loaded == null || loaded.regions == null) {
                    loaded = createDefaultRegionsConfig();
                }
            }

            List<Region> sorted = new ArrayList<>();
            List<Region> withEffects = new ArrayList<>();
            Map<String, Region> byId = new LinkedHashMap<>();
            for (Region r : loaded.regions) {
                if (r == null || r.id == null || r.id.isBlank() || r.min == null || r.max == null) {
                    continue;
                }
                if (r.flags == null) {
                    r.flags = new RegionFlags();
                }
                r.normalizeBounds();
                if (r.flags.effects != null && !r.flags.effects.isEmpty()) {
                    boolean anyValid = false;
                    for (EffectSpec spec : r.flags.effects) {
                        if (spec != null && spec.effect != null && !spec.effect.isBlank()) {
                            spec.resolvedEffect = PotionEffect.fromKey(spec.effect);
                            if (spec.resolvedEffect != null) {
                                anyValid = true;
                            }
                        }
                    }
                    if (anyValid) {
                        withEffects.add(r);
                    }
                }
                sorted.add(r);
                byId.put(r.id.toLowerCase(Locale.ROOT), r);
            }
            // Highest priority first for WorldGuard-compatible flag precedence
            Comparator<Region> precedence = Comparator.comparingInt((Region r) -> r.priority).reversed().thenComparing(r -> r.id);
            sorted.sort(precedence);
            withEffects.sort(precedence);

            this.regions = List.copyOf(sorted);
            this.effectRegions = List.copyOf(withEffects);
            this.regionsById = Collections.unmodifiableMap(byId);
            this.lastEffectBlockKey.clear();
            LOGGER.info("[Regions] Loaded {} regions from {}", this.regions.size(), regionsFile);
        } catch (IOException ex) {
            LOGGER.error("[Regions] Failed loading {}: {}", regionsFile, ex.getMessage());
        }
    }

    public List<Region> getRegions() {
        return regions;
    }

    public @Nullable Region getRegion(String id) {
        return id != null ? regionsById.get(id.toLowerCase(Locale.ROOT)) : null;
    }

    public boolean hasRegion(String id) {
        return getRegion(id) != null;
    }

    public boolean isInRegion(@Nullable Point point, String regionId) {
        if (point == null) return false;
        Region region = getRegion(regionId);
        return region != null && region.containsBlock(point.blockX(), point.blockY(), point.blockZ());
    }

    public boolean isInRegion(@Nullable Player player, String regionId) {
        return player != null && isInRegion(player.getPosition(), regionId);
    }

    public List<Region> getRegionsAt(Point point) {
        int bx = point.blockX();
        int by = point.blockY();
        int bz = point.blockZ();
        List<Region> matches = new ArrayList<>();
        for (Region r : regions) {
            if (r.containsBlock(bx, by, bz)) {
                matches.add(r);
            }
        }
        return matches;
    }

    public boolean isInvincible(Point point) {
        Boolean val = resolveFlag(point, f -> f.invincible);
        return Boolean.TRUE.equals(val);
    }

    public boolean isPvpAllowed(Point point) {
        if (isInvincible(point)) {
            return false;
        }
        Boolean val = resolveFlag(point, f -> f.pvp);
        return Boolean.TRUE.equals(val);
    }

    public boolean isUseAllowed(Point point) {
        Boolean val = resolveFlag(point, f -> f.use);
        return Boolean.TRUE.equals(val);
    }

    public boolean isInteractAllowed(Point point) {
        Boolean val = resolveFlag(point, f -> f.interact);
        return Boolean.TRUE.equals(val);
    }

    /**
     * Matches WorldGuard's {@code use: allow} OR {@code interact: allow} for doors/gates/trapdoors.
     */
    public boolean isUseOrInteractAllowed(Point point) {
        int bx = point.blockX();
        int by = point.blockY();
        int bz = point.blockZ();
        // Check highest-priority regions first; if a higher-priority region explicitly allows either flag, allow it.
        Boolean resolvedUse = null;
        Boolean resolvedInteract = null;
        for (Region r : regions) {
            if (!r.containsBlock(bx, by, bz)) continue;
            if (resolvedUse == null && r.flags.use != null) {
                resolvedUse = r.flags.use;
            }
            if (resolvedInteract == null && r.flags.interact != null) {
                resolvedInteract = r.flags.interact;
            }
            if (resolvedUse != null && resolvedInteract != null) {
                break;
            }
        }
        return Boolean.TRUE.equals(resolvedUse) || Boolean.TRUE.equals(resolvedInteract);
    }

    public boolean isSitAllowed(Point point) {
        Boolean val = resolveFlag(point, f -> f.sit);
        return Boolean.TRUE.equals(val);
    }

    public boolean isFallDamageAllowed(Point point) {
        if (isInvincible(point)) {
            return false;
        }
        Boolean val = resolveFlag(point, f -> f.fallDamage);
        return val == null || val;
    }

    public @Nullable String getDenyMessage(Point point) {
        return resolveFlag(point, f -> f.denyMessage);
    }

    /**
     * Returns any boundary region with {@code exitAllowed == false} that contains {@code from}
     * but does NOT contain {@code to}.
     */
    public @Nullable Region findViolatedExitBoundary(Point from, Point to) {
        int fx = from.blockX(), fy = from.blockY(), fz = from.blockZ();
        int tx = to.blockX(), ty = to.blockY(), tz = to.blockZ();
        for (Region r : regions) {
            if (Boolean.FALSE.equals(r.flags.exitAllowed)) {
                if (r.containsBlock(fx, fy, fz) && !r.containsBlock(tx, ty, tz)) {
                    return r;
                }
            }
        }
        return null;
    }

    /**
     * Clamps {@code target} cleanly inside {@code boundary} while preserving view direction.
     */
    public static Pos clampInside(Pos target, Region boundary) {
        double cx = Math.max(boundary.min.x + 0.3, Math.min(boundary.max.x + 0.7, target.x()));
        double cy = Math.max(boundary.min.y + 0.1, Math.min(boundary.max.y + 0.9, target.y()));
        double cz = Math.max(boundary.min.z + 0.3, Math.min(boundary.max.z + 0.7, target.z()));
        return new Pos(cx, cy, cz, target.yaw(), target.pitch());
    }

    /**
     * Synchronizes region-granted potion effects (e.g. ambient invisibility inside {@code spawn})
     * for {@code player} at {@code position}.
     */
    public void syncRegionEffects(Player player, Point position) {
        if (player == null || !player.isOnline()) {
            return;
        }
        int bx = position.blockX();
        int by = position.blockY();
        int bz = position.blockZ();
        UUID uuid = player.getUuid();
        long blockKey = packBlockKey(bx, by, bz);
        Long prevKey = lastEffectBlockKey.get(uuid);
        if (prevKey != null && prevKey == blockKey) {
            return;
        }
        lastEffectBlockKey.put(uuid, blockKey);

        List<Region> fxRegions = this.effectRegions;
        Map<PotionEffect, EffectSpec> desired = null;

        for (Region r : fxRegions) {
            if (!r.containsBlock(bx, by, bz) || r.flags.effects == null) {
                continue;
            }
            for (EffectSpec spec : r.flags.effects) {
                if (spec == null) continue;
                PotionEffect effect = spec.resolvedEffect != null
                        ? spec.resolvedEffect
                        : (spec.effect != null && !spec.effect.isBlank() ? PotionEffect.fromKey(spec.effect) : null);
                if (effect != null) {
                    if (desired == null) {
                        desired = new LinkedHashMap<>(2);
                    }
                    desired.putIfAbsent(effect, spec);
                }
            }
        }

        Set<PotionEffect> previous = appliedRegionEffects.get(uuid);
        if (desired == null) {
            if (previous != null) {
                for (PotionEffect old : previous) {
                    player.removeEffect(old);
                }
                appliedRegionEffects.remove(uuid);
            }
            return;
        }

        if (previous != null) {
            for (PotionEffect old : previous) {
                if (!desired.containsKey(old)) {
                    player.removeEffect(old);
                }
            }
        }

        Set<PotionEffect> nowActive = new HashSet<>(desired.keySet());
        for (Map.Entry<PotionEffect, EffectSpec> entry : desired.entrySet()) {
            PotionEffect eff = entry.getKey();
            if (previous == null || !previous.contains(eff)) {
                EffectSpec spec = entry.getValue();
                byte flags = Potion.AMBIENT_FLAG;
                if (spec.showParticles) {
                    flags |= Potion.PARTICLES_FLAG;
                }
                player.addEffect(new Potion(eff, spec.amplifier, Potion.INFINITE_DURATION, flags));
            }
        }
        appliedRegionEffects.put(uuid, nowActive);
    }

    public void clearPlayer(UUID uuid) {
        appliedRegionEffects.remove(uuid);
        lastEffectBlockKey.remove(uuid);
    }

    private static long packBlockKey(int bx, int by, int bz) {
        return (((long) bx & 0x3FFFFFFL) << 38) | (((long) bz & 0x3FFFFFFL) << 12) | (by & 0xFFFL);
    }

    private <T> @Nullable T resolveFlag(Point point, java.util.function.Function<RegionFlags, @Nullable T> getter) {
        int bx = point.blockX();
        int by = point.blockY();
        int bz = point.blockZ();
        for (Region r : regions) {
            if (!r.containsBlock(bx, by, bz)) {
                continue;
            }
            T val = getter.apply(r.flags);
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    // --- JSON Models & Default Seed from WorldGuard regions.yml ---

    public static final class RegionsConfig {
        public List<Region> regions = new ArrayList<>();
    }

    public static final class BlockCoord {
        public int x;
        public int y;
        public int z;

        public BlockCoord() {
        }

        public BlockCoord(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    public static final class EffectSpec {
        public String effect;
        public int amplifier = 0;
        public boolean showParticles = false;
        public transient @Nullable PotionEffect resolvedEffect;

        public EffectSpec() {
        }

        public EffectSpec(String effect, int amplifier, boolean showParticles) {
            this.effect = effect;
            this.amplifier = amplifier;
            this.showParticles = showParticles;
        }
    }

    public static final class RegionFlags {
        public @Nullable Boolean pvp;
        public @Nullable Boolean invincible;
        public @Nullable Boolean use;
        public @Nullable Boolean interact;
        public @Nullable Boolean sit;
        public @Nullable Boolean exitAllowed;
        public @Nullable Boolean fallDamage;
        public @Nullable String denyMessage;
        public @Nullable List<EffectSpec> effects;
    }

    public static final class Region {
        public String id;
        public int priority = 0;
        public BlockCoord min;
        public BlockCoord max;
        public RegionFlags flags = new RegionFlags();

        public Region() {
        }

        public Region(String id, int priority, BlockCoord min, BlockCoord max, RegionFlags flags) {
            this.id = id;
            this.priority = priority;
            this.min = min;
            this.max = max;
            this.flags = flags;
            normalizeBounds();
        }

        public void normalizeBounds() {
            int minX = Math.min(min.x, max.x);
            int minY = Math.min(min.y, max.y);
            int minZ = Math.min(min.z, max.z);
            int maxX = Math.max(min.x, max.x);
            int maxY = Math.max(min.y, max.y);
            int maxZ = Math.max(min.z, max.z);
            min.x = minX;
            min.y = minY;
            min.z = minZ;
            max.x = maxX;
            max.y = maxY;
            max.z = maxZ;
        }

        public boolean containsBlock(int bx, int by, int bz) {
            return bx >= min.x && bx <= max.x
                    && by >= min.y && by <= max.y
                    && bz >= min.z && bz <= max.z;
        }
    }

    /**
     * Seeds all 16 regions ported directly from the Paper server's WorldGuard {@code regions.yml}.
     */
    private static RegionsConfig createDefaultRegionsConfig() {
        RegionsConfig cfg = new RegionsConfig();

        // Main lobby boundary & global defaults
        RegionFlags hubFlags = new RegionFlags();
        hubFlags.pvp = true;
        hubFlags.use = false;
        hubFlags.interact = false;
        hubFlags.sit = true;
        hubFlags.exitAllowed = false;
        hubFlags.denyMessage = "Et voi tehdä tuota.";
        cfg.regions.add(new Region("hub", 0, new BlockCoord(-129, 0, -129), new BlockCoord(128, 191, 128), hubFlags));

        // Spawn balcony: invincible (no PvP), ambient invisibility (no particles), SPAWN hotbar
        RegionFlags spawnFlags = new RegionFlags();
        spawnFlags.invincible = true;
        spawnFlags.pvp = false;
        spawnFlags.effects = List.of(new EffectSpec("minecraft:invisibility", 0, false));
        cfg.regions.add(new Region("spawn", 1, new BlockCoord(-8, 72, -43), new BlockCoord(-4, 74, -39), spawnFlags));

        // Interactive lobby doors (interact1 .. interact10)
        cfg.regions.add(interactDoor("interact1", 0, 66, -43, 1, 67, -43, null, true));
        cfg.regions.add(interactDoor("interact2", -16, 66, -27, -16, 67, -27, true, null));
        cfg.regions.add(interactDoor("interact3", -28, 66, -37, -28, 67, -37, true, null));
        cfg.regions.add(interactDoor("interact4", -10, 66, -43, -10, 67, -43, true, true));
        cfg.regions.add(interactDoor("interact5", 23, 65, -27, 23, 66, -27, true, null));
        cfg.regions.add(interactDoor("interact6", 36, 65, -3, 38, 67, -3, true, null));
        cfg.regions.add(interactDoor("interact7", 28, 65, 49, 28, 66, 49, true, null));
        cfg.regions.add(interactDoor("interact8", -11, 66, -51, -11, 67, -51, true, true));
        cfg.regions.add(interactDoor("interact9", -12, 13, -14, -12, 14, -14, true, true));
        cfg.regions.add(interactDoor("interact10", -6, 66, -58, -6, 67, -58, true, null));

        // Sauna bench (unlit campfires: allow sitting via interact, block campfire item placement via use=false)
        RegionFlags saunaFlags = new RegionFlags();
        saunaFlags.use = false;
        saunaFlags.interact = true;
        saunaFlags.sit = true;
        cfg.regions.add(new Region("saunapenkki", 1, new BlockCoord(37, 66, 0), new BlockCoord(39, 66, 0), saunaFlags));

        // Fall-damage landing pad below spawn
        RegionFlags fallFlags = new RegionFlags();
        fallFlags.fallDamage = false;
        cfg.regions.add(new Region("falldamage", 0, new BlockCoord(-12, 65, -43), new BlockCoord(0, 66, -29), fallFlags));

        // Named landmark regions (preserved from WorldGuard for region queries / future hooks)
        cfg.regions.add(new Region("teatteri", 0, new BlockCoord(-34, 2, -24), new BlockCoord(-9, 21, 13), new RegionFlags()));
        cfg.regions.add(new Region("kouvola", 0, new BlockCoord(-48, 0, -127), new BlockCoord(8, 191, -93), new RegionFlags()));

        return cfg;
    }

    private static Region interactDoor(
            String id,
            int x1, int y1, int z1,
            int x2, int y2, int z2,
            @Nullable Boolean use,
            @Nullable Boolean interact
    ) {
        RegionFlags f = new RegionFlags();
        f.use = use;
        f.interact = interact;
        return new Region(id, 1, new BlockCoord(x1, y1, z1), new BlockCoord(x2, y2, z2), f);
    }
}
