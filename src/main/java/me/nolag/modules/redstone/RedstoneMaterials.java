package me.nolag.modules.redstone;

import org.bukkit.Material;

public final class RedstoneMaterials {

    private RedstoneMaterials() {
    }

    public static int machineWeight(Material material) {
        if (material == null) {
            return 0;
        }
        return switch (material) {
            case PISTON, STICKY_PISTON -> 5;
            case OBSERVER -> 4;
            case REPEATER, COMPARATOR -> 3;
            case REDSTONE_TORCH, REDSTONE_WALL_TORCH -> 3;
            case TARGET, REDSTONE_LAMP, NOTE_BLOCK -> 2;
            case DISPENSER, DROPPER -> 2;
            case LEVER, STONE_BUTTON, OAK_BUTTON, SPRUCE_BUTTON, BIRCH_BUTTON, JUNGLE_BUTTON,
                 ACACIA_BUTTON, CHERRY_BUTTON, DARK_OAK_BUTTON, MANGROVE_BUTTON, BAMBOO_BUTTON,
                 CRIMSON_BUTTON, WARPED_BUTTON, POLISHED_BLACKSTONE_BUTTON,
                 STONE_PRESSURE_PLATE, OAK_PRESSURE_PLATE, SPRUCE_PRESSURE_PLATE,
                 BIRCH_PRESSURE_PLATE, JUNGLE_PRESSURE_PLATE, ACACIA_PRESSURE_PLATE,
                 CHERRY_PRESSURE_PLATE, DARK_OAK_PRESSURE_PLATE, MANGROVE_PRESSURE_PLATE,
                 BAMBOO_PRESSURE_PLATE, CRIMSON_PRESSURE_PLATE, WARPED_PRESSURE_PLATE,
                 POLISHED_BLACKSTONE_PRESSURE_PLATE, LIGHT_WEIGHTED_PRESSURE_PLATE,
                 HEAVY_WEIGHTED_PRESSURE_PLATE -> 2;
            case TRIPWIRE_HOOK, DAYLIGHT_DETECTOR, SCULK_SENSOR, CALIBRATED_SCULK_SENSOR,
                 LECTERN, REDSTONE_WIRE, REDSTONE_BLOCK, HOPPER -> 1;
            case POWERED_RAIL, ACTIVATOR_RAIL, DETECTOR_RAIL -> 1;
            default -> 0;
        };
    }

    public static boolean isSuppressible(Material material) {
        if (material == null) {
            return false;
        }
        return switch (material) {
            case REDSTONE_WIRE,
                 REPEATER,
                 COMPARATOR,
                 OBSERVER,
                 REDSTONE_TORCH,
                 REDSTONE_WALL_TORCH -> true;
            default -> false;
        };
    }
}
