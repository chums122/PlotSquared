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
package com.plotsquared.core.command;

import com.google.inject.Inject;
import com.plotsquared.core.PlotSquared;
import com.plotsquared.core.configuration.caption.TranslatableCaption;
import com.plotsquared.core.generator.SquarePlotManager;
import com.plotsquared.core.location.Location;
import com.plotsquared.core.location.World;
import com.plotsquared.core.player.PlotPlayer;
import com.plotsquared.core.plot.Plot;
import com.plotsquared.core.plot.PlotArea;
import com.plotsquared.core.plot.PlotAreaType;
import com.plotsquared.core.plot.world.PlotAreaManager;
import com.plotsquared.core.queue.GlobalBlockQueue;
import com.plotsquared.core.queue.QueueCoordinator;
import com.plotsquared.core.util.WorldUtil;
import com.plotsquared.core.util.query.PlotQuery;
import com.plotsquared.core.util.task.RunnableVal;
import com.plotsquared.core.util.task.RunnableVal2;
import com.plotsquared.core.util.task.TaskManager;
import com.plotsquared.core.util.task.TaskTime;
import com.sk89q.worldedit.math.BlockVector2;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@CommandDeclaration(command = "trim",
        permission = "plots.admin",
        usage = "/plot trim <world> [true|false]",
        requiredType = RequiredType.CONSOLE,
        category = CommandCategory.ADMINISTRATION)
public class Trim extends SubCommand {

    private static final Logger LOGGER = LogManager.getLogger("PlotSquared/" + Trim.class.getSimpleName());
    private static volatile boolean TASK = false;

    private final PlotAreaManager plotAreaManager;
    private final WorldUtil worldUtil;
    private final GlobalBlockQueue blockQueue;

    @Inject
    public Trim(
            final @NonNull PlotAreaManager plotAreaManager,
            final @NonNull WorldUtil worldUtil,
            final @NonNull GlobalBlockQueue blockQueue
    ) {
        this.plotAreaManager = plotAreaManager;
        this.worldUtil = worldUtil;
        this.blockQueue = blockQueue;
    }

    /**
     * Runs the result task with the parameters (viable, nonViable).
     *
     * @param worldName  The world name
     * @param result (viable = .mcr to trim, nonViable = .mcr keep)
     * @return success or not
     */
    public static boolean getTrimRegions(
            String worldName,
            final RunnableVal2<Set<BlockVector2>, Set<BlockVector2>> result
    ) {
        if (result == null) {
            return false;
        }
        final List<Plot> plots = PlotQuery.newQuery().inWorld(worldName).asList();
        World<?> world = PlotSquared.platform().getPlatformWorld(worldName);
        result.value1 = new HashSet<>(PlotSquared.platform().worldUtil().getChunkChunks(world));
        result.value2 = new HashSet<>();
        TaskManager.getPlatformImplementation().objectTask(plots, new RunnableVal<>() {
            @Override
            public void run(Plot plot) {
                Location pos1 = plot.getCorners()[0];
                Location pos2 = plot.getCorners()[1];
                int ccx1 = pos1.getX() >> 9;
                int ccz1 = pos1.getZ() >> 9;
                int ccx2 = pos2.getX() >> 9;
                int ccz2 = pos2.getZ() >> 9;
                for (int x = ccx1; x <= ccx2; x++) {
                    for (int z = ccz1; z <= ccz2; z++) {
                        BlockVector2 loc = BlockVector2.at(x, z);
                        if (result.value1.remove(loc)) {
                            result.value2.add(loc);
                        }
                    }
                }
            }
        }).thenRun(() -> TaskManager.getPlatformImplementation().taskLater(result, TaskTime.ticks(1L)));
        return true;
    }

