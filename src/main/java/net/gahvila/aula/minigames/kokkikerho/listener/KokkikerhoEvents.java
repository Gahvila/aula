package net.gahvila.aula.minigames.kokkikerho.listener;

import net.gahvila.aula.general.events.LobbyEvents;
import net.gahvila.aula.minigames.kokkikerho.KokkikerhoManager;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoSpeech;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoKeys;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.PickupSpotData;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.StationData;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.TableData;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.WorkbenchRegionData;
import net.gahvila.aula.minigames.kokkikerho.station.PickupGui;
import net.gahvila.aula.minigames.kokkikerho.station.SharedWorkbenchSession;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Point;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerHand;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.entity.EntityAttackEvent;
import net.minestom.server.event.entity.EntityDamageEvent;
import net.minestom.server.event.inventory.InventoryCloseEvent;
import net.minestom.server.event.inventory.InventoryPreClickEvent;
import net.minestom.server.event.item.ItemDropEvent;
import net.minestom.server.event.item.PickupItemEvent;
import net.minestom.server.event.player.PlayerBlockBreakEvent;
import net.minestom.server.event.player.PlayerBlockInteractEvent;
import net.minestom.server.event.player.PlayerBlockPlaceEvent;
import net.minestom.server.event.player.PlayerChangeHeldSlotEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerEntityInteractEvent;
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerStartDiggingEvent;
import net.minestom.server.event.player.PlayerSwapItemEvent;
import net.minestom.server.event.player.PlayerUseItemEvent;
import net.minestom.server.instance.block.Block;
import net.minestom.server.inventory.AbstractInventory;
import net.minestom.server.inventory.Inventory;
import net.minestom.server.inventory.click.Click;
import net.minestom.server.item.ItemStack;
import net.minestom.server.network.packet.client.play.ClientPlaceRecipePacket;
import net.minestom.server.network.packet.server.play.BlockChangePacket;
import net.minestom.server.recipe.display.RecipeDisplay;

/**
 * Minestom event listeners for all Kokkikerho gameplay mechanics and protections.
 */
public class KokkikerhoEvents {

    private final KokkikerhoManager manager;

    public KokkikerhoEvents(KokkikerhoManager manager) {
        this.manager = manager;
    }

    public void register(EventNode<Event> events) {
        // Right-click item in air (leave item + block consuming food/Kokkikerho items)
        events.addListener(PlayerUseItemEvent.class, event -> {
            Player player = event.getPlayer();
            ItemStack item = event.getItemStack();

            if (manager.isInMatch(player) && event.getHand() == PlayerHand.MAIN
                    && manager.getRegistry().isLeaveItem(item)) {
                event.setCancelled(true);
                manager.leave(player);
                return;
            }
            if (manager.isInMatch(player) || manager.getRegistry().isKokkikerhoItem(item)) {
                event.setCancelled(true);
            }
        });

        // Right-click block interactions inside a Kokkikerho match
        events.addListener(PlayerBlockInteractEvent.class, event -> {
            if (event.isCancelled()) {
                return;
            }
            Player player = event.getPlayer();
            if (!manager.isInMatch(player)) {
                return;
            }
            if (event.getHand() != PlayerHand.MAIN) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                return;
            }

            ItemStack mainHand = player.getItemInMainHand();
            if (manager.getRegistry().isLeaveItem(mainHand)) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                manager.leave(player);
                return;
            }

            Point blockPos = event.getBlockPosition();

            // 1. Order printer click shortcut (only after printing animation finishes)
            if (manager.getLocationManager().isOrderPrinterBlock(blockPos)
                    && manager.getState() == KokkikerhoManager.MatchState.WAITING_FOR_ORDER
                    && manager.isOrderReadyForPickup()) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                manager.acceptOrder(player);
                return;
            }

