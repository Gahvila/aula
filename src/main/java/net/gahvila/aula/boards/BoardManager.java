package net.gahvila.aula.boards;

import net.gahvila.aula.boards.BoardConfig.BoardDef;
import net.gahvila.aula.boards.BoardConfig.BoardType;
import net.gahvila.aula.boards.BoardConfig.ClickMode;
import net.gahvila.aula.boards.BoardConfig.CountSubDisplayDef;
import net.gahvila.aula.boards.BoardConfig.InteractiveButtonDef;
import net.gahvila.aula.boards.BoardConfig.KokkikerhoBoardDef;
import net.gahvila.aula.boards.BoardConfig.RegionFadeDef;
import net.gahvila.aula.boards.BoardConfig.ServerButtonDef;
import net.gahvila.aula.boards.BoardConfig.VideoBoardDef;
import net.gahvila.aula.boards.BoardGeometry.RaycastHit;
import net.gahvila.aula.boards.MapPalette.FadeEffect;
import net.gahvila.aula.boards.VirtualTextDisplayOverlay.BackdropDisplay;
import net.gahvila.aula.boards.VirtualTextDisplayOverlay.CountTextDisplay;
import net.gahvila.aula.boards.VirtualTextDisplayOverlay.HoverHighlightDisplay;
import net.gahvila.aula.boards.VirtualTextDisplayOverlay.HoverHighlightDisplay.ButtonRect;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.general.effects.SeasonalMapManager;
import net.gahvila.aula.general.effects.SeasonalMapManager.Season;
import net.gahvila.aula.minigames.kokkikerho.KokkikerhoManager;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.world.LobbyRegionManager;
import net.gahvila.gahvilacore.i18n.Language;
import net.kyori.adventure.sound.Sound;
import net.kyori.adventure.text.Component;
import net.minestom.server.MinecraftServer;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.PlayerHand;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.player.PlayerBlockInteractEvent;
import net.minestom.server.event.player.PlayerDisconnectEvent;
import net.minestom.server.event.player.PlayerHandAnimationEvent;
import net.minestom.server.event.player.PlayerPacketEvent;
import net.minestom.server.event.player.PlayerSpawnEvent;
import net.minestom.server.event.player.PlayerUseItemEvent;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.network.packet.client.play.ClientAttackPacket;
import net.minestom.server.network.packet.client.play.ClientInteractEntityPacket;
import net.minestom.server.network.packet.server.CachedPacket;
import net.minestom.server.sound.SoundEvent;
import net.minestom.server.timer.Task;
import net.minestom.server.timer.TaskSchedule;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Central coordinator for Aula's clean-room Minestom 26.3 interactive board system.
 *
 * <p>Manages static boards, region-triggered dissolve server selector walls with integrated live
 * Velocity player-count displays, the in-process Kokkikerho interactive leaderboard (auto-cycling,
 * smooth cross-dissolves, clickable page dots, instant join/leave sync), general interactive boards,
 * and FFmpeg/GIF video playback boards.</p>
 */
public final class BoardManager {

    private static final Logger LOGGER = LoggerFactory.getLogger(BoardManager.class);
    private static final long CLICK_DEBOUNCE_MS = 120L;
    private static final int DISSOLVE_STEPS = 5;
    private static final double DESPAWN_HYSTERESIS_BLOCKS = 2.5;

    private final Path boardsDir;
    private final LobbyRegionManager regionManager;
    private final KokkikerhoManager kokkikerhoManager;
    private final SeasonalMapManager seasonalMapManager;
    private final VelocityPlayerCountService velocityCounts;
    private final BoardRenderer renderer;

    private volatile BoardConfig config;
    private volatile ClickMode clickMode = ClickMode.BOTH;
    private volatile @Nullable Season activeSeason;

    private final List<ActiveBoard> boards = new CopyOnWriteArrayList<>();
    private final Map<String, ActiveBoard> boardsById = new ConcurrentHashMap<>();
    private final Map<Integer, ActiveBoard> entityIdToBoard = new ConcurrentHashMap<>();
    private final Map<UUID, Long> clickDebounceMs = new ConcurrentHashMap<>();
    private final Map<UUID, PlayerPoseState> playerPoses = new ConcurrentHashMap<>();
    private final AtomicLong dynamicVersion = new AtomicLong(1);
    private volatile boolean hasVideoBoards = false;

    private static final class PlayerPoseState {
        double x, y, z;
        float yaw, pitch;
        boolean initialized;
    }

    private volatile @Nullable Task tickTask;
    private volatile @Nullable BoardPreload initialPreload;

    /**
     * Minestom-independent pre-rendered board buffers &amp; loaded fonts/images produced safely in
     * parallel with {@code MinecraftServer.init()}.
     */
    public static final class BoardPreload {
        final BoardConfig config;
        final BoardRenderer renderer;
        final Map<String, PreloadedBuffers> buffersById;

        BoardPreload(BoardConfig config, BoardRenderer renderer, Map<String, PreloadedBuffers> buffersById) {
            this.config = config;
            this.renderer = renderer;
            this.buffersById = buffersById;
        }
    }

    private record PreloadedBuffers(
            byte @Nullable [] staticBuffer,
            byte @Nullable [] baseBuffer,
            Map<String, byte[]> hoverBuffers
    ) {
    }

    /**
     * Loads {@code boards.json}, initializes fonts/images once, and renders all static/selector/video-idle
     * boards in parallel (backed by {@code boards/.cache/*.bin}) without touching {@link MinecraftServer}.
     */
    public static BoardPreload preload(Path boardsDir) {
        BoardConfig cfg = BoardConfig.loadOrCreate(boardsDir);
        BoardRenderer renderer = new BoardRenderer(boardsDir, true);
        Map<String, PreloadedBuffers> rendered = renderAllBoardsParallel(cfg, renderer);
        return new BoardPreload(cfg, renderer, rendered);
    }

    private static Map<String, PreloadedBuffers> renderAllBoardsParallel(BoardConfig cfg, BoardRenderer renderer) {
        Map<String, PreloadedBuffers> out = new ConcurrentHashMap<>();
        if (cfg.boards == null || cfg.boards.isEmpty()) {
            return out;
        }
        cfg.boards.parallelStream().forEach(def -> {
            if (def == null || !def.enabled || def.id == null || def.id.isBlank() || def.topLeft == null) {
                return;
            }
            try {
                int wPx = def.width * BoardGeometry.TILE_SIZE;
                int hPx = def.height * BoardGeometry.TILE_SIZE;
                BoardType type = def.resolvedType();
                switch (type) {
                    case STATIC -> {
                        byte[] buf = renderer.renderStaticBoardCached(def);
                        out.put(def.id, new PreloadedBuffers(buf, null, Map.of()));
                    }
                    case SERVER_SELECTOR -> {
                        // Render base image + all button hover images in parallel
                        List<ServerButtonDef> btns = def.serverButtons != null ? def.serverButtons : List.of();
                        Map<String, byte[]> hovers = new ConcurrentHashMap<>();
                        List<Runnable> tasks = new ArrayList<>(1 + btns.size());
                        byte[][] baseHolder = new byte[1][];
                        tasks.add(() -> baseHolder[0] = renderer.renderScaledImageCached(def.baseImage, wPx, hPx, def.dithering));
                        for (ServerButtonDef btn : btns) {
                            if (btn != null && btn.id != null && btn.hoverImage != null && !btn.hoverImage.isBlank()) {
                                tasks.add(() -> hovers.put(btn.id,
                                        renderer.renderScaledImageCached(btn.hoverImage, wPx, hPx, def.dithering)));
                            }
                        }
                        tasks.parallelStream().forEach(Runnable::run);
                        out.put(def.id, new PreloadedBuffers(null, baseHolder[0], hovers));
                    }
                    case VIDEO -> {
                        VideoBoardDef vdef = def.video != null ? def.video : new VideoBoardDef();
                        byte[] idle = (vdef.idleImage != null && !vdef.idleImage.isBlank())
                                ? renderer.renderScaledImageCached(vdef.idleImage, wPx, hPx, def.dithering)
                                : new byte[wPx * hPx];
                        out.put(def.id, new PreloadedBuffers(idle, null, Map.of()));
                    }
                    default -> {
                    }
                }
            } catch (Exception ex) {
                LOGGER.error("[Boards] Failed pre-rendering board '{}': {}", def.id, ex.getMessage());
            }
        });
        return out;
    }

    public BoardManager(
            Path dataFolder,
            LobbyRegionManager regionManager,
            KokkikerhoManager kokkikerhoManager,
            SeasonalMapManager seasonalMapManager
    ) {
        this(dataFolder, regionManager, kokkikerhoManager, seasonalMapManager, null);
    }

    public BoardManager(
            Path dataFolder,
            LobbyRegionManager regionManager,
            KokkikerhoManager kokkikerhoManager,
            SeasonalMapManager seasonalMapManager,
            @Nullable BoardPreload preload
    ) {
        this.boardsDir = dataFolder.resolve("boards");
        this.regionManager = regionManager;
        this.kokkikerhoManager = kokkikerhoManager;
        this.seasonalMapManager = seasonalMapManager;
        this.velocityCounts = new VelocityPlayerCountService();
        this.renderer = preload != null ? preload.renderer : new BoardRenderer(boardsDir, false);
        this.initialPreload = preload;
        this.activeSeason = seasonalMapManager.getAppliedSeason();
    }

    public Path getBoardsDir() {
        return boardsDir;
    }

