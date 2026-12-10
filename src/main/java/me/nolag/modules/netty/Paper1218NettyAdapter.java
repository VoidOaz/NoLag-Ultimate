package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import me.nolag.NoLag;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

final class Paper1218NettyAdapter implements NettyServerAdapter {
    private static final long RETRY_INTERVAL_NANOS = 30_000_000_000L;

    private final NoLag plugin;
    private final Logger logger;

    private volatile ResolvedBindings bindings;
    private volatile long lastInitializationAttemptNanos = Long.MIN_VALUE;

    private record ResolvedBindings(
            Method craftServerGetServer,
            Method minecraftServerGetConnection,
            Method craftPlayerGetHandle,
            Field playerConnectionField,
            Field networkManagerField,
            Field channelField,
            List<Field> listenerListFields
    ) {
    }

    Paper1218NettyAdapter(NoLag plugin, Logger logger) {
        this.plugin = plugin;
        this.logger = logger;
        initialize();
    }

    @Override
    public Channel getPlayerChannel(Player player) {
        if (player == null || !ensureInitialized()) {
            return null;
        }
        ResolvedBindings current = this.bindings;
        if (current == null) {
            return null;
        }

        try {
            Object serverPlayer = current.craftPlayerGetHandle().invoke(player);
            if (serverPlayer == null) {
                return null;
            }

            Object connection = current.playerConnectionField().get(serverPlayer);
            if (connection == null) {
                return null;
            }

            Object networkManager = current.networkManagerField() == null
                    ? connection
                    : current.networkManagerField().get(connection);
            if (networkManager == null) {
                return null;
            }

            Object channel = current.channelField().get(networkManager);
            return channel instanceof Channel nettyChannel ? nettyChannel : null;
        } catch (InvocationTargetException exception) {
            rethrowFatal(exception.getCause());
            logger.log(Level.FINE, "[NoLag-Netty] Player channel lookup failed for " + player.getName(), exception.getCause());
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            logger.log(Level.FINE, "[NoLag-Netty] Player channel lookup failed for " + player.getName(), exception);
            return null;
        }
    }

    @Override
    public List<ChannelFuture> findListenerChannels() {
        if (!ensureInitialized()) {
            return List.of();
        }
        ResolvedBindings current = this.bindings;
        if (current == null
                || current.craftServerGetServer() == null
                || current.minecraftServerGetConnection() == null
                || current.listenerListFields().isEmpty()) {
            return List.of();
        }

        try {
            Object minecraftServer = current.craftServerGetServer().invoke(plugin.getServer());
            if (minecraftServer == null) {
                return List.of();
            }

            Object connection = current.minecraftServerGetConnection().invoke(minecraftServer);
            if (connection == null) {
                return List.of();
            }

            List<ChannelFuture> result = new ArrayList<>();
            for (Field field : current.listenerListFields()) {
                Object value;
                try {
                    value = field.get(connection);
                } catch (ReflectiveOperationException | RuntimeException exception) {
                    logger.log(Level.FINEST, "[NoLag-Netty] Skipping an inaccessible listener field", exception);
                    continue;
                }

                if (!(value instanceof List<?> candidates)) {
                    continue;
                }

                Object[] snapshot;
                if (candidates instanceof CopyOnWriteArrayList<?>) {
                    snapshot = candidates.toArray();
                } else {
                    synchronized (candidates) {
                        snapshot = candidates.toArray();
                    }
                }
                for (Object candidate : snapshot) {
                    if (candidate instanceof ChannelFuture future) {
                        Channel channel = future.channel();
                        if (channel != null && channel.parent() == null && channel.isOpen()) {
                            result.add(future);
                        }
                    }
                }
            }
            return result;
        } catch (InvocationTargetException exception) {
            rethrowFatal(exception.getCause());
            logger.log(Level.FINE, "[NoLag-Netty] Listener channel discovery failed", exception.getCause());
            return List.of();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            logger.log(Level.FINE, "[NoLag-Netty] Listener channel discovery failed", exception);
            return List.of();
        }
    }

    @Override
    public boolean isAvailable() {
        return ensureInitialized();
    }

    private boolean ensureInitialized() {
        if (bindings != null) {
            return true;
        }
        long now = System.nanoTime();
        long lastAttempt = lastInitializationAttemptNanos;
        if (lastAttempt != Long.MIN_VALUE && now - lastAttempt < RETRY_INTERVAL_NANOS) {
            return false;
        }
        synchronized (this) {
            if (bindings != null) {
                return true;
            }
            long syncLastAttempt = lastInitializationAttemptNanos;
            if (syncLastAttempt != Long.MIN_VALUE && System.nanoTime() - syncLastAttempt < RETRY_INTERVAL_NANOS) {
                return false;
            }
            initialize();
            return bindings != null;
        }
    }

