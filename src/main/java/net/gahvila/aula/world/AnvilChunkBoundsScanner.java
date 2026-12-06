package net.gahvila.aula.world;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.hollowcube.polar.PolarChunk;
import net.hollowcube.polar.PolarSection;
import net.hollowcube.polar.PolarWorld;
import net.kyori.adventure.nbt.BinaryTag;
import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.BinaryTagTypes;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.kyori.adventure.nbt.ListBinaryTag;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Type;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Minestom-independent parallel Anvil {@code region/*.mca} non-air chunk bounds scanner with JSON cache.
 *
 * <p>Kept strictly separate from {@link BoundedLobbyInstance} (which extends {@code InstanceContainer})
 * so it can execute safely on background threads while {@code MinecraftServer.init()} initializes
 * Minestom's registries without triggering {@code InstanceContainer.<clinit>}.</p>
 */
public final class AnvilChunkBoundsScanner {

    private static final Logger LOGGER = LoggerFactory.getLogger(AnvilChunkBoundsScanner.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Type CACHE_MAP_TYPE = new TypeToken<Map<String, CachedBoundsEntry>>() {}.getType();

    public record ScannedBounds(int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, int existingChunks) {
    }

    private static final class CachedBoundsEntry {
        String signature;
        int minChunkX;
        int maxChunkX;
        int minChunkZ;
        int maxChunkZ;
        int existingChunks;
    }

    private AnvilChunkBoundsScanner() {
    }

    /**
     * Computes the exact bounding box of chunks containing at least one non-air block directly
     * from an in-memory {@link PolarWorld} without touching Minestom registries or disk I/O.
     */
    public static @Nullable ScannedBounds scanPolar(@Nullable PolarWorld polarWorld) {
        if (polarWorld == null || polarWorld.chunks().isEmpty()) {
            return null;
        }
        int minCx = Integer.MAX_VALUE;
        int maxCx = Integer.MIN_VALUE;
        int minCz = Integer.MAX_VALUE;
        int maxCz = Integer.MIN_VALUE;
        int nonEmpty = 0;

        for (PolarChunk chunk : polarWorld.chunks()) {
            if (!polarChunkHasNonAirBlocks(chunk)) {
                continue;
            }
            int cx = chunk.x();
            int cz = chunk.z();
            if (cx < minCx) minCx = cx;
            if (cx > maxCx) maxCx = cx;
            if (cz < minCz) minCz = cz;
            if (cz > maxCz) maxCz = cz;
            nonEmpty++;
        }
        return nonEmpty > 0 ? new ScannedBounds(minCx, maxCx, minCz, maxCz, nonEmpty) : null;
    }

    private static boolean polarChunkHasNonAirBlocks(PolarChunk chunk) {
        PolarSection[] sections = chunk.sections();
        if (sections == null) {
            return false;
        }
        for (PolarSection section : sections) {
            if (section == null || section.isEmpty()) {
                continue;
            }
            String[] palette = section.blockPalette();
            if (palette == null) {
                continue;
            }
            for (String entry : palette) {
                if (isNonAirBlockName(entry)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isNonAirBlockName(@Nullable String rawBlockName) {
        if (rawBlockName == null || rawBlockName.isEmpty()) {
            return false;
        }
        int bracket = rawBlockName.indexOf('[');
        String name = bracket >= 0 ? rawBlockName.substring(0, bracket) : rawBlockName;
        return !"minecraft:air".equals(name)
                && !"air".equals(name)
                && !"minecraft:void_air".equals(name)
                && !"void_air".equals(name)
                && !"minecraft:cave_air".equals(name)
                && !"cave_air".equals(name);
    }

    public static @Nullable ScannedBounds scan(@Nullable Path worldRoot, @Nullable Path cacheFile) {
        if (worldRoot == null || !Files.isDirectory(worldRoot)) {
            return null;
        }
        Path regionDir = worldRoot.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("region");
        if (!Files.isDirectory(regionDir)) {
            regionDir = worldRoot.resolve("region");
        }
        if (!Files.isDirectory(regionDir)) {
            return null;
        }

        List<Path> mcaFiles;
        try (Stream<Path> files = Files.list(regionDir)) {
            mcaFiles = files
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".mca"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException ex) {
            LOGGER.warn("[Bounds] Failed listing {}: {}", regionDir, ex.getMessage());
            return null;
        }
        if (mcaFiles.isEmpty()) {
            return null;
        }

        String cacheKey = worldRoot.toAbsolutePath().normalize().toString();
        String signature = computeRegionSignature(mcaFiles);
        if (cacheFile != null) {
            ScannedBounds cached = loadCachedBounds(cacheFile, cacheKey, signature);
            if (cached != null) {
                return cached;
            }
        }

        long startMs = System.currentTimeMillis();
        List<ScannedBounds> perFile = mcaFiles.parallelStream()
                .map(AnvilChunkBoundsScanner::scanSingleMcaNonEmptyBounds)
                .filter(b -> b != null && b.existingChunks() > 0)
                .toList();

        if (perFile.isEmpty()) {
            return null;
        }

        int minCx = Integer.MAX_VALUE;
        int maxCx = Integer.MIN_VALUE;
        int minCz = Integer.MAX_VALUE;
        int maxCz = Integer.MIN_VALUE;
        int totalNonEmpty = 0;
        for (ScannedBounds b : perFile) {
            if (b.minChunkX() < minCx) minCx = b.minChunkX();
            if (b.maxChunkX() > maxCx) maxCx = b.maxChunkX();
            if (b.minChunkZ() < minCz) minCz = b.minChunkZ();
            if (b.maxChunkZ() > maxCz) maxCz = b.maxChunkZ();
            totalNonEmpty += b.existingChunks();
        }

        ScannedBounds result = new ScannedBounds(minCx, maxCx, minCz, maxCz, totalNonEmpty);
        LOGGER.info("[Bounds] Scanned {} region files for {} in {}ms -> {} non-empty chunks in X=[{}..{}] Z=[{}..{}]",
                mcaFiles.size(), worldRoot.getFileName(), System.currentTimeMillis() - startMs,
                totalNonEmpty, minCx, maxCx, minCz, maxCz);

        if (cacheFile != null) {
            saveCachedBounds(cacheFile, cacheKey, signature, result);
        }
        return result;
    }

    private static @Nullable ScannedBounds scanSingleMcaNonEmptyBounds(Path mca) {
        String name = mca.getFileName().toString();
        String[] parts = name.split("\\.");
        if (parts.length != 4 || !"r".equals(parts[0])) {
            return null;
        }
        int rx;
        int rz;
        try {
            rx = Integer.parseInt(parts[1]);
            rz = Integer.parseInt(parts[2]);
        } catch (NumberFormatException ignored) {
            return null;
        }

        byte[] data;
        try {
            data = Files.readAllBytes(mca);
        } catch (IOException ex) {
            LOGGER.warn("[Bounds] Failed reading {}: {}", mca, ex.getMessage());
            return null;
        }
        if (data.length < 8192) {
            return null;
        }

        int baseCx = rx << 5;
        int baseCz = rz << 5;
        int minCx = Integer.MAX_VALUE;
        int maxCx = Integer.MIN_VALUE;
        int minCz = Integer.MAX_VALUE;
        int maxCz = Integer.MIN_VALUE;
        int nonEmpty = 0;

        ByteBuffer header = ByteBuffer.wrap(data, 0, 4096);
        for (int i = 0; i < 1024; i++) {
            int loc = header.getInt(i * 4);
            int offset = (loc >>> 8) * 4096;
            int sectors = loc & 0xFF;
            if (offset == 0 || sectors == 0 || offset + 5 > data.length) {
                continue;
            }
            int length = ((data[offset] & 0xFF) << 24)
                    | ((data[offset + 1] & 0xFF) << 16)
                    | ((data[offset + 2] & 0xFF) << 8)
                    | (data[offset + 3] & 0xFF);
            if (length <= 1 || offset + 4 + length > data.length) {
                continue;
            }
            int compression = data[offset + 4] & 0xFF;
            if (!chunkHasNonAirBlocks(data, offset + 5, length - 1, compression)) {
                continue;
            }
            int cx = baseCx + (i & 31);
            int cz = baseCz + (i >>> 5);
            if (cx < minCx) minCx = cx;
            if (cx > maxCx) maxCx = cx;
            if (cz < minCz) minCz = cz;
            if (cz > maxCz) maxCz = cz;
            nonEmpty++;
        }

        return nonEmpty > 0 ? new ScannedBounds(minCx, maxCx, minCz, maxCz, nonEmpty) : null;
    }

    private static boolean chunkHasNonAirBlocks(byte[] data, int off, int len, int compression) {
        ByteArrayInputStream bais = new ByteArrayInputStream(data, off, len);
        try (InputStream in = switch (compression) {
            case 1 -> new GZIPInputStream(bais);
            case 2 -> new InflaterInputStream(bais);
            case 3 -> bais;
            default -> null;
        }) {
            if (in == null) {
                return false;
            }
            CompoundBinaryTag root = BinaryTagIO.unlimitedReader().read(in);
            ListBinaryTag sections = root.getList("sections", BinaryTagTypes.COMPOUND);
            for (BinaryTag sectionTag : sections) {
                if (!(sectionTag instanceof CompoundBinaryTag sec)) continue;
                CompoundBinaryTag blockStates = sec.getCompound("block_states");
                if (blockStates.size() == 0) continue;
                ListBinaryTag palette = blockStates.getList("palette", BinaryTagTypes.COMPOUND);
                for (BinaryTag palTag : palette) {
                    if (!(palTag instanceof CompoundBinaryTag entry)) continue;
                    String blockName = entry.getString("Name");
                    if (!blockName.isEmpty()
                            && !"minecraft:air".equals(blockName)
                            && !"minecraft:void_air".equals(blockName)
                            && !"minecraft:cave_air".equals(blockName)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (Exception ignored) {
            return true;
        }
    }

    private static String computeRegionSignature(List<Path> mcaFiles) {
        StringBuilder sb = new StringBuilder(mcaFiles.size() * 32);
        for (Path p : mcaFiles) {
            try {
                sb.append(p.getFileName())
                        .append(':')
                        .append(Files.size(p))
                        .append(':')
                        .append(Files.getLastModifiedTime(p).toMillis())
                        .append(';');
            } catch (IOException ignored) {
            }
        }
        return sb.toString();
    }

    private static synchronized @Nullable ScannedBounds loadCachedBounds(
            Path cacheFile,
            String key,
            String expectedSignature
    ) {
        if (!Files.isRegularFile(cacheFile)) {
            return null;
        }
        try {
            String json = Files.readString(cacheFile, StandardCharsets.UTF_8);
            Map<String, CachedBoundsEntry> map = GSON.fromJson(json, CACHE_MAP_TYPE);
            if (map == null) return null;
            CachedBoundsEntry entry = map.get(key);
            if (entry != null && expectedSignature.equals(entry.signature) && entry.existingChunks > 0) {
                return new ScannedBounds(
                        entry.minChunkX, entry.maxChunkX, entry.minChunkZ, entry.maxChunkZ, entry.existingChunks);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static synchronized void saveCachedBounds(
            Path cacheFile,
            String key,
            String signature,
            ScannedBounds bounds
    ) {
        try {
            if (cacheFile.getParent() != null) {
                Files.createDirectories(cacheFile.getParent());
            }
            Map<String, CachedBoundsEntry> map = new LinkedHashMap<>();
            if (Files.isRegularFile(cacheFile)) {
                try {
                    Map<String, CachedBoundsEntry> existing = GSON.fromJson(
                            Files.readString(cacheFile, StandardCharsets.UTF_8), CACHE_MAP_TYPE);
                    if (existing != null) {
                        map.putAll(existing);
                    }
                } catch (Exception ignored) {
                }
            }
            CachedBoundsEntry entry = new CachedBoundsEntry();
            entry.signature = signature;
            entry.minChunkX = bounds.minChunkX();
            entry.maxChunkX = bounds.maxChunkX();
            entry.minChunkZ = bounds.minChunkZ();
            entry.maxChunkZ = bounds.maxChunkZ();
            entry.existingChunks = bounds.existingChunks();
            map.put(key, entry);
            Files.writeString(cacheFile, GSON.toJson(map), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.warn("[Bounds] Failed saving {}: {}", cacheFile, ex.getMessage());
        }
    }
}
