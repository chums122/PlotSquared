package com.plotsquared.bukkit.queue;

import com.sk89q.worldedit.math.BlockVector3;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BukkitQueueCoordinatorTest {

    @Test
    void clipsPartialChunksAcrossZeroWithoutDuplicatingBlocks() {
        Set<BlockVector3> visited = new HashSet<>();
        for (int x = -32; x <= 16; x += 16) {
            for (int z = -16; z <= 16; z += 16) {
                BukkitQueueCoordinator.visitChunk(x, z, -64, 319,
                        BlockVector3.at(-17, -65, -1), BlockVector3.at(2, -63, 3),
                        block -> assertTrue(visited.add(block)));
            }
        }
        assertEquals(20 * 2 * 5, visited.size());
        assertTrue(visited.contains(BlockVector3.at(-17, -64, -1)));
        assertTrue(visited.contains(BlockVector3.at(2, -63, 3)));
    }

    @Test
    void clipsFullNegativeChunkAtWorldCeiling() {
        Set<BlockVector3> visited = new HashSet<>();
        BukkitQueueCoordinator.visitChunk(-32, -16, -64, 319,
                BlockVector3.at(-48, 319, -32), BlockVector3.at(0, 320, 0),
                block -> assertTrue(visited.add(block)));
        assertEquals(256, visited.size());
        assertTrue(visited.contains(BlockVector3.at(-32, 319, -16)));
        assertTrue(visited.contains(BlockVector3.at(-17, 319, -1)));
    }
}
