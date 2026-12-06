package net.gahvila.aula.boards;

import net.gahvila.aula.core.MiniMessageUtils;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.Style;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.awt.Color;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Clean-room Minecraft-style bitmap pixel font renderer supporting Adventure MiniMessage colors,
 * bold styling, drop shadows, integer scaling, and Nordic UTF-8 characters (ä, ö, å, Ä, Ö, Å).
 */
public final class PixelFontRenderer {

    public static final int GLYPH_HEIGHT = 7;
    private static final Map<Character, String[]> GLYPHS = buildGlyphs();

    private PixelFontRenderer() {
    }

    public record StyledRun(String text, int rgb, boolean bold) {
    }

    public static List<StyledRun> parseMiniMessage(String miniMessage, int defaultRgb) {
        Component root = MiniMessageUtils.toMM(miniMessage != null ? miniMessage : "");
        List<StyledRun> runs = new ArrayList<>();
        flattenComponent(root, defaultRgb, false, runs);
        return runs;
    }

    private static void flattenComponent(Component comp, int inheritedRgb, boolean inheritedBold, List<StyledRun> out) {
        Style style = comp.style();
        TextColor tc = style.color();
        int rgb = tc != null ? tc.value() : inheritedRgb;
        TextDecoration.State boldState = style.decoration(TextDecoration.BOLD);
        boolean bold = boldState == TextDecoration.State.NOT_SET
                ? inheritedBold
                : (boldState == TextDecoration.State.TRUE);

        if (comp instanceof TextComponent textComp) {
            String content = textComp.content();
            if (!content.isEmpty()) {
                out.add(new StyledRun(content, rgb, bold));
            }
        }
        for (Component child : comp.children()) {
            flattenComponent(child, rgb, bold, out);
        }
    }

    public static int measureWidth(List<StyledRun> runs, int scale) {
        int units = 0;
        boolean first = true;
        for (StyledRun run : runs) {
            for (int i = 0; i < run.text().length(); i++) {
                char c = run.text().charAt(i);
                if (!first) {
                    units += 1;
                }
                first = false;
                units += glyphAdvanceUnits(c, run.bold());
            }
        }
        return units * scale;
    }

    public static int lineHeight(int scale) {
        return GLYPH_HEIGHT * scale;
    }

    /**
     * Renders MiniMessage-formatted pixel text centered horizontally & vertically within a box,
     * or aligned left/center/right at explicit coordinates.
     */
    public static void drawMiniMessage(
            Graphics2D g,
            String miniMessage,
            int x,
            int y,
            int scale,
            int defaultRgb,
            boolean shadow,
            String align,
            int canvasWidth
    ) {
        int s = Math.max(1, scale);
        List<StyledRun> runs = parseMiniMessage(miniMessage, defaultRgb);
        int totalWidth = measureWidth(runs, s);
        int startX = switch (align != null ? align.toUpperCase() : "LEFT") {
            case "CENTER" -> (canvasWidth - totalWidth) / 2 + x;
            case "RIGHT" -> canvasWidth - totalWidth + x;
            default -> x;
        };

        int cursorX = startX;
        for (StyledRun run : runs) {
            Color fg = new Color((run.rgb() >> 16) & 0xFF, (run.rgb() >> 8) & 0xFF, run.rgb() & 0xFF);
            Color sh = new Color(
                    ((run.rgb() >> 16) & 0xFF) / 4,
                    ((run.rgb() >> 8) & 0xFF) / 4,
                    (run.rgb() & 0xFF) / 4
            );
            for (int i = 0; i < run.text().length(); i++) {
                char c = run.text().charAt(i);
                int adv = glyphAdvanceUnits(c, run.bold());
                if (c != ' ') {
                    String[] bitmap = lookupGlyph(c);
                    if (shadow) {
                        g.setColor(sh);
                        drawGlyph(g, bitmap, cursorX + s, y + s, s, run.bold());
                    }
                    g.setColor(fg);
                    drawGlyph(g, bitmap, cursorX, y, s, run.bold());
                }
                cursorX += (adv + 1) * s;
            }
        }
    }

    private static void drawGlyph(Graphics2D g, String[] rows, int x, int y, int scale, boolean bold) {
        for (int row = 0; row < rows.length; row++) {
            String line = rows[row];
            for (int col = 0; col < line.length(); col++) {
                if (line.charAt(col) == '#') {
                    g.fillRect(x + col * scale, y + row * scale, scale, scale);
                    if (bold) {
                        g.fillRect(x + (col + 1) * scale, y + row * scale, scale, scale);
                    }
                }
            }
        }
    }

    private static int glyphAdvanceUnits(char c, boolean bold) {
        if (c == ' ') return 3;
        String[] bitmap = lookupGlyph(c);
        int w = bitmap.length > 0 ? bitmap[0].length() : 5;
        return bold ? w + 1 : w;
    }

    private static String[] lookupGlyph(char c) {
        String[] g = GLYPHS.get(c);
        if (g != null) return g;
        char upper = Character.toUpperCase(c);
        g = GLYPHS.get(upper);
        if (g != null) return g;
        return GLYPHS.get('?');
    }

