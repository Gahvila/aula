package net.gahvila.aula.serverselector;

import net.kyori.adventure.sound.Sound;
import net.minestom.server.command.builder.Command;
import net.minestom.server.entity.Player;
import net.minestom.server.sound.SoundEvent;

public class ServerSelectorCommand extends Command {

    public ServerSelectorCommand(ServerSelectorMenu serverSelectorMenu) {
        super("serverselector");
        setDefaultExecutor((sender, context) -> {
            if (sender instanceof Player player) {
                player.playSound(Sound.sound(SoundEvent.ENTITY_LLAMA_SWAG, Sound.Source.MASTER, 0.6f, 1.0f));
                serverSelectorMenu.show(player);
            }
        });
    }
}
