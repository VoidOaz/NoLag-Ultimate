package me.nolag.modules.netty;

import io.netty.buffer.ByteBuf;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

final class Paper1218PacketInspector {
    private static final int MAX_CRASH_STRING_LENGTH = 32_767;
    private static final int MAX_CRASH_BYTE_ARRAY_LENGTH = 2 * 1024 * 1024;
    private static final int MAX_CRASH_COLLECTION_SIZE = 4_096;
    private static final int MAX_NESTED_DEPTH = 6;
    private static final int MAX_INSPECTED_NODES = 96;
    private static final int MAX_CONTAINER_ELEMENTS = 128;
    private static final int MAX_LOGGED_UNSUPPORTED_MOVEMENT_CLASSES = 32;
    private static final float MAX_SAFE_PITCH_DEGREES = 90.1f;
    private static final float MAX_SAFE_YAW_DEGREES = 100_000.0f;
    private static final MethodHandle[] NO_GETTERS = new MethodHandle[0];
    private static final PacketProfile EMPTY_PROFILE = new PacketProfile(false, false, false, false, false, false, NO_GETTERS);
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();
    private static final MethodHandles.Lookup PRIVATE_CALLER_LOOKUP = MethodHandles.lookup();
    private static final Object[] EMPTY_ARGS = new Object[0];
    private static final Set<Class<?>> LOGGED_UNSUPPORTED_MOVEMENT_CLASSES = ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<InspectionBudget> INSPECTION_BUDGET = ThreadLocal.withInitial(InspectionBudget::new);
    private static final MethodType OBJECT_TO_DOUBLE = MethodType.methodType(double.class, Object.class);
    private static final MethodType OBJECT_TO_FLOAT = MethodType.methodType(float.class, Object.class);
    private static final MethodType OBJECT_TO_BOOLEAN = MethodType.methodType(boolean.class, Object.class);
    private static final MethodType OBJECT_TO_OBJECT = MethodType.methodType(Object.class, Object.class);
    private static final String DFU_PAIR_NAME = "com.mojang.datafixers.util.Pair";
    private static final String DFU_EITHER_NAME = "com.mojang.datafixers.util.Either";

    record PacketProfile(
            boolean tabComplete,
            boolean customPayload,
            boolean windowClick,
            boolean crashProne,
            boolean criticalSync,
            boolean movementPacket,
            MethodHandle[] crashCheckGetters
    ) {
    }

    private static final ClassValue<PacketProfile> PROFILE_CACHE = new ClassValue<>() {
        @Override
        protected PacketProfile computeValue(Class<?> type) {
            String simpleName = type.getSimpleName();
            boolean tabComplete = simpleName.contains("CommandSuggestion") || simpleName.contains("TabComplete");
            boolean customPayload = simpleName.contains("CustomPayload") || simpleName.contains("PluginMessage");
            boolean windowClick = simpleName.contains("ContainerClick") || simpleName.contains("WindowClick");
            boolean crashProne = simpleName.contains("Book") || simpleName.contains("Sign")
                    || simpleName.contains("BEdit") || simpleName.contains("EditBook")
                    || customPayload || windowClick
                    || simpleName.contains("CreativeModeSlot") || simpleName.contains("CreativeSlot")
                    || simpleName.contains("CommandBlock") || simpleName.contains("CommandMinecart")
                    || simpleName.contains("Jigsaw") || simpleName.contains("StructureBlock")
                    || simpleName.contains("RenameItem") || simpleName.contains("ItemName")
                    || simpleName.contains("SelectBundleItem") || simpleName.contains("Bundle")
                    || simpleName.contains("ResourcePack") || simpleName.contains("Cookie")
                    || simpleName.contains("ClientInformation") || simpleName.contains("Settings")
                    || tabComplete;
            boolean criticalSync = isCriticalSyncPacket(type, simpleName);
            boolean movementPacket = isMovementPacketType(type);
            MethodHandle[] getters = crashProne ? resolveCrashCheckGetters(type) : NO_GETTERS;
            return new PacketProfile(tabComplete, customPayload, windowClick, crashProne, criticalSync, movementPacket, getters);
        }
    };

    private static boolean isMovementPacketType(Class<?> type) {
        Class<?> base = type;
        while (base != null && base != Object.class) {
            String name = base.getSimpleName();
            if (name.equals("ServerboundMovePlayerPacket") || name.equals("PacketPlayInFlying")
                    || name.equals("ServerboundMoveVehiclePacket") || name.equals("PacketPlayInVehicleMove")) {
                return true;
            }
            base = base.getSuperclass();
        }
        return false;
    }

