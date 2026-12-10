package me.nolag.util;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

public final class LoadedBlockAccess {
    private LoadedBlockAccess() { }

    public static Material type(Block block) {
        if (block == null) {
            return Material.AIR;
        }
        return type(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    public static Material type(World world, int x, int y, int z) {
        Material known = typeOrNull(world, x, y, z);
        return known == null ? Material.AIR : known;
    }

    public static Material typeOrNull(World world, int x, int y, int z) {
        if (world == null
                || y < world.getMinHeight()
                || y >= world.getMaxHeight()
                || !world.isChunkLoaded(x >> 4, z >> 4)) {
            return null;
        }
        return world.getBlockAt(x, y, z).getType();
    }
}
