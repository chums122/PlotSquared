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

import com.google.common.base.Charsets;
import com.google.common.primitives.Ints;
import com.plotsquared.core.configuration.ConfigurationSection;
import com.plotsquared.core.configuration.Settings;
import com.plotsquared.core.configuration.Storage;
import com.plotsquared.core.configuration.caption.CaptionUtility;
import com.plotsquared.core.configuration.file.YamlConfiguration;
import com.plotsquared.core.location.BlockLoc;
import com.plotsquared.core.plot.Plot;
import com.plotsquared.core.plot.PlotArea;
import com.plotsquared.core.plot.PlotCluster;
import com.plotsquared.core.plot.PlotId;
import com.plotsquared.core.plot.flag.FlagParseException;
import com.plotsquared.core.plot.flag.GlobalFlagContainer;
import com.plotsquared.core.plot.flag.PlotFlag;
import com.plotsquared.core.plot.flag.types.BlockTypeListFlag;
import com.plotsquared.core.util.HashUtil;
import com.plotsquared.core.util.task.RunnableVal;
import com.plotsquared.core.util.task.TaskManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

@SuppressWarnings("SqlDialectInspection")
public class SQLManager implements AbstractDB, AutoCloseable {

    private static final Logger LOGGER = LogManager.getLogger("PlotSquared/" + SQLManager.class.getSimpleName());
    private final Database database;
    private final PlotSchema schema;
    private final YamlConfiguration worldConfiguration;
    private final ExecutorService writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(65536), Thread.ofPlatform().name("PlotSquared-SQL").daemon(true).factory());
    // A plot can move or be deleted before its insert finishes. Dependants capture its
    // pending ID, never a later claim at the same address.
    private final Map<Object, CompletableFuture<Integer>> pending = new IdentityHashMap<>();

    public SQLManager(Database database, String prefix, YamlConfiguration worldConfiguration) throws SQLException {
        this.database = database;
        this.worldConfiguration = worldConfiguration;
        try {
            this.schema = new PlotSchema(database.dialect, prefix);
            createTables();
        } catch (RuntimeException | SQLException failure) {
            database.close();
            throw failure;
        }
    }

    @Override
    public void createTables() throws SQLException {
        database.transaction(c -> {
            schema.initialize(c);
            return null;
        });
    }

    @Override
    public void updateTables(int[] oldVersion) {
        try {
            createTables();
        } catch (SQLException ex) {
            throw new IllegalStateException("Cannot update plot tables", ex);
        }
    }

    private String table(String name) {
        return schema.table(name);
    }

    private String quote(String column) {
        return database.dialect.quote(column);
    }

    private <T> CompletableFuture<T> submit(Database.Work<T> task) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return database.transaction(task);
                } catch (SQLException ex) {
                    throw new CompletionException(ex);
                }
            }, writer);
        } catch (RejectedExecutionException rejected) {
            return CompletableFuture.failedFuture(rejected);
        }
    }

    private void write(Database.Work<?> task) {
        submit(task).whenComplete((ignored, error) -> {
            if (error != null) LOGGER.error("Plot write failed", error);
        });
    }

    private static void bind(PreparedStatement stmt, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            stmt.setObject(i + 1, value instanceof UUID ? value.toString() : value);
        }
    }

    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = c.prepareStatement(sql)) {
            bind(stmt, args);
            return stmt.executeUpdate();
        }
    }

    private static int insert(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement stmt = c.prepareStatement(sql, new String[]{"id"})) {
            bind(stmt, args);
            if (stmt.executeUpdate() != 1) throw new SQLException("Insert did not create one row");
            try (ResultSet rows = stmt.getGeneratedKeys()) {
                if (rows.next()) return rows.getInt(1);
                throw new SQLException("Missing generated plot or cluster ID");
            }
        }
    }

    private synchronized CompletableFuture<Integer> key(Object object) {
        var future = pending.get(object);
        if (future != null) return future;
        int id = object instanceof Plot p ? p.temp : ((PlotCluster) object).temp;
        if (id <= 0) return CompletableFuture.failedFuture(new IllegalStateException("Object has no database ID"));
        return CompletableFuture.completedFuture(id);
    }

    @Override
    public int getId(Plot plot) {
        return key(plot).join();
    }

    @Override
    public int getClusterId(PlotCluster cluster) {
        return key(cluster).join();
    }

    // Historical storage names are inverted: trusted users live in plot_helpers,
    // members (owner must be online) in plot_trusted. Keep existing grants intact.
    private static final String TRUSTED = "plot_helpers";
    private static final String MEMBERS = "plot_trusted";

    record Claim(String world, int x, int z, UUID owner, long time, String alias, int merged, String home,
                 Map<String, Set<UUID>> access, Map<UUID, Integer> ratings, Map<String, String> flags) {
        Claim withRatings(Map<UUID, Integer> values) {
            return new Claim(world, x, z, owner, time, alias, merged, home, access, Map.copyOf(values), flags);
        }

        static Claim capture(Plot plot) {
            var settings = plot.getSettings();
            var flags = new HashMap<String, String>();
            for (var flag : plot.getFlags()) flags.put(flag.getName(), flag.toString());
            return new Claim(plot.getArea().toString(), plot.getId().getX(), plot.getId().getY(),
                    plot.getOwnerAbs(), plot.getTimestamp(), settings.getAlias(), HashUtil.hash(settings.getMerged()),
                    settings.getPosition() == BlockLoc.MINY ? "DEFAULT" : settings.getPosition().toString(),
                    Map.of(TRUSTED, Set.copyOf(plot.getTrusted()), "plot_denied", Set.copyOf(plot.getDenied()),
                            MEMBERS, Set.copyOf(plot.getMembers())),
                    Map.copyOf(settings.getRatings()), flags);
        }
    }

    int insertClaim(Connection c, Claim claim) throws SQLException {
        int id = insert(c, "INSERT INTO " + table("plot") + " (plot_id_x,plot_id_z,owner,world,"
                + quote("timestamp") + ") VALUES (?,?,?,?,?)", claim.x, claim.z, claim.owner, claim.world,
                new Timestamp(claim.time));
        update(c, "INSERT INTO " + table("plot_settings") + " (plot_plot_id,alias,merged," + quote("position")
                + ") VALUES (?,?,?,?)", id, claim.alias, claim.merged, claim.home);
        for (var group : claim.access.entrySet()) {
            for (UUID uuid : group.getValue()) {
                update(c, "INSERT INTO " + table(group.getKey()) + " (plot_plot_id,user_uuid) VALUES (?,?)", id, uuid);
            }
        }
        for (var rating : claim.ratings.entrySet()) {
            update(c, "INSERT INTO " + table("plot_rating") + " (plot_plot_id,player,rating) VALUES (?,?,?)",
                    id, rating.getKey(), rating.getValue());
        }
        for (var flag : claim.flags.entrySet()) putFlag(c, id, flag.getKey(), flag.getValue());
        return id;
    }

    @Override
    public void createPlotSafe(Plot plot, Runnable success, Runnable failure) {
        createPlotsSafe(List.of(plot), 0, success, failure);
    }

    private void debitGrants(Connection connection, UUID owner, int cost) throws SQLException {
        String key = "grantedPlots";
        String filter = " WHERE uuid=? AND " + quote("key") + "=?";
        int balance;
        try (var st = connection.prepareStatement("SELECT " + quote("value") + " FROM " + table("player_meta")
                + filter + " ORDER BY meta_id DESC FOR UPDATE")) {
            bind(st, owner, key);
            try (var rows = st.executeQuery()) {
                byte[] bytes = rows.next() ? rows.getBytes(1) : null;
                if (bytes == null || bytes.length != Integer.BYTES || (balance = Ints.fromByteArray(bytes)) < cost) {
                    throw new SQLException("Insufficient persisted plot grants");
                }
            }
        }
        update(connection, "DELETE FROM " + table("player_meta") + filter, owner, key);
        if (balance > cost) {
            update(connection, "INSERT INTO " + table("player_meta") + " (uuid," + quote("key") + ","
                    + quote("value") + ") VALUES (?,?,?)", owner, key, Ints.toByteArray(balance - cost));
        }
    }

    List<Integer> insertClaims(Connection connection, List<Claim> claims, int grantCost) throws SQLException {
        if (grantCost > 0) {
            UUID owner = claims.getFirst().owner();
            if (owner == null || claims.stream().anyMatch(claim -> !owner.equals(claim.owner()))) {
                throw new SQLException("Grant-funded claims require one owner");
            }
            debitGrants(connection, owner, grantCost);
        }
        List<Integer> ids = new ArrayList<>(claims.size());
        for (Claim claim : claims) ids.add(insertClaim(connection, claim));
        return ids;
    }

    @Override
    public synchronized void createPlotsSafe(List<Plot> input, int grantCost, Runnable success, Runnable failure) {
        List<Plot> plots = List.copyOf(input);
        if (plots.isEmpty() || plots.stream().anyMatch(plot -> pending.containsKey(plot) || plot.temp != 0)) {
            if (failure != null) TaskManager.runTask(failure);
            return;
        }
        List<Claim> claims = plots.stream().map(Claim::capture).toList();
        var batch = submit(c -> insertClaims(c, claims, grantCost));
        for (int i = 0; i < plots.size(); i++) {
            int index = i;
            pending.put(plots.get(i), batch.thenApply(ids -> ids.get(index)));
        }
        batch.whenComplete((ids, error) -> {
            synchronized (this) {
                for (int i = 0; i < plots.size(); i++) {
                    Plot plot = plots.get(i);
                    pending.remove(plot);
                    if (error == null && plot.temp != -1) plot.temp = ids.get(i);
                }
            }
            if (error != null) LOGGER.error("Could not commit {} plot claims", plots.size(), error);
            Runnable callback = error == null ? success : failure;
            if (callback != null) TaskManager.runTask(callback);
        });
    }

    @Override
    public void createPlotAndSettings(Plot plot, Runnable whenDone) {
        createPlotSafe(plot, whenDone, () -> {
            if (plot.getArea().getOwnedPlotAbs(plot.getId()) == plot && plot.temp == 0) {
                plot.getArea().removePlot(plot.getId());
                plot.setOwnerAbs(null);
            }
        });
    }

    @Override
    public void createPlotsAndData(List<Plot> plots, Runnable whenDone) {
        List<Claim> claims = plots.stream().map(Claim::capture).toList();
        submit(c -> {
            for (var claim : claims) insertClaim(c, claim);
            return null;
        }).whenComplete((ignored, error) -> {
            if (error != null) LOGGER.error("Plot copy failed", error);
            else if (whenDone != null) TaskManager.runTask(whenDone);
        });
    }

    @Override
    public synchronized void createCluster(PlotCluster cluster) {
        if (pending.containsKey(cluster)) return;
        var p1 = cluster.getP1();
        var p2 = cluster.getP2();
        String area = cluster.area.toString();
        UUID owner = cluster.owner;
        String alias = cluster.settings.getAlias();
        var result = submit(c -> {
            int id = insert(c, "INSERT INTO " + table("cluster")
                    + " (pos1_x,pos1_z,pos2_x,pos2_z,owner,world) VALUES (?,?,?,?,?,?)",
                    p1.getX(), p1.getY(), p2.getX(), p2.getY(), owner, area);
            update(c, "INSERT INTO " + table("cluster_settings") + " (cluster_id,alias) VALUES (?,?)", id, alias);
            return id;
        });
        pending.put(cluster, result);
        result.whenComplete((id, error) -> {
            synchronized (this) {
                pending.remove(cluster);
                if (error == null) cluster.temp = id;
            }
            if (error != null) LOGGER.error("Could not create plot cluster", error);
        });
    }

    private void change(Object object, String sql, Object... args) {
        var id = key(object);
        var values = Arrays.copyOf(args, args.length + 1);
        write(c -> {
            values[args.length] = id.join();
            return update(c, sql, values);
        });
    }

    @Override
    public void setOwner(Plot plot, UUID uuid) {
        change(plot, "UPDATE " + table("plot") + " SET owner=? WHERE id=?", uuid);
    }

    @Override
    public void setMerged(Plot plot, boolean[] merged) {
        plot.getSettings().setMerged(merged);
        change(plot, "UPDATE " + table("plot_settings") + " SET merged=? WHERE plot_plot_id=?", HashUtil.hash(merged));
    }

    @Override
    public void setAlias(Plot plot, String alias) {
        change(plot, "UPDATE " + table("plot_settings") + " SET alias=? WHERE plot_plot_id=?", alias);
    }

    @Override
    public void setClusterName(PlotCluster cluster, String name) {
        change(cluster, "UPDATE " + table("cluster_settings") + " SET alias=? WHERE cluster_id=?", name);
    }

    @Override
    public void resizeCluster(PlotCluster cluster, PlotId min, PlotId max) {
        change(cluster, "UPDATE " + table("cluster") + " SET pos1_x=?,pos1_z=?,pos2_x=?,pos2_z=? WHERE id=?",
                min.getX(), min.getY(), max.getX(), max.getY());
    }

    @Override
    public void setPosition(Plot plot, String position) {
        change(plot, "UPDATE " + table("plot_settings") + " SET " + quote("position") + "=? WHERE plot_plot_id=?", position == null ? "DEFAULT" : position);
    }

    @Override
    public void setPosition(PlotCluster cluster, String position) {
        change(cluster, "UPDATE " + table("cluster_settings") + " SET " + quote("position") + "=? WHERE cluster_id=?", position == null ? "DEFAULT" : position);
    }

    int putFlag(Connection c, int id, String flag, String value) throws SQLException {
        return update(c, "INSERT INTO " + table("plot_flags") + " (plot_id,flag," + quote("value")
                + ") VALUES (?,?,?)" + database.dialect.upsertFlag(), id, flag, value);
    }

    @Override
    public void setFlag(Plot plot, PlotFlag<?, ?> flag) {
        var id = key(plot);
        String value = flag.toString();
        write(c -> putFlag(c, id.join(), flag.getName(), value));
    }

    @Override
    public void removeFlag(Plot plot, PlotFlag<?, ?> flag) {
        change(plot, "DELETE FROM " + table("plot_flags") + " WHERE flag=? AND plot_id=?", flag.getName());
    }

    private void membership(Object target, String relation, UUID user, boolean add) {
        String field = target instanceof Plot ? "plot_plot_id" : "cluster_id";
        var id = key(target);
        write(c -> {
            update(c, "DELETE FROM " + table(relation) + " WHERE " + field + "=? AND user_uuid=?", id.join(), user);
            if (add) update(c, "INSERT INTO " + table(relation) + " (" + field + ",user_uuid) VALUES (?,?)", id.join(), user);
            return null;
        });
    }

    @Override
    public void setMember(Plot target, UUID user) {
        membership(target, MEMBERS, user, true);
    }

    @Override
    public void removeMember(Plot target, UUID user) {
        membership(target, MEMBERS, user, false);
    }

    @Override
    public void setTrusted(Plot target, UUID user) {
        membership(target, TRUSTED, user, true);
    }

    @Override
    public void removeTrusted(Plot target, UUID user) {
        membership(target, TRUSTED, user, false);
    }

    @Override
    public void setDenied(Plot target, UUID user) {
        membership(target, "plot_denied", user, true);
    }

    @Override
    public void removeDenied(Plot target, UUID user) {
        membership(target, "plot_denied", user, false);
    }

    @Override
    public void setHelper(PlotCluster target, UUID user) {
        membership(target, "cluster_helpers", user, true);
    }

    @Override
    public void removeHelper(PlotCluster target, UUID user) {
        membership(target, "cluster_helpers", user, false);
    }

    @Override
    public void setInvited(PlotCluster target, UUID user) {
        membership(target, "cluster_invited", user, true);
    }

    @Override
    public void removeInvited(PlotCluster target, UUID user) {
        membership(target, "cluster_invited", user, false);
    }

    @Override
    public void deleteSettings(Plot plot) {
        change(plot, "DELETE FROM " + table("plot_settings") + " WHERE plot_plot_id=?");
    }

    @Override
    public void deleteRatings(Plot plot) {
        change(plot, "DELETE FROM " + table("plot_rating") + " WHERE plot_plot_id=?");
    }

    @Override
    public void deleteTrusted(Plot plot) {
        change(plot, "DELETE FROM " + table(MEMBERS) + " WHERE plot_plot_id=?");
    }

    @Override
    public void deleteHelpers(Plot plot) {
        change(plot, "DELETE FROM " + table(TRUSTED) + " WHERE plot_plot_id=?");
    }

    @Override
    public void deleteDenied(Plot plot) {
        change(plot, "DELETE FROM " + table("plot_denied") + " WHERE plot_plot_id=?");
    }

    @Override
    public void createPlotSettings(int id, Plot plot) {
        write(c -> update(c, "INSERT INTO " + table("plot_settings") + " (plot_plot_id) VALUES (?)", id));
    }

    private void deleteClaim(Connection c, int id) throws SQLException {
        for (String relation : List.of("plot_settings","plot_rating","plot_helpers","plot_trusted","plot_denied")) {
            update(c, "DELETE FROM " + table(relation) + " WHERE plot_plot_id=?", id);
        }
        update(c, "DELETE FROM " + table("plot_flags") + " WHERE plot_id=?", id);
        update(c, "DELETE FROM " + table("plot") + " WHERE id=?", id);
    }

    @Override
    public void delete(Plot plot) {
        var id = key(plot);
        write(c -> {
            deleteClaim(c, id.join());
            return null;
        });
    }

    @Override
    public void delete(PlotCluster cluster) {
        var id = key(cluster);
        write(c -> {
            for (String name : List.of("cluster_helpers","cluster_invited","cluster_settings")) {
                update(c, "DELETE FROM " + table(name) + " WHERE cluster_id=?", id.join());
            }
            return update(c, "DELETE FROM " + table("cluster") + " WHERE id=?", id.join());
        });
    }

    @Override
    public void purgeIds(Set<Integer> ids) {
        var copy = Set.copyOf(ids);
        write(c -> {
            for (int id : copy) deleteClaim(c, id);
            return null;
        });
    }

    @Override
    public void purge(PlotArea area, Set<PlotId> plots) {
        // Only evict the same claim we deleted. A different player may have claimed
        // this address by the time the server thread processes the completion.
        record Target(Plot plot, CompletableFuture<Integer> id) {}
        Map<PlotId, Target> snapshot = new HashMap<>();
        for (PlotId pos : plots) {
            Plot original = area.getOwnedPlotAbs(pos);
            if (original != null) snapshot.put(pos, new Target(original, key(original)));
        }
        String world = area.toString();
        submit(c -> {
            try (PreparedStatement st = c.prepareStatement("SELECT id FROM " + table("plot")
                    + " WHERE world=? AND plot_id_x=? AND plot_id_z=? FOR UPDATE")) {
                for (PlotId pos : snapshot.keySet()) {
                    bind(st, world, pos.getX(), pos.getY());
                    try (ResultSet rs = st.executeQuery()) {
                        int expected = snapshot.get(pos).id().join();
                        if (!rs.next() || rs.getInt(1) != expected) {
                            throw new SQLException("Claim changed before purge at " + world + "/" + pos);
                        }
                        deleteClaim(c, expected);
                    }
                }
            }
            return null;
        }).whenComplete((ignored, failure) -> {
            if (failure != null) LOGGER.error("Plot purge failed", failure);
            else TaskManager.runTask(() -> snapshot.forEach((pos, original) -> {
                if (area.getOwnedPlotAbs(pos) == original.plot()) area.removePlot(pos);
            }));
        });
    }

    @Override
    public void setRating(Plot plot, UUID rater, int rating) {
        var id = key(plot);
        write(c -> {
            update(c, "DELETE FROM " + table("plot_rating") + " WHERE plot_plot_id=? AND player=?", id.join(), rater);
            return update(c, "INSERT INTO " + table("plot_rating") + " (plot_plot_id,player,rating) VALUES (?,?,?)",
                    id.join(), rater, rating);
        });
    }

    @Override
    public HashMap<UUID, Integer> getRatings(Plot plot) {
        var id = key(plot);
        return submit(c -> {
            var ratings = new HashMap<UUID, Integer>();
            try (var st = c.prepareStatement("SELECT player,rating FROM " + table("plot_rating") + " WHERE plot_plot_id=?")) {
                st.setInt(1, id.join());
                try (var rs = st.executeQuery()) {
                    while (rs.next()) ratings.put(UUID.fromString(rs.getString(1)), rs.getInt(2));
                }
            }
            return ratings;
        }).join();
    }

    @Override
    public void addPersistentMeta(UUID uuid, String name, byte[] meta, boolean replace) {
        byte[] value = meta.clone();
        write(c -> {
            update(c, "DELETE FROM " + table("player_meta") + " WHERE uuid=? AND " + quote("key") + "=?", uuid, name);
            return update(c, "INSERT INTO " + table("player_meta") + " (uuid," + quote("key") + ","
                    + quote("value") + ") VALUES (?,?,?)", uuid, name, value);
        });
    }

    @Override
    public void removePersistentMeta(UUID uuid, String name) {
        write(c -> update(c, "DELETE FROM " + table("player_meta") + " WHERE uuid=? AND " + quote("key") + "=?", uuid, name));
    }

    @Override
    public void getPersistentMeta(UUID uuid, RunnableVal<Map<String, byte[]>> callback) {
        submit(c -> {
            Map<String, byte[]> result = new HashMap<>();
            try (var st = c.prepareStatement("SELECT * FROM " + table("player_meta") + " WHERE uuid=? ORDER BY meta_id")) {
                st.setString(1, uuid.toString());
                try (var rs = st.executeQuery()) {
                    while (rs.next()) result.put(rs.getString("key"), rs.getBytes("value"));
                }
            }
            return result;
        }).whenComplete((data, failure) -> {
            if (failure != null) LOGGER.error("Player metadata lookup failed", failure);
            else TaskManager.runTaskAsync(() -> callback.run(data));
        });
    }

    private void move(Connection c, int id, String world, PlotId pos) throws SQLException {
        if (update(c, "UPDATE " + table("plot") + " SET world=?,plot_id_x=?,plot_id_z=? WHERE id=?",
                world, pos.getX(), pos.getY(), id) != 1) throw new SQLException("Missing plot " + id);
    }

    @Override
    public void movePlot(Plot original, Plot destination) {
        var id = key(original);
        String world = destination.getArea().toString();
        PlotId pos = destination.getId();
        write(c -> {
            move(c, id.join(), world, pos);
            return null;
        });
    }

    @Override
    public CompletableFuture<Boolean> swapPlots(Plot a, Plot b) {
        var first = key(a);
        var second = key(b);
        // Plot.swapData has already exchanged coordinates in memory.
        var pos1 = a.getId();
        var pos2 = b.getId();
        String area1 = a.getArea().toString();
        String area2 = b.getArea().toString();
        return submit(c -> {
            move(c, first.join(), UUID.randomUUID().toString(), pos1);
            move(c, second.join(), area2, pos2);
            move(c, first.join(), area1, pos1);
            return true;
        });
    }

    @Override
    public void replaceWorld(String from, String to, PlotId min, PlotId max) {
        write(c -> {
            if (min == null) {
                for (String name : List.of("plot", "cluster")) {
                    update(c, "UPDATE " + table(name) + " SET world=? WHERE world=?", to, from);
                }
            } else {
                update(c, "UPDATE " + table("plot") + " SET world=? WHERE world=? AND plot_id_x BETWEEN ? AND ?"
                        + " AND plot_id_z BETWEEN ? AND ?", to, from, min.getX(), max.getX(), min.getY(), max.getY());
                update(c, "UPDATE " + table("cluster") + " SET world=? WHERE world=? AND pos1_x<=? AND pos1_z<=?"
                        + " AND pos2_x>=? AND pos2_z>=?", to, from, max.getX(), max.getY(), min.getX(), min.getY());
            }
            return null;
        });
    }

    @Override
    public void replaceUUID(UUID from, UUID to) {
        if (from.equals(to)) return;
        write(c -> {
            for (String name : List.of("plot", "cluster")) {
                update(c, "UPDATE " + table(name) + " SET owner=? WHERE owner=?", to, from);
            }
            for (String name : List.of("plot_helpers","plot_denied","plot_trusted","cluster_helpers","cluster_invited")) {
                // Both accounts may already be listed on the same plot or cluster.
                // Remove the overlapping source grants before updating the composite keys.
                String relation = table(name);
                String id = name.startsWith("cluster_") ? "cluster_id" : "plot_plot_id";
                try (var overlaps = c.prepareStatement("SELECT DISTINCT " + id + " FROM " + relation
                        + " WHERE user_uuid=? AND " + id + " IN (SELECT " + id + " FROM " + relation
                        + " WHERE user_uuid=?)");
                     var delete = c.prepareStatement("DELETE FROM " + relation + " WHERE " + id + "=? AND user_uuid=?")) {
                    bind(overlaps, from, to);
                    try (var rows = overlaps.executeQuery()) {
                        while (rows.next()) {
                            bind(delete, rows.getInt(1), from);
                            delete.addBatch();
                        }
                    }
                    delete.executeBatch();
                }
                update(c, "UPDATE " + relation + " SET user_uuid=? WHERE user_uuid=?", to, from);
            }
            return null;
        });
    }

    @Override
    public boolean deleteTables() {
        return submit(c -> {
            try (var statement = c.createStatement()) {
                for (String name : PlotSchema.TABLES) statement.executeUpdate("DROP TABLE IF EXISTS " + table(name));
            }
            return true;
        }).join();
    }

    @Override
    public void close() {
        writer.close();
        database.close();
    }

    private void deleteRows(Connection c, Collection<Integer> ids, String name, String field) throws SQLException {
        if (ids.isEmpty()) return;
        if (name.equals("plot")) {
            for (int id : ids) deleteClaim(c, id);
            return;
        }
        try (var st = c.prepareStatement("DELETE FROM " + table(name) + " WHERE " + field + "=?")) {
            for (int id : ids) {
                st.setInt(1, id);
                st.addBatch();
            }
            st.executeBatch();
        }
    }

    @Override
    public boolean convertFlags() {
        if (database.dialect != Database.Dialect.MYSQL) return true;
        try {
            return database.transaction(c -> {
                try (Statement st = c.createStatement();
                     ResultSet rs = st.executeQuery("SELECT * FROM " + table("plot_settings"))) {
                    if (!DBFunc.hasColumn(rs, "flags")) return true;
                    while (rs.next()) {
                        String flags = rs.getString("flags");
                        if (flags == null) continue;
                        for (String entry : flags.split(",")) {
                            String[] parts = entry.split(":", 2);
                            if (parts.length == 2) putFlag(c, rs.getInt("plot_plot_id"), parts[0],
                                    parts[1].replace("¯", ":").replace("´", ","));
                        }
                    }
                }
                return true;
            });
        } catch (SQLException ex) {
            LOGGER.error("Flag conversion failed", ex);
            return false;
        }
    }

    /** Copy a snapshot without modifying live plot IDs or logging credentials. */
    public static CompletableFuture<Void> export(List<Plot> plots, Database.Dialect dialect,
                                                  String prefix, YamlConfiguration worlds) {
        List<Claim> claims = new ArrayList<>(plots.size());
        for (Plot plot : plots) claims.add(Claim.capture(plot));
        CompletableFuture<Void> ready = CompletableFuture.completedFuture(null);
        if (!Settings.Enabled_Components.RATING_CACHE) {
            if (!(DBFunc.dbManager instanceof SQLManager source)) {
                return CompletableFuture.failedFuture(new IllegalStateException("Missing source database for plot ratings"));
            }
            var ids = plots.stream().map(source::key).toList();
            ready = source.submit(c -> {
                Map<Integer, Map<UUID, Integer>> ratings = new HashMap<>();
                for (var id : ids) ratings.put(id.join(), new HashMap<>());
                try (var stmt = c.createStatement();
                     var rs = stmt.executeQuery("SELECT plot_plot_id, player, rating FROM " + source.table("plot_rating"))) {
                    while (rs.next()) {
                        var values = ratings.get(rs.getInt(1));
                        if (values != null) values.put(UUID.fromString(rs.getString(2)), rs.getInt(3));
                    }
                }
                for (int i = 0; i < claims.size(); i++) {
                    claims.set(i, claims.get(i).withRatings(ratings.get(ids.get(i).join())));
                }
                return null;
            });
        }
        return ready.thenRunAsync(() -> {
            try (var manager = new SQLManager(Storage.open(dialect), prefix, worlds)) {
                manager.database.transaction(c -> {
                    for (Claim claim : claims) manager.insertClaim(c, claim);
                    return null;
                });
            } catch (SQLException failure) {
                throw new CompletionException(failure);
            }
        });
    }

    @Override
    public HashMap<String, HashMap<PlotId, Plot>> getPlots() {
        boolean previous = BlockTypeListFlag.skipCategoryVerification;
        try {
            return database.transaction(this::loadPlots);
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot load plots", failure);
        } finally {
            BlockTypeListFlag.skipCategoryVerification = previous;
        }
    }

    private HashMap<String, HashMap<PlotId, Plot>> loadPlots(Connection connection) throws SQLException {
        HashMap<String, HashMap<PlotId, Plot>> newPlots = new HashMap<>();
        HashMap<Integer, Plot> plots = new HashMap<>();
        {
            HashSet<String> areas = new HashSet<>();
            if (this.worldConfiguration.contains("worlds")) {
                ConfigurationSection worldSection = this.worldConfiguration.getConfigurationSection("worlds");
                if (worldSection != null) {
                    for (String worldKey : worldSection.getKeys(false)) {
                        areas.add(worldKey);
                        ConfigurationSection areaSection =
                                worldSection.getConfigurationSection(worldKey + ".areas");
                        if (areaSection != null) {
                            for (String areaKey : areaSection.getKeys(false)) {
                                String[] split = areaKey.split("(?<![;])-");
                                if (split.length == 3) {
                                    areas.add(worldKey + ';' + split[0]);
                                }
                            }
                        }
                    }
                }
            }
            if (areas.isEmpty() && Settings.Enabled_Components.DATABASE_PURGER) {
                throw new IllegalStateException("Refusing to purge with no configured plot worlds");
            }
            HashMap<String, UUID> uuids = new HashMap<>();
            HashMap<String, AtomicInteger> noExist = new HashMap<>();

            /*
             * Getting plots
             */
            try (Statement statement = connection.createStatement()) {
                int id;
                String o;
                UUID user;
                try (ResultSet resultSet = statement.executeQuery(
                        "SELECT id, plot_id_x, plot_id_z, owner, world, timestamp FROM " + table("plot"))) {
                    ArrayList<Integer> toDelete = new ArrayList<>();
                    while (resultSet.next()) {
                        PlotId plot_id = PlotId.of(
                                resultSet.getInt("plot_id_x"),
                                resultSet.getInt("plot_id_z")
                        );
                        id = resultSet.getInt("id");
                        String areaID = resultSet.getString("world");
                        if (!areas.contains(areaID)) {
                            if (Settings.Enabled_Components.DATABASE_PURGER) {
                                toDelete.add(id);
                                continue;
                            } else {
                                AtomicInteger value = noExist.get(areaID);
                                if (value != null) {
                                    value.incrementAndGet();
                                } else {
                                    noExist.put(areaID, new AtomicInteger(1));
                                }
                            }
                        }
                        o = resultSet.getString("owner");
                        user = uuids.get(o);
                        if (user == null) {
                            try {
                                user = UUID.fromString(o);
                            } catch (IllegalArgumentException e) {
                                if (Settings.UUID.FORCE_LOWERCASE) {
                                    user = UUID.nameUUIDFromBytes(
                                            ("OfflinePlayer:" + o.toLowerCase())
                                                    .getBytes(Charsets.UTF_8));
                                } else {
                                    user = UUID.nameUUIDFromBytes(
                                            ("OfflinePlayer:" + o).getBytes(Charsets.UTF_8));
                                }
                            }
                            uuids.put(o, user);
                        }
                        long time;
                        try {
                            Timestamp timestamp = resultSet.getTimestamp("timestamp");
                            time = timestamp.getTime();
                        } catch (SQLException exception) {
                            String parsable = resultSet.getString("timestamp");
                            try {
                                time = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").parse(parsable)
                                        .getTime();
                            } catch (ParseException e) {
                                LOGGER.error("Could not parse date for plot: #{}({};{}) ({})",
                                        id, areaID, plot_id, parsable
                                );
                                time = System.currentTimeMillis() + id;
                            }
                        }
                        Plot p = new Plot(plot_id, user, new HashSet<>(), new HashSet<>(),
                                new HashSet<>(), "", null, null, null,
                                new boolean[]{false, false, false, false}, time, id
                        );
                        HashMap<PlotId, Plot> map = newPlots.get(areaID);
                        if (map != null) {
                            Plot last = map.put(p.getId(), p);
                            if (last != null) {
                                if (Settings.Enabled_Components.DATABASE_PURGER) {
                                    toDelete.add(last.temp);
                                } else {
                                    LOGGER.info(
                                            "Plot #{}({}) in `{}plot` is a duplicate."
                                                    + " Delete this plot or set `database-purger: true` in the settings.yml",
                                            id,
                                            last,
                                            schema.prefix
                                    );
                                }
                            }
                        } else {
                            map = new HashMap<>();
                            newPlots.put(areaID, map);
                            map.put(p.getId(), p);
                        }
                        plots.put(id, p);
                    }
                    deleteRows(connection, toDelete, "plot", "id");
                }
                if (Settings.Enabled_Components.RATING_CACHE) {
                    try (ResultSet r = statement.executeQuery(
                            "SELECT plot_plot_id, player, rating FROM " + table("plot_rating"))) {
                        ArrayList<Integer> toDelete = new ArrayList<>();
                        while (r.next()) {
                            id = r.getInt("plot_plot_id");
                            o = r.getString("player");
                            user = uuids.get(o);
                            if (user == null) {
                                user = UUID.fromString(o);
                                uuids.put(o, user);
                            }
                            Plot plot = plots.get(id);
                            if (plot != null) {
                                plot.getSettings().getRatings().put(user, r.getInt("rating"));
                            } else if (Settings.Enabled_Components.DATABASE_PURGER) {
                                toDelete.add(id);
                            } else {
                                LOGGER.warn("Entry #{}({}) in plot_rating does not exist."
                                        + " Create this plot or set `database-purger: true` in settings.yml", id, plot);
                            }
                        }
                        deleteRows(connection, toDelete, "plot_rating", "plot_plot_id");
                    }
                }

                /*
                 * Getting helpers
                 */
                try (ResultSet r = statement.executeQuery(
                        "SELECT user_uuid, plot_plot_id FROM " + table(TRUSTED))) {
                    ArrayList<Integer> toDelete = new ArrayList<>();
                    while (r.next()) {
                        id = r.getInt("plot_plot_id");
                        o = r.getString("user_uuid");
                        user = uuids.get(o);
                        if (user == null) {
                            user = UUID.fromString(o);
                            uuids.put(o, user);
                        }
                        Plot plot = plots.get(id);
                        if (plot != null) {
                            plot.getTrusted().add(user);
                        } else if (Settings.Enabled_Components.DATABASE_PURGER) {
                            toDelete.add(id);
                        } else {
                            LOGGER.warn("Entry #{}({}) in plot_helpers does not exist."
                                    + " Create this plot or set `database-purger: true` in settings.yml", id, plot);
                        }
                    }
                    deleteRows(connection, toDelete, "plot_helpers", "plot_plot_id");
                }

                /*
                 * Getting trusted
                 */
                try (ResultSet r = statement.executeQuery(
                        "SELECT user_uuid, plot_plot_id FROM " + table(MEMBERS))) {
                    ArrayList<Integer> toDelete = new ArrayList<>();
                    while (r.next()) {
                        id = r.getInt("plot_plot_id");
                        o = r.getString("user_uuid");
                        user = uuids.get(o);
                        if (user == null) {
                            user = UUID.fromString(o);
                            uuids.put(o, user);
                        }
                        Plot plot = plots.get(id);
                        if (plot != null) {
                            plot.getMembers().add(user);
                        } else if (Settings.Enabled_Components.DATABASE_PURGER) {
                            toDelete.add(id);
                        } else {
                            LOGGER.warn("Entry #{}({}) in plot_trusted does not exist."
                                    + " Create this plot or set `database-purger: true` in settings.yml", id, plot);
                        }
                    }
                    deleteRows(connection, toDelete, "plot_trusted", "plot_plot_id");
                }

                /*
                 * Getting denied
                 */
                try (ResultSet r = statement.executeQuery(
                        "SELECT user_uuid, plot_plot_id FROM " + table("plot_denied"))) {
                    ArrayList<Integer> toDelete = new ArrayList<>();
                    while (r.next()) {
                        id = r.getInt("plot_plot_id");
                        o = r.getString("user_uuid");
                        user = uuids.get(o);
                        if (user == null) {
                            user = UUID.fromString(o);
                            uuids.put(o, user);
                        }
                        Plot plot = plots.get(id);
                        if (plot != null) {
                            plot.getDenied().add(user);
                        } else if (Settings.Enabled_Components.DATABASE_PURGER) {
                            toDelete.add(id);
                        } else {
                            LOGGER.warn("Entry #{}({}) in plot_denied does not exist."
                                    + " Create this plot or set `database-purger: true` in settings.yml", id, plot);
                        }
                    }
                    deleteRows(connection, toDelete, "plot_denied", "plot_plot_id");
                }

                try (final ResultSet resultSet = statement
                        .executeQuery("SELECT * FROM " + table("plot_flags"))) {
                    BlockTypeListFlag.skipCategoryVerification =
                            true; // allow invalid tags, as initialized lazily
                    final ArrayList<Integer> toDelete = new ArrayList<>();
                    final Map<Plot, Collection<PlotFlag<?, ?>>> invalidFlags = new HashMap<>();
                    while (resultSet.next()) {
                        id = resultSet.getInt("plot_id");
                        final String flag = resultSet.getString("flag");
                        String value = resultSet.getString("value");
                        final Plot plot = plots.get(id);
                        if (plot != null) {
                            final PlotFlag<?, ?> plotFlag =
                                    GlobalFlagContainer.getInstance().getFlagFromString(flag);
                            if (plotFlag == null) {
                                plot.getFlagContainer().addUnknownFlag(flag, value);
                            } else {
                                value = CaptionUtility.stripClickEvents(plotFlag, value);
                                try {
                                    plot.getFlagContainer().addFlag(plotFlag.parse(value));
                                } catch (final FlagParseException e) {
                                    e.printStackTrace();
                                    LOGGER.error("Plot with ID {} has an invalid value:", id);
                                    LOGGER.error("Failed to parse flag '{}', value '{}': {}",
                                            plotFlag.getName(), e.getValue(), e.getErrorMessage()
                                    );
                                    if (!invalidFlags.containsKey(plot)) {
                                        invalidFlags.put(plot, new ArrayList<>());
                                    }
                                    invalidFlags.get(plot).add(plotFlag);
                                }
                            }
                        } else if (Settings.Enabled_Components.DATABASE_PURGER) {
                            toDelete.add(id);
                        } else {
                            LOGGER.warn("Entry #{}({}) in plot_flags does not exist."
                                    + " Create this plot or set `database-purger: true` in settings.yml", id, plot);
                        }
                    }
                    BlockTypeListFlag.skipCategoryVerification =
                            false; // don't allow invalid tags anymore
                    if (Settings.Enabled_Components.DATABASE_PURGER) {
                        for (final Map.Entry<Plot, Collection<PlotFlag<?, ?>>> plotFlagEntry : invalidFlags
                                .entrySet()) {
                            for (final PlotFlag<?, ?> flag : plotFlagEntry.getValue()) {
                                LOGGER.info(
                                        "Plot {} has an invalid flag ({}). A fix has been attempted",
                                        plotFlagEntry.getKey(), flag.getName()
                                );
                                update(connection, "DELETE FROM " + table("plot_flags") + " WHERE plot_id=? AND flag=?",
                                        plotFlagEntry.getKey().temp, flag.getName());
                            }
                        }
                    }
                    deleteRows(connection, toDelete, "plot_flags", "plot_id");
                }

                try (ResultSet resultSet = statement
                        .executeQuery("SELECT * FROM " + table("plot_settings"))) {
                    ArrayList<Integer> toDelete = new ArrayList<>();
                    while (resultSet.next()) {
                        id = resultSet.getInt("plot_plot_id");
                        Plot plot = plots.get(id);
                        if (plot != null) {
                            plots.remove(id);
                            String alias = resultSet.getString("alias");
                            if (alias != null) {
                                plot.getSettings().setAlias(alias);
                            }
                            String pos = resultSet.getString("position");
                            switch (pos.toLowerCase()) {
                                case "":
                                case "default":
                                case "0,0,0":
                                case "center":
                                case "centre":
                                    break;
                                default:
                                    try {
                                        plot.getSettings().setPosition(BlockLoc.fromString(pos));
                                    } catch (Exception ignored) {
                                    }
                            }
                            int m = resultSet.getInt("merged");
                            boolean[] merged = new boolean[4];
                            for (int i = 0; i < 4; i++) {
                                merged[3 - i] = (m & 1 << i) != 0;
                            }
                            plot.getSettings().setMerged(merged);
                        } else if (Settings.Enabled_Components.DATABASE_PURGER) {
                            toDelete.add(id);
                        } else {
                            LOGGER.warn("Entry #{}({}) in plot_settings does not exist."
                                    + " Create this plot or set `database-purger: true` in settings.yml", id, plot);
                        }
                    }
                    deleteRows(connection, toDelete, "plot_settings", "plot_plot_id");
                }
            }
            if (!plots.entrySet().isEmpty()) {
                for (int missing : plots.keySet()) {
                    update(connection, "INSERT INTO " + table("plot_settings") + " (plot_plot_id) VALUES (?)", missing);
                }
                for (Entry<Integer, Plot> entry : plots.entrySet()) {
                    entry.getValue().getSettings();
                }
            }
            boolean invalidPlot = false;
            for (Entry<String, AtomicInteger> entry : noExist.entrySet()) {
                String worldName = entry.getKey();
                invalidPlot = true;
                if (Settings.DEBUG) {
                    LOGGER.info("Warning! Found {} plots in DB for non existent world: '{}'",
                            entry.getValue().intValue(), worldName
                    );
                }
            }
            if (invalidPlot && Settings.DEBUG) {
                LOGGER.info("Warning! Please create the world(s) or remove the plots using the purge command");
            }
        }
        return newPlots;
    }

    @Override
    public HashMap<String, Set<PlotCluster>> getClusters() {
        try {
            return database.transaction(this::loadClusters);
        } catch (SQLException failure) {
            throw new IllegalStateException("Cannot load clusters", failure);
        }
    }

    private HashMap<String, Set<PlotCluster>> loadClusters(Connection connection) throws SQLException {
        LinkedHashMap<String, Set<PlotCluster>> newClusters = new LinkedHashMap<>();
        HashMap<Integer, PlotCluster> clusters = new HashMap<>();
        {
            HashSet<String> areas = new HashSet<>();
            if (this.worldConfiguration.contains("worlds")) {
                ConfigurationSection worldSection = this.worldConfiguration.getConfigurationSection("worlds");
                if (worldSection != null) {
                    for (String worldKey : worldSection.getKeys(false)) {
                        areas.add(worldKey);
                        ConfigurationSection areaSection =
                                worldSection.getConfigurationSection(worldKey + ".areas");
                        if (areaSection != null) {
                            for (String areaKey : areaSection.getKeys(false)) {
                                String[] split = areaKey.split("(?<![;])-");
                                if (split.length == 3) {
                                    areas.add(worldKey + ';' + split[0]);
                                }
                            }
                        }
                    }
                }
            }
            if (areas.isEmpty() && Settings.Enabled_Components.DATABASE_PURGER) {
                throw new IllegalStateException("Refusing to purge with no configured plot worlds");
            }
            HashMap<String, UUID> uuids = new HashMap<>();
            HashMap<String, Integer> noExist = new HashMap<>();
            /*
             * Getting clusters
             */
            try (Statement stmt = connection.createStatement()) {
                ResultSet resultSet =
                        stmt.executeQuery("SELECT * FROM " + table("cluster"));
                PlotCluster cluster;
                String owner;
                UUID user;
                int id;
                while (resultSet.next()) {
                    PlotId pos1 =
                            PlotId.of(resultSet.getInt("pos1_x"), resultSet.getInt("pos1_z"));
                    PlotId pos2 =
                            PlotId.of(resultSet.getInt("pos2_x"), resultSet.getInt("pos2_z"));
                    id = resultSet.getInt("id");
                    String areaid = resultSet.getString("world");
                    if (!areas.contains(areaid)) {
                        noExist.merge(areaid, 1, Integer::sum);
                    }
                    owner = resultSet.getString("owner");
                    user = uuids.get(owner);
                    if (user == null) {
                        user = UUID.fromString(owner);
                        uuids.put(owner, user);
                    }
                    cluster = new PlotCluster(null, pos1, pos2, user, id);
                    clusters.put(id, cluster);
                    Set<PlotCluster> set =
                            newClusters.computeIfAbsent(areaid, k -> new HashSet<>());
                    set.add(cluster);
                }
                //Getting helpers
                resultSet = stmt.executeQuery(
                        "SELECT user_uuid, cluster_id FROM " + table("cluster_helpers"));
                while (resultSet.next()) {
                    id = resultSet.getInt("cluster_id");
                    owner = resultSet.getString("user_uuid");
                    user = uuids.get(owner);
                    if (user == null) {
                        user = UUID.fromString(owner);
                        uuids.put(owner, user);
                    }
                    cluster = clusters.get(id);
                    if (cluster != null) {
                        cluster.helpers.add(user);
                    } else {
                        LOGGER.warn("Cluster #{}({}) in cluster_helpers does not exist."
                                + " Please create the cluster or remove this entry", id, cluster);
                    }
                }
                // Getting invited
                resultSet = stmt.executeQuery(
                        "SELECT user_uuid, cluster_id FROM " + table("cluster_invited"));
                while (resultSet.next()) {
                    id = resultSet.getInt("cluster_id");
                    owner = resultSet.getString("user_uuid");
                    user = uuids.get(owner);
                    if (user == null) {
                        user = UUID.fromString(owner);
                        uuids.put(owner, user);
                    }
                    cluster = clusters.get(id);
                    if (cluster != null) {
                        cluster.invited.add(user);
                    } else {
                        LOGGER.warn("Cluster #{}({}) in cluster_helpers does not exist."
                                + " Please create the cluster or remove this entry", id, cluster);
                    }
                }
                resultSet =
                        stmt.executeQuery("SELECT * FROM " + table("cluster_settings"));
                while (resultSet.next()) {
                    id = resultSet.getInt("cluster_id");
                    cluster = clusters.get(id);
                    if (cluster != null) {
                        String alias = resultSet.getString("alias");
                        if (alias != null) {
                            cluster.settings.setAlias(alias);
                        }
                        String pos = resultSet.getString("position");
                        switch (pos.toLowerCase()) {
                            case "":
                            case "default":
                            case "0,0,0":
                            case "center":
                            case "centre":
                                break;
                            default:
                                try {
                                    BlockLoc loc = BlockLoc.fromString(pos);
                                    cluster.settings.setPosition(loc);
                                } catch (Exception ignored) {
                                }
                        }
                        int m = resultSet.getInt("merged");
                        boolean[] merged = new boolean[4];
                        for (int i = 0; i < 4; i++) {
                            merged[3 - i] = (m & 1 << i) != 0;
                        }
                        cluster.settings.setMerged(merged);
                    } else {
                        LOGGER.warn("Cluster #{}({}) in cluster_helpers does not exist."
                                + " Please create the cluster or remove this entry", id, cluster);
                    }
                }
                resultSet.close();
            }
            boolean invalidPlot = false;
            for (Entry<String, Integer> entry : noExist.entrySet()) {
                String a = entry.getKey();
                invalidPlot = true;
                LOGGER.warn("Warning! Found {} clusters in DB for non existent area; '{}'", noExist.get(a), a);
            }
            if (invalidPlot) {
                LOGGER.warn("Warning! Please create the world(s) or remove the clusters using the purge command");
            }
        }
        return newClusters;
    }

    @Override
    public void validateAllPlots(Set<Plot> toValidate) {
        // Drain earlier writes before comparing durable state.
        submit(c -> null).join();
        HashMap<String, HashMap<PlotId, Plot>> database = getPlots();
        ArrayList<Plot> toCreate = new ArrayList<>();
        for (Plot plot : toValidate) {
            if (plot.temp == -1) {
                continue;
            }
            if (plot.getArea() == null) {
                LOGGER.error("CRITICAL ERROR IN VALIDATION TASK: {}", plot);
                LOGGER.error("PLOT AREA CANNOT BE NULL! SKIPPING PLOT!");
                LOGGER.info("Delete this entry from your database or set `database-purger: true` in the settings.yml");
                continue;
            }
            HashMap<PlotId, Plot> worldPlots = database.get(plot.getArea().toString());
            if (worldPlots == null) {
                toCreate.add(plot);
                continue;
            }
            Plot dataPlot = worldPlots.remove(plot.getId());
            if (dataPlot == null) {
                toCreate.add(plot);
                continue;
            }
            // A failed move, swap or replacement can leave another claim at this address.
            // Reconciliation must never copy one claim's permissions or merges onto another.
            if (plot.temp != dataPlot.temp || !plot.hasOwner()) {
                LOGGER.error("Skipping inconsistent plot {} in {} (memory ID {}, database ID {})",
                        plot.getId(), plot.getArea(), plot.temp, dataPlot.temp);
                continue;
            }
            if (!plot.getOwnerAbs().equals(dataPlot.getOwnerAbs())) {
                setOwner(plot, plot.getOwnerAbs());
            }
            // trusted
            reconcile(plot.getTrusted(), dataPlot.getTrusted(), id -> setTrusted(plot, id), id -> removeTrusted(plot, id));
            reconcile(plot.getMembers(), dataPlot.getMembers(), id -> setMember(plot, id), id -> removeMember(plot, id));
            reconcile(plot.getDenied(), dataPlot.getDenied(), id -> setDenied(plot, id), id -> removeDenied(plot, id));
            if (!Arrays.equals(plot.getMerged(), dataPlot.getMerged())) setMerged(dataPlot, plot.getMerged());
        }
        if (!toCreate.isEmpty()) {
            LOGGER.error("Validation found {} in-memory plots missing from the database. Check earlier write failures.",
                    toCreate.size());
        }
    }

    private static void reconcile(Set<UUID> current, Set<UUID> stored, Consumer<UUID> add, Consumer<UUID> remove) {
        stored.stream().filter(id -> !current.contains(id)).forEach(remove);
        current.stream().filter(id -> !stored.contains(id)).forEach(add);
    }
}