    public VelocityPlayerCountService getVelocityCounts() {
        return velocityCounts;
    }

    public List<ActiveBoard> getBoards() {
        return boards;
    }

    public @Nullable ActiveBoard getBoard(@Nullable String id) {
        return id != null ? boardsById.get(id.toLowerCase(Locale.ROOT)) : null;
    }

    public void initializeAndRegister(EventNode<Event> events) {
        velocityCounts.addChangeListener((server, count) -> dynamicVersion.incrementAndGet());
        velocityCounts.register(events);

        kokkikerhoManager.addStateChangeListener(uuid -> dynamicVersion.incrementAndGet());
        kokkikerhoManager.getAchievementManager().addLeaderboardChangeListener(dynamicVersion::incrementAndGet);

        reload();

        // Intercept virtual item frame clicks (both left-click ClientAttackPacket and right-click ClientInteractEntityPacket)
        events.addListener(PlayerPacketEvent.class, event -> {
            if (event.isCancelled()) {
                return;
            }
            Player player = event.getPlayer();
            if (event.getPacket() instanceof ClientAttackPacket attack) {
                ActiveBoard board = entityIdToBoard.get(attack.targetId());
                if (board != null) {
                    if (clickMode.allowsLeft()) {
                        MinecraftServer.getSchedulerManager().scheduleNextTick(() -> handlePlayerClick(player));
                    }
                    event.setCancelled(true);
                }
            } else if (event.getPacket() instanceof ClientInteractEntityPacket interact) {
                ActiveBoard board = entityIdToBoard.get(interact.targetId());
                if (board != null) {
                    if (clickMode.allowsRight() && interact.hand() == PlayerHand.MAIN) {
                        MinecraftServer.getSchedulerManager().scheduleNextTick(() -> handlePlayerClick(player));
                    }
                    event.setCancelled(true);
                }
            }
        });

        // Extended-range left-click interaction (up to board's interactionDistance, beyond vanilla 3-block entity reach)
        events.addListener(PlayerHandAnimationEvent.class, event -> {
            if (event.getHand() == PlayerHand.MAIN && clickMode.allowsLeft()) {
                handlePlayerClick(event.getPlayer());
            }
        });

        // Extended-range right-click interaction (cancel item/block action only if player actually clicked a board button)
        events.addListener(PlayerUseItemEvent.class, event -> {
            if (event.getHand() == PlayerHand.MAIN && clickMode.allowsRight()) {
                if (handlePlayerClick(event.getPlayer())) {
                    event.setCancelled(true);
                }
            }
        });

        events.addListener(PlayerBlockInteractEvent.class, event -> {
            if (!event.isCancelled() && event.getHand() == PlayerHand.MAIN && clickMode.allowsRight()) {
                if (handlePlayerClick(event.getPlayer())) {
                    event.setCancelled(true);
                }
            }
        });

        events.addListener(PlayerSpawnEvent.class, event -> {
            Player player = event.getPlayer();
            // Clear stale viewer state on dimension switches / respawn so boards re-spawn cleanly on new world
            forgetPlayer(player.getUuid());
            MinecraftServer.getSchedulerManager().buildTask(() -> {
                if (player.isOnline()) {
                    tickPlayer(player, System.currentTimeMillis());
                }
            }).delay(TaskSchedule.tick(4)).schedule();
        });

        events.addListener(PlayerDisconnectEvent.class, event -> {
            UUID uuid = event.getPlayer().getUuid();
            clickDebounceMs.remove(uuid);
            playerPoses.remove(uuid);
            forgetPlayer(uuid);
        });

        tickTask = MinecraftServer.getSchedulerManager()
                .buildTask(this::tickAll)
                .repeat(TaskSchedule.tick(1))
                .schedule();
    }

    public synchronized void reload() {
        despawnAndStopAll();
        BoardPreload preload = this.initialPreload;
        this.initialPreload = null;

        Map<String, PreloadedBuffers> preRendered;
        if (preload != null) {
            this.config = preload.config;
            preRendered = preload.buffersById;
        } else {
            // Ensure boards directories & boards.json exist BEFORE scanning fonts/images
            this.config = BoardConfig.loadOrCreate(boardsDir);
            renderer.reloadAssets();
            preRendered = renderAllBoardsParallel(this.config, renderer);
        }
        this.clickMode = ClickMode.parse(config.clickMode);

        Set<String> serversToPoll = new LinkedHashSet<>();
        boolean anyVideo = false;
        for (BoardDef def : config.boards) {
            if (def == null || !def.enabled || def.id == null || def.id.isBlank() || def.topLeft == null) {
                continue;
            }
            try {
                ActiveBoard active = createActiveBoard(def, serversToPoll, preRendered.get(def.id));
                active.allowedInSeason = isAllowedInCurrentSeason(def);
                if (active.videoPlayer != null) {
                    anyVideo = true;
                }
                boards.add(active);
                boardsById.put(def.id.toLowerCase(Locale.ROOT), active);
                for (int eid : active.mainDisplay.getEntityIds()) {
                    entityIdToBoard.put(eid, active);
                }
                for (CountSubDisplay sub : active.subDisplays.values()) {
                    if (sub.mapDisplay != null) {
                        for (int eid : sub.mapDisplay.getEntityIds()) {
                            entityIdToBoard.put(eid, active);
                        }
                    }
                }
            } catch (Exception ex) {
                LOGGER.error("[Boards] Failed initializing board '{}': {}", def.id, ex.getMessage());
            }
        }
        this.hasVideoBoards = anyVideo;

        velocityCounts.setWatchedServers(serversToPoll, config.playerCountPollSeconds);
        dynamicVersion.incrementAndGet();
        LOGGER.info("[Boards] Active boards: {} (clickMode={}, polling={})", boards.size(), clickMode, serversToPoll);
    }

    public void onSeasonOrInstanceSwapped() {
        this.activeSeason = seasonalMapManager.getAppliedSeason();
        playerPoses.clear();
        for (ActiveBoard board : boards) {
            board.allowedInSeason = isAllowedInCurrentSeason(board.def);
            board.despawnAll();
        }
        dynamicVersion.incrementAndGet();
    }

    public void shutdown() {
        if (tickTask != null) {
            tickTask.cancel();
            tickTask = null;
        }
        velocityCounts.shutdown();
        despawnAndStopAll();
    }

    private void despawnAndStopAll() {
        for (ActiveBoard board : boards) {
            board.stopAndDespawn();
        }
        boards.clear();
        boardsById.clear();
        entityIdToBoard.clear();
    }

    private void forgetPlayer(UUID uuid) {
        playerPoses.remove(uuid);
        for (ActiveBoard board : boards) {
            board.forgetPlayer(uuid);
        }
    }

