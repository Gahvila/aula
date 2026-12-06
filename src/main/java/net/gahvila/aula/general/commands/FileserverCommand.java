package net.gahvila.aula.general.commands;

import net.gahvila.aula.core.AulaLang;
import net.minestom.server.command.builder.Command;

public class FileserverCommand extends Command {

    public FileserverCommand() {
        super("latauspalvelin");
        setDefaultExecutor((sender, context) -> {
            sender.sendMessage(AulaLang.mm(sender,
                    "<white>Gahvilan latauspalvelimen tunnukset</white> <dark_gray>(<yellow>https://download.gahvila.net</yellow></dark_gray><white>)</white>",
                    "<white>Gahvila download server credentials</white> <dark_gray>(<yellow>https://download.gahvila.net</yellow></dark_gray><white>)</white>"));
            sender.sendMessage(AulaLang.mm(sender,
                    "<white>Käyttäjänimi:</white> <yellow>gahvila</yellow>",
                    "<white>Username:</white> <yellow>gahvila</yellow>"));
            sender.sendMessage(AulaLang.mm(sender,
                    "<white>Salasana:</white> <yellow>gahvilafiles</yellow>",
                    "<white>Password:</white> <yellow>gahvilafiles</yellow>"));
        });
    }
}
