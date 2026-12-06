package net.gahvila.aula.minigames.kokkikerho.achievement;

import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoSpeech;
import net.gahvila.gahvilacore.i18n.Language;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.advancements.Advancement;
import net.minestom.server.advancements.AdvancementRoot;
import net.minestom.server.advancements.AdvancementTab;
import net.minestom.server.advancements.FrameType;
import net.minestom.server.advancements.Notification;
import net.minestom.server.entity.Player;
import net.minestom.server.item.Material;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Persists Kokkikerho achievements and player stats in SQLite (same schema as Paper kokkikerho.db)
 * and renders native Minestom advancement tabs & Notification toast popups.
 */
public class KokkikerhoAchievementManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(KokkikerhoAchievementManager.class);
    private static final String ROOT_ID = "kokkikerho:root";
    private static final String ROOT_BACKGROUND = "gahvila:gui/advancements/backgrounds/pitsa";
    private static final List<String> DEFAULT_DISH_IDS = List.of(
            "lohikeitto", "lihapullat_ja_muusi", "poronkaristys", "karjalanpiirakka", "nuotiomakkara_annos"
    );

    public enum LeaderboardCategory {
        MEALS("deliveries", false),
        FASTEST("fastest_ticks", true),
        FASTEST_COOP("fastest_coop_ticks", true),
        WORST("failed_meals", false);

        final String statKey;
        final boolean ascending;

        LeaderboardCategory(String statKey, boolean ascending) {
            this.statKey = statKey;
            this.ascending = ascending;
        }
    }

    public record LeaderboardEntry(UUID uuid, String name, int value) {
        public int meals() {
            return value;
        }
    }

    private final Path dataFolder;
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Kokkikerho-SQLite");
        t.setDaemon(true);
        return t;
    });

    private final Map<UUID, Set<String>> unlockedCache = new ConcurrentHashMap<>();
    private final Map<UUID, String> knownPlayerNames = new ConcurrentHashMap<>();
    private final Map<UUID, AdvancementTab> playerTabs = new ConcurrentHashMap<>();
    private final Map<UUID, Map<KokkikerhoAchievement, Advancement>> playerAdvancements = new ConcurrentHashMap<>();

    private final Map<LeaderboardCategory, Map<UUID, Integer>> statCache = new EnumMap<>(LeaderboardCategory.class);
    private final Map<LeaderboardCategory, Map<UUID, Integer>> rankCache = new EnumMap<>(LeaderboardCategory.class);
    private final Map<LeaderboardCategory, List<LeaderboardEntry>> leaderboardCache = new EnumMap<>(LeaderboardCategory.class);
    private final List<Runnable> leaderboardChangeListeners = new CopyOnWriteArrayList<>();
    private Connection connection;

    public void addLeaderboardChangeListener(Runnable listener) {
        if (listener != null) {
            leaderboardChangeListeners.add(listener);
        }
    }

    public KokkikerhoAchievementManager(Path dataFolder) {
        this.dataFolder = dataFolder;
        for (LeaderboardCategory c : LeaderboardCategory.values()) {
            statCache.put(c, Map.of());
            rankCache.put(c, Map.of());
            leaderboardCache.put(c, List.of());
        }
        initDatabase();
    }

    private void initDatabase() {
        try {
            Files.createDirectories(dataFolder);
            Path dbFile = dataFolder.resolve("kokkikerho.db");
            connection = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
            try (Statement st = connection.createStatement()) {
                // WAL + NORMAL synchronous avoids per-commit fsync stalls during join bursts
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
                st.execute("PRAGMA busy_timeout=5000");
                st.execute("""
                        CREATE TABLE IF NOT EXISTS kokkikerho_achievements (
                            uuid TEXT NOT NULL,
                            achievement_id TEXT NOT NULL,
                            unlocked_at INTEGER NOT NULL,
                            PRIMARY KEY (uuid, achievement_id)
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS kokkikerho_stats (
                            uuid TEXT NOT NULL,
                            stat_key TEXT NOT NULL,
                            stat_value INTEGER NOT NULL,
                            PRIMARY KEY (uuid, stat_key)
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS kokkikerho_delivered_dishes (
                            uuid TEXT NOT NULL,
                            dish_id TEXT NOT NULL,
                            PRIMARY KEY (uuid, dish_id)
                        )
                        """);
                st.execute("""
                        CREATE TABLE IF NOT EXISTS kokkikerho_players (
                            uuid TEXT PRIMARY KEY,
                            last_name TEXT NOT NULL
                        )
                        """);
            }
            preloadCachesFromDb();
            refreshLeaderboardCache();
        } catch (Exception ex) {
            LOGGER.error("[Kokkikerho] Failed to initialize SQLite achievements DB: {}", ex.getMessage());
        }
    }

    private void preloadCachesFromDb() {
        if (connection == null) return;
        try (Statement st = connection.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT uuid, last_name FROM kokkikerho_players")) {
                while (rs.next()) {
                    try {
                        knownPlayerNames.put(UUID.fromString(rs.getString(1)), rs.getString(2));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT uuid, achievement_id FROM kokkikerho_achievements")) {
                while (rs.next()) {
                    try {
                        UUID u = UUID.fromString(rs.getString(1));
                        unlockedCache.computeIfAbsent(u, k -> ConcurrentHashMap.newKeySet()).add(rs.getString(2));
                    } catch (IllegalArgumentException ignored) {
                    }
                }
            }
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite cache preload failed: {}", ex.getMessage());
        }
    }

    private boolean isOnAnyLeaderboard(UUID uuid) {
        for (Map<UUID, Integer> ranks : rankCache.values()) {
            if (ranks.containsKey(uuid)) {
                return true;
            }
        }
        return false;
    }

    public void loadAndSyncPlayer(Player player) {
        if (player == null || !player.isOnline()) return;
        UUID uuid = player.getUuid();
        String name = player.getUsername();

        // Serve unlocked achievements straight from in-memory cache (0 SQLite queries & 0 writes on normal lobby join)
        Set<String> unlocked = unlockedCache.getOrDefault(uuid, Set.of());
        syncPlayerAdvancementTab(player, unlocked);

        // Only update kokkikerho_players + leaderboard if this player already has Kokkikerho stats and renamed
        if (name != null && !name.isBlank() && isOnAnyLeaderboard(uuid) && !name.equals(knownPlayerNames.get(uuid))) {
            knownPlayerNames.put(uuid, name);
            dbExecutor.execute(() -> {
                upsertPlayerName(uuid, name);
                refreshLeaderboardCache();
            });
        }
    }

    public void refreshPlayerLanguage(Player player) {
        if (player == null || !player.isOnline()) return;
        Set<String> unlocked = unlockedCache.getOrDefault(player.getUuid(), Set.of());
        syncPlayerAdvancementTab(player, unlocked);
    }

    private static String tabId(UUID uuid) {
        return ROOT_ID + "_" + uuid;
    }

    private void syncPlayerAdvancementTab(Player player, Set<String> unlocked) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUuid();
        Language lang = AulaLang.lang(player);
        String id = tabId(uuid);

        // Remove any previously registered tab from Minestom's AdvancementManager (also detaches all viewers)
        // so rejoining or re-syncing never triggers "A tab with the identifier '...' already exists".
        playerTabs.remove(uuid);
        MinecraftServer.getAdvancementManager().removeTab(id);

        AdvancementRoot root = new AdvancementRoot(
                toMM("<#31553B><b>Kokkikerho</b></#31553B>"),
                Component.text(AulaLang.pick(lang, "Keittiömestarin saavutukset", "Master Chef Achievements")),
                Material.CAMPFIRE,
                FrameType.TASK,
                0f, 0f,
                ROOT_BACKGROUND
        );
        root.showToast(false);
        root.setAchieved(true);

        AdvancementTab tab = MinecraftServer.getAdvancementManager().createTab(id, root);
        Map<KokkikerhoAchievement, Advancement> map = new EnumMap<>(KokkikerhoAchievement.class);

        KokkikerhoAchievement[] values = KokkikerhoAchievement.values();
        for (int i = 0; i < values.length; i++) {
            KokkikerhoAchievement ach = values[i];
            float x = 1.5f + (i % 5) * 1.4f;
            float y = (i / 5) * 1.4f - 0.7f;
            Advancement adv = new Advancement(
                    Component.text(ach.getTitle(lang)),
                    Component.text(ach.getDescription(lang)),
                    ach.getIcon(),
                    ach.getFrameType(),
                    x, y
            );
            // Toast is suppressed during initial sync; fresh unlocks use Player#sendNotification
            adv.showToast(false);
            adv.setAchieved(unlocked.contains(ach.getId()));
            tab.createAdvancement(ach.getAdvancementId(), adv, root);
            map.put(ach, adv);
        }

        tab.addViewer(player);
        playerTabs.put(uuid, tab);
        playerAdvancements.put(uuid, map);
    }

    public void unloadPlayer(UUID uuid) {
        playerAdvancements.remove(uuid);
        playerTabs.remove(uuid);
        MinecraftServer.getAdvancementManager().removeTab(tabId(uuid));
    }

    public void unlock(Player player, KokkikerhoAchievement achievement) {
        if (player == null || !player.isOnline()) return;
        UUID uuid = player.getUuid();
        Set<String> cached = unlockedCache.get(uuid);
        if (cached != null && cached.contains(achievement.getId())) {
            return;
        }

        dbExecutor.execute(() -> {
            if (insertAchievementIfNew(uuid, achievement.getId())) {
                unlockedCache.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()).add(achievement.getId());
                MinecraftServer.getSchedulerManager().scheduleNextTick(() -> showPopup(uuid, achievement));
            }
        });
    }

    public void recordDelivery(Player player, String dishId, int secondsLeft, int teamSize, int elapsedTicks) {
        if (player == null || !player.isOnline()) return;
        UUID uuid = player.getUuid();

        if (secondsLeft >= 25) unlock(player, KokkikerhoAchievement.PIKATOIMITUS);
        if (secondsLeft <= 5) unlock(player, KokkikerhoAchievement.VIIME_SEKUNNILLA);
        if (teamSize >= 2) unlock(player, KokkikerhoAchievement.YHTEISPELI);

        String playerName = player.getUsername();
        dbExecutor.execute(() -> {
            upsertPlayerName(uuid, playerName);
            int totalDeliveries = incrementStat(uuid, "deliveries");
            if (elapsedTicks > 0) {
                updateMinStat(uuid, LeaderboardCategory.FASTEST.statKey, elapsedTicks);
                if (teamSize >= 2) {
                    updateMinStat(uuid, LeaderboardCategory.FASTEST_COOP.statKey, elapsedTicks);
                }
            }
            refreshLeaderboardCache();
            if (totalDeliveries >= 1) triggerIfNew(uuid, KokkikerhoAchievement.ENSIMMAINEN_ANNOS);
            if (totalDeliveries >= 5) triggerIfNew(uuid, KokkikerhoAchievement.VIISI_ANNOSTA);
            if (dishId != null && !dishId.isBlank()) {
                recordDeliveredDish(uuid, dishId.toLowerCase(Locale.ROOT));
                if (hasDeliveredAllDefaultDishes(uuid)) {
                    triggerIfNew(uuid, KokkikerhoAchievement.KAIKKI_RESEPTIT);
                }
            }
        });
    }

    public void recordChop(Player player) {
        if (player == null || !player.isOnline()) return;
        UUID uuid = player.getUuid();
        dbExecutor.execute(() -> {
            int chops = incrementStat(uuid, "chops");
            if (chops >= 25) {
                triggerIfNew(uuid, KokkikerhoAchievement.SILPPURI);
            }
        });
    }

    public void recordCraft(Player player) {
        unlock(player, KokkikerhoAchievement.KOKOONPANO_MESTARI);
    }

    public void recordBurn(Player player) {
        unlock(player, KokkikerhoAchievement.PALANUT_RUOKA);
    }

    public void recordFailedMeal(Player player) {
        if (player == null) return;
        UUID uuid = player.getUuid();
        String playerName = player.getUsername();
        dbExecutor.execute(() -> {
            upsertPlayerName(uuid, playerName);
            incrementStat(uuid, LeaderboardCategory.WORST.statKey);
            refreshLeaderboardCache();
        });
    }

    public void recordWrongTable(Player player) {
        unlock(player, KokkikerhoAchievement.VAARA_POYTA);
    }

    private void triggerIfNew(UUID uuid, KokkikerhoAchievement ach) {
        Set<String> cached = unlockedCache.get(uuid);
        if (cached != null && cached.contains(ach.getId())) {
            return;
        }
        if (insertAchievementIfNew(uuid, ach.getId())) {
            unlockedCache.computeIfAbsent(uuid, k -> ConcurrentHashMap.newKeySet()).add(ach.getId());
            MinecraftServer.getSchedulerManager().scheduleNextTick(() -> showPopup(uuid, ach));
        }
    }

    private void showPopup(UUID uuid, KokkikerhoAchievement ach) {
        Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(uuid);
        if (player == null || !player.isOnline()) return;

        Map<KokkikerhoAchievement, Advancement> advs = playerAdvancements.get(uuid);
        if (advs != null) {
            Advancement adv = advs.get(ach);
            if (adv != null) {
                adv.setAchieved(true);
            }
        }

        Language lang = AulaLang.lang(player);
        player.sendNotification(new Notification(
                Component.text(ach.getTitle(lang)),
                ach.getFrameType(),
                ach.getIcon()
        ));

        KokkikerhoSpeech.send(player,
                "<#4E8C5F><b>Saavutus avattu!</b></#4E8C5F> <#7AD192>" + ach.getTitle(Language.FI)
                        + "</#7AD192> <gray>- " + ach.getDescription(Language.FI) + "</gray>",
                "<#4E8C5F><b>Achievement unlocked!</b></#4E8C5F> <#7AD192>" + ach.getTitle(Language.EN)
                        + "</#7AD192> <gray>- " + ach.getDescription(Language.EN) + "</gray>");
    }

    // --- SQLite Queries ---

    private boolean insertAchievementIfNew(UUID uuid, String achievementId) {
        if (connection == null) return false;
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR IGNORE INTO kokkikerho_achievements (uuid, achievement_id, unlocked_at) VALUES (?, ?, ?)")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, achievementId);
            ps.setLong(3, System.currentTimeMillis());
            return ps.executeUpdate() > 0;
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite achievement insert failed: {}", ex.getMessage());
            return false;
        }
    }

    private int incrementStat(UUID uuid, String statKey) {
        if (connection == null) return 0;
        try {
            try (PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO kokkikerho_stats (uuid, stat_key, stat_value) VALUES (?, ?, 1)
                    ON CONFLICT(uuid, stat_key) DO UPDATE SET stat_value = stat_value + 1
                    """)) {
                ps.setString(1, uuid.toString());
                ps.setString(2, statKey);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT stat_value FROM kokkikerho_stats WHERE uuid = ? AND stat_key = ?")) {
                ps.setString(1, uuid.toString());
                ps.setString(2, statKey);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite stat update failed: {}", ex.getMessage());
            return 0;
        }
    }

    private void recordDeliveredDish(UUID uuid, String dishId) {
        if (connection == null) return;
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT OR IGNORE INTO kokkikerho_delivered_dishes (uuid, dish_id) VALUES (?, ?)")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, dishId);
            ps.executeUpdate();
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite dish insert failed: {}", ex.getMessage());
        }
    }

    private boolean hasDeliveredAllDefaultDishes(UUID uuid) {
        if (connection == null) return false;
        Set<String> delivered = new HashSet<>();
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT dish_id FROM kokkikerho_delivered_dishes WHERE uuid = ?")) {
            ps.setString(1, uuid.toString());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    delivered.add(rs.getString(1));
                }
            }
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite dish query failed: {}", ex.getMessage());
            return false;
        }
        return delivered.containsAll(DEFAULT_DISH_IDS);
    }

    public int getCompletedMeals(UUID uuid) {
        return getStat(LeaderboardCategory.MEALS, uuid);
    }

    public int getPlayerRank(UUID uuid) {
        return getRank(LeaderboardCategory.MEALS, uuid);
    }

    public int getStat(LeaderboardCategory category, UUID uuid) {
        if (uuid == null || category == null) return 0;
        Map<UUID, Integer> map = statCache.get(category);
        return map != null ? map.getOrDefault(uuid, 0) : 0;
    }

    public int getRank(LeaderboardCategory category, UUID uuid) {
        if (uuid == null || category == null) return 0;
        Map<UUID, Integer> map = rankCache.get(category);
        return map != null ? map.getOrDefault(uuid, 0) : 0;
    }

    public List<LeaderboardEntry> getTopMeals(int limit) {
        return getTopEntries(LeaderboardCategory.MEALS, limit);
    }

    public List<LeaderboardEntry> getTopEntries(LeaderboardCategory category, int limit) {
        List<LeaderboardEntry> snapshot = leaderboardCache.getOrDefault(category, List.of());
        if (limit <= 0 || snapshot.isEmpty()) {
            return List.of();
        }
        return snapshot.subList(0, Math.min(limit, snapshot.size()));
    }

    public @Nullable LeaderboardEntry getTopEntry(LeaderboardCategory category, int rank1Based) {
        List<LeaderboardEntry> snapshot = leaderboardCache.getOrDefault(category, List.of());
        int idx = rank1Based - 1;
        return (idx >= 0 && idx < snapshot.size()) ? snapshot.get(idx) : null;
    }

    public static String formatDurationTicks(int ticks) {
        if (ticks <= 0) return "-";
        double totalSeconds = ticks / 20.0;
        if (totalSeconds < 60.0) {
            return String.format(Locale.ROOT, "%.1fs", totalSeconds);
        }
        int minutes = (int) (totalSeconds / 60.0);
        double remSeconds = totalSeconds - (minutes * 60.0);
        return String.format(Locale.ROOT, "%d:%04.1f", minutes, remSeconds);
    }

    private void updateMinStat(UUID uuid, String statKey, int value) {
        if (connection == null || value <= 0) return;
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO kokkikerho_stats (uuid, stat_key, stat_value) VALUES (?, ?, ?) "
                        + "ON CONFLICT(uuid, stat_key) DO UPDATE SET stat_value = MIN(stat_value, excluded.stat_value)")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, statKey);
            ps.setInt(3, value);
            ps.executeUpdate();
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite min stat update failed: {}", ex.getMessage());
        }
    }

    private void upsertPlayerName(UUID uuid, String name) {
        if (connection == null || name == null || name.isBlank()) return;
        knownPlayerNames.put(uuid, name);
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO kokkikerho_players (uuid, last_name) VALUES (?, ?) "
                        + "ON CONFLICT(uuid) DO UPDATE SET last_name = excluded.last_name")) {
            ps.setString(1, uuid.toString());
            ps.setString(2, name);
            ps.executeUpdate();
        } catch (SQLException ex) {
            LOGGER.warn("[Kokkikerho] SQLite player name upsert failed: {}", ex.getMessage());
        }
    }

    private void refreshLeaderboardCache() {
        if (connection == null) return;
        for (LeaderboardCategory category : LeaderboardCategory.values()) {
            String orderDir = category.ascending ? "ASC" : "DESC";
            String sql = "SELECT s.uuid, COALESCE(p.last_name, '') AS player_name, s.stat_value "
                    + "FROM kokkikerho_stats s "
                    + "LEFT JOIN kokkikerho_players p ON p.uuid = s.uuid "
                    + "WHERE s.stat_key = ? AND s.stat_value > 0 "
                    + "ORDER BY s.stat_value " + orderDir + ", player_name ASC";
            List<LeaderboardEntry> nextBoard = new ArrayList<>();
            Map<UUID, Integer> nextStats = new ConcurrentHashMap<>();
            Map<UUID, Integer> nextRanks = new ConcurrentHashMap<>();
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setString(1, category.statKey);
                try (ResultSet rs = ps.executeQuery()) {
                    int rank = 1;
                    while (rs.next()) {
                        UUID uuid;
                        try {
                            uuid = UUID.fromString(rs.getString(1));
                        } catch (IllegalArgumentException ignored) {
                            continue;
                        }
                        String name = rs.getString(2);
                        if (name == null || name.isBlank()) {
                            name = uuid.toString().substring(0, 8);
                        }
                        int value = rs.getInt(3);
                        nextBoard.add(new LeaderboardEntry(uuid, name, value));
                        nextStats.put(uuid, value);
                        nextRanks.put(uuid, rank++);
                    }
                }
                statCache.put(category, nextStats);
                rankCache.put(category, nextRanks);
                leaderboardCache.put(category, List.copyOf(nextBoard));
            } catch (SQLException ex) {
                LOGGER.warn("[Kokkikerho] SQLite leaderboard query failed ({}): {}", category.name(), ex.getMessage());
            }
        }
        for (Runnable listener : leaderboardChangeListeners) {
            try {
                listener.run();
            } catch (Exception ignored) {
            }
        }
    }

    public void shutdown() {
        for (UUID uuid : new ArrayList<>(playerTabs.keySet())) {
            unloadPlayer(uuid);
        }
        dbExecutor.shutdown();
        try {
            dbExecutor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
            connection = null;
        }
    }
}
