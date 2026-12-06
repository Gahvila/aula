package net.gahvila.aula.serverselector;

import net.gahvila.aula.core.AulaLang;
import net.gahvila.gahvilacore.i18n.GahvilaLang;
import net.gahvila.gahvilacore.i18n.LangKey;
import net.gahvila.gahvilacore.i18n.Language;
import net.gahvila.gahvilacore.minestom.plugin.ServerTelemetry;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.dialog.Dialog;
import net.minestom.server.dialog.DialogAction;
import net.minestom.server.dialog.DialogActionButton;
import net.minestom.server.dialog.DialogAfterAction;
import net.minestom.server.dialog.DialogBody;
import net.minestom.server.dialog.DialogMetadata;
import net.minestom.server.entity.Player;
import net.minestom.server.event.Event;
import net.minestom.server.event.EventNode;
import net.minestom.server.event.player.PlayerCustomClickEvent;
import net.minestom.server.network.packet.server.common.PluginMessagePacket;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static net.gahvila.aula.core.MiniMessageUtils.toMM;

/**
 * Minestom 26.3 native Dialog server selector matching the Paper Aula menu.
 */
public class ServerSelectorMenu {

    private static final Logger LOGGER = LoggerFactory.getLogger(ServerSelectorMenu.class);

    private static final Key KEY_SURVIVAL = Key.key("aula", "selector/survival");
    private static final Key KEY_LUOVA = Key.key("aula", "selector/luova");
    private static final Key KEY_KOKKIKERHO = Key.key("aula", "selector/kokkikerho");

    private final Map<Language, Dialog> dialogs = new EnumMap<>(Language.class);
    private volatile @Nullable ServerTelemetry telemetry;

    public ServerSelectorMenu() {
        for (Language lang : Language.values()) {
            dialogs.put(lang, createServerSelectorDialog(lang));
        }
    }

    public void setTelemetry(@Nullable ServerTelemetry telemetry) {
        this.telemetry = telemetry;
    }

    public void register(EventNode<Event> events) {
        events.addListener(PlayerCustomClickEvent.class, event -> {
            Key key = event.getKey();
            Player player = event.getPlayer();
            if (KEY_SURVIVAL.equals(key)) {
                sendBungeeConnect(player, "Survival");
            } else if (KEY_LUOVA.equals(key)) {
                sendBungeeConnect(player, "Luova");
            } else if (KEY_KOKKIKERHO.equals(key)) {
                player.teleport(new Pos(-2.0, 66.0, -60.5, 0f, 0f));
            }
        });
    }

    public void show(Player player) {
        Language lang = AulaLang.lang(player);
        Dialog dialog = dialogs.getOrDefault(lang, dialogs.get(Language.DEFAULT));
        if (dialog != null) {
            player.showDialog(dialog);
        }
    }

    private Dialog createServerSelectorDialog(Language lang) {
        Component clickToJoin = AulaLang.mm(lang, "<white>Klikkaa liittyäksesi", "<white>Click to join");
        DialogMetadata metadata = new DialogMetadata(
                AulaLang.mm(lang, "<b>Palvelinvalikko</b>", "<b>Server Menu</b>"),
                null,
                true,
                false,
                DialogAfterAction.CLOSE,
                List.of(
                        new DialogBody.PlainMessage(
                                AulaLang.mm(lang,
                                        "Valitse pelimuoto mihin haluat liittyä",
                                        "Choose the gamemode you want to join"),
                                DialogBody.PlainMessage.DEFAULT_WIDTH
                        ),
                        new DialogBody.PlainMessage(
                                toMM("<st>                                           </st>"),
                                DialogBody.PlainMessage.DEFAULT_WIDTH
                        )
                ),
                List.of()
        );

        List<DialogActionButton> buttons = List.of(
                new DialogActionButton(
                        toMM("<#85FF00><b>Survival</b></#85FF00>"),
                        clickToJoin,
                        DialogActionButton.DEFAULT_WIDTH,
                        new DialogAction.Custom(KEY_SURVIVAL, null)
                ),
                new DialogActionButton(
                        toMM("<gold><b>Luova</b></gold>"),
                        clickToJoin,
                        DialogActionButton.DEFAULT_WIDTH,
                        new DialogAction.Custom(KEY_LUOVA, null)
                ),
                new DialogActionButton(
                        toMM("<#7AD192><b>Kokkikerho</b></#7AD192>"),
                        clickToJoin,
                        DialogActionButton.DEFAULT_WIDTH,
                        new DialogAction.Custom(KEY_KOKKIKERHO, null)
                )
        );

        DialogActionButton exitButton = new DialogActionButton(
                GahvilaLang.plain(lang, LangKey.UI_CLOSE_MENU),
                null,
                DialogActionButton.DEFAULT_WIDTH,
                null
        );

        return new Dialog.MultiAction(metadata, buttons, exitButton, 1);
    }

    private void sendBungeeConnect(Player player, String serverName) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeUTF("Connect");
            out.writeUTF(serverName);
            player.sendPacket(new PluginMessagePacket("bungeecord:main", baos.toByteArray()));
            ServerTelemetry telemetryRef = this.telemetry;
            if (telemetryRef != null) {
                telemetryRef.logServerTransfer(player, serverName, "ServerSelector");
            }
        } catch (IOException ex) {
            LOGGER.warn("Failed to send BungeeCord Connect '{}' for {}: {}", serverName, player.getUsername(), ex.getMessage());
        }
    }
}
