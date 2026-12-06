package net.gahvila.aula.boards;

import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Clean-room video &amp; animated-GIF playback engine for map boards.
 *
 * <ul>
 *   <li><b>GIF:</b> Decoded natively via Java {@link ImageIO} (no external binary required).</li>
 *   <li><b>MP4 / WebM / MKV / MOV / AVI / streams:</b> Decoded via FFmpeg ({@code ffmpegPath}) piping raw
 *       {@code rgb24} frames scaled to the exact board pixel resolution, paced to the configured FPS, and
 *       converted directly to Minecraft map bytes via {@link MapPalette#convertRgb24}.</li>
 * </ul>
 *
 * <p>Automatically suspends decoding when zero players are viewing the board (when {@code pauseWhenUnviewed}
 * is enabled) and guarantees clean subprocess teardown on stop/reload/shutdown.</p>
 */
public final class VideoBoardPlayer {

    private static final Logger LOGGER = LoggerFactory.getLogger(VideoBoardPlayer.class);

    private final String boardId;
    private final Path videosDir;
    private final Path imagesDir;
    private final String ffmpegPath;
    private final int widthPx;
    private final int heightPx;
    private final boolean dithering;
    private final String scaleMode;
    private final boolean pauseWhenUnviewed;
    private final Consumer<byte[]> frameConsumer;

    private volatile String sourceSpec;
    private volatile int fps;
    private volatile boolean loop;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean userPaused = false;
    private volatile boolean hasViewers = false;
    private volatile @Nullable Process activeProcess;
    private volatile @Nullable Thread workerThread;
    private volatile @Nullable String lastError;

    public VideoBoardPlayer(
            String boardId,
            Path boardsDir,
            String ffmpegPath,
            int widthPx,
            int heightPx,
            boolean dithering,
            String scaleMode,
            boolean pauseWhenUnviewed,
            String sourceSpec,
            int fps,
            boolean loop,
            Consumer<byte[]> frameConsumer
    ) {
        this.boardId = boardId;
        this.videosDir = boardsDir.resolve("videos");
        this.imagesDir = boardsDir.resolve("images");
        this.ffmpegPath = (ffmpegPath != null && !ffmpegPath.isBlank()) ? ffmpegPath : "ffmpeg";
        this.widthPx = widthPx;
        this.heightPx = heightPx;
        this.dithering = dithering;
        this.scaleMode = scaleMode != null ? scaleMode.toUpperCase(Locale.ROOT) : "CONTAIN";
        this.pauseWhenUnviewed = pauseWhenUnviewed;
        this.sourceSpec = sourceSpec != null ? sourceSpec : "";
        this.fps = Math.max(1, Math.min(30, fps));
        this.loop = loop;
        this.frameConsumer = frameConsumer;
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isPaused() {
        return userPaused;
    }

    public String getSourceSpec() {
        return sourceSpec;
    }

    public int getFps() {
        return fps;
    }

    public boolean isLoop() {
        return loop;
    }

    public @Nullable String getLastError() {
        return lastError;
    }

    public synchronized void start() {
        if (sourceSpec == null || sourceSpec.isBlank()) {
            return;
        }
        stop();
        lastError = null;
        userPaused = false;
        running.set(true);
        Thread t = new Thread(this::playbackLoop, "Aula-BoardVideo-" + boardId);
        t.setDaemon(true);
        workerThread = t;
        t.start();
    }

    public synchronized void play(String newSource, int newFps, boolean newLoop) {
        this.sourceSpec = newSource != null ? newSource.trim() : "";
        this.fps = Math.max(1, Math.min(30, newFps));
        this.loop = newLoop;
        start();
    }

    public void pause() {
        userPaused = true;
    }

    public void resume() {
        userPaused = false;
        if (!running.get() && sourceSpec != null && !sourceSpec.isBlank()) {
            start();
        }
    }

    public void setHasViewers(boolean viewersPresent) {
        this.hasViewers = viewersPresent;
    }

    public synchronized void stop() {
        running.set(false);
        Process p = activeProcess;
        activeProcess = null;
        if (p != null) {
            p.destroyForcibly();
        }
        Thread t = workerThread;
        workerThread = null;
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void playbackLoop() {
        String resolved = resolveSource(sourceSpec);
        if (resolved == null) {
            lastError = "Video file not found: " + sourceSpec;
            LOGGER.warn("[Boards:{}] {}", boardId, lastError);
            running.set(false);
            return;
        }

        if (resolved.toLowerCase(Locale.ROOT).endsWith(".gif") && !isUrl(resolved)) {
            runGifPlayback(Path.of(resolved));
        } else {
            runFfmpegPlayback(resolved);
        }
    }

    private @Nullable String resolveSource(String spec) {
        if (spec == null || spec.isBlank()) return null;
        if (isUrl(spec)) return spec;
        Path direct = Path.of(spec);
        if (direct.isAbsolute() && Files.isRegularFile(direct)) {
            return direct.toAbsolutePath().toString();
        }
        Path inVideos = videosDir.resolve(spec);
        if (Files.isRegularFile(inVideos)) {
            return inVideos.toAbsolutePath().toString();
        }
        Path inImages = imagesDir.resolve(spec);
        if (Files.isRegularFile(inImages)) {
            return inImages.toAbsolutePath().toString();
        }
        return null;
    }

    private static boolean isUrl(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("rtsp://");
    }

    // --- Native Animated GIF Playback (no FFmpeg needed) ---

    private record GifFrame(byte[] mapBytes, int delayMs) {
    }

    private void runGifPlayback(Path gifPath) {
        List<GifFrame> frames = decodeGifFrames(gifPath);
        if (frames.isEmpty()) {
            lastError = "GIF has no decodable frames: " + gifPath;
            LOGGER.warn("[Boards:{}] {}", boardId, lastError);
            running.set(false);
            return;
        }
        LOGGER.info("[Boards:{}] Playing GIF {} ({} frames, {}x{}, loop={})",
                boardId, gifPath.getFileName(), frames.size(), widthPx, heightPx, loop);

        try {
            do {
                for (GifFrame frame : frames) {
                    while (running.get() && (userPaused || (pauseWhenUnviewed && !hasViewers))) {
                        Thread.sleep(100);
                    }
                    if (!running.get()) return;
                    frameConsumer.accept(frame.mapBytes());
                    Thread.sleep(Math.max(20, frame.delayMs()));
                }
            } while (running.get() && loop);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } finally {
            running.set(false);
        }
    }

    private List<GifFrame> decodeGifFrames(Path gifPath) {
        List<GifFrame> result = new ArrayList<>();
        try (ImageInputStream iis = ImageIO.createImageInputStream(gifPath.toFile())) {
            Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName("gif");
            if (!readers.hasNext()) return result;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, false);
                int count = reader.getNumImages(true);
                if (count <= 0) return result;

                BufferedImage first = reader.read(0);
                int srcW = first.getWidth();
                int srcH = first.getHeight();
                BufferedImage composed = new BufferedImage(srcW, srcH, BufferedImage.TYPE_INT_ARGB);
                BufferedImage scaled = new BufferedImage(widthPx, heightPx, BufferedImage.TYPE_INT_ARGB);

                for (int i = 0; i < count; i++) {
                    BufferedImage raw = (i == 0) ? first : reader.read(i);
                    int delayMs = 100;
                    int offX = 0;
                    int offY = 0;
                    String disposal = "none";
                    IIOMetadata meta = reader.getImageMetadata(i);
                    if (meta != null) {
                        Node tree = meta.getAsTree("javax_imageio_gif_image_1.0");
                        for (Node child = tree.getFirstChild(); child != null; child = child.getNextSibling()) {
                            String name = child.getNodeName();
                            if ("GraphicControlExtension".equals(name)) {
                                NamedNodeMap attrs = child.getAttributes();
                                Node delayNode = attrs.getNamedItem("delayTime");
                                if (delayNode != null) {
                                    int cs = Integer.parseInt(delayNode.getNodeValue());
                                    if (cs > 0) delayMs = cs * 10;
                                }
                                Node dispNode = attrs.getNamedItem("disposalMethod");
                                if (dispNode != null) disposal = dispNode.getNodeValue();
                            } else if ("ImageDescriptor".equals(name) && child instanceof IIOMetadataNode desc) {
                                offX = parseIntAttr(desc, "imageLeftPosition");
                                offY = parseIntAttr(desc, "imageTopPosition");
                            }
                        }
                    }

                    Graphics2D cg = composed.createGraphics();
                    cg.drawImage(raw, offX, offY, null);
                    cg.dispose();

                    Graphics2D sg = scaled.createGraphics();
                    sg.setComposite(AlphaComposite.Src);
                    sg.setColor(new Color(0, 0, 0, 0));
                    sg.fillRect(0, 0, widthPx, heightPx);
                    drawFitted(sg, composed, widthPx, heightPx, scaleMode);
                    sg.dispose();

                    result.add(new GifFrame(MapPalette.convertImage(scaled, dithering), delayMs));

                    if ("restoreToBackgroundColor".equals(disposal)) {
                        Graphics2D clr = composed.createGraphics();
                        clr.setComposite(AlphaComposite.Clear);
                        clr.fillRect(offX, offY, raw.getWidth(), raw.getHeight());
                        clr.dispose();
                    }
                }
            } finally {
                reader.dispose();
            }
        } catch (Exception ex) {
            LOGGER.warn("[Boards:{}] Failed decoding GIF {}: {}", boardId, gifPath, ex.getMessage());
        }
        return result;
    }

    private static int parseIntAttr(IIOMetadataNode node, String attr) {
        String val = node.getAttribute(attr);
        if (val == null || val.isBlank()) return 0;
        try {
            return Integer.parseInt(val);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static void drawFitted(Graphics2D g, BufferedImage src, int dstW, int dstH, String mode) {
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        if ("STRETCH".equals(mode)) {
            g.drawImage(src, 0, 0, dstW, dstH, null);
            return;
        }
        double sx = (double) dstW / src.getWidth();
        double sy = (double) dstH / src.getHeight();
        double scale = "COVER".equals(mode) ? Math.max(sx, sy) : Math.min(sx, sy);
        int drawW = Math.max(1, (int) Math.round(src.getWidth() * scale));
        int drawH = Math.max(1, (int) Math.round(src.getHeight() * scale));
        int x = (dstW - drawW) / 2;
        int y = (dstH - drawH) / 2;
        g.drawImage(src, x, y, drawW, drawH, null);
    }

    // --- FFmpeg Streaming Video Playback (MP4, WebM, MKV, MOV, AVI, streams) ---

    private void runFfmpegPlayback(String source) {
        String filter = buildScaleFilter(widthPx, heightPx, fps, scaleMode);
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegPath);
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        if (loop && !isUrl(source)) {
            cmd.add("-stream_loop");
            cmd.add("-1");
        }
        cmd.add("-i");
        cmd.add(source);
        cmd.add("-vf");
        cmd.add(filter);
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");
        cmd.add("-f");
        cmd.add("rawvideo");
        cmd.add("-pix_fmt");
        cmd.add("rgb24");
        cmd.add("pipe:1");

        // Wait if nobody is viewing yet before even spawning ffmpeg
        try {
            while (running.get() && (userPaused || (pauseWhenUnviewed && !hasViewers))) {
                Thread.sleep(150);
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
            running.set(false);
            return;
        }
        if (!running.get()) return;

        Process proc;
        try {
            proc = new ProcessBuilder(cmd).start();
            activeProcess = proc;
        } catch (IOException ex) {
            lastError = "Failed launching FFmpeg ('" + ffmpegPath + "'): " + ex.getMessage();
            LOGGER.error("[Boards:{}] {} (install ffmpeg or configure 'ffmpegPath' in boards.json)", boardId, lastError);
            running.set(false);
            return;
        }

        // Drain stderr asynchronously so ffmpeg never blocks on a full error buffer
        StringBuilder stderrBuf = new StringBuilder();
        Thread errReader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (stderrBuf.length() < 1024) {
                        if (!stderrBuf.isEmpty()) stderrBuf.append(" | ");
                        stderrBuf.append(line);
                    }
                }
            } catch (IOException ignored) {
            }
        }, "Aula-FFmpegErr-" + boardId);
        errReader.setDaemon(true);
        errReader.start();

        LOGGER.info("[Boards:{}] Streaming video '{}' ({}x{} @ {}fps, scale={}, loop={})",
                boardId, source, widthPx, heightPx, fps, scaleMode, loop);

        int frameBytes = widthPx * heightPx * 3;
        byte[] rgbBuf = new byte[frameBytes];
        byte[] mapBuf = new byte[widthPx * heightPx];
        long frameIntervalNs = 1_000_000_000L / fps;
        long nextFrameAtNs = System.nanoTime();

        try (InputStream in = proc.getInputStream()) {
            while (running.get()) {
                if (userPaused || (pauseWhenUnviewed && !hasViewers)) {
                    Thread.sleep(100);
                    nextFrameAtNs = System.nanoTime();
                    continue;
                }

                if (!readFully(in, rgbBuf, frameBytes)) {
                    break;
                }

                MapPalette.convertRgb24(rgbBuf, widthPx, heightPx, dithering, mapBuf);
                frameConsumer.accept(mapBuf.clone());

                nextFrameAtNs += frameIntervalNs;
                long sleepNs = nextFrameAtNs - System.nanoTime();
                if (sleepNs > 1_000_000L) {
                    Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
                } else if (sleepNs < -frameIntervalNs * 4) {
                    // Resync clock if decoder fell behind temporarily
                    nextFrameAtNs = System.nanoTime();
                }
            }
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        } catch (IOException ex) {
            if (running.get()) {
                lastError = "Video stream read error: " + ex.getMessage();
                LOGGER.warn("[Boards:{}] {}", boardId, lastError);
            }
        } finally {
            activeProcess = null;
            proc.destroyForcibly();
            try {
                errReader.join(300);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (running.get() && !stderrBuf.isEmpty()) {
                lastError = "FFmpeg error: " + stderrBuf;
                LOGGER.warn("[Boards:{}] {}", boardId, lastError);
            }
            running.set(false);
        }
    }

    public static String buildScaleFilter(int widthPx, int heightPx, int fps, String scaleMode) {
        return switch (scaleMode) {
            case "STRETCH" -> String.format(Locale.ROOT,
                    "scale=%d:%d:flags=bilinear,fps=%d", widthPx, heightPx, fps);
            case "COVER" -> String.format(Locale.ROOT,
                    "scale=%d:%d:force_original_aspect_ratio=increase:flags=bilinear,crop=%d:%d,fps=%d",
                    widthPx, heightPx, widthPx, heightPx, fps);
            default -> String.format(Locale.ROOT,
                    "scale=%d:%d:force_original_aspect_ratio=decrease:flags=bilinear,pad=%d:%d:(ow-iw)/2:(oh-ih)/2:black,fps=%d",
                    widthPx, heightPx, widthPx, heightPx, fps);
        };
    }

    private static boolean readFully(InputStream in, byte[] buf, int length) throws IOException {
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n < 0) {
                return false;
            }
            offset += n;
        }
        return true;
    }
}
