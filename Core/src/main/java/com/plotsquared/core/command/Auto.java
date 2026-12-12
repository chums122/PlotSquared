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

import cloud.commandframework.services.ServicePipeline;
import com.google.inject.Inject;
import com.plotsquared.core.PlotSquared;
import com.plotsquared.core.configuration.Settings;
import com.plotsquared.core.configuration.caption.TranslatableCaption;
import com.plotsquared.core.database.DBFunc;
import com.plotsquared.core.events.PlayerAutoPlotEvent;
import com.plotsquared.core.events.PlotAutoMergeEvent;
import com.plotsquared.core.events.Result;
import com.plotsquared.core.permissions.Permission;
import com.plotsquared.core.permissions.PermissionHandler;
import com.plotsquared.core.player.MetaDataAccess;
import com.plotsquared.core.player.PlayerMetaDataKeys;
import com.plotsquared.core.player.PlotPlayer;
import com.plotsquared.core.plot.Plot;
import com.plotsquared.core.plot.PlotArea;
import com.plotsquared.core.plot.world.PlotAreaManager;
import com.plotsquared.core.services.plots.AutoQuery;
import com.plotsquared.core.services.plots.AutoService;
import com.plotsquared.core.util.EventDispatcher;
import com.plotsquared.core.util.task.AutoClaimFinishTask;
import io.leangen.geantyref.TypeToken;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

@CommandDeclaration(command = "auto",
        permission = "plots.auto",
        category = CommandCategory.CLAIMING,
        requiredType = RequiredType.NONE,
        usage = "/plot auto [length, width]")
public class Auto extends SubCommand {

    private final PlotAreaManager plotAreaManager;
    private final EventDispatcher eventDispatcher;
    private final ServicePipeline servicePipeline;

    @Inject
    public Auto(
            final @NonNull PlotAreaManager plotAreaManager,
            final @NonNull EventDispatcher eventDispatcher,
            final @NonNull ServicePipeline servicePipeline
    ) {
        this.plotAreaManager = plotAreaManager;
        this.eventDispatcher = eventDispatcher;
        this.servicePipeline = servicePipeline;
        this.servicePipeline.registerServiceType(TypeToken.get(AutoService.class), new AutoService.DefaultAutoService());
        final AutoService.MultiPlotService multiPlotService = new AutoService.MultiPlotService();
        this.servicePipeline.registerServiceImplementation(AutoService.class, multiPlotService,
                Collections.singletonList(multiPlotService)
        );
        final AutoService.SinglePlotService singlePlotService = new AutoService.SinglePlotService();
        this.servicePipeline.registerServiceImplementation(AutoService.class, singlePlotService,
                Collections.singletonList(singlePlotService)
        );
    }

    public static boolean checkAllowedPlots(
            PlotPlayer<?> player, PlotArea plotarea,
            @Nullable Integer allowedPlots, int sizeX, int sizeZ
    ) {
        return sizeX > 0 && sizeZ > 0 && (long) sizeX * sizeZ <= Integer.MAX_VALUE
                && requiredGrants(player, plotarea, allowedPlots == null ? player.getAllowedPlots() : allowedPlots,
                sizeX * sizeZ) >= 0;
    }

    private static int requiredGrants(PlotPlayer<?> player, PlotArea area, int limit, int requested) {
        int count = Settings.Limit.GLOBAL ? player.getPlotCount() : player.getPlotCount(area.getWorldName());
        if (limit - count >= requested) return 0;
        try (var grants = player.accessPersistentMetaData(PlayerMetaDataKeys.PERSISTENT_GRANTED_PLOTS)) {
            int available = Math.max(0, grants.get().orElse(0));
            int remaining = remainingGrants(available, limit - count, requested);
            if (remaining >= 0) return available - remaining;
        }
        player.sendMessage(
                TranslatableCaption.of("permission.cant_claim_more_plots"),
                TagResolver.resolver("amount", Tag.inserting(Component.text(limit)))
        );
        return -1;
    }

    /**
     * Calculates how many granted plots a player has left after an auto claim.
     * <p>
     * Free slots below the plot limit are used first; only the plots that do not fit into them are paid from the
     * grants. A player who is already over the limit has no free slots and pays every requested plot from the grants.
     *
     * @param grantedPlots the grants the player has before the claim
     * @param freeSlots    the plot limit minus the plots the player owns; negative if the player is over the limit
     * @param requested    the number of plots the claim takes, for example 4 for a 2x2 claim
     * @return the grants left after the claim
     */
    static int remainingGrants(final int grantedPlots, final int freeSlots, final int requested) {
        return grantedPlots - Math.max(0, requested - Math.max(freeSlots, 0));
    }