    private ActiveBoard createActiveBoard(BoardDef def, Set<String> serversToPoll, @Nullable PreloadedBuffers pre) {
        BoardGeometry geom = new BoardGeometry(
                def.topLeft.x, def.topLeft.y, def.topLeft.z,
                def.resolvedFacing(), def.resolvedDown(),
                def.width, def.height
        );
        VirtualBoardDisplay mainDisplay = new VirtualBoardDisplay(geom, def.glow, def.invisibleFrame);
        ActiveBoard active = new ActiveBoard(def, geom, mainDisplay);
        if (def.backdrop != null && def.backdrop.enabled) {
            active.backdropDisplay = new BackdropDisplay(geom, def.backdrop, def.viewDistance);
        }

        switch (active.type) {
            case STATIC -> {
                active.staticBuffer = (pre != null && pre.staticBuffer() != null)
                        ? pre.staticBuffer()
                        : renderer.renderStaticBoardCached(def);
                if (def.regionFade == null) {
                    active.staticPrebuiltPackets = mainDisplay.prebuildStaticTilePackets(active.staticBuffer);
                }
            }

            case SERVER_SELECTOR -> {
                active.baseBuffer = (pre != null && pre.baseBuffer() != null)
                        ? pre.baseBuffer()
                        : renderer.renderScaledImageCached(
                                def.baseImage, geom.pixelWidth(), geom.pixelHeight(), def.dithering);
                if (def.hoverHighlight != null && def.hoverHighlight.enabled) {
                    active.hoverHighlightDisplay = new HoverHighlightDisplay(geom, def.hoverHighlight, def.viewDistance);
                }
                if (def.serverButtons != null) {
                    for (ServerButtonDef btn : def.serverButtons) {
                        if (btn == null || btn.id == null) continue;
                        if (btn.server != null && !btn.server.isBlank()) {
                            serversToPoll.add(btn.server.trim());
                        }
                        if (active.hoverHighlightDisplay != null && btn.width > 0 && btn.height > 0) {
                            double btnW = btn.width / (double) BoardGeometry.TILE_SIZE;
                            double btnH = btn.height / (double) BoardGeometry.TILE_SIZE;
                            double uCenter = (btn.x + btn.width * 0.5) / (double) BoardGeometry.TILE_SIZE;
                            double vCenter = (btn.y + btn.height * 0.5) / (double) BoardGeometry.TILE_SIZE;
                            double localCx = uCenter - geom.widthTiles() * 0.5;
                            double localCy = geom.heightTiles() * 0.5 - vCenter;
                            int accentRgb = VirtualTextDisplayOverlay.parseRgb(btn.accentColor, 0xFFFFFF);
                            active.buttonRects.put(btn.id, new ButtonRect(btn.id, localCx, localCy, btnW, btnH, accentRgb));
                        }
                        if (btn.hoverImage != null && !btn.hoverImage.isBlank()) {
                            byte[] preHover = pre != null ? pre.hoverBuffers().get(btn.id) : null;
                            active.hoverBuffers.put(btn.id, preHover != null
                                    ? preHover
                                    : renderer.renderScaledImageCached(
                                            btn.hoverImage, geom.pixelWidth(), geom.pixelHeight(), def.dithering));
                        }
                        if (btn.countDisplay != null && btn.countDisplay.topLeft != null) {
                            CountSubDisplayDef subDef = btn.countDisplay;
                            BoardGeometry subGeom = new BoardGeometry(
                                    subDef.topLeft.x, subDef.topLeft.y, subDef.topLeft.z,
                                    BoardConfig.parseDirection(subDef.facing, geom.facing()),
                                    subDef.down != null ? BoardConfig.parseDirection(subDef.down, geom.down()) : null,
                                    subDef.width, subDef.height
                            );
                            if ("MAP".equalsIgnoreCase(subDef.renderer)) {
                                VirtualBoardDisplay subDisp = new VirtualBoardDisplay(subGeom, subDef.glow, true);
                                active.subDisplays.put(btn.id, new CountSubDisplay(btn, subDef, subGeom, subDisp, null));
                            } else {
                                CountTextDisplay textDisp = new CountTextDisplay(subGeom, subDef);
                                active.subDisplays.put(btn.id, new CountSubDisplay(btn, subDef, subGeom, null, textDisp));
                            }
                        }
                    }
                }
            }

            case KOKKIKERHO_LEADERBOARD -> {
                // Rendered per-player on demand with smooth page transitions & instant join/leave state
            }

            case INTERACTIVE -> {
                if (def.buttons != null) {
                    for (InteractiveButtonDef btn : def.buttons) {
                        if (btn != null && btn.switchServer != null && !btn.switchServer.isBlank()) {
                            serversToPoll.add(btn.switchServer.trim());
                        }
                    }
                }
                if (def.texts != null) {
                    for (BoardConfig.TextLayerDef text : def.texts) {
                        collectOnlinePlaceholders(text.text, serversToPoll);
                    }
                }
            }

            case VIDEO -> {
                VideoBoardDef vdef = def.video != null ? def.video : new VideoBoardDef();
                if (pre != null && pre.staticBuffer() != null) {
                    active.staticBuffer = pre.staticBuffer();
                } else if (vdef.idleImage != null && !vdef.idleImage.isBlank()) {
                    active.staticBuffer = renderer.renderScaledImageCached(
                            vdef.idleImage, geom.pixelWidth(), geom.pixelHeight(), def.dithering);
                } else {
                    active.staticBuffer = new byte[geom.pixelWidth() * geom.pixelHeight()];
                }
                active.latestVideoFrame = active.staticBuffer;
                VideoBoardPlayer player = new VideoBoardPlayer(
                        def.id,
                        boardsDir,
                        config.ffmpegPath,
                        geom.pixelWidth(),
                        geom.pixelHeight(),
                        def.dithering,
                        vdef.scaleMode,
                        vdef.pauseWhenUnviewed,
                        vdef.file,
                        vdef.fps,
                        vdef.loop,
                        frame -> {
                            active.latestVideoFrame = frame;
                            active.videoFrameSeq.incrementAndGet();
                        }
                );
                active.videoPlayer = player;
                if (vdef.autoplay && vdef.file != null && !vdef.file.isBlank()) {
                    player.start();
                }
            }
        }
        return active;
    }

    private static void collectOnlinePlaceholders(@Nullable String text, Set<String> out) {
        if (text == null || !text.contains("{online:")) return;
        int idx = 0;
        while ((idx = text.indexOf("{online:", idx)) >= 0) {
            int end = text.indexOf('}', idx + 8);
            if (end < 0) break;
            String srv = text.substring(idx + 8, end).trim();
            if (!srv.isEmpty()) out.add(srv);
            idx = end + 1;
        }
    }

    // --- Admin Video Controls ---

    public String playVideo(String boardId, String file, @Nullable Integer fps, @Nullable Boolean loop, Language lang) {
        ActiveBoard board = getBoard(boardId);
        if (board == null) {
            return AulaLang.pick(lang,
                    "<red>Taulua <white>" + boardId + "</white> ei löytynyt.</red>",
                    "<red>Board <white>" + boardId + "</white> not found.</red>");
        }
        if (board.type != BoardType.VIDEO || board.videoPlayer == null) {
            return AulaLang.pick(lang,
                    "<red>Taulu <white>" + board.def.id + "</white> ei ole VIDEO-tyyppinen.</red>",
                    "<red>Board <white>" + board.def.id + "</white> is not a VIDEO board.</red>");
        }
        int targetFps = fps != null ? fps : board.videoPlayer.getFps();
        boolean targetLoop = loop != null ? loop : board.videoPlayer.isLoop();
        board.videoPlayer.play(file, targetFps, targetLoop);
        return AulaLang.pick(lang,
                "<green>Toistetaan videota <white>" + file + "</white> taululla <yellow>" + board.def.id
                        + "</yellow> (" + targetFps + " fps, loop=" + targetLoop + ").</green>",
                "<green>Playing video <white>" + file + "</white> on board <yellow>" + board.def.id
                        + "</yellow> (" + targetFps + " fps, loop=" + targetLoop + ").</green>");
    }

    public String pauseVideo(String boardId, Language lang) {
        ActiveBoard board = getBoard(boardId);
        if (board == null || board.videoPlayer == null) {
            return AulaLang.pick(lang, "<red>Videotaulua ei löytynyt.</red>", "<red>Video board not found.</red>");
        }
        board.videoPlayer.pause();
        return AulaLang.pick(lang,
                "<yellow>Video pysäytetty tauolle taululla <white>" + board.def.id + "</white>.</yellow>",
                "<yellow>Video paused on board <white>" + board.def.id + "</white>.</yellow>");
    }

    public String resumeVideo(String boardId, Language lang) {
        ActiveBoard board = getBoard(boardId);
        if (board == null || board.videoPlayer == null) {
            return AulaLang.pick(lang, "<red>Videotaulua ei löytynyt.</red>", "<red>Video board not found.</red>");
        }
        board.videoPlayer.resume();
        return AulaLang.pick(lang,
                "<green>Videon toisto jatkui taululla <white>" + board.def.id + "</white>.</green>",
                "<green>Video resumed on board <white>" + board.def.id + "</white>.</green>");
    }

    public String stopVideo(String boardId, Language lang) {
        ActiveBoard board = getBoard(boardId);
        if (board == null || board.videoPlayer == null) {
            return AulaLang.pick(lang, "<red>Videotaulua ei löytynyt.</red>", "<red>Video board not found.</red>");
        }
        board.videoPlayer.stop();
        board.latestVideoFrame = board.staticBuffer != null
                ? board.staticBuffer
                : new byte[board.geometry.pixelWidth() * board.geometry.pixelHeight()];
        board.videoFrameSeq.incrementAndGet();
        return AulaLang.pick(lang,
                "<yellow>Video pysäytetty taululla <white>" + board.def.id + "</white>.</yellow>",
                "<yellow>Video stopped on board <white>" + board.def.id + "</white>.</yellow>");
    }

    public void onPlayerLanguageChanged(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID uuid = player.getUuid();
        for (ActiveBoard board : boards) {
            if (board.type == BoardType.KOKKIKERHO_LEADERBOARD) {
                KokkikerhoPlayerState st = board.kokkikerhoStates.get(uuid);
                if (st != null) {
                    st.lastLanguage = null;
                    st.transitionFromFrame = null;
                    st.transitionFromPage = -1;
                    st.lastDissolveStep = -1;
                }
            }
        }
    }

    // --- Per-Tick Update Loop ---

    private void tickAll() {
        Collection<Player> players = MinecraftServer.getConnectionManager().getOnlinePlayers();
        if (!players.isEmpty()) {
            long now = System.currentTimeMillis();
            for (Player player : players) {
                if (player.isOnline() && player.getInstance() != null) {
                    tickPlayer(player, now);
                }
            }
        }
        // Keep video decoders aware of whether any viewers are nearby (skipped completely if no video boards exist)
        if (hasVideoBoards) {
            for (ActiveBoard board : boards) {
                if (board.videoPlayer != null) {
                    board.videoPlayer.setHasViewers(board.mainDisplay.hasViewers());
                }
            }
        }
    }

