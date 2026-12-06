package net.gahvila.aula.boards;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * Clean-room Minecraft 26.3 map color palette encoder.
 *
 * <p>Maps 24-bit sRGB / ARGB pixels to Minecraft's official 62-base-color × 4-shade map palette
 * (indices {@code 4..247}, with {@code 0} reserved for full map transparency) using exact
 * <b>CIEDE2000</b> perceptual color matching backed by a lock-free 262k-slot 24-bit cache for
 * static/UI boards, a lazily built 64×64×64 CIEDE2000 LUT for real-time video streams, optional
 * Floyd-Steinberg dithering, and programmatic 2×2-block 4×4 Bayer ordered-dither dissolves.</p>
 */
public final class MapPalette {

    public static final byte TRANSPARENT = 0;

    // Official Minecraft 1.17–26.3 base map colors (index 0 = NONE/transparent, 1..61 = opaque colors)
    private static final int[] BASE_COLORS = {
            0x000000, // 0: NONE (transparent)
            0x7FB238, // 1: GRASS
            0xF7E9A3, // 2: SAND
            0xC7C7C7, // 3: WOOL
            0xFF0000, // 4: FIRE
            0xA0A0FF, // 5: ICE
            0xA7A7A7, // 6: METAL
            0x007C00, // 7: PLANT
            0xFFFFFF, // 8: SNOW
            0xA4A8B8, // 9: CLAY
            0x976D4D, // 10: DIRT
            0x707070, // 11: STONE
            0x4040FF, // 12: WATER
            0x8F7748, // 13: WOOD
            0xFFFCF5, // 14: QUARTZ
            0xD87F33, // 15: COLOR_ORANGE
            0xB24CD8, // 16: COLOR_MAGENTA
            0x6699D8, // 17: COLOR_LIGHT_BLUE
            0xE5E533, // 18: COLOR_YELLOW
            0x7FCC19, // 19: COLOR_LIGHT_GREEN
            0xF27FA5, // 20: COLOR_PINK
            0x4C4C4C, // 21: COLOR_GRAY
            0x999999, // 22: COLOR_LIGHT_GRAY
            0x4C7F99, // 23: COLOR_CYAN
            0x7F3FB2, // 24: COLOR_PURPLE
            0x334CB2, // 25: COLOR_BLUE
            0x664C33, // 26: COLOR_BROWN
            0x667F33, // 27: COLOR_GREEN
            0x993333, // 28: COLOR_RED
            0x191919, // 29: COLOR_BLACK
            0xFAEE4D, // 30: GOLD
            0x5CDBD5, // 31: DIAMOND
            0x4A80FF, // 32: LAPIS
            0x00D93A, // 33: EMERALD
            0x815631, // 34: PODZOL
            0x700200, // 35: NETHER
            0xD1B1A1, // 36: TERRACOTTA_WHITE
            0x9F5224, // 37: TERRACOTTA_ORANGE
            0x95576C, // 38: TERRACOTTA_MAGENTA
            0x706C8A, // 39: TERRACOTTA_LIGHT_BLUE
            0xBA8524, // 40: TERRACOTTA_YELLOW
            0x677535, // 41: TERRACOTTA_LIGHT_GREEN
            0xA04D4E, // 42: TERRACOTTA_PINK
            0x392923, // 43: TERRACOTTA_GRAY
            0x876B62, // 44: TERRACOTTA_LIGHT_GRAY
            0x575C5C, // 45: TERRACOTTA_CYAN
            0x7A4958, // 46: TERRACOTTA_PURPLE
            0x4C3E5C, // 47: TERRACOTTA_BLUE
            0x4C3223, // 48: TERRACOTTA_BROWN
            0x4C522A, // 49: TERRACOTTA_GREEN
            0x8E3C2E, // 50: TERRACOTTA_RED
            0x251610, // 51: TERRACOTTA_BLACK
            0xBD3031, // 52: CRIMSON_NYLIUM
            0x943F61, // 53: CRIMSON_STEM
            0x5C191D, // 54: CRIMSON_HYPHAE
            0x167E86, // 55: WARPED_NYLIUM
            0x3A8E8C, // 56: WARPED_STEM
            0x562C3E, // 57: WARPED_HYPHAE
            0x14B485, // 58: WARPED_WART_BLOCK
            0x646464, // 59: DEEPSLATE
            0xD8AF93, // 60: RAW_IRON
            0x7FA796  // 61: GLOW_LICHEN
    };

    private static final int[] SHADE_MULTIPLIERS = {180, 220, 255, 135};

    private static final int PALETTE_SIZE = BASE_COLORS.length * 4; // 248 (4..247 opaque)
    private static final int[] PALETTE_R = new int[PALETTE_SIZE];
    private static final int[] PALETTE_G = new int[PALETTE_SIZE];
    private static final int[] PALETTE_B = new int[PALETTE_SIZE];

