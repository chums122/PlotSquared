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
import com.plotsquared.core.configuration.file.YamlConfiguration;
import com.plotsquared.core.database.Database;
import com.plotsquared.core.database.SQLManager;
import com.plotsquared.core.configuration.Storage;
import com.plotsquared.core.inject.annotations.WorldConfig;
import com.plotsquared.core.player.PlotPlayer;
import com.plotsquared.core.plot.Plot;
import com.plotsquared.core.plot.PlotArea;
import com.plotsquared.core.plot.world.PlotAreaManager;
import com.plotsquared.core.util.query.PlotQuery;
import com.plotsquared.core.util.task.TaskManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;


@CommandDeclaration(command = "database",
        aliases = {"convert"},
        category = CommandCategory.ADMINISTRATION,
        permission = "plots.database",
        requiredType = RequiredType.CONSOLE,
        usage = "/plot database [area] <postgresql | mysql> [prefix]")
public class DatabaseCommand extends SubCommand {

    private static final Logger LOGGER = LogManager.getLogger("PlotSquared/" + DatabaseCommand.class.getSimpleName());

    private final PlotAreaManager plotAreaManager;
    private final YamlConfiguration worldConfiguration;

    @Inject
    public DatabaseCommand(PlotAreaManager plotAreaManager, @WorldConfig YamlConfiguration worldConfiguration) {
        this.plotAreaManager = plotAreaManager;
        this.worldConfiguration = worldConfiguration;
    }

    @Override
    public boolean onCommand(PlotPlayer<?> player, String[] args) {
        if (args.length == 0) return false;
        PlotArea area = plotAreaManager.getPlotAreaByString(args[0]);
        int index = area == null ? 0 : 1;
        if (args.length <= index || args.length > index + 2) return false;
        Database.Dialect dialect;
        try {
            dialect = Database.Dialect.parse(args[index]);
        } catch (IllegalArgumentException ex) {
            player.sendMessage(TranslatableCaption.of("database.invalid_args"));
            return false;
        }
        String prefix = args.length == index + 2 ? args[index + 1] : Storage.prefix();
        if (dialect == Storage.dialect() && prefix.equalsIgnoreCase(Storage.prefix())) {
            player.sendMessage(TranslatableCaption.of("database.invalid_args"));
            return false;
        }
        var plots = PlotSquared.get().sortPlotsByTemp(area == null
                ? PlotQuery.newQuery().allPlots().asList() : area.getPlots());
        player.sendMessage(TranslatableCaption.of("database.starting_conversion"));
        SQLManager.export(plots, dialect, prefix, worldConfiguration).whenComplete((ignored, error) -> {
            if (error != null) LOGGER.error("Plot export failed", error);
            TaskManager.runTask(() -> player.sendMessage(TranslatableCaption.of(
                    error == null ? "database.conversion_done" : "database.conversion_failed")));
        });
        return true;
    }
}
