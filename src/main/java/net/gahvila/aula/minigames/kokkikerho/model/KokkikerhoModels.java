package net.gahvila.aula.minigames.kokkikerho.model;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Gson-serializable data models for Kokkikerho recipes, ingredients, and arena locations.
 * Schema-compatible with existing Paper kokkikerho_recipes.json & kokkikerho_data.json files.
 */
public final class KokkikerhoModels {

    private KokkikerhoModels() {
    }

    public static final class IngredientStateDef {
        public String state;
        public String displayName;
        public String material;
        public List<String> lore = new ArrayList<>();
        public String prepMethod;

        public IngredientStateDef() {
        }

        public IngredientStateDef(String state, String displayName, String material, List<String> lore, String prepMethod) {
            this.state = state;
            this.displayName = displayName;
            this.material = material;
            this.lore = lore != null ? new ArrayList<>(lore) : new ArrayList<>();
            this.prepMethod = prepMethod;
        }
    }

    public static final class IngredientDef {
        public String id;
        public String rawState = "RAW";
        public List<IngredientStateDef> states = new ArrayList<>();

        public IngredientDef() {
        }

        public IngredientDef(String id, String rawState, List<IngredientStateDef> states) {
            this.id = id;
            this.rawState = rawState;
            this.states = states != null ? new ArrayList<>(states) : new ArrayList<>();
        }
    }

    public static final class ProcessingRule {
        public String inputItemId;
        public String inputState;
        public KokkikerhoLoc stationType;
        public String outputItemId;
        public String outputState;
        public double durationSeconds;
        public double burnAfterSeconds;
        public int requiredChops;

        public ProcessingRule() {
        }

        public ProcessingRule(
                String inputItemId,
                String inputState,
                KokkikerhoLoc stationType,
                String outputItemId,
                String outputState,
                double durationSeconds,
                double burnAfterSeconds,
                int requiredChops
        ) {
            this.inputItemId = inputItemId;
            this.inputState = inputState;
            this.stationType = stationType;
            this.outputItemId = outputItemId;
            this.outputState = outputState;
            this.durationSeconds = durationSeconds;
            this.burnAfterSeconds = burnAfterSeconds;
            this.requiredChops = requiredChops;
        }
    }

    public static final class RecipeIngredient {
        public String itemId;
        public String state;

        public RecipeIngredient() {
        }

        public RecipeIngredient(String itemId, String state) {
            this.itemId = itemId;
            this.state = state;
        }
    }

    public static final class RecipeDef {
        public String dishId;
        public String displayName;
        public String material;
        public List<String> lore = new ArrayList<>();
        public List<RecipeIngredient> ingredients = new ArrayList<>();
        public boolean coopOnly = false;

        public RecipeDef() {
        }

        public RecipeDef(
                String dishId,
                String displayName,
                String material,
                List<String> lore,
                List<RecipeIngredient> ingredients
        ) {
            this(dishId, displayName, material, lore, ingredients, false);
        }

        public RecipeDef(
                String dishId,
                String displayName,
                String material,
                List<String> lore,
                List<RecipeIngredient> ingredients,
                boolean coopOnly
        ) {
            this.dishId = dishId;
            this.displayName = displayName;
            this.material = material;
            this.lore = lore != null ? new ArrayList<>(lore) : new ArrayList<>();
            this.ingredients = ingredients != null ? new ArrayList<>(ingredients) : new ArrayList<>();
            this.coopOnly = coopOnly;
        }
    }

    public static final class BurntItemDef {
        public String material = "CHARCOAL";
        public String displayName = "<dark_gray>Palanut ruoka";
        public List<String> lore = List.of("<gray>Ruoka paloi pohjaan!");
    }

    public static final class RecipesConfig {
        public BurntItemDef burntItem = new BurntItemDef();
        public List<IngredientDef> ingredients = new ArrayList<>();
        public List<ProcessingRule> processingRules = new ArrayList<>();
        public List<RecipeDef> recipes = new ArrayList<>();
    }

    public static final class BlockPos {
        public String world = "world";
        public int x;
        public int y;
        public int z;

        public BlockPos() {
        }

        public BlockPos(String world, int x, int y, int z) {
            this.world = world != null ? world : "world";
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public static BlockPos fromPoint(String world, Point point) {
            return new BlockPos(world, point.blockX(), point.blockY(), point.blockZ());
        }

        public Pos toBlockPos() {
            return new Pos(x, y, z);
        }

        public Pos toCenterPos(double yOffset) {
            return new Pos(x + 0.5, y + yOffset, z + 0.5);
        }

        public boolean matches(Point point) {
            return point != null
                    && point.blockX() == x
                    && point.blockY() == y
                    && point.blockZ() == z;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof BlockPos other)) return false;
            return x == other.x && y == other.y && z == other.z;
        }