    private static final ClassValue<MethodHandle[]> NESTED_CRASH_GETTERS = new ClassValue<>() {
        @Override
        protected MethodHandle[] computeValue(Class<?> type) {
            return resolveCrashCheckGetters(type);
        }
    };

    private static final ClassValue<DataFixerAccess> DATA_FIXER_CACHE = new ClassValue<>() {
        @Override
        protected DataFixerAccess computeValue(Class<?> type) {
            try {
                if (isDataFixerPair(type)) {
                    Method firstMethod = findMethod(type, "getFirst", "first");
                    Method secondMethod = findMethod(type, "getSecond", "second");
                    MethodHandle first = firstMethod != null ? unreflectMethod(firstMethod).asType(OBJECT_TO_OBJECT) : null;
                    MethodHandle second = secondMethod != null ? unreflectMethod(secondMethod).asType(OBJECT_TO_OBJECT) : null;
                    return new DataFixerAccess(DataFixerKind.PAIR, first, second);
                }
                if (isDataFixerEither(type)) {
                    Method leftMethod = findMethod(type, "left");
                    Method rightMethod = findMethod(type, "right");
                    MethodHandle left = leftMethod != null ? unreflectMethod(leftMethod).asType(OBJECT_TO_OBJECT) : null;
                    MethodHandle right = rightMethod != null ? unreflectMethod(rightMethod).asType(OBJECT_TO_OBJECT) : null;
                    return new DataFixerAccess(DataFixerKind.EITHER, left, right);
                }
            } catch (IllegalAccessException | RuntimeException | LinkageError ignored) {
            }
            return DataFixerAccess.NONE;
        }
    };

    private static final ClassValue<MovementAccessors> MOVEMENT_CACHE = new ClassValue<>() {
        @Override
        protected MovementAccessors computeValue(Class<?> type) {
            Class<?> base = type;
            boolean vehicle = false;
            boolean movement = false;
            while (base != null && base != Object.class) {
                String name = base.getSimpleName();
                if (name.equals("ServerboundMovePlayerPacket") || name.equals("PacketPlayInFlying")) {
                    movement = true;
                    break;
                }
                if (name.equals("ServerboundMoveVehiclePacket") || name.equals("PacketPlayInVehicleMove")) {
                    movement = true;
                    vehicle = true;
                    break;
                }
                base = base.getSuperclass();
            }
            if (!movement) return MovementAccessors.NOT_MOVEMENT;
            try {
                MethodHandle yaw = numericGetter(type, base, float.class,
                        new String[]{"getYRot", "yRot", "getYaw"}, new String[]{"yRot", "yaw"});
                MethodHandle pitch = numericGetter(type, base, float.class,
                        new String[]{"getXRot", "xRot", "getPitch"}, new String[]{"xRot", "pitch"});
                MethodHandle x = numericGetter(type, base, double.class,
                        new String[]{"getX", "x"}, new String[]{"x"});
                MethodHandle y = numericGetter(type, base, double.class,
                        new String[]{"getY", "y"}, new String[]{"y"});
                MethodHandle z = numericGetter(type, base, double.class,
                        new String[]{"getZ", "z"}, new String[]{"z"});
                if (x != null && y != null && z != null) {
                    MethodHandle hasPosition = vehicle ? null : booleanGetter(base,
                            new String[]{"hasPosition", "hasPos"}, new String[]{"hasPos"});
                    MethodHandle hasRotation = vehicle ? null : booleanGetter(base,
                            new String[]{"hasRotation", "hasLook"}, new String[]{"hasRot"});
                    if (!vehicle && (hasPosition == null || hasRotation == null)) {
                        return MovementAccessors.UNSUPPORTED;
                    }
                    return new MovementAccessors(true, vehicle, hasPosition, hasRotation,
                            x, y, z, null, null, null, null, yaw, pitch);
                }
                if (vehicle) {
                    Method positionMethod = findMethod(base, "position", "getPosition");
                    if (positionMethod != null && !positionMethod.getReturnType().isPrimitive()) {
                        MethodHandle positionHandle = unreflectMethod(positionMethod)
                                .asType(MethodType.methodType(Object.class, Object.class));
                        Class<?> vecType = positionMethod.getReturnType();
                        MethodHandle vx = numericGetter(vecType, vecType, double.class,
                                new String[]{"x", "getX"}, new String[]{"x"});
                        MethodHandle vy = numericGetter(vecType, vecType, double.class,
                                new String[]{"y", "getY"}, new String[]{"y"});
                        MethodHandle vz = numericGetter(vecType, vecType, double.class,
                                new String[]{"z", "getZ"}, new String[]{"z"});
                        if (vx != null && vy != null && vz != null) {
                            return new MovementAccessors(true, true, null, null,
                                    null, null, null, positionHandle, vx, vy, vz, yaw, pitch);
                        }
                    }
                }
                return MovementAccessors.UNSUPPORTED;
            } catch (IllegalAccessException | RuntimeException | LinkageError exception) {
                return MovementAccessors.UNSUPPORTED;
            }
        }
    };

