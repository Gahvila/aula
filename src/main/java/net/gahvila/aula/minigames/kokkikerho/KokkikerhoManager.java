package net.gahvila.aula.minigames.kokkikerho;

import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.hotbar.HotbarManager;
import net.gahvila.gahvilacore.actionbar.ActionBarPriority;
import net.gahvila.gahvilacore.i18n.Language;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoMusicManager;
import net.gahvila.aula.minigames.kokkikerho.audio.KokkikerhoSpeech;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoLocationManager;
import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoRegistry;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoKeys;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoLoc;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.*;
import net.gahvila.aula.minigames.kokkikerho.model.PickupMode;
import net.gahvila.aula.minigames.kokkikerho.render.KokkikerhoPacketService;
import net.gahvila.aula.minigames.kokkikerho.render.OrderMapRenderer;
import net.gahvila.aula.minigames.kokkikerho.reward.KokkikerhoRewardManager;
import net.gahvila.aula.minigames.kokkikerho.station.PickupGui;
import net.gahvila.aula.minigames.kokkikerho.station.SharedWorkbenchSession;
import net.gahvila.aula.minigames.kokkikerho.station.StationInstance;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.object.ObjectContents;
import net.kyori.adventure.title.Title;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.CommandSender;
import net.minestom.server.component.DataComponents;
import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.Entity;
import net.minestom.server.entity.EntityType;
import net.minestom.server.entity.ItemEntity;
import net.minestom.server.entity.LivingEntity;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.metadata.display.AbstractDisplayMeta;
import net.minestom.server.entity.metadata.display.ItemDisplayMeta;
import net.minestom.server.entity.metadata.display.TextDisplayMeta;
import net.minestom.server.entity.metadata.other.InteractionMeta;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.inventory.Inventory;
import net.minestom.server.inventory.InventoryType;
import net.minestom.server.item.ItemStack;
import net.minestom.server.item.Material;
import net.minestom.server.item.component.TooltipDisplay;
import net.minestom.server.network.packet.server.play.ParticlePacket;
import net.minestom.server.particle.Particle;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Central coordinator for the Kokkikerho co-op cooking minigame on Minestom 26.3.
 */
public class KokkikerhoManager {

    public enum MatchState {
        IDLE,
        COUNTDOWN,
        WAITING_FOR_ORDER,
        IN_PROGRESS
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(KokkikerhoManager.class);
    private static final int LOBBY_COUNTDOWN_SECONDS = 10;
    public static final int MATCH_DURATION_SECONDS = 60;
    private static final int MATCH_DURATION_TICKS = MATCH_DURATION_SECONDS * 20;
    private static final long JOIN_LEAVE_COOLDOWN_MS = 1000L;

    // Rotate -76 deg on X (14 deg downward incline from horizontal) so receipt hangs from skull mouth onto desk
    private static final float[] PAPER_LEFT_ROTATION = {
            (float) Math.sin(Math.toRadians(-76.0) * 0.5),
            0f,
            0f,
            (float) Math.cos(Math.toRadians(-76.0) * 0.5)
    };
    private static final float[] IDENTITY_ROTATION = {0f, 0f, 0f, 1f};
    private static final TooltipDisplay HIDE_TOOLTIP = new TooltipDisplay(true, Set.of());

    private volatile Instance lobbyWorld;
    private final HotbarManager hotbarManager;
    private final KokkikerhoRegistry registry;
    private final KokkikerhoLocationManager locationManager;
    private final KokkikerhoPacketService packetService;
    private final Random random = new Random();

    private MatchState state = MatchState.IDLE;
    private final Set<UUID> queuePlayers = new LinkedHashSet<>();
    private final Set<UUID> matchPlayers = new LinkedHashSet<>();
    private final Map<UUID, Long> joinLeaveCooldownUntil = new HashMap<>();

    private @Nullable Task countdownTask;
    private int countdownSecondsLeft;

    private @Nullable Task matchTickTask;
    private int remainingMatchTicks;
    private int lastDisplayedSecond = -1;
    private final Set<Integer> triggeredTimerWarnings = new HashSet<>();

    private @Nullable RecipeDef activeRecipe;
    private @Nullable TableData activeTable;
    private int activeVirtualMapId = -1;
    private final Map<Language, byte[]> activeMapBuffers = new EnumMap<>(Language.class);

    private @Nullable Entity orderSlipEntity;
    private @Nullable Entity orderSlipHitbox;
    private @Nullable Pos orderSlipReadyPos;
    private @Nullable Entity printingSlipDisplay;
    private @Nullable Task printerAnimTask;
    private @Nullable Entity orderSlipLabel;
    private @Nullable Entity customerEntity;
    private @Nullable Entity customerLabel;
    private final List<Entity> tableLabels = new ArrayList<>();
    private final Map<Language, BossBar> matchBossBars = new EnumMap<>(Language.class);

    private final Map<BlockPos, StationInstance> activeStations = new HashMap<>();
    private final Map<BlockPos, SharedWorkbenchSession> activeWorkbenches = new HashMap<>();
    private final Map<String, SharedWorkbenchSession> activeWorkbenchRegions = new HashMap<>();
    private final Map<UUID, Point> openPickupBlocks = new HashMap<>();

    private final KokkikerhoAchievementManager achievementManager;
    private final KokkikerhoMusicManager musicManager;
    private final KokkikerhoRewardManager rewardManager;
    private final @Nullable GahvilaCoreMinestom core;
    private final List<Consumer<UUID>> stateChangeListeners = new CopyOnWriteArrayList<>();
    private final boolean logMatches;
    private volatile boolean shuttingDown = false;

    public void addStateChangeListener(Consumer<UUID> listener) {
        if (listener != null) {
            stateChangeListeners.add(listener);
        }
    }

    private void notifyStateChange(@Nullable UUID playerId) {
        for (Consumer<UUID> listener : stateChangeListeners) {
            try {
                listener.accept(playerId);
            } catch (Exception ignored) {
            }
        }
    }

    public KokkikerhoManager(
            Instance lobbyWorld,
            Path dataFolder,
            HotbarManager hotbarManager,
            KokkikerhoRegistry registry,
            KokkikerhoLocationManager locationManager,
            KokkikerhoPacketService packetService,
            @Nullable GahvilaCoreMinestom core
    ) {
        this(lobbyWorld, dataFolder, hotbarManager, registry, locationManager, packetService, core, null, true);
    }

    public KokkikerhoManager(
            Instance lobbyWorld,
            Path dataFolder,
            HotbarManager hotbarManager,
            KokkikerhoRegistry registry,
            KokkikerhoLocationManager locationManager,
            KokkikerhoPacketService packetService,
            @Nullable GahvilaCoreMinestom core,
            @Nullable KokkikerhoAchievementManager preloadedAchievements,
            boolean logMatches
    ) {
        this.lobbyWorld = lobbyWorld;
        this.hotbarManager = hotbarManager;
        this.registry = registry;
        this.locationManager = locationManager;
        this.packetService = packetService;
        this.core = core;
        this.logMatches = logMatches;
        this.achievementManager = preloadedAchievements != null
                ? preloadedAchievements
                : new KokkikerhoAchievementManager(dataFolder);
        this.musicManager = new KokkikerhoMusicManager(dataFolder, core);
        this.rewardManager = new KokkikerhoRewardManager(dataFolder, core);
        KokkikerhoSpeech.setCore(core);
    }

    public Instance getLobbyWorld() {
        return lobbyWorld;
    }

    public void setLobbyWorld(Instance newWorld) {
        if (newWorld == null || newWorld == this.lobbyWorld) {
            return;
        }
        if (state == MatchState.WAITING_FOR_ORDER || state == MatchState.IN_PROGRESS) {
            endMatch(false, "<yellow>Kausikartta vaihtui — kierros päättyi.</yellow>");
        }
        cleanupOrphanEntities();
        this.lobbyWorld = newWorld;
    }

    public KokkikerhoAchievementManager getAchievementManager() {
        return achievementManager;
    }

    public KokkikerhoRewardManager getRewardManager() {
        return rewardManager;
    }

    public KokkikerhoMusicManager getMusicManager() {
        return musicManager;
    }

    public boolean isOrderReadyForPickup() {
        return orderSlipEntity != null || orderSlipHitbox != null;
    }

    public KokkikerhoRegistry getRegistry() {
        return registry;
    }

    public KokkikerhoLocationManager getLocationManager() {
        return locationManager;
    }

    public KokkikerhoPacketService getPacketService() {
        return packetService;
    }

    public MatchState getState() {
        return state;
    }

    public boolean isInQueue(Player player) {
        return player != null && queuePlayers.contains(player.getUuid());
    }

    public boolean isInMatch(Player player) {
        return player != null && matchPlayers.contains(player.getUuid());
    }

    public boolean isParticipating(Player player) {
        return player != null && isParticipating(player.getUuid());
    }

    public boolean isParticipating(@Nullable UUID id) {
        return id != null && (queuePlayers.contains(id) || matchPlayers.contains(id));
    }

    public @Nullable SharedWorkbenchSession getWorkbenchSessionByInventory(@Nullable Inventory inv) {
        if (inv == null) {
            return null;
        }
        for (SharedWorkbenchSession session : activeWorkbenches.values()) {
            if (session.ownsInventory(inv)) {
                return session;
            }
        }
        for (SharedWorkbenchSession session : activeWorkbenchRegions.values()) {
            if (session.ownsInventory(inv)) {
                return session;
            }
        }
        return null;
    }

    public @Nullable SharedWorkbenchSession getPlayerWorkbenchSession(Player player) {
        UUID id = player.getUuid();
        for (SharedWorkbenchSession session : activeWorkbenches.values()) {
            if (session.hasViewer(id)) {
                return session;
            }
        }
        for (SharedWorkbenchSession session : activeWorkbenchRegions.values()) {
            if (session.hasViewer(id)) {
                return session;
            }
        }
        return null;
    }

    public void handleWorkbenchRegionInteract(Player player, WorkbenchRegionData wbRegion) {
        if (!ensureMatchInProgress(player)) {
            return;
        }
        if (wbRegion == null || wbRegion.id == null) {
            return;
        }
        SharedWorkbenchSession session = activeWorkbenchRegions.get(wbRegion.id);
        if (session != null) {
            session.openFor(player);
        }
    }

