package net.gahvila.aula.minigames.kokkikerho.model;

import net.gahvila.gahvilacore.i18n.Language;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;

/**
 * Interactive cooking and assembly station types used in Kokkikerho.
 */
public enum KokkikerhoLoc {
    NUOTIO("Leirinuotio", "Campfire", "<gold>Paistuu...</gold>", "<gold>Frying...</gold>", true, 5.0, 4.0, 0),
    LEIKKUULAUTA("Leikkuulauta", "Cutting Board", "<yellow>Pilkotaan...</yellow>", "<yellow>Chopping...</yellow>", false, 0.0, 0.0, 5),
    KATTILA("Kattila", "Pot", "<aqua>Kiehuu...</aqua>", "<aqua>Boiling...</aqua>", true, 5.0, 5.0, 0),
    UUNI("Uuni", "Oven", "<gold>Paistuu uunissa...</gold>", "<gold>Baking...</gold>", true, 6.0, 4.0, 0),
    KOKOONPANO("Kokoonpanopöytä", "Assembly Table", "<green>Kokoonpano</green>", "<green>Assembly</green>", false, 0.0, 0.0, 0);

    private final String finnishName;
    private final String englishName;
    private final String activeActionLabel;
    private final String englishActionLabel;
    private final boolean timed;
    private final double defaultCookSeconds;
    private final double defaultBurnSeconds;
    private final int defaultChops;

    KokkikerhoLoc(
            String finnishName,
            String englishName,
            String activeActionLabel,
            String englishActionLabel,
            boolean timed,
            double defaultCookSeconds,
            double defaultBurnSeconds,
            int defaultChops
    ) {
        this.finnishName = finnishName;
        this.englishName = englishName;
        this.activeActionLabel = activeActionLabel;
        this.englishActionLabel = englishActionLabel;
        this.timed = timed;
        this.defaultCookSeconds = defaultCookSeconds;
        this.defaultBurnSeconds = defaultBurnSeconds;
        this.defaultChops = defaultChops;
    }

    public String getFinnishName() {
        return finnishName;
    }

    public String getDisplayName(Language lang) {
        return lang == Language.EN ? englishName : finnishName;
    }

    public String getActiveActionLabel() {
        return activeActionLabel;
    }

    public String getActiveActionLabel(Language lang) {
        return lang == Language.EN ? englishActionLabel : activeActionLabel;
    }

    public boolean isTimed() {
        return timed;
    }

    public boolean isCuttingBoard() {
        return this == LEIKKUULAUTA;
    }

    public boolean isAssembly() {
        return this == KOKOONPANO;
    }

    public double getDefaultCookSeconds() {
        return defaultCookSeconds;
    }

    public double getDefaultBurnSeconds() {
        return defaultBurnSeconds;
    }

    public int getDefaultChops() {
        return defaultChops;
    }

    public static @Nullable KokkikerhoLoc fromInput(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        try {
            return valueOf(input.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