    static boolean canUseSchematic(PlotPlayer<?> player, PlotArea area, @Nullable String schematic, boolean force) {
        if (schematic != null && !schematic.isEmpty()) {
            if (!area.hasSchematic(schematic)) {
                player.sendMessage(
                        TranslatableCaption.of("schematics.schematic_invalid_named"),
                        TagResolver.builder()
                                .tag("schemname", Tag.inserting(Component.text(schematic)))
                                .tag("reason", Tag.inserting(Component.text("non-existent")))
                                .build()
                );
                return false;
            }
            if (!force && (!area.isSchematicClaimSpecify() ||
                    (!player.hasPermission(Permission.PERMISSION_CLAIM_SCHEMATIC.format(schematic))
                            && !player.hasPermission("plots.admin.command.schematic")))) {
                player.sendMessage(
                        TranslatableCaption.of("permission.no_schematic_permission"),
                        TagResolver.resolver("value", Tag.inserting(Component.text(schematic)))
                );
                return false;
            }
        }
        return true;
    }

    // Serialize both commands per player. Grants are charged only after the entire batch commits.
    static boolean submitClaims(PlotPlayer<?> player, PlotArea area, List<Plot> plots, boolean force, Runnable success) {
        if (plots.stream().anyMatch(plot -> plot.getArea() != area || !plot.canClaim(player))) {
            player.sendMessage(TranslatableCaption.of("working.plot_is_claimed"));
            return false;
        }
        int cost = force ? 0 : requiredGrants(player, area, player.getAllowedPlots(), plots.size());
        if (cost < 0) return false;
        try (var pending = player.accessTemporaryMetaData(PlayerMetaDataKeys.TEMPORARY_AUTO)) {
            if (pending.get().orElse(false)) return false;
            pending.set(true);
        }
        Runnable release = () -> {
            try (var pending = player.accessTemporaryMetaData(PlayerMetaDataKeys.TEMPORARY_AUTO)) {
                pending.remove();
            }
        };
        Runnable failure = () -> {
            plots.forEach(plot -> plot.setOwnerAbs(null));
            release.run();
            player.sendMessage(TranslatableCaption.of("working.plot_not_claimed"));
        };
        try {
            plots.forEach(plot -> plot.setOwnerAbs(player.getUUID()));
            DBFunc.createPlotsSafe(plots, Settings.Enabled_Components.PERSISTENT_META ? cost : 0, () -> {
                try {
                    if (cost > 0) spendGrants(player, cost);
                    success.run();
                } finally {
                    release.run();
                }
            }, failure);
        } catch (RuntimeException exception) {
            failure.run();
            throw exception;
        }
        return true;
    }

    private static void spendGrants(PlotPlayer<?> player, int cost) {
        int left = player.applyGrantDebit(cost);
        player.sendMessage(
                TranslatableCaption.of("grants.removed_granted_plot"),
                TagResolver.builder()
                        .tag("used_grants", Tag.inserting(Component.text(cost)))
                        .tag("remaining_grants", Tag.inserting(Component.text(left)))
                        .build()
        );
    }