    private void tickPlayer(Player player, long now) {
        UUID uuid = player.getUuid();
        Pos pos = player.getPosition();
        double px = pos.x();
        double py = pos.y();
        double pz = pos.z();
        float yaw = pos.yaw();
        float pitch = pos.pitch();

        PlayerPoseState pose = playerPoses.get(uuid);
        if (pose == null) {
            pose = new PlayerPoseState();
            playerPoses.put(uuid, pose);
        }
        boolean posMoved = !pose.initialized || px != pose.x || py != pose.y || pz != pose.z;
        boolean poseChanged = posMoved || yaw != pose.yaw || pitch != pose.pitch;
        if (poseChanged) {
            pose.x = px;
            pose.y = py;
            pose.z = pz;
            pose.yaw = yaw;
            pose.pitch = pitch;
            pose.initialized = true;
        }

        double eyeY = py + player.getEyeHeight();
        Instance instance = player.getInstance();

        for (ActiveBoard board : boards) {
            if (!board.allowedInSeason) {
                board.despawnFor(player);
                continue;
            }

            // Fast-path for simple static boards when stationary and already spawned
            if (board.type == BoardType.STATIC && board.def.regionFade == null && !posMoved) {
                if (board.mainDisplay.isViewing(uuid)) {
                    continue;
                }
            }

            boolean alreadyViewing = board.mainDisplay.isViewing(uuid) || board.kokkikerhoStates.containsKey(uuid);
            double distThresholdSq = alreadyViewing ? board.despawnDistanceSq : board.viewDistanceSq;
            boolean inViewDist = board.geometry.isWithinDistanceSquared(pos, distThresholdSq);
            if (!inViewDist) {
                if (alreadyViewing) {
                    board.onExitViewDistance(player);
                }
                continue;
            }

            switch (board.type) {
                case STATIC -> tickStatic(board, player, px, eyeY, pz, yaw, pitch, posMoved, now);
                case VIDEO -> tickVideo(board, player);
                case SERVER_SELECTOR -> tickServerSelector(board, player, px, eyeY, pz, yaw, pitch, posMoved, poseChanged, instance, now);
                case KOKKIKERHO_LEADERBOARD -> tickKokkikerho(board, player, px, eyeY, pz, yaw, pitch, poseChanged, instance, now);
                case INTERACTIVE -> tickInteractive(board, player, px, eyeY, pz, yaw, pitch, posMoved, poseChanged, instance, now);
            }
        }
    }

    private void tickStatic(
            ActiveBoard board,
            Player player,
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            boolean posMoved,
            long now
    ) {
        UUID uuid = player.getUuid();
        if (board.def.regionFade != null) {
            PlayerFadeState existing = board.regionFadeStates.get(uuid);
            if (!posMoved && existing != null && !existing.isTransitioning()) {
                if (existing.progress <= 0.0 && board.def.regionFade.hideWhenOutside) {
                    if (board.mainDisplay.isViewing(uuid)) {
                        board.mainDisplay.despawnFor(player);
                        if (board.backdropDisplay != null) {
                            board.backdropDisplay.despawnFor(player);
                        }
                    }
                    return;
                }
                if (board.mainDisplay.isViewing(uuid)) {
                    return;
                }
            }
            PlayerFadeState fade = updateRegionFade(board, player, board.def.regionFade, eyeX, eyeY, eyeZ, yaw, pitch, now);
            if (fade.progress <= 0.0 && board.def.regionFade.hideWhenOutside) {
                board.mainDisplay.despawnFor(player);
                if (board.backdropDisplay != null) {
                    board.backdropDisplay.despawnFor(player);
                }
                return;
            }
            if (fade.changed || !board.mainDisplay.isViewing(uuid)) {
                byte[] frame = board.getQuantizedDissolve("static", board.staticBuffer, fade.progress);
                board.mainDisplay.updateFor(player, frame);
                if (board.backdropDisplay != null) {
                    board.backdropDisplay.update(player, fade.progress);
                }
            }
            return;
        }
        if (!board.mainDisplay.isViewing(uuid)) {
            if (board.staticPrebuiltPackets != null) {
                board.mainDisplay.spawnStaticFor(player, board.staticPrebuiltPackets);
            } else {
                board.mainDisplay.spawnFor(player, board.staticBuffer);
            }
            if (board.backdropDisplay != null) {
                board.backdropDisplay.update(player, 1.0);
            }
        }
    }

    private void tickVideo(ActiveBoard board, Player player) {
        byte[] frame = board.latestVideoFrame;
        if (frame == null) return;
        UUID uuid = player.getUuid();
        long seq = board.videoFrameSeq.get();
        Long lastSent = board.videoLastSeqByPlayer.get(uuid);
        if (!board.mainDisplay.isViewing(uuid)) {
            board.mainDisplay.spawnFor(player, frame);
            board.videoLastSeqByPlayer.put(uuid, seq);
        } else if (lastSent == null || lastSent != seq) {
            board.mainDisplay.updateFor(player, frame);
            board.videoLastSeqByPlayer.put(uuid, seq);
        }
    }

    private void tickServerSelector(
            ActiveBoard board,
            Player player,
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            boolean posMoved,
            boolean poseChanged,
            @Nullable Instance instance,
            long now
    ) {
        UUID uuid = player.getUuid();
        RegionFadeDef rf = board.def.regionFade;
        double fadeProgress = 1.0;
        boolean fadeChanged = false;

        if (rf != null) {
            PlayerFadeState existing = board.regionFadeStates.get(uuid);
            if (!posMoved && existing != null && !existing.isTransitioning()) {
                fadeProgress = existing.progress;
            } else {
                PlayerFadeState fade = updateRegionFade(board, player, rf, eyeX, eyeY, eyeZ, yaw, pitch, now);
                fadeProgress = fade.progress;
                fadeChanged = fade.changed;
            }
            if (fadeProgress <= 0.0 && rf.hideWhenOutside) {
                if (board.mainDisplay.isViewing(uuid) || board.hoveredButtonByPlayer.containsKey(uuid)) {
                    board.mainDisplay.despawnFor(player);
                    if (board.backdropDisplay != null) {
                        board.backdropDisplay.despawnFor(player);
                    }
                    if (board.hoverHighlightDisplay != null) {
                        board.hoverHighlightDisplay.despawnFor(player);
                    }
                    for (CountSubDisplay sub : board.subDisplays.values()) {
                        sub.despawnFor(player);
                        sub.fadeStates.remove(uuid);
                    }
                    board.hoveredButtonByPlayer.remove(uuid);
                    board.raycastInitialized.remove(uuid);
                }
                return;
            }
        }

        // Determine hovered server button only when board is substantially visible and pose changed (or first check)
        String prevHover = board.hoveredButtonByPlayer.get(uuid);
        String nextHover;
        if (fadeProgress >= 0.6) {
            if (poseChanged || !board.raycastInitialized.contains(uuid)) {
                board.raycastInitialized.add(uuid);
                nextHover = null;
                RaycastHit hit = raycastWithLos(board.geometry, eyeX, eyeY, eyeZ, yaw, pitch, board.def.interactionDistance, instance);
                if (hit != null && board.def.serverButtons != null) {
                    for (ServerButtonDef btn : board.def.serverButtons) {
                        if (hit.pixelX() >= btn.x && hit.pixelX() < btn.x + btn.width
                                && hit.pixelY() >= btn.y && hit.pixelY() < btn.y + btn.height) {
                            nextHover = btn.id;
                            break;
                        }
                    }
                }
            } else {
                nextHover = prevHover;
            }
        } else {
            nextHover = null;
            board.raycastInitialized.remove(uuid);
        }

        boolean hoverChanged = !Objects.equals(prevHover, nextHover);
        if (hoverChanged) {
            if (prevHover != null) {
                board.hoveredButtonByPlayer.remove(uuid);
                ServerButtonDef oldBtn = findServerButton(board.def, prevHover);
                if (oldBtn != null && fadeProgress >= 0.6) {
                    playConfiguredSound(player, oldBtn.unhoverSound, 0.8f, oldBtn.unhoverPitch);
                }
            }
            if (nextHover != null) {
                board.hoveredButtonByPlayer.put(uuid, nextHover);
                ServerButtonDef newBtn = findServerButton(board.def, nextHover);
                if (newBtn != null) {
                    playConfiguredSound(player, newBtn.hoverSound, 0.8f, newBtn.hoverPitch);
                }
            }
        }

        if (!board.mainDisplay.isViewing(uuid) || fadeChanged || hoverChanged) {
            boolean hasHoverBuf = nextHover != null && board.hoverBuffers.containsKey(nextHover);
            String cacheKey = hasHoverBuf ? nextHover : "__base__";
            byte[] source = hasHoverBuf ? board.hoverBuffers.get(nextHover) : board.baseBuffer;
            byte[] frame = fadeProgress < 1.0
                    ? board.getQuantizedDissolve(cacheKey, source, fadeProgress)
                    : source;
            board.mainDisplay.updateFor(player, frame);
            if (board.backdropDisplay != null) {
                board.backdropDisplay.update(player, fadeProgress);
            }
        }

        if (board.hoverHighlightDisplay != null) {
            ButtonRect activeRect = (nextHover != null && fadeProgress >= 0.6)
                    ? board.buttonRects.get(nextHover)
                    : null;
            board.hoverHighlightDisplay.update(player, activeRect, now);
        }

        // Update integrated count sub-displays (TEXT_DISPLAY or MAP) with smooth fade/slide and cached frames
        long ver = dynamicVersion.get();
        for (Map.Entry<String, CountSubDisplay> entry : board.subDisplays.entrySet()) {
            String btnId = entry.getKey();
            CountSubDisplay sub = entry.getValue();
            boolean shouldShow = btnId.equals(nextHover)
                    && fadeProgress >= 0.6
                    && sub.geometry.isWithinDistanceSquared(player.getPosition(), sub.viewDistanceSq);

            PlayerFadeState existingSubFade = sub.fadeStates.get(uuid);
            if (!shouldShow && existingSubFade == null) {
                continue;
            }
            if (existingSubFade == null) {
                existingSubFade = new PlayerFadeState(false, 0.0, now);
                sub.fadeStates.put(uuid, existingSubFade);
            }
            boolean prevTarget = existingSubFade.targetVisible;
            PlayerFadeState subFade = advanceFade(
                    existingSubFade,
                    shouldShow,
                    Math.max(0, sub.subDef.fadeMs),
                    now
            );
            boolean targetFlipped = prevTarget != subFade.targetVisible;

            if (subFade.progress <= 0.0 && !shouldShow) {
                sub.despawnFor(player);
                sub.fadeStates.remove(uuid);
                sub.lastCountVersionByPlayer.remove(uuid);
                continue;
            }

            int online = velocityCounts.getPlayerCount(sub.button.server);
            Long lastVer = sub.lastCountVersionByPlayer.get(uuid);
            if (sub.textDisplay != null) {
                if (!sub.textDisplay.isViewing(uuid) || subFade.changed || targetFlipped || lastVer == null || lastVer != ver) {
                    Component comp = sub.getOrBuildTextComponent(online);
                    sub.textDisplay.update(player, comp, subFade.progress, shouldShow);
                    sub.lastCountVersionByPlayer.put(uuid, ver);
                }
            } else if (sub.mapDisplay != null) {
                if (subFade.progress <= 0.0) {
                    continue;
                }
                if (!sub.mapDisplay.isViewing(uuid) || subFade.changed || lastVer == null || lastVer != ver) {
                    byte[] frame = sub.getOrRenderDissolvedFrame(renderer, online, board.def.dithering, subFade.progress);
                    sub.mapDisplay.updateFor(player, frame);
                    sub.lastCountVersionByPlayer.put(uuid, ver);
                }
            }
        }
    }