    // Precomputed sRGB->linear table + CIELAB coordinates for all 248 palette entries
    private static final double[] SRGB_TO_LIN = new double[256];
    private static final double[] PALETTE_L = new double[PALETTE_SIZE];
    private static final double[] PALETTE_A = new double[PALETTE_SIZE];
    private static final double[] PALETTE_B_LAB = new double[PALETTE_SIZE];
    private static final double[] PALETTE_C = new double[PALETTE_SIZE];

    // 262,144-slot lock-free exact 24-bit sRGB cache: each int packs (rgb24 << 8) | (paletteByte & 0xFF).
    // Valid opaque palette bytes are 4..247 (never 0), so 0 = empty and single int read/write is race-free.
    private static final int EXACT_CACHE_MASK = (1 << 18) - 1;
    private static final int[] EXACT_CACHE = new int[EXACT_CACHE_MASK + 1];

    // Lazily initialized 6-bit CIEDE2000 LUT (262,144 entries) for real-time video streams (convertRgb24)
    private static volatile byte[] videoLut;

    private static final double POW_25_7 = 6103515625.0; // 25^7
    private static final double RAD_TO_DEG = 180.0 / Math.PI;
    private static final double DEG_TO_RAD = Math.PI / 180.0;

    static {
        for (int i = 0; i < 256; i++) {
            double v = i / 255.0;
            SRGB_TO_LIN[i] = v <= 0.04045 ? (v / 12.92) : Math.pow((v + 0.055) / 1.055, 2.4);
        }

        for (int baseIdx = 1; baseIdx < BASE_COLORS.length; baseIdx++) {
            int rgb = BASE_COLORS[baseIdx];
            int br = (rgb >> 16) & 0xFF;
            int bg = (rgb >> 8) & 0xFF;
            int bb = rgb & 0xFF;
            for (int shade = 0; shade < 4; shade++) {
                int mul = SHADE_MULTIPLIERS[shade];
                int idx = baseIdx * 4 + shade;
                int r = (br * mul) / 255;
                int g = (bg * mul) / 255;
                int b = (bb * mul) / 255;
                PALETTE_R[idx] = r;
                PALETTE_G[idx] = g;
                PALETTE_B[idx] = b;

                double lr = SRGB_TO_LIN[r];
                double lg = SRGB_TO_LIN[g];
                double lb = SRGB_TO_LIN[b];
                double x = (0.4124564 * lr + 0.3575761 * lg + 0.1804375 * lb) / 0.95047;
                double y = 0.2126729 * lr + 0.7151522 * lg + 0.0721750 * lb;
                double z = (0.0193339 * lr + 0.1191920 * lg + 0.9503041 * lb) / 1.08883;
                double fx = labF(x);
                double fy = labF(y);
                double fz = labF(z);
                double L = 116.0 * fy - 16.0;
                double A = 500.0 * (fx - fy);
                double B = 200.0 * (fy - fz);
                PALETTE_L[idx] = L;
                PALETTE_A[idx] = A;
                PALETTE_B_LAB[idx] = B;
                PALETTE_C[idx] = Math.hypot(A, B);
            }
        }
    }

    private MapPalette() {
    }

    private static double labF(double t) {
        return t > 0.008856 ? Math.cbrt(t) : (7.787 * t + 16.0 / 116.0);
    }

    private static byte[] getOrBuildVideoLut() {
        byte[] lut = videoLut;
        if (lut != null) {
            return lut;
        }
        synchronized (MapPalette.class) {
            lut = videoLut;
            if (lut != null) {
                return lut;
            }
            byte[] built = new byte[64 * 64 * 64];
            // Safe to parallelize here (runs lazily outside <clinit>, never deadlocks class init)
            IntStream.range(0, 64).parallel().forEach(r6 -> {
                int r = (r6 * 255 + 31) / 63;
                for (int g6 = 0; g6 < 64; g6++) {
                    int g = (g6 * 255 + 31) / 63;
                    int rowOffset = (r6 << 12) | (g6 << 6);
                    for (int b6 = 0; b6 < 64; b6++) {
                        int b = (b6 * 255 + 31) / 63;
                        built[rowOffset | b6] = findNearestExact(r, g, b);
                    }
                }
            });
            videoLut = built;
            return built;
        }
    }

    /**
     * Exact 24-bit CIEDE2000 perceptual map palette match (lock-free cached, zero quantization error).
     */
    public static byte matchRgb(int r, int g, int b) {
        int cr = clamp255(r);
        int cg = clamp255(g);
        int cb = clamp255(b);
        return matchRgb24((cr << 16) | (cg << 8) | cb, cr, cg, cb);
    }

    private static byte matchRgb24(int rgb24, int r, int g, int b) {
        int slot = ((rgb24 * 0x9E3779B1) >>> 14) & EXACT_CACHE_MASK;
        int packed = EXACT_CACHE[slot];
        if (packed != 0 && (packed >>> 8) == rgb24) {
            return (byte) packed;
        }
        byte color = findNearestExact(r, g, b);
        EXACT_CACHE[slot] = (rgb24 << 8) | (color & 0xFF);
        return color;
    }

