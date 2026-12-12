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
package com.plotsquared.core.configuration;

import com.plotsquared.core.configuration.file.YamlConfiguration;
import com.plotsquared.core.database.Database;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

public final class Storage {
    private static YamlConfiguration config;

    private Storage() {}

    public static void load(File file) {
        if (file.exists() && (!file.isFile() || file.length() != 0)) {
            config = YamlConfiguration.loadRequired(file);
        } else {
            config = new YamlConfiguration();
            config.options().header("""
                    Plot storage
                    type selects the postgresql or mysql section. Use the matching connection details.
                    prefix separates plot tables from other tables in the same database.
                    Changing the database or prefix does not migrate existing plots.
                    pool-size limits simultaneous database connections from this server.
                    Set host and port to the database or pooler endpoint. Keep the password private.
                    PostgreSQL commonly uses port 5432 directly or 6432 through PgBouncer.
                    properties accepts optional JDBC settings as a list of key=value strings.""");
            config.set("type", "postgresql");
            config.set("prefix", "ps_");
            config.set("pool-size", 4);
            for (String key : List.of("postgresql", "mysql")) {
                config.set(key + ".host", "localhost");
                config.set(key + ".port", key.equals("mysql") ? 3306 : 6432);
                config.set(key + ".database", "plot_db");
                config.set(key + ".user", "plots");
                config.set(key + ".password", "change-me");
                config.set(key + ".properties", List.of());
            }
            try {
                config.save(file);
            } catch (IOException e) {
                throw new IllegalStateException("Could not write storage.yml", e);
            }
        }
    }

    public static Database.Dialect dialect() {
        String type = config.getString("type");
        if (type == null && config.getBoolean("mysql.use")) return Database.Dialect.MYSQL;
        if (type == null) throw new IllegalStateException(
                "Set type in storage.yml to mysql or postgresql. Migrate existing local data before switching.");
        return Database.Dialect.parse(type);
    }

    public static String prefix() {
        return config.getString("prefix", "");
    }

    public static Database open(Database.Dialect dialect) throws SQLException {
        String key = dialect.name().toLowerCase(Locale.ROOT) + ".";
        int port = Integer.parseInt(config.getString(key + "port", dialect == Database.Dialect.MYSQL ? "3306" : "5432"));
        String name = config.getString(key + "database", "");
        String user = config.getString(key + "user", "");
        if (user.isBlank() || name.isBlank()) throw new IllegalArgumentException("Missing database or user for " + dialect);
        return new Database(dialect, config.getString(key + "host", "localhost"), port, name, user,
                config.getString(key + "password", ""), config.getStringList(key + "properties"),
                config.getInt("pool-size", 4));
    }
}
