package net.gahvila.aula.world;

import net.gahvila.gahvilacore.minestom.world.BoundedChunkInstance;
import net.hollowcube.polar.PolarWorld;
import net.minestom.server.MinecraftServer;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.ChunkLoader;
import net.minestom.server.instance.DynamicChunk;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.world.DimensionType;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * {@link InstanceContainer} specialization for bounded Anvil lobby worlds.
 *
 * <p>With wide view distances (e.g. {@code chunkViewDistance = 28} so the entire 18×18 lobby map
 * stays fog-free from every corner), a standard {@code InstanceContainer} loads and ticks
 * ~3,150 empty void {@code LightingChunk}s around the real map on every server tick (including
 * saved all-air chunks written by Paper/Vanilla into {@code region/*.mca}) and thrashes chunk
 * loading/unloading whenever a player crosses a chunk boundary.</p>
 *
 * <p>This instance discovers the exact bounding box of chunks containing actual non-air blocks
 * (cached by region file signature in {@code data/chunk_bounds_cache.json}), expands it by a
 * 1-chunk lighting border, and returns a pre-allocated unloaded sentinel {@link Chunk}
 * ({@code isLoaded() == false}) for all out-of-bounds {@link #loadOptionalChunk} queries.
 * {@link net.minestom.server.entity.Player#sendChunk} skips unloaded chunks in O(1) with zero
 * exceptions, zero void-chunk allocations, zero lighting worker churn, and zero {@code TickThread}
 * partitions.</p>
 */
public final class BoundedLobbyInstance extends InstanceContainer implements BoundedChunkInstance {

    public record ChunkBounds(int minChunkX, int maxChunkX, int minChunkZ, int maxChunkZ, int existingChunks) {
        public static ChunkBounds fromScanned(AnvilChunkBoundsScanner.ScannedBounds scanned) {
            return new ChunkBounds(
                    scanned.minChunkX(),
                    scanned.maxChunkX(),
                    scanned.minChunkZ(),
                    scanned.maxChunkZ(),
                    scanned.existingChunks()
            );
        }

        public ChunkBounds expand(int border) {
            return new ChunkBounds(
                    minChunkX - border,
                    maxChunkX + border,
                    minChunkZ - border,
                    maxChunkZ + border,
                    existingChunks
            );
        }

        public int width() {
            return maxChunkX - minChunkX + 1;
        }

        public int depth() {
            return maxChunkZ - minChunkZ + 1;
        }

        public int totalArea() {
            return width() * depth();
        }
    }

    /**
     * Unloaded dummy chunk returned for out-of-bounds {@link #loadOptionalChunk} queries so
     * {@code Player.sendChunk(chunk)} immediately observes {@code !chunk.isLoaded()} and returns
     * without throwing a {@link NullPointerException} or allocating a void chunk.
     */
    private static final class UnloadedSentinelChunk extends DynamicChunk {
        UnloadedSentinelChunk(InstanceContainer instance) {
            super(instance, Integer.MIN_VALUE, Integer.MIN_VALUE);
            this.loaded = false;
        }

        @Override
        public void tick(long time) {
            // Never ticks
        }
    }

    private final @Nullable ChunkBounds bounds;
    private final CompletableFuture<Chunk> outOfBoundsSentinel;

    public BoundedLobbyInstance(
            RegistryKey<DimensionType> dimensionType,
            @Nullable ChunkLoader loader,
            @Nullable ChunkBounds bounds
    ) {
        super(MinecraftServer.process(), UUID.randomUUID(), dimensionType, loader, dimensionType.key());
        this.bounds = bounds;
        this.outOfBoundsSentinel = CompletableFuture.completedFuture(new UnloadedSentinelChunk(this));
    }

    public @Nullable ChunkBounds getChunkBounds() {
        return bounds;
    }

    public boolean isWithinBounds(int chunkX, int chunkZ) {
        return bounds == null
                || (chunkX >= bounds.minChunkX() && chunkX <= bounds.maxChunkX()
                && chunkZ >= bounds.minChunkZ() && chunkZ <= bounds.maxChunkZ());
    }

    @Override
    public CompletableFuture<Chunk> loadOptionalChunk(int chunkX, int chunkZ) {
        if (!isWithinBounds(chunkX, chunkZ)) {
            return outOfBoundsSentinel;
        }
        return super.loadOptionalChunk(chunkX, chunkZ);
    }

    /**
     * Discovers the exact bounding box of Anvil chunks containing at least one non-air block,
     * delegating to the Minestom-independent {@link AnvilChunkBoundsScanner}.
     */
    public static @Nullable ChunkBounds scanNonEmptyAnvilChunkBounds(
            @Nullable Path worldRoot,
            @Nullable Path cacheFile
    ) {
        AnvilChunkBoundsScanner.ScannedBounds scanned = AnvilChunkBoundsScanner.scan(worldRoot, cacheFile);
        return scanned != null ? ChunkBounds.fromScanned(scanned) : null;
    }

    /**
     * Discovers the exact bounding box of Polar chunks containing at least one non-air block.
     */
    public static @Nullable ChunkBounds scanNonEmptyPolarChunkBounds(@Nullable PolarWorld polarWorld) {
        AnvilChunkBoundsScanner.ScannedBounds scanned = AnvilChunkBoundsScanner.scanPolar(polarWorld);
        return scanned != null ? ChunkBounds.fromScanned(scanned) : null;
    }
}
