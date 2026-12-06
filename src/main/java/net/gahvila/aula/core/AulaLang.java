package net.gahvila.aula.core;

import net.gahvila.gahvilacore.i18n.GahvilaLang;
import net.gahvila.gahvilacore.i18n.LangKey;
import net.gahvila.gahvilacore.i18n.Language;
import net.kyori.adventure.text.Component;
import net.minestom.server.command.CommandSender;
import net.minestom.server.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Convenience localization facade for Aula backed by GahvilaCore's {@link GahvilaLang}.
 */
public final class AulaLang {

    private AulaLang() {
    }

    public static Language lang(@Nullable CommandSender sender) {
        return sender instanceof Player player ? GahvilaLang.get(player.getUuid()) : Language.DEFAULT;
    }

    public static Language lang(@Nullable Player player) {
        return player != null ? GahvilaLang.get(player.getUuid()) : Language.DEFAULT;
    }

    public static Language lang(@Nullable UUID uuid) {
        return GahvilaLang.get(uuid);
    }

    public static String pick(@Nullable Language language, String fi, String en) {
        return GahvilaLang.pick(language, fi, en);
    }

    public static String pick(@Nullable CommandSender sender, String fi, String en) {
        return lang(sender).pick(fi, en);
    }

    public static String pick(@Nullable Player player, String fi, String en) {
        return lang(player).pick(fi, en);
    }

    public static String pick(@Nullable UUID uuid, String fi, String en) {
        return GahvilaLang.pick(uuid, fi, en);
    }

    public static Component mm(@Nullable Language language, String fi, String en) {
        return toMM(pick(language, fi, en));
    }

    public static Component mm(@Nullable CommandSender sender, String fi, String en) {
        return toMM(pick(sender, fi, en));
    }

    public static Component mm(@Nullable Player player, String fi, String en) {
        return toMM(pick(player, fi, en));
    }

    public static Component mm(@Nullable UUID uuid, String fi, String en) {
        return toMM(pick(uuid, fi, en));
    }

    public static Component key(@Nullable CommandSender sender, LangKey key, Object... args) {
        return GahvilaLang.mm(lang(sender), key, args);
    }

    public static Component key(@Nullable Language language, LangKey key, Object... args) {
        return GahvilaLang.mm(language != null ? language : Language.DEFAULT, key, args);
    }

    public static String rawKey(@Nullable Language language, LangKey key, Object... args) {
        return GahvilaLang.raw(language != null ? language : Language.DEFAULT, key, args);
    }

    public static String escape(@Nullable String raw) {
        return GahvilaLang.escape(raw);
    }
}
