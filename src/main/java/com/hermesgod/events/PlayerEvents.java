package com.hermesgod.events;

import com.hermesgod.HermesGod;
import com.hermesgod.config.ModConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * PlayerEvents - Handles chat and tick events for HermesGod
 */
public class PlayerEvents {

    private int tickCounter = 0;

    // Track player achievements for prank triggers
    private final Map<UUID, PlayerState> playerStates = new HashMap<>();

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onPlayerChat(ServerChatEvent event) {
        if (ModConfig.currentMode.equals("disabled")) return;
        if (!ModConfig.chatEnabled) return;

        String playerName = event.getPlayer().getName().getString();
        String message = event.getMessage().getString();

        // Let HermesBrain handle it
        HermesGod.brain.onPlayerChat(playerName, message);

        // Don't block the chat - let it through
    }

    @SubscribeEvent
    public void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;

        tickCounter++;
        MinecraftServer server = event.getServer();

        // Update player states every 100 ticks (5 seconds)
        if (tickCounter % 100 == 0) {
            updatePlayerStates(server);
        }

        // Let HermesBrain think periodically
        HermesGod.brain.onTick(server);
    }

    private void updatePlayerStates(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID uuid = player.getUUID();
            PlayerState state = playerStates.computeIfAbsent(uuid, k -> new PlayerState());

            int oldY = state.y;
            state.y = (int) player.getY();
            state.health = (int) player.getHealth();
            state.food = player.getFoodData().getFoodLevel();
            state.dimension = player.getCommandSenderWorld().dimension().location().toString();

            // Track significant events
            if (state.y < oldY - 5) {
                state.fell = true;
            }
            if (state.y > 80 && state.dimension.contains("nether")) {
                state.enteredNether = true;
            }
        }
    }

    public static class PlayerState {
        public int y = 0;
        public int health = 20;
        public int food = 20;
        public String dimension = "";
        public boolean fell = false;
        public boolean enteredNether = false;
        public boolean minedDiamond = false;
        public boolean killedEnderman = false;
    }
}
