package net.gahvila.aula.boards;

import com.google.gson.Gson;
import net.gahvila.aula.boards.BoardConfig.BoardDef;
import net.gahvila.aula.boards.BoardConfig.CountSubDisplayDef;
import net.gahvila.aula.boards.BoardConfig.ImageLayerDef;
import net.gahvila.aula.boards.BoardConfig.InteractiveButtonDef;
import net.gahvila.aula.boards.BoardConfig.KokkikerhoBoardDef;
import net.gahvila.aula.boards.BoardConfig.TextLayerDef;
import net.gahvila.aula.core.AulaLang;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager.LeaderboardCategory;
import net.gahvila.aula.minigames.kokkikerho.achievement.KokkikerhoAchievementManager.LeaderboardEntry;
import net.gahvila.gahvilacore.i18n.Language;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * High-speed Java2D &amp; pixel-font renderer and asset cache for Aula interactive boards.
 */
public final class BoardRenderer {

    private static final Logger LOGGER = LoggerFactory.getLogger(BoardRenderer.class);

    // Kokkikerho 512×512 interactive layout constants
    public static final int KK_CANVAS = 512;
    public static final int KK_BTN_W = 240;
    public static final int KK_BTN_H = 54;
    public static final int KK_BTN_X = (KK_CANVAS - KK_BTN_W) / 2; // 136
    public static final int KK_BTN_Y = 370;
    public static final int KK_PAGE_COUNT = 4;
    public static final int KK_DOTS_Y = 454;
    public static final int KK_DOT_SPACING = 34;
    public static final int KK_DOT_HIT_HALF = 14;
    public static final int KK_DISSOLVE_BAND_TOP = 128;
    public static final int KK_DISSOLVE_BAND_BOTTOM = 364;

    private static final Color KK_TITLE_COLOR = new Color(49, 85, 59);
    private static final Color KK_SUBTITLE_COLOR = new Color(178, 190, 181);
    private static final Color KK_ROW_COLOR = new Color(78, 140, 95);
    private static final Color KK_DOT_ACTIVE = new Color(122, 209, 146);
    private static final Color KK_DOT_ACTIVE_CORE = new Color(216, 250, 224);
    private static final Color KK_DOT_INACTIVE = new Color(126, 150, 134);
    private static final Color KK_DOT_HOVER = new Color(255, 250, 224);

    private static final LeaderboardCategory[] KK_CATEGORIES = {
            LeaderboardCategory.MEALS,
            LeaderboardCategory.FASTEST,
            LeaderboardCategory.FASTEST_COOP,
            LeaderboardCategory.WORST
    };

    private static final String[] KK_SUBTITLES_FI = {
            "lista maailman parhaista kokeista:",
            "nopeimmat suoritukset:",
            "nopeimmat co-op suoritukset:",
            "eniten epäonnistuneita annoksia:"
    };

    private static final String[] KK_SUBTITLES_EN = {
            "world's best chefs:",
            "fastest runs:",
            "fastest co-op runs:",
            "most failed meals:"
    };

    private static final int FRAME_CACHE_VERSION = 1;
    private static final Gson CACHE_GSON = new Gson();

    private final Path imagesDir;
    private final Path fontsDir;
    private final Path cacheDir;
    private final Map<String, BufferedImage> imageCache = new ConcurrentHashMap<>();
    private final Map<String, BufferedImage> scaledImageCache = new ConcurrentHashMap<>();
    private final Map<String, Font> fontCache = new ConcurrentHashMap<>();
    private volatile String fontsFingerprint = "";

    public BoardRenderer(Path boardsDir) {
        this(boardsDir, true);
    }

    public BoardRenderer(Path boardsDir, boolean loadAssetsImmediately) {
        this.imagesDir = boardsDir.resolve("images");
        this.fontsDir = boardsDir.resolve("fonts");
        this.cacheDir = boardsDir.resolve(".cache");
        if (loadAssetsImmediately) {
            reloadAssets();
        }
    }

    public void reloadAssets() {
        imageCache.clear();
        scaledImageCache.clear();
        fontCache.clear();
        loadFonts();
        this.fontsFingerprint = computeFontsFingerprint();
    }