    private void tickKokkikerho(
            ActiveBoard board,
            Player player,
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            boolean poseChanged,
            @Nullable Instance instance,
            long now
    ) {
        UUID uuid = player.getUuid();
        KokkikerhoBoardDef kk = board.def.kokkikerho != null ? board.def.kokkikerho : new KokkikerhoBoardDef();
        KokkikerhoAchievementManager achievements = kokkikerhoManager.getAchievementManager();

        KokkikerhoPlayerState st = board.kokkikerhoStates.get(uuid);
        if (st == null) {
            st = new KokkikerhoPlayerState(now);
            board.kokkikerhoStates.put(uuid, st);
        }

        // Raycast hover for Join/Leave button & clickable page dots only when player moved/turned
        boolean hoverBtn = st.hoveredJoinBtn;
        int hoverDot = st.hoveredDot;
        if (poseChanged || !st.raycastInitialized) {
            st.raycastInitialized = true;
            hoverBtn = false;
            hoverDot = -1;
            RaycastHit hit = raycastWithLos(board.geometry, eyeX, eyeY, eyeZ, yaw, pitch, board.def.interactionDistance, instance);
            if (hit != null) {
                int cw = board.geometry.pixelWidth();
                hoverBtn = BoardRenderer.hitTestKokkikerhoJoinButton(cw, hit.pixelX(), hit.pixelY());
                if (!hoverBtn && kk.showPageDots) {
                    hoverDot = BoardRenderer.hitTestKokkikerhoPageDot(cw, hit.pixelX(), hit.pixelY());
                }
            }
        }

        boolean hoverChanged = (hoverBtn != st.hoveredJoinBtn) || (hoverDot != st.hoveredDot);
        if (hoverBtn && !st.hoveredJoinBtn) {
            playConfiguredSound(player, "minecraft:block.note_block.harp", 0.35f, 1.2f);
        } else if (hoverDot >= 0 && hoverDot != st.hoveredDot && hoverDot != st.page) {
            playConfiguredSound(player, "minecraft:block.note_block.harp", 0.25f, 1.4f);
        }
        st.hoveredJoinBtn = hoverBtn;
        st.hoveredDot = hoverDot;

        // Auto-cycle page every cycleIntervalMs (5000ms) only while the board is potentially in view
        boolean potentiallyVisible = board.geometry.isPotentiallyVisibleTo(eyeX, eyeY, eyeZ, yaw, pitch);
        int cycleMs = Math.max(1500, kk.cycleIntervalMs);
        boolean pageChanged = false;
        if (now - st.pageSwitchedAtMs >= cycleMs && potentiallyVisible) {
            int nextPage = (st.page + 1) % BoardRenderer.KK_PAGE_COUNT;
            triggerKokkikerhoPageSwitch(st, nextPage, now);
            pageChanged = true;
        }

        boolean participating = kokkikerhoManager.isParticipating(player);
        Language lang = AulaLang.lang(player);
        long ver = dynamicVersion.get();
        boolean needsBaseRerender = st.currentTargetFrame == null
                || pageChanged
                || hoverChanged
                || participating != st.lastParticipating
                || lang != st.lastLanguage
                || ver != st.lastDynamicVersion;

        if (needsBaseRerender) {
            st.currentTargetFrame = board.getOrRenderKokkikerhoBase(
                    renderer, achievements, ver, st.page, participating, hoverBtn, hoverDot, lang);
            st.lastParticipating = participating;
            st.lastLanguage = lang;
            st.lastDynamicVersion = ver;
        }

        // Smooth cross-dissolve transition across subtitle + rows band (quantized & shared across all viewers!)
        int transMs = potentiallyVisible ? Math.max(0, kk.transitionMs) : 0;
        byte[] frameToSend = st.currentTargetFrame;
        boolean inTransition = false;
        boolean transitionFinished = false;
        if (st.transitionFromFrame != null && transMs > 0) {
            double t = (now - st.transitionStartMs) / (double) transMs;
            if (t < 1.0) {
                inTransition = true;
                int step = Math.min(DISSOLVE_STEPS - 1, Math.max(1, (int) Math.round(t * DISSOLVE_STEPS)));
                if (step != st.lastDissolveStep || hoverChanged) {
                    st.lastDissolveStep = step;
                    if (!hoverBtn && hoverDot < 0 && st.transitionFromPage >= 0) {
                        frameToSend = board.getOrComputeKokkikerhoDissolve(
                                ver, st.transitionFromPage, st.page, participating, step, lang,
                                st.transitionFromFrame, st.currentTargetFrame);
                    } else {
                        frameToSend = MapPalette.applyCrossTransition(
                                st.transitionFromFrame,
                                st.currentTargetFrame,
                                board.geometry.pixelWidth(),
                                board.geometry.pixelHeight(),
                                step / (double) DISSOLVE_STEPS,
                                BoardRenderer.KK_DISSOLVE_BAND_TOP,
                                BoardRenderer.KK_DISSOLVE_BAND_BOTTOM,
                                board.kokkikerhoTransitionEffect
                        );
                    }
                    st.lastDisplayedFrame = frameToSend;
                } else {
                    frameToSend = st.lastDisplayedFrame != null ? st.lastDisplayedFrame : st.currentTargetFrame;
                }
            } else {
                // Always flush the final t=1.0 clean target frame so no previous-page dissolve pixels remain
                st.transitionFromFrame = null;
                st.transitionFromPage = -1;
                st.lastDissolveStep = -1;
                transitionFinished = true;
            }
        }

        if (!board.mainDisplay.isViewing(uuid) || needsBaseRerender || inTransition || transitionFinished) {
            board.mainDisplay.updateFor(player, frameToSend);
            if (board.backdropDisplay != null) {
                board.backdropDisplay.update(player, 1.0);
            }
            st.lastDisplayedFrame = frameToSend;
        }
    }

    private void triggerKokkikerhoPageSwitch(KokkikerhoPlayerState st, int targetPage, long now) {
        if (st.lastDisplayedFrame != null) {
            st.transitionFromFrame = st.lastDisplayedFrame;
            st.transitionFromPage = st.page;
            st.transitionStartMs = now;
            st.lastDissolveStep = -1;
        }
        st.page = Math.floorMod(targetPage, BoardRenderer.KK_PAGE_COUNT);
        st.pageSwitchedAtMs = now;
        st.currentTargetFrame = null;
    }

