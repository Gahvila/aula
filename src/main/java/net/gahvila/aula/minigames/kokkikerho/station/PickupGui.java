package net.gahvila.aula.minigames.kokkikerho.station;

import net.kyori.adventure.text.Component;
import net.minestom.server.coordinate.Point;
import net.minestom.server.inventory.Inventory;
import net.minestom.server.inventory.InventoryType;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Minestom Inventory for Kokkikerho's single-ingredient or multi-ingredient pickup containers.
 */
public class PickupGui extends Inventory {

    private final @Nullable Point targetBlockPos;
    private final Map<Integer, String> slotIngredients = new HashMap<>();
    private final Set<Integer> dividerSlots = new HashSet<>();

    public PickupGui(InventoryType type, Component title, @Nullable Point targetBlockPos) {
        super(type, title);
        this.targetBlockPos = targetBlockPos;
    }

    public @Nullable Point getTargetBlockPos() {
        return targetBlockPos;
    }

    public void setSlotIngredient(int slot, String ingredientId) {
        slotIngredients.put(slot, ingredientId);
    }

    public @Nullable String getIngredientAtSlot(int slot) {
        return slotIngredients.get(slot);
    }

    public void addDividerSlot(int slot) {
        dividerSlots.add(slot);
    }

    public boolean isDividerSlot(int slot) {
        return dividerSlots.contains(slot);
    }
}