    @Override
    public boolean onCommand(final PlotPlayer<?> player, String[] args) {
        if (args.length < 1 || args.length > 2 || (args.length == 2
                && !"true".equalsIgnoreCase(args[1]) && !"false".equalsIgnoreCase(args[1]))) {
            sendUsage(player);
            return false;
        }
        final String world = args[0];
        if (Trim.TASK) {
            player.sendMessage(TranslatableCaption.of("trim.trim_in_progress"));
            return false;
        }
        Set<PlotArea> areas = plotAreaManager.getPlotAreasSet(world);
        if (areas.size() != 1 || !worldUtil.isWorld(world)) {
            player.sendMessage(TranslatableCaption.of("errors.invalid_plot_world"));
            return false;
        }
        PlotArea area = areas.iterator().next();
        if (area.getType() != PlotAreaType.NORMAL || !(area.getPlotManager() instanceof SquarePlotManager square)
                || !canTrim(area)) {
            player.sendMessage(TranslatableCaption.of("trim.unsafe"));
            return false;
        }
        final boolean includeMixed = args.length == 2 && Boolean.parseBoolean(args[1]);
        player.sendMessage(TranslatableCaption.of("trim.trim_starting"));
        var regions = worldUtil.getChunkChunks(PlotSquared.platform().getPlatformWorld(world)).iterator();
        Trim.TASK = true;
        new Runnable() {
            private BlockVector2 region;
            private int batch;

            @Override
            public void run() {
                try {
                    if (!canTrim(area)) {
                        Trim.TASK = false;
                        player.sendMessage(TranslatableCaption.of("trim.unsafe"));
                        return;
                    }
                    if (region == null) {
                        if (!regions.hasNext()) {
                            Trim.TASK = false;
                            player.sendMessage(TranslatableCaption.of("trim.trim_done"));
                            return;
                        }
                        region = regions.next();
                        batch = 0;
                        if (!includeMixed && hasClaims(region, square)) {
                            region = null;
                            next();
                            return;
                        }
                    }

                    // Do not unlink live region files. Bound the temporary regeneration
                    // clipboard to four by four chunks, then wait for the queue to finish.
                    int x = (region.getX() << 5) + (batch % 8) * 4;
                    int z = (region.getZ() << 5) + (batch / 8) * 4;
                    if (++batch == 64) {
                        region = null;
                    }
                    QueueCoordinator queue = null;
                    for (int dx = 0; dx < 4; dx++) {
                        for (int dz = 0; dz < 4; dz++) {
                            if (square.hasOwnedPlotInChunk((x + dx) << 4, (z + dz) << 4)) {
                                continue;
                            }
                            if (queue == null) {
                                queue = blockQueue.getNewQueue(worldUtil.getWeWorld(world));
                                queue.setShouldGen(false);
                            }
                            queue.regenChunk(x + dx, z + dz);
                        }
                    }
                    if (queue == null) {
                        next();
                    } else {
                        queue.setCompleteTask(this::next);
                        if (!queue.enqueue()) {
                            throw new IllegalStateException("Could not enqueue trim batch");
                        }
                    }
                } catch (RuntimeException failure) {
                    Trim.TASK = false;
                    LOGGER.error("Trim failed for {}", world, failure);
                    player.sendMessage(TranslatableCaption.of("trim.failed"));
                }
            }

            private void next() {
                TaskManager.runTaskLater(this, TaskTime.ticks(1L));
            }
        }.run();
        return true;
    }

    private boolean canTrim(PlotArea area) {
        return PlotSquared.get().canAutoTrim(area)
                && PlotSquared.platform().playerManager().getPlayers().stream()
                .noneMatch(player -> area.getWorldName().equals(player.getLocation().getWorldName()));
    }

    private static boolean hasClaims(BlockVector2 region, SquarePlotManager manager) {
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 32; z++) {
                if (manager.hasOwnedPlotInChunk((region.getX() << 9) + (x << 4), (region.getZ() << 9) + (z << 4))) {
                    return true;
                }
            }
        }
        return false;
    }
}