    /**
     * Exact CIEDE2000 perceptual nearest map palette color.
     */
    public static byte findNearestExact(int r, int g, int b) {
        double lr = SRGB_TO_LIN[clamp255(r)];
        double lg = SRGB_TO_LIN[clamp255(g)];
        double lb = SRGB_TO_LIN[clamp255(b)];
        double x = (0.4124564 * lr + 0.3575761 * lg + 0.1804375 * lb) / 0.95047;
        double y = 0.2126729 * lr + 0.7151522 * lg + 0.0721750 * lb;
        double z = (0.0193339 * lr + 0.1191920 * lg + 0.9503041 * lb) / 1.08883;
        double fx = labF(x);
        double fy = labF(y);
        double fz = labF(z);
        double L1 = 116.0 * fy - 16.0;
        double a1 = 500.0 * (fx - fy);
        double b1 = 200.0 * (fy - fz);
        double C1 = Math.hypot(a1, b1);

        int bestIdx = 4;
        double bestDist = Double.MAX_VALUE;
        for (int i = 4; i < PALETTE_SIZE; i++) {
            // Exact CIEDE2000 lower bound: Sl <= 1.75 and chroma+hue quadratic form >= 0, so ΔE00² >= dL² / 3.0625
            double dL = PALETTE_L[i] - L1;
            if (dL * dL > bestDist * 3.0625) {
                continue;
            }
            double dist = ciede2000Sq(L1, a1, b1, C1, PALETTE_L[i], PALETTE_A[i], PALETTE_B_LAB[i], PALETTE_C[i]);
            if (dist < bestDist) {
                bestDist = dist;
                bestIdx = i;
            }
        }
        return (byte) bestIdx;
    }

    private static double ciede2000Sq(
            double L1, double a1, double b1, double C1,
            double L2, double a2, double b2, double C2
    ) {
        double avgLp = 0.5 * (L1 + L2);
        double avgC = 0.5 * (C1 + C2);
        double avgC2 = avgC * avgC;
        double avgC7 = avgC2 * avgC2 * avgC2 * avgC;
        double G = 0.5 * (1.0 - Math.sqrt(avgC7 / (avgC7 + POW_25_7)));

        double a1p = a1 * (1.0 + G);
        double a2p = a2 * (1.0 + G);
        double C1p = Math.hypot(a1p, b1);
        double C2p = Math.hypot(a2p, b2);
        double avgCp = 0.5 * (C1p + C2p);

        double h1p = (C1p == 0.0) ? 0.0 : Math.atan2(b1, a1p) * RAD_TO_DEG;
        if (h1p < 0.0) h1p += 360.0;
        double h2p = (C2p == 0.0) ? 0.0 : Math.atan2(b2, a2p) * RAD_TO_DEG;
        if (h2p < 0.0) h2p += 360.0;

        double dLp = L2 - L1;
        double dCp = C2p - C1p;
        double dhp;
        double c12 = C1p * C2p;
        if (c12 == 0.0) {
            dhp = 0.0;
        } else {
            double diff = h2p - h1p;
            if (diff > 180.0) dhp = diff - 360.0;
            else if (diff < -180.0) dhp = diff + 360.0;
            else dhp = diff;
        }
        double dHp = 2.0 * Math.sqrt(c12) * Math.sin((dhp * 0.5) * DEG_TO_RAD);

        double avgHp;
        if (c12 == 0.0) {
            avgHp = h1p + h2p;
        } else if (Math.abs(h1p - h2p) <= 180.0) {
            avgHp = 0.5 * (h1p + h2p);
        } else if (h1p + h2p < 360.0) {
            avgHp = 0.5 * (h1p + h2p + 360.0);
        } else {
            avgHp = 0.5 * (h1p + h2p - 360.0);
        }

        double T = 1.0
                - 0.17 * Math.cos((avgHp - 30.0) * DEG_TO_RAD)
                + 0.24 * Math.cos((2.0 * avgHp) * DEG_TO_RAD)
                + 0.32 * Math.cos((3.0 * avgHp + 6.0) * DEG_TO_RAD)
                - 0.20 * Math.cos((4.0 * avgHp - 63.0) * DEG_TO_RAD);

        double dThetaArg = (avgHp - 275.0) / 25.0;
        double dTheta = 30.0 * Math.exp(-(dThetaArg * dThetaArg));
        double avgCp2 = avgCp * avgCp;
        double avgCp7 = avgCp2 * avgCp2 * avgCp2 * avgCp;
        double Rc = 2.0 * Math.sqrt(avgCp7 / (avgCp7 + POW_25_7));
        double lp50 = avgLp - 50.0;
        double lp50Sq = lp50 * lp50;
        double Sl = 1.0 + (0.015 * lp50Sq) / Math.sqrt(20.0 + lp50Sq);
        double Sc = 1.0 + 0.045 * avgCp;
        double Sh = 1.0 + 0.015 * avgCp * T;
        double Rt = -Math.sin((2.0 * dTheta) * DEG_TO_RAD) * Rc;

        double tL = dLp / Sl;
        double tC = dCp / Sc;
        double tH = dHp / Sh;
        return tL * tL + tC * tC + tH * tH + Rt * tC * tH;
    }

