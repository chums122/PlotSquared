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
package com.plotsquared.bukkit.listener;

import com.google.inject.Inject;
import com.plotsquared.core.PlotSquared;
import com.plotsquared.core.configuration.Settings;
import com.plotsquared.core.generator.SquarePlotManager;
import com.plotsquared.core.location.Location;
import com.plotsquared.core.plot.PlotArea;
import com.plotsquared.core.plot.PlotId;
import com.plotsquared.core.plot.PlotManager;
import com.plotsquared.core.plot.world.PlotAreaManager;
import org.bukkit.Chunk;
import org.bukkit.Material;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.checkerframework.checker.nullness.qual.NonNull;

@SuppressWarnings("unused")
public class ChunkListener implements Listener {

    private final PlotAreaManager plotAreaManager;

    @Inject
    public ChunkListener(final @NonNull PlotAreaManager plotAreaManager) {
        this.plotAreaManager = plotAreaManager;
    }

    public boolean unloadChunk(String world, Chunk chunk, boolean safe) {
        return (!safe || !shouldSave(world, chunk.getX(), chunk.getZ())) && chunk.unload(false);
    }

    public boolean shouldSave(String world, int chunkX, int chunkZ) {
        int x = chunkX << 4;
        int z = chunkZ << 4;
        PlotArea area = plotAreaManager.getPlotArea(Location.at(world, x, 1, z));
        // Preserve chunks outside or crossing the boundary of a partial plot area.
        if (area == null || !PlotSquared.get().canAutoTrim(area)
                || !area.contains(x, z) || !area.contains(x + 15, z + 15)) {
            return true;
        }

        // A small or merged plot can intersect the chunk between its corners and center.
        PlotManager manager = area.getPlotManager();
        if (manager instanceof SquarePlotManager square) {
            return square.hasOwnedPlotInChunk(x, z);
        }
        // Custom layouts may not have a regular grid.
        for (int dx = 0; dx < 16; dx++) {
            for (int dz = 0; dz < 16; dz++) {
                PlotId id = manager.getPlotId(x + dx, 1, z + dz);
                if (id != null && area.getOwnedPlotAbs(id) != null) {
                    return true;
                }
            }
        }
        return false;
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        if (Settings.Chunk_Processor.AUTO_TRIM) {
            String world = chunk.getWorld().getName();
            if (plotAreaManager.hasPlotArea(world) && !shouldSave(world, chunk.getX(), chunk.getZ())) {
                event.setSaveChunk(false);
                return;
            }
        }
        processChunk(chunk, true);
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        processChunk(event.getChunk(), false);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent event) {
        this.onInternalEntitySpawn(event);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent event) {
        if (Settings.Chunk_Processor.DISABLE_PHYSICS
                && plotAreaManager.getPlotArea(com.plotsquared.bukkit.util.BukkitUtil.adapt(event.getBlock().getLocation())) != null) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onEntitySpawn(CreatureSpawnEvent event) {
        this.onInternalEntitySpawn(event);
    }

    private void onInternalEntitySpawn(EntitySpawnEvent event) {
        int limit = Settings.Chunk_Processor.MAX_ENTITIES;
        if (limit < 0) {
            return;
        }
        var location = event.getLocation();
        if (!plotAreaManager.hasPlotArea(location.getWorld().getName())) {
            return;
        }
        // Avoid allocating a chunk entity array when the entire world fits below the cap.
        if (location.getWorld().getEntityCount() >= limit
                && location.getChunk().getEntities().length >= limit) {
            event.setCancelled(true);
        }
    }

    private void cleanChunk(final Chunk chunk) {
        // A plugin ticket is temporary and does not change an administrator's force-load flag.
        var plugin = (Plugin) PlotSquared.platform();
        boolean addedTicket = chunk.addPluginChunkTicket(plugin);
        new BukkitRunnable() {
            @Override
            public void run() {
                try {
                    int limit = Settings.Chunk_Processor.MAX_TILES;
                    if (chunk.isLoaded() && limit >= 0) {
                        BlockState[] tiles = getTiles(chunk);
                        int excess = tiles.length - limit;
                        for (int i = 0; i < Math.min(excess, 64); i++) {
                            tiles[i].getBlock().setType(Material.AIR, false);
                        }
                        if (excess > 64) {
                            return;
                        }
                    }
                } catch (RuntimeException error) {
                    finish();
                    throw error;
                }
                finish();
            }

            private void finish() {
                cancel();
                if (addedTicket) {
                    chunk.removePluginChunkTicket(plugin);
                }
            }
        }.runTaskTimer(plugin, 5L, 5L);
    }

    public boolean processChunk(Chunk chunk, boolean unload) {
        int entityLimit = Settings.Chunk_Processor.MAX_ENTITIES;
        int tileLimit = Settings.Chunk_Processor.MAX_TILES;
        if ((entityLimit < 0 && tileLimit < 0) || !plotAreaManager.hasPlotArea(chunk.getWorld().getName())) {
            return false;
        }
        if (entityLimit >= 0 && chunk.getWorld().getEntityCount() > entityLimit) {
            Entity[] entities = chunk.getEntities();
            int toRemove = entities.length - entityLimit;
            for (int i = 0; i < entities.length && toRemove > 0; i++) {
                if (!(entities[i] instanceof Player)) {
                    entities[i].remove();
                    toRemove--;
                }
            }
        }
        if (tileLimit < 0) {
            return false;
        }
        BlockState[] tiles = getTiles(chunk);
        if (tiles.length > tileLimit) {
            if (unload) {
                cleanChunk(chunk);
                return true;
            }

            for (int i = 0; i < (tiles.length - tileLimit); i++) {
                tiles[i].getBlock().setType(Material.AIR, false);
            }
        }
        return false;
    }

    private static BlockState[] getTiles(Chunk chunk) {
        return chunk.getTileEntities(false);
    }

}
