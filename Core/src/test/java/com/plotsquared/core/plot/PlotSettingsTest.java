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
package com.plotsquared.core.plot;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotSettingsTest {

    @Test
    void lateRatingReadsPreserveNewVotesAndCannotUndoAClear() {
        PlotSettings settings = new PlotSettings();
        UUID voter = UUID.randomUUID();
        settings.getRatings().put(voter, 8);
        assertFalse(settings.ratingsLoaded());
        settings.initializeRatings(new HashMap<>(Map.of(voter, 3)));
        assertEquals(8, settings.getRatings().get(voter));
        settings.setRatings(new HashMap<>());
        settings.initializeRatings(new HashMap<>(Map.of(voter, 3)));
        assertTrue(settings.ratingsLoaded());
        assertTrue(settings.getRatings().isEmpty());
    }
}
