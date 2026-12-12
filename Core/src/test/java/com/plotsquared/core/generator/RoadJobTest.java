/*
 * PlotSquared, a land and world management plugin for Minecraft.
 * Copyright (C) IntellectualSites <https://intellectualsites.com>
 * Copyright (C) IntellectualSites team and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.plotsquared.core.generator;

import com.sk89q.worldedit.math.BlockVector2;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RoadJobTest {

    @Test
    void countsPartialRegionAndOnlyCreditsCompletedBatches() {
        var regions = new HashSet<>(Set.of(BlockVector2.at(1, 0)));
        var chunks = new HashSet<BlockVector2>();
        for (int x = 0; x < 32; x++) chunks.add(BlockVector2.at(x, 0));
        var job = new HybridUtils.RoadJob(null, 0, regions, chunks, 2048, true);
        assertEquals(2, job.regionsLeft());
        assertEquals(1056, job.remaining());
        assertEquals(48, job.percent());
        chunks.clear();
        assertEquals(1, job.regionsLeft());
        assertEquals(50, job.percent());
        regions.clear();
        assertEquals(0, job.regionsLeft());
        assertEquals(100, job.percent());
    }

    @Test
    void emptyWorldDoesNotDivideByZero() {
        var job = new HybridUtils.RoadJob(null, 0, Set.of(), Set.of(), 0, true);
        assertEquals(100, job.percent());
    }
}