    private void loadFonts() {
        if (Files.isDirectory(fontsDir)) {
            try (Stream<Path> files = Files.list(fontsDir)) {
                files.filter(Files::isRegularFile).forEach(path -> {
                    String fileName = path.getFileName().toString();
                    String lower = fileName.toLowerCase(Locale.ROOT);
                    if (!lower.endsWith(".ttf") && !lower.endsWith(".otf")) {
                        return;
                    }
                    try (InputStream in = Files.newInputStream(path)) {
                        registerLoadedFont(fileName, Font.createFont(Font.TRUETYPE_FONT, in));
                    } catch (Exception ex) {
                        LOGGER.warn("[Boards] Failed loading font {}: {}", path, ex.getMessage());
                    }
                });
            } catch (IOException ex) {
                LOGGER.warn("[Boards] Failed scanning fonts directory {}: {}", fontsDir, ex.getMessage());
            }
        }
        if (!fontCache.isEmpty()) {
            LOGGER.info("[Boards] Loaded custom fonts: {}", fontCache.keySet());
        }
    }

    private void registerLoadedFont(String fileName, Font font) {
        try {
            GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(font);
        } catch (Throwable ignored) {
        }
        String stem = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
        fontCache.put(stem.toUpperCase(Locale.ROOT), font);
        fontCache.put(fileName.toUpperCase(Locale.ROOT), font);
        fontCache.put(font.getFamily().toUpperCase(Locale.ROOT), font);
        fontCache.put(font.getFontName().toUpperCase(Locale.ROOT), font);
    }

