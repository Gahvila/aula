package net.gahvila.aula.boards;

import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.MetadataDef;
import net.minestom.server.entity.MetadataHolder;
import net.minestom.server.entity.Player;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.network.packet.server.CachedPacket;
import net.minestom.server.network.packet.server.play.DestroyEntitiesPacket;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;
import net.minestom.server.network.packet.server.play.SpawnEntityPacket;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Packet-only virtual {@code ITEM_FRAME} / {@code GLOW_ITEM_FRAME} grid with per-player
 * dirty-rectangle {@link MapDataPacket} diffing.
 *
 * <p>Uses dedicated high virtual entity IDs ({@code 1_200_000_000+}) and dedicated virtual map IDs
 * ({@code 800_000_000+}) so boards never collide with world entities, world maps, or Kokkikerho
 * order receipts ({@code 900_000_000+}), while supporting independent per-player frames and zero-packet
 * idle tiles.</p>
 */
public final class VirtualBoardDisplay {

    private static final int TILE_SIZE = BoardGeometry.TILE_SIZE;
    private static final int TILE_PIXELS = TILE_SIZE * TILE_SIZE;

    private static final AtomicInteger NEXT_ENTITY_ID = new AtomicInteger(1_200_000_000);
    private static final AtomicInteger NEXT_MAP_ID = new AtomicInteger(800_000_000);

    private final BoardGeometry geometry;
    private final boolean glow;
    private final boolean invisibleFrame;

    private final int[] entityIds;
    private final int[] mapIds;
    private final List<Integer> entityIdList;
    private final CachedPacket[] spawnPackets;
    private final CachedPacket[] metaPackets;
    private final CachedPacket destroyPacket;

    private static final int FULL_PACKET_CACHE_MAX = 48;
    private static final int DIFF_PACKET_CACHE_MAX = 128;

