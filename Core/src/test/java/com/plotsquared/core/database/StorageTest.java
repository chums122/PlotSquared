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
package com.plotsquared.core.database;

import com.plotsquared.core.configuration.Storage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class StorageTest {
    @TempDir Path directory;

    @Test
    void createsServerConfigAndPreservesLegacyMysqlSettings() throws Exception {
        var file = directory.resolve("storage.yml");
        Storage.load(file.toFile());
        Storage.load(file.toFile());
        assertEquals(Database.Dialect.POSTGRESQL, Storage.dialect());
        String previous = "prefix: creative_\nmysql:\n  use: true\n  port: '3306'\n";
        Files.writeString(file, previous);
        Storage.load(file.toFile());
        assertEquals(Database.Dialect.MYSQL, Storage.dialect());
        assertEquals("creative_", Storage.prefix());
        assertEquals(previous, Files.readString(file));
    }

    @Test
    void rejectsBrokenConfigurationWithoutOverwritingIt() throws Exception {
        var file = directory.resolve("storage.yml");
        String invalid = "type: postgresql\npostgresql: [broken\n";
        Files.writeString(file, invalid);
        assertThrows(IllegalStateException.class, () -> Storage.load(file.toFile()));
        assertEquals(invalid, Files.readString(file));
    }

    @Test
    void refusesUnconfiguredStorageAndUnsafePrefixes() throws Exception {
        var file = directory.resolve("storage.yml");
        Files.writeString(file, "mysql:\n  use: false\n");
        Storage.load(file.toFile());
        assertThrows(IllegalStateException.class, Storage::dialect);
        for (var dialect : Database.Dialect.values()) {
            assertThrows(IllegalArgumentException.class, () -> new PlotSchema(dialect, "schema.name"));
            assertThrows(IllegalArgumentException.class, () -> new PlotSchema(dialect, "x".repeat(41)));
        }
    }
}
