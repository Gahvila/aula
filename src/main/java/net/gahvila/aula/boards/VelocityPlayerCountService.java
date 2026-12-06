package net.gahvila.aula.boards;

import net.gahvila.gahvilacore.minestom.plugin.ServerTelemetry;
import net.minestom.server.MinecraftServer;
import net.minestom.server.entity.Player;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.player.PlayerPluginMessageEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.network.packet.server.common.PluginMessagePacket;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiConsumer;

/**
 * Polls live proxy server player counts and dispatches server transfers over Velocity's standard
 * {@code bungeecord:main} plugin messaging channel ({@code PlayerCount} &amp; {@code Connect}).
 */
public final class VelocityPlayerCountService {

    private static final Logger LOGGER = LoggerFactory.getLogger(VelocityPlayerCountService.class);
    public static final String CHANNEL = "bungeecord:main";
    private static final String LEGACY_CHANNEL = "BungeeCord";

    private final Map<String, Integer> countsByLowerName = new ConcurrentHashMap<>();
    private final Map<String, String> watchedServers = new ConcurrentHashMap<>();
    private final List<BiConsumer<String, Integer>> listeners = new CopyOnWriteArrayList<>();

    private volatile int pollSeconds = 5;
    private volatile @Nullable Task pollTask;
    private volatile @Nullable ServerTelemetry telemetry;

    public void setTelemetry(@Nullable ServerTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    public void setWatchedServers(Collection<String> serverNames, int pollIntervalSeconds) {
        watchedServers.clear();
        if (serverNames != null) {
            for (String s : serverNames) {
                if (s != null && !s.isBlank()) {
                    String trimmed = s.trim();
                    watchedServers.put(trimmed.toLowerCase(Locale.ROOT), trimmed);
                }
            }
        }
        this.pollSeconds = Math.max(2, pollIntervalSeconds);
        restartPolling();
        pollNow();
    }

    public void addChangeListener(BiConsumer<String, Integer> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public int getPlayerCount(@Nullable String serverName) {
        if (serverName == null || serverName.isBlank()) {
            return 0;
        }
        return countsByLowerName.getOrDefault(serverName.trim().toLowerCase(Locale.ROOT), 0);
    }

    public void register(EventNode<Event> events) {
        events.addListener(PlayerPluginMessageEvent.class, event -> {
            String channel = event.getIdentifier();
            if (!CHANNEL.equals(channel) && !LEGACY_CHANNEL.equals(channel)) {
                return;
            }
            handlePluginMessage(event.getMessage());
        });

        events.addListener(PlayerSpawnEvent.class, event -> {
            if (!event.isFirstSpawn()) {
                return;
            }
            Player player = event.getPlayer();
            // Trigger an early PlayerCount poll shortly after join so spawn boards update quickly
            MinecraftServer.getSchedulerManager().buildTask(() -> {
                if (player.isOnline()) {
                    pollVia(player);
                }
            }).delay(TaskSchedule.tick(10)).schedule();
        });

        restartPolling();
    }

    /**
     * Parses an incoming BungeeCord/Velocity plugin message payload. Package-visible for unit testing.
     */
    public boolean handlePluginMessage(byte[] payload) {
        if (payload == null || payload.length < 4) {
            return false;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            String subchannel = in.readUTF();
            if (!"PlayerCount".equals(subchannel)) {
                return false;
            }
            String server = in.readUTF();
            int count = Math.max(0, in.readInt());
            updateCount(server, count);
            return true;
        } catch (IOException ex) {
            LOGGER.debug("[Boards] Ignoring malformed BungeeCord plugin message: {}", ex.getMessage());
            return false;
        }
    }

    public void updateCount(String server, int count) {
        if (server == null || server.isBlank()) return;
        String key = server.trim().toLowerCase(Locale.ROOT);
        Integer prev = countsByLowerName.put(key, Math.max(0, count));
        if (prev == null || prev != count) {
            for (BiConsumer<String, Integer> listener : listeners) {
                try {
                    listener.accept(server, count);
                } catch (Exception ex) {
                    LOGGER.warn("[Boards] PlayerCount listener threw: {}", ex.getMessage());
                }
            }
        }
    }

    public void pollNow() {
        if (watchedServers.isEmpty()) {
            return;
        }
        Collection<Player> online = MinecraftServer.getConnectionManager().getOnlinePlayers();
        if (online.isEmpty()) {
            return;
        }
        Player carrier = online.iterator().next();
        if (carrier != null && carrier.isOnline()) {
            pollVia(carrier);
        }
    }

    private void pollVia(Player carrier) {
        for (String serverName : watchedServers.values()) {
            byte[] packetBytes = encodePlayerCountRequest(serverName);
            if (packetBytes != null) {
                carrier.sendPacket(new PluginMessagePacket(CHANNEL, packetBytes));
            }
        }
    }

    public void connectPlayer(Player player, String serverName) {
        if (player == null || !player.isOnline() || serverName == null || serverName.isBlank()) {
            return;
        }
        String target = serverName.trim();
        byte[] packetBytes = encodeConnectRequest(target);
        if (packetBytes != null) {
            player.sendPacket(new PluginMessagePacket(CHANNEL, packetBytes));
            ServerTelemetry telemetryRef = this.telemetry;
            if (telemetryRef != null) {
                telemetryRef.logServerTransfer(player, target, "Board");
            }
        }
    }

    public static byte @Nullable [] encodePlayerCountRequest(String serverName) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeUTF("PlayerCount");
            out.writeUTF(serverName);
            return baos.toByteArray();
        } catch (IOException ex) {
            return null;
        }
    }

    public static byte @Nullable [] encodeConnectRequest(String serverName) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeUTF("Connect");
            out.writeUTF(serverName);
            return baos.toByteArray();
        } catch (IOException ex) {
            return null;
        }
    }

    private synchronized void restartPolling() {
        if (pollTask != null) {
            pollTask.cancel();
            pollTask = null;
        }
        if (watchedServers.isEmpty()) {
            return;
        }
        pollTask = MinecraftServer.getSchedulerManager()
                .buildTask(this::pollNow)
                .repeat(TaskSchedule.seconds(pollSeconds))
                .schedule();
    }

    public synchronized void shutdown() {
        if (pollTask != null) {
            pollTask.cancel();
            pollTask = null;
        }
        listeners.clear();
    }
}
