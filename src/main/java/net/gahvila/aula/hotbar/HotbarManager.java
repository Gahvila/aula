package net.gahvila.aula.hotbar;

import net.gahvila.aula.config.AulaConfig;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.minigames.kokkikerho.KokkikerhoManager;
import net.gahvila.aula.world.LobbyRegionManager;
import net.minestom.server.MinecraftServer;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerSkin;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.item.component.TooltipDisplay;
import net.minestom.server.network.player.ResolvableProfile;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static net.gahvila.aula.core.MiniMessageUtils.toUndecoratedMM;

public class HotbarManager {

    private static final TooltipDisplay HIDE_JUKEBOX = new TooltipDisplay(
            false,
            Set.of(DataComponents.JUKEBOX_PLAYABLE)
    );

    private final AulaConfig config;
    private final @Nullable LobbyRegionManager regionManager;
    private final Map<UUID, Boolean> hotbarEnabled = new ConcurrentHashMap<>();
    private final Map<UUID, Hotbar> currentHotbar = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastCheckedBlockKey = new ConcurrentHashMap<>();
    private @Nullable KokkikerhoManager kokkikerhoManager;
    private @Nullable Task checkerTask;

    public HotbarManager(AulaConfig config) {
        this(config, null);
    }

    public HotbarManager(AulaConfig config, @Nullable LobbyRegionManager regionManager) {
        this.config = config;
        this.regionManager = regionManager;
    }

    public void setKokkikerhoManager(@Nullable KokkikerhoManager kokkikerhoManager) {
        this.kokkikerhoManager = kokkikerhoManager;
    }

    public @Nullable KokkikerhoManager getKokkikerhoManager() {
        return kokkikerhoManager;
    }

    public boolean getHotbarEnabled(Player player) {
        return hotbarEnabled.getOrDefault(player.getUuid(), true);
    }

    public void toggleHotbarEnabled(Player player) {
        lastCheckedBlockKey.remove(player.getUuid());
        if (getHotbarEnabled(player)) {
            hotbarEnabled.put(player.getUuid(), false);
            player.getInventory().clear();
            return;
        }
        hotbarEnabled.put(player.getUuid(), true);
        giveHotbar(player, getCurrentHotbar(player));
    }

    public Hotbar getCurrentHotbar(Player player) {
        return currentHotbar.getOrDefault(player.getUuid(), Hotbar.DEFAULT);
    }

    public void giveHotbar(Player player, Hotbar hotbarType) {
        ItemStack[] items = hotbarType.getItems(AulaLang.lang(player));
        var inv = player.getInventory();
        for (int i = 0; i < items.length; i++) {
            ItemStack item = items[i];
            ItemStack desired;
            if (item == null || item.isAir()) {
                desired = ItemStack.AIR;
            } else {
                if (item.material() == Material.PLAYER_HEAD) {
                    PlayerSkin skin = player.getSkin();
                    ResolvableProfile profile = skin != null
                            ? new ResolvableProfile(skin)
                            : new ResolvableProfile(new ResolvableProfile.Partial(player.getUsername(), player.getUuid(), List.of()));
                    item = item.with(DataComponents.PROFILE, profile);
                }
                desired = item.with(DataComponents.TOOLTIP_DISPLAY, HIDE_JUKEBOX);
            }
            if (!desired.equals(inv.getItemStack(i))) {
                inv.setItemStack(i, desired);
            }
        }
        currentHotbar.put(player.getUuid(), hotbarType);
    }

    public void refreshHotbar(Player player) {
        if (!player.isOnline() || !getHotbarEnabled(player)) {
            return;
        }
        Hotbar active = currentHotbar.get(player.getUuid());
        if (active == null) {
            active = isInSpawnRegion(player) ? Hotbar.SPAWN : Hotbar.DEFAULT;
        }
        giveHotbar(player, active);
    }

    public void enterKokkikerhoQueue(Player player) {
        player.closeInventory();
        player.getInventory().clear();
        hotbarEnabled.put(player.getUuid(), true);
        giveHotbar(player, Hotbar.KOKKIKERHO);
        player.setHeldItemSlot((byte) 4);
    }

    public void enterKokkikerhoMatch(Player player) {
        player.closeInventory();
        hotbarEnabled.put(player.getUuid(), false);
        currentHotbar.remove(player.getUuid());
        player.getInventory().clear();
    }

    public void restoreRegionHotbar(Player player) {
        UUID uuid = player.getUuid();
        lastCheckedBlockKey.remove(uuid);
        hotbarEnabled.put(uuid, true);
        player.getInventory().clear();
        Hotbar target = isInSpawnRegion(player) ? Hotbar.SPAWN : Hotbar.DEFAULT;
        giveHotbar(player, target);
        player.setHeldItemSlot((byte) 4);
    }

    public void clearPlayer(Player player) {
        UUID uuid = player.getUuid();
        hotbarEnabled.remove(uuid);
        currentHotbar.remove(uuid);
        lastCheckedBlockKey.remove(uuid);
    }

    public boolean isInSpawnRegion(Player player) {
        if (regionManager != null && regionManager.hasRegion("spawn")) {
            return regionManager.isInRegion(player, "spawn");
        }
        Pos pos = player.getPosition();
        return config.spawnRegion != null && config.spawnRegion.contains(pos.x(), pos.y(), pos.z());
    }

    protected static ItemStack createItem(Material material, String name) {
        return ItemStack.builder(material)
                .set(DataComponents.CUSTOM_NAME, toUndecoratedMM(name))
                .set(DataComponents.TOOLTIP_DISPLAY, HIDE_JUKEBOX)
                .build();
    }

    public void scheduleHotbarChecker() {
        if (checkerTask != null) {
            return;
        }
        this.checkerTask = MinecraftServer.getSchedulerManager()
                .buildTask(() -> {
                    var players = MinecraftServer.getConnectionManager().getOnlinePlayers();
                    if (players.isEmpty()) {
                        return;
                    }
                    for (Player player : players) {
                        if (kokkikerhoManager != null && kokkikerhoManager.isParticipating(player)) {
                            continue;
                        }
                        if (!getHotbarEnabled(player)) {
                            continue;
                        }
                        UUID uuid = player.getUuid();
                        Pos pos = player.getPosition();
                        long blockKey = (((long) pos.blockX() & 0x3FFFFFFL) << 38)
                                | (((long) pos.blockZ() & 0x3FFFFFFL) << 12)
                                | (pos.blockY() & 0xFFFL);
                        Long prev = lastCheckedBlockKey.get(uuid);
                        Hotbar current = currentHotbar.get(uuid);
                        if (prev != null && prev == blockKey && current != null) {
                            continue;
                        }
                        lastCheckedBlockKey.put(uuid, blockKey);
                        Hotbar required = isInSpawnRegion(player) ? Hotbar.SPAWN : Hotbar.DEFAULT;
                        if (current != required) {
                            giveHotbar(player, required);
                        }
                    }
                })
                .repeat(TaskSchedule.tick(15))
                .schedule();
    }

    public void shutdown() {
        if (checkerTask != null) {
            checkerTask.cancel();
            checkerTask = null;
        }
    }
}
