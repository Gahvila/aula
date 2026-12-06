package net.gahvila.aula.minigames.kokkikerho.render;

import net.gahvila.aula.minigames.kokkikerho.config.KokkikerhoRegistry;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.IngredientStateDef;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.RecipeDef;
import net.gahvila.aula.minigames.kokkikerho.model.KokkikerhoModels.RecipeIngredient;
import net.gahvila.gahvilacore.i18n.Language;

import java.util.*;

/**
 * Generates 128x128 Minecraft map pixel buffers for Kokkikerho order tickets
 * using Minecraft map palette indices and a custom compact pixel font with
 * full Nordic/UTF-8 character support (ä, ö, å, Ä, Ö, Å).
 */
public final class OrderMapRenderer {

    public static final int MAP_SIZE = 128;

    private static final byte PARCHMENT_LIGHT = 10;
    private static final byte PARCHMENT_DARK = 8;
    private static final byte PAPER_CREAM = 58;
    private static final byte BORDER_DARK = 55;
    private static final byte BORDER_WOOD = 42;
    private static final byte HEADER_ORANGE = 62;
    private static final byte HEADER_DARK = 60;
    private static final byte WHITE = 34;
    private static final byte INK_BLACK = 119;
    private static final byte INK_GRAY = 47;
    private static final byte RED_DARK = 16;
    private static final byte GREEN_DARK = (byte) 135;
    private static final byte GREEN_BRIGHT = (byte) 133;
    private static final byte BLUE = 69;
    private static final byte GOLD = 121;

    private static final int GLYPH_HEIGHT = 7;
    private static final Map<Character, String[]> GLYPHS = buildGlyphs();

    private OrderMapRenderer() {
    }

    public static byte[] renderOrderReceipt(RecipeDef recipe, String tableId, KokkikerhoRegistry registry, int durationSeconds) {
        return renderOrderReceipt(recipe, tableId, registry, durationSeconds, Language.DEFAULT);
    }

    public static byte[] renderOrderReceipt(RecipeDef recipe, String tableId, KokkikerhoRegistry registry, int durationSeconds, Language lang) {
        boolean en = lang == Language.EN;
        byte[] buffer = new byte[MAP_SIZE * MAP_SIZE];
        Arrays.fill(buffer, PARCHMENT_LIGHT);

        drawRectOutline(buffer, 0, 0, MAP_SIZE, MAP_SIZE, BORDER_DARK, 2);
        fillRect(buffer, 4, 4, 120, 120, PAPER_CREAM);
        drawRectOutline(buffer, 4, 4, 120, 120, PARCHMENT_DARK, 1);

        fillRect(buffer, 5, 5, 118, 14, HEADER_ORANGE);
        fillRect(buffer, 5, 19, 118, 1, HEADER_DARK);

        drawTextShadowed(buffer, 8, 9, en ? "ORDER" : "TILAUS", WHITE, HEADER_DARK);
        String tableLabel = (en ? "Table #" : "Pöytä #") + tableId;
        int tableWidth = measureText(tableLabel);
        drawTextShadowed(buffer, Math.max(52, 120 - tableWidth), 9, tableLabel, GOLD, HEADER_DARK);

        String dishName = registry.getPlainDisplayName(recipe);
        List<String> dishLines = wrapText(dishName, 112);
        int y = 22;
        for (int i = 0; i < Math.min(2, dishLines.size()); i++) {
            drawTextClipped(buffer, 8, y, dishLines.get(i), RED_DARK, 112);
            y += 8;
        }

        drawDashedHorizontal(buffer, 7, 120, y, PARCHMENT_DARK);
        y += 3;

        List<RecipeIngredient> ingredients = recipe.ingredients != null ? recipe.ingredients : List.of();
        int footerTop = 111;
        int availableHeight = footerTop - y;
        boolean twoLinePerIngredient = !ingredients.isEmpty() && (availableHeight / ingredients.size()) >= 16;

        for (RecipeIngredient ing : ingredients) {
            if (y + 7 > footerTop) break;

            IngredientStateDef stateDef = registry.getStateDef(ing.itemId, ing.state);
            String ingName = stateDef != null ? registry.getPlainDisplayName(stateDef) : ing.itemId;
            String method = (stateDef != null && stateDef.prepMethod != null && !stateDef.prepMethod.isBlank())
                    ? stateDef.prepMethod
                    : ing.state;

            byte badgeColor = badgeColorForMethod(method, ing.state);
            fillRect(buffer, 8, y + 1, 5, 5, badgeColor);
            drawRectOutline(buffer, 8, y + 1, 5, 5, INK_GRAY, 1);
            setPixel(buffer, 10, y + 3, WHITE);

            if (twoLinePerIngredient) {
                drawTextClipped(buffer, 15, y, ingName, INK_BLACK, 105);
                drawTextClipped(buffer, 17, y + 8, abbreviateMethod(method), INK_GRAY, 103);
                y += 17;
            } else {
                String compact = ingName + " (" + abbreviateMethod(method) + ")";
                drawTextClipped(buffer, 15, y, compact, INK_BLACK, 105);
                y += 10;
            }
        }

        fillRect(buffer, 6, 112, 116, 1, PARCHMENT_DARK);
        String timeLabel = (durationSeconds % 60 == 0)
                ? (durationSeconds / 60) + " min"
                : String.format("%d:%02d", durationSeconds / 60, durationSeconds % 60);
        String footer = (en ? "Table #" : "Pöytä #") + tableId + (en ? "  Time: " : "  Aika: ") + timeLabel;
        int footerWidth = measureText(footer);
        drawTextClipped(buffer, Math.max(7, (MAP_SIZE - footerWidth) / 2), 115, footer, GREEN_DARK, 114);

        return buffer;
    }

