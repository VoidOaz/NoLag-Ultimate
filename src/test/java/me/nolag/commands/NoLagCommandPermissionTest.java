package me.nolag.commands;

import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NoLagCommandPermissionTest {

    private static CommandSender senderWithPermissions(Set<String> granted) {
        return (CommandSender) Proxy.newProxyInstance(
                CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class},
                (proxy, method, args) -> {
                    if ("hasPermission".equals(method.getName()) && args != null && args.length == 1 && args[0] instanceof String perm) {
                        return granted.contains(perm);
                    }
                    if ("getName".equals(method.getName())) {
                        return "TestSender";
                    }
                    Class<?> returnType = method.getReturnType();
                    if (returnType == boolean.class) {
                        return false;
                    }
                    if (returnType == int.class) {
                        return 0;
                    }
                    return null;
                }
        );
    }

    @Test
    void requiresNolagUseOrAdminBasePermission() {
        assertFalse(NoLagCommand.hasBaseCommandPermission(null));
        assertFalse(NoLagCommand.hasBaseCommandPermission(senderWithPermissions(Set.of())));
        assertFalse(NoLagCommand.hasBaseCommandPermission(senderWithPermissions(Set.of("nolag.tps"))));
        assertTrue(NoLagCommand.hasBaseCommandPermission(senderWithPermissions(Set.of("nolag.use"))));
        assertTrue(NoLagCommand.hasBaseCommandPermission(senderWithPermissions(Set.of("nolag.admin"))));
    }
}
