package net.gahvila.aula.world;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.nbt.BinaryTag;
import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.BinaryTagTypes;
import net.kyori.adventure.nbt.ByteArrayBinaryTag;
import net.kyori.adventure.nbt.CompoundBinaryTag;
import net.kyori.adventure.nbt.DoubleBinaryTag;
import net.kyori.adventure.nbt.FloatBinaryTag;
import net.kyori.adventure.nbt.IntArrayBinaryTag;
import net.kyori.adventure.nbt.ListBinaryTag;
import net.kyori.adventure.nbt.NumberBinaryTag;
import net.kyori.adventure.nbt.StringBinaryTag;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.codec.Codec;
import net.minestom.server.codec.Result;
import net.minestom.server.codec.Transcoder;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.CoordConversion;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityCreature;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.EquipmentSlot;
import net.minestom.server.entity.LivingEntity;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.ai.EntityAIGroupBuilder;
import net.minestom.server.entity.metadata.AgeableMobMeta;
import net.minestom.server.entity.metadata.EntityMeta;
import net.minestom.server.entity.metadata.animal.CowMeta;
import net.minestom.server.entity.metadata.animal.CowVariant;
import net.minestom.server.entity.metadata.animal.tameable.ParrotMeta;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.entity.metadata.display.BlockDisplayMeta;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.entity.metadata.display.TextDisplayMeta;
import net.minestom.server.entity.metadata.other.ArmorStandMeta;
import net.minestom.server.entity.metadata.other.ItemFrameMeta;
import net.minestom.server.entity.metadata.other.PaintingMeta;
import net.minestom.server.entity.metadata.other.PaintingVariant;
import net.minestom.server.event.EventListener;
import net.minestom.server.event.instance.InstanceChunkLoadEvent;
import net.minestom.server.instance.Chunk;
import net.minestom.server.instance.InstanceContainer;
import net.minestom.server.instance.block.Block;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.packet.server.CachedPacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;
import net.minestom.server.registry.RegistryKey;
import net.minestom.server.registry.RegistryTranscoder;
import net.minestom.server.tag.Tag;
import net.minestom.server.utils.Direction;
import net.minestom.server.utils.Rotation;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Loads Anvil entity region files ({@code entities/*.mca}) and referenced map art files
 * ({@code data/minecraft/maps/<id>.dat}) for a Minestom {@link InstanceContainer}.
 *
 * <p>Entities are indexed by chunk coordinate on world attach and spawned automatically when
 * each chunk loads (and immediately for already-loaded chunks). Supports item frames, glow item
 * frames (with map-art packet sync), paintings, block/item/text displays, armor stands, passive
 * mobs (cows, sniffers, parrots including invisible leashed rope parrots), and generic fallback entities.</p>
 */
public final class WorldEntityLoader {

    private static final Logger LOGGER = LoggerFactory.getLogger(WorldEntityLoader.class);

    public static final Tag<Byte> WORLD_ENTITY = Tag.Byte("aula:world_entity");

    /**
     * Zero-overhead entity subclass for completely static decorative world entities
     * (item frames, glow item frames, paintings, block/item/text displays, leash knots).
     * Eliminates per-tick physics/collision {@code ChunkCache} allocations, {@code EntityTickEvent}
     * dispatch, and 1 Hz redundant {@code EntityPositionSyncPacket}/{@code EntityVelocityPacket} spam
     * while preserving full {@code EntityTracker} viewer spawning, metadata, and leash rendering.
     */
    private static final class StaticWorldEntity extends Entity {
        StaticWorldEntity(EntityType entityType) {
            super(entityType);
            setNoGravity(true);
            setHasPhysics(false);
            setSynchronizationTicks(Long.MAX_VALUE);
        }

        @Override
        public void tick(long time) {
            // Static world decor: never moves, collides, or changes state
        }
    }

    /**
     * Zero-overhead living entity subclass for immobile decorative mobs and armor stands
     * (armor stands, NoAI/NoGravity mobs, leashed rope parrots, passive non-AI display mobs).
     */
    private static final class StaticWorldLivingEntity extends LivingEntity {
        StaticWorldLivingEntity(EntityType entityType) {
            super(entityType);
            setNoGravity(true);
            setHasPhysics(false);
            setSynchronizationTicks(Long.MAX_VALUE);
        }

        @Override
        public void tick(long time) {
            // Static living world decor: never moves, takes damage, or needs periodic position/velocity sync
        }
    }

    private record RawMapArt(int mapId, byte scale, boolean locked, byte[] colors) {
    }

    private record SpawnedEntity(Entity entity, CompletableFuture<Void> ready) {
    }

    private final Path worldRoot;
    private final Map<Long, List<CompoundBinaryTag>> entitiesByChunk = new ConcurrentHashMap<>();
    private final Set<Long> spawnedChunks = ConcurrentHashMap.newKeySet();
    private final Map<Long, Entity> leashKnotsByBlock = new ConcurrentHashMap<>();
    private final Map<Integer, RawMapArt> rawMapArt = new ConcurrentHashMap<>();
    private final Map<Integer, CachedPacket> mapPackets = new ConcurrentHashMap<>();
    private volatile boolean mapPacketsBuilt = false;
    private volatile @Nullable RegistryTranscoder<BinaryTag> nbtTranscoder;

    private @Nullable EventListener<InstanceChunkLoadEvent> chunkLoadListener;
    private int indexedEntityCount = 0;

    public WorldEntityLoader(Path worldRoot) {
        this.worldRoot = worldRoot;
        scanEntityRegions();
    }

    private void ensureMapPacketsBuilt() {
        if (mapPacketsBuilt || rawMapArt.isEmpty()) {
            return;
        }
        synchronized (this) {
            if (mapPacketsBuilt) {
                return;
            }
            for (RawMapArt art : rawMapArt.values()) {
                MapDataPacket.ColorContent content = new MapDataPacket.ColorContent(
                        (byte) 128, (byte) 128, (byte) 0, (byte) 0, art.colors()
                );
                mapPackets.put(art.mapId(), new CachedPacket(
                        new MapDataPacket(art.mapId(), art.scale(), art.locked(), false, List.of(), content)));
            }
            rawMapArt.clear();
            mapPacketsBuilt = true;
        }
    }

    private RegistryTranscoder<BinaryTag> getNbtTranscoder() {
        RegistryTranscoder<BinaryTag> transcoder = this.nbtTranscoder;
        if (transcoder == null) {
            transcoder = new RegistryTranscoder<>(Transcoder.NBT, MinecraftServer.process());
            this.nbtTranscoder = transcoder;
        }
        return transcoder;
    }

    public int getIndexedEntityCount() {
        return indexedEntityCount;
    }

    public int getLoadedMapCount() {
        return mapPacketsBuilt ? mapPackets.size() : rawMapArt.size();
    }

    /**
     * Attaches this loader to {@code instance}, spawning entities in any already-loaded chunks
     * and listening for future {@link InstanceChunkLoadEvent}s.
     */
    public void attach(InstanceContainer instance) {
        detach(instance);
        ensureMapPacketsBuilt();
        this.chunkLoadListener = EventListener.of(InstanceChunkLoadEvent.class, event -> {
            if (event.getInstance() == instance) {
                spawnChunkEntities(instance, event.getChunkX(), event.getChunkZ());
            }
        });
        instance.eventNode().addListener(chunkLoadListener);

        // Spawn entities for any chunks that are already loaded
        for (Chunk chunk : new ArrayList<>(instance.getChunks())) {
            if (chunk.isLoaded()) {
                spawnChunkEntities(instance, chunk.getChunkX(), chunk.getChunkZ());
            }
        }
    }

    public void detach(InstanceContainer instance) {
        if (chunkLoadListener != null) {
            instance.eventNode().removeListener(chunkLoadListener);
            chunkLoadListener = null;
        }
    }

    /**
     * Removes all world-loaded entities currently in {@code instance} (used before an in-place resync).
     */
    public static void clearWorldEntities(InstanceContainer instance) {
        for (Entity entity : new ArrayList<>(instance.getEntities())) {
            if (entity.hasTag(WORLD_ENTITY)) {
                entity.remove();
            }
        }
    }

    /**
     * Sends all map-art {@link MapDataPacket}s referenced by this world's item frames to {@code player}.
     */
    public void sendMapsTo(Player player) {
        ensureMapPacketsBuilt();
        if (player == null || !player.isOnline() || mapPackets.isEmpty()) {
            return;
        }
        for (CachedPacket packet : mapPackets.values()) {
            player.sendPacket(packet);
        }
    }

    // --- Scanning Anvil entities/*.mca & maps/*.dat ---

    private void scanEntityRegions() {
        Path entitiesDir = resolveEntitiesDir(worldRoot);
        if (entitiesDir == null) {
            return;
        }

        Set<Integer> referencedMapIds = ConcurrentHashMap.newKeySet();
        AtomicInteger totalEntities = new AtomicInteger(0);

        try (Stream<Path> files = Files.list(entitiesDir)) {
            List<Path> mcaFiles = files
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".mca"))
                    .sorted()
                    .toList();

            mcaFiles.parallelStream().forEach(mca ->
                    totalEntities.addAndGet(readMcaFile(mca, referencedMapIds)));
        } catch (IOException ex) {
            LOGGER.warn("[Entities] Failed scanning {}: {}", entitiesDir, ex.getMessage());
        }

        this.indexedEntityCount = totalEntities.get();

        if (!referencedMapIds.isEmpty()) {
            loadMapArtFiles(referencedMapIds);
        }

        LOGGER.info("[Entities] Indexed {} entities across {} chunks (and {} map-art files) from {}",
                this.indexedEntityCount, entitiesByChunk.size(), rawMapArt.size(), worldRoot);
    }

    private int readMcaFile(Path mcaPath, Set<Integer> referencedMapIds) {
        int count = 0;
        byte[] data;
        try {
            data = Files.readAllBytes(mcaPath);
        } catch (IOException ex) {
            LOGGER.warn("[Entities] Failed reading {}: {}", mcaPath, ex.getMessage());
            return 0;
        }
        if (data.length < 8192) {
            return 0;
        }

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
            ByteArrayInputStream bais = new ByteArrayInputStream(data, offset + 5, length - 1);
            try (InputStream in = switch (compression) {
                case 1 -> new GZIPInputStream(bais);
                case 2 -> new InflaterInputStream(bais);
                case 3 -> bais;
                default -> null;
            }) {
                if (in == null) continue;
                CompoundBinaryTag chunkRoot = BinaryTagIO.unlimitedReader().read(in);
                ListBinaryTag entities = chunkRoot.getList("Entities", BinaryTagTypes.COMPOUND);
                if (entities.size() == 0) continue;

                int[] position = chunkRoot.getIntArray("Position");
                int fallbackCx = position.length >= 2 ? position[0] : 0;
                int fallbackCz = position.length >= 2 ? position[1] : 0;

                for (BinaryTag tag : entities) {
                    if (!(tag instanceof CompoundBinaryTag entityTag)) continue;
                    // Respect Paper/Bukkit invisible-by-default plugin helper displays
                    if (entityTag.keySet().contains("Bukkit.visibleByDefault")
                            && entityTag.getByte("Bukkit.visibleByDefault", (byte) 1) == 0) {
                        continue;
                    }
                    // Collect map IDs from item frames / glow item frames
                    collectReferencedMapId(entityTag, referencedMapIds);

                    int[] bp = entityTag.getIntArray("block_pos");
                    Pos pos = readPos(entityTag);
                    int cx = bp.length >= 3
                            ? CoordConversion.globalToChunk(bp[0])
                            : (pos != null ? CoordConversion.globalToChunk(pos.blockX()) : fallbackCx);
                    int cz = bp.length >= 3
                            ? CoordConversion.globalToChunk(bp[2])
                            : (pos != null ? CoordConversion.globalToChunk(pos.blockZ()) : fallbackCz);
                    long chunkKey = CoordConversion.chunkIndex(cx, cz);
                    List<CompoundBinaryTag> chunkList = entitiesByChunk.computeIfAbsent(
                            chunkKey, k -> Collections.synchronizedList(new ArrayList<>()));
                    chunkList.add(entityTag);
                    count++;
                }
            } catch (Exception ex) {
                LOGGER.warn("[Entities] Skipping malformed chunk entry in {}: {}", mcaPath.getFileName(), ex.getMessage());
            }
        }
        return count;
    }

    private static void collectReferencedMapId(CompoundBinaryTag entityTag, Set<Integer> out) {
        CompoundBinaryTag item = entityTag.getCompound("Item");
        if (item.size() == 0) return;
        CompoundBinaryTag components = item.getCompound("components");
        if (components.size() == 0) return;
        BinaryTag mapIdTag = components.get("minecraft:map_id");
        if (mapIdTag instanceof NumberBinaryTag num) {
            out.add(num.intValue());
        }
    }

    private void loadMapArtFiles(Set<Integer> mapIds) {
        Path modernMapsDir = worldRoot.resolve("data").resolve("minecraft").resolve("maps");
        Path legacyMapsDir = worldRoot.resolve("data");

        mapIds.parallelStream().forEach(mapId -> {
            Path file = modernMapsDir.resolve(mapId + ".dat");
            if (!Files.isRegularFile(file)) {
                file = legacyMapsDir.resolve("map_" + mapId + ".dat");
            }
            if (!Files.isRegularFile(file)) {
                return;
            }
            try {
                CompoundBinaryTag root = BinaryTagIO.unlimitedReader().read(file, BinaryTagIO.Compression.GZIP);
                CompoundBinaryTag mapData = root.getCompound("data");
                BinaryTag colorsTag = mapData.get("colors");
                if (!(colorsTag instanceof ByteArrayBinaryTag byteArray)) {
                    return;
                }
                byte[] colors = byteArray.value();
                if (colors.length != 128 * 128) {
                    return;
                }
                byte scale = mapData.getByte("scale", (byte) 0);
                boolean locked = mapData.getByte("locked", (byte) 1) != 0;
                rawMapArt.put(mapId, new RawMapArt(mapId, scale, locked, colors));
            } catch (Exception ex) {
                LOGGER.debug("[Entities] Failed reading map file {}: {}", file, ex.getMessage());
            }
        });
    }

    private static @Nullable Path resolveEntitiesDir(Path worldRoot) {
        Path modern = worldRoot.resolve("dimensions").resolve("minecraft").resolve("overworld").resolve("entities");
        if (Files.isDirectory(modern)) {
            return modern;
        }
        Path legacy = worldRoot.resolve("entities");
        if (Files.isDirectory(legacy)) {
            return legacy;
        }
        return null;
    }

    // --- Spawning Chunk Entities ---

    private void spawnChunkEntities(InstanceContainer instance, int chunkX, int chunkZ) {
        long chunkKey = CoordConversion.chunkIndex(chunkX, chunkZ);
        List<CompoundBinaryTag> list = entitiesByChunk.get(chunkKey);
        if (list == null || list.isEmpty()) {
            return;
        }
        if (!spawnedChunks.add(chunkKey)) {
            return;
        }
        for (CompoundBinaryTag tag : list) {
            try {
                spawnEntityFromNbt(instance, tag, null);
            } catch (Exception ex) {
                LOGGER.warn("[Entities] Failed spawning entity {}: {}", tag.getString("id", "?"), ex.getMessage());
            }
        }
    }

    private @Nullable SpawnedEntity spawnEntityFromNbt(InstanceContainer instance, CompoundBinaryTag tag, @Nullable Pos inheritedPos) {
        if (tag.keySet().contains("Bukkit.visibleByDefault")
                && readInt(tag, "Bukkit.visibleByDefault", 1) == 0) {
            return null;
        }
        String idStr = tag.getString("id");
        if (idStr.isBlank()) return null;
        EntityType type = EntityType.fromKey(idStr);
        if (type == null || type == EntityType.PLAYER) return null;

        Pos pos = readPos(tag);
        if (pos == null) pos = inheritedPos;
        if (pos == null) return null;
        float[] rot = readRotation(tag);
        Pos spawnPos = pos.withView(rot[0], rot[1]);

        // For ItemFrames & Paintings, use exact block_pos anchor so the client aligns them pixel-perfectly
        if (type == EntityType.ITEM_FRAME || type == EntityType.GLOW_ITEM_FRAME || type == EntityType.PAINTING) {
            int[] bp = tag.getIntArray("block_pos");
            if (bp.length >= 3) {
                spawnPos = new Pos(bp[0], bp[1], bp[2], rot[0], rot[1]);
            }
        }

        boolean isLiving = isLivingEntityType(type);
        boolean noAi = readBool(tag, "NoAI", false);
        boolean hasLeash = tag.keySet().contains("leash");

        Entity entity;
        if (type == EntityType.COW && !noAi && !hasLeash) {
            EntityCreature cow = new EntityCreature(EntityType.COW);
            // Reduce idle periodic position/velocity sync to once every 10s; live walks still sync smoothly
            cow.setSynchronizationTicks(200L);
            cow.addAIGroup(new EntityAIGroupBuilder()
                    .addGoalSelector(new SimplePastureCowGoal(cow, spawnPos))
                    .build());
            entity = cow;
        } else if (!isLiving) {
            entity = new StaticWorldEntity(type);
        } else {
            // Non-cow living world entities (armor stands, leashed rope parrots, passive sniffers, NoAI mobs)
            // are stationary lobby decorations already at their saved resting coordinates.
            entity = new StaticWorldLivingEntity(type);
        }
        entity.setTag(WORLD_ENTITY, (byte) 1);

        EntityMeta meta = entity.getEntityMeta();
        meta.setNotifyAboutChanges(false);
        try {
            if (readBool(tag, "Silent", false)) {
                meta.setSilent(true);
            }
            if (readBool(tag, "Invisible", false) || hasInvisibilityEffect(tag)) {
                meta.setInvisible(true);
            }
            if (readBool(tag, "Glowing", false)) {
                meta.setHasGlowingEffect(true);
            }
            if (readBool(tag, "HasVisualFire", false)) {
                meta.setOnFire(true);
            }
            if (readBool(tag, "CustomNameVisible", false)) {
                meta.setCustomNameVisible(true);
            }
            BinaryTag customNameTag = tag.get("CustomName");
            if (customNameTag != null) {
                Component customName = decodeComponent(customNameTag);
                if (customName != null) {
                    entity.set(DataComponents.CUSTOM_NAME, customName);
                }
            }

            if (entity instanceof LivingEntity living) {
                living.setInvulnerable(true);
                applyEquipment(living, tag);
            }

            if (meta instanceof AgeableMobMeta ageable) {
                if (readInt(tag, "Age", 0) < 0) {
                    ageable.setBaby(true);
                }
            }

            // Type-specific hydration
            if (meta instanceof ItemFrameMeta frameMeta) {
                hydrateItemFrame(frameMeta, tag);
            } else if (meta instanceof PaintingMeta paintingMeta) {
                hydratePainting(entity, paintingMeta, tag);
            } else if (meta instanceof BlockDisplayMeta blockDisplayMeta) {
                hydrateAbstractDisplay(blockDisplayMeta, tag);
                hydrateBlockDisplay(blockDisplayMeta, tag);
            } else if (meta instanceof ItemDisplayMeta itemDisplayMeta) {
                hydrateAbstractDisplay(itemDisplayMeta, tag);
                hydrateItemDisplay(itemDisplayMeta, tag);
            } else if (meta instanceof TextDisplayMeta textDisplayMeta) {
                hydrateAbstractDisplay(textDisplayMeta, tag);
                hydrateTextDisplay(textDisplayMeta, tag);
            } else if (meta instanceof ArmorStandMeta armorStandMeta) {
                hydrateArmorStand(armorStandMeta, tag);
            } else if (meta instanceof ParrotMeta parrotMeta) {
                hydrateParrot(entity, parrotMeta, tag);
            } else if (meta instanceof CowMeta cowMeta) {
                hydrateCow(entity, tag);
            }
        } finally {
            meta.setNotifyAboutChanges(true);
        }

        CompletableFuture<Void> entityReady = entity.setInstance(instance, spawnPos);

        // Attach leash knot if the entity has a block leash (e.g. decorative cables/ropes)
        if (hasLeash) {
            attachBlockLeash(instance, entity, tag.get("leash"));
        }

        // Recursively hydrate and mount nested Passengers (e.g. Axiom / BDStudio display rigs)
        ListBinaryTag passengers = tag.getList("Passengers", BinaryTagTypes.COMPOUND);
        if (passengers.size() > 0) {
            for (BinaryTag pTag : passengers) {
                if (pTag instanceof CompoundBinaryTag passengerCompound) {
                    SpawnedEntity passenger = spawnEntityFromNbt(instance, passengerCompound, spawnPos);
                    if (passenger != null) {
                        CompletableFuture.allOf(entityReady, passenger.ready()).thenRun(() -> {
                            if (entity.getInstance() != null && passenger.entity().getInstance() == entity.getInstance()) {
                                entity.addPassenger(passenger.entity());
                            }
                        });
                    }
                }
            }
        }
        return new SpawnedEntity(entity, entityReady);
    }

    private void hydrateItemFrame(ItemFrameMeta meta, CompoundBinaryTag tag) {
        int facing = tag.getByte("Facing", (byte) 3) & 0xFF;
        Direction[] dirs = Direction.values();
        meta.setDirection(facing < dirs.length ? dirs[facing] : Direction.SOUTH);

        int itemRot = tag.getByte("ItemRotation", (byte) 0) & 7;
        Rotation[] rots = Rotation.values();
        if (itemRot < rots.length) {
            meta.setRotation(rots[itemRot]);
        }

        CompoundBinaryTag itemTag = tag.getCompound("Item");
        if (itemTag.size() > 0) {
            ItemStack item = decodeItemStack(itemTag);
            if (item != null && !item.isAir()) {
                meta.setItem(item);
            }
        }
    }

    private void hydratePainting(Entity entity, PaintingMeta meta, CompoundBinaryTag tag) {
        int facing = tag.getByte("facing", (byte) 0) & 3;
        meta.setDirection(Direction.HORIZONTAL[facing]);

        String variantStr = tag.getString("variant");
        if (!variantStr.isBlank()) {
            RegistryKey<PaintingVariant> key = MinecraftServer.getPaintingVariantRegistry().getKey(Key.key(variantStr));
            if (key != null) {
                entity.set(DataComponents.PAINTING_VARIANT, key);
            }
        }
    }

    private void hydrateAbstractDisplay(AbstractDisplayMeta meta, CompoundBinaryTag tag) {
        String billboard = tag.getString("billboard", "fixed").toUpperCase(Locale.ROOT);
        try {
            meta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.valueOf(billboard));
        } catch (IllegalArgumentException ignored) {
        }

        meta.setViewRange(readFloat(tag, "view_range", 1.0f));
        meta.setShadowRadius(readFloat(tag, "shadow_radius", 0.0f));
        meta.setShadowStrength(readFloat(tag, "shadow_strength", 1.0f));
        meta.setWidth(readFloat(tag, "width", 0.0f));
        meta.setHeight(readFloat(tag, "height", 0.0f));
        meta.setGlowColorOverride(readInt(tag, "glow_color_override", -1));
        meta.setTransformationInterpolationDuration(readInt(tag, "interpolation_duration", 0));
        meta.setPosRotInterpolationDuration(clamp(readInt(tag, "teleport_duration", 0), 0, 59));

        BinaryTag brightnessTag = tag.get("brightness");
        if (brightnessTag == null) {
            brightnessTag = tag.get("brightness_override");
        }
        if (brightnessTag instanceof CompoundBinaryTag brightness) {
            BinaryTag blockTag = brightness.get("block");
            BinaryTag skyTag = brightness.get("sky");
            if (blockTag instanceof NumberBinaryTag || skyTag instanceof NumberBinaryTag) {
                int block = blockTag instanceof NumberBinaryTag n ? clamp(n.intValue(), 0, 15) : 0;
                int sky = skyTag instanceof NumberBinaryTag n ? clamp(n.intValue(), 0, 15) : 0;
                meta.setBrightness(block, sky);
            }
        } else if (brightnessTag instanceof NumberBinaryTag packed) {
            int val = packed.intValue();
            if (val >= 0) {
                meta.setBrightnessOverride(val);
            }
        }

        BinaryTag transTag = tag.get("transformation");
        if (transTag instanceof CompoundBinaryTag trans) {
            float[] translation = readFloatList(trans.getList("translation"), 3);
            if (translation != null) {
                meta.setTranslation(new Vec(translation[0], translation[1], translation[2]));
            }
            float[] scale = readFloatList(trans.getList("scale"), 3);
            if (scale != null) {
                meta.setScale(new Vec(scale[0], scale[1], scale[2]));
            }
            float[] leftRot = readQuaternion(trans.get("left_rotation"));
            if (leftRot != null) {
                meta.setLeftRotation(leftRot);
            }
            float[] rightRot = readQuaternion(trans.get("right_rotation"));
            if (rightRot != null) {
                meta.setRightRotation(rightRot);
            }
        }
    }

    private void hydrateBlockDisplay(BlockDisplayMeta meta, CompoundBinaryTag tag) {
        CompoundBinaryTag bs = tag.getCompound("block_state");
        if (bs.size() == 0) return;
        String name = bs.getString("Name");
        if (name.isBlank()) return;
        Block block = Block.fromKey(name);
        if (block == null) return;

        CompoundBinaryTag propsTag = bs.getCompound("Properties");
        if (propsTag.size() > 0) {
            Map<String, String> props = new HashMap<>();
            for (String k : propsTag.keySet()) {
                BinaryTag v = propsTag.get(k);
                if (v instanceof StringBinaryTag s) {
                    props.put(k, s.value());
                }
            }
            if (!props.isEmpty()) {
                block = block.withProperties(props);
            }
        }
        meta.setBlockState(block);
    }

    private void hydrateItemDisplay(ItemDisplayMeta meta, CompoundBinaryTag tag) {
        CompoundBinaryTag itemTag = tag.getCompound("item");
        if (itemTag.size() > 0) {
            ItemStack item = decodeItemStack(itemTag);
            if (item != null && !item.isAir()) {
                meta.setItemStack(item);
            }
        }
        String ctx = tag.getString("item_display", "none").toUpperCase(Locale.ROOT);
        try {
            meta.setDisplayContext(ItemDisplayMeta.DisplayContext.valueOf(ctx));
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void hydrateTextDisplay(TextDisplayMeta meta, CompoundBinaryTag tag) {
        BinaryTag textTag = tag.get("text");
        if (textTag != null) {
            Component comp = decodeComponent(textTag);
            if (comp != null) {
                meta.setText(comp);
            }
        }
        meta.setLineWidth(readInt(tag, "line_width", 200));
        meta.setBackgroundColor(readInt(tag, "background", 0x40000000));
        meta.setTextOpacity(readByte(tag, "text_opacity", (byte) -1));
        meta.setShadow(readBool(tag, "shadow", false));
        meta.setSeeThrough(readBool(tag, "see_through", false));
        meta.setUseDefaultBackground(readBool(tag, "default_background", false));

        String alignment = tag.getString("alignment", "center").toUpperCase(Locale.ROOT);
        try {
            meta.setAlignment(TextDisplayMeta.Alignment.valueOf(alignment));
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void hydrateArmorStand(ArmorStandMeta meta, CompoundBinaryTag tag) {
        meta.setSmall(tag.getByte("Small", (byte) 0) != 0);
        meta.setHasArms(tag.getByte("ShowArms", (byte) 0) != 0);
        meta.setHasNoBasePlate(tag.getByte("NoBasePlate", (byte) 0) != 0);
        meta.setMarker(tag.getByte("Marker", (byte) 0) != 0);

        CompoundBinaryTag pose = tag.getCompound("Pose");
        if (pose.size() > 0) {
            float[] head = readFloatList(pose.getList("Head"), 3);
            if (head != null) meta.setHeadRotation(new Vec(head[0], head[1], head[2]));
            float[] body = readFloatList(pose.getList("Body"), 3);
            if (body != null) meta.setBodyRotation(new Vec(body[0], body[1], body[2]));
            float[] leftArm = readFloatList(pose.getList("LeftArm"), 3);
            if (leftArm != null) meta.setLeftArmRotation(new Vec(leftArm[0], leftArm[1], leftArm[2]));
            float[] rightArm = readFloatList(pose.getList("RightArm"), 3);
            if (rightArm != null) meta.setRightArmRotation(new Vec(rightArm[0], rightArm[1], rightArm[2]));
            float[] leftLeg = readFloatList(pose.getList("LeftLeg"), 3);
            if (leftLeg != null) meta.setLeftLegRotation(new Vec(leftLeg[0], leftLeg[1], leftLeg[2]));
            float[] rightLeg = readFloatList(pose.getList("RightLeg"), 3);
            if (rightLeg != null) meta.setRightLegRotation(new Vec(rightLeg[0], rightLeg[1], rightLeg[2]));
        }
    }

    private void hydrateParrot(Entity entity, ParrotMeta meta, CompoundBinaryTag tag) {
        int variant = tag.getInt("Variant", 0);
        ParrotMeta.Color[] colors = ParrotMeta.Color.values();
        if (variant >= 0 && variant < colors.length) {
            entity.set(DataComponents.PARROT_VARIANT, colors[variant]);
        }
        if (tag.getByte("Sitting", (byte) 0) != 0) {
            meta.setSitting(true);
        }
    }

    private void hydrateCow(Entity entity, CompoundBinaryTag tag) {
        String variantStr = tag.getString("variant");
        if (!variantStr.isBlank()) {
            RegistryKey<CowVariant> key = MinecraftServer.getCowVariantRegistry().getKey(Key.key(variantStr));
            if (key != null) {
                entity.set(DataComponents.COW_VARIANT, key);
            }
        }
    }

    private void applyEquipment(LivingEntity living, CompoundBinaryTag tag) {
        CompoundBinaryTag equipment = tag.getCompound("equipment");
        if (equipment.size() > 0) {
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                CompoundBinaryTag slotItem = equipment.getCompound(slot.nbtName());
                if (slotItem.size() > 0) {
                    ItemStack decoded = decodeItemStack(slotItem);
                    if (decoded != null && !decoded.isAir()) {
                        living.setEquipment(slot, decoded);
                    }
                }
            }
        }
    }

    private void attachBlockLeash(InstanceContainer instance, Entity entity, @Nullable BinaryTag leashTag) {
        int[] blockCoords = null;
        if (leashTag instanceof IntArrayBinaryTag arr && arr.value().length >= 3) {
            blockCoords = arr.value();
        } else if (leashTag instanceof CompoundBinaryTag c && c.keySet().contains("X")) {
            blockCoords = new int[]{c.getInt("X"), c.getInt("Y"), c.getInt("Z")};
        }
        if (blockCoords == null) return;

        int lx = blockCoords[0];
        int ly = blockCoords[1];
        int lz = blockCoords[2];
        long key = (((long) lx & 0x3FFFFFFL) << 38) | (((long) lz & 0x3FFFFFFL) << 12) | (ly & 0xFFFL);
        Entity knot = leashKnotsByBlock.computeIfAbsent(key, k -> {
            Entity created = new StaticWorldEntity(EntityType.LEASH_KNOT);
            created.setTag(WORLD_ENTITY, (byte) 1);
            created.setInstance(instance, new Pos(lx + 0.5, ly + 0.375, lz + 0.5));
            return created;
        });
        entity.setLeashHolder(knot);
    }

    // --- Codec & NBT Helpers ---

    private @Nullable ItemStack decodeItemStack(CompoundBinaryTag itemTag) {
        try {
            Result<ItemStack> res = ItemStack.CODEC.decode(getNbtTranscoder(), itemTag);
            if (res instanceof Result.Ok<ItemStack>(ItemStack stack)) {
                return stack;
            }
        } catch (Exception ignored) {
        }
        // Fallback: material + count + map_id if full component patch had an unsupported plugin component
        String id = itemTag.getString("id");
        if (id.isBlank()) return null;
        var mat = net.minestom.server.item.Material.fromKey(id);
        if (mat == null) return null;
        int count = Math.max(1, itemTag.getInt("count", 1));
        ItemStack.Builder b = ItemStack.builder(mat).amount(count);
        CompoundBinaryTag comps = itemTag.getCompound("components");
        if (comps.size() > 0 && comps.get("minecraft:map_id") instanceof NumberBinaryTag mid) {
            b.set(DataComponents.MAP_ID, mid.intValue());
        }
        return b.build();
    }

    private @Nullable Component decodeComponent(BinaryTag tag) {
        try {
            Result<Component> res = Codec.COMPONENT.decode(getNbtTranscoder(), tag);
            if (res instanceof Result.Ok<Component>(Component comp)) {
                return comp;
            }
        } catch (Exception ignored) {
        }
        if (tag instanceof StringBinaryTag s) {
            return Component.text(s.value());
        }
        return null;
    }

    private static boolean hasInvisibilityEffect(CompoundBinaryTag tag) {
        ListBinaryTag effects = tag.getList("active_effects", BinaryTagTypes.COMPOUND);
        for (BinaryTag ef : effects) {
            if (ef instanceof CompoundBinaryTag c && "minecraft:invisibility".equals(c.getString("id"))) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable Pos readPos(CompoundBinaryTag tag) {
        ListBinaryTag pos = tag.getList("Pos");
        if (pos.size() < 3) return null;
        double x = toDouble(pos.get(0));
        double y = toDouble(pos.get(1));
        double z = toDouble(pos.get(2));
        return new Pos(x, y, z);
    }

    private static float[] readRotation(CompoundBinaryTag tag) {
        ListBinaryTag rot = tag.getList("Rotation");
        if (rot.size() < 2) return new float[]{0f, 0f};
        return new float[]{toFloat(rot.get(0)), toFloat(rot.get(1))};
    }

    private static float @Nullable [] readFloatList(ListBinaryTag list, int expectedLen) {
        if (list.size() < expectedLen) return null;
        float[] out = new float[expectedLen];
        for (int i = 0; i < expectedLen; i++) {
            out[i] = toFloat(list.get(i));
        }
        return out;
    }

    private static float @Nullable [] readQuaternion(@Nullable BinaryTag tag) {
        if (tag instanceof ListBinaryTag list) {
            return readFloatList(list, 4);
        }
        if (tag instanceof CompoundBinaryTag compound) {
            float[] axis = readFloatList(compound.getList("axis"), 3);
            BinaryTag angleTag = compound.get("angle");
            if (axis != null && angleTag instanceof NumberBinaryTag angleNum) {
                double len = Math.sqrt(axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2]);
                if (len > 1e-6) {
                    double half = angleNum.doubleValue() * 0.5;
                    double s = Math.sin(half) / len;
                    return new float[]{
                            (float) (axis[0] * s),
                            (float) (axis[1] * s),
                            (float) (axis[2] * s),
                            (float) Math.cos(half)
                    };
                }
            }
        }
        return null;
    }

    private static int readInt(CompoundBinaryTag tag, String key, int defaultValue) {
        BinaryTag value = tag.get(key);
        return value instanceof NumberBinaryTag n ? n.intValue() : defaultValue;
    }

    private static float readFloat(CompoundBinaryTag tag, String key, float defaultValue) {
        BinaryTag value = tag.get(key);
        return value instanceof NumberBinaryTag n ? n.floatValue() : defaultValue;
    }

    private static byte readByte(CompoundBinaryTag tag, String key, byte defaultValue) {
        BinaryTag value = tag.get(key);
        return value instanceof NumberBinaryTag n ? n.byteValue() : defaultValue;
    }

    private static boolean readBool(CompoundBinaryTag tag, String key, boolean defaultValue) {
        BinaryTag value = tag.get(key);
        return value instanceof NumberBinaryTag n ? n.byteValue() != 0 : defaultValue;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double toDouble(BinaryTag tag) {
        if (tag instanceof DoubleBinaryTag d) return d.value();
        if (tag instanceof NumberBinaryTag n) return n.doubleValue();
        return 0.0;
    }

    private static float toFloat(BinaryTag tag) {
        if (tag instanceof FloatBinaryTag f) return f.value();
        if (tag instanceof NumberBinaryTag n) return n.floatValue();
        return 0f;
    }

    private static boolean isLivingEntityType(EntityType type) {
        return type != EntityType.ITEM_FRAME
                && type != EntityType.GLOW_ITEM_FRAME
                && type != EntityType.PAINTING
                && type != EntityType.BLOCK_DISPLAY
                && type != EntityType.ITEM_DISPLAY
                && type != EntityType.TEXT_DISPLAY
                && type != EntityType.INTERACTION
                && type != EntityType.LEASH_KNOT
                && type != EntityType.ITEM
                && type != EntityType.END_CRYSTAL
                && type != EntityType.EXPERIENCE_ORB
                && type != EntityType.MARKER
                && !type.key().value().endsWith("_boat")
                && !type.key().value().endsWith("_raft")
                && !type.key().value().endsWith("minecart");
    }
}