        @Override
        public int hashCode() {
            return Objects.hash(x, y, z);
        }
    }

    public static final class ExactPos {
        public String world = "world";
        public double x;
        public double y;
        public double z;
        public float yaw;
        public float pitch;

        public ExactPos() {
        }

        public ExactPos(String world, double x, double y, double z, float yaw, float pitch) {
            this.world = world != null ? world : "world";
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
        }

        public static ExactPos fromPos(String world, Pos pos) {
            return new ExactPos(world, pos.x(), pos.y(), pos.z(), pos.yaw(), pos.pitch());
        }

        public Pos toPos() {
            return new Pos(x, y, z, yaw, pitch);
        }
    }

    public static final class PickupSpotData {
        public String id;
        public String world = "world";
        public int minX;
        public int minY;
        public int minZ;
        public int maxX;
        public int maxY;
        public int maxZ;
        public List<BlockPos> exactBlocks;
        public List<String> ingredientIds = new ArrayList<>();
        public @Nullable String ingredientId;
        public PickupMode mode;
        public @Nullable String npcName;

        public PickupSpotData() {
        }

        public List<String> getEffectiveIngredientIds() {
            if (ingredientIds != null && !ingredientIds.isEmpty()) {
                return ingredientIds;
            }
            if (ingredientId != null && !ingredientId.isBlank()) {
                return List.of(ingredientId);
            }
            return List.of();
        }

        public boolean matchesBounds(PickupSpotData other) {
            if (other == null) {
                return false;
            }
            return minX == other.minX && minY == other.minY && minZ == other.minZ
                    && maxX == other.maxX && maxY == other.maxY && maxZ == other.maxZ
                    && Objects.equals(exactBlocks, other.exactBlocks);
        }

        public boolean isContainedWithin(int oMinX, int oMinY, int oMinZ, int oMaxX, int oMaxY, int oMaxZ) {
            return minX >= oMinX && minY >= oMinY && minZ >= oMinZ
                    && maxX <= oMaxX && maxY <= oMaxY && maxZ <= oMaxZ;
        }

        public boolean contains(Point point) {
            if (point == null) {
                return false;
            }
            int bx = point.blockX();
            int by = point.blockY();
            int bz = point.blockZ();
            if (bx < minX || bx > maxX || by < minY || by > maxY || bz < minZ || bz > maxZ) {
                return false;
            }
            if (exactBlocks != null && !exactBlocks.isEmpty()) {
                for (BlockPos pos : exactBlocks) {
                    if (pos.x == bx && pos.y == by && pos.z == bz) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        }
    }

    public static final class StationData {
        public KokkikerhoLoc type;
        public BlockPos location;

        public StationData() {
        }

        public StationData(KokkikerhoLoc type, BlockPos location) {
            this.type = type;
            this.location = location;
        }
    }

    public static final class TableData {
        public String tableId;
        public BlockPos dropOffLocation;
        public ExactPos customerSlotLocation;
        public String customerEntityType = "VILLAGER";

        public TableData() {
        }

        public TableData(String tableId, BlockPos dropOffLocation, ExactPos customerSlotLocation, String customerEntityType) {
            this.tableId = tableId;
            this.dropOffLocation = dropOffLocation;
            this.customerSlotLocation = customerSlotLocation;
            this.customerEntityType = customerEntityType;
        }
    }

    public static final class WorkbenchRegionData {
        public String id;
        public String world = "world";
        public int minX;
        public int minY;
        public int minZ;
        public int maxX;
        public int maxY;
        public int maxZ;
        public List<BlockPos> exactBlocks;

        public WorkbenchRegionData() {
        }

        public boolean contains(Point point) {
            if (point == null) {
                return false;
            }
            int bx = point.blockX();
            int by = point.blockY();
            int bz = point.blockZ();
            if (bx < minX || bx > maxX || by < minY || by > maxY || bz < minZ || bz > maxZ) {
                return false;
            }
            if (exactBlocks != null && !exactBlocks.isEmpty()) {
                for (BlockPos pos : exactBlocks) {
                    if (pos.x == bx && pos.y == by && pos.z == bz) {
                        return true;
                    }
                }
                return false;
            }
            return true;
        }

        public BlockPos getAnchorBlockPos() {
            return new BlockPos(world, (minX + maxX) / 2, maxY, (minZ + maxZ) / 2);
        }

        public Pos getLabelPos() {
            return new Pos((minX + maxX) / 2.0 + 0.5, maxY + 1.15, (minZ + maxZ) / 2.0 + 0.5);
        }
    }

    public static final class ArenaDataConfig {
        public ExactPos orderPrinterLocation;
        public BlockPos orderPrinterBlock;
        public List<StationData> stations = new ArrayList<>();
        public List<PickupSpotData> pickupSpots = new ArrayList<>();
        public List<WorkbenchRegionData> workbenchRegions = new ArrayList<>();
        public List<TableData> tables = new ArrayList<>();
    }
}
