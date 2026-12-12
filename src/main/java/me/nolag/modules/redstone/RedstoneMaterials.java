package me.nolag.modules.redstone;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Tag;

public final class RedstoneMaterials {

    private static final int[] MACHINE_WEIGHTS = buildMachineWeights();
    private static final boolean[] SUPPRESSIBLE = buildSuppressibleTable();

    private RedstoneMaterials() {
    }

    public static int machineWeight(Material material) {
        if (material == null) {
            return 0;
        }
        return MACHINE_WEIGHTS[material.ordinal()];
    }

    public static boolean isSuppressible(Material material) {
        if (material == null) {
            return false;
        }
        return SUPPRESSIBLE[material.ordinal()];
    }

    private static int[] buildMachineWeights() {
        int[] weights = new int[Material.values().length];

        setWeight(weights, Material.PISTON, 5);
        setWeight(weights, Material.STICKY_PISTON, 5);

        setWeight(weights, Material.OBSERVER, 4);

        setWeight(weights, Material.REPEATER, 3);
        setWeight(weights, Material.COMPARATOR, 3);
        setWeight(weights, Material.REDSTONE_TORCH, 3);
        setWeight(weights, Material.REDSTONE_WALL_TORCH, 3);

        setWeight(weights, Material.TARGET, 2);
        setWeight(weights, Material.REDSTONE_LAMP, 2);
        setWeight(weights, Material.NOTE_BLOCK, 2);
        setWeight(weights, Material.DISPENSER, 2);
        setWeight(weights, Material.DROPPER, 2);
        setWeight(weights, Material.LEVER, 2);

        setWeightByName(weights, "CRAFTER", 2);
        setWeightByName(weights, "COPPER_BULB", 2);
        setWeightByName(weights, "EXPOSED_COPPER_BULB", 2);
        setWeightByName(weights, "WEATHERED_COPPER_BULB", 2);
        setWeightByName(weights, "OXIDIZED_COPPER_BULB", 2);
        setWeightByName(weights, "WAXED_COPPER_BULB", 2);
        setWeightByName(weights, "WAXED_EXPOSED_COPPER_BULB", 2);
        setWeightByName(weights, "WAXED_WEATHERED_COPPER_BULB", 2);
        setWeightByName(weights, "WAXED_OXIDIZED_COPPER_BULB", 2);
        setWeightByName(weights, "PALE_OAK_BUTTON", 2);
        setWeightByName(weights, "PALE_OAK_PRESSURE_PLATE", 2);

        if (Bukkit.getServer() != null) {
            try {
                for (Material button : Tag.BUTTONS.getValues()) {
                    setWeight(weights, button, 2);
                }
                for (Material plate : Tag.PRESSURE_PLATES.getValues()) {
                    setWeight(weights, plate, 2);
                }
            } catch (RuntimeException | LinkageError ignored) {
            }
        }

        for (Material material : Material.values()) {
            String name = material.name();
            if ((name.endsWith("_BUTTON") || name.endsWith("_PRESSURE_PLATE"))
                    && weights[material.ordinal()] == 0) {
                weights[material.ordinal()] = 2;
            }
        }

        setWeight(weights, Material.TRIPWIRE_HOOK, 1);
        setWeight(weights, Material.DAYLIGHT_DETECTOR, 1);
        setWeight(weights, Material.SCULK_SENSOR, 1);
        setWeightByName(weights, "CALIBRATED_SCULK_SENSOR", 1);
        setWeight(weights, Material.LECTERN, 1);
        setWeight(weights, Material.REDSTONE_WIRE, 1);
        setWeight(weights, Material.REDSTONE_BLOCK, 1);
        setWeight(weights, Material.HOPPER, 1);
        setWeight(weights, Material.POWERED_RAIL, 1);
        setWeight(weights, Material.ACTIVATOR_RAIL, 1);
        setWeight(weights, Material.DETECTOR_RAIL, 1);

        return weights;
    }

    private static boolean[] buildSuppressibleTable() {
        boolean[] table = new boolean[Material.values().length];
        setSuppressible(table, Material.REDSTONE_WIRE);
        setSuppressible(table, Material.REPEATER);
        setSuppressible(table, Material.COMPARATOR);
        setSuppressible(table, Material.OBSERVER);
        setSuppressible(table, Material.REDSTONE_TORCH);
        setSuppressible(table, Material.REDSTONE_WALL_TORCH);
        setSuppressible(table, Material.PISTON);
        setSuppressible(table, Material.STICKY_PISTON);
        return table;
    }

    private static void setWeight(int[] weights, Material material, int weight) {
        if (material != null) {
            weights[material.ordinal()] = weight;
        }
    }

    private static void setWeightByName(int[] weights, String materialName, int weight) {
        Material matched = Material.matchMaterial(materialName);
        if (matched != null) {
            weights[matched.ordinal()] = weight;
        }
    }

    private static void setSuppressible(boolean[] table, Material material) {
        if (material != null) {
            table[material.ordinal()] = true;
        }
    }
}
