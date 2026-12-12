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
package com.plotsquared.bukkit.uuid;

import com.plotsquared.core.uuid.UUIDMapping;
import com.plotsquared.core.uuid.UUIDService;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.user.UserManager;
import org.bukkit.Bukkit;
import org.checkerframework.checker.nullness.qual.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

/**
 * UUID service that uses the LuckPerms API
 */
public class LuckPermsUUIDService implements UUIDService {

    private final Supplier<UserManager> provider;

    public LuckPermsUUIDService() {
        // The service may register after this STARTUP plugin or be unavailable during a reload.
        this(() -> {
            LuckPerms api = Bukkit.getServicesManager().load(LuckPerms.class);
            return api == null ? null : api.getUserManager();
        });
    }

    LuckPermsUUIDService(Supplier<UserManager> provider) {
        this.provider = provider;
    }

    @Override
    public @NonNull List<UUIDMapping> getNames(final @NonNull List<UUID> uuids) {
        final List<UUIDMapping> mappings = new ArrayList<>(uuids.size());
        final UserManager userManager = provider.get();
        if (userManager == null) {
            return mappings;
        }
        for (final UUID uuid : uuids) {
            try {
                final String username = userManager.lookupUsername(uuid).get();
                if (username != null) {
                    mappings.add(new UUIDMapping(uuid, username));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("LuckPerms lookup interrupted");
            } catch (ExecutionException | RuntimeException ignored) {
                // Leave the request unresolved so the next service can try it.
            }
        }
        return mappings;
    }

    @Override
    public @NonNull List<UUIDMapping> getUUIDs(final @NonNull List<String> usernames) {
        final List<UUIDMapping> mappings = new ArrayList<>(usernames.size());
        final UserManager userManager = provider.get();
        if (userManager == null) {
            return mappings;
        }
        for (final String username : usernames) {
            try {
                final UUID uuid = userManager.lookupUniqueId(username).get();
                if (uuid != null) {
                    mappings.add(new UUIDMapping(uuid, username));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new java.util.concurrent.CancellationException("LuckPerms lookup interrupted");
            } catch (ExecutionException | RuntimeException ignored) {
                // Leave the request unresolved so the next service can try it.
            }
        }
        return mappings;
    }

}
