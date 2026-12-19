package me.nolag.modules.netty;

import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import me.nolag.NoLag;
import org.bukkit.entity.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;

final class Paper1218NettyAdapter implements NettyServerAdapter {
    private static final long RETRY_INTERVAL_NANOS = 30_000_000_000L;
    private static final MethodHandles.Lookup PUBLIC_LOOKUP = MethodHandles.publicLookup();
    private static final MethodHandles.Lookup PRIVATE_LOOKUP = MethodHandles.lookup();
    private static final MethodType OBJECT_TO_OBJECT = MethodType.methodType(Object.class, Object.class);

    private final NoLag plugin;
    private final Logger logger;

    private final Map<UUID, Channel> channelCache = new ConcurrentHashMap<>();
    private volatile ResolvedBindings bindings;
    private volatile long lastInitializationAttemptNanos = Long.MIN_VALUE;
    private final AtomicBoolean loggedPlayerLookupFailure = new AtomicBoolean();
    private final AtomicBoolean loggedListenerDiscoveryFailure = new AtomicBoolean();

    private record ResolvedBindings(
            MethodHandle craftServerGetServer,
            MethodHandle minecraftServerGetConnection,
            MethodHandle craftPlayerGetHandle,
            MethodHandle playerConnectionGetter,
            MethodHandle networkManagerGetter,
            MethodHandle channelGetter,
            List<MethodHandle> listenerListGetters
    ) {
    }

    Paper1218NettyAdapter(NoLag plugin, Logger logger) {
        this.plugin = plugin;
        this.logger = logger;
        initialize();
    }

