package com.hermesgod;

import com.hermesgod.ai.HermesBrain;
import com.hermesgod.commands.HermesCommands;
import com.hermesgod.config.ModConfig;
import com.hermesgod.events.PlayerEvents;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.lifecycle.FMLCommonSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(HermesGod.MOD_ID)
public class HermesGod {
    public static final String MOD_ID = "hermesgod";
    public static final Logger LOGGER = LogManager.getLogger();

    public static HermesBrain brain;

    public HermesGod() {
        LOGGER.info("HermesGod loading - AI God Mode for Minecraft");

        // Register config
        ModConfig.register();

        // Register event listeners
        MinecraftForge.EVENT_BUS.register(this);
        MinecraftForge.EVENT_BUS.register(new PlayerEvents());

        // Initialize AI brain
        brain = new HermesBrain();
    }

    @SubscribeEvent
    public void onCommonSetup(FMLCommonSetupEvent event) {
        LOGGER.info("HermesGod common setup complete");
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        LOGGER.info("[HermesGod] Server starting - registering commands");

        // Register commands using server's dispatcher
        HermesCommands.register(event.getServer());

        // Set server reference in brain
        brain.setServer(event.getServer());

        LOGGER.info("[HermesGod] Server starting complete - HermesGod is ACTIVE!");
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;

        // Let HermesBrain think periodically
        if (brain != null) {
            brain.onTick(event.getServer());
        }
    }
}