    @Override
    public boolean onCommand(final PlotPlayer<?> player, String[] args) {
        PlotArea plotarea = player.getApplicablePlotArea();
        if (plotarea == null) {
            final PermissionHandler permissionHandler = PlotSquared.platform().permissionHandler();
            if (permissionHandler.hasCapability(
                    PermissionHandler.PermissionHandlerCapability.PER_WORLD_PERMISSIONS)) {
                for (final PlotArea area : this.plotAreaManager.getAllPlotAreas()) {
                    if (player.hasPermission(area.getWorldName(), "plots.auto")) {
                        if (plotarea != null) {
                            plotarea = null;
                            break;
                        }
                        plotarea = area;
                    }
                }
            }
            if (this.plotAreaManager.getAllPlotAreas().length == 1) {
                plotarea = this.plotAreaManager.getAllPlotAreas()[0];
            }
            if (plotarea == null) {
                player.sendMessage(TranslatableCaption.of("errors.not_in_plot_world"));
                return false;
            }
        }
        int sizeX = 1;
        int sizeZ = 1;
        String schematic = null;
        boolean mega = false;
        if (args.length > 0) {
            try {
                String[] split = args[0].split("[,;]");
                if (split.length == 2) {
                    sizeX = Integer.parseInt(split[0]);
                    sizeZ = Integer.parseInt(split[1]);
                } else {
                    player.sendMessage(
                            TranslatableCaption.of("commandconfig.command_syntax"),
                            TagResolver.resolver("value", Tag.inserting(Component.text(getUsage())))
                    );
                    return true;
                }
                if (sizeX < 1 || sizeZ < 1) {
                    player.sendMessage(TranslatableCaption.of("error.plot_size_negative"));
                    return true;
                }
                if (args.length > 1) {
                    schematic = args[1];
                }
                mega = true;
            } catch (NumberFormatException ignored) {
                sizeX = 1;
                sizeZ = 1;
                schematic = args[0];
            }
        }
        PlayerAutoPlotEvent event = this.eventDispatcher
                .callAuto(player, plotarea, schematic, sizeX, sizeZ);
        if (event.getEventResult() == Result.DENY) {
            player.sendMessage(
                    TranslatableCaption.of("events.event_denied"),
                    TagResolver.resolver("value", Tag.inserting(Component.text("Auto claim")))
            );
            return true;
        }
        boolean force = event.getEventResult() == Result.FORCE;
        sizeX = event.getSizeX();
        sizeZ = event.getSizeZ();
        schematic = event.getSchematic();
        if (!force && mega && !player.hasPermission(Permission.PERMISSION_AUTO_MEGA)) {
            player.sendMessage(
                    TranslatableCaption.of("permission.no_permission"),
                    TagResolver.resolver("node", Tag.inserting(Permission.PERMISSION_AUTO_MEGA))
            );
            return false;
        }
        if (sizeX <= 0 || sizeZ <= 0 || (long) sizeX * sizeZ > Integer.MAX_VALUE
                || (!force && sizeX * sizeZ > Settings.Claim.MAX_AUTO_AREA)) {
            player.sendMessage(
                    TranslatableCaption.of("permission.cant_claim_more_plots_num"),
                    TagResolver.resolver("amount", Tag.inserting(Component.text(Settings.Claim.MAX_AUTO_AREA)))
            );
            return false;
        }
        final int allowed_plots = player.getAllowedPlots();
        try (final MetaDataAccess<Boolean> metaDataAccess =
                     player.accessTemporaryMetaData(PlayerMetaDataKeys.TEMPORARY_AUTO)) {
            if (!force && (metaDataAccess.get().orElse(false) || !checkAllowedPlots(player,
                    plotarea, allowed_plots, sizeX, sizeZ
            ))) {
                return false;
            }
        }

        if (!canUseSchematic(player, plotarea, schematic, force)) return false;

        List<Plot> plots = this.servicePipeline
                .pump(new AutoQuery(player, null, sizeX, sizeZ, plotarea))
                .through(AutoService.class)
                .getResult();

        final List<Plot> chosen = plots == null ? List.of()
                : List.copyOf(this.eventDispatcher.callAutoPlotsChosen(player, plots).getPlots());
        if (chosen.isEmpty() || (!force && chosen.size() > sizeX * sizeZ)) {
            player.sendMessage(TranslatableCaption.of("errors.no_free_plots"));
            return false;
        }
        final PlotArea target = plotarea;
        final String selectedSchematic = schematic;
        return submitClaims(player, target, chosen, force, () -> {
            if (chosen.size() == 1) {
                new AutoClaimFinishTask(player, chosen.getFirst(), target, selectedSchematic, eventDispatcher).call();
                return;
            }
            for (int i = 0; i < chosen.size(); i++) {
                Plot plot = chosen.get(i);
                plot.claim(player, i + 1 == chosen.size(), null, false, true);
                eventDispatcher.callPostAuto(player, plot);
            }
            final PlotAutoMergeEvent mergeEvent = this.eventDispatcher.callAutoMerge(
                    chosen.getFirst(),
                    chosen.stream().map(Plot::getId).collect(Collectors.toList())
            );
            if (!force && mergeEvent.getEventResult() == Result.DENY) {
                player.sendMessage(
                        TranslatableCaption.of("events.event_denied"),
                        TagResolver.resolver("value", Tag.inserting(Component.text("Auto merge")))
                );
                return;
            }
            target.mergePlots(mergeEvent.getPlots(), true);
        });
    }

}