    private static Map<Character, String[]> buildGlyphs() {
        Map<Character, String[]> m = new HashMap<>();

        // Digits (crisp Minecraft proportions, 5×7)
        m.put('0', new String[]{" ### ", "#  ##", "# # #", "# # #", "##  #", "#   #", " ### "});
        m.put('1', new String[]{"  #  ", " ##  ", "  #  ", "  #  ", "  #  ", "  #  ", "#####"});
        m.put('2', new String[]{" ### ", "#   #", "    #", "  ## ", " #   ", "#    ", "#####"});
        m.put('3', new String[]{" ### ", "#   #", "    #", "  ## ", "    #", "#   #", " ### "});
        m.put('4', new String[]{"   # ", "  ## ", " # # ", "#  # ", "#####", "   # ", "   # "});
        m.put('5', new String[]{"#####", "#    ", "#### ", "    #", "    #", "#   #", " ### "});
        m.put('6', new String[]{" ### ", "#    ", "#### ", "#   #", "#   #", "#   #", " ### "});
        m.put('7', new String[]{"#####", "    #", "   # ", "  #  ", " #   ", " #   ", " #   "});
        m.put('8', new String[]{" ### ", "#   #", "#   #", " ### ", "#   #", "#   #", " ### "});
        m.put('9', new String[]{" ### ", "#   #", "#   #", " ####", "    #", "   # ", " ##  "});

        // Punctuation & symbols
        m.put('/', new String[]{"    #", "   # ", "   # ", "  #  ", " #   ", " #   ", "#    "});
        m.put(':', new String[]{" ", "#", " ", " ", " ", "#", " "});
        m.put('.', new String[]{" ", " ", " ", " ", " ", " ", "#"});
        m.put(',', new String[]{" ", " ", " ", " ", " ", "#", "#"});
        m.put('-', new String[]{"     ", "     ", "     ", "#####", "     ", "     ", "     "});
        m.put('_', new String[]{"     ", "     ", "     ", "     ", "     ", "     ", "#####"});
        m.put('+', new String[]{"     ", "  #  ", "  #  ", "#####", "  #  ", "  #  ", "     "});
        m.put('!', new String[]{"#", "#", "#", "#", "#", " ", "#"});
        m.put('?', new String[]{" ### ", "#   #", "    #", "  ## ", "  #  ", "     ", "  #  "});
        m.put('|', new String[]{"#", "#", "#", "#", "#", "#", "#"});
        m.put('(', new String[]{"  #", " # ", "#  ", "#  ", "#  ", " # ", "  #"});
        m.put(')', new String[]{"#  ", " # ", "  #", "  #", "  #", " # ", "#  "});
        m.put('[', new String[]{"###", "#  ", "#  ", "#  ", "#  ", "#  ", "###"});
        m.put(']', new String[]{"###", "  #", "  #", "  #", "  #", "  #", "###"});
        m.put('%', new String[]{"##  #", "## # ", "  #  ", "  #  ", " # ##", "#  ##", "     "});
        m.put('#', new String[]{" # # ", "#####", " # # ", " # # ", "#####", " # # ", "     "});

        // Uppercase A-Z
        m.put('A', new String[]{" ### ", "#   #", "#   #", "#####", "#   #", "#   #", "#   #"});
        m.put('B', new String[]{"#### ", "#   #", "#   #", "#### ", "#   #", "#   #", "#### "});
        m.put('C', new String[]{" ### ", "#   #", "#    ", "#    ", "#    ", "#   #", " ### "});
        m.put('D', new String[]{"#### ", "#   #", "#   #", "#   #", "#   #", "#   #", "#### "});
        m.put('E', new String[]{"#####", "#    ", "#    ", "#### ", "#    ", "#    ", "#####"});
        m.put('F', new String[]{"#####", "#    ", "#    ", "#### ", "#    ", "#    ", "#    "});
        m.put('G', new String[]{" ### ", "#   #", "#    ", "# ###", "#   #", "#   #", " ####"});
        m.put('H', new String[]{"#   #", "#   #", "#   #", "#####", "#   #", "#   #", "#   #"});
        m.put('I', new String[]{"###", " # ", " # ", " # ", " # ", " # ", "###"});
        m.put('J', new String[]{"  ###", "    #", "    #", "    #", "#   #", "#   #", " ### "});
        m.put('K', new String[]{"#   #", "#  # ", "# #  ", "##   ", "# #  ", "#  # ", "#   #"});
        m.put('L', new String[]{"#    ", "#    ", "#    ", "#    ", "#    ", "#    ", "#####"});
        m.put('M', new String[]{"#   #", "## ##", "# # #", "#   #", "#   #", "#   #", "#   #"});
        m.put('N', new String[]{"#   #", "##  #", "# # #", "#  ##", "#   #", "#   #", "#   #"});
        m.put('O', new String[]{" ### ", "#   #", "#   #", "#   #", "#   #", "#   #", " ### "});
        m.put('P', new String[]{"#### ", "#   #", "#   #", "#### ", "#    ", "#    ", "#    "});
        m.put('Q', new String[]{" ### ", "#   #", "#   #", "#   #", "# # #", "#  # ", " ## #"});
        m.put('R', new String[]{"#### ", "#   #", "#   #", "#### ", "# #  ", "#  # ", "#   #"});
        m.put('S', new String[]{" ####", "#    ", "#    ", " ### ", "    #", "    #", "#### "});
        m.put('T', new String[]{"#####", "  #  ", "  #  ", "  #  ", "  #  ", "  #  ", "  #  "});
        m.put('U', new String[]{"#   #", "#   #", "#   #", "#   #", "#   #", "#   #", " ### "});
        m.put('V', new String[]{"#   #", "#   #", "#   #", "#   #", "#   #", " # # ", "  #  "});
        m.put('W', new String[]{"#   #", "#   #", "#   #", "#   #", "# # #", "## ##", "#   #"});
        m.put('X', new String[]{"#   #", "#   #", " # # ", "  #  ", " # # ", "#   #", "#   #"});
        m.put('Y', new String[]{"#   #", "#   #", " # # ", "  #  ", "  #  ", "  #  ", "  #  "});
        m.put('Z', new String[]{"#####", "    #", "   # ", "  #  ", " #   ", "#    ", "#####"});

        // Lowercase a-z
        m.put('a', new String[]{"     ", "     ", " ### ", "    #", " ####", "#   #", " ####"});
        m.put('b', new String[]{"#    ", "#    ", "#### ", "#   #", "#   #", "#   #", "#### "});
        m.put('c', new String[]{"     ", "     ", " ### ", "#   #", "#    ", "#   #", " ### "});
        m.put('d', new String[]{"    #", "    #", " ####", "#   #", "#   #", "#   #", " ####"});
        m.put('e', new String[]{"     ", "     ", " ### ", "#   #", "#####", "#    ", " ### "});
        m.put('f', new String[]{"  ##", " #  ", "####", " #  ", " #  ", " #  ", " #  "});
        m.put('g', new String[]{"     ", " ####", "#   #", "#   #", " ####", "    #", " ### "});
        m.put('h', new String[]{"#    ", "#    ", "#### ", "#   #", "#   #", "#   #", "#   #"});
        m.put('i', new String[]{"#", " ", "#", "#", "#", "#", "#"});
        m.put('j', new String[]{"  #", "   ", "  #", "  #", "  #", "# #", " # "});
        m.put('k', new String[]{"#   ", "#  #", "# # ", "##  ", "# # ", "#  #", "#  #"});
        m.put('l', new String[]{"##", " #", " #", " #", " #", " #", " #"});
        m.put('m', new String[]{"     ", "     ", "## # ", "# # #", "# # #", "#   #", "#   #"});
        m.put('n', new String[]{"     ", "     ", "#### ", "#   #", "#   #", "#   #", "#   #"});
        m.put('o', new String[]{"     ", "     ", " ### ", "#   #", "#   #", "#   #", " ### "});
        m.put('p', new String[]{"     ", "#### ", "#   #", "#   #", "#### ", "#    ", "#    "});
        m.put('q', new String[]{"     ", " ####", "#   #", "#   #", " ####", "    #", "    #"});
        m.put('r', new String[]{"    ", "    ", "# ##", "##  ", "#   ", "#   ", "#   "});
        m.put('s', new String[]{"     ", "     ", " ####", "#    ", " ### ", "    #", "#### "});
        m.put('t', new String[]{" #  ", " #  ", "####", " #  ", " #  ", " #  ", "  ##"});
        m.put('u', new String[]{"     ", "     ", "#   #", "#   #", "#   #", "#   #", " ####"});
        m.put('v', new String[]{"     ", "     ", "#   #", "#   #", "#   #", " # # ", "  #  "});
        m.put('w', new String[]{"     ", "     ", "#   #", "#   #", "# # #", "# # #", " # # "});
        m.put('x', new String[]{"     ", "     ", "#   #", " # # ", "  #  ", " # # ", "#   #"});
        m.put('y', new String[]{"     ", "#   #", "#   #", " ####", "    #", "   # ", " ##  "});
        m.put('z', new String[]{"     ", "     ", "#####", "   # ", "  #  ", " #   ", "#####"});

        // Nordic letters
        m.put('Ä', new String[]{"#   #", " ### ", "#   #", "#####", "#   #", "#   #", "#   #"});
        m.put('Ö', new String[]{"#   #", " ### ", "#   #", "#   #", "#   #", "#   #", " ### "});
        m.put('Å', new String[]{"  #  ", " ### ", "#   #", "#####", "#   #", "#   #", "#   #"});
        m.put('ä', new String[]{" # # ", "     ", " ### ", "    #", " ####", "#   #", " ####"});
        m.put('ö', new String[]{" # # ", "     ", " ### ", "#   #", "#   #", "#   #", " ### "});
        m.put('å', new String[]{"  #  ", "     ", " ### ", "    #", " ####", "#   #", " ####"});

        return m;
    }
}
