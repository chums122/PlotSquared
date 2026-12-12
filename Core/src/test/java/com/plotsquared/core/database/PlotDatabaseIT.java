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

import com.plotsquared.core.configuration.file.YamlConfiguration;
import com.plotsquared.core.util.task.RunnableVal;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/** Opt in with -Dtest=PlotDatabaseIT. Use an isolated schema with CREATE and DROP privileges. */
class PlotDatabaseIT {
    private final String prefix = "ps" + UUID.randomUUID().toString().substring(0, 8) + "_";
    private final UUID owner = UUID.randomUUID();
    private final UUID member = UUID.randomUUID();

    private Database open() throws SQLException {
        var env = System.getenv();
        return new Database(Database.Dialect.parse(env.get("PLOT_DB_TYPE")), env.get("PLOT_DB_HOST"),
                Integer.parseInt(env.get("PLOT_DB_PORT")), env.get("PLOT_DB_NAME"), env.get("PLOT_DB_USER"),
                env.get("PLOT_DB_PASSWORD"), List.of(), 4);
    }

    private SQLManager.Claim claim(int x) {
        return new SQLManager.Claim("creative", x, -2, owner, System.currentTimeMillis(), "train", 6, "DEFAULT",
                Map.of("plot_trusted", Set.of(member)), Map.of(member, 5), Map.of("description", "世界 🚂"));
    }

    private Map<String, byte[]> metadata(SQLManager manager) throws Exception {
        var future = new CompletableFuture<Map<String, byte[]>>();
        manager.getPersistentMeta(owner, new RunnableVal<>() {
            @Override public void run(Map<String, byte[]> value) {
                future.complete(value);
            }
        });
        return future.get(10, TimeUnit.SECONDS);
    }

    @Test
    void roundTrip() throws Exception {
        var worlds = new YamlConfiguration();
        int id;
        var db = open();
        try (var manager = new SQLManager(db, prefix, worlds)) {
            assertTrue(manager.getPlots().isEmpty());
            assertTrue(manager.getClusters().isEmpty());
            id = db.transaction(c -> manager.insertClaim(c, claim(1)));
            assertTrue(id > 0);
            db.transaction(c -> manager.putFlag(c, id, "description", "new value"));
            db.transaction(c -> manager.putFlag(c, id, "description", "世界 🚂"));
            manager.addPersistentMeta(owner, "grantedPlots", new byte[]{0, 0, 0, 3}, false);
            assertArrayEquals(new byte[]{0, 0, 0, 3}, metadata(manager).get("grantedPlots"));
            // The second claim collides. No plot from the rejected batch may remain.
            assertThrows(SQLException.class, () -> db.transaction(c -> manager.insertClaims(c, List.of(claim(2), claim(1)), 2)));
            assertArrayEquals(new byte[]{0, 0, 0, 3}, metadata(manager).get("grantedPlots"));
            assertThrows(SQLException.class, () -> db.transaction(c -> manager.insertClaims(c, List.of(claim(2)), 4)));
            assertTrue(db.transaction(c -> manager.insertClaim(c, claim(2))) > id);
            var ids = db.transaction(c -> manager.insertClaims(c, List.of(claim(3), claim(4)), 2));
            assertArrayEquals(new byte[]{0, 0, 0, 1}, metadata(manager).get("grantedPlots"));
            assertEquals(2, ids.size());
            assertNotEquals(ids.getFirst(), ids.getLast());
            for (int x = 5; x < 15; x++) {
                var next = claim(x);
                db.transaction(c -> manager.insertClaims(c, List.of(next), next.x() == 5 ? 1 : 0));
            }
            manager.addPersistentMeta(owner, "bin", new byte[]{0, -1}, false);
            assertArrayEquals(new byte[]{0, -1}, metadata(manager).get("bin"));
            manager.addPersistentMeta(owner, "bin", new byte[]{2}, true);
        }
        var reopened = open();
        try (var manager = new SQLManager(reopened, prefix, worlds)) {
            try {
                assertArrayEquals(new byte[]{2}, metadata(manager).get("bin"));
                manager.removePersistentMeta(owner, "bin");
                assertTrue(metadata(manager).isEmpty());
                reopened.transaction(c -> {
                    try (var s = c.prepareStatement("SELECT p.owner, f." + reopened.dialect.quote("value")
                            + ",r.rating,h.user_uuid FROM " + prefix + "plot p JOIN " + prefix
                            + "plot_flags f ON p.id=f.plot_id JOIN " + prefix + "plot_rating r ON p.id=r.plot_plot_id"
                            + " JOIN " + prefix + "plot_trusted h ON p.id=h.plot_plot_id WHERE p.id=?")) {
                        s.setInt(1, id);
                        try (var rows = s.executeQuery()) {
                            assertTrue(rows.next());
                            assertEquals(owner.toString(), rows.getString(1));
                            assertEquals("世界 🚂", rows.getString(2));
                            assertEquals(5, rows.getInt(3));
                            assertEquals(member.toString(), rows.getString(4));
                        }
                    }
                    return null;
                });
                // Migrating two accounts that already share a grant must not roll back
                // owner replacement or duplicate the destination grant.
                reopened.transaction(c -> {
                    try (var st = c.prepareStatement("INSERT INTO " + prefix
                            + "plot_trusted (plot_plot_id, user_uuid) VALUES (?, ?)")) {
                        st.setInt(1, id);
                        st.setString(2, owner.toString());
                        st.executeUpdate();
                    }
                    return null;
                });
                manager.replaceUUID(owner, member);
                metadata(manager); // wait for the serial writer
                reopened.transaction(c -> {
                    try (var st = c.prepareStatement("SELECT p.owner, h.user_uuid FROM " + prefix + "plot p JOIN "
                            + prefix + "plot_trusted h ON h.plot_plot_id=p.id WHERE p.id=?")) {
                        st.setInt(1, id);
                        try (var rows = st.executeQuery()) {
                            assertTrue(rows.next());
                            assertEquals(member.toString(), rows.getString(1));
                            assertEquals(member.toString(), rows.getString(2));
                            assertFalse(rows.next());
                        }
                    }
                    return null;
                });
                manager.purgeIds(Set.of(id));
                metadata(manager);
                assertTrue(reopened.transaction(c -> manager.insertClaim(c, claim(1))) > id);
            } finally {
                assertTrue(manager.deleteTables());
            }
        }
    }
}