    private void tickInteractive(
            ActiveBoard board,
            Player player,
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            boolean posMoved,
            boolean poseChanged,
            @Nullable Instance instance,
            long now
    ) {
        UUID uuid = player.getUuid();
        double fadeProgress = 1.0;
        boolean fadeChanged = false;
        if (board.def.regionFade != null) {
            PlayerFadeState existing = board.regionFadeStates.get(uuid);
            if (!posMoved && existing != null && !existing.isTransitioning()) {
                fadeProgress = existing.progress;
            } else {
                PlayerFadeState fade = updateRegionFade(board, player, board.def.regionFade, eyeX, eyeY, eyeZ, yaw, pitch, now);
                fadeProgress = fade.progress;
                fadeChanged = fade.changed;
            }
            if (fadeProgress <= 0.0 && board.def.regionFade.hideWhenOutside) {
                if (board.mainDisplay.isViewing(uuid) || board.hoveredButtonByPlayer.containsKey(uuid)) {
                    board.mainDisplay.despawnFor(player);
                    if (board.backdropDisplay != null) {
                        board.backdropDisplay.despawnFor(player);
                    }
                    board.hoveredButtonByPlayer.remove(uuid);
                    board.raycastInitialized.remove(uuid);
                }
                return;
            }
        }

        String prevHover = board.hoveredButtonByPlayer.get(uuid);
        String nextHover;
        if (fadeProgress >= 0.6) {
            if (poseChanged || !board.raycastInitialized.contains(uuid)) {
                board.raycastInitialized.add(uuid);
                nextHover = null;
                RaycastHit hit = raycastWithLos(board.geometry, eyeX, eyeY, eyeZ, yaw, pitch, board.def.interactionDistance, instance);
                if (hit != null && board.def.buttons != null) {
                    for (InteractiveButtonDef btn : board.def.buttons) {
                        if (hit.pixelX() >= btn.x && hit.pixelX() < btn.x + btn.width
                                && hit.pixelY() >= btn.y && hit.pixelY() < btn.y + btn.height) {
                            nextHover = btn.id;
                            break;
                        }
                    }
                }
            } else {
                nextHover = prevHover;
            }
        } else {
            nextHover = null;
            board.raycastInitialized.remove(uuid);
        }

        boolean hoverChanged = !Objects.equals(prevHover, nextHover);
        if (hoverChanged) {
            if (nextHover == null) {
                board.hoveredButtonByPlayer.remove(uuid);
            } else {
                board.hoveredButtonByPlayer.put(uuid, nextHover);
                InteractiveButtonDef btn = findInteractiveButton(board.def, nextHover);
                if (btn != null) {
                    playConfiguredSound(player, btn.hoverSound, 0.7f, btn.hoverPitch);
                }
            }
        }

        long ver = dynamicVersion.get();
        Long lastVer = board.interactiveVersionByPlayer.get(uuid);
        if (!board.mainDisplay.isViewing(uuid) || fadeChanged || hoverChanged || lastVer == null || lastVer != ver) {
            byte[] rendered = renderer.renderInteractiveBoard(
                    board.def, nextHover, raw -> resolvePlaceholders(raw, player));
            byte[] frame = fadeProgress < 1.0
                    ? MapPalette.applyFade(rendered, board.geometry.pixelWidth(), board.geometry.pixelHeight(), fadeProgress, board.regionFadeEffect)
                    : rendered;
            board.mainDisplay.updateFor(player, frame);
            if (board.backdropDisplay != null) {
                board.backdropDisplay.update(player, fadeProgress);
            }
            board.interactiveVersionByPlayer.put(uuid, ver);
        }
    }

    // --- Click Handling ---

    private boolean handlePlayerClick(Player player) {
        if (player == null || !player.isOnline() || player.getInstance() == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        UUID uuid = player.getUuid();
        Long lastClick = clickDebounceMs.get(uuid);
        if (lastClick != null && (now - lastClick) < CLICK_DEBOUNCE_MS) {
            return false;
        }

        Pos eyePos = player.getPosition().add(0.0, player.getEyeHeight(), 0.0);
        Instance instance = player.getInstance();

        ActiveBoard bestBoard = null;
        RaycastHit bestHit = null;

        for (ActiveBoard board : boards) {
            if (!board.allowedInSeason) continue;
            if (board.type == BoardType.STATIC || board.type == BoardType.VIDEO) continue;
            if (!board.mainDisplay.isViewing(uuid)) continue;

            if (board.def.regionFade != null) {
                PlayerFadeState fade = board.regionFadeStates.get(uuid);
                if (fade == null || fade.progress < 0.6) continue;
            }

            RaycastHit hit = raycastWithLos(board.geometry, eyePos, board.def.interactionDistance, instance);
            if (hit != null && (bestHit == null || hit.distance() < bestHit.distance())) {
                bestBoard = board;
                bestHit = hit;
            }
        }

        if (bestBoard == null || bestHit == null) {
            return false;
        }

        // Block unrelated board clicks during an active Kokkikerho match (and prevent mid-round board interference)
        if (kokkikerhoManager.isInMatch(player)) {
            if (bestBoard.type != BoardType.KOKKIKERHO_LEADERBOARD
                    || kokkikerhoManager.getState() == KokkikerhoManager.MatchState.IN_PROGRESS) {
                return false;
            }
        }

        boolean handled = switch (bestBoard.type) {
            case SERVER_SELECTOR -> handleServerSelectorClick(bestBoard, player, bestHit, now);
            case KOKKIKERHO_LEADERBOARD -> handleKokkikerhoClick(bestBoard, player, bestHit, now);
            case INTERACTIVE -> handleInteractiveClick(bestBoard, player, bestHit, now);
            default -> false;
        };

        if (handled) {
            clickDebounceMs.put(uuid, now);
        }
        return handled;
    }

    private boolean handleServerSelectorClick(ActiveBoard board, Player player, RaycastHit hit, long now) {
        if (board.def.serverButtons == null) return false;
        for (ServerButtonDef btn : board.def.serverButtons) {
            if (hit.pixelX() >= btn.x && hit.pixelX() < btn.x + btn.width
                    && hit.pixelY() >= btn.y && hit.pixelY() < btn.y + btn.height) {
                if (isOnButtonCooldown(board, player.getUuid(), btn.id, btn.cooldownMs, now)) {
                    return true;
                }
                playConfiguredSound(player, btn.clickSound, 0.9f, btn.clickPitch);
                if (btn.clickMessage != null && !btn.clickMessage.isBlank()) {
                    player.sendMessage(toMM(btn.clickMessage));
                }
                if (btn.server != null && !btn.server.isBlank()) {
                    velocityCounts.connectPlayer(player, btn.server);
                }
                return true;
            }
        }
        return false;
    }

    private boolean handleKokkikerhoClick(ActiveBoard board, Player player, RaycastHit hit, long now) {
        KokkikerhoBoardDef kk = board.def.kokkikerho != null ? board.def.kokkikerho : new KokkikerhoBoardDef();
        int cw = board.geometry.pixelWidth();

        // 1. Join / Leave glass pill button
        if (BoardRenderer.hitTestKokkikerhoJoinButton(cw, hit.pixelX(), hit.pixelY())) {
            if (isOnButtonCooldown(board, player.getUuid(), "kk_join_leave", 400, now)) {
                return true;
            }
            if (kokkikerhoManager.isParticipating(player)) {
                kokkikerhoManager.leave(player);
            } else {
                kokkikerhoManager.join(player);
            }
            dynamicVersion.incrementAndGet();
            return true;
        }

        // 2. Clickable page indicator dots
        if (kk.showPageDots) {
            int dotIdx = BoardRenderer.hitTestKokkikerhoPageDot(cw, hit.pixelX(), hit.pixelY());
            if (dotIdx >= 0) {
                KokkikerhoPlayerState st = board.kokkikerhoStates.computeIfAbsent(
                        player.getUuid(), k -> new KokkikerhoPlayerState(now));
                if (dotIdx != st.page) {
                    triggerKokkikerhoPageSwitch(st, dotIdx, now);
                    playConfiguredSound(player, "minecraft:block.note_block.pling", 0.5f, 1.3f);
                } else {
                    st.pageSwitchedAtMs = now; // hold current page for another full interval
                }
                return true;
            }
        }
        return false;
    }

    private boolean handleInteractiveClick(ActiveBoard board, Player player, RaycastHit hit, long now) {
        if (board.def.buttons == null) return false;
        for (InteractiveButtonDef btn : board.def.buttons) {
            if (hit.pixelX() >= btn.x && hit.pixelX() < btn.x + btn.width
                    && hit.pixelY() >= btn.y && hit.pixelY() < btn.y + btn.height) {
                if (isOnButtonCooldown(board, player.getUuid(), btn.id, btn.cooldownMs, now)) {
                    return true;
                }
                playConfiguredSound(player, btn.clickSound, 0.9f, btn.clickPitch);
                if (btn.message != null && !btn.message.isBlank()) {
                    player.sendMessage(toMM(resolvePlaceholders(btn.message, player)));
                }
                if (btn.switchServer != null && !btn.switchServer.isBlank()) {
                    velocityCounts.connectPlayer(player, btn.switchServer);
                }
                if (btn.command != null && !btn.command.isBlank()) {
                    String cmd = resolvePlaceholders(btn.command, player);
                    if (cmd.startsWith("/")) cmd = cmd.substring(1);
                    if (btn.consoleCommand) {
                        MinecraftServer.getCommandManager().execute(
                                MinecraftServer.getCommandManager().getConsoleSender(), cmd);
                    } else {
                        MinecraftServer.getCommandManager().execute(player, cmd);
                    }
                }
                return true;
            }
        }
        return false;
    }

    // --- Helpers ---

    private boolean isAllowedInCurrentSeason(BoardDef def) {
        if (def.seasons == null || def.seasons.isEmpty() || activeSeason == null) {
            return true;
        }
        String current = activeSeason.name();
        for (String allowed : def.seasons) {
            if (allowed != null && allowed.trim().equalsIgnoreCase(current)) {
                return true;
            }
        }
        return false;
    }

    private PlayerFadeState updateRegionFade(
            ActiveBoard board,
            Player player,
            RegionFadeDef rf,
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            long now
    ) {
        boolean inside = regionManager.isInRegion(player, rf.region);
        UUID uuid = player.getUuid();
        PlayerFadeState st = board.regionFadeStates.get(uuid);
        if (st == null) {
            st = new PlayerFadeState(false, 0.0, now);
            board.regionFadeStates.put(uuid, st);
        }
        // Only animate intermediate dissolve frames when the board is potentially in the player's view;
        // walking away with your back turned snaps straight to hidden/visible with zero dissolve spam.
        int effectiveDurationMs = (rf.durationMs > 0
                && board.geometry.isPotentiallyVisibleTo(eyeX, eyeY, eyeZ, yaw, pitch))
                ? rf.durationMs
                : 0;
        return advanceFade(st, inside, effectiveDurationMs, now);
    }

    private static PlayerFadeState advanceFade(PlayerFadeState st, boolean targetVisible, int durationMs, long now) {
        double prev = st.progress;
        if (st.targetVisible != targetVisible) {
            st.targetVisible = targetVisible;
            st.lastUpdateMs = now;
        }
        long dt = Math.max(0L, now - st.lastUpdateMs);
        st.lastUpdateMs = now;

        if (durationMs <= 0) {
            st.progress = targetVisible ? 1.0 : 0.0;
        } else {
            double delta = dt / (double) durationMs;
            st.progress = targetVisible
                    ? Math.min(1.0, st.progress + delta)
                    : Math.max(0.0, st.progress - delta);
        }
        st.changed = Double.compare(st.progress, prev) != 0;
        return st;
    }

    private static @Nullable RaycastHit raycastWithLos(
            BoardGeometry geometry,
            Pos eyePos,
            double maxDistance,
            @Nullable Instance instance
    ) {
        return raycastWithLos(geometry, eyePos.x(), eyePos.y(), eyePos.z(), eyePos.yaw(), eyePos.pitch(), maxDistance, instance);
    }

    private static @Nullable RaycastHit raycastWithLos(
            BoardGeometry geometry,
            double eyeX, double eyeY, double eyeZ,
            float yaw, float pitch,
            double maxDistance,
            @Nullable Instance instance
    ) {
        RaycastHit hit = geometry.raycast(eyeX, eyeY, eyeZ, yaw, pitch, maxDistance);
        if (hit == null || instance == null) {
            return hit;
        }
        // Check opaque solid blocks strictly between eye and board plane so players cannot click through walls
        double dist = hit.distance();
        if (dist <= 0.4) {
            return hit;
        }
        double dirX = (hit.worldPoint().x() - eyeX) / dist;
        double dirY = (hit.worldPoint().y() - eyeY) / dist;
        double dirZ = (hit.worldPoint().z() - eyeZ) / dist;

        for (double t = 0.25; t < dist - 0.15; t += 0.25) {
            int bx = (int) Math.floor(eyeX + dirX * t);
            int by = (int) Math.floor(eyeY + dirY * t);
            int bz = (int) Math.floor(eyeZ + dirZ * t);
            if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) {
                continue;
            }
            Block block = instance.getBlock(bx, by, bz);
            if (isOccludingBlock(block)) {
                return null;
            }
        }
        return hit;
    }