    public @Nullable BufferedImage loadImage(@Nullable String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return null;
        }
        return imageCache.computeIfAbsent(fileName, key -> {
            Path p = Path.of(key);
            if (!p.isAbsolute()) {
                p = imagesDir.resolve(key);
            }
            if (!Files.isRegularFile(p)) {
                LOGGER.warn("[Boards] Image not found: {}", p);
                return null;
            }
            try {
                BufferedImage img = ImageIO.read(p.toFile());
                if (img == null) {
                    LOGGER.warn("[Boards] Unsupported image format: {}", p);
                }
                return img;
            } catch (IOException ex) {
                LOGGER.warn("[Boards] Failed reading image {}: {}", p, ex.getMessage());
                return null;
            }
        });
    }

    public @Nullable BufferedImage loadScaledImage(@Nullable String fileName, int w, int h) {
        if (fileName == null || fileName.isBlank() || w <= 0 || h <= 0) {
            return null;
        }
        String cacheKey = fileName + "@" + w + "x" + h;
        BufferedImage cached = scaledImageCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        BufferedImage src = loadImage(fileName);
        if (src == null) {
            return null;
        }
        BufferedImage result = (w < src.getWidth() || h < src.getHeight())
                ? downscaleAreaPremultiplied(src, w, h)
                : src;
        scaledImageCache.put(cacheKey, result);
        return result;
    }

    public Font resolveFont(@Nullable String fontName, int size, boolean bold) {
        int style = bold ? Font.BOLD : Font.PLAIN;
        if (fontName != null && !fontName.isBlank()) {
            Font custom = fontCache.get(fontName.trim().toUpperCase(Locale.ROOT));
            if (custom != null) {
                return custom.deriveFont(style, (float) size);
            }
            return new Font(fontName.trim(), style, size);
        }
        return new Font(Font.SANS_SERIF, style, size);
    }

    /**
     * Renders a static image/text board into a map byte array, reusing a validated disk cache
     * ({@code boards/.cache/*.bin}) whenever source images, fonts, and board definition are unchanged.
     */
    public byte[] renderStaticBoardCached(BoardDef def) {
        int expectedLen = def.width * BoardGeometry.TILE_SIZE * def.height * BoardGeometry.TILE_SIZE;
        String key = buildStaticCacheKey(def);
        byte[] cached = readCachedFrame(key, expectedLen);
        if (cached != null) {
            return cached;
        }
        byte[] rendered = renderStaticBoard(def);
        writeCachedFrame(key, rendered);
        return rendered;
    }

    /**
     * Renders a static image/text board into a map byte array.
     */
    public byte[] renderStaticBoard(BoardDef def) {
        int w = def.width * BoardGeometry.TILE_SIZE;
        int h = def.height * BoardGeometry.TILE_SIZE;
        BufferedImage canvas = newCanvas(w, h);
        Graphics2D g = beginGraphics(canvas);
        try {
            if (def.baseImage != null && !def.baseImage.isBlank()) {
                drawImageScaled(g, loadImage(def.baseImage), 0, 0, w, h);
            }
            if (def.images != null) {
                for (ImageLayerDef layer : def.images) {
                    drawImageLayer(g, layer, w);
                }
            }
            if (def.texts != null) {
                for (TextLayerDef layer : def.texts) {
                    drawTextLayer(g, layer, layer.text, w);
                }
            }
        } finally {
            g.dispose();
        }
        return MapPalette.convertImage(canvas, def.dithering);
    }

    /**
     * Renders a full-canvas scaled image with disk caching validated by file size + mtime + dimensions.
     */
    public byte[] renderScaledImageCached(@Nullable String imageFile, int widthPx, int heightPx, boolean dithering) {
        int expectedLen = widthPx * heightPx;
        String key = buildScaledImageCacheKey(imageFile, widthPx, heightPx, dithering);
        byte[] cached = readCachedFrame(key, expectedLen);
        if (cached != null) {
            return cached;
        }
        byte[] rendered = renderScaledImage(imageFile, widthPx, heightPx, dithering);
        writeCachedFrame(key, rendered);
        return rendered;
    }

    /**
     * Renders a full-canvas scaled image (e.g. {@code aulaphoto.png}, {@code aulaphotosurvival.png}).
     */
    public byte[] renderScaledImage(@Nullable String imageFile, int widthPx, int heightPx, boolean dithering) {
        BufferedImage canvas = newCanvas(widthPx, heightPx);
        BufferedImage img = loadImage(imageFile);
        if (img != null) {
            Graphics2D g = beginGraphics(canvas);
            try {
                drawImageScaled(g, img, 0, 0, widthPx, heightPx);
            } finally {
                g.dispose();
            }
        }
        return MapPalette.convertImage(canvas, dithering);
    }

    private String buildStaticCacheKey(BoardDef def) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("v").append(FRAME_CACHE_VERSION).append("|STATIC|")
                .append(def.width).append('x').append(def.height)
                .append("|dither=").append(def.dithering)
                .append("|fonts=").append(fontsFingerprint);
        if (def.baseImage != null && !def.baseImage.isBlank()) {
            sb.append("|base=").append(fileFingerprint(resolveImagePath(def.baseImage)));
        }
        if (def.images != null) {
            for (ImageLayerDef layer : def.images) {
                if (layer != null && layer.file != null && !layer.file.isBlank()) {
                    sb.append("|img=").append(fileFingerprint(resolveImagePath(layer.file)));
                }
            }
            sb.append("|imgsJson=").append(CACHE_GSON.toJson(def.images));
        }
        if (def.texts != null && !def.texts.isEmpty()) {
            sb.append("|textsJson=").append(CACHE_GSON.toJson(def.texts));
        }
        return sha256Hex(sb.toString());
    }

    private String buildScaledImageCacheKey(@Nullable String imageFile, int widthPx, int heightPx, boolean dithering) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("v").append(FRAME_CACHE_VERSION).append("|SCALED|")
                .append(widthPx).append('x').append(heightPx)
                .append("|dither=").append(dithering)
                .append("|img=").append(imageFile != null ? fileFingerprint(resolveImagePath(imageFile)) : "null");
        return sha256Hex(sb.toString());
    }

    private Path resolveImagePath(String fileName) {
        Path p = Path.of(fileName);
        return p.isAbsolute() ? p : imagesDir.resolve(fileName);
    }

    private String computeFontsFingerprint() {
        if (!Files.isDirectory(fontsDir)) {
            return "builtin";
        }
        try (Stream<Path> stream = Files.list(fontsDir)) {
            StringBuilder sb = new StringBuilder();
            stream.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(p -> sb.append(fileFingerprint(p)).append(';'));
            return sb.toString();
        } catch (IOException ex) {
            return "err";
        }
    }

    private static String fileFingerprint(Path path) {
        try {
            if (!Files.isRegularFile(path)) {
                return path.getFileName() + ":missing";
            }
            return path.getFileName() + ":" + Files.size(path) + ":" + Files.getLastModifiedTime(path).toMillis();
        } catch (IOException ex) {
            return path.getFileName() + ":err";
        }
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 16);
        } catch (Exception ex) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private byte @Nullable [] readCachedFrame(String key, int expectedLen) {
        Path file = cacheDir.resolve(key + ".bin");
        try {
            if (Files.isRegularFile(file) && Files.size(file) == expectedLen) {
                return Files.readAllBytes(file);
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private void writeCachedFrame(String key, byte[] data) {
        if (data == null || data.length == 0) {
            return;
        }
        try {
            Files.createDirectories(cacheDir);
            Path target = cacheDir.resolve(key + ".bin");
            Path tmp = cacheDir.resolve(key + ".tmp." + Thread.currentThread().threadId());
            Files.write(tmp, data);
            try {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ignored) {
                Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }

    /**
     * Renders a server player count sub-display (e.g. {@code 12/50}) centered in pixel font.
     */
    public byte[] renderCountSubDisplay(CountSubDisplayDef def, int onlineCount, int maxPlayers, boolean dithering) {
        int w = def.width * BoardGeometry.TILE_SIZE;
        int h = def.height * BoardGeometry.TILE_SIZE;
        BufferedImage canvas = newCanvas(w, h);
        Graphics2D g = beginGraphics(canvas);
        try {
            String formatted = (def.format != null ? def.format : "<white>{online}/{max}</white>")
                    .replace("{online}", Integer.toString(Math.max(0, onlineCount)))
                    .replace("{max}", Integer.toString(Math.max(1, maxPlayers)));
            int scale = Math.max(1, def.fontScale);
            int textH = PixelFontRenderer.lineHeight(scale);
            int y = (h - textH) / 2;
            PixelFontRenderer.drawMiniMessage(g, formatted, 0, y, scale, 0xFFFFFF, def.shadow, "CENTER", w);
        } finally {
            g.dispose();
        }
        return MapPalette.convertImage(canvas, dithering);
    }

    /**
     * Renders one state of the 4-page Kokkikerho interactive leaderboard board (512×512).
     *
     * @param pageIndex       0=MEALS, 1=FASTEST, 2=FASTEST_COOP, 3=WORST
     * @param participating   whether the viewing player is currently joined/queued in Kokkikerho
     * @param buttonHovered   whether the viewing player's crosshair is over the Join/Leave pill button
     * @param hoveredDotIndex hovered page dot index (0..3), or -1 if none
     */
    public byte[] renderKokkikerhoBoard(
            BoardDef def,
            KokkikerhoAchievementManager achievements,
            int pageIndex,
            boolean participating,
            boolean buttonHovered,
            int hoveredDotIndex
    ) {
        return renderKokkikerhoBoard(def, achievements, pageIndex, participating, buttonHovered, hoveredDotIndex, Language.DEFAULT);
    }

    public byte[] renderKokkikerhoBoard(
            BoardDef def,
            KokkikerhoAchievementManager achievements,
            int pageIndex,
            boolean participating,
            boolean buttonHovered,
            int hoveredDotIndex,
            Language lang
    ) {
        Language effectiveLang = lang != null ? lang : Language.DEFAULT;
        int w = def.width * BoardGeometry.TILE_SIZE;
        int h = def.height * BoardGeometry.TILE_SIZE;
        KokkikerhoBoardDef kk = def.kokkikerho != null ? def.kokkikerho : new KokkikerhoBoardDef();
        int safePage = Math.floorMod(pageIndex, KK_PAGE_COUNT);
        LeaderboardCategory category = KK_CATEGORIES[safePage];

        BufferedImage canvas = newCanvas(w, h);
        Graphics2D g = beginGraphics(canvas);
        try {
            // Title: "Kokkikerho" bold 45pt (49,85,59) centered at y=75
            Font titleFont = resolveFont(kk.font, 45, true);
            drawTtfText(g, kk.title, titleFont, KK_TITLE_COLOR, 0, 75, "CENTER", w, true);

            // Subtitle: 30pt (178,190,181) centered at y=150
            Font subFont = resolveFont(kk.font, 30, false);
            String subtitle = effectiveLang == Language.EN ? KK_SUBTITLES_EN[safePage] : KK_SUBTITLES_FI[safePage];
            drawTtfText(g, subtitle, subFont, KK_SUBTITLE_COLOR, 0, 150, "CENTER", w, true);

            // Top 5 rows: rank | name | stat (25pt, RGB 78,140,95, y=190..310 step 30)
            Font rowFont = resolveFont(kk.font, 25, false);
            List<LeaderboardEntry> entries = achievements.getTopEntries(category, 5);
            for (int rank = 1; rank <= 5; rank++) {
                int rowY = 190 + (rank - 1) * 30;
                LeaderboardEntry entry = rank <= entries.size() ? entries.get(rank - 1) : null;
                String name = entry != null ? truncateName(entry.name(), 14) : "-";
                String stat = formatKokkikerhoStat(category, entry, effectiveLang);

                drawTtfText(g, rank + ":", rowFont, KK_ROW_COLOR, 15, rowY, "LEFT", w, true);
                drawTtfText(g, name, rowFont, KK_ROW_COLOR, -266, rowY, "RIGHT", w, true);
                drawTtfText(g, "|", rowFont, KK_ROW_COLOR, 0, rowY, "CENTER", w, true);
                drawTtfText(g, stat, rowFont, KK_ROW_COLOR, 266, rowY, "LEFT", w, true);
            }

            // Glassy Join/Leave pill button (240×54 centered at y=370)
            int btnX = (w - KK_BTN_W) / 2;
            String btnImgFile = participating
                    ? (buttonHovered ? kk.leaveHoverImage : kk.leaveImage)
                    : (buttonHovered ? kk.joinHoverImage : kk.joinImage);
            BufferedImage btnImg = loadScaledImage(btnImgFile, KK_BTN_W, KK_BTN_H);
            if (btnImg != null) {
                g.drawImage(btnImg, btnX, KK_BTN_Y, KK_BTN_W, KK_BTN_H, null);
            } else {
                // Clean programmatic fallback if button texture missing
                g.setColor(participating
                        ? (buttonHovered ? new Color(210, 95, 95) : new Color(175, 72, 72))
                        : (buttonHovered ? new Color(95, 195, 128) : new Color(68, 150, 96)));
                g.fillRoundRect(btnX, KK_BTN_Y, KK_BTN_W, KK_BTN_H, 26, 26);
            }

            String label = participating ? kk.leaveLabel : kk.joinLabel;
            if (effectiveLang == Language.EN) {
                if (participating && ("Poistu".equalsIgnoreCase(label) || "Poistu pelistä".equalsIgnoreCase(label))) {
                    label = "Leave";
                } else if (!participating && ("Liity".equalsIgnoreCase(label) || "Liity mukaan".equalsIgnoreCase(label))) {
                    label = "Join";
                }
            }
            Font btnFont = resolveFont(kk.font, 24, true);
            Color labelColor = buttonHovered ? new Color(255, 250, 224) : Color.WHITE;
            drawCenteredInBox(g, label, btnFont, labelColor, btnX, KK_BTN_Y - 2, KK_BTN_W, KK_BTN_H, true);

            // Clickable page indicator dots centered below the button
            if (kk.showPageDots) {
                drawKokkikerhoPageDots(g, w, safePage, hoveredDotIndex);
            }
        } finally {
            g.dispose();
        }
        return MapPalette.convertImage(canvas, def.dithering);
    }

    private void drawKokkikerhoPageDots(Graphics2D g, int canvasWidth, int activePage, int hoveredDot) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        for (int i = 0; i < KK_PAGE_COUNT; i++) {
            int cx = kokkikerhoDotCenterX(canvasWidth, i);
            int cy = KK_DOTS_Y;
            if (i == activePage) {
                int pw = 20;
                int ph = 8;
                int px = cx - pw / 2;
                int py = cy - ph / 2;
                g.setColor(new Color(22, 42, 30));
                g.fillRoundRect(px + 2, py + 2, pw, ph, ph, ph);
                g.setColor(KK_DOT_ACTIVE);
                g.fillRoundRect(px, py, pw, ph, ph, ph);
                g.setColor(KK_DOT_ACTIVE_CORE);
                g.fillRoundRect(px + 3, py + 2, pw - 6, 3, 3, 3);
            } else {
                boolean hover = (i == hoveredDot);
                int r = hover ? 6 : 4;
                int d = r * 2;
                g.setColor(new Color(24, 38, 28));
                g.fillOval(cx - r + 2, cy - r + 2, d, d);
                g.setColor(hover ? KK_DOT_HOVER : KK_DOT_INACTIVE);
                g.fillOval(cx - r, cy - r, d, d);
            }
        }
    }

    public static int kokkikerhoDotCenterX(int canvasWidth, int dotIndex) {
        int span = (KK_PAGE_COUNT - 1) * KK_DOT_SPACING;
        int firstX = (canvasWidth - span) / 2;
        return firstX + dotIndex * KK_DOT_SPACING;
    }

    public static boolean hitTestKokkikerhoJoinButton(int canvasWidth, int px, int py) {
        int btnX = (canvasWidth - KK_BTN_W) / 2;
        return px >= btnX && px < btnX + KK_BTN_W && py >= KK_BTN_Y && py < KK_BTN_Y + KK_BTN_H;
    }

    public static int hitTestKokkikerhoPageDot(int canvasWidth, int px, int py) {
        if (Math.abs(py - KK_DOTS_Y) > KK_DOT_HIT_HALF) {
            return -1;
        }
        for (int i = 0; i < KK_PAGE_COUNT; i++) {
            int cx = kokkikerhoDotCenterX(canvasWidth, i);
            if (Math.abs(px - cx) <= KK_DOT_HIT_HALF) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Renders a general-purpose {@code INTERACTIVE} board with dynamic placeholder substitution
     * and per-button hover state.
     */
    public byte[] renderInteractiveBoard(
            BoardDef def,
            @Nullable String hoveredButtonId,
            Function<String, String> placeholderResolver
    ) {
        int w = def.width * BoardGeometry.TILE_SIZE;
        int h = def.height * BoardGeometry.TILE_SIZE;
        BufferedImage canvas = newCanvas(w, h);
        Graphics2D g = beginGraphics(canvas);
        try {
            if (def.baseImage != null && !def.baseImage.isBlank()) {
                drawImageScaled(g, loadImage(def.baseImage), 0, 0, w, h);
            }
            if (def.images != null) {
                for (ImageLayerDef layer : def.images) {
                    drawImageLayer(g, layer, w);
                }
            }
            if (def.texts != null) {
                for (TextLayerDef layer : def.texts) {
                    String resolved = placeholderResolver.apply(layer.text != null ? layer.text : "");
                    drawTextLayer(g, layer, resolved, w);
                }
            }
            if (def.buttons != null) {
                for (InteractiveButtonDef btn : def.buttons) {
                    boolean hovered = btn.id != null && btn.id.equals(hoveredButtonId);
                    String imgName = (hovered && btn.hoverImage != null && !btn.hoverImage.isBlank())
                            ? btn.hoverImage
                            : btn.image;
                    if (imgName != null && !imgName.isBlank()) {
                        drawImageScaled(g, loadImage(imgName), btn.x, btn.y, btn.width, btn.height);
                    }
                    if (btn.label != null && !btn.label.isBlank()) {
                        String resolved = placeholderResolver.apply(btn.label);
                        Font font = resolveFont(btn.font, btn.fontSize, btn.bold);
                        Color color = parseHexColor(hovered ? btn.hoverLabelColor : btn.labelColor, Color.WHITE);
                        drawCenteredInBox(g, resolved, font, color, btn.x, btn.y, btn.width, btn.height, true);
                    }
                }
            }
        } finally {
            g.dispose();
        }
        return MapPalette.convertImage(canvas, def.dithering);
    }

    private void drawImageLayer(Graphics2D g, ImageLayerDef layer, int canvasWidth) {
        BufferedImage img = loadImage(layer.file);
        if (img == null) {
            return;
        }
        int drawW = layer.width != null && layer.width > 0 ? layer.width : img.getWidth();
        int drawH = layer.height != null && layer.height > 0 ? layer.height : img.getHeight();
        int drawX = switch (layer.align != null ? layer.align.toUpperCase(Locale.ROOT) : "LEFT") {
            case "CENTER" -> (canvasWidth - drawW) / 2 + layer.x;
            case "RIGHT" -> canvasWidth - drawW + layer.x;
            default -> layer.x;
        };
        drawImageScaled(g, img, drawX, layer.y, drawW, drawH);
    }

    private void drawTextLayer(Graphics2D g, TextLayerDef layer, String text, int canvasWidth) {
        if (text == null || text.isEmpty()) {
            return;
        }
        Color color = parseHexColor(layer.color, Color.WHITE);
        if (layer.pixelFont) {
            PixelFontRenderer.drawMiniMessage(
                    g,
                    text,
                    layer.x,
                    layer.y,
                    layer.fontScale,
                    color.getRGB() & 0xFFFFFF,
                    layer.shadow,
                    layer.align,
                    canvasWidth
            );
            return;
        }
        Font font = resolveFont(layer.font, layer.fontSize, layer.bold);
        drawTtfText(g, text, font, color, layer.x, layer.y, layer.align, canvasWidth, layer.shadow);
    }

    private static void drawTtfText(
            Graphics2D g,
            String text,
            Font font,
            Color color,
            int x,
            int y,
            String align,
            int canvasWidth,
            boolean shadow
    ) {
        if (text == null || text.isEmpty()) return;
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        int textWidth = fm.stringWidth(text);
        int drawX = switch (align != null ? align.toUpperCase(Locale.ROOT) : "LEFT") {
            case "CENTER" -> (canvasWidth - textWidth) / 2 + x;
            case "RIGHT" -> canvasWidth - textWidth + x;
            default -> x;
        };
        // Position y is top-offset (matching InteractiveBoard's top-aligned coordinates)
        int baselineY = y + fm.getAscent();
        if (shadow) {
            int shOff = Math.max(2, font.getSize() / 14);
            g.setColor(new Color(color.getRed() / 4, color.getGreen() / 4, color.getBlue() / 4));
            g.drawString(text, drawX + shOff, baselineY + shOff);
        }
        g.setColor(color);
        g.drawString(text, drawX, baselineY);
    }

    private static void drawCenteredInBox(
            Graphics2D g,
            String text,
            Font font,
            Color color,
            int boxX,
            int boxY,
            int boxW,
            int boxH,
            boolean shadow
    ) {
        if (text == null || text.isEmpty()) return;
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        int textW = fm.stringWidth(text);
        int drawX = boxX + (boxW - textW) / 2;
        int baselineY = boxY + (boxH - fm.getHeight()) / 2 + fm.getAscent();
        if (shadow) {
            int shOff = Math.max(2, font.getSize() / 12);
            g.setColor(new Color(color.getRed() / 4, color.getGreen() / 4, color.getBlue() / 4));
            g.drawString(text, drawX + shOff, baselineY + shOff);
        }
        g.setColor(color);
        g.drawString(text, drawX, baselineY);
    }

    private static void drawImageScaled(Graphics2D g, @Nullable BufferedImage img, int x, int y, int w, int h) {
        if (img == null || w <= 0 || h <= 0) return;
        if (img.getWidth() == w && img.getHeight() == h) {
            g.drawImage(img, x, y, null);
            return;
        }
        if (w < img.getWidth() || h < img.getHeight()) {
            // Premultiplied-alpha area-averaging downscaler: zero bicubic ringing halos around sharp text/edges
            // and zero dark-fringe bleeding along transparent borders.
            g.drawImage(downscaleAreaPremultiplied(img, w, h), x, y, null);
        } else {
            g.drawImage(img, x, y, w, h, null);
        }
    }

    private static BufferedImage downscaleAreaPremultiplied(BufferedImage src, int dstW, int dstH) {
        int srcW = src.getWidth();
        int srcH = src.getHeight();
        int[] srcPixels = src.getRGB(0, 0, srcW, srcH, null, 0, srcW);
        BufferedImage dst = new BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_ARGB);
        int[] dstPixels = new int[dstW * dstH];

        double scaleX = (double) srcW / dstW;
        double scaleY = (double) srcH / dstH;

        for (int dy = 0; dy < dstH; dy++) {
            double sy0 = dy * scaleY;
            double sy1 = (dy + 1) * scaleY;
            int iy0 = (int) Math.floor(sy0);
            int iy1 = Math.min(srcH - 1, (int) Math.ceil(sy1) - 1);

            for (int dx = 0; dx < dstW; dx++) {
                double sx0 = dx * scaleX;
                double sx1 = (dx + 1) * scaleX;
                int ix0 = (int) Math.floor(sx0);
                int ix1 = Math.min(srcW - 1, (int) Math.ceil(sx1) - 1);

                double sumW = 0.0;
                double sumA = 0.0;
                double sumR = 0.0;
                double sumG = 0.0;
                double sumB = 0.0;

                for (int sy = iy0; sy <= iy1; sy++) {
                    double wy = Math.min(sy + 1.0, sy1) - Math.max(sy, sy0);
                    if (wy <= 0.0) continue;
                    int rowOffset = sy * srcW;
                    for (int sx = ix0; sx <= ix1; sx++) {
                        double wx = Math.min(sx + 1.0, sx1) - Math.max(sx, sx0);
                        if (wx <= 0.0) continue;
                        double weight = wx * wy;
                        int argb = srcPixels[rowOffset + sx];
                        int a = (argb >>> 24) & 0xFF;
                        sumW += weight;
                        if (a > 0) {
                            double wa = weight * (a / 255.0);
                            sumA += wa;
                            sumR += wa * ((argb >>> 16) & 0xFF);
                            sumG += wa * ((argb >>> 8) & 0xFF);
                            sumB += wa * (argb & 0xFF);
                        }
                    }
                }

                if (sumW > 0.0 && sumA > 1.0e-6) {
                    int outA = Math.min(255, (int) Math.round((sumA / sumW) * 255.0));
                    int outR = Math.min(255, (int) Math.round(sumR / sumA));
                    int outG = Math.min(255, (int) Math.round(sumG / sumA));
                    int outB = Math.min(255, (int) Math.round(sumB / sumA));
                    dstPixels[dy * dstW + dx] = (outA << 24) | (outR << 16) | (outG << 8) | outB;
                }
            }
        }

        dst.setRGB(0, 0, dstW, dstH, dstPixels, 0, dstW);
        return dst;
    }

    private static BufferedImage newCanvas(int width, int height) {
        return new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
    }

    private static Graphics2D beginGraphics(BufferedImage canvas) {
        Graphics2D g = canvas.createGraphics();
        // Bilinear for upscaling (downscaling uses ring-free area averaging); crisp text edges prevent dark halos
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_OFF);
        return g;
    }

    private static String formatKokkikerhoStat(LeaderboardCategory category, @Nullable LeaderboardEntry entry, Language lang) {
        if (entry == null) {
            return "-";
        }
        return switch (category) {
            case MEALS -> entry.value() + AulaLang.pick(lang, " annosta", " meals");
            case FASTEST, FASTEST_COOP -> KokkikerhoAchievementManager.formatDurationTicks(entry.value());
            case WORST -> entry.value() + AulaLang.pick(lang, " epäonnistunutta", " failed");
        };
    }

    private static String truncateName(String name, int maxLen) {
        if (name == null || name.isBlank()) return "-";
        return name.length() <= maxLen ? name : name.substring(0, maxLen - 1) + "…";
    }

    public static Color parseHexColor(@Nullable String hex, Color fallback) {
        if (hex == null || hex.isBlank()) return fallback;
        String s = hex.trim();
        if (s.startsWith("#")) s = s.substring(1);
        try {
            if (s.length() == 6) {
                int rgb = Integer.parseInt(s, 16);
                return new Color((rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF);
            }
        } catch (NumberFormatException ignored) {
        }
        return fallback;
    }
}