    private final Map<UUID, ViewerFrameState> viewers = new ConcurrentHashMap<>();
    // Vanilla clients persist received MapDataPackets in ClientLevel.mapData until dimension change/disconnect,
    // even after virtual item frames despawn. Remembering the last canvas sent to each player lets re-entry
    // skip redundant full MapDataPackets (0 packets for unchanged boards, minimal diffs for changed boards).
    private final Map<UUID, byte[]> clientCachedCanvas = new ConcurrentHashMap<>();
    private final Set<UUID> staticMapsCached = ConcurrentHashMap.newKeySet();
    private final Map<CanvasRefKey, CachedPacket[]> fullFramePacketCache = new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CanvasRefKey, CachedPacket[]> eldest) {
            return size() > FULL_PACKET_CACHE_MAX;
        }
    };
    private final Map<CanvasTransitionKey, CachedPacket[]> diffPacketCache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CanvasTransitionKey, CachedPacket[]> eldest) {
            return size() > DIFF_PACKET_CACHE_MAX;
        }
    };
    private volatile CachedPacket @Nullable [] emptyTilePackets;

    private static final class ViewerFrameState {
        byte @Nullable [] lastCanvasRef;

        ViewerFrameState(byte @Nullable [] lastCanvasRef) {
            this.lastCanvasRef = lastCanvasRef;
        }
    }

    private static final class CanvasRefKey {
        final byte[] canvas;
        final int hash;

        CanvasRefKey(byte[] canvas) {
            this.canvas = canvas;
            this.hash = System.identityHashCode(canvas);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof CanvasRefKey other && this.canvas == other.canvas;
        }
    }

    private static final class CanvasTransitionKey {
        final byte[] from;
        final byte[] to;
        final int hash;

        CanvasTransitionKey(byte[] from, byte[] to) {
            this.from = from;
            this.to = to;
            this.hash = System.identityHashCode(from) * 31 + System.identityHashCode(to);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof CanvasTransitionKey other && this.from == other.from && this.to == other.to;
        }
    }

    public VirtualBoardDisplay(BoardGeometry geometry, boolean glow, boolean invisibleFrame) {
        this.geometry = geometry;
        this.glow = glow;
        this.invisibleFrame = invisibleFrame;

        int tileCount = geometry.tileCount();
        this.entityIds = new int[tileCount];
        this.mapIds = new int[tileCount];
        this.spawnPackets = new CachedPacket[tileCount];
        this.metaPackets = new CachedPacket[tileCount];

        List<Integer> idList = new ArrayList<>(tileCount);
        EntityType frameType = glow ? EntityType.GLOW_ITEM_FRAME : EntityType.ITEM_FRAME;
        int facingOrdinal = geometry.facing().ordinal();
        int rotOrdinal = geometry.itemRotation().ordinal();

        int idx = 0;
        for (int row = 0; row < geometry.heightTiles(); row++) {
            for (int col = 0; col < geometry.widthTiles(); col++, idx++) {
                int entityId = NEXT_ENTITY_ID.incrementAndGet();
                int mapId = NEXT_MAP_ID.incrementAndGet();
                entityIds[idx] = entityId;
                mapIds[idx] = mapId;
                idList.add(entityId);

                Pos tilePos = geometry.tileSpawnPos(col, row);
                spawnPackets[idx] = new CachedPacket(new SpawnEntityPacket(
                        entityId,
                        UUID.randomUUID(),
                        frameType,
                        tilePos,
                        0f,
                        facingOrdinal,
                        Vec.ZERO
                ));

                ItemStack mapItem = ItemStack.builder(Material.FILLED_MAP)
                        .set(DataComponents.MAP_ID, mapId)
                        .build();

                MetadataHolder holder = new MetadataHolder(entries -> {});
                holder.setNotifyAboutChanges(false);
                holder.set(MetadataDef.IS_INVISIBLE, invisibleFrame);
                holder.set(MetadataDef.IS_SILENT, true);
                holder.set(MetadataDef.Hanging.DIRECTION, geometry.facing());
                holder.set(MetadataDef.ItemFrame.ITEM, mapItem);
                holder.set(MetadataDef.ItemFrame.ROTATION, rotOrdinal);
                metaPackets[idx] = new CachedPacket(new EntityMetaDataPacket(entityId, holder.getEntries()));
            }
        }
        this.entityIdList = List.copyOf(idList);
        this.destroyPacket = new CachedPacket(new DestroyEntitiesPacket(this.entityIdList));
    }

    public BoardGeometry geometry() {
        return geometry;
    }

    public boolean isGlow() {
        return glow;
    }

    public boolean isInvisibleFrame() {
        return invisibleFrame;
    }

    public List<Integer> getEntityIds() {
        return entityIdList;
    }

    public boolean isViewing(UUID playerId) {
        return viewers.containsKey(playerId);
    }

    public boolean hasViewers() {
        return !viewers.isEmpty();
    }

    public int viewerCount() {
        return viewers.size();
    }

    public Set<UUID> viewerIds() {
        return viewers.keySet();
    }

    /**
     * Pre-encodes full tile {@link CachedPacket}s once for an immutable static board buffer so hundreds
     * of joining players receive zero-copy cached map packets with zero per-player serialization or zlib work.
     */
    public CachedPacket[] prebuildStaticTilePackets(byte @Nullable [] fullCanvas) {
        int tileCount = entityIds.length;
        CachedPacket[] packets = new CachedPacket[tileCount];
        int widthPx = geometry.pixelWidth();
        int idx = 0;
        for (int row = 0; row < geometry.heightTiles(); row++) {
            for (int col = 0; col < geometry.widthTiles(); col++, idx++) {
                byte[] tile = extractTile(fullCanvas, widthPx, col, row);
                packets[idx] = new CachedPacket(buildFullTilePacket(mapIds[idx], tile));
            }
        }
        return packets;
    }

    /**
     * Zero-allocation spawn path for static boards using {@link #prebuildStaticTilePackets(byte[])}.
     * Only transmits {@code MapDataPacket}s once per player per dimension because the client retains
     * map pixel data across item-frame despawns.
     */
    public void spawnStaticFor(Player player, CachedPacket[] prebuiltTiles) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUuid();
        viewers.put(uuid, new ViewerFrameState(null));
        int tileCount = entityIds.length;
        for (int i = 0; i < tileCount; i++) {
            player.sendPacket(spawnPackets[i]);
            player.sendPacket(metaPackets[i]);
        }
        if (staticMapsCached.add(uuid)) {
            for (int i = 0; i < prebuiltTiles.length; i++) {
                player.sendPacket(prebuiltTiles[i]);
            }
        }
    }

    /**
     * Spawns the virtual item frames for {@code player} and sends the initial map frame using shared
     * pre-encoded {@link CachedPacket} tiles (or a minimal diff / zero map packets if the player's
     * client already cached these virtual map IDs earlier in the same dimension).
     */
    public void spawnFor(Player player, byte @Nullable [] fullCanvas) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUuid();
        viewers.put(uuid, new ViewerFrameState(fullCanvas));

        int tileCount = entityIds.length;
        for (int i = 0; i < tileCount; i++) {
            player.sendPacket(spawnPackets[i]);
            player.sendPacket(metaPackets[i]);
        }

        byte[] prevClientCanvas = clientCachedCanvas.get(uuid);
        if (fullCanvas != null) {
            clientCachedCanvas.put(uuid, fullCanvas);
        } else {
            clientCachedCanvas.remove(uuid);
        }

        if (fullCanvas != null && prevClientCanvas == fullCanvas) {
            return;
        }
        if (fullCanvas != null && prevClientCanvas != null) {
            CachedPacket[] diffs = getOrBuildDiffPackets(prevClientCanvas, fullCanvas);
            for (int i = 0; i < diffs.length; i++) {
                player.sendPacket(diffs[i]);
            }
            return;
        }
        CachedPacket[] tiles = getOrBuildFullTilePackets(fullCanvas);
        for (int i = 0; i < tiles.length; i++) {
            player.sendPacket(tiles[i]);
        }
    }

    /**
     * Updates {@code player}'s view of this board, spawning frames if needed or sending shared
     * pre-encoded minimal dirty sub-rectangle {@link CachedPacket}s for only the changed pixels.
     */
    public void updateFor(Player player, byte[] fullCanvas) {
        if (player == null || !player.isOnline() || fullCanvas == null) {
            return;
        }
        UUID uuid = player.getUuid();
        ViewerFrameState state = viewers.get(uuid);
        if (state == null) {
            spawnFor(player, fullCanvas);
            return;
        }
        byte[] prev = state.lastCanvasRef;
        // Fast-path: identical cached frame reference already pushed to this viewer
        if (prev == fullCanvas) {
            return;
        }
        state.lastCanvasRef = fullCanvas;
        clientCachedCanvas.put(uuid, fullCanvas);
        if (prev == null) {
            CachedPacket[] full = getOrBuildFullTilePackets(fullCanvas);
            for (int i = 0; i < full.length; i++) {
                player.sendPacket(full[i]);
            }
            return;
        }

        CachedPacket[] diffs = getOrBuildDiffPackets(prev, fullCanvas);
        for (int i = 0; i < diffs.length; i++) {
            player.sendPacket(diffs[i]);
        }
    }

    private CachedPacket[] getOrBuildFullTilePackets(byte @Nullable [] fullCanvas) {
        if (fullCanvas == null) {
            CachedPacket[] empty = this.emptyTilePackets;
            if (empty == null) {
                empty = prebuildStaticTilePackets(null);
                this.emptyTilePackets = empty;
            }
            return empty;
        }
        CanvasRefKey key = new CanvasRefKey(fullCanvas);
        synchronized (fullFramePacketCache) {
            CachedPacket[] cached = fullFramePacketCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        CachedPacket[] built = prebuildStaticTilePackets(fullCanvas);
        synchronized (fullFramePacketCache) {
            fullFramePacketCache.put(key, built);
        }
        return built;
    }

    private CachedPacket[] getOrBuildDiffPackets(byte[] prevCanvas, byte[] nextCanvas) {
        CanvasTransitionKey key = new CanvasTransitionKey(prevCanvas, nextCanvas);
        synchronized (diffPacketCache) {
            CachedPacket[] cached = diffPacketCache.get(key);
            if (cached != null) {
                return cached;
            }
        }
        int widthPx = geometry.pixelWidth();
        List<CachedPacket> changed = new ArrayList<>(entityIds.length);
        int idx = 0;
        for (int row = 0; row < geometry.heightTiles(); row++) {
            for (int col = 0; col < geometry.widthTiles(); col++, idx++) {
                MapDataPacket diff = computeCanvasTileDiffPacket(mapIds[idx], prevCanvas, nextCanvas, widthPx, col, row);
                if (diff != null) {
                    changed.add(new CachedPacket(diff));
                }
            }
        }
        CachedPacket[] built = changed.toArray(CachedPacket[]::new);
        synchronized (diffPacketCache) {
            diffPacketCache.put(key, built);
        }
        return built;
    }

    private static @Nullable MapDataPacket computeCanvasTileDiffPacket(
            int mapId,
            byte[] prevCanvas,
            byte[] nextCanvas,
            int canvasWidthPx,
            int col,
            int row
    ) {
        int baseX = col * TILE_SIZE;
        int baseY = row * TILE_SIZE;

        int minX = TILE_SIZE;
        int minY = TILE_SIZE;
        int maxX = -1;
        int maxY = -1;

        for (int y = 0; y < TILE_SIZE; y++) {
            int rowOff = (baseY + y) * canvasWidthPx + baseX;
            for (int x = 0; x < TILE_SIZE; x++) {
                if (prevCanvas[rowOff + x] != nextCanvas[rowOff + x]) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < 0) {
            return null;
        }
        int w = maxX - minX + 1;
        int h = maxY - minY + 1;
        byte[] patch = new byte[w * h];
        for (int y = 0; y < h; y++) {
            int srcOff = (baseY + minY + y) * canvasWidthPx + (baseX + minX);
            System.arraycopy(nextCanvas, srcOff, patch, y * w, w);
        }
        return new MapDataPacket(
                mapId,
                (byte) 0,
                true,
                false,
                List.of(),
                new MapDataPacket.ColorContent((byte) w, (byte) h, (byte) minX, (byte) minY, patch)
        );
    }

    /**
     * Despawns all virtual item frames for {@code player}.
     */
    public void despawnFor(Player player) {
        if (player == null) return;
        UUID uuid = player.getUuid();
        if (!viewers.containsKey(uuid)) {
            return;
        }
        if (viewers.remove(uuid) != null && player.isOnline()) {
            player.sendPacket(destroyPacket);
        }
    }

    public void forgetViewer(UUID playerId) {
        viewers.remove(playerId);
        clientCachedCanvas.remove(playerId);
        staticMapsCached.remove(playerId);
    }

    /**
     * Despawns this display for all currently viewing online players.
     */
    public void despawnAll() {
        List<UUID> ids = new ArrayList<>(viewers.keySet());
        viewers.clear();
        clientCachedCanvas.clear();
        staticMapsCached.clear();
        for (UUID uuid : ids) {
            Player p = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
            if (p != null && p.isOnline()) {
                p.sendPacket(destroyPacket);
            }
        }
    }

    /**
     * Computes a minimal sub-rectangle {@link MapDataPacket} for tile {@code (col, row)} while updating
     * {@code prevTile} in place. Returns {@code null} when every pixel in the tile is unchanged.
     * Package-visible for unit testing.
     */
    static @Nullable MapDataPacket computeTileDiffPacket(
            int mapId,
            byte[] prevTile,
            byte[] fullCanvas,
            int canvasWidthPx,
            int col,
            int row
    ) {
        int baseX = col * TILE_SIZE;
        int baseY = row * TILE_SIZE;

        int minX = TILE_SIZE;
        int minY = TILE_SIZE;
        int maxX = -1;
        int maxY = -1;

        for (int y = 0; y < TILE_SIZE; y++) {
            int srcRow = (baseY + y) * canvasWidthPx + baseX;
            int dstRow = y * TILE_SIZE;
            for (int x = 0; x < TILE_SIZE; x++) {
                byte next = fullCanvas[srcRow + x];
                if (prevTile[dstRow + x] != next) {
                    prevTile[dstRow + x] = next;
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }

        if (maxX < minX) {
            return null;
        }

        int subW = maxX - minX + 1;
        int subH = maxY - minY + 1;
        byte[] subData;
        if (subW == TILE_SIZE && subH == TILE_SIZE) {
            subData = prevTile.clone();
        } else {
            subData = new byte[subW * subH];
            for (int y = 0; y < subH; y++) {
                System.arraycopy(prevTile, (minY + y) * TILE_SIZE + minX, subData, y * subW, subW);
            }
        }

        MapDataPacket.ColorContent content = new MapDataPacket.ColorContent(
                (byte) subW,
                (byte) subH,
                (byte) minX,
                (byte) minY,
                subData
        );
        return new MapDataPacket(mapId, (byte) 0, true, false, List.of(), content);
    }

    private static byte[] extractTile(byte @Nullable [] fullCanvas, int canvasWidthPx, int col, int row) {
        byte[] tile = new byte[TILE_PIXELS];
        if (fullCanvas == null) {
            return tile;
        }
        int baseX = col * TILE_SIZE;
        int baseY = row * TILE_SIZE;
        for (int y = 0; y < TILE_SIZE; y++) {
            System.arraycopy(fullCanvas, (baseY + y) * canvasWidthPx + baseX, tile, y * TILE_SIZE, TILE_SIZE);
        }
        return tile;
    }

    private static MapDataPacket buildFullTilePacket(int mapId, byte[] tileData) {
        MapDataPacket.ColorContent content = new MapDataPacket.ColorContent(
                (byte) TILE_SIZE,
                (byte) TILE_SIZE,
                (byte) 0,
                (byte) 0,
                tileData
        );
        return new MapDataPacket(mapId, (byte) 0, true, false, List.of(), content);
    }
}
