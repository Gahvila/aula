package net.gahvila.aula.minigames.kokkikerho.audio;

import net.gahvila.aula.core.AulaLang;
import net.gahvila.gahvilacore.Music.teto.TetoSpeech;
import net.gahvila.gahvilacore.actionbar.ActionBarPriority;
import net.gahvila.gahvilacore.i18n.Language;
import net.gahvila.gahvilacore.minestom.GahvilaCoreMinestom;
import net.gahvila.gahvilacore.minestom.actionbar.MinestomActionBarManager;
import net.gahvila.gahvilacore.minestom.teto.MinestomTetoSpeech;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.minestom.server.MinecraftServer;
import net.minestom.server.command.CommandSender;
import net.minestom.server.component.DataComponents;
import net.minestom.server.entity.Player;
import net.minestom.server.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Centralizes Kokkikerho chat/actionbar messages and GahvilaCore Teto speech synthesis.
 */
public final class KokkikerhoSpeech {

    private static final int DEFAULT_ACTIONBAR_TICKS = 90;
    private static final int ITEM_ACTIONBAR_TICKS = 50;
    private static final Pattern TIME_PATTERN = Pattern.compile("\\b(\\d{1,2}):(\\d{2})\\b");

    private static volatile @Nullable GahvilaCoreMinestom core;

    private KokkikerhoSpeech() {
    }

    public static void setCore(@Nullable GahvilaCoreMinestom core) {
        KokkikerhoSpeech.core = core;
    }

    public static void send(CommandSender recipient, String miniMessage) {
        Component component = toMM(miniMessage);
        recipient.sendMessage(component);
        if (recipient instanceof Player player) {
            speakComponent(player, component);
        }
    }

    public static void send(CommandSender recipient, String fiMiniMessage, String enMiniMessage) {
        send(recipient, AulaLang.pick(recipient, fiMiniMessage, enMiniMessage));
    }

    public static void actionBar(CommandSender recipient, String miniMessage) {
        Component component = toMM(miniMessage);
        if (recipient instanceof Player player) {
            sendHeldActionBar(player, component, DEFAULT_ACTIONBAR_TICKS);
            speakComponent(player, component);
        } else {
            recipient.sendMessage(component);
        }
    }

    public static void actionBar(CommandSender recipient, String fiMiniMessage, String enMiniMessage) {
        actionBar(recipient, AulaLang.pick(recipient, fiMiniMessage, enMiniMessage));
    }

    public static void broadcast(Collection<UUID> playerIds, String miniMessage) {
        Component component = toMM(miniMessage);
        List<Player> recipients = new ArrayList<>();
        for (UUID id : playerIds) {
            Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(id);
            if (player != null && player.isOnline()) {
                player.sendMessage(component);
                recipients.add(player);
            }
        }
        if (!recipients.isEmpty()) {
            speakComponent(Audience.audience(recipients), component);
        }
    }

    public static void broadcast(Collection<UUID> playerIds, String fiMiniMessage, String enMiniMessage) {
        Component fiComp = toMM(fiMiniMessage);
        Component enComp = toMM(enMiniMessage);
        List<Player> fiRecipients = new ArrayList<>();
        List<Player> enRecipients = new ArrayList<>();
        for (UUID id : playerIds) {
            Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(id);
            if (player != null && player.isOnline()) {
                if (AulaLang.lang(player) == Language.EN) {
                    player.sendMessage(enComp);
                    enRecipients.add(player);
                } else {
                    player.sendMessage(fiComp);
                    fiRecipients.add(player);
                }
            }
        }
        if (!fiRecipients.isEmpty()) {
            speakComponent(Audience.audience(fiRecipients), fiComp);
        }
        if (!enRecipients.isEmpty()) {
            speakComponent(Audience.audience(enRecipients), enComp);
        }
    }

    public static void broadcastActionBar(Collection<UUID> playerIds, String miniMessage) {
        broadcastActionBar(playerIds, miniMessage, true);
    }

    public static void broadcastActionBar(Collection<UUID> playerIds, String fiMiniMessage, String enMiniMessage) {
        broadcastActionBar(playerIds, fiMiniMessage, enMiniMessage, true);
    }

    public static void broadcastActionBar(Collection<UUID> playerIds, String miniMessage, boolean speak) {
        Component component = toMM(miniMessage);
        List<Player> recipients = new ArrayList<>();
        for (UUID id : playerIds) {
            Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(id);
            if (player != null && player.isOnline()) {
                sendHeldActionBar(player, component, DEFAULT_ACTIONBAR_TICKS);
                recipients.add(player);
            }
        }
        if (speak && !recipients.isEmpty()) {
            speakComponent(Audience.audience(recipients), component);
        }
    }