    private static int to6Bit(int c) {
        return (c * 63 + 127) / 255;
    }

    public static int paletteRed(byte color) {
        return PALETTE_R[color & 0xFF];
    }

    public static int paletteGreen(byte color) {
        return PALETTE_G[color & 0xFF];
    }

    public static int paletteBlue(byte color) {
        return PALETTE_B[color & 0xFF];
    }

    /**
     * Encodes an ARGB {@link BufferedImage} into a linear row-major {@code width * height} map byte array.
     * Pixels with {@code alpha < 128} become {@link #TRANSPARENT} ({@code 0}).
     */
    public static byte[] convertImage(BufferedImage image, boolean dither) {
        int width = image.getWidth();
        int height = image.getHeight();
        int[] argb;
        if (image.getType() == BufferedImage.TYPE_INT_ARGB
                && image.getRaster().getDataBuffer() instanceof DataBufferInt dbi) {
            argb = dbi.getData();
        } else {
            argb = image.getRGB(0, 0, width, height, null, 0, width);
        }
        byte[] out = new byte[width * height];
        if (!dither) {
            for (int i = 0; i < argb.length; i++) {
                int px = argb[i];
                if (((px >>> 24) & 0xFF) < 128) {
                    out[i] = TRANSPARENT;
                } else {
                    int rgb24 = px & 0xFFFFFF;
                    out[i] = matchRgb24(rgb24, (rgb24 >>> 16) & 0xFF, (rgb24 >>> 8) & 0xFF, rgb24 & 0xFF);
                }
            }
            return out;
        }
        return convertArgbDithered(argb, width, height, out);
    }

    /**
     * Encodes a packed {@code rgb24} buffer (3 bytes per pixel: R, G, B; e.g. streamed from FFmpeg)
     * directly into {@code out} without allocating a {@link BufferedImage}.
     */
    public static void convertRgb24(byte[] rgb24, int width, int height, boolean dither, byte[] out) {
        byte[] lut = getOrBuildVideoLut();
        int pixelCount = width * height;
        if (!dither) {
            int src = 0;
            for (int i = 0; i < pixelCount; i++) {
                int r6 = to6Bit(rgb24[src++] & 0xFF);
                int g6 = to6Bit(rgb24[src++] & 0xFF);
                int b6 = to6Bit(rgb24[src++] & 0xFF);
                out[i] = lut[(r6 << 12) | (g6 << 6) | b6];
            }
            return;
        }

        // Fast two-row rolling Floyd-Steinberg error buffer for streaming video frames
        int rowStride = width + 2;
        int[] curR = new int[rowStride];
        int[] curG = new int[rowStride];
        int[] curB = new int[rowStride];
        int[] nxtR = new int[rowStride];
        int[] nxtG = new int[rowStride];
        int[] nxtB = new int[rowStride];

        int src = 0;
        int dst = 0;
        for (int y = 0; y < height; y++) {
            Arrays.fill(nxtR, 0);
            Arrays.fill(nxtG, 0);
            Arrays.fill(nxtB, 0);
            for (int x = 0; x < width; x++) {
                int idx = x + 1;
                int r = clamp255((rgb24[src++] & 0xFF) + (curR[idx] >> 4));
                int g = clamp255((rgb24[src++] & 0xFF) + (curG[idx] >> 4));
                int b = clamp255((rgb24[src++] & 0xFF) + (curB[idx] >> 4));
                byte color = lut[(to6Bit(r) << 12) | (to6Bit(g) << 6) | to6Bit(b)];
                out[dst++] = color;

                int ci = color & 0xFF;
                int er = r - PALETTE_R[ci];
                int eg = g - PALETTE_G[ci];
                int eb = b - PALETTE_B[ci];

                curR[idx + 1] += er * 7;
                curG[idx + 1] += eg * 7;
                curB[idx + 1] += eb * 7;

                nxtR[idx - 1] += er * 3;
                nxtG[idx - 1] += eg * 3;
                nxtB[idx - 1] += eb * 3;

                nxtR[idx] += er * 5;
                nxtG[idx] += eg * 5;
                nxtB[idx] += eb * 5;

                nxtR[idx + 1] += er;
                nxtG[idx + 1] += eg;
                nxtB[idx + 1] += eb;
            }
            int[] tr = curR; curR = nxtR; nxtR = tr;
            int[] tg = curG; curG = nxtG; nxtG = tg;
            int[] tb = curB; curB = nxtB; nxtB = tb;
        }
    }