    private synchronized void initialize() {
        lastInitializationAttemptNanos = System.nanoTime();
        bindings = null;
        try {
            Class<?> serverClass = plugin.getServer().getClass();
            Method craftServerGetServer = findMethod(serverClass, "getServer");
            Method minecraftServerGetConnection = null;
            List<Field> listenerListFields = List.of();
            if (craftServerGetServer == null) {
                logger.fine("[NoLag-Netty] CraftServer#getServer was not found; early listener guard is unavailable.");
            } else {
                Class<?> minecraftServerClass = craftServerGetServer.getReturnType();
                minecraftServerGetConnection = findMethod(minecraftServerClass, "getConnection");
                if (minecraftServerGetConnection == null) {
                    logger.fine("[NoLag-Netty] MinecraftServer#getConnection was not found; early listener guard is unavailable.");
                } else {
                    Class<?> serverConnectionClass = minecraftServerGetConnection.getReturnType();
                    listenerListFields = findListFields(serverConnectionClass);
                    if (listenerListFields.isEmpty()) {
                        logger.fine("[NoLag-Netty] Server connection listener lists were not found; early listener guard is unavailable.");
                    }
                }
            }

            Class<?> craftPlayerClass = findCraftPlayerClass(serverClass);
            Method craftPlayerGetHandle = findMethod(craftPlayerClass, "getHandle");
            if (craftPlayerGetHandle == null) {
                throw new NoSuchMethodException("CraftPlayer#getHandle");
            }

            Class<?> serverPlayerClass = craftPlayerGetHandle.getReturnType();
            Field playerConnectionField = findField(serverPlayerClass,
                    field -> containsConnectionType(field.getType()),
                    "connection", "b", "c");
            if (playerConnectionField == null) {
                throw new NoSuchFieldException("Server player connection");
            }

            Class<?> packetListenerClass = playerConnectionField.getType();
            Field networkManagerField = findField(packetListenerClass,
                    field -> containsNetworkManagerType(field.getType()),
                    "connection", "networkManager", "a", "c", "e", "h");
            Class<?> channelOwnerClass = networkManagerField == null
                    ? packetListenerClass
                    : networkManagerField.getType();
            Field channelField = findField(channelOwnerClass,
                    field -> Channel.class.isAssignableFrom(field.getType()),
                    "channel", "m", "k", "n");
            if (channelField == null) {
                throw new NoSuchFieldException("Netty channel");
            }

            this.bindings = new ResolvedBindings(
                    craftServerGetServer,
                    minecraftServerGetConnection,
                    craftPlayerGetHandle,
                    playerConnectionField,
                    networkManagerField,
                    channelField,
                    listenerListFields
            );
            logger.fine("[NoLag-Netty] Paper 1.21.x / 26.x Netty adapter initialized.");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            logger.log(Level.WARNING, "[NoLag-Netty] Paper 1.21.x / 26.x Netty adapter could not initialize: "
                    + exception.getMessage(), exception);
        }
    }

    private static Class<?> findCraftPlayerClass(Class<?> serverClass) throws ClassNotFoundException {
        if (serverClass != null) {
            String serverPkg = serverClass.getPackageName();
            if (!serverPkg.isEmpty()) {
                try {
                    return Class.forName(serverPkg + ".entity.CraftPlayer");
                } catch (ClassNotFoundException ignored) {
                }
            }
        }
        try {
            return Class.forName("org.bukkit.craftbukkit.entity.CraftPlayer");
        } catch (ClassNotFoundException ignored) {
            for (Package serverPackage : Package.getPackages()) {
                String packageName = serverPackage.getName();
                if (!packageName.startsWith("org.bukkit.craftbukkit.")) {
                    continue;
                }
                try {
                    return Class.forName(packageName + ".entity.CraftPlayer");
                } catch (ClassNotFoundException ignoredVersionedPackage) {
                }
            }
            throw new ClassNotFoundException("CraftPlayer class was not found");
        }
    }

    private static Method findMethod(Class<?> type, String name) {
        if (type == null) {
            return null;
        }
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                Method method = current.getDeclaredMethod(name);
                try {
                    if (method.trySetAccessible() || Modifier.isPublic(method.getModifiers())) {
                        return method;
                    }
                } catch (RuntimeException ignored) {
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static List<Field> findListFields(Class<?> type) {
        List<Field> channelFutureLists = new ArrayList<>();
        List<Field> fallbackLists = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || !List.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                try {
                    if (field.trySetAccessible()) {
                        if (isChannelFutureListField(field)) {
                            channelFutureLists.add(field);
                        } else {
                            fallbackLists.add(field);
                        }
                    }
                } catch (RuntimeException ignored) {
                }
            }
        }
        return List.copyOf(!channelFutureLists.isEmpty() ? channelFutureLists : fallbackLists);
    }

    private static boolean isChannelFutureListField(Field field) {
        Type generic = field.getGenericType();
        if (generic instanceof ParameterizedType parameterized) {
            Type[] args = parameterized.getActualTypeArguments();
            return args.length == 1 && args[0] == ChannelFuture.class;
        }
        return false;
    }

    private static Field findField(Class<?> type, Predicate<Field> validator, String... preferredNames) {
        for (String name : preferredNames) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    if (validator.test(field) && field.trySetAccessible()) {
                        return field;
                    }
                } catch (NoSuchFieldException | RuntimeException ignored) {
                }
            }
        }

        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers()) && validator.test(field)) {
                    try {
                        if (field.trySetAccessible()) {
                            return field;
                        }
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static boolean containsConnectionType(Class<?> type) {
        if (type == null || type.isPrimitive() || type.isEnum() || type.isArray()
                || Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return false;
        }
        String name = type.getName();
        return name.contains("PacketListener") || name.contains("PlayerConnection") || name.contains("Connection");
    }

    private static boolean containsNetworkManagerType(Class<?> type) {
        if (type == null || type.isPrimitive() || type.isEnum() || type.isArray()
                || Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return false;
        }
        String name = type.getName();
        return name.contains("NetworkManager") || name.contains("Connection");
    }

    private static void rethrowFatal(Throwable cause) {
        if (cause instanceof Error error) {
            throw error;
        }
    }
}