    private static byte badgeColorForMethod(String method, String state) {
        String lower = method.toLowerCase(Locale.ROOT);
        if (lower.contains("paist") || "FRIED".equalsIgnoreCase(state) || "BAKED".equalsIgnoreCase(state)) {
            return HEADER_ORANGE;
        }
        if (lower.contains("keit") || "BOILED".equalsIgnoreCase(state)) {
            return BLUE;
        }
        if (lower.contains("valmis")) {
            return GREEN_BRIGHT;
        }
        return BORDER_WOOD;
    }

    private static String abbreviateMethod(String method) {
        return method
                .replace("Kuorittu + ", "")
                .replace("Pilkottu + ", "")
                .replace("Vuoltu + ", "")
                .replace("Viilletty + ", "")
                .replace("Kaulittu + ", "");
    }

    private static void fillRect(byte[] buffer, int rx, int ry, int width, int height, byte color) {
        int xEnd = Math.min(MAP_SIZE, rx + width);
        int yEnd = Math.min(MAP_SIZE, ry + height);
        for (int py = Math.max(0, ry); py < yEnd; py++) {
            int rowOffset = py * MAP_SIZE;
            for (int px = Math.max(0, rx); px < xEnd; px++) {
                buffer[rowOffset + px] = color;
            }
        }
    }

    private static void drawRectOutline(byte[] buffer, int rx, int ry, int width, int height, byte color, int thickness) {
        fillRect(buffer, rx, ry, width, thickness, color);
        fillRect(buffer, rx, ry + height - thickness, width, thickness, color);
        fillRect(buffer, rx, ry, thickness, height, color);
        fillRect(buffer, rx + width - thickness, ry, thickness, height, color);
    }

    private static void drawDashedHorizontal(byte[] buffer, int startX, int endX, int y, byte color) {
        for (int x = startX; x < endX; x++) {
            if (((x - startX) % 5) < 3) {
                setPixel(buffer, x, y, color);
            }
        }
    }

    private static void setPixel(byte[] buffer, int x, int y, byte color) {
        if (x >= 0 && x < MAP_SIZE && y >= 0 && y < MAP_SIZE) {
            buffer[y * MAP_SIZE + x] = color;
        }
    }

    private static void drawTextShadowed(byte[] buffer, int x, int y, String text, byte color, byte shadowColor) {
        drawText(buffer, x + 1, y + 1, text, shadowColor);
        drawText(buffer, x, y, text, color);
    }

