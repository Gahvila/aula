package net.gahvila.aula.minigames.kokkikerho.station;

import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoSpeech;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoRegistry;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoKeys;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.BlockPos;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.RecipeDef;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.RecipeIngredient;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.ItemEntity;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.entity.metadata.display.TextDisplayMeta;
import net.minestom.server.event.inventory.InventoryPreClickEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.inventory.Inventory;
import net.minestom.server.inventory.InventoryType;
import net.minestom.server.inventory.PlayerInventory;
import net.minestom.server.inventory.click.Click;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.packet.server.play.PlaceGhostRecipePacket;
import net.minestom.server.recipe.display.RecipeDisplay;
import net.minestom.server.sound.SoundEvent;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Multiplayer shared 3x3 crafting table session for a KOKOONPANO station.
 *
 * <p>In Minestom, a single {@link Inventory} with {@link InventoryType#CRAFTING} (slot 0 = result,
 * slots 1..9 = 3x3 grid) is natively shared across all open viewers in real time!</p>
 */
public class SharedWorkbenchSession {

    private final Instance world;
    private final KokkikerhoRegistry registry;
    private final BlockPos stationPos;
    private final @Nullable KokkikerhoAchievementManager achievementManager;
    private final Pos labelPos;

    private final Inventory sharedInventory;
    private @Nullable RecipeDef matchedRecipe;
    private @Nullable ItemStack sharedResult;
    private @Nullable Entity stationLabel;

    public SharedWorkbenchSession(
            Instance world,
            KokkikerhoRegistry registry,
            BlockPos stationPos,
            @Nullable KokkikerhoAchievementManager achievementManager,
            @Nullable Pos customLabelPos
    ) {
        this.world = world;
        this.registry = registry;
        this.stationPos = stationPos;
        this.achievementManager = achievementManager;
        this.labelPos = customLabelPos != null ? customLabelPos : stationPos.toCenterPos(1.25);
        this.sharedInventory = new Inventory(
                InventoryType.CRAFTING,
                toMM("<#31553B><b>Kokoonpanopöytä</b></#31553B>")
        );
        spawnStationLabel();
    }

    public BlockPos getStationPos() {
        return stationPos;
    }

    public Inventory getInventory() {
        return sharedInventory;
    }

    public boolean ownsInventory(@Nullable Inventory inv) {
        return inv == sharedInventory;
    }

    public boolean hasViewer(UUID uuid) {
        for (Player viewer : sharedInventory.getViewers()) {
            if (viewer.getUuid().equals(uuid)) {
                return true;
            }
        }
        return false;
    }

    public void openFor(Player player) {
        player.openInventory(sharedInventory);
    }

    public void handlePreClick(InventoryPreClickEvent event) {
        Player player = event.getPlayer();
        Click click = event.getClick();
        boolean inTop = event.getInventory() == sharedInventory;

        // Protect result slot (0) from drags spanning into slot 0
        if (click instanceof Click.LeftDrag drag) {
            if (inTop && drag.slots().contains(0)) {
                event.setCancelled(true);
                return;
            }
            scheduleEvaluate();
            return;
        }
        if (click instanceof Click.RightDrag drag) {
            if (inTop && drag.slots().contains(0)) {
                event.setCancelled(true);
                return;
            }
            scheduleEvaluate();
            return;
        }
        if (click instanceof Click.MiddleDrag drag) {
            if (inTop && drag.slots().contains(0)) {
                event.setCancelled(true);
                return;
            }
            scheduleEvaluate();
            return;
        }

        // Prevent double-click from vacuuming the preview result out of slot 0
        if (click instanceof Click.Double) {
            if ((inTop && event.getSlot() == 0) || sharedResult != null) {
                event.setCancelled(true);
                return;
            }
            scheduleEvaluate();
            return;
        }

        // Bottom inventory shift-click: Minestom's Inventory.shiftClick fills slot 0 (result slot) first,
        // which evaluateRecipe() would immediately overwrite with AIR! Redirect strictly into grid slots 1..9.
        if (!inTop && (click instanceof Click.LeftShift || click instanceof Click.RightShift)) {
            event.setCancelled(true);
            shiftInsertFromPlayerInventory(player, event.getSlot());
            return;
        }

        if (inTop && event.getSlot() == 0) {
            event.setCancelled(true);
            craftResult(player, click);
            return;
        }

        // Schedule evaluation on next tick right after Minestom mutates the shared 3x3 grid
        scheduleEvaluate();
    }

