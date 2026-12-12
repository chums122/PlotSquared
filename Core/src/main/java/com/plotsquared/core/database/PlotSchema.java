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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/** Portable schema. Preserve existing MySQL names and never drop data during startup. */
final class PlotSchema {
    static final List<String> TABLES = List.of("plot_flags", "plot_rating", "plot_settings",
            "plot_trusted", "plot_helpers", "plot_denied", "cluster_settings", "cluster_helpers",
            "cluster_invited", "cluster", "player_meta", "plot");
    final Database.Dialect dialect;
    final String prefix;

    PlotSchema(Database.Dialect dialect, String prefix) {
        if (!prefix.matches("[a-zA-Z0-9_]{0,40}")) {
            throw new IllegalArgumentException("Expected a table prefix of 0-40 letters, digits or underscores");
        }
        this.dialect = dialect;
        this.prefix = prefix;
    }

    String table(String name) {
        return dialect.quote(prefix + name);
    }

    private void create(Statement stmt, String name, String columns) throws SQLException {
        stmt.executeUpdate("CREATE TABLE IF NOT EXISTS " + table(name) + " (" + columns + ")"
                + (dialect == Database.Dialect.MYSQL ? " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4" : ""));
    }

    void initialize(Connection connection) throws SQLException {
        boolean postgres = dialect == Database.Dialect.POSTGRESQL;
        String id = dialect.identity() + " PRIMARY KEY, ";
        String owner = "owner VARCHAR(40) NOT NULL, world VARCHAR(128) NOT NULL, "
                + dialect.quote("timestamp") + (postgres ? " TIMESTAMPTZ" : " TIMESTAMP")
                + " NOT NULL DEFAULT CURRENT_TIMESTAMP";
        String settings = " INTEGER PRIMARY KEY, alias VARCHAR(50), merged INTEGER DEFAULT 0, "
                + dialect.quote("position") + " VARCHAR(100) NOT NULL DEFAULT 'DEFAULT'";
        try (Statement stmt = connection.createStatement()) {
            create(stmt, "plot", "id " + id + "plot_id_x INTEGER NOT NULL, plot_id_z INTEGER NOT NULL, "
                    + owner + ", UNIQUE (world,plot_id_x,plot_id_z)");
            // Older MySQL tables have no unique plot address. Refuse ambiguous data instead of
            // choosing an owner or deleting claims. A unique key also prevents concurrent claims.
            if (!postgres && !hasAddressIndex(connection)) {
                stmt.executeUpdate("ALTER TABLE " + table("plot") + " ADD UNIQUE (world,plot_id_x,plot_id_z)");
            }
            create(stmt, "plot_settings", "plot_plot_id" + settings + ", FOREIGN KEY (plot_plot_id) REFERENCES "
                    + table("plot") + "(id) ON DELETE CASCADE");
            for (String name : List.of("plot_trusted", "plot_helpers", "plot_denied")) {
                create(stmt, name, "plot_plot_id INTEGER NOT NULL, user_uuid VARCHAR(40) NOT NULL, "
                        + "PRIMARY KEY (plot_plot_id, user_uuid)");
            }
            create(stmt, "plot_rating", "plot_plot_id INTEGER NOT NULL, rating INTEGER NOT NULL, "
                    + "player VARCHAR(40) NOT NULL, PRIMARY KEY (plot_plot_id,player)");
            create(stmt, "plot_flags", "id " + id + "plot_id INTEGER NOT NULL, flag VARCHAR(64) NOT NULL, "
                    + dialect.quote("value") + " TEXT, FOREIGN KEY (plot_id) REFERENCES " + table("plot")
                    + "(id) ON DELETE CASCADE, UNIQUE (plot_id,flag)");
            create(stmt, "cluster", "id " + id + "pos1_x INTEGER NOT NULL, pos1_z INTEGER NOT NULL, "
                    + "pos2_x INTEGER NOT NULL, pos2_z INTEGER NOT NULL, " + owner);
            create(stmt, "cluster_settings", "cluster_id" + settings);
            for (String name : List.of("cluster_helpers", "cluster_invited")) {
                create(stmt, name, "cluster_id INTEGER NOT NULL, user_uuid VARCHAR(40) NOT NULL, "
                        + "PRIMARY KEY (cluster_id,user_uuid)");
            }
            create(stmt, "player_meta", "meta_id " + id + "uuid VARCHAR(40) NOT NULL, "
                    + dialect.quote("key") + " VARCHAR(64) NOT NULL, " + dialect.quote("value")
                    + (postgres ? " BYTEA" : " BLOB") + " NOT NULL, UNIQUE (uuid," + dialect.quote("key") + ")");
        }
    }

    private boolean hasAddressIndex(Connection connection) throws SQLException {
        Map<String, List<String>> indexes = new java.util.HashMap<>();
        try (Statement st = connection.createStatement();
             ResultSet rows = st.executeQuery("SHOW INDEX FROM " + table("plot"))) {
            while (rows.next()) {
                if (!rows.getBoolean("Non_unique")) {
                    indexes.computeIfAbsent(rows.getString("Key_name"), key -> new java.util.ArrayList<>())
                            .add(rows.getString("Column_name"));
                }
            }
        }
        return indexes.values().stream().anyMatch(columns -> columns.size() == 3
                && columns.containsAll(List.of("world", "plot_id_x", "plot_id_z")));
    }
}