    private static void drawText(byte[] buffer, int x, int y, String text, byte color) {
        int cursorX = x;
        for (int i = 0; i < text.length(); i++) {
            String[] glyph = resolveGlyph(text.charAt(i));
            int w = glyph[0].length();
            for (int row = 0; row < GLYPH_HEIGHT; row++) {
                String line = glyph[row];
                for (int col = 0; col < w; col++) {
                    if (line.charAt(col) == '#') {
                        setPixel(buffer, cursorX + col, y + row, color);
                    }
                }
            }
            cursorX += w + 1;
        }
    }

    private static void drawTextClipped(byte[] buffer, int x, int y, String text, byte color, int maxWidth) {
        int cursorX = x;
        for (int i = 0; i < text.length(); i++) {
            String[] glyph = resolveGlyph(text.charAt(i));
            int w = glyph[0].length();
            if (cursorX - x + w > maxWidth) {
                break;
            }
            for (int row = 0; row < GLYPH_HEIGHT; row++) {
                String line = glyph[row];
                for (int col = 0; col < w; col++) {
                    if (line.charAt(col) == '#') {
                        setPixel(buffer, cursorX + col, y + row, color);
                    }
                }
            }
            cursorX += w + 1;
        }
    }

    private static int measureText(String text) {
        if (text == null || text.isEmpty()) return 0;
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            width += resolveGlyph(text.charAt(i))[0].length();
            if (i + 1 < text.length()) {
                width += 1;
            }
        }
        return width;
    }

    private static List<String> wrapText(String text, int maxWidth) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isBlank()) return lines;
        String[] words = text.trim().split("\\s+");
        StringBuilder current = new StringBuilder();
        for (String word : words) {
            String candidate = current.isEmpty() ? word : current + " " + word;
            if (measureText(candidate) <= maxWidth) {
                current = new StringBuilder(candidate);
            } else {
                if (!current.isEmpty()) {
                    lines.add(current.toString());
                    current = new StringBuilder(word);
                } else {
                    lines.add(word);
                    current = new StringBuilder();
                }
            }
        }
        if (!current.isEmpty()) {
            lines.add(current.toString());
        }
        return lines;
    }

    private static String[] resolveGlyph(char ch) {
        String[] exact = GLYPHS.get(ch);
        if (exact != null) return exact;
        char mapped = switch (ch) {
            case '–', '—' -> '-';
            case 'á', 'à', 'â' -> 'a';
            case 'Á', 'À', 'Â' -> 'A';
            case 'é', 'è', 'ê' -> 'e';
            case 'É', 'È', 'Ê' -> 'E';
            case 'í', 'ì', 'î' -> 'i';
            case 'ó', 'ò', 'ô' -> 'o';
            case 'ú', 'ù', 'û', 'ü' -> 'u';
            case 'Ü' -> 'U';
            default -> '?';
        };
        return GLYPHS.getOrDefault(mapped, GLYPHS.get('?'));
    }

    private static Map<Character, String[]> buildGlyphs() {
        Map<Character, String[]> g = new HashMap<>();

        g.put(' ', new String[]{"..", "..", "..", "..", "..", "..", ".."});
        g.put('!', new String[]{"#", "#", "#", "#", "#", ".", "#"});
        g.put('?', new String[]{".##.", "#..#", "...#", "..#.", "..#.", "....", "..#."});
        g.put('.', new String[]{".", ".", ".", ".", ".", ".", "#"});
        g.put(',', new String[]{".", ".", ".", ".", ".", "#", "#"});
        g.put(':', new String[]{".", ".", "#", ".", ".", "#", "."});
        g.put(';', new String[]{".", ".", "#", ".", ".", "#", "#"});
        g.put('-', new String[]{"...", "...", "...", "###", "...", "...", "..."});
        g.put('+', new String[]{"...", "...", ".#.", "###", ".#.", "...", "..."});
        g.put('/', new String[]{"...#", "...#", "..#.", ".#..", ".#..", "#...", "#..."});
        g.put('(', new String[]{".#", "#.", "#.", "#.", "#.", "#.", ".#"});
        g.put(')', new String[]{"#.", ".#", ".#", ".#", ".#", ".#", "#."});
        g.put('#', new String[]{".#.#.", "#####", ".#.#.", ".#.#.", "#####", ".#.#.", "....."});
        g.put('&', new String[]{".#..", "#.#.", ".#..", "#.#.", "#..#", "#.#.", ".#.#"});
        g.put('\'', new String[]{"#", "#", ".", ".", ".", ".", "."});
        g.put('"', new String[]{"#.#", "#.#", "...", "...", "...", "...", "..."});
        g.put('%', new String[]{"#...#", "....#", "...#.", "..#..", ".#...", "#....", "#...#"});

        g.put('0', new String[]{".##.", "#..#", "#.##", "##.#", "#..#", "#..#", ".##."});
        g.put('1', new String[]{".#.", "##.", ".#.", ".#.", ".#.", ".#.", "###"});
        g.put('2', new String[]{".##.", "#..#", "...#", "..#.", ".#..", "#...", "####"});
        g.put('3', new String[]{"###.", "...#", "...#", ".##.", "...#", "...#", "###."});
        g.put('4', new String[]{"#..#", "#..#", "#..#", "####", "...#", "...#", "...#"});
        g.put('5', new String[]{"####", "#...", "###.", "...#", "...#", "#..#", ".##."});
        g.put('6', new String[]{".##.", "#...", "###.", "#..#", "#..#", "#..#", ".##."});
        g.put('7', new String[]{"####", "...#", "..#.", "..#.", ".#..", ".#..", ".#.."});
        g.put('8', new String[]{".##.", "#..#", "#..#", ".##.", "#..#", "#..#", ".##."});
        g.put('9', new String[]{".##.", "#..#", "#..#", ".###", "...#", "..#.", ".##."});

        g.put('A', new String[]{".##.", "#..#", "#..#", "####", "#..#", "#..#", "#..#"});
        g.put('B', new String[]{"###.", "#..#", "#..#", "###.", "#..#", "#..#", "###."});
        g.put('C', new String[]{".##.", "#..#", "#...", "#...", "#...", "#..#", ".##."});
        g.put('D', new String[]{"###.", "#..#", "#..#", "#..#", "#..#", "#..#", "###."});
        g.put('E', new String[]{"####", "#...", "#...", "###.", "#...", "#...", "####"});
        g.put('F', new String[]{"####", "#...", "#...", "###.", "#...", "#...", "#..."});
        g.put('G', new String[]{".##.", "#..#", "#...", "#.##", "#..#", "#..#", ".##."});
        g.put('H', new String[]{"#..#", "#..#", "#..#", "####", "#..#", "#..#", "#..#"});
        g.put('I', new String[]{"###", ".#.", ".#.", ".#.", ".#.", ".#.", "###"});
        g.put('J', new String[]{"..##", "...#", "...#", "...#", "#..#", "#..#", ".##."});
        g.put('K', new String[]{"#..#", "#.#.", "##..", "##..", "#.#.", "#..#", "#..#"});
        g.put('L', new String[]{"#...", "#...", "#...", "#...", "#...", "#...", "####"});
        g.put('M', new String[]{"#...#", "##.##", "#.#.#", "#...#", "#...#", "#...#", "#...#"});
        g.put('N', new String[]{"#..#", "##.#", "#.##", "#..#", "#..#", "#..#", "#..#"});
        g.put('O', new String[]{".##.", "#..#", "#..#", "#..#", "#..#", "#..#", ".##."});
        g.put('P', new String[]{"###.", "#..#", "#..#", "###.", "#...", "#...", "#..."});
        g.put('Q', new String[]{".##.", "#..#", "#..#", "#..#", "#.##", "..##", "...#"});
        g.put('R', new String[]{"###.", "#..#", "#..#", "###.", "#.#.", "#..#", "#..#"});
        g.put('S', new String[]{".###", "#...", "#...", ".##.", "...#", "...#", "###."});
        g.put('T', new String[]{"#####", "..#..", "..#..", "..#..", "..#..", "..#..", "..#.."});
        g.put('U', new String[]{"#..#", "#..#", "#..#", "#..#", "#..#", "#..#", ".##."});
        g.put('V', new String[]{"#..#", "#..#", "#..#", "#..#", ".##.", ".##.", ".##."});
        g.put('W', new String[]{"#...#", "#...#", "#...#", "#.#.#", "#.#.#", "##.##", "#...#"});
        g.put('X', new String[]{"#..#", "#..#", ".##.", ".##.", ".##.", "#..#", "#..#"});
        g.put('Y', new String[]{"#...#", "#...#", ".#.#.", "..#..", "..#..", "..#..", "..#.."});
        g.put('Z', new String[]{"####", "...#", "..#.", ".#..", "#...", "#...", "####"});
        g.put('Ä', new String[]{"#..#", ".##.", "#..#", "####", "#..#", "#..#", "#..#"});
        g.put('Ö', new String[]{"#..#", ".##.", "#..#", "#..#", "#..#", "#..#", ".##."});
        g.put('Å', new String[]{".##.", "....", ".##.", "#..#", "####", "#..#", "#..#"});

        g.put('a', new String[]{"....", "....", ".##.", "...#", ".###", "#..#", ".###"});
        g.put('b', new String[]{"#...", "#...", "###.", "#..#", "#..#", "#..#", "###."});
        g.put('c', new String[]{"...", "...", ".##", "#..", "#..", "#..", ".##"});
        g.put('d', new String[]{"...#", "...#", ".###", "#..#", "#..#", "#..#", ".###"});
        g.put('e', new String[]{"....", "....", ".##.", "#..#", "####", "#...", ".###"});
        g.put('f', new String[]{".##", "#..", "###", "#..", "#..", "#..", "#.."});
        g.put('g', new String[]{"....", ".###", "#..#", "#..#", ".###", "...#", "###."});
        g.put('h', new String[]{"#...", "#...", "###.", "#..#", "#..#", "#..#", "#..#"});
        g.put('i', new String[]{".", ".", "#", ".", "#", "#", "#"});
        g.put('j', new String[]{"..", "..", ".#", "..", ".#", ".#", "#."});
        g.put('k', new String[]{"#..", "#..", "#.#", "##.", "##.", "#.#", "#.#"});
        g.put('l', new String[]{"#", "#", "#", "#", "#", "#", "#"});
        g.put('m', new String[]{".....", ".....", "##.#.", "#.#.#", "#.#.#", "#...#", "#...#"});
        g.put('n', new String[]{"....", "....", "###.", "#..#", "#..#", "#..#", "#..#"});
        g.put('o', new String[]{"....", "....", ".##.", "#..#", "#..#", "#..#", ".##."});
        g.put('p', new String[]{"....", "###.", "#..#", "#..#", "###.", "#...", "#..."});
        g.put('q', new String[]{"....", ".###", "#..#", "#..#", ".###", "...#", "...#"});
        g.put('r', new String[]{"...", "...", "#.#", "##.", "#..", "#..", "#.."});
        g.put('s', new String[]{"...", "...", ".##", "#..", ".#.", "..#", "##."});
        g.put('t', new String[]{".#.", ".#.", "###", ".#.", ".#.", ".#.", "..#"});
        g.put('u', new String[]{"....", "....", "#..#", "#..#", "#..#", "#..#", ".###"});
        g.put('v', new String[]{"...", "...", "#.#", "#.#", "#.#", ".#.", ".#."});
        g.put('w', new String[]{".....", ".....", "#...#", "#.#.#", "#.#.#", "#.#.#", ".#.#."});
        g.put('x', new String[]{"...", "...", "#.#", ".#.", ".#.", "#.#", "#.#"});
        g.put('y', new String[]{"....", "#..#", "#..#", "#..#", ".###", "...#", "###."});
        g.put('z', new String[]{"...", "...", "###", "..#", ".#.", "#..", "###"});
        g.put('ä', new String[]{"#..#", "....", ".##.", "...#", ".###", "#..#", ".###"});
        g.put('ö', new String[]{"#..#", "....", ".##.", "#..#", "#..#", "#..#", ".##."});
        g.put('å', new String[]{".##.", "....", ".##.", "...#", ".###", "#..#", ".###"});

        return g;
    }
}