    private static byte[] convertArgbDithered(int[] argb, int width, int height, byte[] out) {
        int rowStride = width + 2;
        int[] curR = new int[rowStride];
        int[] curG = new int[rowStride];
        int[] curB = new int[rowStride];
        int[] nxtR = new int[rowStride];
        int[] nxtG = new int[rowStride];
        int[] nxtB = new int[rowStride];

        int i = 0;
        for (int y = 0; y < height; y++) {
            Arrays.fill(nxtR, 0);
            Arrays.fill(nxtG, 0);
            Arrays.fill(nxtB, 0);
            for (int x = 0; x < width; x++, i++) {
                int px = argb[i];
                if (((px >>> 24) & 0xFF) < 128) {
                    out[i] = TRANSPARENT;
                    continue;
                }
                int idx = x + 1;
                int r = clamp255(((px >>> 16) & 0xFF) + (curR[idx] >> 4));
                int g = clamp255(((px >>> 8) & 0xFF) + (curG[idx] >> 4));
                int b = clamp255((px & 0xFF) + (curB[idx] >> 4));
                byte color = matchRgb24((r << 16) | (g << 8) | b, r, g, b);
                out[i] = color;

                int ci = color & 0xFF;
                int er = r - PALETTE_R[ci];
                int eg = g - PALETTE_G[ci];
                int eb = b - PALETTE_B[ci];

                curR[idx + 1] += er * 7;
                curG[idx + 1] += eg * 7;
                curB[idx + 1] += eb * 7;

                nxtR[idx - 1] += er * 3;
                nxtG[idx - 1] += eg * 3;
                nxtB[idx - 1] += eb * 3;

                nxtR[idx] += er * 5;
                nxtG[idx] += eg * 5;
                nxtB[idx] += eb * 5;

                nxtR[idx + 1] += er;
                nxtG[idx + 1] += eg;
                nxtB[idx + 1] += eb;
            }
            int[] tr = curR; curR = nxtR; nxtR = tr;
            int[] tg = curG; curG = nxtG; nxtG = tg;
            int[] tb = curB; curB = nxtB; nxtB = tb;
        }
        return out;
    }

    // 4x4 Bayer matrix sampled on 2x2 pixel blocks: preserves exact 50% fill ratio at progress=0.5
    // while keeping 2x2 pixel coherence & matching adjacent rows so zlib compresses dissolve frames ~2x smaller.
    private static final int[] BAYER_4X4 = {
             0,  8,  2, 10,
            12,  4, 14,  6,
             3, 11,  1,  9,
            15,  7, 13,  5
    };

    // Map shade indices ordered from darkest (rank 0 = 135/255) to brightest (rank 3 = 255/255)
    private static final int[] SHADE_BY_RANK = {3, 0, 1, 2};
    private static final int[] RANK_BY_SHADE = {1, 2, 3, 0};

    /**
     * Selectable programmatic map fade &amp; cross-transition effects.
     */
    public enum FadeEffect {
        DISSOLVE,
        CENTER_UNFOLD,
        SHADE_FADE,
        SLIDE_DOWN,
        SLIDE_UP,
        SLIDE_LEFT,
        WIPE_DIAGONAL,
        SCALE_POP,
        IRIS,
        BLINDS,
        SNOWFALL;

        public static FadeEffect parse(String raw, FadeEffect fallback) {
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            try {
                return FadeEffect.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return fallback;
            }
        }
    }

