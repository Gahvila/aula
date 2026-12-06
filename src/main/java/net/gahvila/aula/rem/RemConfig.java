package net.gahvila.aula.rem;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.gahvila.aula.config.AulaConfig;
import net.gahvila.gahvilacore.pets.impostor.ImpostorRenderConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Configuration for the animated 2.5D multi-LOD billboard Rem lobby entity ({@code data/rem.json}).
 */
public final class RemConfig implements ImpostorRenderConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(RemConfig.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public int configVersion = 13;
    public boolean enabled = true;
    public boolean useSpawnFallback = true;
    public double homeX = 3.0;
    public double homeY = 66.0;
    public double homeZ = 3.0;
    public double wanderRadius = 36.0;
    public float scale = 1.0f;
    public double walkSpeed = 1.85;
    public double viewDistance = 48.0;

    /**
     * Distance thresholds (in blocks) for automatic per-viewer 2.5D billboard LOD switching:
     * <ul>
     *   <li>{@code 0..lod1Distance}: LOD 0 (80x80 high-res, 24 eye-level directions, <= 175 quads)</li>
     *   <li>{@code lod1Distance..lod2Distance}: LOD 1 (54x54 medium, 12 directions, <= 72 quads)</li>
     *   <li>{@code lod2Distance..viewDistance}: LOD 2 (38x38 far, 8 directions, <= 36 quads)</li>
     * </ul>
     */
    public double lod1Distance = 14.0;
    public double lod2Distance = 26.0;
    public double lodHysteresis = 2.0;

    /**
     * Angular deadband ratio (fraction of one sector width) preventing rapid angle flickering
     * when a viewer walks along a sector boundary.
     */
    public double angleHysteresisFraction = 0.22;

    /**
     * LOD override for testing or tuning: "auto", "0", "1", or "2".
     */
    public String forcedLod = "auto";

    /**
     * Base animation update interval in server ticks for LOD 0 fast clips (2 ticks = native 10 Hz).
     * Idle, sleep, nap, and distant LODs scale down automatically when {@link #adaptiveFramerate} is true.
     */
    public int updateIntervalTicks = 2;
    public boolean adaptiveFramerate = true;

    /**
     * When true, body/coat quads receive real Minecraft sky &amp; block lighting while cyan eyes
     * and the green lantern crystal stay fullbright (15, 15) so they glow at night.
     */
    public boolean dynamicLighting = true;

    /**
     * Multiplier (0.0..1.0) for per-quad 2.5D depth parallax relief along the sprite plane normal.
     * Defaults to {@code 0.0} (flat coplanar quads) to guarantee zero off-angle gaps/slits.
     */
    public float depthRelief = 0.0f;

    /**
     * Soft vanilla circular ground shadow beneath Rem's feet.
     */
    public boolean groundShadow = true;

    /**
     * Smart per-part world-space anti-clipping so Rem's tail, feet, ears, balloon, and body
     * avoid clipping into walls, floors/slopes, and ceilings in tight spaces.
     */
    public boolean antiClipEnabled = true;
    public boolean antiClipWalls = true;
    public boolean antiClipFloor = true;
    public boolean antiClipCeiling = true;
    public boolean antiClipKeepCoreVisible = true;

    /**
     * Lobby exploration, snow-slide spray &amp; hearts, floating speech bubbles, crouch-boop
     * reactions, cozy warm-spot seeking, and social player visits.
     */
    public boolean exploreLobby = true;
    public boolean visitPlayers = true;
    public boolean snowSlideParticles = true;
    public boolean speechBubbles = true;
    public boolean boopReactions = true;
    public boolean cozySpotSeeking = true;
    public boolean soundsEnabled = true;
    public boolean playerCollisions = true;

    /**
     * Animation override: "auto", "idle", "idle_long", "walk", "sleep", "nap", "emote",
     * "heavy_melee", "slide", "jump", or "boop".
     */
    public String forcedAnimation = "auto";

    public static RemConfig loadOrCreate(Path path, AulaConfig serverConfig) {
        try {
            if (Files.exists(path)) {
                String json = Files.readString(path, StandardCharsets.UTF_8);
                RemConfig loaded = GSON.fromJson(json, RemConfig.class);
                if (loaded != null) {
                    boolean migrated = false;
                    if (loaded.configVersion < 7) {
                        loaded.lod1Distance = 14.0;
                        loaded.lod2Distance = 26.0;
                        loaded.viewDistance = Math.max(loaded.viewDistance, 44.0);
                        loaded.lodHysteresis = 2.0;
                        loaded.angleHysteresisFraction = 0.22;
                        loaded.forcedLod = "auto";
                        loaded.updateIntervalTicks = 2;
                        loaded.adaptiveFramerate = true;
                        migrated = true;
                    }
                    if (loaded.configVersion < 8) {
                        loaded.dynamicLighting = true;
                        loaded.groundShadow = true;
                        loaded.speechBubbles = true;
                        loaded.boopReactions = true;
                        loaded.cozySpotSeeking = true;
                        migrated = true;
                    }
                    if (loaded.configVersion < 9) {
                        // Reset depthRelief to 0.0 (coplanar) to prevent off-angle slits between quads
                        loaded.depthRelief = 0.0f;
                        migrated = true;
                    }
                    if (loaded.configVersion < 10) {
                        // Expand exploration range for A* lobby roaming and enable snow-slide/social AI
                        if (loaded.wanderRadius < 20.0) {
                            loaded.wanderRadius = 36.0;
                        }
                        loaded.walkSpeed = Math.max(loaded.walkSpeed, 1.85);
                        loaded.viewDistance = Math.max(loaded.viewDistance, 48.0);
                        loaded.exploreLobby = true;
                        loaded.visitPlayers = true;
                        loaded.snowSlideParticles = true;
                        migrated = true;
                    }
                    if (loaded.configVersion < 11) {
                        loaded.antiClipEnabled = true;
                        loaded.antiClipWalls = true;
                        loaded.antiClipFloor = true;
                        loaded.antiClipCeiling = true;
                        loaded.antiClipKeepCoreVisible = true;
                        migrated = true;
                    }
                    if (loaded.configVersion < 12) {
                        loaded.soundsEnabled = true;
                        migrated = true;
                    }
                    if (loaded.configVersion < 13) {
                        loaded.playerCollisions = true;
                        loaded.configVersion = 13;
                        migrated = true;
                    }
                    loaded.sanitize(serverConfig);
                    if (migrated) {
                        loaded.save(path);
                    }
                    return loaded;
                }
            }
            RemConfig defaults = new RemConfig();
            defaults.homeX = serverConfig.spawnX + 2.5;
            defaults.homeY = serverConfig.spawnY;
            defaults.homeZ = serverConfig.spawnZ + 2.5;
            defaults.sanitize(serverConfig);
            defaults.save(path);
            return defaults;
        } catch (IOException ex) {
            LOGGER.error("Failed to load {}: {}", path, ex.getMessage());
            RemConfig fallback = new RemConfig();
            fallback.homeX = serverConfig.spawnX + 2.5;
            fallback.homeY = serverConfig.spawnY;
            fallback.homeZ = serverConfig.spawnZ + 2.5;
            return fallback;
        }
    }

    public void sanitize(AulaConfig serverConfig) {
        if (useSpawnFallback) {
            homeX = serverConfig.spawnX + 2.5;
            homeY = serverConfig.spawnY;
            homeZ = serverConfig.spawnZ + 2.5;
        }
        if (wanderRadius < 0.5) wanderRadius = 0.5;
        if (wanderRadius > 96.0) wanderRadius = 96.0;
        if (scale < 0.1f) scale = 0.1f;
        if (scale > 5.0f) scale = 5.0f;
        if (walkSpeed < 0.2) walkSpeed = 0.2;
        if (walkSpeed > 6.0) walkSpeed = 6.0;
        if (viewDistance < 8.0) viewDistance = 8.0;
        if (viewDistance > 96.0) viewDistance = 96.0;
        if (lod1Distance < 4.0) lod1Distance = 4.0;
        if (lod1Distance > viewDistance - 4.0) lod1Distance = Math.max(4.0, viewDistance * 0.35);
        if (lod2Distance < lod1Distance + 3.0) lod2Distance = Math.min(viewDistance - 2.0, lod1Distance + 8.0);
        if (lod2Distance > viewDistance) lod2Distance = viewDistance;
        if (lodHysteresis < 0.5) lodHysteresis = 0.5;
        if (lodHysteresis > 6.0) lodHysteresis = 6.0;
        if (angleHysteresisFraction < 0.0) angleHysteresisFraction = 0.0;
        if (angleHysteresisFraction > 0.4) angleHysteresisFraction = 0.4;
        if (updateIntervalTicks < 1) updateIntervalTicks = 1;
        if (updateIntervalTicks > 10) updateIntervalTicks = 10;
        if (depthRelief < 0.0f) depthRelief = 0.0f;
        if (depthRelief > 1.0f) depthRelief = 1.0f;
        if (forcedAnimation == null || forcedAnimation.isBlank() || "tag_along".equalsIgnoreCase(forcedAnimation)) {
            forcedAnimation = "auto";
        }
        forcedLod = normalizeForcedLod(forcedLod);
    }

    public static String normalizeForcedLod(String raw) {
        if (raw == null || raw.isBlank()) {
            return "auto";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "0", "high", "close" -> "0";
            case "1", "med", "medium" -> "1";
            case "2", "low", "far" -> "2";
            default -> "auto";
        };
    }

    @Override
    public int resolveForcedLodIndex() {
        return switch (forcedLod) {
            case "0" -> 0;
            case "1" -> 1;
            case "2" -> 2;
            default -> -1;
        };
    }

    @Override public boolean isRenderEnabled() { return enabled; }
    @Override public float getScale() { return scale; }
    @Override public double getViewDistance() { return viewDistance; }
    @Override public double getLod1Distance() { return lod1Distance; }
    @Override public double getLod2Distance() { return lod2Distance; }
    @Override public double getLodHysteresis() { return lodHysteresis; }
    @Override public double getAngleHysteresisFraction() { return angleHysteresisFraction; }
    @Override public String getForcedLod() { return forcedLod; }
    @Override public int getUpdateIntervalTicks() { return updateIntervalTicks; }
    @Override public boolean isAdaptiveFramerate() { return adaptiveFramerate; }
    @Override public boolean isDynamicLighting() { return dynamicLighting; }
    @Override public float getDepthRelief() { return depthRelief; }
    @Override public boolean isGroundShadow() { return groundShadow; }
    @Override public boolean isAntiClipEnabled() { return antiClipEnabled; }
    @Override public boolean isAntiClipWalls() { return antiClipWalls; }
    @Override public boolean isAntiClipFloor() { return antiClipFloor; }
    @Override public boolean isAntiClipCeiling() { return antiClipCeiling; }
    @Override public boolean isAntiClipKeepCoreVisible() { return antiClipKeepCoreVisible; }
    @Override public boolean isSpeechBubbles() { return speechBubbles; }

    public void save(Path path) {
        try {
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.error("Failed to save {}: {}", path, ex.getMessage());
        }
    }
}
