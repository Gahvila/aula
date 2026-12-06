package net.gahvila.aula.minigames.kokkikerho.model;

import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Pickup interaction mode for ingredient pickup regions.
 */
public enum PickupMode {
    DIRECT_GIVE,
    INVENTORY_GUI;

    public static @Nullable PickupMode fromInput(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        try {
            return valueOf(input.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
