package net.gahvila.aula.minigames.kokkikerho.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoKeys;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoLoc;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.*;
import net.gahvila.gahvilacore.i18n.Language;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.entity.Player;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.recipe.Ingredient;
import net.minestom.server.recipe.Recipe;
import net.minestom.server.recipe.RecipeBookCategory;
import net.minestom.server.recipe.RecipeManager;
import net.minestom.server.recipe.display.RecipeDisplay;
import net.minestom.server.recipe.display.SlotDisplay;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static net.gahvila.aula.core.MiniMessageUtils.toUndecoratedMM;

/**
 * Dynamic JSON-backed registry for Kokkikerho ingredients, processing rules, and recipes.
 */
public class KokkikerhoRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(KokkikerhoRegistry.class);

    private final Path recipesFile;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private RecipesConfig config = new RecipesConfig();
    private final Map<String, IngredientDef> ingredientsById = new LinkedHashMap<>();
    private final Map<String, IngredientStateDef> statesByKey = new HashMap<>();
    private final Map<String, ProcessingRule> rulesByKey = new HashMap<>();
    private final Map<String, RecipeDef> recipesById = new LinkedHashMap<>();
    private final List<Recipe> registeredMinestomRecipes = new ArrayList<>();
    private final Map<RecipeDisplay, String> displayToDishId = new IdentityHashMap<>();

    public KokkikerhoRegistry(Path dataFolder) {
        this.recipesFile = dataFolder.resolve("kokkikerho_recipes.json");
    }

    public void load() {
        loadConfigOnly();
        registerMinestomRecipes();
    }

    /**
     * Loads and indexes {@code kokkikerho_recipes.json} without touching Minestom registries,
     * allowing safe background preloading before {@code MinecraftServer.init()}.
     */
    public void loadConfigOnly() {
        try {
            if (recipesFile.getParent() != null) {
                Files.createDirectories(recipesFile.getParent());
            }
            if (Files.notExists(recipesFile)) {
                this.config = createDefaultConfig();
                save();
            } else {
                String json = Files.readString(recipesFile, StandardCharsets.UTF_8);
                RecipesConfig loaded = gson.fromJson(json, RecipesConfig.class);
                this.config = loaded != null ? loaded : createDefaultConfig();
                if (mergeMissingDefaults()) {
                    save();
                }
            }
        } catch (IOException ex) {
            LOGGER.error("Kokkikerhon reseptien lataus epäonnistui: {}", ex.getMessage());
            this.config = createDefaultConfig();
        }
        rebuildIndexes();
    }

    public synchronized void unregisterMinestomRecipes() {
        RecipeManager recipeManager = MinecraftServer.getRecipeManager();
        if (recipeManager != null) {
            for (Recipe recipe : registeredMinestomRecipes) {
                recipeManager.removeRecipe(recipe);
            }
        }
        registeredMinestomRecipes.clear();
        displayToDishId.clear();
    }

    /**
     * Registers all Kokkikerho recipes in Minestom's {@link RecipeManager} so they appear inside the
     * vanilla crafting table Recipe Book with their exact custom prepared ingredients and dish outputs.
     */
    public synchronized void registerMinestomRecipes() {
        unregisterMinestomRecipes();
        RecipeManager recipeManager = MinecraftServer.getRecipeManager();
        if (recipeManager == null) {
            return;
        }
        int registered = 0;
        for (RecipeDef recipeDef : recipesById.values()) {
            ItemStack result = createDishItem(recipeDef.dishId);
            if (result == null || recipeDef.ingredients == null || recipeDef.ingredients.isEmpty()) {
                continue;
            }
            if (recipeDef.ingredients.size() > 9) {
                LOGGER.warn("Resepti '{}' ylittää 9 ainesosan rajan, ohitetaan.", recipeDef.dishId);
                continue;
            }
            List<SlotDisplay> ingredientDisplays = new ArrayList<>(recipeDef.ingredients.size());
            List<Ingredient> craftingRequirements = new ArrayList<>(recipeDef.ingredients.size());
            boolean valid = true;
            for (RecipeIngredient ing : recipeDef.ingredients) {
                ItemStack reqItem = createIngredientItem(ing.itemId, ing.state);
                if (reqItem == null) {
                    LOGGER.warn("Tuntematon ainesosa {}:{} reseptissä {}", ing.itemId, ing.state, recipeDef.dishId);
                    valid = false;
                    break;
                }
                ingredientDisplays.add(new SlotDisplay.ItemStack(reqItem));
                craftingRequirements.add(new Ingredient(reqItem.material()));
            }
            if (!valid) {
                continue;
            }

            RecipeDisplay.CraftingShapeless display = new RecipeDisplay.CraftingShapeless(
                    ingredientDisplays,
                    new SlotDisplay.ItemStack(result),
                    new SlotDisplay.Item(Material.CRAFTING_TABLE)
            );
            List<RecipeDisplay> displays = List.of(display);
            List<Ingredient> requirements = List.copyOf(craftingRequirements);

            Recipe recipe = new Recipe() {
                @Override
                public List<RecipeDisplay> createRecipeDisplays() {
                    return displays;
                }

                @Override
                public RecipeBookCategory recipeBookCategory() {
                    return RecipeBookCategory.CRAFTING_MISC;
                }

                @Override
                public List<Ingredient> craftingRequirements() {
                    return requirements;
                }
            };

            recipeManager.addRecipe(recipe);
            registeredMinestomRecipes.add(recipe);
            displayToDishId.put(display, recipeDef.dishId);
            registered++;
        }

        // Push updated recipe book to any already-online players (e.g. after /kokkikerho reload)
        for (Player player : MinecraftServer.getConnectionManager().getOnlinePlayers()) {
            if (player.isOnline()) {
                player.refreshRecipes();
            }
        }
        LOGGER.info("[Kokkikerho] Registered {} recipes in Minestom Recipe Book.", registered);
    }

    public synchronized @Nullable String getDishIdForDisplay(@Nullable RecipeDisplay display) {
        return display != null ? displayToDishId.get(display) : null;
    }

    public void save() {
        try {
            if (recipesFile.getParent() != null) {
                Files.createDirectories(recipesFile.getParent());
            }
            Files.writeString(recipesFile, gson.toJson(config), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOGGER.error("Kokkikerhon reseptien tallennus epäonnistui: {}", ex.getMessage());
        }
    }

    private void rebuildIndexes() {
        ingredientsById.clear();
        statesByKey.clear();
        rulesByKey.clear();
        recipesById.clear();

        if (config.burntItem == null) {
            config.burntItem = new BurntItemDef();
        }
        for (IngredientDef def : config.ingredients) {
            if (def.id == null || def.id.isBlank()) continue;
            ingredientsById.put(def.id, def);
            for (IngredientStateDef stateDef : def.states) {
                statesByKey.put(stateKey(def.id, stateDef.state), stateDef);
            }
        }
        for (ProcessingRule rule : config.processingRules) {
            if (rule.inputItemId == null || rule.inputState == null || rule.stationType == null) continue;
            rulesByKey.put(ruleKey(rule.inputItemId, rule.inputState, rule.stationType), rule);
        }
        for (RecipeDef recipe : config.recipes) {
            if (recipe.dishId == null || recipe.dishId.isBlank()) continue;
            recipesById.put(recipe.dishId, recipe);
        }
    }

    // --- Lookups ---

    public Set<String> getIngredientIds() {
        return Collections.unmodifiableSet(ingredientsById.keySet());
    }

    public @Nullable IngredientDef getIngredient(String itemId) {
        return itemId != null ? ingredientsById.get(itemId) : null;
    }

    public @Nullable IngredientStateDef getStateDef(String itemId, String state) {
        if (itemId == null || state == null) return null;
        return statesByKey.get(stateKey(itemId, state));
    }

    public @Nullable ProcessingRule getProcessingRule(String itemId, String state, KokkikerhoLoc stationType) {
        if (itemId == null || state == null || stationType == null) return null;
        return rulesByKey.get(ruleKey(itemId, state, stationType));
    }

    public @Nullable RecipeDef getRecipe(String dishId) {
        return dishId != null ? recipesById.get(dishId) : null;
    }

    public List<RecipeDef> getAllRecipes() {
        return List.copyOf(recipesById.values());
    }

    public @Nullable RecipeDef getRandomRecipe(Random random, boolean isCoop) {
        List<RecipeDef> all = getAllRecipes();
        if (all.isEmpty()) return null;

        if (!isCoop) {
            List<RecipeDef> soloPool = all.stream().filter(r -> !r.coopOnly).toList();
            if (!soloPool.isEmpty()) {
                return soloPool.get(random.nextInt(soloPool.size()));
            }
        }
        return all.get(random.nextInt(all.size()));
    }

    // --- Item Creation ---

    public @Nullable ItemStack createRawIngredientItem(String itemId) {
        IngredientDef def = ingredientsById.get(itemId);
        if (def == null) return null;
        return createIngredientItem(def.id, def.rawState);
    }

    public @Nullable ItemStack createIngredientItem(String itemId, String state) {
        IngredientStateDef stateDef = getStateDef(itemId, state);
        if (stateDef == null) return null;

        Material material = parseMaterial(stateDef.material, Material.PAPER);
        ItemStack.Builder b = ItemStack.builder(material)
                .set(DataComponents.ITEM_NAME, toUndecoratedMM(stateDef.displayName))
                .set(KokkikerhoKeys.ITEM_ID, itemId)
                .set(KokkikerhoKeys.INGREDIENT_ID, itemId)
                .set(KokkikerhoKeys.STATE, state)
                .set(KokkikerhoKeys.MATCH_ITEM, (byte) 1);

        if (stateDef.lore != null && !stateDef.lore.isEmpty()) {
            List<Component> lore = stateDef.lore.stream().map(line -> toUndecoratedMM(line)).toList();
            b.set(DataComponents.LORE, lore);
        }
        return b.build();
    }

    public ItemStack createBurntItem() {
        BurntItemDef burnt = config.burntItem != null ? config.burntItem : new BurntItemDef();
        Material material = parseMaterial(burnt.material, Material.CHARCOAL);
        ItemStack.Builder b = ItemStack.builder(material)
                .set(DataComponents.ITEM_NAME, toUndecoratedMM(burnt.displayName))
                .set(KokkikerhoKeys.ITEM_ID, "palanut")
                .set(KokkikerhoKeys.STATE, "BURNT")
                .set(KokkikerhoKeys.MATCH_ITEM, (byte) 1);
        if (burnt.lore != null && !burnt.lore.isEmpty()) {
            b.set(DataComponents.LORE, burnt.lore.stream().map(line -> toUndecoratedMM(line)).toList());
        }
        return b.build();
    }

    public @Nullable ItemStack createDishItem(String dishId) {
        RecipeDef def = recipesById.get(dishId);
        if (def == null) return null;

        Material material = parseMaterial(def.material, Material.RABBIT_STEW);
        ItemStack.Builder b = ItemStack.builder(material)
                .set(DataComponents.ITEM_NAME, toUndecoratedMM(def.displayName))
                .set(KokkikerhoKeys.DISH_ID, def.dishId)
                .set(KokkikerhoKeys.ITEM_ID, def.dishId)
                .set(KokkikerhoKeys.STATE, "FINISHED")
                .set(KokkikerhoKeys.MATCH_ITEM, (byte) 1);
        if (def.lore != null && !def.lore.isEmpty()) {
            b.set(DataComponents.LORE, def.lore.stream().map(line -> toUndecoratedMM(line)).toList());
        }
        return b.build();
    }

    public ItemStack createOrderSlipItem(RecipeDef recipe, String tableId) {
        return ItemStack.builder(Material.PAPER)
                .set(DataComponents.CUSTOM_NAME, toUndecoratedMM("<gold><b>Tilaus:</b> <white>" + stripTags(recipe.displayName)))
                .set(DataComponents.LORE, List.of(
                        toUndecoratedMM("<gray>Pöytä: <yellow>#" + tableId),
                        toUndecoratedMM("<yellow>Poimi aloittaaksesi!")
                ))
                .set(KokkikerhoKeys.ORDER_SLIP, (byte) 1)
                .set(KokkikerhoKeys.MATCH_ITEM, (byte) 1)
                .build();
    }

    public ItemStack createVirtualOrderMapItem(int virtualMapId, RecipeDef recipe, String tableId) {
        return createVirtualOrderMapItem(virtualMapId, recipe, tableId, Language.DEFAULT);
    }

    public ItemStack createVirtualOrderMapItem(int virtualMapId, RecipeDef recipe, String tableId, Language lang) {
        return ItemStack.builder(Material.FILLED_MAP)
                .set(DataComponents.CUSTOM_NAME, toUndecoratedMM(AulaLang.pick(lang,
                        "<gold><b>Tilauskuitti:</b> <white>" + stripTags(recipe.displayName),
                        "<gold><b>Order Receipt:</b> <white>" + stripTags(recipe.displayName))))
                .set(DataComponents.LORE, List.of(
                        toUndecoratedMM(AulaLang.pick(lang, "<gray>Pöytä: <yellow>#" + tableId, "<gray>Table: <yellow>#" + tableId)),
                        toUndecoratedMM(AulaLang.pick(lang, "<gray>Pidä kädessä nähdäksesi ohjeen", "<gray>Hold in hand to view instructions"))
                ))
                .set(DataComponents.MAP_ID, virtualMapId)
                .set(KokkikerhoKeys.ORDER_MAP, (byte) 1)
                .set(KokkikerhoKeys.MATCH_ITEM, (byte) 1)
                .build();
    }

    public ItemStack createLeaveItem() {
        return createLeaveItem(Language.DEFAULT);
    }

    public ItemStack createLeaveItem(Language lang) {
        return ItemStack.builder(Material.BARRIER)
                .set(DataComponents.CUSTOM_NAME, toUndecoratedMM(AulaLang.pick(lang, "<b><red>Poistu", "<b><red>Leave")))
                .set(KokkikerhoKeys.LEAVE_ITEM, (byte) 1)
                .set(KokkikerhoKeys.MATCH_ITEM, (byte) 1)
                .build();
    }

    // --- Tag Inspection ---

    public @Nullable String getItemId(@Nullable ItemStack item) {
        if (item == null || item.isAir()) return null;
        String id = item.getTag(KokkikerhoKeys.ITEM_ID);
        return id != null ? id : item.getTag(KokkikerhoKeys.INGREDIENT_ID);
    }

    public @Nullable String getItemState(@Nullable ItemStack item) {
        if (item == null || item.isAir()) return null;
        return item.getTag(KokkikerhoKeys.STATE);
    }

    public @Nullable String getDishId(@Nullable ItemStack item) {
        if (item == null || item.isAir()) return null;
        return item.getTag(KokkikerhoKeys.DISH_ID);
    }

    public boolean isOrderSlip(@Nullable ItemStack item) {
        return item != null && !item.isAir() && item.hasTag(KokkikerhoKeys.ORDER_SLIP);
    }

    public boolean isOrderMap(@Nullable ItemStack item) {
        return item != null && !item.isAir() && item.hasTag(KokkikerhoKeys.ORDER_MAP);
    }

    public boolean isLeaveItem(@Nullable ItemStack item) {
        return item != null && !item.isAir() && item.hasTag(KokkikerhoKeys.LEAVE_ITEM);
    }

    public boolean isKokkikerhoItem(@Nullable ItemStack item) {
        if (item == null || item.isAir()) return false;
        return item.hasTag(KokkikerhoKeys.MATCH_ITEM)
                || item.hasTag(KokkikerhoKeys.ITEM_ID)
                || item.hasTag(KokkikerhoKeys.DISH_ID)
                || item.hasTag(KokkikerhoKeys.ORDER_SLIP)
                || item.hasTag(KokkikerhoKeys.ORDER_MAP);
    }

    public @Nullable RecipeDef matchMatrix(@Nullable ItemStack[] matrix) {
        if (matrix == null) return null;
        List<String> present = new ArrayList<>();
        for (ItemStack slot : matrix) {
            if (slot == null || slot.isAir()) continue;
            if (getDishId(slot) != null || isOrderMap(slot) || isOrderSlip(slot)) {
                return null;
            }
            String id = getItemId(slot);
            String state = getItemState(slot);
            if (id == null || state == null) {
                return null;
            }
            present.add(stateKey(id, state));
        }
        if (present.isEmpty()) return null;
        Collections.sort(present);

        for (RecipeDef recipe : recipesById.values()) {
            if (recipe.ingredients == null || recipe.ingredients.size() != present.size()) {
                continue;
            }
            List<String> expected = new ArrayList<>(recipe.ingredients.size());
            for (RecipeIngredient ing : recipe.ingredients) {
                expected.add(stateKey(ing.itemId, ing.state));
            }
            Collections.sort(expected);
            if (present.equals(expected)) {
                return recipe;
            }
        }
        return null;
    }

    public String getPlainDisplayName(IngredientStateDef def) {
        return stripTags(def.displayName);
    }

    public String getPlainDisplayName(RecipeDef def) {
        return stripTags(def.displayName);
    }

    public static String stripTags(String miniMessage) {
        if (miniMessage == null) return "";
        return PlainTextComponentSerializer.plainText().serialize(toUndecoratedMM(miniMessage));
    }

    public static Material parseMaterial(String name, Material fallback) {
        if (name == null || name.isBlank()) return fallback;
        String clean = name.trim().toLowerCase(Locale.ROOT);
        if (!clean.contains(":")) {
            clean = "minecraft:" + clean;
        }
        Material parsed = Material.fromKey(clean);
        return parsed != null ? parsed : fallback;
    }

    private static String stateKey(String itemId, String state) {
        return itemId.toLowerCase(Locale.ROOT) + ":" + state.toUpperCase(Locale.ROOT);
    }

    private static String ruleKey(String itemId, String state, KokkikerhoLoc stationType) {
        return stateKey(itemId, state) + "@" + stationType.name();
    }

    private RecipesConfig createDefaultConfig() {
        RecipesConfig defaults = new RecipesConfig();

        defaults.ingredients.add(new IngredientDef("peruna", "RAW", List.of(
                new IngredientStateDef("RAW", "<yellow>Raaka peruna", "POTATO", List.of("<gray>Kuori leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<gold>Kuorittu peruna", "POTATO", List.of("<gray>Keitä kattilassa"), "Kuorittu"),
                new IngredientStateDef("BOILED", "<green>Keitetty peruna", "BAKED_POTATO", List.of("<gray>Valmis kokoonpanoon"), "Kuorittu + Keitetty")
        )));
        defaults.processingRules.add(new ProcessingRule("peruna", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "peruna", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("peruna", "CHOPPED", KokkikerhoLoc.KATTILA, "peruna", "BOILED", 5.0, 5.0, 0));

        defaults.ingredients.add(new IngredientDef("porkkana", "RAW", List.of(
                new IngredientStateDef("RAW", "<gold>Raaka porkkana", "CARROT", List.of("<gray>Pilkko leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<yellow>Pilkottu porkkana", "CARROT", List.of("<gray>Keitä kattilassa"), "Pilkottu"),
                new IngredientStateDef("BOILED", "<green>Keitetty porkkana", "GOLDEN_CARROT", List.of("<gray>Valmis kokoonpanoon"), "Pilkottu + Keitetty")
        )));
        defaults.processingRules.add(new ProcessingRule("porkkana", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "porkkana", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("porkkana", "CHOPPED", KokkikerhoLoc.KATTILA, "porkkana", "BOILED", 5.0, 5.0, 0));

        defaults.ingredients.add(new IngredientDef("lohi", "RAW", List.of(
                new IngredientStateDef("RAW", "<red>Raaka lohi", "SALMON", List.of("<gray>Leikkaa fileeksi leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<gold>Lohifile", "SALMON", List.of("<gray>Keitä kattilassa tai paista nuotiolla"), "Pilkottu"),
                new IngredientStateDef("BOILED", "<green>Keitetty lohi", "COOKED_SALMON", List.of("<gray>Valmis kokoonpanoon"), "Pilkottu + Keitetty"),
                new IngredientStateDef("FRIED", "<green>Paistettu lohi", "COOKED_SALMON", List.of("<gray>Valmis kokoonpanoon"), "Pilkottu + Paistettu")
        )));
        defaults.processingRules.add(new ProcessingRule("lohi", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "lohi", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("lohi", "CHOPPED", KokkikerhoLoc.KATTILA, "lohi", "BOILED", 5.0, 5.0, 0));
        defaults.processingRules.add(new ProcessingRule("lohi", "CHOPPED", KokkikerhoLoc.NUOTIO, "lohi", "FRIED", 5.0, 4.0, 0));

        defaults.ingredients.add(new IngredientDef("liha", "RAW", List.of(
                new IngredientStateDef("RAW", "<red>Raaka naudanliha", "BEEF", List.of("<gray>Muotoile lihapullaksi leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<gold>Raaka lihapulla", "BEEF", List.of("<gray>Paista uunissa tai nuotiolla"), "Pilkottu"),
                new IngredientStateDef("FRIED", "<green>Paistettu lihapulla", "COOKED_BEEF", List.of("<gray>Valmis kokoonpanoon"), "Pilkottu + Paistettu")
        )));
        defaults.processingRules.add(new ProcessingRule("liha", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "liha", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("liha", "CHOPPED", KokkikerhoLoc.UUNI, "liha", "FRIED", 6.0, 4.0, 0));
        defaults.processingRules.add(new ProcessingRule("liha", "CHOPPED", KokkikerhoLoc.NUOTIO, "liha", "FRIED", 5.0, 4.0, 0));

        defaults.ingredients.add(new IngredientDef("poro", "RAW", List.of(
                new IngredientStateDef("RAW", "<red>Raaka poronliha", "MUTTON", List.of("<gray>Vuole poro leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<gold>Vuoltu poro", "MUTTON", List.of("<gray>Paista nuotiolla"), "Vuoltu"),
                new IngredientStateDef("FRIED", "<green>Paistettu poro", "COOKED_MUTTON", List.of("<gray>Valmis kokoonpanoon"), "Vuoltu + Paistettu")
        )));
        defaults.processingRules.add(new ProcessingRule("poro", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "poro", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("poro", "CHOPPED", KokkikerhoLoc.NUOTIO, "poro", "FRIED", 5.0, 4.0, 0));

        defaults.ingredients.add(new IngredientDef("makkara", "RAW", List.of(
                new IngredientStateDef("RAW", "<red>Raaka makkara", "PORKCHOP", List.of("<gray>Viillä leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<gold>Viilletty makkara", "PORKCHOP", List.of("<gray>Grillaa nuotiolla"), "Viilletty"),
                new IngredientStateDef("FRIED", "<green>Grillimakkara", "COOKED_PORKCHOP", List.of("<gray>Valmis kokoonpanoon"), "Viilletty + Paistettu")
        )));
        defaults.processingRules.add(new ProcessingRule("makkara", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "makkara", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("makkara", "CHOPPED", KokkikerhoLoc.NUOTIO, "makkara", "FRIED", 5.0, 4.0, 0));

        defaults.ingredients.add(new IngredientDef("ruistaikina", "RAW", List.of(
                new IngredientStateDef("RAW", "<gray>Ruistaikina", "CLAY_BALL", List.of("<gray>Kauli leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<white>Kaulittu ruiskuori", "PAPER", List.of("<gray>Paista uunissa"), "Kaulittu"),
                new IngredientStateDef("BAKED", "<green>Paistettu ruiskuori", "BREAD", List.of("<gray>Valmis kokoonpanoon"), "Kaulittu + Paistettu")
        )));
        defaults.processingRules.add(new ProcessingRule("ruistaikina", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "ruistaikina", "CHOPPED", 0, 0, 5));
        defaults.processingRules.add(new ProcessingRule("ruistaikina", "CHOPPED", KokkikerhoLoc.UUNI, "ruistaikina", "BAKED", 6.0, 4.0, 0));

        defaults.ingredients.add(new IngredientDef("riisi", "RAW", List.of(
                new IngredientStateDef("RAW", "<white>Raaka riisi", "PUMPKIN_SEEDS", List.of("<gray>Keitä kattilassa"), "Raaka"),
                new IngredientStateDef("BOILED", "<green>Riisipuuro", "SUGAR", List.of("<gray>Valmis kokoonpanoon"), "Keitetty")
        )));
        defaults.processingRules.add(new ProcessingRule("riisi", "RAW", KokkikerhoLoc.KATTILA, "riisi", "BOILED", 5.0, 5.0, 0));

        defaults.ingredients.add(new IngredientDef("puolukka", "RAW", List.of(
                new IngredientStateDef("RAW", "<red>Puolukka", "SWEET_BERRIES", List.of("<gray>Survo leikkuulaudalla"), "Raaka"),
                new IngredientStateDef("CHOPPED", "<green>Puolukkahillo", "RED_DYE", List.of("<gray>Valmis kokoonpanoon"), "Pilkottu")
        )));
        defaults.processingRules.add(new ProcessingRule("puolukka", "RAW", KokkikerhoLoc.LEIKKUULAUTA, "puolukka", "CHOPPED", 0, 0, 5));

        defaults.ingredients.add(new IngredientDef("kerma", "RAW", List.of(
                new IngredientStateDef("RAW", "<white>Kerma", "WHITE_DYE", List.of("<gray>Valmis käytettäväksi kokoonpanossa"), "Valmis")
        )));

        defaults.recipes.add(new RecipeDef("lohikeitto", "<gold>Lohikeitto", "RABBIT_STEW",
                List.of("<gray>Perinteinen suomalainen lohikeitto", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("lohi", "BOILED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("porkkana", "BOILED"), new RecipeIngredient("kerma", "RAW"))));

        defaults.recipes.add(new RecipeDef("lihapullat_ja_muusi", "<gold>Lihapullat ja Muusi", "BEETROOT_SOUP",
                List.of("<gray>Mehevät lihapullat ja muusi", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("liha", "FRIED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("kerma", "RAW"), new RecipeIngredient("puolukka", "CHOPPED"))));

        defaults.recipes.add(new RecipeDef("poronkaristys", "<gold>Poronkäristys", "MUSHROOM_STEW",
                List.of("<gray>Lapin klassikko puolukkahillolla", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("poro", "FRIED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("puolukka", "CHOPPED"))));

        defaults.recipes.add(new RecipeDef("karjalanpiirakka", "<gold>Karjalanpiirakka", "PUMPKIN_PIE",
                List.of("<gray>Rukiinen karjalanpiirakka riisipuurolla", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("ruistaikina", "BAKED"), new RecipeIngredient("riisi", "BOILED"))));

        defaults.recipes.add(new RecipeDef("nuotiomakkara_annos", "<gold>Nuotiomakkara-annos", "COOKED_PORKCHOP",
                List.of("<gray>Rapea grillimakkara ja keitetty peruna", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("makkara", "FRIED"), new RecipeIngredient("peruna", "BOILED"))));

        defaults.recipes.add(new RecipeDef("lohipiirakka", "<gold>Lohipiirakka", "COOKED_COD",
                List.of("<gray>Mehevä lohipiirakka rapealla ruiskuorella", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("lohi", "FRIED"), new RecipeIngredient("ruistaikina", "BAKED"),
                        new RecipeIngredient("riisi", "BOILED"), new RecipeIngredient("kerma", "RAW"))));

        defaults.recipes.add(new RecipeDef("metsastajan_leipa", "<gold>Metsästäjän leipä", "BREAD",
                List.of("<gray>Paistettua poroa ruisleivän ja kerman kera", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("poro", "FRIED"), new RecipeIngredient("ruistaikina", "BAKED"),
                        new RecipeIngredient("kerma", "RAW"))));

        defaults.recipes.add(new RecipeDef("makkarapata", "<gold>Kermainen makkarapata", "RABBIT_STEW",
                List.of("<gray>Täyteläinen nuotiomakkarapata", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("makkara", "FRIED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("porkkana", "BOILED"), new RecipeIngredient("kerma", "RAW"))));

        defaults.recipes.add(new RecipeDef("riisipiirakka_puolukka", "<gold>Puolukkariisipiirakka", "COOKIE",
                List.of("<gray>Makea puolukkahillolla viimeistelty piirakka", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("ruistaikina", "BAKED"), new RecipeIngredient("riisi", "BOILED"),
                        new RecipeIngredient("puolukka", "CHOPPED"))));

        defaults.recipes.add(new RecipeDef("kuningaslautanen", "<gold>Kuningaslautanen", "GOLDEN_APPLE",
                List.of("<light_purple>Co-op Haasteannos", "<gray>Kolmen lihan suurateria kasviksilla", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("liha", "FRIED"), new RecipeIngredient("poro", "FRIED"),
                        new RecipeIngredient("makkara", "FRIED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("porkkana", "BOILED"), new RecipeIngredient("puolukka", "CHOPPED")),
                true));

        defaults.recipes.add(new RecipeDef("lohibuffet", "<gold>Juhlapöydän Lohibuffet", "COOKED_SALMON",
                List.of("<light_purple>Co-op Haasteannos", "<gray>Keitettyä ja paistettua lohta juhla-ateriaksi", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("lohi", "BOILED"), new RecipeIngredient("lohi", "FRIED"),
                        new RecipeIngredient("peruna", "BOILED"), new RecipeIngredient("porkkana", "BOILED"),
                        new RecipeIngredient("ruistaikina", "BAKED"), new RecipeIngredient("kerma", "RAW")),
                true));

        defaults.recipes.add(new RecipeDef("lapin_pitopoyta", "<gold>Lapin Pitopöytä", "MUSHROOM_STEW",
                List.of("<light_purple>Co-op Haasteannos", "<gray>Lapin herkut yhdellä suurella tarjottimella", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("poro", "FRIED"), new RecipeIngredient("ruistaikina", "BAKED"),
                        new RecipeIngredient("riisi", "BOILED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("puolukka", "CHOPPED"), new RecipeIngredient("kerma", "RAW")),
                true));

        defaults.recipes.add(new RecipeDef("suurateria", "<gold>Mestarikokin Suurateria", "CAKE",
                List.of("<light_purple>Co-op Mestarihaaste", "<gray>Kaikkien asemien yhteistyöannos!", "<yellow>Vie tilattuun pöytään!"),
                List.of(new RecipeIngredient("liha", "FRIED"), new RecipeIngredient("lohi", "FRIED"),
                        new RecipeIngredient("makkara", "FRIED"), new RecipeIngredient("peruna", "BOILED"),
                        new RecipeIngredient("porkkana", "BOILED"), new RecipeIngredient("riisi", "BOILED"),
                        new RecipeIngredient("kerma", "RAW")),
                true));

        return defaults;
    }

    private boolean mergeMissingDefaults() {
        RecipesConfig defaults = createDefaultConfig();
        boolean changed = false;

        Set<String> existingIngs = new HashSet<>();
        for (IngredientDef ing : config.ingredients) {
            if (ing.id != null) existingIngs.add(ing.id.toLowerCase(Locale.ROOT));
        }
        for (IngredientDef def : defaults.ingredients) {
            if (existingIngs.add(def.id.toLowerCase(Locale.ROOT))) {
                config.ingredients.add(def);
                changed = true;
            }
        }

        Set<String> existingRules = new HashSet<>();
        for (ProcessingRule rule : config.processingRules) {
            if (rule.inputItemId != null && rule.inputState != null && rule.stationType != null) {
                existingRules.add(ruleKey(rule.inputItemId, rule.inputState, rule.stationType));
            }
        }
        for (ProcessingRule rule : defaults.processingRules) {
            if (existingRules.add(ruleKey(rule.inputItemId, rule.inputState, rule.stationType))) {
                config.processingRules.add(rule);
                changed = true;
            }
        }

        Set<String> existingRecipes = new HashSet<>();
        for (RecipeDef rec : config.recipes) {
            if (rec.dishId != null) existingRecipes.add(rec.dishId.toLowerCase(Locale.ROOT));
        }
        for (RecipeDef rec : defaults.recipes) {
            if (existingRecipes.add(rec.dishId.toLowerCase(Locale.ROOT))) {
                config.recipes.add(rec);
                changed = true;
            }
        }
        return changed;
    }
}
