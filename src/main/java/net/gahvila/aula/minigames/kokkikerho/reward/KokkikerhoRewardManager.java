package net.gahvila.aula.minigames.kokkikerho.reward;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.gahvilacore.currency.GolikotAPI;
import net.gahvila.gahvilacore.currency.GolikotFormat;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.minestom.server.MinecraftServer;
import net.minestom.server.entity.Player;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Grants Ⓖolikot currency rewards for Kokkikerho wins with a persisted per-player
 * daily cap that resets at midnight Europe/Helsinki.
 */
public class KokkikerhoRewardManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(KokkikerhoRewardManager.class);
    private static final ZoneId HELSINKI_ZONE = ZoneId.of("Europe/Helsinki");
    private static final int REWARD_CENTS = 10;      // 0.10 Ⓖ per win
    private static final int DAILY_CAP_CENTS = 100;  // 1.00 Ⓖ per day per player
    private static final String REWARD_REASON = "kokkikerho_win";

    private final @Nullable GahvilaCoreMinestom core;
    private final Path dataFile;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Object lock = new Object();

    private String currentDate;
    private final Map<UUID, Integer> earnedCentsByPlayer = new LinkedHashMap<>();

    private static final class DailyRewardStore {
        String date;
        Map<String, Integer> earnedCents = new LinkedHashMap<>();
    }

    public KokkikerhoRewardManager(Path dataFolder, @Nullable GahvilaCoreMinestom core) {
        this.core = core;
        this.dataFile = dataFolder.resolve("kokkikerho_daily_rewards.json");
        this.currentDate = todayHelsinki();
        load();
    }

    public void grantWinReward(@Nullable Player winner) {
        if (winner == null) {
            return;
        }
        UUID uuid = winner.getUuid();
        final String rewardDate;
        final int toGrantCents;

        synchronized (lock) {
            ensureCurrentDateLocked();
            int alreadyEarned = earnedCentsByPlayer.getOrDefault(uuid, 0);
            int remaining = DAILY_CAP_CENTS - alreadyEarned;
            if (remaining <= 0) {
                return;
            }
            toGrantCents = Math.min(REWARD_CENTS, remaining);
            rewardDate = currentDate;
            earnedCentsByPlayer.put(uuid, alreadyEarned + toGrantCents);
            saveLocked();
        }

        BigDecimal amount = BigDecimal.valueOf(toGrantCents, 2);
        GolikotAPI api = core != null ? core.getGolikotAPI() : null;
        if (api == null) {
            api = GolikotAPI.get();
        }
        if (api == null) {
            refundReservation(uuid, rewardDate, toGrantCents);
            LOGGER.warn("[Kokkikerho] GolikotAPI unavailable; refunded reward reservation for {}", uuid);
            return;
        }
        api.add(uuid, amount, REWARD_REASON).whenComplete((result, error) -> {
            if (error != null || result == null || !result.success()) {
                refundReservation(uuid, rewardDate, toGrantCents);
                if (error != null) {
                    LOGGER.warn("[Kokkikerho] Failed to grant Ⓖolikot reward to {}: {}", uuid, error.getMessage());
                }
                return;
            }

            String delta = GolikotFormat.formatSignedDeltaMiniMessage(amount);
            MinecraftServer.getSchedulerManager().scheduleNextTick(() -> {
                Player online = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
                if (online != null && online.isOnline()) {
                    String message = GolikotFormat.message(AulaLang.pick(online,
                            "Sait " + delta + " Kokkikerhon voitosta!",
                            "You received " + delta + " for winning Kokkikerho!"));
                    online.sendMessage(toMM(message));
                }
            });
        });
    }

    public BigDecimal getEarnedToday(UUID uuid) {
        synchronized (lock) {
            ensureCurrentDateLocked();
            int cents = earnedCentsByPlayer.getOrDefault(uuid, 0);
            return BigDecimal.valueOf(cents, 2);
        }
    }

    public BigDecimal getRemainingToday(UUID uuid) {
        synchronized (lock) {
            ensureCurrentDateLocked();
            int remaining = Math.max(0, DAILY_CAP_CENTS - earnedCentsByPlayer.getOrDefault(uuid, 0));
            return BigDecimal.valueOf(remaining, 2);
        }
    }

    private void refundReservation(UUID uuid, String rewardDate, int cents) {
        synchronized (lock) {
            if (!rewardDate.equals(currentDate)) {
                return;
            }
            int current = earnedCentsByPlayer.getOrDefault(uuid, 0);
            int reverted = Math.max(0, current - cents);
            if (reverted == 0) {
                earnedCentsByPlayer.remove(uuid);
            } else {
                earnedCentsByPlayer.put(uuid, reverted);
            }
            saveLocked();
        }
    }

    private void load() {
        synchronized (lock) {
            String today = todayHelsinki();
            this.currentDate = today;
            this.earnedCentsByPlayer.clear();

            if (Files.notExists(dataFile)) {
                return;
            }
            try {
                String json = Files.readString(dataFile, StandardCharsets.UTF_8);
                DailyRewardStore loaded = gson.fromJson(json, DailyRewardStore.class);
                if (loaded != null && today.equals(loaded.date) && loaded.earnedCents != null) {
                    for (Map.Entry<String, Integer> entry : loaded.earnedCents.entrySet()) {
                        if (entry.getKey() == null || entry.getValue() == null || entry.getValue() <= 0) {
                            continue;
                        }
                        try {
                            UUID uuid = UUID.fromString(entry.getKey());
                            earnedCentsByPlayer.put(uuid, Math.min(DAILY_CAP_CENTS, entry.getValue()));
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                } else {
                    saveLocked();
                }
            } catch (IOException ex) {
                LOGGER.warn("[Kokkikerho] Failed to load daily rewards file: {}", ex.getMessage());
            }
        }
    }

    private void ensureCurrentDateLocked() {
        String today = todayHelsinki();
        if (!today.equals(currentDate)) {
            currentDate = today;
            earnedCentsByPlayer.clear();
            saveLocked();
        }
    }

    private void saveLocked() {
        DailyRewardStore store = new DailyRewardStore();
        store.date = currentDate;
        for (Map.Entry<UUID, Integer> entry : earnedCentsByPlayer.entrySet()) {
            if (entry.getValue() != null && entry.getValue() > 0) {
                store.earnedCents.put(entry.getKey().toString(), entry.getValue());
            }
        }
        String json = gson.toJson(store);
        try {
            if (dataFile.getParent() != null) {
                Files.createDirectories(dataFile.getParent());
            }
            Path tmp = dataFile.resolveSibling(dataFile.getFileName() + ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, dataFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                Files.move(tmp, dataFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            LOGGER.warn("[Kokkikerho] Failed to save daily rewards file: {}", ex.getMessage());
        }
    }

    private static String todayHelsinki() {
        return LocalDate.now(HELSINKI_ZONE).toString();
    }
}
