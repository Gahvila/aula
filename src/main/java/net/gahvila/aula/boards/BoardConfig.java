package net.gahvila.aula.boards;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minestom.server.utils.Direction;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * JSON-backed configuration model and asset bootstrapper for Aula's native interactive board system
 * ({@code data/boards/boards.json}, {@code data/boards/images/}, {@code data/boards/fonts/}, {@code data/boards/videos/}).
 */
public final class BoardConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(BoardConfig.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public String ffmpegPath = "ffmpeg";
    public String clickMode = "BOTH"; // BOTH, LEFT, RIGHT
    public int playerCountPollSeconds = 5;
    public List<BoardDef> boards = new ArrayList<>();

    public enum ClickMode {
        BOTH, LEFT, RIGHT;

        public static ClickMode parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return BOTH;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "LEFT", "ATTACK" -> LEFT;
                case "RIGHT", "INTERACT" -> RIGHT;
                default -> BOTH;
            };
        }

        public boolean allowsLeft() {
            return this == BOTH || this == LEFT;
        }

        public boolean allowsRight() {
            return this == BOTH || this == RIGHT;
        }
    }

    public enum BoardType {
        STATIC,
        SERVER_SELECTOR,
        KOKKIKERHO_LEADERBOARD,
        INTERACTIVE,
        VIDEO;

        public static BoardType parse(@Nullable String raw) {
            if (raw == null || raw.isBlank()) return STATIC;
            try {
                return BoardType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return STATIC;
            }
        }
    }

    public static final class BlockPosDef {
        public int x;
        public int y;
        public int z;

        public BlockPosDef() {
        }

        public BlockPosDef(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    public static final class RegionFadeDef {
        public String region = "spawn";
        public int durationMs = 300;
        public boolean hideWhenOutside = true;
        public String effect = "CENTER_UNFOLD";

        public RegionFadeDef() {
        }

        public RegionFadeDef(String region, int durationMs) {
            this.region = region;
            this.durationMs = durationMs;
        }

        public RegionFadeDef(String region, int durationMs, String effect) {
            this.region = region;
            this.durationMs = durationMs;
            this.effect = effect;
        }
    }

    public static final class BackdropDef {
        public boolean enabled = true;
        public String color = "#880D1117";
        public @Nullable String borderColor;
        public float borderThickness = 0.035f;
        public float padding = 0.04f;
        public boolean glow = true;

        public BackdropDef() {
        }

        public BackdropDef(String color, @Nullable String borderColor) {
            this.color = color;
            this.borderColor = borderColor;
        }
    }

    public static final class HoverHighlightDef {
        public boolean enabled = true;
        public float sheenAlpha = 0.0f;
        public float underlineHeight = 0.055f;
        public int transitionMs = 150;
        public boolean glow = true;
    }

    public static final class ImageLayerDef {
        public String file;
        public int x = 0;
        public int y = 0;
        public @Nullable Integer width;
        public @Nullable Integer height;
        public String align = "LEFT"; // LEFT, CENTER, RIGHT

        public ImageLayerDef() {
        }

        public ImageLayerDef(String file, int x, int y, @Nullable Integer width, @Nullable Integer height) {
            this.file = file;
            this.x = x;
            this.y = y;
            this.width = width;
            this.height = height;
        }
    }

    public static final class TextLayerDef {
        public String text = "";
        public int x = 0;
        public int y = 0;
        public String align = "CENTER"; // LEFT, CENTER, RIGHT
        public String font = "COMIC";
        public int fontSize = 24;
        public boolean bold = false;
        public boolean shadow = true;
        public String color = "#FFFFFF";
        public boolean pixelFont = false;
        public int fontScale = 3;

        public TextLayerDef() {
        }

        public TextLayerDef(String text, int x, int y, String align, String font, int fontSize, boolean bold, boolean shadow, String color) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.align = align;
            this.font = font;
            this.fontSize = fontSize;
            this.bold = bold;
            this.shadow = shadow;
            this.color = color;
        }
    }

    public static final class CountSubDisplayDef {
        public BlockPosDef topLeft;
        public String facing = "NORTH";
        public @Nullable String down;
        public int width = 2;
        public int height = 1;
        public boolean glow = true;
        public double viewDistance = 7.0;
        public String format = "<#85FF00>{online}</#85FF00><gray>/</gray><#85FF00>{max}</#85FF00>";
        public int fontScale = 4;
        public boolean shadow = true;
        public int fadeMs = 150;
        public String renderer = "TEXT_DISPLAY"; // TEXT_DISPLAY or MAP
        public String fadeEffect = "SLIDE_DOWN";
        public @Nullable String backgroundColor = "#990D1117";
        public float textScale = 0.0f; // <= 0 auto-derives from fontScale * 0.35
        public float slideOffset = 0.25f;
    }

    public static final class ServerButtonDef {
        public String id;
        public String server;
        public int maxPlayers = 50;
        public int x;
        public int y;
        public int width;
        public int height;
        public int cooldownMs = 1000;
        public @Nullable String accentColor;
        public @Nullable String hoverImage;
        public @Nullable String hoverSound = "minecraft:block.note_block.harp";
        public float hoverPitch = 1.0f;
        public @Nullable String unhoverSound = "minecraft:block.note_block.harp";
        public float unhoverPitch = 0.5f;
        public @Nullable String clickSound = "minecraft:block.note_block.bass";
        public float clickPitch = 1.0f;
        public @Nullable String clickMessage;
        public @Nullable CountSubDisplayDef countDisplay;
    }

    public static final class InteractiveButtonDef {
        public String id;
        public int x;
        public int y;
        public int width;
        public int height;
        public int cooldownMs = 500;
        public @Nullable String image;
        public @Nullable String hoverImage;
        public @Nullable String label;
        public String font = "COMIC";
        public int fontSize = 22;
        public boolean bold = true;
        public String labelColor = "#FFFFFF";
        public String hoverLabelColor = "#FFFAE0";
        public @Nullable String hoverSound = "minecraft:block.note_block.harp";
        public float hoverPitch = 1.1f;
        public @Nullable String clickSound = "minecraft:block.note_block.bass";
        public float clickPitch = 1.0f;
        public @Nullable String switchServer;
        public @Nullable String command;
        public boolean consoleCommand = false;
        public @Nullable String message;
    }

    public static final class KokkikerhoBoardDef {
        public String title = "Kokkikerho";
        public String font = "COMIC";
        public int cycleIntervalMs = 5000;
        public int transitionMs = 240;
        public String transitionEffect = "SLIDE_LEFT";
        public boolean showPageDots = true;
        public boolean resetOnExit = true;
        public String joinImage = "kokkikerho_join_glass.png";
        public String joinHoverImage = "kokkikerho_join_glass_hover.png";
        public String leaveImage = "kokkikerho_leave_glass.png";
        public String leaveHoverImage = "kokkikerho_leave_glass_hover.png";
        public String joinLabel = "Liity";
        public String leaveLabel = "Poistu";
    }

    public static final class VideoBoardDef {
        public String file = "";
        public int fps = 15;
        public boolean loop = true;
        public boolean autoplay = true;
        public boolean pauseWhenUnviewed = true;
        public String scaleMode = "CONTAIN"; // CONTAIN, COVER, STRETCH
        public @Nullable String idleImage;
    }

    public static final class BoardDef {
        public String id;
        public boolean enabled = true;
        public String type = "STATIC";
        public BlockPosDef topLeft;
        public String facing = "NORTH";
        public @Nullable String down;
        public int width = 1;
        public int height = 1;
        public boolean glow = true;
        public boolean invisibleFrame = true;
        public double viewDistance = 30.0;
        public double interactionDistance = 7.0;
        public boolean dithering = false;
        public @Nullable List<String> seasons; // null or empty = visible in all seasons

        public @Nullable RegionFadeDef regionFade;
        public @Nullable BackdropDef backdrop;
        public @Nullable HoverHighlightDef hoverHighlight;
        public @Nullable String baseImage;
        public @Nullable List<ImageLayerDef> images;
        public @Nullable List<TextLayerDef> texts;
        public @Nullable List<ServerButtonDef> serverButtons;
        public @Nullable List<InteractiveButtonDef> buttons;
        public @Nullable KokkikerhoBoardDef kokkikerho;
        public @Nullable VideoBoardDef video;

        public BoardType resolvedType() {
            return BoardType.parse(type);
        }

        public Direction resolvedFacing() {
            return parseDirection(facing, Direction.NORTH);
        }

        public @Nullable Direction resolvedDown() {
            return down != null && !down.isBlank() ? parseDirection(down, Direction.DOWN) : null;
        }
    }

    public static Direction parseDirection(@Nullable String raw, Direction fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Direction.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    /**
     * Ensures {@code data/boards/} directories exist, then loads
     * (or seeds on first boot) {@code data/boards/boards.json}.
     */
    public static BoardConfig loadOrCreate(Path boardsDir) {
        Path imagesDir = boardsDir.resolve("images");
        Path fontsDir = boardsDir.resolve("fonts");
        Path videosDir = boardsDir.resolve("videos");
        Path configFile = boardsDir.resolve("boards.json");

        try {
            Files.createDirectories(imagesDir);
            Files.createDirectories(fontsDir);
            Files.createDirectories(videosDir);

            if (Files.notExists(configFile)) {
                BoardConfig defaults = createDefaultConfig();
                Files.writeString(configFile, GSON.toJson(defaults), StandardCharsets.UTF_8);
                LOGGER.info("[Boards] Created default {} with {} boards.", configFile, defaults.boards.size());
                return defaults;
            }

            String json = Files.readString(configFile, StandardCharsets.UTF_8);
            BoardConfig loaded = GSON.fromJson(json, BoardConfig.class);
            if (loaded == null) {
                loaded = createDefaultConfig();
            }
            if (loaded.boards == null) {
                loaded.boards = new ArrayList<>();
            }
            LOGGER.info("[Boards] Loaded {} boards from {}", loaded.boards.size(), configFile);
            return loaded;
        } catch (IOException ex) {
            LOGGER.error("[Boards] Failed loading {}: {}", configFile, ex.getMessage());
            return createDefaultConfig();
        }
    }

    /**
     * Generates the clean ready-to-run configuration reproducing all 9 original Aula boards
     * (merging {@code survivalcount} and {@code luovacount} cleanly into {@code servers}).
     */
    public static BoardConfig createDefaultConfig() {
        BoardConfig cfg = new BoardConfig();
        cfg.ffmpegPath = "ffmpeg";
        cfg.clickMode = "BOTH";
        cfg.playerCountPollSeconds = 5;

        // 1. Spawn server selector wall (+ integrated Survival & Luova hover player-count displays)
        BoardDef servers = new BoardDef();
        servers.id = "servers";
        servers.type = "SERVER_SELECTOR";
        servers.topLeft = new BlockPosDef(-4, 73, -39);
        servers.facing = "NORTH";
        servers.width = 5;
        servers.height = 1;
        servers.glow = true;
        servers.viewDistance = 1000.0;
        servers.interactionDistance = 7.0;
        servers.dithering = true;
        servers.regionFade = new RegionFadeDef("spawn", 300, "CENTER_UNFOLD");
        servers.hoverHighlight = new HoverHighlightDef();
        servers.baseImage = "aulaphoto.png";

        ServerButtonDef survival = new ServerButtonDef();
        survival.id = "survival";
        survival.server = "Survival";
        survival.maxPlayers = 50;
        survival.x = 14;
        survival.y = 0;
        survival.width = 227;
        survival.height = 128;
        survival.cooldownMs = 1000;
        survival.accentColor = "#85FF00";
        survival.hoverImage = "aulaphotosurvival.png";
        survival.hoverSound = "minecraft:block.note_block.harp";
        survival.hoverPitch = 1.0f;
        survival.unhoverSound = "minecraft:block.note_block.harp";
        survival.unhoverPitch = 0.5f;
        survival.clickSound = "minecraft:block.note_block.bass";
        survival.clickPitch = 1.0f;
        survival.clickMessage = "<gray>Sinua yhdistetään</gray> <#85FF00>Survivaliin</#85FF00><gray>...</gray>";
        CountSubDisplayDef survivalCount = new CountSubDisplayDef();
        survivalCount.topLeft = new BlockPosDef(-4, 72, -39);
        survivalCount.facing = "NORTH";
        survivalCount.width = 2;
        survivalCount.height = 1;
        survivalCount.glow = true;
        survivalCount.viewDistance = 7.0;
        survivalCount.format = "<#85FF00>{online}</#85FF00><gray>/</gray><#85FF00>{max}</#85FF00>";
        survivalCount.fontScale = 4;
        survivalCount.shadow = true;
        survivalCount.fadeMs = 150;
        survivalCount.renderer = "TEXT_DISPLAY";
        survivalCount.fadeEffect = "SLIDE_DOWN";
        survivalCount.backgroundColor = "#990D1117";
        survival.countDisplay = survivalCount;

        ServerButtonDef luova = new ServerButtonDef();
        luova.id = "luova";
        luova.server = "Luova";
        luova.maxPlayers = 50;
        luova.x = 399;
        luova.y = 0;
        luova.width = 227;
        luova.height = 128;
        luova.cooldownMs = 1000;
        luova.accentColor = "#FFB020";
        luova.hoverImage = "aulaphotoluova.png";
        luova.hoverSound = "minecraft:block.note_block.harp";
        luova.hoverPitch = 1.0f;
        luova.unhoverSound = "minecraft:block.note_block.harp";
        luova.unhoverPitch = 0.5f;
        luova.clickSound = "minecraft:block.note_block.bass";
        luova.clickPitch = 1.0f;
        luova.clickMessage = "<gray>Sinua yhdistetään</gray> <gold>Luovaan</gold><gray>...</gray>";
        CountSubDisplayDef luovaCount = new CountSubDisplayDef();
        luovaCount.topLeft = new BlockPosDef(-7, 72, -39);
        luovaCount.facing = "NORTH";
        luovaCount.width = 2;
        luovaCount.height = 1;
        luovaCount.glow = true;
        luovaCount.viewDistance = 7.0;
        luovaCount.format = "<gold>{online}</gold><gray>/</gray><gold>{max}</gold>";
        luovaCount.fontScale = 4;
        luovaCount.shadow = true;
        luovaCount.fadeMs = 150;
        luovaCount.renderer = "TEXT_DISPLAY";
        luovaCount.fadeEffect = "SLIDE_DOWN";
        luovaCount.backgroundColor = "#990D1117";
        luova.countDisplay = luovaCount;

        servers.serverButtons = new ArrayList<>(List.of(survival, luova));
        cfg.boards.add(servers);

        // 2. Kokkikerho interactive leaderboard + live Join/Leave glass button + clickable page dots
        BoardDef kokkikerho = new BoardDef();
        kokkikerho.id = "kokkikerho_sb";
        kokkikerho.type = "KOKKIKERHO_LEADERBOARD";
        kokkikerho.topLeft = new BlockPosDef(-1, 69, -59);
        kokkikerho.facing = "NORTH";
        kokkikerho.width = 4;
        kokkikerho.height = 4;
        kokkikerho.glow = true;
        kokkikerho.viewDistance = 8.0;
        kokkikerho.interactionDistance = 8.0;
        kokkikerho.dithering = false;
        kokkikerho.backdrop = new BackdropDef("#880B120E", "#BB4E8C5F");
        kokkikerho.kokkikerho = new KokkikerhoBoardDef();
        cfg.boards.add(kokkikerho);

        // 3. Saunapeli static text board
        BoardDef saunapeli = new BoardDef();
        saunapeli.id = "saunapeli";
        saunapeli.type = "STATIC";
        saunapeli.topLeft = new BlockPosDef(39, 67, -6);
        saunapeli.facing = "WEST";
        saunapeli.width = 3;
        saunapeli.height = 3;
        saunapeli.glow = true;
        saunapeli.viewDistance = 4.0;
        saunapeli.dithering = false;
        saunapeli.backdrop = new BackdropDef("#8010141A", "#997A8A99");
        saunapeli.texts = new ArrayList<>(List.of(
                new TextLayerDef("Saunapeli", 0, 50, "CENTER", "COMIC", 45, false, true, "#FFFFFF"),
                new TextLayerDef("homma ryön alla", 0, 150, "CENTER", "COMIC", 20, false, true, "#B2BEB5")
        ));
        cfg.boards.add(saunapeli);

        // 4. Suurin 21×2 banner sign
        BoardDef suurin = new BoardDef();
        suurin.id = "suurin";
        suurin.type = "STATIC";
        suurin.topLeft = new BlockPosDef(3, 85, 3);
        suurin.facing = "NORTH";
        suurin.width = 21;
        suurin.height = 2;
        suurin.glow = true;
        suurin.viewDistance = 1000.0;
        suurin.dithering = true;
        suurin.images = new ArrayList<>(List.of(new ImageLayerDef("suurin.png", 0, 0, 2688, 256)));
        cfg.boards.add(suurin);

        // 5. Tapahtuu 3×2 board
        BoardDef tapahtuu = new BoardDef();
        tapahtuu.id = "tapahtuu";
        tapahtuu.type = "STATIC";
        tapahtuu.topLeft = new BlockPosDef(8, 67, -17);
        tapahtuu.facing = "SOUTH";
        tapahtuu.width = 3;
        tapahtuu.height = 2;
        tapahtuu.glow = false;
        tapahtuu.viewDistance = 30.0;
        tapahtuu.dithering = true;
        tapahtuu.images = new ArrayList<>(List.of(new ImageLayerDef("tapahtuu.png", 0, 0, 384, 256)));
        cfg.boards.add(tapahtuu);

        // 6. Taulu (pizza) 2×1 board
        BoardDef taulu = new BoardDef();
        taulu.id = "taulu";
        taulu.type = "STATIC";
        taulu.topLeft = new BlockPosDef(-7, 68, -55);
        taulu.facing = "EAST";
        taulu.width = 2;
        taulu.height = 1;
        taulu.glow = false;
        taulu.viewDistance = 30.0;
        taulu.dithering = true;
        taulu.images = new ArrayList<>(List.of(new ImageLayerDef("pizza.png", 0, 0, 256, 128)));
        cfg.boards.add(taulu);

        // 7. Gamerzone 1×1 board
        BoardDef gamerzone = new BoardDef();
        gamerzone.id = "gamerzone";
        gamerzone.type = "STATIC";
        gamerzone.topLeft = new BlockPosDef(-25, 67, -23);
        gamerzone.facing = "NORTH";
        gamerzone.width = 1;
        gamerzone.height = 1;
        gamerzone.glow = true;
        gamerzone.viewDistance = 30.0;
        gamerzone.dithering = false;
        gamerzone.images = new ArrayList<>(List.of(new ImageLayerDef("gamerzone.png", 21, 7, null, null)));
        cfg.boards.add(gamerzone);

        return cfg;
    }

    public static String toJson(BoardConfig config) {
        return GSON.toJson(config);
    }
}
