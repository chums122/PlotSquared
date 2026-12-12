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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SquarePlotManagerTest {

    @Test
    void stepsCoverExactlyOneGridSection() {
        for (int width : new int[]{1, 2, 9, 42, 100}) {
            for (int road : new int[]{0, 1, 2, 3, 7, 16, 35}) {
                int size = width + road;
                int start = (road + 1) / 2;
                for (int x = -128; x <= 128; x++) {
                    int step = SquarePlotManager.gridStep(x, size, start, start + width);
                    assertTrue(step > 0);
                    int expected = 1;
                    while (section(x, width, road) == section(x + expected, width, road)) {
                        expected++;
                    }
                    assertEquals(expected, step);
                }
            }
        }
    }

    // Match getPlotId: the same grid cell and the same side of the plot.
    private static int section(int x, int width, int road) {
        int size = width + road;
        int lower = road % 2 == 0 ? road / 2 - 1 : road / 2;
        int pos = Math.floorMod(x, size);
        return 3 * Math.floorDiv(x, size) + (pos <= lower ? -1 : pos > lower + width ? 1 : 0);
    }

}