    public static void broadcastActionBar(Collection<UUID> playerIds, String fiMiniMessage, String enMiniMessage, boolean speak) {
        Component fiComp = toMM(fiMiniMessage);
        Component enComp = toMM(enMiniMessage);
        List<Player> fiRecipients = new ArrayList<>();
        List<Player> enRecipients = new ArrayList<>();
        for (UUID id : playerIds) {
            Player player = MinecraftServer.getConnectionManager().getOnlinePlayerByUuid(id);
            if (player != null && player.isOnline()) {
                if (AulaLang.lang(player) == Language.EN) {
                    sendHeldActionBar(player, enComp, DEFAULT_ACTIONBAR_TICKS);
                    enRecipients.add(player);
                } else {
                    sendHeldActionBar(player, fiComp, DEFAULT_ACTIONBAR_TICKS);
                    fiRecipients.add(player);
                }
            }
        }
        if (speak) {
            if (!fiRecipients.isEmpty()) {
                speakComponent(Audience.audience(fiRecipients), fiComp);
            }
            if (!enRecipients.isEmpty()) {
                speakComponent(Audience.audience(enRecipients), enComp);
            }
        }
    }

    public static void speakOnly(Collection<Player> players, String miniMessage) {
        if (players.isEmpty()) {
            return;
        }
        speakComponent(Audience.audience(players), toMM(miniMessage));
    }

    public static void speakOnly(Collection<Player> players, String fiMiniMessage, String enMiniMessage) {
        if (players.isEmpty()) {
            return;
        }
        List<Player> fi = new ArrayList<>();
        List<Player> en = new ArrayList<>();
        for (Player p : players) {
            if (AulaLang.lang(p) == Language.EN) {
                en.add(p);
            } else {
                fi.add(p);
            }
        }
        if (!fi.isEmpty()) {
            speakComponent(Audience.audience(fi), toMM(fiMiniMessage));
        }
        if (!en.isEmpty()) {
            speakComponent(Audience.audience(en), toMM(enMiniMessage));
        }
    }

    public static void speakItemName(Player player, @Nullable ItemStack item) {
        if (player == null || !player.isOnline() || item == null || item.isAir()) {
            return;
        }
        String plainName = null;
        Component customName = item.get(DataComponents.CUSTOM_NAME);
        Component itemName = item.get(DataComponents.ITEM_NAME);
        if (customName != null) {
            plainName = PlainTextComponentSerializer.plainText().serialize(customName);
        } else if (itemName != null) {
            plainName = PlainTextComponentSerializer.plainText().serialize(itemName);
        }
        if (plainName == null || plainName.isBlank()) {
            plainName = item.material().key().value().replace('_', ' ');
        }
        showActionBar(
                player,
                "kokkikerho:item",
                ActionBarPriority.NORMAL,
                toMM("<#7AD192>+ <white>" + plainName + "</white></#7AD192>"),
                ITEM_ACTIONBAR_TICKS * 50L
        );
        speakPlain(player, plainName);
    }

    public static void sendHeldActionBar(Player player, Component component, int durationTicks) {
        showActionBar(player, "kokkikerho:alert", ActionBarPriority.HIGH, component, Math.max(0L, durationTicks) * 50L);
    }

    public static void showActionBar(
            Player player,
            String channelId,
            ActionBarPriority priority,
            Component component,
            long durationMs
    ) {
        if (player == null || !player.isOnline()) {
            return;
        }
        GahvilaCoreMinestom resolved = core != null ? core : GahvilaCoreMinestom.getInstance();
        MinestomActionBarManager mgr = resolved != null ? resolved.getActionBarManager() : null;
        if (mgr != null) {
            mgr.show(player, channelId, priority, component, durationMs);
        } else {
            player.sendActionBar(component);
        }
    }

    public static void speakComponent(Audience audience, Component component) {
        String plain = PlainTextComponentSerializer.plainText().serialize(component);
        speakPlain(audience, plain);
    }

    public static void speakPlain(Audience audience, String plain) {
        String spoken = sanitizeForSpeech(plain);
        if (spoken.isEmpty()) {
            return;
        }
        MinestomTetoSpeech teto = core != null ? core.getTetoSpeech() : null;
        if (teto != null) {
            if (!teto.hasSpeakableUnits(spoken)) {
                return;
            }
            teto.speak(audience, spoken);
            return;
        }
        if (TetoSpeech.isAvailable() && TetoSpeech.hasSpeakableUnits(spoken)) {
            TetoSpeech.speak(audience, spoken);
        }
    }

    private static String sanitizeForSpeech(String plain) {
        if (plain == null || plain.isBlank()) {
            return "";
        }
        String formatted = formatTimesForSpeech(plain);
        return formatted
                .replace("Kokkikerho »", "")
                .replace("→", ", ")
                .replace("|", ", ")
                .replace("»", " ")
                .replace("#", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String formatTimesForSpeech(String text) {
        Matcher matcher = TIME_PATTERN.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (matcher.find()) {
            int mins = Integer.parseInt(matcher.group(1));
            int secs = Integer.parseInt(matcher.group(2));
            String replacement;
            if (mins == 0) {
                replacement = secs + (secs == 1 ? " sekunti" : " sekuntia");
            } else if (secs == 0) {
                replacement = mins + (mins == 1 ? " minuutti" : " minuuttia");
            } else {
                replacement = mins + (mins == 1 ? " minuutti " : " minuuttia ")
                        + secs + (secs == 1 ? " sekunti" : " sekuntia");
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }
}
