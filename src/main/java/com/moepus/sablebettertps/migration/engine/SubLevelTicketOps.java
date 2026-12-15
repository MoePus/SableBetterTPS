package com.moepus.sablebettertps.migration.engine;

import com.mojang.logging.LogUtils;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.ticket.SubLevelLoadingTicket;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.storage.SubLevelTicketsSavedData;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

/**
 * Transfers and purges Sable force-load tickets across sub-level migrations and deletions.
 */
final class SubLevelTicketOps {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final @Nullable Field ALL_TICKETS_FIELD = resolveContainerField("allTickets");
    private static final @Nullable Field ACTIVE_TICKETS_FIELD = resolveContainerField("activeTickets");

    private SubLevelTicketOps() {
    }

    private static @Nullable Field resolveContainerField(String name) {
        try {
            Field f = ServerSubLevelContainer.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    static List<SubLevelLoadingTicket<?>> extractAndClearForceLoadTickets(
            ServerLevel level,
            ServerSubLevelContainer container,
            ServerSubLevel sub
    ) {
        var extracted = new ArrayList<SubLevelLoadingTicket<?>>();
        Set<SubLevelLoadingTicket<?>> active = container.collectForceLoadTickets().get(sub);
        if (active != null && !active.isEmpty()) {
            extracted.addAll(active);
            for (SubLevelLoadingTicket<?> ticket : extracted) {
                removeForceLoadTicketUnchecked(container, sub, ticket);
            }
        }
        clearResidualTicketMaps(level, container, sub, sub.getUniqueId());
        return extracted;
    }

    private static <T> void removeForceLoadTicketUnchecked(
            ServerSubLevelContainer container,
            ServerSubLevel sub,
            SubLevelLoadingTicket<T> ticket
    ) {
        container.removeForceLoadTicket(sub, ticket.type(), ticket.key());
    }

    @SuppressWarnings("unchecked")
    static <T> void applyForceLoadTickets(
            ServerLevel level,
            ServerSubLevelContainer container,
            ServerSubLevel sub,
            List<SubLevelLoadingTicket<?>> tickets
    ) {
        if (tickets.isEmpty()) {
            return;
        }
        for (SubLevelLoadingTicket<?> raw : tickets) {
            SubLevelLoadingTicket<T> ticket = (SubLevelLoadingTicket<T>) raw;
            container.addForceLoadTicket(sub, ticket.type(), ticket.key());
        }
        try {
            SubLevelTicketsSavedData.getOrLoad(level).setDirty();
        } catch (Throwable ignored) {
        }
    }

    static void clearResidualTicketMaps(
            ServerLevel level,
            ServerSubLevelContainer container,
            @Nullable ServerSubLevel sub,
            UUID subLevelId
    ) {
        boolean modified = false;
        try {
            if (ACTIVE_TICKETS_FIELD != null && sub != null) {
                Object rawActive = ACTIVE_TICKETS_FIELD.get(container);
                if (rawActive instanceof Map<?, ?> activeMap && activeMap.remove(sub) != null) {
                    modified = true;
                }
            }
            if (ALL_TICKETS_FIELD != null) {
                Object rawAll = ALL_TICKETS_FIELD.get(container);
                if (rawAll instanceof Map<?, ?> allMap && allMap.remove(subLevelId) != null) {
                    modified = true;
                }
            }
            if (modified) {
                SubLevelTicketsSavedData.getOrLoad(level).setDirty();
            }
        } catch (Throwable ex) {
            LOGGER.warn("Failed cleaning force-load ticket maps for sub-level {}", subLevelId, ex);
        }
    }
}