    /**
     * Programmatic ordered-dither pixel dissolve (replacing static {@code fade_in.gif} / {@code fade_out.gif}).
     *
     * @param source   full board pixel buffer ({@code width * height})
     * @param width    canvas width in pixels
     * @param height   canvas height in pixels
     * @param progress {@code 0.0} = fully transparent, {@code 1.0} = fully visible
     * @return new dissolved map buffer
     */
    public static byte[] applyDissolve(byte[] source, int width, int height, double progress) {
        if (progress <= 0.0) {
            return new byte[width * height];
        }
        if (progress >= 1.0) {
            return source.clone();
        }
        int threshold = (int) Math.round(progress * 16.0);
        byte[] out = new byte[width * height];
        int idx = 0;
        for (int y = 0; y < height; y++) {
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++, idx++) {
                byte px = source[idx];
                if (px != TRANSPARENT && BAYER_4X4[bayerRow | ((x >> 1) & 3)] < threshold) {
                    out[idx] = px;
                }
            }
        }
        return out;
    }

    /**
     * Applies any {@link FadeEffect} to a single board buffer ({@code 0.0} = hidden, {@code 1.0} = full).
     */
    public static byte[] applyFade(byte[] source, int width, int height, double progress, FadeEffect effect) {
        if (progress <= 0.0) {
            return new byte[width * height];
        }
        if (progress >= 1.0) {
            return source.clone();
        }
        FadeEffect eff = effect != null ? effect : FadeEffect.DISSOLVE;
        return switch (eff) {
            case DISSOLVE -> applyDissolve(source, width, height, progress);
            case CENTER_UNFOLD -> applyCenterUnfold(source, width, height, progress);
            case SHADE_FADE -> applyShadeFade(source, width, height, progress);
            case SLIDE_DOWN -> applySlide(source, width, height, progress, 0, 1);
            case SLIDE_UP -> applySlide(source, width, height, progress, 0, -1);
            case SLIDE_LEFT -> applySlide(source, width, height, progress, -1, 0);
            case WIPE_DIAGONAL -> applyDiagonalWipe(source, width, height, progress);
            case SCALE_POP -> applyScalePop(source, width, height, progress);
            case IRIS -> applyIris(source, width, height, progress);
            case BLINDS -> applyBlinds(source, width, height, progress);
            case SNOWFALL -> applySnowfall(source, width, height, progress);
        };
    }

    /**
     * Programmatic ordered-dither cross-dissolve between two buffers inside an optional Y band
     * {@code [bandTop, bandBottom)} (pixels outside the band come directly from {@code to}).
     */
    public static byte[] applyCrossDissolve(
            byte[] from,
            byte[] to,
            int width,
            int height,
            double progress,
            int bandTop,
            int bandBottom
    ) {
        return applyCrossTransition(from, to, width, height, progress, bandTop, bandBottom, FadeEffect.DISSOLVE);
    }

    /**
     * Programmatic transition between {@code from} and {@code to} inside the vertical band
     * {@code [bandTop, bandBottom)} using the selected {@link FadeEffect}.
     */
    public static byte[] applyCrossTransition(
            byte[] from,
            byte[] to,
            int width,
            int height,
            double progress,
            int bandTop,
            int bandBottom,
            FadeEffect effect
    ) {
        if (progress <= 0.0) {
            return from.clone();
        }
        if (progress >= 1.0) {
            return to.clone();
        }
        FadeEffect eff = effect != null ? effect : FadeEffect.DISSOLVE;
        int yStart = Math.max(0, bandTop);
        int yEnd = Math.min(height, bandBottom);
        if (yStart >= yEnd) {
            return to.clone();
        }
        return switch (eff) {
            case SLIDE_LEFT -> applyCrossSlideLeft(from, to, width, yStart, yEnd, progress);
            case WIPE_DIAGONAL -> applyCrossDiagonalWipe(from, to, width, yStart, yEnd, progress);
            case BLINDS -> applyCrossBlinds(from, to, width, yStart, yEnd, progress);
            case CENTER_UNFOLD -> applyCrossCenterUnfold(from, to, width, yStart, yEnd, progress);
            case IRIS -> applyCrossIris(from, to, width, yStart, yEnd, progress);
            default -> {
                int threshold = (int) Math.round(progress * 16.0);
                byte[] out = to.clone();
                for (int y = yStart; y < yEnd; y++) {
                    int bayerRow = ((y >> 1) & 3) << 2;
                    int rowOffset = y * width;
                    for (int x = 0; x < width; x++) {
                        int idx = rowOffset + x;
                        out[idx] = BAYER_4X4[bayerRow | ((x >> 1) & 3)] < threshold ? to[idx] : from[idx];
                    }
                }
                yield out;
            }
        };
    }

    private static double easeOutCubic(double t) {
        double inv = 1.0 - Math.max(0.0, Math.min(1.0, t));
        return 1.0 - inv * inv * inv;
    }

    private static byte darkenMapColor(byte px, int darkSteps) {
        int id = px & 0xFF;
        if (id < 4 || darkSteps <= 0) {
            return px;
        }
        int base = id & ~3;
        int rank = RANK_BY_SHADE[id & 3];
        int nextRank = Math.max(0, rank - darkSteps);
        return (byte) (base | SHADE_BY_RANK[nextRank]);
    }

    private static byte[] applyCenterUnfold(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        double eased = easeOutCubic(progress);
        double halfW = width * 0.5;
        double feather = Math.max(8.0, width * 0.12);
        double edge = eased * (halfW + feather);
        int idx = 0;
        for (int y = 0; y < height; y++) {
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++, idx++) {
                byte px = source[idx];
                if (px == TRANSPARENT) continue;
                double dist = Math.abs((x + 0.5) - halfW);
                if (dist <= edge - feather) {
                    out[idx] = px;
                } else if (dist < edge) {
                    double local = (edge - dist) / feather;
                    if (BAYER_4X4[bayerRow | ((x >> 1) & 3)] < local * 16.0) {
                        out[idx] = px;
                    }
                }
            }
        }
        return out;
    }

    private static byte[] applyShadeFade(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        // First 45% dissolves from transparent at darkest shade; remaining 55% brightens through all 4 map shades
        double dissolveFrac = Math.min(1.0, progress / 0.45);
        int threshold = (int) Math.round(dissolveFrac * 16.0);
        int darkSteps;
        if (progress < 0.45) {
            darkSteps = 3;
        } else if (progress < 0.65) {
            darkSteps = 2;
        } else if (progress < 0.85) {
            darkSteps = 1;
        } else {
            darkSteps = 0;
        }
        int idx = 0;
        for (int y = 0; y < height; y++) {
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++, idx++) {
                byte px = source[idx];
                if (px != TRANSPARENT && (threshold >= 16 || BAYER_4X4[bayerRow | ((x >> 1) & 3)] < threshold)) {
                    out[idx] = darkenMapColor(px, darkSteps);
                }
            }
        }
        return out;
    }

    private static byte[] applySlide(byte[] source, int width, int height, double progress, int dirX, int dirY) {
        byte[] out = new byte[width * height];
        double eased = easeOutCubic(progress);
        int shiftX = dirX != 0 ? (int) Math.round((1.0 - eased) * width * -dirX) : 0;
        int shiftY = dirY != 0 ? (int) Math.round((1.0 - eased) * height * -dirY) : 0;
        int alphaThreshold = (int) Math.round(Math.min(1.0, progress * 1.6) * 16.0);

        for (int y = 0; y < height; y++) {
            int srcY = y - shiftY;
            if (srcY < 0 || srcY >= height) continue;
            int dstRow = y * width;
            int srcRow = srcY * width;
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++) {
                int srcX = x - shiftX;
                if (srcX < 0 || srcX >= width) continue;
                byte px = source[srcRow + srcX];
                if (px != TRANSPARENT && (alphaThreshold >= 16 || BAYER_4X4[bayerRow | ((x >> 1) & 3)] < alphaThreshold)) {
                    out[dstRow + x] = px;
                }
            }
        }
        return out;
    }

    private static byte[] applyDiagonalWipe(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        double eased = easeOutCubic(progress);
        double maxDiag = width + height * 0.65;
        double feather = Math.max(12.0, maxDiag * 0.14);
        double front = eased * (maxDiag + feather);
        int idx = 0;
        for (int y = 0; y < height; y++) {
            int bayerRow = ((y >> 1) & 3) << 2;
            double yTerm = y * 0.65;
            for (int x = 0; x < width; x++, idx++) {
                byte px = source[idx];
                if (px == TRANSPARENT) continue;
                double d = x + yTerm;
                if (d <= front - feather) {
                    out[idx] = px;
                } else if (d < front) {
                    double local = (front - d) / feather;
                    if (BAYER_4X4[bayerRow | ((x >> 1) & 3)] < local * 16.0) {
                        out[idx] = px;
                    }
                }
            }
        }
        return out;
    }

    private static byte[] applyScalePop(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        double eased = easeOutCubic(progress);
        double scale = 0.55 + 0.45 * eased;
        double invScale = 1.0 / scale;
        double cx = width * 0.5;
        double cy = height * 0.5;
        int alphaThreshold = (int) Math.round(Math.min(1.0, progress * 1.5) * 16.0);

        for (int y = 0; y < height; y++) {
            int srcY = (int) Math.floor((y + 0.5 - cy) * invScale + cy);
            if (srcY < 0 || srcY >= height) continue;
            int dstRow = y * width;
            int srcRow = srcY * width;
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++) {
                int srcX = (int) Math.floor((x + 0.5 - cx) * invScale + cx);
                if (srcX < 0 || srcX >= width) continue;
                byte px = source[srcRow + srcX];
                if (px != TRANSPARENT && (alphaThreshold >= 16 || BAYER_4X4[bayerRow | ((x >> 1) & 3)] < alphaThreshold)) {
                    out[dstRow + x] = px;
                }
            }
        }
        return out;
    }

    private static byte[] applyIris(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        double eased = easeOutCubic(progress);
        double cx = width * 0.5;
        double cy = height * 0.5;
        double maxR = Math.hypot(cx, cy);
        double feather = Math.max(10.0, maxR * 0.16);
        double radius = eased * (maxR + feather);
        int idx = 0;
        for (int y = 0; y < height; y++) {
            double dy = (y + 0.5) - cy;
            double dySq = dy * dy;
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++, idx++) {
                byte px = source[idx];
                if (px == TRANSPARENT) continue;
                double dx = (x + 0.5) - cx;
                double r = Math.sqrt(dx * dx + dySq);
                if (r <= radius - feather) {
                    out[idx] = px;
                } else if (r < radius) {
                    double local = (radius - r) / feather;
                    if (BAYER_4X4[bayerRow | ((x >> 1) & 3)] < local * 16.0) {
                        out[idx] = px;
                    }
                }
            }
        }
        return out;
    }

    private static byte[] applyBlinds(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        double eased = easeOutCubic(progress);
        int slat = 16;
        int openRows = (int) Math.round(eased * slat);
        for (int y = 0; y < height; y++) {
            if ((y % slat) < openRows) {
                System.arraycopy(source, y * width, out, y * width, width);
            }
        }
        return out;
    }

    private static byte[] applySnowfall(byte[] source, int width, int height, double progress) {
        byte[] out = new byte[width * height];
        double invH = height > 1 ? 1.0 / (height - 1) : 0.0;
        int idx = 0;
        for (int y = 0; y < height; y++) {
            double yBias = y * invH * 0.45;
            int by = y >> 1;
            for (int x = 0; x < width; x++, idx++) {
                byte px = source[idx];
                if (px == TRANSPARENT) continue;
                int bx = x >> 1;
                int h = (bx * 374761393 + by * 668265263) ^ ((bx ^ by) * 1274126177);
                double noise = ((h >>> 16) & 0xFF) / 255.0 * 0.55;
                if (yBias + noise <= progress) {
                    out[idx] = px;
                }
            }
        }
        return out;
    }

    private static byte[] applyCrossSlideLeft(byte[] from, byte[] to, int width, int yStart, int yEnd, double progress) {
        byte[] out = to.clone();
        double eased = easeOutCubic(progress);
        int shift = (int) Math.round(eased * width);
        int splitX = width - shift;
        for (int y = yStart; y < yEnd; y++) {
            int row = y * width;
            if (splitX > 0) {
                System.arraycopy(from, row + shift, out, row, splitX);
            }
            if (shift > 0) {
                System.arraycopy(to, row, out, row + splitX, shift);
            }
        }
        return out;
    }

    private static byte[] applyCrossDiagonalWipe(byte[] from, byte[] to, int width, int yStart, int yEnd, double progress) {
        byte[] out = to.clone();
        double eased = easeOutCubic(progress);
        int bandH = yEnd - yStart;
        double maxDiag = width + bandH * 0.6;
        double feather = Math.max(14.0, maxDiag * 0.14);
        double front = eased * (maxDiag + feather);
        for (int y = yStart; y < yEnd; y++) {
            int row = y * width;
            int bayerRow = ((y >> 1) & 3) << 2;
            double yTerm = (y - yStart) * 0.6;
            for (int x = 0; x < width; x++) {
                double d = x + yTerm;
                int idx = row + x;
                if (d <= front - feather) {
                    out[idx] = to[idx];
                } else if (d >= front) {
                    out[idx] = from[idx];
                } else {
                    double local = (front - d) / feather;
                    out[idx] = BAYER_4X4[bayerRow | ((x >> 1) & 3)] < local * 16.0 ? to[idx] : from[idx];
                }
            }
        }
        return out;
    }

    private static byte[] applyCrossBlinds(byte[] from, byte[] to, int width, int yStart, int yEnd, double progress) {
        byte[] out = to.clone();
        double eased = easeOutCubic(progress);
        int slat = 16;
        int openRows = (int) Math.round(eased * slat);
        for (int y = yStart; y < yEnd; y++) {
            if (((y - yStart) % slat) >= openRows) {
                System.arraycopy(from, y * width, out, y * width, width);
            }
        }
        return out;
    }

    private static byte[] applyCrossCenterUnfold(byte[] from, byte[] to, int width, int yStart, int yEnd, double progress) {
        byte[] out = to.clone();
        double eased = easeOutCubic(progress);
        double halfW = width * 0.5;
        double feather = Math.max(10.0, width * 0.12);
        double edge = eased * (halfW + feather);
        for (int y = yStart; y < yEnd; y++) {
            int row = y * width;
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++) {
                double dist = Math.abs((x + 0.5) - halfW);
                int idx = row + x;
                if (dist <= edge - feather) {
                    out[idx] = to[idx];
                } else if (dist >= edge) {
                    out[idx] = from[idx];
                } else {
                    double local = (edge - dist) / feather;
                    out[idx] = BAYER_4X4[bayerRow | ((x >> 1) & 3)] < local * 16.0 ? to[idx] : from[idx];
                }
            }
        }
        return out;
    }

    private static byte[] applyCrossIris(byte[] from, byte[] to, int width, int yStart, int yEnd, double progress) {
        byte[] out = to.clone();
        double eased = easeOutCubic(progress);
        double cx = width * 0.5;
        double cy = (yStart + yEnd) * 0.5;
        double maxR = Math.hypot(cx, (yEnd - yStart) * 0.5);
        double feather = Math.max(12.0, maxR * 0.16);
        double radius = eased * (maxR + feather);
        for (int y = yStart; y < yEnd; y++) {
            double dy = (y + 0.5) - cy;
            double dySq = dy * dy;
            int row = y * width;
            int bayerRow = ((y >> 1) & 3) << 2;
            for (int x = 0; x < width; x++) {
                double dx = (x + 0.5) - cx;
                double r = Math.sqrt(dx * dx + dySq);
                int idx = row + x;
                if (r <= radius - feather) {
                    out[idx] = to[idx];
                } else if (r >= radius) {
                    out[idx] = from[idx];
                } else {
                    double local = (radius - r) / feather;
                    out[idx] = BAYER_4X4[bayerRow | ((x >> 1) & 3)] < local * 16.0 ? to[idx] : from[idx];
                }
            }
        }
        return out;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : Math.min(255, v);
    }
}