    @Override
    public Channel getPlayerChannel(Player player) {
        if (player == null) {
            return null;
        }
        UUID playerId = player.getUniqueId();
        Channel cached = channelCache.get(playerId);
        if (cached != null) {
            if (cached.isOpen() && cached.isRegistered()) {
                return cached;
            }
            channelCache.remove(playerId, cached);
        }
        if (!ensureInitialized()) {
            return null;
        }
        ResolvedBindings current = this.bindings;
        if (current == null) {
            return null;
        }

        try {
            Object serverPlayer = current.craftPlayerGetHandle().invokeExact((Object) player);
            if (serverPlayer == null) {
                return null;
            }

            Object connection = current.playerConnectionGetter().invokeExact(serverPlayer);
            if (connection == null) {
                return null;
            }

            Object networkManager = current.networkManagerGetter() == null
                    ? connection
                    : current.networkManagerGetter().invokeExact(connection);
            if (networkManager == null) {
                return null;
            }

            Object channel = current.channelGetter().invokeExact(networkManager);
            if (!(channel instanceof Channel nettyChannel)) {
                return null;
            }
            if (nettyChannel.isOpen()) {
                Channel previous = channelCache.put(playerId, nettyChannel);
                if (previous != nettyChannel) {
                    nettyChannel.closeFuture().addListener(ignored -> channelCache.remove(playerId, nettyChannel));
                }
            }
            return nettyChannel;
        } catch (Throwable throwable) {
            if (throwable instanceof Error error) {
                throw error;
            }
            Level level = loggedPlayerLookupFailure.compareAndSet(false, true) ? Level.WARNING : Level.FINE;
            logger.log(level, "[NoLag-Netty] Player channel lookup failed for " + player.getName(), throwable);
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
                || current.listenerListGetters().isEmpty()) {
            return List.of();
        }

        try {
            Object minecraftServer = current.craftServerGetServer().invokeExact((Object) plugin.getServer());
            if (minecraftServer == null) {
                return List.of();
            }

            Object connection = current.minecraftServerGetConnection().invokeExact(minecraftServer);
            if (connection == null) {
                return List.of();
            }

            List<ChannelFuture> result = new ArrayList<>();
            for (MethodHandle getter : current.listenerListGetters()) {
                Object value;
                try {
                    value = getter.invokeExact(connection);
                } catch (Throwable throwable) {
                    if (throwable instanceof Error error) {
                        throw error;
                    }
                    logger.log(Level.FINEST, "[NoLag-Netty] Skipping an inaccessible listener field", throwable);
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
        } catch (Throwable throwable) {
            if (throwable instanceof Error error) {
                throw error;
            }
            Level level = loggedListenerDiscoveryFailure.compareAndSet(false, true) ? Level.WARNING : Level.FINE;
            logger.log(level, "[NoLag-Netty] Listener channel discovery failed", throwable);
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
            Method craftServerGetServerMethod = findMethod(serverClass, "getServer");
            MethodHandle craftServerGetServer = null;
            MethodHandle minecraftServerGetConnection = null;
            List<MethodHandle> listenerListGetters = List.of();
            if (craftServerGetServerMethod == null) {
                logger.warning("[NoLag-Netty] CraftServer#getServer was not found; early listener guard is unavailable.");
            } else {
                craftServerGetServer = unreflectMethod(craftServerGetServerMethod).asType(OBJECT_TO_OBJECT);
                Class<?> minecraftServerClass = craftServerGetServerMethod.getReturnType();
                Method getConnectionMethod = findMethod(minecraftServerClass, "getConnection");
                if (getConnectionMethod == null) {
                    logger.warning("[NoLag-Netty] MinecraftServer#getConnection was not found; early listener guard is unavailable.");
                } else {
                    minecraftServerGetConnection = unreflectMethod(getConnectionMethod).asType(OBJECT_TO_OBJECT);
                    Class<?> serverConnectionClass = getConnectionMethod.getReturnType();
                    List<Field> listenerListFields = findListFields(serverConnectionClass);
                    if (listenerListFields.isEmpty()) {
                        logger.warning("[NoLag-Netty] Server connection listener lists were not found; early listener guard is unavailable.");
                    } else {
                        List<MethodHandle> getters = new ArrayList<>(listenerListFields.size());
                        for (Field field : listenerListFields) {
                            getters.add(PRIVATE_LOOKUP.unreflectGetter(field).asType(OBJECT_TO_OBJECT));
                        }
                        listenerListGetters = List.copyOf(getters);
                    }
                }
            }

            Class<?> craftPlayerClass = findCraftPlayerClass(serverClass);
            Method craftPlayerGetHandleMethod = findMethod(craftPlayerClass, "getHandle");
            if (craftPlayerGetHandleMethod == null) {
                throw new NoSuchMethodException("CraftPlayer#getHandle");
            }
            MethodHandle craftPlayerGetHandle = unreflectMethod(craftPlayerGetHandleMethod).asType(OBJECT_TO_OBJECT);

            Class<?> serverPlayerClass = craftPlayerGetHandleMethod.getReturnType();
            Field playerConnectionField = findField(serverPlayerClass,
                    field -> containsConnectionType(field.getType()) && hasChannelChain(field.getType()),
                    "connection", "b", "c");
            if (playerConnectionField == null) {
                throw new NoSuchFieldException("Server player connection");
            }
            MethodHandle playerConnectionGetter = PRIVATE_LOOKUP.unreflectGetter(playerConnectionField)
                    .asType(OBJECT_TO_OBJECT);

            Class<?> packetListenerClass = playerConnectionField.getType();
            Field networkManagerField = findNetworkManagerField(packetListenerClass);
            MethodHandle networkManagerGetter = networkManagerField == null
                    ? null
                    : PRIVATE_LOOKUP.unreflectGetter(networkManagerField).asType(OBJECT_TO_OBJECT);

            Class<?> channelOwnerClass = networkManagerField == null
                    ? packetListenerClass
                    : networkManagerField.getType();
            Field channelField = findChannelField(channelOwnerClass);
            if (channelField == null) {
                throw new NoSuchFieldException("Netty channel");
            }
            MethodHandle channelGetter = PRIVATE_LOOKUP.unreflectGetter(channelField).asType(OBJECT_TO_OBJECT);

            this.bindings = new ResolvedBindings(
                    craftServerGetServer,
                    minecraftServerGetConnection,
                    craftPlayerGetHandle,
                    playerConnectionGetter,
                    networkManagerGetter,
                    channelGetter,
                    listenerListGetters
            );
            logger.fine("[NoLag-Netty] Paper 1.21.x / 26.x Netty adapter initialized.");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            logger.log(Level.WARNING, "[NoLag-Netty] Paper 1.21.x / 26.x Netty adapter could not initialize: "
                    + exception.getMessage(), exception);
        }
    }

    private static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        if (Modifier.isPublic(method.getModifiers()) && Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            return PUBLIC_LOOKUP.unreflect(method);
        }
        if (method.trySetAccessible()) {
            return PRIVATE_LOOKUP.unreflect(method);
        }
        return PUBLIC_LOOKUP.unreflect(method);
    }

    private static Class<?> findCraftPlayerClass(Class<?> serverClass) throws ClassNotFoundException {
        String serverPkg = serverClass.getPackageName();
        if (!serverPkg.isEmpty()) {
            try {
                return Class.forName(serverPkg + ".entity.CraftPlayer");
            } catch (ClassNotFoundException ignored) {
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

    private static Field findNetworkManagerField(Class<?> packetListenerClass) {
        return findField(packetListenerClass,
                field -> containsNetworkManagerType(field.getType()) && findChannelField(field.getType()) != null,
                "connection", "networkManager", "a", "c", "e", "h");
    }

    private static Field findChannelField(Class<?> channelOwnerClass) {
        return findField(channelOwnerClass,
                field -> Channel.class.isAssignableFrom(field.getType()),
                "channel", "m", "k", "n");
    }

    private static boolean hasChannelChain(Class<?> packetListenerClass) {
        return findNetworkManagerField(packetListenerClass) != null || findChannelField(packetListenerClass) != null;
    }

    private static boolean containsConnectionType(Class<?> type) {
        if (type.isPrimitive() || type.isEnum() || type.isArray()
                || Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return false;
        }
        String name = type.getName();
        return name.contains("PacketListener") || name.contains("PlayerConnection") || name.contains("Connection");
    }

    private static boolean containsNetworkManagerType(Class<?> type) {
        if (type.isPrimitive() || type.isEnum() || type.isArray()
                || Collection.class.isAssignableFrom(type) || Map.class.isAssignableFrom(type)) {
            return false;
        }
        String name = type.getName();
        return name.contains("NetworkManager") || name.contains("Connection");
    }
}
