package net.gahvila.aula.minigames.kokkikerho.render;

import net.minestom.server.coordinate.Point;
import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.network.packet.server.play.BlockActionPacket;
import net.minestom.server.network.packet.server.play.BlockChangePacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Native Minestom packet service for Kokkikerho (replaces PacketEvents):
 * - Virtual client-side order map rendering via MapDataPacket
 * - Fake chest/barrel open/close lid animations via BlockActionPacket & BlockChangePacket
 */
public class KokkikerhoPacketService {

    private static final int VIRTUAL_MAP_ID_BASE = 900_000_000;

    private final AtomicInteger mapIdCounter = new AtomicInteger(0);
    private final Set<Integer> activeVirtualMapIds = ConcurrentHashMap.newKeySet();

    public int allocateVirtualMapId() {
        int id = VIRTUAL_MAP_ID_BASE + mapIdCounter.incrementAndGet();
        activeVirtualMapIds.add(id);
        return id;
    }

    public void releaseVirtualMapId(int mapId) {
        activeVirtualMapIds.remove(mapId);
    }

    public void unregister() {
        activeVirtualMapIds.clear();
    }

    public void sendVirtualMap(Player player, int mapId, byte[] mapBuffer) {
        if (player == null || !player.isOnline()) {
            return;
        }
        MapDataPacket.ColorContent content = new MapDataPacket.ColorContent(
                (byte) OrderMapRenderer.MAP_SIZE,
                (byte) OrderMapRenderer.MAP_SIZE,
                (byte) 0,
                (byte) 0,
                mapBuffer
        );
        player.sendPacket(new MapDataPacket(mapId, (byte) 0, true, false, List.of(), content));
    }

    public void sendFakeContainerAnimation(Player player, @Nullable Instance instance, @Nullable Point pos, boolean open) {
        if (player == null || !player.isOnline() || instance == null || pos == null) {
            return;
        }
        Block block = instance.getBlock(pos);
        byte param = (byte) (open ? 1 : 0);

        if (block.compare(Block.CHEST) || block.compare(Block.TRAPPED_CHEST) || block.compare(Block.ENDER_CHEST)) {
            player.sendPacket(new BlockActionPacket(pos, (byte) 1, param, block));
        } else if (block.compare(Block.BARREL)) {
            player.sendPacket(new BlockActionPacket(pos, (byte) 1, param, block));
            Block updated = block.withProperty("open", open ? "true" : "false");
            player.sendPacket(new BlockChangePacket(pos, updated));
        }
    }
}
