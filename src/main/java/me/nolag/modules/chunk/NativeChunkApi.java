package me.nolag.modules.chunk;

import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

final class NativeChunkApi {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();

    private final Logger logger;
    private final MethodHandle playerGetView;
    private final MethodHandle playerSetView;
    private final MethodHandle asyncChunkRequest;
    private final AsyncSignature asyncSignature;
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    NativeChunkApi(Logger logger) {
        this.logger = logger;
        playerGetView = find(Player.class, "getViewDistance");
        playerSetView = find(Player.class, "setViewDistance", int.class);

        MethodHandle fiveArgConsumer = find(World.class, "getChunkAtAsync",
                int.class, int.class, boolean.class, boolean.class, Consumer.class);
        if (fiveArgConsumer != null) {
            asyncChunkRequest = fiveArgConsumer;
            asyncSignature = AsyncSignature.FIVE_ARG_CONSUMER;
            return;
        }
        MethodHandle fourArgConsumer = find(World.class, "getChunkAtAsync",
                int.class, int.class, boolean.class, Consumer.class);
        if (fourArgConsumer != null) {
            asyncChunkRequest = fourArgConsumer;
            asyncSignature = AsyncSignature.FOUR_ARG_CONSUMER;
            return;
        }
        MethodHandle fourArgFuture = find(World.class, "getChunkAtAsync",
                int.class, int.class, boolean.class, boolean.class);
        if (fourArgFuture != null) {
            asyncChunkRequest = fourArgFuture;
            asyncSignature = AsyncSignature.FOUR_ARG_FUTURE;
            return;
        }
        asyncChunkRequest = null;
        asyncSignature = AsyncSignature.NONE;
    }

    int getWorldViewDistance(World world, int fallback) {
        if (world == null) {
            return fallback;
        }
        try {
            return world.getViewDistance();
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#getViewDistance", "Could not read World#getViewDistance; using fallback.", failure);
            return fallback;
        }
    }

    int getWorldSendViewDistance(World world, int fallback) {
        if (world == null) {
            return fallback;
        }
        try {
            return world.getSendViewDistance();
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#getSendViewDistance", "Could not read World#getSendViewDistance; using fallback.", failure);
            return fallback;
        }
    }

    int getWorldSimulationDistance(World world, int fallback) {
        if (world == null) {
            return fallback;
        }
        try {
            return world.getSimulationDistance();
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#getSimulationDistance", "Could not read World#getSimulationDistance; using fallback.", failure);
            return fallback;
        }
    }

    boolean setWorldViewDistance(World world, int value) {
        if (world == null) {
            return false;
        }
        try {
            world.setViewDistance(value);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#setViewDistance", "Could not apply World#setViewDistance.", failure);
            return false;
        }
    }

    boolean setWorldSendViewDistance(World world, int value) {
        if (world == null) {
            return false;
        }
        try {
            world.setSendViewDistance(value);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#setSendViewDistance", "Could not apply World#setSendViewDistance.", failure);
            return false;
        }
    }

    boolean setWorldSimulationDistance(World world, int value) {
        if (world == null) {
            return false;
        }
        try {
            world.setSimulationDistance(value);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#setSimulationDistance", "Could not apply World#setSimulationDistance.", failure);
            return false;
        }
    }

    boolean isChunkGenerated(World world, int x, int z) {
        if (world == null) {
            return false;
        }
        try {
            return world.isChunkGenerated(x, z);
        } catch (RuntimeException | LinkageError failure) {
            warnOnce("World#isChunkGenerated", "Could not check World#isChunkGenerated.", failure);
            return false;
        }
    }

    int getPlayerViewDistance(Player player, int fallback) {
        return readInt(playerGetView, "Player#getViewDistance", player, fallback);
    }

    boolean setPlayerViewDistance(Player player, int value) {
        return writeInt(playerSetView, player, value, "Player#setViewDistance");
    }

    boolean supportsAsyncChunkRequests() {
        return asyncChunkRequest != null && asyncSignature != AsyncSignature.NONE;
    }

    boolean supportsPlayerViewDistance() {
        return playerGetView != null && playerSetView != null;
    }

    String getAsyncSignatureDescription() {
        return asyncSignature.description();
    }

    void requestExistingChunk(World world, int x, int z, Consumer<Chunk> callback) {
        if (asyncChunkRequest == null || asyncSignature == AsyncSignature.NONE) {
            throw new IllegalStateException("Native async chunk API is unavailable");
        }
        try {
            switch (asyncSignature) {
                case FIVE_ARG_CONSUMER -> asyncChunkRequest.invoke(world, x, z, false, false, callback);
                case FOUR_ARG_CONSUMER -> asyncChunkRequest.invoke(world, x, z, false, callback);
                case FOUR_ARG_FUTURE -> {
                    Object result = (Object) asyncChunkRequest.invoke(world, x, z, false, false);
                    if (!(result instanceof CompletableFuture<?> future)) {
                        throw new IllegalStateException("Unexpected return type from getChunkAtAsync");
                    }
                    future.whenComplete((chunkObj, throwable) -> {
                        if (throwable != null) {
                            callback.accept(null);
                        } else {
                            callback.accept(chunkObj instanceof Chunk chunk ? chunk : null);
                        }
                    });
                }
                case NONE -> throw new IllegalStateException("Native async chunk API is unavailable");
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            throw new IllegalStateException("Native async chunk request failed", failure);
        }
    }

    void logPrefetchFailureOnce(Throwable throwable) {
        warnOnce("async chunk request", "Native existing-chunk prefetch failed: " + throwable.getMessage(), throwable);
    }

    private int readInt(MethodHandle handle, String label, Object receiver, int fallback) {
        if (handle == null || receiver == null) {
            return fallback;
        }
        try {
            Object value = (Object) handle.invoke(receiver);
            return value instanceof Number number ? number.intValue() : fallback;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            warnOnce(label, "Could not read optional native chunk setting " + label + "; using fallback.", failure);
            return fallback;
        }
    }

    private boolean writeInt(MethodHandle handle, Object receiver, int value, String displayName) {
        if (handle == null || receiver == null) {
            warnOnce(displayName, "Optional native API " + displayName + " is unavailable on this server.", null);
            return false;
        }
        try {
            handle.invoke(receiver, value);
            return true;
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable failure) {
            warnOnce(displayName, "Could not apply native chunk setting " + displayName + ".", failure);
            return false;
        }
    }

    private void warnOnce(String key, String message, Throwable throwable) {
        if (!warned.add(key) || logger == null) {
            return;
        }
        if (throwable == null) {
            logger.warning("[ChunkOptimizer] " + message);
        } else {
            logger.log(Level.WARNING, "[ChunkOptimizer] " + message, throwable);
        }
    }

    private static MethodHandle find(Class<?> owner, String name, Class<?>... parameterTypes) {
        try {
            Method method = owner.getMethod(name, parameterTypes);
            return LOOKUP.unreflect(method);
        } catch (NoSuchMethodException | SecurityException | IllegalAccessException exception) {
            return null;
        }
    }

    private enum AsyncSignature {
        NONE("unavailable"),
        FIVE_ARG_CONSUMER("getChunkAtAsync(int,int,boolean,boolean,Consumer)"),
        FOUR_ARG_CONSUMER("getChunkAtAsync(int,int,boolean,Consumer)"),
        FOUR_ARG_FUTURE("getChunkAtAsync(int,int,boolean,boolean)");

        private final String description;

        AsyncSignature(String description) {
            this.description = description;
        }

        String description() {
            return description;
        }
    }
}