    private static boolean isOccludingBlock(Block block) {
        if (!block.solid()) {
            return false;
        }
        String key = block.key().value();
        return !key.contains("glass") && !key.contains("barrier") && !key.contains("pane")
                && !key.contains("fence") && !key.contains("bars") && !key.contains("trapdoor")
                && !key.contains("slab") && !key.contains("stairs") && !key.contains("sign");
    }

    private static boolean isOnButtonCooldown(ActiveBoard board, UUID uuid, String btnId, int cooldownMs, long now) {
        if (cooldownMs <= 0) return false;
        String key = uuid + ":" + btnId;
        Long until = board.buttonCooldownUntil.get(key);
        if (until != null && now < until) {
            return true;
        }
        board.buttonCooldownUntil.put(key, now + cooldownMs);
        return false;
    }

    private static @Nullable ServerButtonDef findServerButton(BoardDef def, String id) {
        if (def.serverButtons == null) return null;
        for (ServerButtonDef b : def.serverButtons) {
            if (id.equals(b.id)) return b;
        }
        return null;
    }

    private static @Nullable InteractiveButtonDef findInteractiveButton(BoardDef def, String id) {
        if (def.buttons == null) return null;
        for (InteractiveButtonDef b : def.buttons) {
            if (id.equals(b.id)) return b;
        }
        return null;
    }

    private String resolvePlaceholders(String raw, Player player) {
        if (raw == null || raw.isEmpty()) return "";
        String out = raw.replace("{player}", player.getUsername())
                .replace("%player_name%", player.getUsername());
        int idx = 0;
        while ((idx = out.indexOf("{online:", idx)) >= 0) {
            int end = out.indexOf('}', idx + 8);
            if (end < 0) break;
            String srv = out.substring(idx + 8, end).trim();
            String val = Integer.toString(velocityCounts.getPlayerCount(srv));
            out = out.substring(0, idx) + val + out.substring(end + 1);
            idx += val.length();
        }
        return out;
    }

    private static void playConfiguredSound(Player player, @Nullable String soundKey, float volume, float pitch) {
        if (soundKey == null || soundKey.isBlank()) return;
        SoundEvent event = SoundEvent.fromKey(soundKey.trim());
        if (event != null) {
            player.playSound(Sound.sound(event, Sound.Source.MASTER, volume, pitch), Sound.Emitter.self());
        }
    }

    // --- Runtime Board State Models ---

    private static final class PlayerFadeState {
        boolean targetVisible;
        double progress;
        long lastUpdateMs;
        boolean changed;

        PlayerFadeState(boolean targetVisible, double progress, long now) {
            this.targetVisible = targetVisible;
            this.progress = progress;
            this.lastUpdateMs = now;
        }

        boolean isTransitioning() {
            return (targetVisible && progress < 1.0) || (!targetVisible && progress > 0.0);
        }
    }

    private static final class KokkikerhoPlayerState {
        int page = 0;
        long pageSwitchedAtMs;
        boolean hoveredJoinBtn = false;
        int hoveredDot = -1;
        boolean raycastInitialized = false;
        boolean lastParticipating = false;
        @Nullable Language lastLanguage = null;
        long lastDynamicVersion = -1;
        byte @Nullable [] currentTargetFrame;
        byte @Nullable [] lastDisplayedFrame;
        byte @Nullable [] transitionFromFrame;
        int transitionFromPage = -1;
        int lastDissolveStep = -1;
        long transitionStartMs;

        KokkikerhoPlayerState(long now) {
            this.pageSwitchedAtMs = now;
        }
    }

    static final class CountSubDisplay {
        final ServerButtonDef button;
        final CountSubDisplayDef subDef;
        final BoardGeometry geometry;
        final @Nullable VirtualBoardDisplay mapDisplay;
        final @Nullable CountTextDisplay textDisplay;
        final FadeEffect fadeEffect;
        final double viewDistanceSq;
        final Map<UUID, PlayerFadeState> fadeStates = new ConcurrentHashMap<>();
        final Map<UUID, Long> lastCountVersionByPlayer = new ConcurrentHashMap<>();
        private volatile int cachedOnlineCount = Integer.MIN_VALUE;
        private volatile byte @Nullable [] cachedRenderedFrame;
        private volatile byte @Nullable [][] cachedDissolveSteps;
        private volatile int cachedTextOnlineCount = Integer.MIN_VALUE;
        private volatile @Nullable Component cachedTextComponent;

        CountSubDisplay(
                ServerButtonDef button,
                CountSubDisplayDef subDef,
                BoardGeometry geometry,
                @Nullable VirtualBoardDisplay mapDisplay,
                @Nullable CountTextDisplay textDisplay
        ) {
            this.button = button;
            this.subDef = subDef;
            this.geometry = geometry;
            this.mapDisplay = mapDisplay;
            this.textDisplay = textDisplay;
            this.fadeEffect = FadeEffect.parse(subDef.fadeEffect, FadeEffect.SLIDE_DOWN);
            this.viewDistanceSq = subDef.viewDistance * subDef.viewDistance;
        }

        Component getOrBuildTextComponent(int online) {
            Component cached = this.cachedTextComponent;
            if (cached != null && this.cachedTextOnlineCount == online) {
                return cached;
            }
            String formatted = (subDef.format != null ? subDef.format : "<white>{online}/{max}</white>")
                    .replace("{online}", Integer.toString(Math.max(0, online)))
                    .replace("{max}", Integer.toString(Math.max(1, button.maxPlayers)));
            Component built = toMM(formatted);
            this.cachedTextComponent = built;
            this.cachedTextOnlineCount = online;
            return built;
        }

        byte[] getOrRenderFrame(BoardRenderer renderer, int online, boolean dithering) {
            byte[] cached = this.cachedRenderedFrame;
            if (cached != null && this.cachedOnlineCount == online) {
                return cached;
            }
            byte[] rendered = renderer.renderCountSubDisplay(subDef, online, button.maxPlayers, dithering);
            this.cachedRenderedFrame = rendered;
            this.cachedDissolveSteps = new byte[DISSOLVE_STEPS + 1][];
            this.cachedOnlineCount = online;
            return rendered;
        }

        byte[] getOrRenderDissolvedFrame(BoardRenderer renderer, int online, boolean dithering, double progress) {
            byte[] base = getOrRenderFrame(renderer, online, dithering);
            int step = Math.min(DISSOLVE_STEPS, Math.max(0, (int) Math.round(progress * DISSOLVE_STEPS)));
            if (step >= DISSOLVE_STEPS) {
                return base;
            }
            byte[][] steps = this.cachedDissolveSteps;
            if (steps == null) {
                steps = new byte[DISSOLVE_STEPS + 1][];
                this.cachedDissolveSteps = steps;
            }
            byte[] cached = steps[step];
            if (cached == null) {
                cached = MapPalette.applyFade(
                        base,
                        geometry.pixelWidth(),
                        geometry.pixelHeight(),
                        step / (double) DISSOLVE_STEPS,
                        fadeEffect
                );
                steps[step] = cached;
            }
            return cached;
        }

        void despawnFor(Player player) {
            if (mapDisplay != null) mapDisplay.despawnFor(player);
            if (textDisplay != null) textDisplay.despawnFor(player);
        }