    PacketProfile profileFor(Object packet) {
        return packet == null ? EMPTY_PROFILE : PROFILE_CACHE.get(packet.getClass());
    }

    boolean isLikelyCrashPacket(Object packet, PacketProfile profile) {
        return isLikelyCrashPacket(packet, profile, MAX_CRASH_BYTE_ARRAY_LENGTH);
    }

    boolean isLikelyCrashPacket(Object packet, int maxByteArrayLength) {
        if (packet == null) {
            return false;
        }
        return isLikelyCrashPacket(packet, profileFor(packet), Math.max(1, maxByteArrayLength));
    }

    private boolean isLikelyCrashPacket(Object packet, PacketProfile profile, int maxByteArrayLength) {
        if (packet == null || profile == null || profile.crashCheckGetters().length == 0) {
            return false;
        }
        InspectionBudget budget = null;
        try {
            for (MethodHandle getter : profile.crashCheckGetters()) {
                try {
                    Object value = unwrapOptional(getter.invokeExact(packet));
                    if (value == null) {
                        continue;
                    }
                    if (isOversizedPrimitiveOrBuffer(value, maxByteArrayLength)) {
                        return true;
                    }
                    if (isSmallEmptyContainerOrSimpleValue(value)) {
                        continue;
                    }
                    if (!needsContainerOrNestedInspection(value)) {
                        continue;
                    }
                    if (budget == null) {
                        budget = INSPECTION_BUDGET.get();
                        budget.reset();
                        budget.visit(packet);
                    }
                    if (inspectValue(value, 0, budget, maxByteArrayLength)) {
                        return true;
                    }
                    if (budget.exhausted()) {
                        return false;
                    }
                } catch (Throwable throwable) {
                    if (throwable instanceof Error error) throw error;
                }
            }
            return false;
        } finally {
            if (budget != null) {
                budget.reset();
            }
        }
    }

    private static boolean isSmallEmptyContainerOrSimpleValue(Object value) {
        if (value instanceof CharSequence || value instanceof byte[] || value instanceof int[]
                || value instanceof long[] || value instanceof ByteBuf
                || value instanceof Number || value instanceof Boolean || value instanceof Character) {
            return true;
        }
        if (value instanceof Object[] array) {
            return array.length == 0;
        }
        if (value instanceof Collection<?> collection) {
            return collection.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return map.isEmpty();
        }
        return false;
    }

    private static Object unwrapOptional(Object value) {
        while (value instanceof Optional<?> optional) {
            value = optional.orElse(null);
        }
        return value;
    }

    private static boolean needsContainerOrNestedInspection(Object value) {
        return value instanceof Object[]
                || value instanceof Collection<?>
                || value instanceof Map<?, ?>
                || DATA_FIXER_CACHE.get(value.getClass()).kind() != DataFixerKind.NONE
                || isNestedPayloadCandidate(value.getClass());
    }

    private boolean inspectCrashFields(Object target, MethodHandle[] getters, int depth,
                                       InspectionBudget budget, int maxByteArrayLength) {
        if (depth > MAX_NESTED_DEPTH || !budget.visit(target)) {
            return false;
        }
        for (MethodHandle getter : getters) {
            try {
                Object value = getter.invokeExact(target);
                if (inspectValue(value, depth, budget, maxByteArrayLength)) {
                    return true;
                }
            } catch (Throwable throwable) {
                if (throwable instanceof Error error) throw error;
            }
        }
        return false;
    }