    /**
     * Moves an item stack from a player's inventory slot into crafting grid slots 1..9 (never slot 0).
     */
    private void shiftInsertFromPlayerInventory(Player player, int playerSlot) {
        PlayerInventory playerInv = player.getInventory();
        if (playerSlot < 0 || playerSlot >= playerInv.getSize()) {
            return;
        }
        ItemStack source = playerInv.getItemStack(playerSlot);
        if (source.isAir()) {
            return;
        }

        int remaining = source.amount();
        int maxStack = source.material().maxStackSize();

        // Pass 1: stack onto existing matching stacks in grid slots 1..9
        for (int i = 1; i <= 9 && remaining > 0; i++) {
            ItemStack existing = sharedInventory.getItemStack(i);
            if (!existing.isAir() && existing.isSimilar(source) && existing.amount() < maxStack) {
                int space = maxStack - existing.amount();
                int toMove = Math.min(space, remaining);
                sharedInventory.setItemStack(i, existing.withAmount(existing.amount() + toMove));
                remaining -= toMove;
            }
        }

        // Pass 2: fill empty slots in grid slots 1..9
        for (int i = 1; i <= 9 && remaining > 0; i++) {
            if (sharedInventory.getItemStack(i).isAir()) {
                int toMove = Math.min(maxStack, remaining);
                sharedInventory.setItemStack(i, source.withAmount(toMove));
                remaining -= toMove;
            }
        }

        if (remaining != source.amount()) {
            playerInv.setItemStack(playerSlot, remaining > 0 ? source.withAmount(remaining) : ItemStack.AIR);
            evaluateRecipe();
            sharedInventory.update();
            playerInv.update();
        }
    }

    public void scheduleEvaluate() {
        MinecraftServer.getSchedulerManager().scheduleNextTick(this::evaluateRecipe);
    }