        void forgetViewer(UUID uuid) {
            if (mapDisplay != null) mapDisplay.forgetViewer(uuid);
            if (textDisplay != null) textDisplay.forgetViewer(uuid);
        }

        void despawnAll() {
            if (mapDisplay != null) mapDisplay.despawnAll();
            if (textDisplay != null) textDisplay.despawnAll();
        }
    }

    public static final class ActiveBoard {
        public final BoardDef def;
        public final BoardType type;
        public final BoardGeometry geometry;
        public final VirtualBoardDisplay mainDisplay;
        final FadeEffect regionFadeEffect;
        final FadeEffect kokkikerhoTransitionEffect;
        final double viewDistanceSq;
        final double despawnDistanceSq;
        volatile boolean allowedInSeason = true;

        @Nullable BackdropDisplay backdropDisplay;
        @Nullable HoverHighlightDisplay hoverHighlightDisplay;
        final Map<String, ButtonRect> buttonRects = new LinkedHashMap<>();

        byte @Nullable [] staticBuffer;
        CachedPacket @Nullable [] staticPrebuiltPackets;
        byte @Nullable [] baseBuffer;
        final Map<String, byte[]> hoverBuffers = new ConcurrentHashMap<>();
        final Map<String, byte[][]> dissolveStepCache = new ConcurrentHashMap<>();
        final Map<String, CountSubDisplay> subDisplays = new LinkedHashMap<>();

        // Shared Kokkikerho base-frame & cross-dissolve caches (invalidated automatically when dynamicVersion changes)
        private long kkCacheVersion = -1;
        private final Map<Integer, byte[]> kkBaseFrameCache = new ConcurrentHashMap<>();
        private final Map<Integer, byte[]> kkDissolveFrameCache = new ConcurrentHashMap<>();

        byte[] getQuantizedDissolve(String key, byte @Nullable [] source, double progress) {
            if (source == null) {
                return new byte[geometry.pixelWidth() * geometry.pixelHeight()];
            }
            int step = Math.min(DISSOLVE_STEPS, Math.max(0, (int) Math.round(progress * DISSOLVE_STEPS)));
            if (step >= DISSOLVE_STEPS) {
                return source;
            }
            byte[][] steps = dissolveStepCache.computeIfAbsent(key, k -> new byte[DISSOLVE_STEPS + 1][]);
            byte[] cached = steps[step];
            if (cached == null) {
                cached = MapPalette.applyFade(
                        source,
                        geometry.pixelWidth(),
                        geometry.pixelHeight(),
                        step / (double) DISSOLVE_STEPS,
                        regionFadeEffect
                );
                steps[step] = cached;
            }
            return cached;
        }

        byte[] getOrRenderKokkikerhoBase(
                BoardRenderer renderer,
                KokkikerhoAchievementManager achievements,
                long ver,
                int page,
                boolean participating,
                boolean hoverBtn,
                int hoverDot,
                Language lang
        ) {
            if (kkCacheVersion != ver) {
                kkBaseFrameCache.clear();
                kkDissolveFrameCache.clear();
                kkCacheVersion = ver;
            }
            int key = (lang.ordinal() << 10) | (page << 6) | (participating ? 32 : 0) | (hoverBtn ? 16 : 0) | ((hoverDot + 1) & 15);
            byte[] cached = kkBaseFrameCache.get(key);
            if (cached != null) {
                return cached;
            }
            byte[] rendered = renderer.renderKokkikerhoBoard(def, achievements, page, participating, hoverBtn, hoverDot, lang);
            kkBaseFrameCache.put(key, rendered);
            return rendered;
        }

        byte[] getOrComputeKokkikerhoDissolve(
                long ver,
                int fromPage,
                int toPage,
                boolean participating,
                int step,
                Language lang,
                byte[] fromFrame,
                byte[] toFrame
        ) {
            if (kkCacheVersion != ver) {
                kkBaseFrameCache.clear();
                kkDissolveFrameCache.clear();
                kkCacheVersion = ver;
            }
            int key = (lang.ordinal() << 16) | (fromPage << 12) | (toPage << 8) | (participating ? 64 : 0) | (step & 31);
            byte[] cached = kkDissolveFrameCache.get(key);
            if (cached != null) {
                return cached;
            }
            byte[] blended = MapPalette.applyCrossTransition(
                    fromFrame,
                    toFrame,
                    geometry.pixelWidth(),
                    geometry.pixelHeight(),
                    step / (double) DISSOLVE_STEPS,
                    BoardRenderer.KK_DISSOLVE_BAND_TOP,
                    BoardRenderer.KK_DISSOLVE_BAND_BOTTOM,
                    kokkikerhoTransitionEffect
            );
            kkDissolveFrameCache.put(key, blended);
            return blended;
        }

        final Map<UUID, PlayerFadeState> regionFadeStates = new ConcurrentHashMap<>();
        final Map<UUID, String> hoveredButtonByPlayer = new ConcurrentHashMap<>();
        final Set<UUID> raycastInitialized = ConcurrentHashMap.newKeySet();
        final Map<UUID, Long> interactiveVersionByPlayer = new ConcurrentHashMap<>();
        final Map<UUID, KokkikerhoPlayerState> kokkikerhoStates = new ConcurrentHashMap<>();
        final Map<String, Long> buttonCooldownUntil = new ConcurrentHashMap<>();

        volatile @Nullable VideoBoardPlayer videoPlayer;
        volatile byte @Nullable [] latestVideoFrame;
        final AtomicLong videoFrameSeq = new AtomicLong(0);
        final Map<UUID, Long> videoLastSeqByPlayer = new ConcurrentHashMap<>();

        public @Nullable VideoBoardPlayer getVideoPlayer() {
            return videoPlayer;
        }

        ActiveBoard(BoardDef def, BoardGeometry geometry, VirtualBoardDisplay mainDisplay) {
            this.def = def;
            this.type = def.resolvedType();
            this.geometry = geometry;
            this.mainDisplay = mainDisplay;
            this.regionFadeEffect = def.regionFade != null
                    ? FadeEffect.parse(def.regionFade.effect, FadeEffect.DISSOLVE)
                    : FadeEffect.DISSOLVE;
            this.kokkikerhoTransitionEffect = def.kokkikerho != null
                    ? FadeEffect.parse(def.kokkikerho.transitionEffect, FadeEffect.SLIDE_LEFT)
                    : FadeEffect.SLIDE_LEFT;
            this.viewDistanceSq = def.viewDistance * def.viewDistance;
            double despawnDist = def.viewDistance + DESPAWN_HYSTERESIS_BLOCKS;
            this.despawnDistanceSq = despawnDist * despawnDist;
        }

        void onExitViewDistance(Player player) {
            UUID uuid = player.getUuid();
            despawnFor(player);
            if (type == BoardType.KOKKIKERHO_LEADERBOARD) {
                KokkikerhoBoardDef kk = def.kokkikerho;
                if (kk == null || kk.resetOnExit) {
                    kokkikerhoStates.remove(uuid);
                }
            }
        }

        void despawnFor(Player player) {
            UUID uuid = player.getUuid();
            mainDisplay.despawnFor(player);
            if (backdropDisplay != null) {
                backdropDisplay.despawnFor(player);
            }
            if (hoverHighlightDisplay != null) {
                hoverHighlightDisplay.despawnFor(player);
            }
            hoveredButtonByPlayer.remove(uuid);
            raycastInitialized.remove(uuid);
            videoLastSeqByPlayer.remove(uuid);
            interactiveVersionByPlayer.remove(uuid);
            for (CountSubDisplay sub : subDisplays.values()) {
                sub.despawnFor(player);
                sub.fadeStates.remove(uuid);
                sub.lastCountVersionByPlayer.remove(uuid);
            }
        }

        void forgetPlayer(UUID uuid) {
            mainDisplay.forgetViewer(uuid);
            if (backdropDisplay != null) {
                backdropDisplay.forgetViewer(uuid);
            }
            if (hoverHighlightDisplay != null) {
                hoverHighlightDisplay.forgetViewer(uuid);
            }
            regionFadeStates.remove(uuid);
            hoveredButtonByPlayer.remove(uuid);
            raycastInitialized.remove(uuid);
            interactiveVersionByPlayer.remove(uuid);
            kokkikerhoStates.remove(uuid);
            videoLastSeqByPlayer.remove(uuid);
            for (CountSubDisplay sub : subDisplays.values()) {
                sub.forgetViewer(uuid);
                sub.fadeStates.remove(uuid);
                sub.lastCountVersionByPlayer.remove(uuid);
            }
        }

        void despawnAll() {
            mainDisplay.despawnAll();
            if (backdropDisplay != null) {
                backdropDisplay.despawnAll();
            }
            if (hoverHighlightDisplay != null) {
                hoverHighlightDisplay.despawnAll();
            }
            hoveredButtonByPlayer.clear();
            raycastInitialized.clear();
            interactiveVersionByPlayer.clear();
            videoLastSeqByPlayer.clear();
            for (CountSubDisplay sub : subDisplays.values()) {
                sub.despawnAll();
                sub.fadeStates.clear();
                sub.lastCountVersionByPlayer.clear();
            }
        }

        void stopAndDespawn() {
            if (videoPlayer != null) {
                videoPlayer.stop();
                videoPlayer = null;
            }
            despawnAll();
            regionFadeStates.clear();
            kokkikerhoStates.clear();
            buttonCooldownUntil.clear();
        }
    }
}
