package net.gahvila.aula.minigames.kokkikerho.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoLoc;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.*;
import net.gahvila.aula.minigames.kokkikerho.model.PickupMode;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Persists and indexes Kokkikerho arena locations (schema-compatible with Paper kokkikerho_data.json).
 */
public class KokkikerhoLocationManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(KokkikerhoLocationManager.class);
    private static final String DEFAULT_WORLD = "world";

    private final Path dataFile;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private ArenaDataConfig data = new ArenaDataConfig();
    private final Map<BlockPos, StationData> stationMap = new HashMap<>();
    private final Map<BlockPos, TableData> dropOffTableMap = new HashMap<>();
    private final Map<String, TableData> tablesById = new LinkedHashMap<>();

    public KokkikerhoLocationManager(Path dataFolder) {
        this.dataFile = dataFolder.resolve("kokkikerho_data.json");
    }

    public void load() {
        try {
            if (dataFile.getParent() != null) {
                Files.createDirectories(dataFile.getParent());
            }
            if (Files.notExists(dataFile)) {
                this.data = new ArenaDataConfig();
                save();
            } else {
                String json = Files.readString(dataFile, StandardCharsets.UTF_8);
                ArenaDataConfig loaded = gson.fromJson(json, ArenaDataConfig.class);
                this.data = loaded != null ? loaded : new ArenaDataConfig();
            }
        } catch (IOException ex) {
            LOGGER.error("Kokkikerhon sijaintien lataus epäonnistui: {}", ex.getMessage());
            this.data = new ArenaDataConfig();
        }
        rebuildIndexes();
    }

    public void save() {
        try {
            if (dataFile.getParent() != null) {
                Files.createDirectories(dataFile.getParent());
            }
            Files.writeString(dataFile, gson.toJson(data), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.error("Kokkikerhon sijaintien tallennus epäonnistui: {}", ex.getMessage());
        }
    }

    private void rebuildIndexes() {
        stationMap.clear();
        dropOffTableMap.clear();
        tablesById.clear();

        if (data.stations == null) data.stations = new ArrayList<>();
        if (data.pickupSpots == null) data.pickupSpots = new ArrayList<>();
        if (data.workbenchRegions == null) data.workbenchRegions = new ArrayList<>();
        if (data.tables == null) data.tables = new ArrayList<>();

        for (StationData station : data.stations) {
            if (station.type != null && station.location != null) {
                stationMap.put(station.location, station);
            }
        }
        for (PickupSpotData spot : data.pickupSpots) {
            if (spot.id == null || spot.id.isBlank()) {
                spot.id = UUID.randomUUID().toString().substring(0, 8);
            }
            if (spot.ingredientIds == null) {
                spot.ingredientIds = new ArrayList<>();
            }
            if (spot.ingredientIds.isEmpty() && spot.ingredientId != null && !spot.ingredientId.isBlank()) {
                spot.ingredientIds.add(spot.ingredientId);
            }
            spot.ingredientId = null;
        }
        for (WorkbenchRegionData wb : data.workbenchRegions) {
            if (wb.id == null || wb.id.isBlank()) {
                wb.id = UUID.randomUUID().toString().substring(0, 8);
            }
        }
        for (TableData table : data.tables) {
            if (table.tableId == null) continue;
            tablesById.put(table.tableId, table);
            if (table.dropOffLocation != null) {
                dropOffTableMap.put(table.dropOffLocation, table);
            }
        }
    }

    // --- Order Printer ---

    public void setOrderPrinter(Pos spawnPos, @Nullable Point clickedBlock) {
        data.orderPrinterLocation = ExactPos.fromPos(DEFAULT_WORLD, spawnPos);
        data.orderPrinterBlock = clickedBlock != null ? BlockPos.fromPoint(DEFAULT_WORLD, clickedBlock) : null;
        save();
    }

    public boolean clearOrderPrinter() {
        boolean had = data.orderPrinterLocation != null || data.orderPrinterBlock != null;
        data.orderPrinterLocation = null;
        data.orderPrinterBlock = null;
        if (had) save();
        return had;
    }

    public @Nullable Pos getOrderPrinterPos() {
        return data.orderPrinterLocation != null ? data.orderPrinterLocation.toPos() : null;
    }

    public @Nullable BlockPos getOrderPrinterBlockPos() {
        return data.orderPrinterBlock;
    }

    public boolean isOrderPrinterBlock(@Nullable Point point) {
        return point != null && data.orderPrinterBlock != null && data.orderPrinterBlock.matches(point);
    }

    // --- Stations ---

    public boolean addStation(KokkikerhoLoc type, Point blockPos) {
        BlockPos pos = BlockPos.fromPoint(DEFAULT_WORLD, blockPos);
        boolean replaced = data.stations.removeIf(s -> pos.equals(s.location));
        data.stations.add(new StationData(type, pos));
        rebuildIndexes();
        save();
        return replaced;
    }

    public @Nullable StationData removeStationAt(@Nullable Point blockPos) {
        if (blockPos == null) return null;
        BlockPos pos = BlockPos.fromPoint(DEFAULT_WORLD, blockPos);
        Iterator<StationData> it = data.stations.iterator();
        while (it.hasNext()) {
            StationData station = it.next();
            if (pos.equals(station.location)) {
                it.remove();
                rebuildIndexes();
                save();
                return station;
            }
        }
        return null;
    }

    public @Nullable StationData getStationAt(@Nullable Point blockPos) {
        if (blockPos == null) return null;
        return stationMap.get(BlockPos.fromPoint(DEFAULT_WORLD, blockPos));
    }

    public List<StationData> getAllStations() {
        return Collections.unmodifiableList(data.stations);
    }

    // --- Pickup Spots ---

    public record PickupUpdateResult(PickupSpotData spot, boolean updatedExisting) {
    }

    public PickupUpdateResult addOrAppendPickupSpot(Point p1, Point p2, List<String> ingredientIds, PickupMode mode) {
        PickupSpotData candidate = buildSpot(p1, p2, ingredientIds, mode);
        for (PickupSpotData existing : data.pickupSpots) {
            if (existing.matchesBounds(candidate)) {
                mergeIngredients(existing.ingredientIds, ingredientIds);
                existing.mode = mode;
                save();
                return new PickupUpdateResult(existing, true);
            }
        }
        data.pickupSpots.add(candidate);
        save();
        return new PickupUpdateResult(candidate, false);
    }

    public PickupUpdateResult setOrReplacePickupSpot(Point p1, Point p2, List<String> ingredientIds, PickupMode mode) {
        PickupSpotData candidate = buildSpot(p1, p2, ingredientIds, mode);
        boolean replaced = data.pickupSpots.removeIf(existing ->
                existing.matchesBounds(candidate)
                        || existing.isContainedWithin(candidate.minX, candidate.minY, candidate.minZ,
                        candidate.maxX, candidate.maxY, candidate.maxZ));
        data.pickupSpots.add(candidate);
        save();
        return new PickupUpdateResult(candidate, replaced);
    }

    public @Nullable PickupSpotData replacePickupSpotById(String spotId, List<String> ingredientIds, PickupMode mode) {
        PickupSpotData spot = getPickupSpotById(spotId);
        if (spot == null) return null;
        spot.ingredientIds = new ArrayList<>();
        mergeIngredients(spot.ingredientIds, ingredientIds);
        spot.ingredientId = null;
        spot.mode = mode;
        save();
        return spot;
    }

    public @Nullable PickupSpotData removePickupSpotById(String spotId) {
        Iterator<PickupSpotData> it = data.pickupSpots.iterator();
        while (it.hasNext()) {
            PickupSpotData spot = it.next();
            if (spot.id != null && spot.id.equalsIgnoreCase(spotId)) {
                it.remove();
                save();
                return spot;
            }
        }
        return null;
    }

    public @Nullable PickupSpotData removePickupSpotAt(@Nullable Point point) {
        PickupSpotData spot = getPickupSpotAt(point);
        if (spot == null) return null;
        data.pickupSpots.remove(spot);
        save();
        return spot;
    }

    public @Nullable PickupSpotData getPickupSpotById(String spotId) {
        if (spotId == null) return null;
        for (PickupSpotData spot : data.pickupSpots) {
            if (spot.id != null && spot.id.equalsIgnoreCase(spotId)) {
                return spot;
            }
        }
        return null;
    }

    public List<String> getPickupSpotIds() {
        List<String> ids = new ArrayList<>();
        for (PickupSpotData spot : data.pickupSpots) {
            if (spot.id != null) ids.add(spot.id);
        }
        return ids;
    }

    private PickupSpotData buildSpot(Point p1, Point p2, List<String> ingredientIds, PickupMode mode) {
        PickupSpotData spot = new PickupSpotData();
        spot.id = UUID.randomUUID().toString().substring(0, 8);
        spot.world = DEFAULT_WORLD;
        spot.minX = Math.min(p1.blockX(), p2.blockX());
        spot.minY = Math.min(p1.blockY(), p2.blockY());
        spot.minZ = Math.min(p1.blockZ(), p2.blockZ());
        spot.maxX = Math.max(p1.blockX(), p2.blockX());
        spot.maxY = Math.max(p1.blockY(), p2.blockY());
        spot.maxZ = Math.max(p1.blockZ(), p2.blockZ());
        spot.ingredientIds = new ArrayList<>();
        mergeIngredients(spot.ingredientIds, ingredientIds);
        spot.mode = mode;
        return spot;
    }

    private static void mergeIngredients(List<String> target, List<String> additions) {
        for (String add : additions) {
            boolean exists = false;
            for (String existing : target) {
                if (existing.equalsIgnoreCase(add)) {
                    exists = true;
                    break;
                }
            }
            if (!exists) {
                target.add(add);
            }
        }
    }

    public @Nullable PickupSpotData getPickupSpotAt(@Nullable Point point) {
        if (point == null) return null;
        for (int i = data.pickupSpots.size() - 1; i >= 0; i--) {
            PickupSpotData spot = data.pickupSpots.get(i);
            if (spot.contains(point)) {
                return spot;
            }
        }
        return null;
    }

    public @Nullable PickupSpotData getPickupSpotByNpc(@Nullable String npcName) {
        if (npcName == null || npcName.isBlank()) return null;
        for (int i = data.pickupSpots.size() - 1; i >= 0; i--) {
            PickupSpotData spot = data.pickupSpots.get(i);
            if (spot.npcName != null && spot.npcName.equalsIgnoreCase(npcName)) {
                return spot;
            }
        }
        return null;
    }

    public boolean setPickupNpc(String spotId, @Nullable String npcName) {
        for (PickupSpotData spot : data.pickupSpots) {
            if (spot.id != null && spot.id.equalsIgnoreCase(spotId)) {
                spot.npcName = (npcName == null || npcName.isBlank()) ? null : npcName.trim();
                save();
                return true;
            }
        }
        return false;
    }

    public List<PickupSpotData> getAllPickupSpots() {
        return Collections.unmodifiableList(data.pickupSpots);
    }

    // --- Workbench Regions ---

    public WorkbenchRegionData addWorkbenchRegion(Point p1, Point p2) {
        WorkbenchRegionData wb = new WorkbenchRegionData();
        wb.id = UUID.randomUUID().toString().substring(0, 8);
        wb.world = DEFAULT_WORLD;
        wb.minX = Math.min(p1.blockX(), p2.blockX());
        wb.minY = Math.min(p1.blockY(), p2.blockY());
        wb.minZ = Math.min(p1.blockZ(), p2.blockZ());
        wb.maxX = Math.max(p1.blockX(), p2.blockX());
        wb.maxY = Math.max(p1.blockY(), p2.blockY());
        wb.maxZ = Math.max(p1.blockZ(), p2.blockZ());

        data.stations.removeIf(st -> st.type == KokkikerhoLoc.KOKOONPANO
                && st.location != null
                && st.location.x >= wb.minX && st.location.x <= wb.maxX
                && st.location.y >= wb.minY && st.location.y <= wb.maxY
                && st.location.z >= wb.minZ && st.location.z <= wb.maxZ);

        data.workbenchRegions.removeIf(existing ->
                existing.minX == wb.minX && existing.minY == wb.minY && existing.minZ == wb.minZ
                        && existing.maxX == wb.maxX && existing.maxY == wb.maxY && existing.maxZ == wb.maxZ);

        data.workbenchRegions.add(wb);
        rebuildIndexes();
        save();
        return wb;
    }

    public @Nullable WorkbenchRegionData getWorkbenchRegionAt(@Nullable Point point) {
        if (point == null) return null;
        for (int i = data.workbenchRegions.size() - 1; i >= 0; i--) {
            WorkbenchRegionData wb = data.workbenchRegions.get(i);
            if (wb.contains(point)) {
                return wb;
            }
        }
        return null;
    }

    public @Nullable WorkbenchRegionData removeWorkbenchRegionAt(@Nullable Point point) {
        if (point == null) return null;
        for (int i = data.workbenchRegions.size() - 1; i >= 0; i--) {
            WorkbenchRegionData wb = data.workbenchRegions.get(i);
            if (wb.contains(point)) {
                data.workbenchRegions.remove(i);
                save();
                return wb;
            }
        }
        return null;
    }

    public @Nullable WorkbenchRegionData removeWorkbenchRegionById(String id) {
        if (id == null) return null;
        for (Iterator<WorkbenchRegionData> it = data.workbenchRegions.iterator(); it.hasNext(); ) {
            WorkbenchRegionData wb = it.next();
            if (id.equalsIgnoreCase(wb.id)) {
                it.remove();
                save();
                return wb;
            }
        }
        return null;
    }

    public List<WorkbenchRegionData> getAllWorkbenchRegions() {
        return Collections.unmodifiableList(data.workbenchRegions);
    }

    public List<String> getWorkbenchRegionIds() {
        List<String> ids = new ArrayList<>();
        for (WorkbenchRegionData wb : data.workbenchRegions) {
            if (wb.id != null) ids.add(wb.id);
        }
        return ids;
    }

    // --- Delivery Tables & Customer Slots ---

    public boolean addOrUpdateTableDropOff(String tableId, Point dropOffPoint) {
        TableData existing = tablesById.get(tableId);
        BlockPos dropPos = BlockPos.fromPoint(DEFAULT_WORLD, dropOffPoint);
        boolean updated = existing != null;
        if (existing != null) {
            existing.dropOffLocation = dropPos;
        } else {
            data.tables.add(new TableData(tableId, dropPos, null, "VILLAGER"));
        }
        rebuildIndexes();
        save();
        return updated;
    }

    public boolean removeTable(String tableId) {
        boolean removed = data.tables.removeIf(t -> t.tableId != null && t.tableId.equalsIgnoreCase(tableId));
        if (removed) {
            rebuildIndexes();
            save();
        }
        return removed;
    }

    public List<TableData> getAllTables() {
        return Collections.unmodifiableList(data.tables);
    }

    public boolean setTableCustomer(String tableId, Pos customerPos, String entityTypeName) {
        TableData existing = tablesById.get(tableId);
        if (existing == null) {
            return false;
        }
        existing.customerSlotLocation = ExactPos.fromPos(DEFAULT_WORLD, customerPos);
        existing.customerEntityType = entityTypeName.toUpperCase(Locale.ROOT);
        rebuildIndexes();
        save();
        return true;
    }

    public @Nullable TableData getTable(String tableId) {
        return tableId != null ? tablesById.get(tableId) : null;
    }

    public @Nullable TableData getTableByDropOff(@Nullable Point point) {
        if (point == null) return null;
        return dropOffTableMap.get(BlockPos.fromPoint(DEFAULT_WORLD, point));
    }

    public List<TableData> getCompleteTables() {
        List<TableData> result = new ArrayList<>();
        for (TableData table : data.tables) {
            if (table.dropOffLocation != null && table.customerSlotLocation != null) {
                result.add(table);
            }
        }
        return result;
    }

    public Set<String> getTableIds() {
        return Collections.unmodifiableSet(tablesById.keySet());
    }
}
