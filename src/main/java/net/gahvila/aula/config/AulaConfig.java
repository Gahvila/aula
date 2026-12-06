package net.gahvila.aula.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Lobby-only configuration for the {@code Aula} Minestom plugin ({@code config/aula/config.json}).
 */
public final class AulaConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(AulaConfig.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    /**
     * Fallback world folder resolved relative to the server root when no seasonal template exists.
     */
    public String liveWorldFolder = "world";

    /**
     * Fallback aurora timeline file resolved relative to Aula's plugin data folder ({@code config/aula/}).
     */
    public String auroraTimelineFile = "aurora_timeline.json";

    /**
     * Lobby spawn point.
     */
    public double spawnX = 0.5;
    public double spawnY = 66.0;
    public double spawnZ = 0.5;
    public float spawnYaw = 0.0f;
    public float spawnPitch = 0.0f;

    /**
     * Fallback "spawn" region box used when {@code regions.json} does not define a "spawn" region.
     */
    public RegionBox spawnRegion = new RegionBox(-15, 50, -15, 15, 120, 15);

    /**
     * Whether Kokkikerho match start/end summaries are logged to the console/log file.
     */
    public boolean logKokkikerhoMatches = true;

    public static final class RegionBox {
        public double minX;
        public double minY;
        public double minZ;
        public double maxX;
        public double maxY;
        public double maxZ;

        public RegionBox() {
        }

        public RegionBox(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
        }

        public boolean contains(double x, double y, double z) {
            return x >= Math.min(minX, maxX) && x <= Math.max(minX, maxX)
                    && y >= Math.min(minY, maxY) && y <= Math.max(minY, maxY)
                    && z >= Math.min(minZ, maxZ) && z <= Math.max(minZ, maxZ);
        }
    }

    public static AulaConfig loadOrCreate(Path path) {
        try {
            if (Files.exists(path)) {
                String json = Files.readString(path, StandardCharsets.UTF_8);
                AulaConfig loaded = GSON.fromJson(json, AulaConfig.class);
                if (loaded != null) {
                    if (loaded.liveWorldFolder == null || loaded.liveWorldFolder.isBlank()) {
                        loaded.liveWorldFolder = "world";
                    }
                    if (loaded.auroraTimelineFile == null) {
                        loaded.auroraTimelineFile = "aurora_timeline.json";
                    }
                    if (loaded.spawnRegion == null) {
                        loaded.spawnRegion = new RegionBox(-15, 50, -15, 15, 120, 15);
                    }
                    return loaded;
                }
            }
            AulaConfig defaults = new AulaConfig();
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }
            Files.writeString(path, GSON.toJson(defaults), StandardCharsets.UTF_8);
            return defaults;
        } catch (IOException ex) {
            LOGGER.error("Failed to load or write {}: {}", path, ex.getMessage());
            return new AulaConfig();
        }
    }
}
