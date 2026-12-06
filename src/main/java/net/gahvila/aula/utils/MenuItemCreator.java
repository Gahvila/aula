package net.gahvila.aula.utils;

import net.gahvila.aula.core.MiniMessageUtils;
import net.kyori.adventure.text.Component;
import net.minestom.server.component.DataComponents;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.item.component.TooltipDisplay;
import net.minestom.server.tag.Tag;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

import static net.gahvila.aula.core.MiniMessageUtils.toUndecoratedMM;

public final class MenuItemCreator {

    public static final Tag<String> AULA_TAG = Tag.String("aula:aula");

    private MenuItemCreator() {
    }

    public static ItemStack itemCreator(Material material, String name) {
        return itemCreator(material, name, List.of(), false);
    }

    public static ItemStack itemCreator(Material material, String name, boolean hideTooltip) {
        return itemCreator(material, name, List.of(), hideTooltip);
    }

    public static ItemStack itemCreator(Material material, String name, List<String> lore, boolean hideTooltip) {
        return itemCreator(material, name, lore, null, hideTooltip);
    }

    public static ItemStack itemCreator(
            Material material,
            String name,
            List<String> lore,
            @Nullable String pdc,
            boolean hideTooltip
    ) {
        ItemStack.Builder builder = ItemStack.builder(material)
                .set(DataComponents.CUSTOM_NAME, toUndecoratedMM(name));

        if (lore != null && !lore.isEmpty()) {
            List<Component> loreComponents = lore.stream()
                    .map(MiniMessageUtils::toUndecoratedMM)
                    .toList();
            builder.set(DataComponents.LORE, loreComponents);
        }
        if (pdc != null) {
            builder.set(AULA_TAG, pdc);
        }
        if (hideTooltip) {
            builder.set(DataComponents.TOOLTIP_DISPLAY, new TooltipDisplay(true, Set.of()));
        }
        return builder.build();
    }
}