            // 2. Delivery table drop-off
            TableData table = manager.getLocationManager().getTableByDropOff(blockPos);
            if (table != null) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                manager.handleTableDelivery(player, table.tableId);
                return;
            }

            // 3. Multi-block workbench region (valmistuspöytä)
            WorkbenchRegionData wbRegion = manager.getLocationManager().getWorkbenchRegionAt(blockPos);
            if (wbRegion != null) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                manager.handleWorkbenchRegionInteract(player, wbRegion);
                return;
            }

            // 4. Cooking / assembly station
            StationData station = manager.getLocationManager().getStationAt(blockPos);
            if (station != null) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                manager.handleStationInteract(player, blockPos, station, true);
                return;
            }

            // 5. Ingredient pickup spot
            PickupSpotData pickup = manager.getLocationManager().getPickupSpotAt(blockPos);
            if (pickup != null) {
                event.setCancelled(true);
                event.setBlockingItemUse(true);
                manager.handlePickupSpotInteract(player, blockPos, pickup);
                return;
            }

            // Only let toggleable non-iron doors/gates/trapdoors fall through to LobbyEvents (which enforces
            // regionManager.isUseOrInteractAllowed and resyncs denied blocks); block everything else cleanly.
            Block block = event.getBlock();
            String blockKey = block.key().value();
            boolean isDoorLike = LobbyEvents.isToggleableDoor(blockKey)
                    || blockKey.endsWith("_fence_gate")
                    || LobbyEvents.isToggleableTrapdoor(blockKey);
            if (isDoorLike) {
                boolean sneakingWithItem = player.isSneaking()
                        && (!mainHand.isAir() || !player.getItemInOffHand().isAir());
                if (!sneakingWithItem) {
                    if (manager.getRegistry().isKokkikerhoItem(mainHand)) {
                        event.setBlockingItemUse(true);
                    }
                    return;
                }
            }

            event.setCancelled(true);
            event.setBlockingItemUse(true);
            player.sendPacket(new BlockChangePacket(blockPos, block));
        });

        // Left-click block (cutting board chops + order printer pickup shortcut)
        events.addListener(PlayerStartDiggingEvent.class, event -> {
            Player player = event.getPlayer();
            if (!manager.isInMatch(player)) {
                return;
            }
            Point blockPos = event.getBlockPosition();
            if (manager.getLocationManager().isOrderPrinterBlock(blockPos)
                    && manager.getState() == KokkikerhoManager.MatchState.WAITING_FOR_ORDER
                    && manager.isOrderReadyForPickup()) {
                event.setCancelled(true);
                manager.acceptOrder(player);
                return;
            }
            StationData station = manager.getLocationManager().getStationAt(blockPos);
            if (station != null && station.type.isCuttingBoard()) {
                event.setCancelled(true);
                manager.handleStationInteract(player, blockPos, station, false);
            }
        });

        // Right-click entity (order slip hitbox or customer NPC)
        events.addListener(PlayerEntityInteractEvent.class, event -> {
            if (event.getHand() != PlayerHand.MAIN) {
                return;
            }
            Entity target = event.getTarget();
            Player player = event.getPlayer();

            if (target.hasTag(KokkikerhoKeys.ORDER_SLIP)) {
                if (manager.isInMatch(player) && manager.isOrderReadyForPickup()) {
                    manager.acceptOrder(player);
                }
                return;
            }

            if (target.hasTag(KokkikerhoKeys.CUSTOMER_NPC)) {
                if (!manager.isInMatch(player)) {
                    return;
                }
                String tableId = target.getTag(KokkikerhoKeys.TABLE_ID);
                if (tableId != null) {
                    manager.handleTableDelivery(player, tableId);
                }
            }
        });

        // Left-click / punch order slip hitbox
        events.addListener(EntityAttackEvent.class, event -> {
            if (!(event.getEntity() instanceof Player player)) {
                return;
            }
            if (event.getTarget().hasTag(KokkikerhoKeys.ORDER_SLIP)) {
                if (manager.isInMatch(player) && manager.isOrderReadyForPickup()) {
                    manager.acceptOrder(player);
                }
            }
        });

        // Protect managed entities from damage
        events.addListener(EntityDamageEvent.class, event -> {
            if (event.getEntity().hasTag(KokkikerhoKeys.MANAGED_ENTITY)) {
                event.setCancelled(true);
            }
        });

        // Ground item pickup handling (Minestom requires adding the picked-up stack to inventory manually)
        events.addListener(PickupItemEvent.class, event -> {
            if (event.getItemEntity().hasTag(KokkikerhoKeys.ORDER_SLIP)
                    || manager.getRegistry().isOrderSlip(event.getItemStack())) {
                event.setCancelled(true);
                if (event.getEntity() instanceof Player player
                        && manager.isInMatch(player)
                        && manager.getState() == KokkikerhoManager.MatchState.WAITING_FOR_ORDER) {
                    manager.acceptOrder(player);
                }
                return;
            }
            if (!(event.getEntity() instanceof Player player)) {
                event.setCancelled(true);
                return;
            }
            if (!manager.isInMatch(player) || manager.getState() != KokkikerhoManager.MatchState.IN_PROGRESS) {
                event.setCancelled(true);
                return;
            }
            if (!player.getInventory().addItemStack(event.getItemStack())) {
                event.setCancelled(true);
            }
        });

        // Inventory clicks (leave-item lock, SharedWorkbenchSession, and PickupGui restocking)
        events.addListener(InventoryPreClickEvent.class, this::onInventoryPreClick);

        // Vanilla Recipe Book click inside shared Kokoonpanopöytä crafting table
        events.addListener(PlayerPacketEvent.class, event -> {
            if (!(event.getPacket() instanceof ClientPlaceRecipePacket place)) {
                return;
            }
            Player player = event.getPlayer();
            SharedWorkbenchSession wb = manager.getPlayerWorkbenchSession(player);
            if (wb == null) {
                return;
            }
            event.setCancelled(true);
            RecipeDisplay display = MinecraftServer.getRecipeManager()
                    .getRecipeDisplay(place.recipeDisplayId(), player);
            String dishId = manager.getRegistry().getDishIdForDisplay(display);
            if (dishId == null) {
                return;
            }
            byte windowId = place.windowId();
            MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                if (player.isOnline() && manager.getState() == KokkikerhoManager.MatchState.IN_PROGRESS) {
                    wb.handleRecipeBookClick(player, dishId, windowId, display);
                }
            });
        });

        // Inventory close (close fake chest/barrel lid animation)
        events.addListener(InventoryCloseEvent.class, event -> {
            if (event.getInventory() instanceof PickupGui) {
                manager.closePickupBlockFor(event.getPlayer());
            }
        });

        // Item drop handling: protect leave item & spawn real ItemEntities in Minestom during IN_PROGRESS
        events.addListener(ItemDropEvent.class, event -> {
            Player player = event.getPlayer();
            if (manager.getRegistry().isLeaveItem(event.getItemStack())) {
                event.setCancelled(true);
                return;
            }
            if (manager.isParticipating(player)) {
                if (manager.getState() != KokkikerhoManager.MatchState.IN_PROGRESS) {
                    event.setCancelled(true);
                    return;
                }
                manager.spawnDroppedItem(player, event.getItemStack());
            }
        });

        events.addListener(PlayerSwapItemEvent.class, event -> {
            if (manager.getRegistry().isLeaveItem(event.getMainHandItem())
                    || manager.getRegistry().isLeaveItem(event.getOffHandItem())) {
                event.setCancelled(true);
            }
        });

        // Re-send virtual order map packet when player selects the map slot
        events.addListener(PlayerChangeHeldSlotEvent.class, event -> {
            Player player = event.getPlayer();
            if (!manager.isInMatch(player)) {
                return;
            }
            ItemStack next = player.getInventory().getItemStack(event.getNewSlot());
            if (manager.getRegistry().isOrderMap(next)) {
                manager.resendVirtualMapIfActive(player);
            }
        });

        // Block break / place protection
        events.addListener(PlayerBlockBreakEvent.class, event -> {
            if (manager.isParticipating(event.getPlayer())) {
                event.setCancelled(true);
            }
        });

        events.addListener(PlayerBlockPlaceEvent.class, event -> {
            Player player = event.getPlayer();
            if (manager.isParticipating(player)
                    || manager.getRegistry().isKokkikerhoItem(player.getItemInHand(event.getHand()))) {
                event.setCancelled(true);
            }
        });

        // Join / Disconnect lifecycle
        events.addListener(PlayerSpawnEvent.class, event -> {
            if (!event.isFirstSpawn()) {
                return;
            }
            Player player = event.getPlayer();
            manager.cleanupPlayerOnJoinIfNeeded(player);
            manager.getAchievementManager().loadAndSyncPlayer(player);
        });

        events.addListener(PlayerDisconnectEvent.class, event -> {
            Player player = event.getPlayer();
            if (manager.isParticipating(player)) {
                manager.leaveOnQuit(player);
            }
            manager.getAchievementManager().unloadPlayer(player.getUuid());
        });
    }

    private void onInventoryPreClick(InventoryPreClickEvent event) {
        Player player = event.getPlayer();
        Click click = event.getClick();

        if (manager.isInMatch(player)) {
            if (manager.getRegistry().isLeaveItem(event.getClickedItem())
                    || manager.getRegistry().isLeaveItem(player.getInventory().getCursorItem())) {
                event.setCancelled(true);
                return;
            }
            if (click instanceof Click.HotbarSwap swap) {
                ItemStack hotbarItem = player.getInventory().getItemStack(swap.hotbarSlot());
                if (manager.getRegistry().isLeaveItem(hotbarItem)) {
                    event.setCancelled(true);
                    return;
                }
            }
            if (click instanceof Click.OffhandSwap
                    && manager.getRegistry().isLeaveItem(player.getItemInOffHand())) {
                event.setCancelled(true);
                return;
            }
        }

        AbstractInventory openInv = player.getOpenInventory();

        // Shared workbench session (handle BOTH top 3x3 crafting clicks and bottom player inventory clicks)
        if (openInv instanceof Inventory inv) {
            SharedWorkbenchSession wb = manager.getWorkbenchSessionByInventory(inv);
            if (wb != null) {
                if (manager.getState() != KokkikerhoManager.MatchState.IN_PROGRESS) {
                    event.setCancelled(true);
                    player.closeInventory();
                    return;
                }
                wb.handlePreClick(event);
                return;
            }
        }

        // Virtual pickup GUI: prevent putting foreign items in & auto-restock taken ingredient slots
        if (openInv instanceof PickupGui pickupGui) {
            if (manager.getState() != KokkikerhoManager.MatchState.IN_PROGRESS) {
                event.setCancelled(true);
                player.closeInventory();
                return;
            }
            if (click instanceof Click.Double) {
                event.setCancelled(true);
                return;
            }
            if (click instanceof Click.LeftDrag || click instanceof Click.RightDrag || click instanceof Click.MiddleDrag) {
                event.setCancelled(true);
                return;
            }

            // Bottom player inventory click while pickup GUI is open
            if (event.getInventory() != pickupGui) {
                if (click instanceof Click.LeftShift || click instanceof Click.RightShift) {
                    event.setCancelled(true);
                }
                return;
            }

            // Top pickup GUI click
            int slot = event.getSlot();
            if (slot < 0 || slot >= pickupGui.getSize() || pickupGui.isDividerSlot(slot)) {
                event.setCancelled(true);
                return;
            }
            String ingredientId = pickupGui.getIngredientAtSlot(slot);
            if (ingredientId == null) {
                event.setCancelled(true);
                return;
            }
            ItemStack raw = manager.getRegistry().createRawIngredientItem(ingredientId);
            if (raw == null) {
                event.setCancelled(true);
                return;
            }
            ItemStack cursor = player.getInventory().getCursorItem();
            if (!cursor.isAir() && !cursor.isSimilar(raw)) {
                event.setCancelled(true);
                return;
            }
            if (click instanceof Click.HotbarSwap swap) {
                ItemStack hotbar = player.getInventory().getItemStack(swap.hotbarSlot());
                if (!hotbar.isAir() && !hotbar.isSimilar(raw)) {
                    event.setCancelled(true);
                    return;
                }
            }
            if (click instanceof Click.OffhandSwap) {
                ItemStack offhand = player.getItemInOffHand();
                if (!offhand.isAir() && !offhand.isSimilar(raw)) {
                    event.setCancelled(true);
                    return;
                }
            }

            KokkikerhoSpeech.speakItemName(player, raw);
            MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                ItemStack current = pickupGui.getItemStack(slot);
                if (current.isAir()) {
                    pickupGui.setItemStack(slot, raw);
                }
            });
        }
    }
}