    /**
     * Handles a vanilla Recipe Book click inside the shared 3x3 Kokoonpanopöytä.
     * Matches existing table items without taking teammates' items, pulls missing prepared
     * ingredients from the clicking player's inventory by exact {@code (itemId, state)},
     * or shows a ghost recipe preview if required prepared ingredients are missing.
     */
    public void handleRecipeBookClick(Player player, String dishId, byte windowId, @Nullable RecipeDisplay display) {
        if (!hasViewer(player.getUuid())) {
            return;
        }
        RecipeDef recipe = registry.getRecipe(dishId);
        if (recipe == null || recipe.ingredients == null || recipe.ingredients.isEmpty()) {
            return;
        }

        // 1. Account for items already placed in grid slots 1..9 without stealing teammates' items
        List<RecipeIngredient> remainingNeeded = new ArrayList<>(recipe.ingredients);
        for (int i = 1; i <= 9; i++) {
            ItemStack slotItem = sharedInventory.getItemStack(i);
            if (slotItem.isAir()) continue;
            String id = registry.getItemId(slotItem);
            String state = registry.getItemState(slotItem);
            boolean matched = false;
            Iterator<RecipeIngredient> it = remainingNeeded.iterator();
            while (it.hasNext()) {
                RecipeIngredient req = it.next();
                if (req.itemId.equalsIgnoreCase(id) && req.state.equalsIgnoreCase(state)) {
                    it.remove();
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                KokkikerhoSpeech.actionBar(player,
                        "<yellow>Poista ensin ylimääräiset ainekset kokoonpanopöydältä!</yellow>",
                        "<yellow>Remove extra ingredients from the assembly table first!</yellow>");
                player.playSound(Sound.sound(SoundEvent.ENTITY_VILLAGER_NO, Sound.Source.MASTER, 0.7f, 1.0f));
                return;
            }
        }

        // 2. Locate remaining required prepared ingredients in clicking player's main inventory (slots 0..35)
        PlayerInventory playerInv = player.getInventory();
        Map<Integer, Integer> slotDeductions = new HashMap<>();
        List<ItemStack> itemsToPlace = new ArrayList<>();

        for (RecipeIngredient req : remainingNeeded) {
            int foundSlot = -1;
            for (int i = 0; i < 36; i++) {
                ItemStack stack = playerInv.getItemStack(i);
                if (stack.isAir()) continue;
                int alreadyUsed = slotDeductions.getOrDefault(i, 0);
                if (stack.amount() - alreadyUsed <= 0) continue;

                String id = registry.getItemId(stack);
                String state = registry.getItemState(stack);
                if (req.itemId.equalsIgnoreCase(id) && req.state.equalsIgnoreCase(state)) {
                    foundSlot = i;
                    break;
                }
            }
            if (foundSlot < 0) {
                if (display != null) {
                    player.sendPacket(new PlaceGhostRecipePacket(windowId, display));
                }
                KokkikerhoSpeech.actionBar(player,
                        "<red>Sinulta puuttuu tarvittavia valmistettuja aineksia reseptiin!</red>",
                        "<red>You are missing required prepared ingredients for this recipe!</red>");
                player.playSound(Sound.sound(SoundEvent.ENTITY_VILLAGER_NO, Sound.Source.MASTER, 0.7f, 1.0f));
                return;
            }
            slotDeductions.put(foundSlot, slotDeductions.getOrDefault(foundSlot, 0) + 1);
            itemsToPlace.add(playerInv.getItemStack(foundSlot).withAmount(1));
        }

        // 3. Ensure enough empty grid slots exist in slots 1..9
        int emptySlots = 0;
        for (int i = 1; i <= 9; i++) {
            if (sharedInventory.getItemStack(i).isAir()) {
                emptySlots++;
            }
        }
        if (emptySlots < itemsToPlace.size()) {
            KokkikerhoSpeech.actionBar(player,
                    "<yellow>Kokoonpanopöydällä ei ole tarpeeksi vapaita ruutuja!</yellow>",
                    "<yellow>Not enough empty slots on the assembly table!</yellow>");
            return;
        }

        // 4. Deduct from player's inventory and place into empty slots 1..9
        for (Map.Entry<Integer, Integer> entry : slotDeductions.entrySet()) {
            ItemStack stack = playerInv.getItemStack(entry.getKey());
            int left = stack.amount() - entry.getValue();
            playerInv.setItemStack(entry.getKey(), left > 0 ? stack.withAmount(left) : ItemStack.AIR);
        }

        Iterator<ItemStack> placeIt = itemsToPlace.iterator();
        for (int i = 1; i <= 9 && placeIt.hasNext(); i++) {
            if (sharedInventory.getItemStack(i).isAir()) {
                sharedInventory.setItemStack(i, placeIt.next());
            }
        }

        evaluateRecipe();
        sharedInventory.update();
        playerInv.update();
        player.playSound(Sound.sound(SoundEvent.BLOCK_WOOD_PLACE, Sound.Source.MASTER, 0.8f, 1.2f));
    }

    public void clearAndCloseAll() {
        sharedInventory.clear();
        sharedResult = null;
        matchedRecipe = null;

        if (stationLabel != null) {
            if (!stationLabel.isRemoved()) stationLabel.remove();
            stationLabel = null;
        }

        List<Player> viewers = new ArrayList<>(sharedInventory.getViewers());
        for (Player viewer : viewers) {
            viewer.closeInventory();
        }
    }

    private void craftResult(Player player, Click click) {
        evaluateRecipe();
        if (sharedResult == null || matchedRecipe == null) {
            return;
        }

        ItemStack resultTemplate = sharedResult;
        boolean crafted = false;

        if (click instanceof Click.LeftShift || click instanceof Click.RightShift) {
            while (sharedResult != null) {
                if (!player.getInventory().addItemStack(sharedResult)) {
                    break;
                }
                consumeOneMatrixSet();
                evaluateRecipe();
                crafted = true;
            }
        } else if (click instanceof Click.HotbarSwap swap) {
            int hotbarSlot = swap.hotbarSlot();
            ItemStack existing = player.getInventory().getItemStack(hotbarSlot);
            if (existing.isAir()) {
                player.getInventory().setItemStack(hotbarSlot, resultTemplate);
                consumeOneMatrixSet();
                evaluateRecipe();
                crafted = true;
            }
        } else if (click instanceof Click.OffhandSwap) {
            if (player.getItemInOffHand().isAir()) {
                player.setItemInOffHand(resultTemplate);
                consumeOneMatrixSet();
                evaluateRecipe();
                crafted = true;
            }
        } else if (click instanceof Click.DropSlot) {
            ItemEntity dropped = new ItemEntity(resultTemplate);
            dropped.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
            dropped.setPickupDelay(Duration.ofMillis(750));
            Pos eye = player.getPosition().add(0, player.getEyeHeight() - 0.3, 0);
            dropped.setVelocity(eye.direction().mul(6.0));
            dropped.setInstance(world, eye);
            consumeOneMatrixSet();
            evaluateRecipe();
            crafted = true;
        } else if (click instanceof Click.Left || click instanceof Click.Right) {
            ItemStack cursor = player.getInventory().getCursorItem();
            if (cursor.isAir()) {
                player.getInventory().setCursorItem(resultTemplate);
                consumeOneMatrixSet();
                evaluateRecipe();
                crafted = true;
            } else if (cursor.isSimilar(resultTemplate)
                    && cursor.amount() + resultTemplate.amount() <= cursor.material().maxStackSize()) {
                player.getInventory().setCursorItem(cursor.withAmount(cursor.amount() + resultTemplate.amount()));
                consumeOneMatrixSet();
                evaluateRecipe();
                crafted = true;
            }
        }

        if (crafted) {
            sharedInventory.update();
            player.playSound(Sound.sound(SoundEvent.ENTITY_EXPERIENCE_ORB_PICKUP, Sound.Source.MASTER, 0.8f, 1.2f));
            KokkikerhoSpeech.speakItemName(player, resultTemplate);
            if (achievementManager != null) {
                achievementManager.recordCraft(player);
            }
        }
    }

    private void consumeOneMatrixSet() {
        for (int i = 1; i <= 9; i++) {
            ItemStack item = sharedInventory.getItemStack(i);
            if (item.isAir()) continue;
            int left = item.amount() - 1;
            sharedInventory.setItemStack(i, left > 0 ? item.withAmount(left) : ItemStack.AIR);
        }
    }

    private void evaluateRecipe() {
        ItemStack[] matrix = new ItemStack[9];
        for (int i = 0; i < 9; i++) {
            ItemStack stack = sharedInventory.getItemStack(i + 1);
            matrix[i] = stack.isAir() ? null : stack;
        }
        this.matchedRecipe = registry.matchMatrix(matrix);
        this.sharedResult = matchedRecipe != null ? registry.createDishItem(matchedRecipe.dishId) : null;
        sharedInventory.setItemStack(0, sharedResult != null ? sharedResult : ItemStack.AIR);
        updateStationLabel(matrix);
    }

    private void spawnStationLabel() {
        Entity labelEnt = new Entity(EntityType.TEXT_DISPLAY);
        labelEnt.setNoGravity(true);
        labelEnt.setHasPhysics(false);
        labelEnt.setSynchronizationTicks(Long.MAX_VALUE);
        labelEnt.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        TextDisplayMeta meta = (TextDisplayMeta) labelEnt.getEntityMeta();
        meta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        meta.setAlignment(TextDisplayMeta.Alignment.CENTER);
        meta.setShadow(true);
        meta.setSeeThrough(true);
        meta.setViewRange(0.22f);
        meta.setLineWidth(140);
        meta.setBackgroundColor((130 << 24) | (15 << 16) | (15 << 8) | 15);
        meta.setScale(new Vec(0.55, 0.55, 0.55));
        labelEnt.setInstance(world, labelPos);
        this.stationLabel = labelEnt;
        evaluateRecipe();
    }

    private void updateStationLabel(ItemStack[] matrix) {
        if (stationLabel == null || stationLabel.isRemoved()) return;
        int itemCount = 0;
        for (ItemStack slot : matrix) {
            if (slot != null && !slot.isAir()) itemCount++;
        }
        Component text;
        if (matchedRecipe != null) {
            text = toMM("<#4E8C5F><b>Kokoonpanopöytä</b></#4E8C5F>\n<#7AD192><b>Valmis: "
                    + registry.getPlainDisplayName(matchedRecipe) + "</b></#7AD192>");
        } else if (itemCount > 0) {
            text = toMM("<#4E8C5F><b>Kokoonpanopöytä</b></#4E8C5F>\n<yellow>Aineksia: <white>" + itemCount + "</white></yellow>");
        } else {
            text = toMM("<#4E8C5F><b>Kokoonpanopöytä</b></#4E8C5F>\n<gray>Klikkaa avataksesi</gray>");
        }
        TextDisplayMeta meta = (TextDisplayMeta) stationLabel.getEntityMeta();
        meta.setText(text);
    }
}