    private boolean inspectValue(Object value, int depth, InspectionBudget budget, int maxByteArrayLength) {
        value = unwrapOptional(value);
        if (value == null) {
            return false;
        }
        if (isOversizedPrimitiveOrBuffer(value, maxByteArrayLength)) {
            return true;
        }
        if (depth >= MAX_NESTED_DEPTH) {
            return false;
        }
        if (value instanceof CharSequence[] array) {
            if (array.length > MAX_CRASH_COLLECTION_SIZE) {
                return true;
            }
            int checked = 0;
            for (CharSequence element : array) {
                if (element != null && element.length() > MAX_CRASH_STRING_LENGTH) {
                    return true;
                }
                if (++checked >= MAX_CONTAINER_ELEMENTS) {
                    break;
                }
            }
            return false;
        }
        if (value instanceof Object[] array) {
            if (array.length > MAX_CRASH_COLLECTION_SIZE) {
                return true;
            }
            if (!budget.visit(array)) {
                return false;
            }
            int checked = 0;
            for (Object element : array) {
                if (inspectValue(element, depth + 1, budget, maxByteArrayLength)) {
                    return true;
                }
                if (++checked >= MAX_CONTAINER_ELEMENTS || budget.exhausted()) {
                    break;
                }
            }
            return false;
        }
        if (value instanceof Collection<?> collection) {
            if (collection.size() > MAX_CRASH_COLLECTION_SIZE) {
                return true;
            }
            if (!budget.visit(collection)) {
                return false;
            }
            int checked = 0;
            for (Object element : collection) {
                if (inspectValue(element, depth + 1, budget, maxByteArrayLength)) {
                    return true;
                }
                if (++checked >= MAX_CONTAINER_ELEMENTS || budget.exhausted()) {
                    break;
                }
            }
            return false;
        }
        if (value instanceof Map<?, ?> map) {
            if (map.size() > MAX_CRASH_COLLECTION_SIZE) {
                return true;
            }
            if (!budget.visit(map)) {
                return false;
            }
            int checked = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (inspectValue(entry.getKey(), depth + 1, budget, maxByteArrayLength)
                        || inspectValue(entry.getValue(), depth + 1, budget, maxByteArrayLength)) {
                    return true;
                }
                if (++checked >= MAX_CONTAINER_ELEMENTS || budget.exhausted()) {
                    break;
                }
            }
            return false;
        }
        Class<?> valueType = value.getClass();
        DataFixerAccess dfuAccess = DATA_FIXER_CACHE.get(valueType);
        if (dfuAccess.kind() != DataFixerKind.NONE) {
            if (!budget.visit(value)) {
                return false;
            }
            try {
                Object firstOrLeft = dfuAccess.firstOrLeft() == null ? null : dfuAccess.firstOrLeft().invokeExact(value);
                if (inspectValue(firstOrLeft, depth + 1, budget, maxByteArrayLength)) {
                    return true;
                }
                if (budget.exhausted()) {
                    return false;
                }
                Object secondOrRight = dfuAccess.secondOrRight() == null ? null : dfuAccess.secondOrRight().invokeExact(value);
                return inspectValue(secondOrRight, depth + 1, budget, maxByteArrayLength);
            } catch (Throwable throwable) {
                if (throwable instanceof Error error) throw error;
                return false;
            }
        }
        if (!budget.exhausted() && isNestedPayloadCandidate(valueType)) {
            MethodHandle[] nestedGetters = NESTED_CRASH_GETTERS.get(valueType);
            return nestedGetters.length > 0
                    && inspectCrashFields(value, nestedGetters, depth + 1, budget, maxByteArrayLength);
        }
        return false;
    }

    private static boolean isOversizedPrimitiveOrBuffer(Object value, int maxByteArrayLength) {
        if (value instanceof CharSequence sequence) {
            return sequence.length() > MAX_CRASH_STRING_LENGTH;
        }
        if (value instanceof byte[] bytes) {
            return bytes.length > maxByteArrayLength;
        }
        if (value instanceof int[] ints) {
            return ints.length > Math.max(1, maxByteArrayLength / 4);
        }
        if (value instanceof long[] longs) {
            return longs.length > Math.max(1, maxByteArrayLength / 8);
        }
        if (value instanceof ByteBuf buffer) {
            return buffer.readableBytes() > maxByteArrayLength;
        }
        return false;
    }

    private static MethodHandle[] resolveCrashCheckGetters(Class<?> type) {
        List<MethodHandle> result = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) continue;
                Class<?> fieldType = field.getType();
                boolean direct = CharSequence.class.isAssignableFrom(fieldType)
                        || CharSequence[].class.isAssignableFrom(fieldType)
                        || Object[].class.isAssignableFrom(fieldType)
                        || fieldType == byte[].class
                        || fieldType == int[].class
                        || fieldType == long[].class
                        || ByteBuf.class.isAssignableFrom(fieldType)
                        || Collection.class.isAssignableFrom(fieldType)
                        || Map.class.isAssignableFrom(fieldType)
                        || fieldType == Optional.class
                        || isDataFixerPair(fieldType)
                        || isDataFixerEither(fieldType)
                        || fieldType == Object.class;
                if (!direct && !isNestedPayloadCandidate(fieldType)) {
                    continue;
                }
                try {
                    MethodHandle getter = unreflectFieldGetter(field);
                    if (getter != null) {
                        result.add(getter.asType(OBJECT_TO_OBJECT));
                    }
                } catch (IllegalAccessException | RuntimeException | LinkageError ignored) {
                }
            }
        }
        return result.isEmpty() ? NO_GETTERS : result.toArray(MethodHandle[]::new);
    }

    private static boolean isCriticalSyncPacket(Class<?> type, String simpleName) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            String name = current.getSimpleName();
            if (name.contains("KeepAlive")
                    || name.contains("Pong")
                    || name.equals("ServerboundMovePlayerPacket")
                    || name.equals("PacketPlayInFlying")
                    || name.equals("ServerboundMoveVehiclePacket")
                    || name.equals("PacketPlayInVehicleMove")
                    || name.contains("AcceptTeleportation")
                    || name.contains("TeleportAccept")
                    || name.contains("ClientTickEnd")
                    || name.contains("ChunkBatchReceived")
                    || name.contains("ConfigurationAcknowledged")
                    || name.contains("FinishConfiguration")
                    || name.contains("ContainerClose")
                    || name.contains("CloseWindow")
                    || name.contains("ContainerClick")
                    || name.contains("WindowClick")
                    || name.contains("ContainerButtonClick")
                    || name.contains("EnchantItem")
                    || name.contains("ContainerSlotStateChanged")
                    || name.contains("SelectBundleItem")
                    || name.contains("PlayerAction")
                    || name.contains("BlockDig")
                    || name.contains("SetCarriedItem")
                    || name.contains("HeldItemSlot")
                    || name.contains("UseItemOn")
                    || name.contains("UseItem")
                    || name.contains("BlockPlace")
                    || name.contains("Interact")
                    || name.contains("Attack")
                    || name.contains("UseEntity")
                    || name.contains("PickItem")
                    || name.contains("ResourcePack")
                    || name.contains("CookieResponse")) {
                return true;
            }
        }
        return simpleName.contains("KeepAlive") || simpleName.contains("Pong");
    }

    private static boolean isNestedPayloadCandidate(Class<?> fieldType) {
        if (fieldType.isPrimitive() || fieldType.isEnum() || fieldType.isArray()) {
            return false;
        }
        if (fieldType == Class.class || fieldType == Thread.class || fieldType == ClassLoader.class
                || CharSequence.class.isAssignableFrom(fieldType)
                || Number.class.isAssignableFrom(fieldType)
                || fieldType == Boolean.class
                || fieldType == Character.class
                || ByteBuf.class.isAssignableFrom(fieldType)
                || Collection.class.isAssignableFrom(fieldType)
                || Map.class.isAssignableFrom(fieldType)
                || fieldType == Optional.class) {
            return false;
        }
        Package pkg = fieldType.getPackage();
        if (pkg != null) {
            String pkgName = pkg.getName();
            if (pkgName.startsWith("java.") || pkgName.startsWith("javax.")
                    || pkgName.startsWith("sun.") || pkgName.startsWith("jdk.")
                    || pkgName.startsWith("org.slf4j.") || pkgName.startsWith("org.apache.")
                    || pkgName.startsWith("com.google.") || pkgName.startsWith("io.netty.")
                    || pkgName.startsWith("it.unimi.dsi.fastutil.")
                    || pkgName.startsWith("com.mojang.serialization.")
                    || pkgName.startsWith("com.mojang.datafixers.")
                    || pkgName.startsWith("org.bukkit.")
                    || pkgName.startsWith("org.spigotmc.")) {
                return false;
            }
        }
        String simpleName = fieldType.getSimpleName();
        if (simpleName.endsWith("Codec") || simpleName.endsWith("Registry")
                || simpleName.endsWith("DataComponentType") || simpleName.endsWith("Logger")
                || simpleName.equals("MinecraftServer") || simpleName.equals("ServerLevel")
                || simpleName.equals("Connection") || simpleName.equals("ServerPlayer")
                || simpleName.equals("ResourceKey") || simpleName.equals("ResourceLocation")
                || simpleName.equals("Identifier") || simpleName.equals("TagKey")
                || simpleName.equals("Holder") || simpleName.equals("HolderSet")
                || simpleName.equals("Reference") || simpleName.equals("StreamCodec")
                || simpleName.equals("RegistryAccess") || simpleName.equals("Frozen")
                || simpleName.equals("Lookup") || simpleName.equals("HolderLookup")) {
            return false;
        }
        return true;
    }

    private static boolean isDataFixerPair(Class<?> type) {
        return DFU_PAIR_NAME.equals(type.getName());
    }

    private static boolean isDataFixerEither(Class<?> type) {
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            if (DFU_EITHER_NAME.equals(current.getName())) {
                return true;
            }
        }
        return false;
    }

    private enum DataFixerKind {
        NONE,
        PAIR,
        EITHER
    }

    private record DataFixerAccess(DataFixerKind kind, MethodHandle firstOrLeft, MethodHandle secondOrRight) {
        private static final DataFixerAccess NONE = new DataFixerAccess(DataFixerKind.NONE, null, null);
    }

    private static final class InspectionBudget {
        private int visitedCount;
        private Object firstVisited;
        private IdentityHashMap<Object, Boolean> seen;

        boolean visit(Object obj) {
            if (visitedCount >= MAX_INSPECTED_NODES) {
                return false;
            }
            if (visitedCount == 0) {
                firstVisited = obj;
                visitedCount = 1;
                return true;
            }
            if (obj == firstVisited) {
                return false;
            }
            if (seen == null) {
                seen = new IdentityHashMap<>(16);
                seen.put(firstVisited, Boolean.TRUE);
            }
            if (seen.put(obj, Boolean.TRUE) != null) {
                return false;
            }
            visitedCount++;
            return true;
        }

        boolean exhausted() {
            return visitedCount >= MAX_INSPECTED_NODES;
        }

        void reset() {
            visitedCount = 0;
            firstVisited = null;
            if (seen != null) {
                seen.clear();
            }
        }
    }

    enum MovementVerdict {
        VALID,
        INVALID,
        UNSUPPORTED
    }

    boolean isInvalidMovementPacket(Object packet) {
        return inspectMovementPacket(packet) == MovementVerdict.INVALID;
    }

    boolean markUnsupportedMovementLogged(Class<?> packetType) {
        if (packetType == null || LOGGED_UNSUPPORTED_MOVEMENT_CLASSES.size() >= MAX_LOGGED_UNSUPPORTED_MOVEMENT_CLASSES) {
            return false;
        }
        return LOGGED_UNSUPPORTED_MOVEMENT_CLASSES.add(packetType);
    }

    MovementVerdict inspectMovementPacket(Object packet) {
        if (packet == null) return MovementVerdict.VALID;
        MovementAccessors accessors = MOVEMENT_CACHE.get(packet.getClass());
        if (!accessors.movement()) return MovementVerdict.VALID;
        if (!accessors.supported()) return MovementVerdict.UNSUPPORTED;
        try {
            boolean invalid = false;
            if (accessors.vehicle() || accessors.hasPosition() == null || invokeBoolean(accessors.hasPosition(), packet)) {
                if (accessors.position() != null) {
                    Object position = accessors.position().invokeExact(packet);
                    if (position != null) {
                        invalid = isInvalidCoordinates(
                                invokeDouble(accessors.vectorX(), position),
                                invokeDouble(accessors.vectorY(), position),
                                invokeDouble(accessors.vectorZ(), position));
                    }
                } else {
                    invalid = isInvalidCoordinates(
                            invokeDouble(accessors.x(), packet),
                            invokeDouble(accessors.y(), packet),
                            invokeDouble(accessors.z(), packet));
                }
            }
            if (accessors.yaw() != null && accessors.pitch() != null
                    && (accessors.vehicle() || accessors.hasRotation() == null || invokeBoolean(accessors.hasRotation(), packet))) {
                float yaw = invokeFloat(accessors.yaw(), packet);
                float pitch = invokeFloat(accessors.pitch(), packet);
                invalid |= !Float.isFinite(yaw) || !Float.isFinite(pitch)
                        || Math.abs(yaw) > MAX_SAFE_YAW_DEGREES
                        || Math.abs(pitch) > MAX_SAFE_PITCH_DEGREES;
            }
            return invalid ? MovementVerdict.INVALID : MovementVerdict.VALID;
        } catch (Throwable failure) {
            if (failure instanceof Error error) throw error;
            return MovementVerdict.UNSUPPORTED;
        }
    }

    private static boolean isInvalidCoordinates(double x, double y, double z) {
        return !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || Math.abs(x) > 32_000_000.0d || Math.abs(z) > 32_000_000.0d
                || Math.abs(y) > 20_000_000.0d;
    }

    private static MethodHandle booleanGetter(Class<?> type, String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        Method method = findMethodWithReturnType(type, boolean.class, methodNames);
        if (method != null) {
            return unreflectMethod(method).asType(OBJECT_TO_BOOLEAN);
        }
        Field field = findField(type, boolean.class, fieldNames);
        MethodHandle getter = unreflectFieldGetter(field);
        return getter == null ? null : getter.asType(OBJECT_TO_BOOLEAN);
    }

    private static MethodHandle numericGetter(Class<?> concreteType, Class<?> baseType, Class<?> resultType,
                                              String[] methodNames, String[] fieldNames)
            throws IllegalAccessException {
        for (String name : methodNames) {
            Method method = findMethodWithReturnType(concreteType, resultType, name);
            if (method == null && baseType != concreteType) {
                method = findMethodWithReturnType(baseType, resultType, name);
            }
            if (method == null) {
                method = findNumericFallbackMethod(concreteType, name, resultType);
            }
            if (method == null && baseType != concreteType) {
                method = findNumericFallbackMethod(baseType, name, resultType);
            }
            if (method == null) continue;
            MethodHandle handle = unreflectMethod(method);
            if (method.getParameterCount() == 1) {
                if (resultType == double.class) {
                    handle = MethodHandles.insertArguments(handle, 1, 0.0d);
                } else {
                    handle = MethodHandles.insertArguments(handle, 1, 0.0f);
                }
            }
            return handle.asType(resultType == double.class ? OBJECT_TO_DOUBLE : OBJECT_TO_FLOAT);
        }
        Field field = findField(concreteType, resultType, fieldNames);
        if (field == null && baseType != concreteType) {
            field = findField(baseType, resultType, fieldNames);
        }
        MethodHandle getter = unreflectFieldGetter(field);
        return getter == null ? null : getter
                .asType(resultType == double.class ? OBJECT_TO_DOUBLE : OBJECT_TO_FLOAT);
    }

    private static MethodHandle unreflectFieldGetter(Field field) throws IllegalAccessException {
        if (field == null) {
            return null;
        }
        if (Modifier.isPublic(field.getModifiers()) && Modifier.isPublic(field.getDeclaringClass().getModifiers())) {
            try {
                return LOOKUP.unreflectGetter(field);
            } catch (IllegalAccessException ignored) {
            }
        }
        if (!field.trySetAccessible()) {
            return null;
        }
        try {
            return MethodHandles.privateLookupIn(field.getDeclaringClass(), PRIVATE_CALLER_LOOKUP)
                    .unreflectGetter(field);
        } catch (IllegalAccessException ignored) {
        }
        try {
            return PRIVATE_CALLER_LOOKUP.unreflectGetter(field);
        } catch (IllegalAccessException ignored) {
        }
        try {
            MethodHandle reflectiveGet = PRIVATE_CALLER_LOOKUP.findVirtual(
                    Field.class, "get", MethodType.methodType(Object.class, Object.class));
            return reflectiveGet.bindTo(field);
        } catch (NoSuchMethodException e) {
            IllegalAccessException wrapper = new IllegalAccessException(e.getMessage());
            wrapper.initCause(e);
            throw wrapper;
        }
    }

    private static MethodHandle unreflectMethod(Method method) throws IllegalAccessException {
        if (Modifier.isPublic(method.getModifiers()) && Modifier.isPublic(method.getDeclaringClass().getModifiers())) {
            try {
                return LOOKUP.unreflect(method);
            } catch (IllegalAccessException ignored) {
            }
        }
        if (method.trySetAccessible()) {
            try {
                return MethodHandles.privateLookupIn(method.getDeclaringClass(), PRIVATE_CALLER_LOOKUP)
                        .unreflect(method);
            } catch (IllegalAccessException ignored) {
            }
            try {
                return PRIVATE_CALLER_LOOKUP.unreflect(method);
            } catch (IllegalAccessException ignored) {
            }
            try {
                MethodHandle reflectiveInvoke = PRIVATE_CALLER_LOOKUP.findVirtual(
                        Method.class, "invoke", MethodType.methodType(Object.class, Object.class, Object[].class))
                        .bindTo(method);
                if (method.getParameterCount() == 0) {
                    return MethodHandles.insertArguments(reflectiveInvoke, 1, (Object) EMPTY_ARGS);
                }
                return reflectiveInvoke.asCollector(Object[].class, method.getParameterCount());
            } catch (NoSuchMethodException e) {
                IllegalAccessException wrapper = new IllegalAccessException(e.getMessage());
                wrapper.initCause(e);
                throw wrapper;
            }
        }
        return LOOKUP.unreflect(method);
    }

    private static Method findNumericFallbackMethod(Class<?> type, String name, Class<?> parameterType) {
        try {
            Method m = type.getMethod(name, parameterType);
            if (m.getReturnType() == parameterType) {
                return m;
            }
        } catch (NoSuchMethodException ignored) {
        }
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            try {
                Method m = current.getDeclaredMethod(name, parameterType);
                if (m.getReturnType() == parameterType && (m.trySetAccessible() || Modifier.isPublic(m.getModifiers()))) {
                    return m;
                }
            } catch (NoSuchMethodException | RuntimeException ignoredInner) {
            }
        }
        return null;
    }

    private static Method findMethodWithReturnType(Class<?> type, Class<?> expectedReturnType, String... names) {
        for (String name : names) {
            try {
                Method m = type.getMethod(name);
                if (m.getReturnType() == expectedReturnType) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            }
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Method m = current.getDeclaredMethod(name);
                    if (m.getReturnType() == expectedReturnType
                            && (m.trySetAccessible() || Modifier.isPublic(m.getModifiers()))) {
                        return m;
                    }
                } catch (NoSuchMethodException | RuntimeException ignoredInner) {
                }
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String... names) {
        for (String name : names) {
            try {
                return type.getMethod(name);
            } catch (NoSuchMethodException ignored) {
                for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                    try {
                        Method m = current.getDeclaredMethod(name);
                        if (m.trySetAccessible() || Modifier.isPublic(m.getModifiers())) return m;
                    } catch (NoSuchMethodException | RuntimeException ignoredInner) {
                    }
                }
            }
        }
        return null;
    }

    private static Field findField(Class<?> type, Class<?> expectedType, String... names) {
        for (String name : names) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    if (field.getType() == expectedType && !Modifier.isStatic(field.getModifiers())
                            && field.trySetAccessible()) {
                        return field;
                    }
                } catch (NoSuchFieldException | RuntimeException ignored) {
                }
            }
        }
        return null;
    }

    private static boolean invokeBoolean(MethodHandle handle, Object packet) throws Throwable {
        return (boolean) handle.invokeExact(packet);
    }

    private static double invokeDouble(MethodHandle handle, Object packet) throws Throwable {
        return (double) handle.invokeExact(packet);
    }

    private static float invokeFloat(MethodHandle handle, Object packet) throws Throwable {
        return (float) handle.invokeExact(packet);
    }

    private record MovementAccessors(boolean movement, boolean vehicle, MethodHandle hasPosition,
                                     MethodHandle hasRotation, MethodHandle x, MethodHandle y,
                                     MethodHandle z, MethodHandle position, MethodHandle vectorX,
                                     MethodHandle vectorY, MethodHandle vectorZ,
                                     MethodHandle yaw, MethodHandle pitch) {
        private static final MovementAccessors NOT_MOVEMENT = new MovementAccessors(
                false, false, null, null, null, null, null, null, null, null, null, null, null);
        private static final MovementAccessors UNSUPPORTED = new MovementAccessors(
                true, false, null, null, null, null, null, null, null, null, null, null, null);

        private boolean supported() {
            boolean direct = x != null && y != null && z != null;
            boolean vector = position != null && vectorX != null && vectorY != null && vectorZ != null;
            boolean flags = vehicle || (hasPosition != null && hasRotation != null);
            return flags && (direct || vector) && yaw != null && pitch != null;
        }
    }
}