    private boolean ensureMatchInProgress(Player player) {
        if (state == MatchState.IN_PROGRESS) {
            return true;
        }
        if (state == MatchState.WAITING_FOR_ORDER) {
            KokkikerhoSpeech.actionBar(player,
                    "<yellow>Nouda ensin tilaus tilaustulostimelta!</yellow>",
                    "<yellow>Pick up the order from the order printer first!</yellow>");
            playSound(player, SoundEvent.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
        }
        return false;
    }

    public void onPlayerLanguageChanged(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        achievementManager.refreshPlayerLanguage(player);
        if (!matchPlayers.contains(player.getUuid())) {
            return;
        }
        showMatchBossBar(player);
        if (state == MatchState.WAITING_FOR_ORDER && registry.isLeaveItem(player.getInventory().getItemStack(8))) {
            giveMatchLeaveItem(player);
        }
        if (state == MatchState.IN_PROGRESS && activeRecipe != null && activeTable != null && activeVirtualMapId >= 0) {
            Language lang = AulaLang.lang(player);
            ItemStack localizedMap = registry.createVirtualOrderMapItem(activeVirtualMapId, activeRecipe, activeTable.tableId, lang);
            if (registry.isOrderMap(player.getItemInOffHand())) {
                player.setItemInOffHand(localizedMap);
            } else {
                for (int i = 0; i < player.getInventory().getSize(); i++) {
                    if (registry.isOrderMap(player.getInventory().getItemStack(i))) {
                        player.getInventory().setItemStack(i, localizedMap);
                        break;
                    }
                }
            }
            resendVirtualMapIfActive(player);
        }
    }

    private void showMatchBossBar(Player player) {
        if (matchBossBars.isEmpty()) {
            return;
        }
        Language lang = AulaLang.lang(player);
        for (Map.Entry<Language, BossBar> entry : matchBossBars.entrySet()) {
            if (entry.getKey() == lang) {
                player.showBossBar(entry.getValue());
            } else {
                player.hideBossBar(entry.getValue());
            }
        }
    }

    private void hideAllMatchBossBars(Player player) {
        for (BossBar bar : matchBossBars.values()) {
            player.hideBossBar(bar);
        }
    }

    // --- Queue & Lifecycle ---

    private boolean isJoinLeaveOnCooldown(UUID id) {
        return System.currentTimeMillis() < joinLeaveCooldownUntil.getOrDefault(id, 0L);
    }

    private void markJoinLeaveCooldown(UUID id) {
        joinLeaveCooldownUntil.put(id, System.currentTimeMillis() + JOIN_LEAVE_COOLDOWN_MS);
    }

    public void join(Player player) {
        UUID id = player.getUuid();
        if (queuePlayers.contains(id) || matchPlayers.contains(id)) {
            KokkikerhoSpeech.actionBar(player,
                    "<yellow>Olet jo mukana Kokkikerhossa!</yellow>",
                    "<yellow>You are already in Kokkikerho!</yellow>");
            return;
        }
        if (isJoinLeaveOnCooldown(id)) {
            return;
        }
        if (state == MatchState.WAITING_FOR_ORDER || state == MatchState.IN_PROGRESS) {
            markJoinLeaveCooldown(id);
            matchPlayers.add(id);
            stopPlayerPose(player);
            player.refreshRecipes();
            hotbarManager.enterKokkikerhoMatch(player);
            if (state == MatchState.WAITING_FOR_ORDER) {
                giveMatchLeaveItem(player);
            }
            showMatchBossBar(player);
            musicManager.addListener(player);
            playSound(player, SoundEvent.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
            if (state == MatchState.IN_PROGRESS && activeRecipe != null && activeTable != null
                    && activeVirtualMapId >= 0) {
                giveOrderMap(player,
                        registry.createVirtualOrderMapItem(activeVirtualMapId, activeRecipe, activeTable.tableId, AulaLang.lang(player)));
                resendVirtualMapIfActive(player);
            }
            KokkikerhoSpeech.broadcastActionBar(matchPlayers,
                    "<yellow>" + player.getUsername() + "</yellow> <#7AD192>liittyi keittiöön (<white>" + matchPlayers.size() + "</white>)!</#7AD192>",
                    "<yellow>" + player.getUsername() + "</yellow> <#7AD192>joined the kitchen (<white>" + matchPlayers.size() + "</white>)!</#7AD192>");
            notifyStateChange(id);
            return;
        }

        String missing = validateSetup(AulaLang.lang(player));
        if (missing != null) {
            KokkikerhoSpeech.actionBar(player,
                    "<red>Kokkikerhoa ei voi aloittaa: <white>" + missing + "</white></red>",
                    "<red>Cannot start Kokkikerho: <white>" + missing + "</white></red>");
            return;
        }

        markJoinLeaveCooldown(id);
        queuePlayers.add(id);
        hotbarManager.enterKokkikerhoQueue(player);
        playSound(player, SoundEvent.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.2f);
        notifyStateChange(id);

        KokkikerhoSpeech.broadcastActionBar(queuePlayers,
                "<yellow>" + player.getUsername() + "</yellow> <white>liittyi jonoon (<#7AD192>" + queuePlayers.size() + "</#7AD192>).</white>",
                "<yellow>" + player.getUsername() + "</yellow> <white>joined the queue (<#7AD192>" + queuePlayers.size() + "</#7AD192>).</white>");

        if (state == MatchState.IDLE) {
            startCountdown();
        }
    }

    public boolean leave(Player player) {
        return leave(player, false, false);
    }

    public boolean leave(Player player, boolean bypassCooldown) {
        return leave(player, bypassCooldown, false);
    }

    public void leaveOnQuit(Player player) {
        leave(player, true, true);
    }

    private boolean leave(Player player, boolean bypassCooldown, boolean allowDuringInProgress) {
        UUID id = player.getUuid();
        if (!bypassCooldown && isJoinLeaveOnCooldown(id)) {
            return false;
        }
        if (!allowDuringInProgress && state == MatchState.IN_PROGRESS && matchPlayers.contains(id)) {
            KokkikerhoSpeech.actionBar(player,
                    "<red>Et voi poistua pelistä sen alettua!</red>",
                    "<red>You cannot leave once the match has started!</red>");
            return false;
        }
        closePickupBlockFor(player);

        SharedWorkbenchSession wb = getPlayerWorkbenchSession(player);
        if (wb != null) {
            player.closeInventory();
        }

        if (queuePlayers.remove(id)) {
            markJoinLeaveCooldown(id);
            restoreHotbarAfterDelay(player);
            KokkikerhoSpeech.actionBar(player,
                    "<red>Poistuit Kokkikerhon jonosta.</red>",
                    "<red>You left the Kokkikerho queue.</red>");
            if (queuePlayers.isEmpty() && state == MatchState.COUNTDOWN) {
                cancelCountdown();
                state = MatchState.IDLE;
            }
            notifyStateChange(id);
            return true;
        }

        if (matchPlayers.remove(id)) {
            markJoinLeaveCooldown(id);
            musicManager.removeListener(id);
            cleanupSingleMatchPlayer(player);
            KokkikerhoSpeech.actionBar(player,
                    "<red>Poistuit Kokkikerhosta.</red>",
                    "<red>You left Kokkikerho.</red>");
            KokkikerhoSpeech.broadcastActionBar(matchPlayers,
                    "<yellow>" + player.getUsername() + " poistui pelistä.</yellow>",
                    "<yellow>" + player.getUsername() + " left the match.</yellow>");
            if (matchPlayers.isEmpty()) {
                endMatch(false,
                        "<red>Kaikki pelaajat poistuivat. Peli päättyi.</red>",
                        "<red>All players left. Match ended.</red>");
            }
            notifyStateChange(id);
            return true;
        }
        return false;
    }

    public void forceStart(CommandSender sender) {
        if (state == MatchState.WAITING_FOR_ORDER || state == MatchState.IN_PROGRESS) {
            KokkikerhoSpeech.send(sender,
                    "<red>Kokkikerho-kierros on jo käynnissä!</red>",
                    "<red>A Kokkikerho round is already in progress!</red>");
            return;
        }
        if (queuePlayers.isEmpty()) {
            if (sender instanceof Player player) {
                join(player);
                if (queuePlayers.isEmpty()) {
                    return;
                }
            } else {
                KokkikerhoSpeech.send(sender,
                        "<red>Jonossa ei ole yhtään pelaajaa!</red>",
                        "<red>There are no players in the queue!</red>");
                return;
            }
        }
        cancelCountdown();
        startMatch();
    }

    public void forceStop(CommandSender sender) {
        if (state == MatchState.IDLE) {
            KokkikerhoSpeech.send(sender,
                    "<yellow>Kokkikerhossa ei ole aktiivista peliä tai jonoa.</yellow>",
                    "<yellow>There is no active Kokkikerho match or queue.</yellow>");
            return;
        }
        if (state == MatchState.COUNTDOWN) {
            cancelCountdown();
            List<UUID> ids = new ArrayList<>(queuePlayers);
            queuePlayers.clear();
            String cancelFi = "<red>Kokkikerhon lähtölaskenta peruutettiin.</red>";
            String cancelEn = "<red>Kokkikerho countdown was cancelled.</red>";
            List<Player> notified = new ArrayList<>();
            for (UUID id : ids) {
                Player p = getOnlinePlayer(id);
                if (p != null) {
                    hotbarManager.restoreRegionHotbar(p);
                    p.sendMessage(AulaLang.mm(p, cancelFi, cancelEn));
                    notified.add(p);
                }
            }
            KokkikerhoSpeech.speakOnly(notified, cancelFi, cancelEn);
            state = MatchState.IDLE;
            notifyStateChange(null);
            KokkikerhoSpeech.send(sender,
                    "<green>Kokkikerhon jono tyhjennettiin.</green>",
                    "<green>Kokkikerho queue cleared.</green>");
            return;
        }
        endMatch(false, "<red>Ylläpitäjä pysäytti pelin!</red>", "<red>An administrator stopped the match!</red>");
        KokkikerhoSpeech.send(sender,
                "<green>Kokkikerho pysäytettiin.</green>",
                "<green>Kokkikerho stopped.</green>");
    }

    public void reloadConfigs() {
        registry.load();
        locationManager.load();
        musicManager.reloadSongs();
    }

    private @Nullable String validateSetup(Language lang) {
        if (locationManager.getOrderPrinterPos() == null) {
            return AulaLang.pick(lang,
                    "Tilaustulostin puuttuu (/kokkikerho setorderprinter)",
                    "Order printer is missing (/kokkikerho setorderprinter)");
        }
        if (locationManager.getCompleteTables().isEmpty()) {
            return AulaLang.pick(lang,
                    "Yhtään täydellistä asiakaspöytää ei ole määritetty (/kokkikerho addtable & setcustomer)",
                    "No complete customer tables configured (/kokkikerho addtable & setcustomer)");
        }
        if (registry.getAllRecipes().isEmpty()) {
            return AulaLang.pick(lang, "Reseptejä ei ole ladattu", "No recipes loaded");
        }
        return null;
    }

    private void startCountdown() {
        state = MatchState.COUNTDOWN;
        countdownSecondsLeft = LOBBY_COUNTDOWN_SECONDS;

        countdownTask = MinecraftServer.getSchedulerManager().buildTask(() -> {
            if (queuePlayers.isEmpty()) {
                cancelCountdown();
                state = MatchState.IDLE;
                return;
            }
            if (countdownSecondsLeft <= 0) {
                cancelCountdown();
                startMatch();
                return;
            }
            if (countdownSecondsLeft <= 5 || countdownSecondsLeft == LOBBY_COUNTDOWN_SECONDS) {
                KokkikerhoSpeech.broadcastActionBar(queuePlayers,
                        "<#7AD192>Peli alkaa <white>" + countdownSecondsLeft + "</white> sekunnissa!</#7AD192>",
                        "<#7AD192>Game starts in <white>" + countdownSecondsLeft + "</white> "
                                + (countdownSecondsLeft == 1 ? "second" : "seconds") + "!</#7AD192>",
                        false);
                if (countdownSecondsLeft == 10 || countdownSecondsLeft == 5) {
                    String spokenFi = countdownSecondsLeft == 10
                            ? "Peli alkaa kymmenessä sekunnissa!"
                            : "Peli alkaa viidessä sekunnissa!";
                    String spokenEn = countdownSecondsLeft == 10
                            ? "Game starts in ten seconds!"
                            : "Game starts in five seconds!";
                    List<Player> recipients = new ArrayList<>();
                    for (UUID id : queuePlayers) {
                        Player p = getOnlinePlayer(id);
                        if (p != null) {
                            recipients.add(p);
                        }
                    }
                    KokkikerhoSpeech.speakOnly(recipients, spokenFi, spokenEn);
                }
                for (UUID id : queuePlayers) {
                    Player p = getOnlinePlayer(id);
                    if (p != null) {
                        playSound(p, SoundEvent.BLOCK_NOTE_BLOCK_PLING, 0.7f, 1.1f);
                    }
                }
            }
            countdownSecondsLeft--;
        }).repeat(TaskSchedule.tick(20)).schedule();
    }

    private void cancelCountdown() {
        if (countdownTask != null) {
            countdownTask.cancel();
            countdownTask = null;
        }
    }

    private void startMatch() {
        String missingFi = validateSetup(Language.FI);
        if (missingFi != null) {
            String missingEn = validateSetup(Language.EN);
            KokkikerhoSpeech.broadcast(queuePlayers,
                    "<red>Peliä ei voitu käynnistää: " + missingFi + "</red>",
                    "<red>Could not start the match: " + missingEn + "</red>");
            for (UUID id : new ArrayList<>(queuePlayers)) {
                Player p = getOnlinePlayer(id);
                if (p != null) {
                    hotbarManager.restoreRegionHotbar(p);
                }
            }
            queuePlayers.clear();
            state = MatchState.IDLE;
            return;
        }

        cleanupOrphanEntities();

        matchPlayers.clear();
        matchPlayers.addAll(queuePlayers);
        queuePlayers.clear();

        this.activeRecipe = registry.getRandomRecipe(random, matchPlayers.size() >= 2);
        List<TableData> tables = locationManager.getCompleteTables();
        this.activeTable = tables.get(random.nextInt(tables.size()));
        this.state = MatchState.WAITING_FOR_ORDER;
        this.remainingMatchTicks = MATCH_DURATION_TICKS;
        this.lastDisplayedSecond = MATCH_DURATION_SECONDS;
        this.triggeredTimerWarnings.clear();

        if (logMatches && activeRecipe != null && activeTable != null) {
            List<String> names = new ArrayList<>(matchPlayers.size());
            for (UUID id : matchPlayers) {
                Player p = getOnlinePlayer(id);
                names.add(p != null ? p.getUsername() : id.toString());
            }
            LOGGER.info("[Kokkikerho] Match started: players={} recipe='{}' table='#{}'",
                    names, activeRecipe.dishId, activeTable.tableId);
        }

        // Initialize active stations and shared workbenches
        activeStations.clear();
        activeWorkbenches.clear();
        activeWorkbenchRegions.clear();
        for (StationData station : locationManager.getAllStations()) {
            if (station.type == KokkikerhoLoc.KOKOONPANO) {
                activeWorkbenches.put(station.location,
                        new SharedWorkbenchSession(lobbyWorld, registry, station.location, achievementManager, null));
            } else {
                activeStations.put(station.location, new StationInstance(lobbyWorld, station, achievementManager));
            }
        }
        for (WorkbenchRegionData wbRegion : locationManager.getAllWorkbenchRegions()) {
            if (wbRegion.id != null) {
                activeWorkbenchRegions.put(wbRegion.id, new SharedWorkbenchSession(
                        lobbyWorld, registry, wbRegion.getAnchorBlockPos(), achievementManager, wbRegion.getLabelPos()));
            }
        }

        // Per-language BossBars
        matchBossBars.clear();
        matchBossBars.put(Language.FI, BossBar.bossBar(
                toMM("<#4E8C5F><b>Kokkikerho</b></#4E8C5F> <gray>|</gray> <yellow>Nouda tilaus tulostimelta!</yellow>"),
                1.0f,
                BossBar.Color.GREEN,
                BossBar.Overlay.PROGRESS));
        matchBossBars.put(Language.EN, BossBar.bossBar(
                toMM("<#4E8C5F><b>Kokkikerho</b></#4E8C5F> <gray>|</gray> <yellow>Pick up the order from the printer!</yellow>"),
                1.0f,
                BossBar.Color.GREEN,
                BossBar.Overlay.PROGRESS));

        // Prepare players
        String startFi = "<#7AD192>Tilaus on tulostumassa, käy noutamassa se.</#7AD192>";
        String startEn = "<#7AD192>The order is printing, go pick it up!</#7AD192>";
        Component startCompFi = toMM(startFi);
        Component startCompEn = toMM(startEn);
        List<Player> startedPlayers = new ArrayList<>();
        for (UUID id : matchPlayers) {
            Player player = getOnlinePlayer(id);
            if (player == null) {
                continue;
            }
            stopPlayerPose(player);
            player.refreshRecipes();
            hotbarManager.enterKokkikerhoMatch(player);
            if (state == MatchState.WAITING_FOR_ORDER) {
                giveMatchLeaveItem(player);
            }
            showMatchBossBar(player);
            playSound(player, SoundEvent.ENTITY_PLAYER_LEVELUP, 0.7f, 1.2f);
            KokkikerhoSpeech.sendHeldActionBar(player, AulaLang.lang(player) == Language.EN ? startCompEn : startCompFi, 90);
            startedPlayers.add(player);
        }
        KokkikerhoSpeech.speakOnly(startedPlayers, startFi, startEn);

        spawnCustomerAndTableLabels();
        spawnOrderSlip();

        this.matchTickTask = MinecraftServer.getSchedulerManager()
                .buildTask(this::tickMatch)
                .delay(TaskSchedule.tick(2))
                .repeat(TaskSchedule.tick(2))
                .schedule();
    }

    private void spawnOrderSlip() {
        Pos printerPos = locationManager.getOrderPrinterPos();
        if (printerPos == null || activeRecipe == null || activeTable == null) {
            return;
        }

        BlockPos printerBlockPos = locationManager.getOrderPrinterBlockPos();
        Vec dir = resolveSkullFacing(lobbyWorld, printerBlockPos);

        // Skull mouth slot is at y + 0.095; receipt emerges at mouth height and inclines down to desk
        Pos mouthOrigin = printerBlockPos != null
                ? new Pos(
                        printerBlockPos.x + 0.5 + dir.x() * 0.10,
                        printerBlockPos.y + 0.095,
                        printerBlockPos.z + 0.5 + dir.z() * 0.10)
                : printerPos;

        // Play positional printer NBS sound effect from the skull
        boolean hasNbs = musicManager.playPrinterSound(lobbyWorld.getUuid().toString(), mouthOrigin, matchPlayers);
        long fallbackTicks = Math.max(80L, musicManager.getPrinterDurationTicks());
        long songLenTicks = Math.max(1L, musicManager.getPrinterLengthTicks());

        float skullYaw = (float) Math.toDegrees(Math.atan2(-dir.x(), dir.z()));
        ItemStack displayMap = ItemStack.of(Material.MAP);

        Entity slipDisplay = new Entity(EntityType.ITEM_DISPLAY);
        slipDisplay.setNoGravity(true);
        slipDisplay.setHasPhysics(false);
        slipDisplay.setSynchronizationTicks(Long.MAX_VALUE);
        slipDisplay.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        ItemDisplayMeta slipMeta = (ItemDisplayMeta) slipDisplay.getEntityMeta();
        slipMeta.setItemStack(displayMap);
        slipMeta.setDisplayContext(ItemDisplayMeta.DisplayContext.FIXED);
        slipMeta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.FIXED);
        slipMeta.setTransformationInterpolationDuration(1);
        slipMeta.setTransformationInterpolationStartDelta(0);
        applyPaperTransform(slipMeta, 0f, 0f, 0f, 0.0f, 0.0f);
        slipDisplay.setInstance(lobbyWorld, mouthOrigin.withYaw(skullYaw).withPitch(0f));
        this.printingSlipDisplay = slipDisplay;

        final int[] tickCounter = {0};
        final boolean[] finalized = {false};
        this.printerAnimTask = MinecraftServer.getSchedulerManager().buildTask(() -> {
            if (state != MatchState.WAITING_FOR_ORDER || printingSlipDisplay == null
                    || printingSlipDisplay.isRemoved()) {
                despawnOrderSlip();
                return;
            }
            int serverTick = tickCounter[0]++;

            // Sync directly to the live NBS song tick when available (fallback to serverTick)
            double nbsTick;
            if (hasNbs && musicManager.getPrinterCurrentTick() >= 0) {
                nbsTick = musicManager.getPrinterCurrentTick();
            } else {
                nbsTick = ((double) serverTick / fallbackTicks) * 930.0;
            }

            double forward;
            float widthScale;
            float lengthScale;

            if (nbsTick < 18.0) {
                forward = 0.0;
                widthScale = 0.0f;
                lengthScale = 0.0f;
            } else if (nbsTick < 70.0) {
                double local = (nbsTick - 18.0) / 52.0;
                double ease = easeOutCubic(local);
                forward = 0.06 * ease;
                widthScale = 0.32f;
                lengthScale = (float) (0.18 * ease);
            } else if (nbsTick < 233.0) {
                double frac = (nbsTick - 70.0) / (233.0 - 70.0);
                double stepProgress = burstStepProgress(frac, 5);
                forward = 0.06 + 0.11 * stepProgress;
                widthScale = 0.32f;
                lengthScale = (float) (0.18 + 0.15 * stepProgress);
                if ((serverTick % 5) == 0) {
                    Pos particleLoc = mouthOrigin.add(dir.mul(forward * 0.6));
                    spawnParticle(Particle.CRIT, particleLoc, 1, 0.03f, 0.01f, 0.03f, 0.01f);
                }
            } else if (nbsTick < 271.0) {
                double local = (nbsTick - 233.0) / 38.0;
                double ease = easeOutCubic(local);
                forward = 0.17 + 0.04 * ease;
                widthScale = 0.32f;
                lengthScale = (float) (0.33 + 0.05 * ease);
            } else if (nbsTick < 355.0) {
                double frac = (nbsTick - 271.0) / (355.0 - 271.0);
                double stepProgress = burstStepProgress(frac, 3);
                forward = 0.21 + 0.05 * stepProgress;
                widthScale = 0.32f;
                lengthScale = (float) (0.38 + 0.06 * stepProgress);
                if ((serverTick % 5) == 0) {
                    Pos particleLoc = mouthOrigin.add(dir.mul(forward * 0.7));
                    spawnParticle(Particle.CRIT, particleLoc, 1, 0.03f, 0.01f, 0.03f, 0.01f);
                }
            } else if (nbsTick < 389.0) {
                double local = (nbsTick - 355.0) / 34.0;
                double ease = easeOutCubic(local);
                forward = 0.26 + 0.04 * ease;
                widthScale = 0.32f;
                lengthScale = (float) (0.44 + 0.02 * ease);
            } else {
                forward = 0.30;
                widthScale = 0.32f;
                lengthScale = 0.46f;
            }

            double yOffset = -0.065 * (forward / 0.30);
            ItemDisplayMeta meta = (ItemDisplayMeta) printingSlipDisplay.getEntityMeta();
            meta.setTransformationInterpolationDuration(1);
            meta.setTransformationInterpolationStartDelta(0);
            applyPaperTransform(meta, 0f, (float) yOffset, (float) forward, widthScale, lengthScale);

            boolean chimeReached = nbsTick >= 425.0 || (!hasNbs && serverTick >= fallbackTicks)
                    || (hasNbs && songLenTicks > 0 && nbsTick >= songLenTicks - 5);
            if (chimeReached && !finalized[0]) {
                finalized[0] = true;
                if (printerAnimTask != null) {
                    printerAnimTask.cancel();
                    printerAnimTask = null;
                }
                meta.setHasGlowingEffect(true);
                Pos finalDropLoc = mouthOrigin.add(dir.mul(0.30)).add(0, -0.065, 0);
                finalizePickableOrderSlip(finalDropLoc);
            }
        }).delay(TaskSchedule.tick(1)).repeat(TaskSchedule.tick(1)).schedule();
    }

    private static double burstStepProgress(double frac, int steps) {
        double scaled = Math.max(0.0, Math.min(steps, frac * steps));
        int index = Math.min(steps - 1, (int) Math.floor(scaled));
        double within = scaled - index;
        double stepFrac = within < 0.68 ? 0.0 : easeOutCubic((within - 0.68) / 0.32);
        return (index + stepFrac) / steps;
    }

    private static double easeOutCubic(double t) {
        double clamped = Math.max(0.0, Math.min(1.0, t));
        double inv = 1.0 - clamped;
        return 1.0 - inv * inv * inv;
    }

    private void finalizePickableOrderSlip(Pos deskLoc) {
        this.orderSlipReadyPos = deskLoc;

        Entity hitbox = new Entity(EntityType.INTERACTION);
        hitbox.setNoGravity(true);
        hitbox.setHasPhysics(false);
        hitbox.setSynchronizationTicks(Long.MAX_VALUE);
        hitbox.setTag(KokkikerhoKeys.ORDER_SLIP, (byte) 1);
        hitbox.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        InteractionMeta interactionMeta = (InteractionMeta) hitbox.getEntityMeta();
        interactionMeta.setWidth(0.7f);
        interactionMeta.setHeight(0.35f);
        interactionMeta.setResponse(true);
        hitbox.setInstance(lobbyWorld, deskLoc);
        this.orderSlipHitbox = hitbox;

        Pos labelLoc = deskLoc.add(0, 0.50, 0);
        Entity label = new Entity(EntityType.TEXT_DISPLAY);
        label.setNoGravity(true);
        label.setHasPhysics(false);
        label.setSynchronizationTicks(Long.MAX_VALUE);
        label.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        TextDisplayMeta textMeta = (TextDisplayMeta) label.getEntityMeta();
        textMeta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        textMeta.setAlignment(TextDisplayMeta.Alignment.CENTER);
        textMeta.setShadow(true);
        textMeta.setSeeThrough(true);
        textMeta.setViewRange(0.22f);
        textMeta.setLineWidth(140);
        textMeta.setBackgroundColor(argb(160, 20, 20, 20));
        textMeta.setScale(new Vec(0.55, 0.55, 0.55));
        textMeta.setText(toMM("<#4E8C5F><b>Uusi tilaus!</b></#4E8C5F>\n<yellow>Nappaa lappu aloittaaksesi</yellow>"));
        label.setInstance(lobbyWorld, labelLoc);
        this.orderSlipLabel = label;
    }

    private static void applyPaperTransform(
            ItemDisplayMeta meta,
            float tx,
            float ty,
            float tz,
            float widthScale,
            float lengthScale
    ) {
        meta.setTranslation(new Vec(tx, ty, tz));
        meta.setLeftRotation(PAPER_LEFT_ROTATION);
        meta.setScale(new Vec(widthScale, lengthScale, 0.25f));
        meta.setRightRotation(IDENTITY_ROTATION);
    }

    private static Vec resolveSkullFacing(Instance world, @Nullable BlockPos printerBlockPos) {
        if (printerBlockPos != null) {
            Block block = world.getBlock(printerBlockPos.x, printerBlockPos.y, printerBlockPos.z);
            String facing = block.getProperty("facing");
            if (facing != null) {
                return switch (facing.toLowerCase(Locale.ROOT)) {
                    case "north" -> new Vec(0, 0, -1);
                    case "south" -> new Vec(0, 0, 1);
                    case "west" -> new Vec(-1, 0, 0);
                    case "east" -> new Vec(1, 0, 0);
                    default -> new Vec(0, 0, 1);
                };
            }
            String rotationProp = block.getProperty("rotation");
            if (rotationProp != null) {
                try {
                    int rot = Integer.parseInt(rotationProp) & 15;
                    double rad = Math.toRadians(rot * 22.5);
                    Vec raw = new Vec(-Math.sin(rad), 0, Math.cos(rad)).normalize();
                    int fx = (int) Math.floor(printerBlockPos.x + 0.5 + raw.x());
                    int fz = (int) Math.floor(printerBlockPos.z + 0.5 + raw.z());
                    int bx = (int) Math.floor(printerBlockPos.x + 0.5 - raw.x());
                    int bz = (int) Math.floor(printerBlockPos.z + 0.5 - raw.z());
                    Block front = world.getBlock(fx, printerBlockPos.y, fz);
                    Block back = world.getBlock(bx, printerBlockPos.y, bz);
                    if (front.solid() && !back.solid()) {
                        return raw.neg();
                    }
                    return raw;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return new Vec(0, 0, 1);
    }

    private void spawnCustomerAndTableLabels() {
        if (activeTable == null || activeTable.customerSlotLocation == null) {
            return;
        }
        Pos custPos = activeTable.customerSlotLocation.toPos();
        EntityType entityType = parseCustomerEntityType(activeTable.customerEntityType);
        LivingEntity customer = new LivingEntity(entityType);
        customer.setNoGravity(true);
        customer.setHasPhysics(false);
        customer.setSynchronizationTicks(Long.MAX_VALUE);
        customer.getEntityMeta().setSilent(true);
        customer.setTag(KokkikerhoKeys.CUSTOMER_NPC, (byte) 1);
        customer.setTag(KokkikerhoKeys.TABLE_ID, activeTable.tableId);
        customer.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        customer.setInstance(lobbyWorld, custPos);
        this.customerEntity = customer;

        Pos nametagLoc = custPos.add(0, customer.getBoundingBox().height() + 0.35, 0);
        Entity custLabel = new Entity(EntityType.TEXT_DISPLAY);
        custLabel.setNoGravity(true);
        custLabel.setHasPhysics(false);
        custLabel.setSynchronizationTicks(Long.MAX_VALUE);
        custLabel.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        TextDisplayMeta custMeta = (TextDisplayMeta) custLabel.getEntityMeta();
        custMeta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
        custMeta.setAlignment(TextDisplayMeta.Alignment.CENTER);
        custMeta.setShadow(true);
        custMeta.setSeeThrough(true);
        custMeta.setViewRange(0.22f);
        custMeta.setLineWidth(150);
        custMeta.setBackgroundColor(argb(160, 15, 15, 15));
        custMeta.setScale(new Vec(0.65, 0.65, 0.65));
        custMeta.setText(toMM("<gold><b>Pöytä #" + activeTable.tableId
                + "</b></gold>\n<yellow>Odottaa tilausta...</yellow>"));
        custLabel.setInstance(lobbyWorld, nametagLoc);
        this.customerLabel = custLabel;

        // Table drop-off labels
        for (TableData table : locationManager.getCompleteTables()) {
            Pos dropLoc = table.dropOffLocation.toCenterPos(1.25);
            boolean isTarget = table.tableId.equals(activeTable.tableId);
            Entity label = new Entity(EntityType.TEXT_DISPLAY);
            label.setNoGravity(true);
            label.setHasPhysics(false);
            label.setSynchronizationTicks(Long.MAX_VALUE);
            label.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
            TextDisplayMeta tMeta = (TextDisplayMeta) label.getEntityMeta();
            tMeta.setBillboardRenderConstraints(AbstractDisplayMeta.BillboardConstraints.CENTER);
            tMeta.setAlignment(TextDisplayMeta.Alignment.CENTER);
            tMeta.setShadow(true);
            tMeta.setSeeThrough(true);
            tMeta.setViewRange(0.22f);
            tMeta.setLineWidth(130);
            tMeta.setBackgroundColor(argb(130, 15, 15, 15));
            tMeta.setScale(new Vec(0.55, 0.55, 0.55));
            tMeta.setText(toMM(isTarget
                    ? "<gold><b>★ Pöytä #" + table.tableId + " ★</b></gold>"
                    : "<gray>Pöytä #" + table.tableId + "</gray>"));
            label.setInstance(lobbyWorld, dropLoc);
            tableLabels.add(label);
        }
    }

    public void acceptOrder(Player picker) {
        if (state != MatchState.WAITING_FOR_ORDER || activeRecipe == null || activeTable == null
                || !isOrderReadyForPickup()) {
            return;
        }
        state = MatchState.IN_PROGRESS;
        remainingMatchTicks = MATCH_DURATION_TICKS;
        lastDisplayedSecond = MATCH_DURATION_SECONDS;
        triggeredTimerWarnings.clear();

        despawnOrderSlip();
        musicManager.stopPrinterSound();
        musicManager.startBackgroundMusic(matchPlayers);

        this.activeVirtualMapId = packetService.allocateVirtualMapId();
        this.activeMapBuffers.clear();
        for (Language lang : Language.values()) {
            this.activeMapBuffers.put(lang, OrderMapRenderer.renderOrderReceipt(
                    activeRecipe, activeTable.tableId, registry, MATCH_DURATION_SECONDS, lang));
        }

        ItemStack mapTemplateFi = registry.createVirtualOrderMapItem(activeVirtualMapId, activeRecipe,
                activeTable.tableId, Language.FI);
        ItemStack mapTemplateEn = registry.createVirtualOrderMapItem(activeVirtualMapId, activeRecipe,
                activeTable.tableId, Language.EN);
        String dishName = registry.getPlainDisplayName(activeRecipe);
        String orderFi = "<#7AD192><b>Tilaus vastaanotettu!</b></#7AD192> <white>" + dishName
                + "</white> <gray>→</gray> <yellow>Pöytä #" + activeTable.tableId + "</yellow> <gray>("
                + formatMatchTime(MATCH_DURATION_SECONDS) + ")</gray>";
        String orderEn = "<#7AD192><b>Order received!</b></#7AD192> <white>" + dishName
                + "</white> <gray>→</gray> <yellow>Table #" + activeTable.tableId + "</yellow> <gray>("
                + formatMatchTime(MATCH_DURATION_SECONDS) + ")</gray>";

        List<Player> orderRecipients = new ArrayList<>();
        for (UUID id : matchPlayers) {
            Player player = getOnlinePlayer(id);
            if (player == null) {
                continue;
            }
            Language lang = AulaLang.lang(player);
            removeMatchLeaveItem(player);
            giveOrderMap(player, lang == Language.EN ? mapTemplateEn : mapTemplateFi);
            byte[] buf = activeMapBuffers.getOrDefault(lang, activeMapBuffers.get(Language.DEFAULT));
            if (buf != null) {
                packetService.sendVirtualMap(player, activeVirtualMapId, buf);
            }
            playSound(player, SoundEvent.ENTITY_ITEM_PICKUP, 0.8f, 1.2f);
            playSound(player, SoundEvent.BLOCK_NOTE_BLOCK_CHIME, 0.8f, 1.3f);
            player.sendMessage(AulaLang.mm(lang, orderFi, orderEn));
            orderRecipients.add(player);
            player.showTitle(Title.title(
                    AulaLang.mm(lang, "<#7AD192><b>Uusi tilaus!</b></#7AD192>", "<#7AD192><b>New Order!</b></#7AD192>"),
                    AulaLang.mm(lang,
                            "<white>" + dishName + "</white> <gray>→ Pöytä #" + activeTable.tableId + "</gray>",
                            "<white>" + dishName + "</white> <gray>→ Table #" + activeTable.tableId + "</gray>"),
                    Title.Times.times(Duration.ofMillis(200), Duration.ofSeconds(2), Duration.ofMillis(400))));
        }
        KokkikerhoSpeech.speakOnly(orderRecipients, orderFi, orderEn);
        sendRecipeSpriteCard(orderRecipients, activeRecipe);

        updateTimerVisuals(MATCH_DURATION_SECONDS);
    }

    private void sendRecipeSpriteCard(List<Player> recipients, RecipeDef recipe) {
        if (recipients.isEmpty()) {
            return;
        }
        Map<Language, List<Component>> cachedCards = new EnumMap<>(Language.class);
        for (Player recipient : recipients) {
            Language lang = AulaLang.lang(recipient);
            List<Component> lines = cachedCards.computeIfAbsent(lang, l -> buildRecipeSpriteCard(recipe, l));
            for (Component line : lines) {
                recipient.sendMessage(line);
            }
        }
    }

    private List<Component> buildRecipeSpriteCard(RecipeDef recipe, Language lang) {
        Material dishMat = KokkikerhoRegistry.parseMaterial(recipe.material, Material.RABBIT_STEW);
        String dishName = registry.getPlainDisplayName(recipe);

        List<Component> lines = new ArrayList<>();
        lines.add(Component.empty()
                .append(AulaLang.mm(lang, "<#7AD192><b>Resepti:</b></#7AD192> ", "<#7AD192><b>Recipe:</b></#7AD192> "))
                .append(spriteForMaterial(dishMat))
                .append(Component.space())
                .append(toMM("<#7AD192><b>" + dishName + "</b></#7AD192>"))
                .append(recipe.coopOnly
                        ? AulaLang.mm(lang, " <light_purple>(Co-op haaste)</light_purple>", " <light_purple>(Co-op challenge)</light_purple>")
                        : Component.empty()));

        if (recipe.ingredients != null) {
            for (RecipeIngredient ing : recipe.ingredients) {
                IngredientDef def = registry.getIngredient(ing.itemId);
                String rawState = def != null ? def.rawState : "RAW";
                IngredientStateDef rawDef = registry.getStateDef(ing.itemId, rawState);
                IngredientStateDef finalDef = registry.getStateDef(ing.itemId, ing.state);

                Material rawMat = rawDef != null
                        ? KokkikerhoRegistry.parseMaterial(rawDef.material, Material.PAPER)
                        : Material.PAPER;
                Material finalMat = finalDef != null
                        ? KokkikerhoRegistry.parseMaterial(finalDef.material, Material.PAPER)
                        : Material.PAPER;
                String rawName = rawDef != null ? registry.getPlainDisplayName(rawDef) : ing.itemId;
                String finalName = finalDef != null ? registry.getPlainDisplayName(finalDef) : ing.itemId;

                Component line = Component.empty()
                        .append(toMM("  <gray>•</gray> "))
                        .append(spriteForMaterial(rawMat))
                        .append(Component.space())
                        .append(toMM("<white>" + rawName + "</white>"));

                List<KokkikerhoLoc> steps = resolveStationChain(ing.itemId, rawState, ing.state);
                if (steps.isEmpty()) {
                    String prep = (finalDef != null && finalDef.prepMethod != null)
                            ? finalDef.prepMethod
                            : AulaLang.pick(lang, "Valmis", "Ready");
                    line = line.append(toMM(" <dark_gray>→</dark_gray> <#7AD192>" + prep + "</#7AD192>"));
                } else {
                    for (KokkikerhoLoc station : steps) {
                        line = line.append(toMM(" <dark_gray>→</dark_gray> "))
                                .append(spriteForStation(station))
                                .append(Component.space())
                                .append(toMM("<yellow>" + station.getDisplayName(lang) + "</yellow>"));
                    }
                    line = line.append(toMM(" <dark_gray>→</dark_gray> "))
                            .append(spriteForMaterial(finalMat))
                            .append(Component.space())
                            .append(toMM("<#7AD192>" + finalName + "</#7AD192>"));
                }
                lines.add(line);
            }
        }

        lines.add(Component.empty()
                .append(AulaLang.mm(lang, "  <gray>Kokoonpano:</gray> ", "  <gray>Assembly:</gray> "))
                .append(spriteForStation(KokkikerhoLoc.KOKOONPANO))
                .append(toMM(" <yellow>" + KokkikerhoLoc.KOKOONPANO.getDisplayName(lang) + "</yellow> <dark_gray>→</dark_gray> "))
                .append(spriteForMaterial(dishMat))
                .append(Component.space())
                .append(toMM("<#7AD192>" + dishName + "</#7AD192>")));

        return lines;
    }

    private List<KokkikerhoLoc> resolveStationChain(String itemId, String fromState, String targetState) {
        if (fromState.equalsIgnoreCase(targetState)) {
            return List.of();
        }
        for (KokkikerhoLoc loc : KokkikerhoLoc.values()) {
            if (loc == KokkikerhoLoc.KOKOONPANO) {
                continue;
            }
            ProcessingRule direct = registry.getProcessingRule(itemId, fromState, loc);
            if (direct != null && direct.outputState.equalsIgnoreCase(targetState)) {
                return List.of(loc);
            }
        }
        for (KokkikerhoLoc first : KokkikerhoLoc.values()) {
            if (first == KokkikerhoLoc.KOKOONPANO) {
                continue;
            }
            ProcessingRule step1 = registry.getProcessingRule(itemId, fromState, first);
            if (step1 == null) {
                continue;
            }
            for (KokkikerhoLoc second : KokkikerhoLoc.values()) {
                if (second == KokkikerhoLoc.KOKOONPANO) {
                    continue;
                }
                ProcessingRule step2 = registry.getProcessingRule(itemId, step1.outputState, second);
                if (step2 != null && step2.outputState.equalsIgnoreCase(targetState)) {
                    return List.of(first, second);
                }
            }
        }
        return List.of();
    }

    private static Component spriteForStation(KokkikerhoLoc station) {
        return switch (station) {
            case NUOTIO -> Component.object(ObjectContents.sprite(
                    Key.key("minecraft", "items"), Key.key("minecraft", "item/campfire")));
            case LEIKKUULAUTA -> Component.object(ObjectContents.sprite(
                    Key.key("minecraft", "items"), Key.key("minecraft", "item/iron_sword")));
            case KATTILA -> Component.object(ObjectContents.sprite(
                    Key.key("minecraft", "items"), Key.key("minecraft", "item/cauldron")));
            case UUNI -> Component.object(ObjectContents.sprite(
                    Key.key("minecraft", "blocks"), Key.key("minecraft", "block/smoker_front")));
            case KOKOONPANO -> Component.object(ObjectContents.sprite(
                    Key.key("minecraft", "blocks"), Key.key("minecraft", "block/crafting_table_front")));
        };
    }

    private static final Set<Material> ITEM_ATLAS_BLOCK_MATERIALS = Set.of(
            Material.CAKE,
            Material.CAMPFIRE,
            Material.SOUL_CAMPFIRE,
            Material.CAULDRON,
            Material.SUGAR_CANE,
            Material.KELP,
            Material.BAMBOO,
            Material.NETHER_WART,
            Material.SEA_PICKLE,
            Material.BREWING_STAND,
            Material.FLOWER_POT,
            Material.HOPPER,
            Material.LANTERN,
            Material.SOUL_LANTERN,
            Material.BELL
    );

    public static Component spriteForMaterial(Material material) {
        String key = material.key().value();
        Block placedBlock = material.block();
        // In Minestom, crop/seed BlockItems (potato -> potatoes, carrot -> carrots, sweet_berries -> sweet_berry_bush,
        // pumpkin_seeds -> pumpkin_stem, etc.) map to a Block with a different key, whereas their 2D texture lives
        // in the minecraft:items atlas (item/<key>), matching Bukkit's !material.isBlock() behavior.
        if (placedBlock == null
                || !placedBlock.key().equals(material.key())
                || ITEM_ATLAS_BLOCK_MATERIALS.contains(material)) {
            return Component.object(ObjectContents.sprite(
                    Key.key("minecraft", "items"), Key.key("minecraft", "item/" + key)));
        }
        return Component.object(ObjectContents.sprite(
                Key.key("minecraft", "blocks"), Key.key("minecraft", "block/" + key)));
    }

    private void giveMatchLeaveItem(Player player) {
        player.getInventory().setItemStack(8, registry.createLeaveItem(AulaLang.lang(player)));
    }

    private void removeMatchLeaveItem(Player player) {
        for (int i = 0; i < player.getInventory().getSize(); i++) {
            if (registry.isLeaveItem(player.getInventory().getItemStack(i))) {
                player.getInventory().setItemStack(i, ItemStack.AIR);
            }
        }
        if (registry.isLeaveItem(player.getItemInOffHand())) {
            player.setItemInOffHand(ItemStack.AIR);
        }
    }

    private void giveOrderMap(Player player, ItemStack mapItem) {
        if (player.getItemInOffHand().isAir()) {
            player.setItemInOffHand(mapItem);
        } else if (!player.getInventory().addItemStack(mapItem)) {
            dropItemAtPlayer(player, mapItem);
        }
    }

    public void resendVirtualMapIfActive(Player player) {
        if (state == MatchState.IN_PROGRESS && activeVirtualMapId >= 0 && !activeMapBuffers.isEmpty()) {
            byte[] buf = activeMapBuffers.getOrDefault(AulaLang.lang(player), activeMapBuffers.get(Language.DEFAULT));
            if (buf != null) {
                packetService.sendVirtualMap(player, activeVirtualMapId, buf);
            }
        }
    }

    private void tickMatch() {
        if (state != MatchState.IN_PROGRESS) {
            return;
        }

        for (StationInstance station : activeStations.values()) {
            station.tick(2, registry);
        }

        remainingMatchTicks -= 2;
        if (remainingMatchTicks <= 0) {
            for (UUID id : matchPlayers) {
                Player p = getOnlinePlayer(id);
                if (p != null) {
                    achievementManager.recordFailedMeal(p);
                }
            }
            String dishName = activeRecipe != null ? registry.getPlainDisplayName(activeRecipe) : "";
            endMatch(false,
                    "<red><b>Aika loppui!</b></red> <gray>Tilaus jäi toimittamatta (" + dishName + ").</gray>",
                    "<red><b>Time's up!</b></red> <gray>The order was not delivered (" + dishName + ").</gray>");
            return;
        }

        int secondsLeft = (int) Math.ceil(remainingMatchTicks / 20.0);
        if (secondsLeft != lastDisplayedSecond) {
            lastDisplayedSecond = secondsLeft;
            updateTimerVisuals(secondsLeft);
            if ((secondsLeft == 30 || secondsLeft == 15 || secondsLeft == 5)
                    && triggeredTimerWarnings.add(secondsLeft)) {
                sendFunnyLowTimeWarning(secondsLeft);
            }
            if (secondsLeft <= 5) {
                for (UUID id : matchPlayers) {
                    Player p = getOnlinePlayer(id);
                    if (p != null) {
                        playSound(p, SoundEvent.BLOCK_NOTE_BLOCK_HAT, 0.8f, 1.5f);
                    }
                }
            }
        }
    }

    private void sendFunnyLowTimeWarning(int secondsLeft) {
        List<String[]> pairs = switch (secondsLeft) {
            case 30 -> List.of(
                    new String[]{
                            "<yellow>30 sekuntia! Nyt vauhtia kattiloihin tai syödään itse raakaa perunaa!</yellow>",
                            "<yellow>30 seconds! Hurry up with the pots or we're eating raw potatoes ourselves!</yellow>"
                    },
                    new String[]{
                            "<yellow>Puoli minuuttia jäljellä! Asiakas alkaa nakertaa pöydän kulmaa nälissään!</yellow>",
                            "<yellow>Half a minute left! The customer is starting to chew on the table edge!</yellow>"
                    },
                    new String[]{
                            "<yellow>30 sekuntia! Edes mestarikokki ei pelastaisi tätä tahtia ilman juoksua!</yellow>",
                            "<yellow>30 seconds! Even a master chef couldn't save this pace without running!</yellow>"
                    });
            case 15 -> List.of(
                    new String[]{
                            "<red>15 sekuntia! Paniikki päälle, kaikki palaa pohjaan jos et juokse!</red>",
                            "<red>15 seconds! Panic mode on, everything's gonna burn if you don't sprint!</red>"
                    },
                    new String[]{
                            "<red>Apua, 15 sekuntia! Keittiössä haisee jo paniikki ja palanut makkara!</red>",
                            "<red>Help, 15 seconds! The kitchen already smells like panic and burnt sausage!</red>"
                    },
                    new String[]{
                            "<red>15 sekuntia jäljellä! Heitä vaikka raaka lohi pöytään ja juokse karkuun!</red>",
                            "<red>15 seconds left! Might as well toss a raw salmon on the table and run!</red>"
                    });
            case 5 -> List.of(
                    new String[]{
                            "<dark_red><b>5 SEKUNTIA!</b></dark_red> <red>HYVÄSTI TÄHTILUOKITUS, KEITTIÖ MENEE KONKURSSIIN!</red>",
                            "<dark_red><b>5 SECONDS!</b></dark_red> <red>GOODBYE MICHELIN STAR, THE KITCHEN IS GOING BANKRUPT!</red>"
                    },
                    new String[]{
                            "<dark_red><b>5 SEKUNTIA!</b></dark_red> <red>JUOKSE! ASIAKAS SOITTAA JO TERVEYSTARKASTAJALLE!</red>",
                            "<dark_red><b>5 SECONDS!</b></dark_red> <red>RUN! THE CUSTOMER IS ALREADY CALLING THE HEALTH INSPECTOR!</red>"
                    });
            default -> List.of();
        };
        if (!pairs.isEmpty()) {
            String[] chosen = pairs.get(random.nextInt(pairs.size()));
            KokkikerhoSpeech.broadcastActionBar(matchPlayers, chosen[0], chosen[1]);
        }
    }

    private void updateTimerVisuals(int secondsLeft) {
        if (activeRecipe == null || activeTable == null) {
            return;
        }
        String dishName = registry.getPlainDisplayName(activeRecipe);
        String formattedTime = formatMatchTime(secondsLeft);
        String timeColor = secondsLeft <= 10 ? "<red>" : (secondsLeft <= 25 ? "<yellow>" : "<green>");

        if (!matchBossBars.isEmpty()) {
            float progress = Math.max(0.0f, Math.min(1.0f, (float) remainingMatchTicks / MATCH_DURATION_TICKS));
            BossBar.Color color = secondsLeft <= 10 ? BossBar.Color.RED
                    : (secondsLeft <= 25 ? BossBar.Color.YELLOW : BossBar.Color.GREEN);
            BossBar fiBar = matchBossBars.get(Language.FI);
            if (fiBar != null) {
                fiBar.progress(progress);
                fiBar.color(color);
                fiBar.name(toMM("<#4E8C5F><b>Tilaus:</b></#4E8C5F> <white>" + dishName
                        + "</white> <gray>|</gray> <#7AD192>Pöytä #" + activeTable.tableId
                        + "</#7AD192> <gray>|</gray> " + timeColor + "<b>" + formattedTime + "</b>"));
            }
            BossBar enBar = matchBossBars.get(Language.EN);
            if (enBar != null) {
                enBar.progress(progress);
                enBar.color(color);
                enBar.name(toMM("<#4E8C5F><b>Order:</b></#4E8C5F> <white>" + dishName
                        + "</white> <gray>|</gray> <#7AD192>Table #" + activeTable.tableId
                        + "</#7AD192> <gray>|</gray> " + timeColor + "<b>" + formattedTime + "</b>"));
            }
        }

        if (customerLabel != null && !customerLabel.isRemoved()) {
            TextDisplayMeta meta = (TextDisplayMeta) customerLabel.getEntityMeta();
            meta.setText(toMM("<#4E8C5F><b>Pöytä #" + activeTable.tableId + "</b></#4E8C5F>\n"
                    + "<white>" + dishName + "</white> <gray>-</gray> " + timeColor + formattedTime));
        }
    }

    private String formatMatchTime(int totalSeconds) {
        int safe = Math.max(0, totalSeconds);
        return String.format("%02d:%02d", safe / 60, safe % 60);
    }

    // --- Station & Delivery Interactions ---

    public void handleStationInteract(Player player, Point blockPos, StationData stationData, boolean isRightClick) {
        if (!ensureMatchInProgress(player)) {
            return;
        }
        if (stationData.type == KokkikerhoLoc.KOKOONPANO) {
            if (!isRightClick) {
                return;
            }
            SharedWorkbenchSession session = activeWorkbenches.get(stationData.location);
            if (session != null) {
                session.openFor(player);
            }
            return;
        }

        StationInstance instance = activeStations.get(stationData.location);
        if (instance == null) {
            return;
        }

        // Cutting board chops on either left or right click when processing
        if (stationData.type.isCuttingBoard() && instance.getStage() == StationInstance.Stage.PROCESSING) {
            if (isRightClick && player.isSneaking()) {
                ItemStack retrieved = instance.takeItem();
                if (retrieved != null) {
                    giveItemToPlayer(player, retrieved);
                    KokkikerhoSpeech.speakItemName(player, retrieved);
                    playSound(player, SoundEvent.ENTITY_ITEM_PICKUP, 0.7f, 1.0f);
                }
                return;
            }
            instance.performChop(player, registry);
            return;
        }

        if (!isRightClick) {
            return;
        }

        // Empty station -> try placing item from main hand
        if (instance.isEmpty()) {
            Language lang = AulaLang.lang(player);
            ItemStack hand = player.getItemInMainHand();
            if (hand.isAir()) {
                KokkikerhoSpeech.showActionBar(player, "kokkikerho:station", ActionBarPriority.NORMAL,
                        AulaLang.mm(lang,
                                "<gray>" + stationData.type.getDisplayName(lang) + " - Pidä raaka-ainetta kädessä!</gray>",
                                "<gray>" + stationData.type.getDisplayName(lang) + " - Hold an ingredient in your hand!</gray>"),
                        2500L);
                return;
            }
            String itemId = registry.getItemId(hand);
            String itemState = registry.getItemState(hand);
            if (itemId == null || itemState == null) {
                KokkikerhoSpeech.showActionBar(player, "kokkikerho:station", ActionBarPriority.NORMAL,
                        AulaLang.mm(lang,
                                "<red>Tätä esinettä ei voi käsitellä täällä!</red>",
                                "<red>This item cannot be processed here!</red>"),
                        2500L);
                playSound(player, SoundEvent.ENTITY_VILLAGER_NO, 0.6f, 1.0f);
                return;
            }
            ProcessingRule rule = registry.getProcessingRule(itemId, itemState, stationData.type);
            if (rule == null) {
                KokkikerhoSpeech.showActionBar(player, "kokkikerho:station", ActionBarPriority.NORMAL,
                        AulaLang.mm(lang,
                                "<red>Tätä raaka-ainetta ei voi käsitellä asemalla: <white>"
                                        + stationData.type.getDisplayName(lang) + "</white>!</red>",
                                "<red>This ingredient cannot be processed at: <white>"
                                        + stationData.type.getDisplayName(lang) + "</white>!</red>"),
                        2500L);
                playSound(player, SoundEvent.ENTITY_VILLAGER_NO, 0.6f, 1.0f);
                return;
            }

            ItemStack single = hand.withAmount(1);
            int remaining = hand.amount() - 1;
            player.setItemInMainHand(remaining > 0 ? hand.withAmount(remaining) : ItemStack.AIR);
            instance.setLastPlacedBy(player.getUuid());
            instance.startProcessing(single, itemId, itemState, rule, registry);
            playSoundAt(blockPos, SoundEvent.ENTITY_ITEM_FRAME_ADD_ITEM, 0.8f, 1.1f);
            return;
        }

        // Ready or burnt -> any teammate can grab immediately
        if (instance.isReadyOrBurnt()) {
            ItemStack output = instance.takeItem();
            if (output != null) {
                giveItemToPlayer(player, output);
                KokkikerhoSpeech.speakItemName(player, output);
                playSound(player, SoundEvent.ENTITY_ITEM_PICKUP, 0.8f, 1.2f);
            }
            return;
        }

        // Processing on timed station -> require sneaking to pull early
        if (stationData.type.isTimed() && instance.getStage() == StationInstance.Stage.PROCESSING) {
            if (!player.isSneaking()) {
                KokkikerhoSpeech.showActionBar(player, "kokkikerho:station", ActionBarPriority.NORMAL,
                        AulaLang.mm(player,
                                "<yellow>Ruoka valmistuu vielä! <gray>(Kyykisty + klikkaa poistaaksesi)</gray></yellow>",
                                "<yellow>Food is still cooking! <gray>(Sneak + click to remove)</gray></yellow>"),
                        2500L);
                playSound(player, SoundEvent.BLOCK_NOTE_BLOCK_BASS, 0.5f, 0.8f);
                return;
            }
            ItemStack retrieved = instance.takeItem();
            if (retrieved != null) {
                giveItemToPlayer(player, retrieved);
                KokkikerhoSpeech.speakItemName(player, retrieved);
                playSound(player, SoundEvent.ENTITY_ITEM_PICKUP, 0.7f, 1.0f);
            }
        }
    }

    public void handlePickupSpotInteract(Player player, @Nullable Point blockPos, PickupSpotData spot) {
        if (!ensureMatchInProgress(player)) {
            return;
        }
        Map<String, ItemStack> validItems = new LinkedHashMap<>();
        for (String id : spot.getEffectiveIngredientIds()) {
            ItemStack item = registry.createRawIngredientItem(id);
            if (item != null) {
                validItems.putIfAbsent(id, item);
            }
        }
        if (validItems.isEmpty()) {
            KokkikerhoSpeech.actionBar(player,
                    "<red>Noutopisteellä ei ole kelvollisia raaka-aineita!</red>",
                    "<red>This pickup spot has no valid ingredients!</red>");
            return;
        }

        if (validItems.size() == 1 && spot.mode == PickupMode.DIRECT_GIVE) {
            ItemStack rawItem = validItems.values().iterator().next();
            giveItemToPlayer(player, rawItem);
            KokkikerhoSpeech.speakItemName(player, rawItem);
            playSound(player, SoundEvent.ENTITY_ITEM_PICKUP, 0.8f, 1.25f);
            return;
        }

        PickupGui gui;
        if (validItems.size() == 1) {
            Map.Entry<String, ItemStack> entry = validItems.entrySet().iterator().next();
            String ingredientId = entry.getKey();
            ItemStack rawItem = entry.getValue();
            IngredientDef def = registry.getIngredient(ingredientId);
            IngredientStateDef rawDef = def != null ? registry.getStateDef(ingredientId, def.rawState) : null;
            String plainName = rawDef != null ? registry.getPlainDisplayName(rawDef) : ingredientId;

            gui = new PickupGui(
                    InventoryType.CHEST_3_ROW,
                    AulaLang.mm(player,
                            "<#31553B><b>Raaka-aine: <white>" + plainName + "</white></b></#31553B>",
                            "<#31553B><b>Ingredient: <white>" + plainName + "</white></b></#31553B>"),
                    blockPos);
            for (int i = 0; i < gui.getSize(); i++) {
                gui.setItemStack(i, rawItem);
                gui.setSlotIngredient(i, ingredientId);
            }
        } else {
            List<Map.Entry<String, ItemStack>> entries = new ArrayList<>(validItems.entrySet());
            InventoryType invType = entries.size() > 9 ? InventoryType.CHEST_6_ROW : InventoryType.CHEST_3_ROW;
            gui = new PickupGui(
                    invType,
                    AulaLang.mm(player,
                            "<#31553B><b>Raaka-aineet <gray>(" + entries.size() + " kpl)</gray></b></#31553B>",
                            "<#31553B><b>Ingredients <gray>(" + entries.size() + ")</gray></b></#31553B>"),
                    blockPos);
            populateMultiIngredientGui(gui, entries);
        }

        if (blockPos != null) {
            openPickupBlocks.put(player.getUuid(), blockPos);
            packetService.sendFakeContainerAnimation(player, lobbyWorld, blockPos, true);
            Block block = lobbyWorld.getBlock(blockPos);
            if (block.compare(Block.BARREL)) {
                playSoundAt(player, blockPos, SoundEvent.BLOCK_BARREL_OPEN, 0.7f, 1.0f);
            } else if (block.compare(Block.CHEST) || block.compare(Block.TRAPPED_CHEST)
                    || block.compare(Block.ENDER_CHEST)) {
                playSoundAt(player, blockPos, SoundEvent.BLOCK_CHEST_OPEN, 0.7f, 1.0f);
            }
        }
        player.openInventory(gui);
    }

    private void populateMultiIngredientGui(PickupGui gui, List<Map.Entry<String, ItemStack>> entries) {
        int count = entries.size();
        if (count <= 5) {
            int[] cols = switch (count) {
                case 2 -> new int[]{2, 6};
                case 3 -> new int[]{1, 4, 7};
                case 4 -> new int[]{1, 3, 5, 7};
                default -> new int[]{0, 2, 4, 6, 8};
            };
            for (int i = 0; i < count; i++) {
                fillIngredientColumn(gui, 0, cols[i], entries.get(i).getKey(), entries.get(i).getValue());
            }
        } else if (count <= 9) {
            for (int i = 0; i < count; i++) {
                fillIngredientColumn(gui, 0, i, entries.get(i).getKey(), entries.get(i).getValue());
            }
        } else if (count <= 18) {
            for (int i = 0; i < count; i++) {
                int startRow = i < 9 ? 0 : 3;
                int col = i % 9;
                fillIngredientColumn(gui, startRow, col, entries.get(i).getKey(), entries.get(i).getValue());
            }
        } else {
            int limit = Math.min(count, gui.getSize());
            for (int i = 0; i < limit; i++) {
                gui.setItemStack(i, entries.get(i).getValue());
                gui.setSlotIngredient(i, entries.get(i).getKey());
            }
        }

        ItemStack divider = ItemStack.builder(Material.GRAY_STAINED_GLASS_PANE)
                .set(DataComponents.CUSTOM_NAME, Component.text(" "))
                .set(DataComponents.TOOLTIP_DISPLAY, HIDE_TOOLTIP)
                .build();
        for (int slot = 0; slot < gui.getSize(); slot++) {
            if (gui.getIngredientAtSlot(slot) == null) {
                gui.setItemStack(slot, divider);
                gui.addDividerSlot(slot);
            }
        }
    }

    private void fillIngredientColumn(PickupGui gui, int startRow, int col, String ingredientId, ItemStack template) {
        for (int r = startRow; r < startRow + 3; r++) {
            int slot = r * 9 + col;
            gui.setItemStack(slot, template);
            gui.setSlotIngredient(slot, ingredientId);
        }
    }

    public void closePickupBlockFor(Player player) {
        Point blockPos = openPickupBlocks.remove(player.getUuid());
        if (blockPos != null) {
            packetService.sendFakeContainerAnimation(player, lobbyWorld, blockPos, false);
            Block block = lobbyWorld.getBlock(blockPos);
            if (block.compare(Block.BARREL)) {
                playSoundAt(player, blockPos, SoundEvent.BLOCK_BARREL_CLOSE, 0.7f, 1.0f);
            } else if (block.compare(Block.CHEST) || block.compare(Block.TRAPPED_CHEST)
                    || block.compare(Block.ENDER_CHEST)) {
                playSoundAt(player, blockPos, SoundEvent.BLOCK_CHEST_CLOSE, 0.7f, 1.0f);
            }
        }
    }

    public void handleTableDelivery(Player player, String clickedTableId) {
        if (state == MatchState.WAITING_FOR_ORDER) {
            KokkikerhoSpeech.actionBar(player,
                    "<yellow>Nouda ensin tilaus tilaustulostimelta!</yellow>",
                    "<yellow>Pick up the order from the order printer first!</yellow>");
            return;
        }
        if (state != MatchState.IN_PROGRESS || activeTable == null || activeRecipe == null) {
            return;
        }
        if (!activeTable.tableId.equalsIgnoreCase(clickedTableId)) {
            achievementManager.recordWrongTable(player);
            KokkikerhoSpeech.actionBar(player,
                    "<red>Väärä pöytä! Tämä tilaus kuuluu pöytään <yellow>#" + activeTable.tableId + "</yellow>!</red>",
                    "<red>Wrong table! This order belongs to table <yellow>#" + activeTable.tableId + "</yellow>!</red>");
            playSound(player, SoundEvent.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return;
        }

        ItemStack held = player.getItemInMainHand();
        String heldDishId = registry.getDishId(held);
        String expectedName = registry.getPlainDisplayName(activeRecipe);

        if (heldDishId == null) {
            KokkikerhoSpeech.actionBar(player,
                    "<yellow>Pidä kädessäsi valmista annosta (<white>" + expectedName + "</white>)!</yellow>",
                    "<yellow>Hold the finished dish (<white>" + expectedName + "</white>) in your hand!</yellow>");
            playSound(player, SoundEvent.ENTITY_VILLAGER_NO, 0.7f, 1.0f);
            return;
        }

        if (!heldDishId.equalsIgnoreCase(activeRecipe.dishId)) {
            KokkikerhoSpeech.actionBar(player,
                    "<red>Väärä annos! Asiakas tilasi: <white>" + expectedName + "</white>!</red>",
                    "<red>Wrong dish! The customer ordered: <white>" + expectedName + "</white>!</red>");
            playSound(player, SoundEvent.ENTITY_VILLAGER_NO, 0.8f, 1.0f);
            return;
        }

        // Successful delivery!
        int remaining = held.amount() - 1;
        player.setItemInMainHand(remaining > 0 ? held.withAmount(remaining) : ItemStack.AIR);

        Pos dropCenter = activeTable.dropOffLocation.toCenterPos(1.2);
        spawnParticle(Particle.HAPPY_VILLAGER, dropCenter, 20, 0.4f, 0.3f, 0.4f, 0.1f);
        spawnParticle(Particle.HEART, dropCenter.add(0, 0.4, 0), 8, 0.3f, 0.3f, 0.3f, 0.05f);
        if (customerEntity != null && !customerEntity.isRemoved()) {
            spawnParticle(Particle.TOTEM_OF_UNDYING, customerEntity.getPosition().add(0, 1.2, 0),
                    15, 0.3f, 0.4f, 0.3f, 0.1f);
        }

        int secLeft = Math.max(0, (int) Math.ceil(remainingMatchTicks / 20.0));
        int elapsedTicks = Math.max(1, MATCH_DURATION_TICKS - remainingMatchTicks);
        int teamSize = matchPlayers.size();
        for (UUID participantId : matchPlayers) {
            Player participant = getOnlinePlayer(participantId);
            if (participant != null) {
                achievementManager.recordDelivery(participant, activeRecipe.dishId, secLeft, teamSize, elapsedTicks);
                rewardManager.grantWinReward(participant);
            }
        }
        endMatch(true,
                "<white>Tilaus toimitettu:</white> <yellow>" + expectedName
                        + "</yellow> <gray>(Pöytä #" + activeTable.tableId + ", aikaa jäljellä: " + formatMatchTime(secLeft)
                        + ")</gray>",
                "<white>Order delivered:</white> <yellow>" + expectedName
                        + "</yellow> <gray>(Table #" + activeTable.tableId + ", time left: " + formatMatchTime(secLeft)
                        + ")</gray>");
    }

    // --- End & Cleanup ---

    public void endMatch(boolean victory, String chatSummaryFi) {
        endMatch(victory, chatSummaryFi, chatSummaryFi);
    }

    public void endMatch(boolean victory, String chatSummaryFi, String chatSummaryEn) {
        if (matchTickTask != null) {
            matchTickTask.cancel();
            matchTickTask = null;
        }
        cancelCountdown();

        String dishName = activeRecipe != null ? registry.getPlainDisplayName(activeRecipe) : "";
        if (logMatches && !matchPlayers.isEmpty()) {
            int elapsedSec = Math.max(0, (MATCH_DURATION_TICKS - remainingMatchTicks) / 20);
            String recipeId = activeRecipe != null ? activeRecipe.dishId : null;
            String plainReason = chatSummaryFi != null ? chatSummaryFi.replaceAll("<[^>]+>", "") : "";
            LOGGER.info("[Kokkikerho] Match ended: result={} players={} recipe='{}' elapsed={}s ({})",
                    victory ? "VICTORY" : "FAILED",
                    matchPlayers.size(),
                    recipeId != null ? recipeId : "-",
                    elapsedSec,
                    plainReason);
        }
        Title.Times endTimes = Title.Times.times(Duration.ofMillis(200), Duration.ofSeconds(3), Duration.ofMillis(500));
        Title endTitleFi = victory
                ? Title.title(toMM("<green><b>Tilaus toimitettu!</b></green>"), toMM("<gold>" + dishName + "</gold>"), endTimes)
                : Title.title(toMM("<red><b>Aika loppui!</b></red>"), toMM("<gray>Tilaus jäi toimittamatta</gray>"), endTimes);
        Title endTitleEn = victory
                ? Title.title(toMM("<green><b>Order delivered!</b></green>"), toMM("<gold>" + dishName + "</gold>"), endTimes)
                : Title.title(toMM("<red><b>Time's up!</b></red>"), toMM("<gray>Order was not delivered</gray>"), endTimes);

        for (SharedWorkbenchSession session : activeWorkbenches.values()) {
            session.clearAndCloseAll();
        }
        activeWorkbenches.clear();
        for (SharedWorkbenchSession session : activeWorkbenchRegions.values()) {
            session.clearAndCloseAll();
        }
        activeWorkbenchRegions.clear();
        cleanupOrphanEntities();
        musicManager.stopPrinterSound();

        boolean letSongFinish = !shuttingDown
                && state == MatchState.IN_PROGRESS
                && remainingMatchTicks <= 100
                && !matchPlayers.isEmpty();
        if (letSongFinish) {
            musicManager.finishBackgroundMusicGracefully();
        } else {
            musicManager.stopBackgroundMusic();
        }

        for (StationInstance station : activeStations.values()) {
            station.clear();
        }
        activeStations.clear();

        despawnOrderSlip();
        despawnCustomerAndLabels();

        if (activeVirtualMapId >= 0) {
            packetService.releaseVirtualMapId(activeVirtualMapId);
            activeVirtualMapId = -1;
        }
        activeMapBuffers.clear();

        List<UUID> participants = new ArrayList<>(matchPlayers);
        matchPlayers.clear();

        List<Player> endedPlayers = new ArrayList<>();
        for (UUID id : participants) {
            Player player = getOnlinePlayer(id);
            if (player == null) {
                continue;
            }

            closePickupBlockFor(player);
            if (player.getOpenInventory() instanceof PickupGui) {
                player.closeInventory();
            }
            cleanupSingleMatchPlayer(player);

            Language lang = AulaLang.lang(player);
            player.sendMessage(AulaLang.mm(lang, chatSummaryFi, chatSummaryEn));
            endedPlayers.add(player);
            player.showTitle(lang == Language.EN ? endTitleEn : endTitleFi);
            playSound(player,
                    victory ? SoundEvent.UI_TOAST_CHALLENGE_COMPLETE : SoundEvent.ENTITY_VILLAGER_NO,
                    0.85f, 1.0f);
        }
        if (!shuttingDown) {
            KokkikerhoSpeech.speakOnly(endedPlayers, chatSummaryFi, chatSummaryEn);
        }

        matchBossBars.clear();
        activeRecipe = null;
        activeTable = null;
        state = MatchState.IDLE;
        notifyStateChange(null);
    }

    public void shutdown() {
        this.shuttingDown = true;
        if (state == MatchState.WAITING_FOR_ORDER || state == MatchState.IN_PROGRESS) {
            endMatch(false, "<red>Palvelin sammutettiin.</red>", "<red>Server shutting down.</red>");
        } else {
            cancelCountdown();
            for (UUID id : new ArrayList<>(queuePlayers)) {
                Player player = getOnlinePlayer(id);
                if (player != null) {
                    hotbarManager.restoreRegionHotbar(player);
                }
            }
            queuePlayers.clear();
            state = MatchState.IDLE;
        }
        cleanupOrphanEntities();
        registry.unregisterMinestomRecipes();
        packetService.unregister();
        musicManager.stopAll();
        achievementManager.shutdown();
    }

    public void cleanupPlayerOnJoinIfNeeded(Player player) {
        if (isParticipating(player)) {
            return;
        }
        for (int i = 0; i < player.getInventory().getSize(); i++) {
            ItemStack item = player.getInventory().getItemStack(i);
            if (registry.isKokkikerhoItem(item)) {
                player.getInventory().setItemStack(i, ItemStack.AIR);
            }
        }
        if (registry.isKokkikerhoItem(player.getItemInOffHand())) {
            player.setItemInOffHand(ItemStack.AIR);
        }
    }

    private void cleanupSingleMatchPlayer(Player player) {
        closePickupBlockFor(player);
        hideAllMatchBossBars(player);
        player.getInventory().setCursorItem(ItemStack.AIR);
        restoreHotbarAfterDelay(player);
    }

    private void restoreHotbarAfterDelay(Player player) {
        player.getInventory().clear();
        if (!shuttingDown && MinecraftServer.isStarted()) {
            MinecraftServer.getSchedulerManager().buildTask(() -> {
                if (player.isOnline() && !isParticipating(player)) {
                    hotbarManager.restoreRegionHotbar(player);
                }
            }).delay(TaskSchedule.tick(15)).schedule();
        } else {
            hotbarManager.restoreRegionHotbar(player);
        }
    }

    private void despawnOrderSlip() {
        if (printerAnimTask != null) {
            printerAnimTask.cancel();
            printerAnimTask = null;
        }
        if (printingSlipDisplay != null) {
            if (!printingSlipDisplay.isRemoved()) {
                printingSlipDisplay.remove();
            }
            printingSlipDisplay = null;
        }
        if (orderSlipHitbox != null) {
            if (!orderSlipHitbox.isRemoved()) {
                orderSlipHitbox.remove();
            }
            orderSlipHitbox = null;
        }
        orderSlipReadyPos = null;
        if (orderSlipEntity != null) {
            if (!orderSlipEntity.isRemoved()) {
                orderSlipEntity.remove();
            }
            orderSlipEntity = null;
        }
        if (orderSlipLabel != null) {
            if (!orderSlipLabel.isRemoved()) {
                orderSlipLabel.remove();
            }
            orderSlipLabel = null;
        }
    }

    private void despawnCustomerAndLabels() {
        if (customerEntity != null) {
            if (!customerEntity.isRemoved()) {
                customerEntity.remove();
            }
            customerEntity = null;
        }
        if (customerLabel != null) {
            if (!customerLabel.isRemoved()) {
                customerLabel.remove();
            }
            customerLabel = null;
        }
        for (Entity label : tableLabels) {
            if (label != null && !label.isRemoved()) {
                label.remove();
            }
        }
        tableLabels.clear();
    }

    private void cleanupOrphanEntities() {
        for (Entity entity : new ArrayList<>(lobbyWorld.getEntities())) {
            if (entity.hasTag(KokkikerhoKeys.MANAGED_ENTITY)
                    || (entity instanceof ItemEntity itemEntity
                            && registry.isKokkikerhoItem(itemEntity.getItemStack()))) {
                entity.remove();
            }
        }
    }

    private void giveItemToPlayer(Player player, ItemStack item) {
        if (player.getItemInMainHand().isAir()) {
            player.setItemInMainHand(item);
            return;
        }
        if (!player.getInventory().addItemStack(item)) {
            dropItemAtPlayer(player, item);
        }
    }

    public void spawnDroppedItem(Player player, ItemStack item) {
        if (item == null || item.isAir()) {
            return;
        }
        ItemEntity dropped = new ItemEntity(item);
        dropped.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        dropped.setPickupDelay(Duration.ofMillis(1500));
        Pos eye = player.getPosition().add(0, player.getEyeHeight() - 0.3, 0);
        dropped.setInstance(lobbyWorld, eye);
        dropped.setVelocity(player.getPosition().direction().mul(5.0));
    }

    private void dropItemAtPlayer(Player player, ItemStack item) {
        ItemEntity dropped = new ItemEntity(item);
        dropped.setTag(KokkikerhoKeys.MANAGED_ENTITY, (byte) 1);
        dropped.setPickupDelay(Duration.ofMillis(500));
        dropped.setInstance(lobbyWorld, player.getPosition().add(0, 0.8, 0));
    }

    public static EntityType parseCustomerEntityType(@Nullable String name) {
        if (name != null && !name.isBlank()) {
            String key = name.trim().toLowerCase(Locale.ROOT);
            if (!key.contains(":")) {
                key = "minecraft:" + key;
            }
            EntityType parsed = EntityType.fromKey(key);
            if (parsed != null && parsed != EntityType.PLAYER) {
                return parsed;
            }
        }
        return EntityType.VILLAGER;
    }

    private void broadcastQueue(String miniMessage) {
        KokkikerhoSpeech.broadcast(queuePlayers, miniMessage);
    }

    private void stopPlayerPose(Player player) {
        GahvilaCoreMinestom resolved = core != null ? core : GahvilaCoreMinestom.getInstance();
        if (resolved != null && resolved.getPoseManager() != null) {
            resolved.getPoseManager().stopPose(player, false);
        }
    }

    private @Nullable Player getOnlinePlayer(UUID id) {
        Player p = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(id);
        return (p != null && p.isOnline()) ? p : null;
    }

    private void spawnParticle(Particle particle, Pos loc, int count, float ox, float oy, float oz, float speed) {
        ParticlePacket packet = new ParticlePacket(
                particle, false, false, loc.x(), loc.y(), loc.z(), ox, oy, oz, speed, count);
        lobbyWorld.sendGroupedPacket(packet);
    }

    private static void playSound(Player player, SoundEvent sound, float volume, float pitch) {
        player.playSound(Sound.sound(sound, Sound.Source.MASTER, volume, pitch));
    }

    private static void playSoundAt(Player player, Point pos, SoundEvent sound, float volume, float pitch) {
        player.playSound(
                Sound.sound(sound, Sound.Source.BLOCK, volume, pitch),
                pos.x() + 0.5, pos.y() + 0.5, pos.z() + 0.5);
    }

    private void playSoundAt(Point pos, SoundEvent sound, float volume, float pitch) {
        lobbyWorld.playSound(
                Sound.sound(sound, Sound.Source.BLOCK, volume, pitch),
                pos.x() + 0.5, pos.y() + 0.5, pos.z() + 0.5);
    }

    private static int argb(int a, int r, int g, int b) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }
}
