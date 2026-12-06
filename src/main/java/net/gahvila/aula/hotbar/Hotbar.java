package net.gahvila.aula.hotbar;

import net.gahvila.gahvilacore.i18n.Language;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;

public enum Hotbar {
    DEFAULT(
            new ItemStack[]{
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.PLAYER_HEAD, "<b><white>Profiili"),
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.RECOVERY_COMPASS, "<b><white>Palvelinvalikko"),
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.MUSIC_DISC_5, "<b><white>Musiikkivalikko"),
                    ItemStack.AIR
            },
            new ItemStack[]{
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.PLAYER_HEAD, "<b><white>Profile"),
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.RECOVERY_COMPASS, "<b><white>Server Menu"),
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.MUSIC_DISC_5, "<b><white>Music Menu"),
                    ItemStack.AIR
            }
    ),
    SPAWN(
            new ItemStack[]{
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.PLAYER_HEAD, "<b><white>Profiili"),
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.MUSIC_DISC_5, "<b><white>Musiikkivalikko"),
                    ItemStack.AIR
            },
            new ItemStack[]{
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.PLAYER_HEAD, "<b><white>Profile"),
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.MUSIC_DISC_5, "<b><white>Music Menu"),
                    ItemStack.AIR
            }
    ),
    PARKOUR(new ItemStack[]{}, new ItemStack[]{}),
    KOKKIKERHO(
            new ItemStack[]{
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.BARRIER, "<b><red>Poistu")
            },
            new ItemStack[]{
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    ItemStack.AIR,
                    HotbarManager.createItem(Material.BARRIER, "<b><red>Leave")
            }
    );

    private final ItemStack[] fiItems;
    private final ItemStack[] enItems;

    Hotbar(ItemStack[] fiItems, ItemStack[] enItems) {
        this.fiItems = fiItems;
        this.enItems = enItems;
    }

    public ItemStack[] getItems() {
        return fiItems;
    }

    public ItemStack[] getItems(Language language) {
        return language == Language.EN ? enItems : fiItems;
    }
}
