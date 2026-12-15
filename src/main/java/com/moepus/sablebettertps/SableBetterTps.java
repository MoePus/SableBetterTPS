package com.moepus.sablebettertps;

import com.moepus.sablebettertps.config.ConfigManager;
import com.moepus.sablebettertps.migration.engine.StructureMigrationEngine;
import com.mojang.logging.LogUtils;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

@Mod(SableBetterTps.MODID)
public final class SableBetterTps {
    public static final String MODID = "sablebettertps";

    public SableBetterTps() {
        LogUtils.getLogger().info("Active features: {}", ConfigManager.get());
        var bus = NeoForge.EVENT_BUS;
        bus.addListener(this::onServerStarted);
        bus.addListener(this::onServerStopping);
        bus.addListener(this::onServerStopped);
        bus.addListener(this::onServerPostTick);
        bus.addListener(this::onLevelLoad);
        bus.addListener(this::onLevelSave);
    }

    private void onServerStarted(ServerStartedEvent event) {
        StructureMigrationEngine.onServerStarted(event.getServer());
    }

    private void onServerStopping(ServerStoppingEvent event) {
        StructureMigrationEngine.onServerStopping(event.getServer());
    }

    private void onServerStopped(ServerStoppedEvent event) {
        StructureMigrationEngine.onServerStopped(event.getServer());
    }

    private void onServerPostTick(ServerTickEvent.Post event) {
        StructureMigrationEngine.onServerPostTick();
    }

    private void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            StructureMigrationEngine.onLevelLoad(serverLevel);
        }
    }

    private void onLevelSave(LevelEvent.Save event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            StructureMigrationEngine.onLevelSave(serverLevel);
        }
    }
}
