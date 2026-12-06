package net.gahvila.aula.hotbar;

import net.gahvila.aula.serverselector.ServerSelectorMenu;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.kyori.adventure.sound.Sound;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerHand;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.inventory.InventoryPreClickEvent;
import net.minestom.server.event.item.ItemDropEvent;
import net.minestom.server.event.item.PickupItemEvent;
import net.minestom.server.event.player.PlayerBlockInteractEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerSwapItemEvent;
import net.minestom.server.event.player.PlayerUseItemEvent;
import net.minestom.server.sound.SoundEvent;

public class HotbarEvent {

    private final HotbarManager hotbarManager;
    private final GahvilaCoreMinestom core;
    private final ServerSelectorMenu serverSelectorMenu;

    public HotbarEvent(
            HotbarManager hotbarManager,
            GahvilaCoreMinestom core,
            ServerSelectorMenu serverSelectorMenu
    ) {
        this.hotbarManager = hotbarManager;
        this.core = core;
        this.serverSelectorMenu = serverSelectorMenu;
    }

    public void register(EventNode<Event> events) {
        events.addListener(PlayerSpawnEvent.class, event -> {
            if (!event.isFirstSpawn()) {
                return;
            }
            Player player = event.getPlayer();
            if (hotbarManager.getHotbarEnabled(player)) {
                player.setHeldItemSlot((byte) 4);
                hotbarManager.giveHotbar(player, hotbarManager.isInSpawnRegion(player) ? Hotbar.SPAWN : Hotbar.DEFAULT);
            }
        });

        events.addListener(PlayerUseItemEvent.class, event -> {
            if (event.isCancelled() || event.getHand() != PlayerHand.MAIN) {
                return;
            }
            if (handleHotbarInteract(event.getPlayer())) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerBlockInteractEvent.class, event -> {
            if (event.isCancelled() || event.getHand() != PlayerHand.MAIN) {
                return;
            }
            if (handleHotbarInteract(event.getPlayer())) {
                event.setCancelled(true);
            }
        });

        events.addListener(InventoryPreClickEvent.class, event -> {
            Player player = event.getPlayer();
            if (!hotbarManager.getHotbarEnabled(player)) {
                return;
            }
            // Minestom 26.3 passes PlayerInventory (never null) for player inventory clicks.
            // Lock all player-inventory interactions while hotbar is enabled, while still allowing
            // clicks inside top custom GUIs (e.g. GahvilaCore menus).
            if (player.getOpenInventory() == null || event.getInventory() == player.getInventory()) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerSwapItemEvent.class, event -> {
            if (hotbarManager.getHotbarEnabled(event.getPlayer())) {
                event.setCancelled(true);
            }
        });

        events.addListener(ItemDropEvent.class, event -> {
            if (hotbarManager.getHotbarEnabled(event.getPlayer())) {
                event.setCancelled(true);
            }
        });

        events.addListener(PickupItemEvent.class, event -> {
            if (event.getEntity() instanceof Player player && hotbarManager.getHotbarEnabled(player)) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerDisconnectEvent.class, event ->
                hotbarManager.clearPlayer(event.getPlayer())
        );
    }

    private boolean handleHotbarInteract(Player player) {
        if (!hotbarManager.getHotbarEnabled(player)) {
            return false;
        }
        int slot = player.getHeldSlot();
        switch (hotbarManager.getCurrentHotbar(player)) {
            case DEFAULT -> {
                if (slot == 1) {
                    core.dispatchProxyCommand(player, "profile");
                    return true;
                } else if (slot == 4) {
                    player.playSound(Sound.sound(SoundEvent.ENTITY_LLAMA_SWAG, Sound.Source.MASTER, 0.6f, 1.0f));
                    serverSelectorMenu.show(player);
                    return true;
                } else if (slot == 7) {
                    core.openMusicMenu(player);
                    return true;
                }
            }
            case SPAWN -> {
                if (slot == 1) {
                    core.dispatchProxyCommand(player, "profile");
                    return true;
                } else if (slot == 7) {
                    core.openMusicMenu(player);
                    return true;
                }
            }
            case PARKOUR -> {
                return false;
            }
            case KOKKIKERHO -> {
                if (slot == 8 && hotbarManager.getKokkikerhoManager() != null) {
                    hotbarManager.getKokkikerhoManager().leave(player);
                }
                return true;
            }
        }
        return false;
    }
}
