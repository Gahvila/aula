package net.gahvila.aula.core;

import net.gahvila.gahvilacore.minestom.permission.GahvilaCorePermissions;
import net.gahvila.gahvilacore.minestom.permission.MinestomPermissionProvider;
import net.minestom.server.command.CommandSender;

import java.util.List;

/**
 * Thin Aula permission adapter backed by GahvilaCore's {@link MinestomPermissionProvider}.
 */
public final class AulaPermissions {

    public static final String PERM_ADMIN = "aula.admin";
    public static final String PERM_BYPASS = "aula.bypass";
    public static final String PERM_KOKKIKERHO_ADMIN = "kokkikerho.admin";

    public static final List<String> ALL_PERMISSIONS = List.of(
            PERM_ADMIN,
            PERM_BYPASS,
            PERM_KOKKIKERHO_ADMIN
    );

    private final MinestomPermissionProvider provider;

    public AulaPermissions(MinestomPermissionProvider provider) {
        this.provider = provider != null ? provider : MinestomPermissionProvider.defaultProvider();
    }

    public boolean isAdmin(CommandSender sender) {
        return provider.hasPermission(sender, PERM_ADMIN)
                || provider.hasPermission(sender, GahvilaCorePermissions.COMMAND_ADMIN)
                || provider.hasPermission(sender, GahvilaCorePermissions.SERVER_ADMIN);
    }

    public boolean hasPermission(CommandSender sender, String permission) {
        return provider.hasPermission(sender, permission);
    }
}
