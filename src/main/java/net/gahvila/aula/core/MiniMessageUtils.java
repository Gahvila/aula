package net.gahvila.aula.core;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.minimessage.MiniMessage;

/**
 * Adventure MiniMessage helpers matching GahvilaCore's MiniMessageUtils contract.
 */
public final class MiniMessageUtils {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private MiniMessageUtils() {
    }

    public static Component toMM(String input) {
        if (input == null || input.isEmpty()) {
            return Component.empty();
        }
        return MM.deserialize(input);
    }

    public static Component toUndecoratedMM(String input) {
        return toMM(input).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}
