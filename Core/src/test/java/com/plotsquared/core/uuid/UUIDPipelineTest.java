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
package com.plotsquared.core.uuid;

import com.plotsquared.core.configuration.Settings;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class UUIDPipelineTest {

    @Test
    void partialResultsCacheOnlyResolvedPlayersAndOnlineNamesIgnoreCase() {
        UUIDMapping known = new UUIDMapping(UUID.randomUUID(), "Player");
        List<UUIDMapping> cached = new ArrayList<>();
        UUIDPipeline pipeline = new UUIDPipeline(Runnable::run) {
            @Override
            public void consume(List<UUIDMapping> mappings) {
                cached.addAll(mappings);
            }
        };
        pipeline.registerService(new UUIDService() {
            @Override
            public List<UUIDMapping> getNames(List<UUID> ids) {
                return ids.contains(known.uuid()) ? List.of(known) : List.of();
            }

            @Override
            public List<UUIDMapping> getUUIDs(List<String> names) {
                return names.contains("player") ? List.of(known) : List.of();
            }
        });
        boolean unknown = Settings.UUID.UNKNOWN_AS_DEFAULT;
        boolean offline = Settings.UUID.OFFLINE;
        try {
            Settings.UUID.UNKNOWN_AS_DEFAULT = false;
            Settings.UUID.OFFLINE = false;
            assertThrows(CompletionException.class,
                    () -> pipeline.getNames(List.of(known.uuid(), UUID.randomUUID())).join());
            assertEquals(List.of(known), cached);
            assertEquals(List.of(known), pipeline.getUUIDs(List.of("player")).join());
        } finally {
            Settings.UUID.UNKNOWN_AS_DEFAULT = unknown;
            Settings.UUID.OFFLINE = offline;
        }
    }
}
