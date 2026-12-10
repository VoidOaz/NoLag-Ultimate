package me.nolag.util;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * Safe block reads with an explicit "unknown" result.
 *
 * <p>Thread contract: call these methods from the main thread, or from the thread that owns
 * the region on Folia. The Bukkit world API throws or returns stale data from other threads,
 * so callers on Folia must do their own region guard.</p>
 */
public final class LoadedBlockAccess {
    private LoadedBlockAccess() { }

    public static Material type(Block block) {
        if (block == null) {
            return Material.AIR;
        }
        return type(block.getWorld(), block.getX(), block.getY(), block.getZ());
    }

    /**
     * Returns {@link Material#AIR} when the position cannot be read. Use
     * {@link #typeOrNull(World, int, int, int)} when "air" and "unknown" must stay distinct.
     */
    public static Material type(World world, int x, int y, int z) {
        Material known = typeOrNull(world, x, y, z);
        return known == null ? Material.AIR : known;
    }

    /**
     * @return the block material, or {@code null} when the position is unreadable
     *         (unloaded chunk, outside the world height or a missing world)
     */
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
