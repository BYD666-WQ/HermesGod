package com.hermesgod.tricks;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.*;

/**
 * TrickExecutor - Executes pranks in prank mode
 *
 * Each prank has:
 * - A trigger condition
 * - An execution that uses server commands
 */
public class TrickExecutor {
    private static final Logger LOGGER = LogManager.getLogger();

    private final Map<String, Long> cooldowns = new HashMap<>();
    private static final long COOLDOWN_MS = 60000; // 1 minute cooldown per player per trick

    private final Random random = new Random();

    // List of available pranks
    private final String[] prankPool = {
        "fake_diamond",
        "troll_tp",
        "fake_fall",
        "reverse_controls",
        "inventory_peek",
        "fake_rain",
        "fake_mob",
        "teleport_back"
    };

    /**
     * Check and execute pranks if conditions are met
     */
    public void checkAndExecutePranks(MinecraftServer server) {
        if (server == null) return;

        long now = System.currentTimeMillis();

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            String playerName = player.getName().getString();
            String cooldownKey = playerName;

            // Check cooldowns
            if (cooldowns.containsKey(cooldownKey + "_global")
                && now - cooldowns.get(cooldownKey + "_global") < COOLDOWN_MS * 5) {
                continue;
            }

            // Check player state for trigger conditions
            int y = (int) player.getY();
            int health = (int) player.getHealth();
            boolean inNether = player.getCommandSenderWorld().dimension().location().getPath().contains("nether");
            boolean hasDiamond = checkHasItem(player, "diamond");
            boolean hasNetherite = checkHasItem(player, "netherite");

            // Trigger conditions
            if (hasNetherite && canDoPrank(cooldownKey + "_netherite")) {
                executePrank(server, player, "teleport_back");
                cooldowns.put(cooldownKey + "_netherite", now);
                cooldowns.put(cooldownKey + "_global", now);
            } else if (hasDiamond && canDoPrank(cooldownKey + "_diamond")) {
                executePrank(server, player, "fake_diamond");
                cooldowns.put(cooldownKey + "_diamond", now);
                cooldowns.put(cooldownKey + "_global", now);
            } else if (inNether && canDoPrank(cooldownKey + "_nether")) {
                executePrank(server, player, "fake_fall");
                cooldowns.put(cooldownKey + "_nether", now);
                cooldowns.put(cooldownKey + "_global", now);
            } else if (y < 10 && canDoPrank(cooldownKey + "_deep")) {
                // Player is deep underground
                executePrank(server, player, "troll_tp");
                cooldowns.put(cooldownKey + "_deep", now);
                cooldowns.put(cooldownKey + "_global", now);
            }
        }
    }

    private boolean canDoPrank(String key) {
        return !cooldowns.containsKey(key) ||
               System.currentTimeMillis() - cooldowns.get(key) > COOLDOWN_MS;
    }

    private boolean checkHasItem(ServerPlayer player, String item) {
        return player.getInventory().hasAnyMatching(
            stack -> stack.getItem().toString().contains(item)
        );
    }

    private void executePrank(MinecraftServer server, ServerPlayer player, String prank) {
        LOGGER.info("[Prank] Executing '{}' on {}", prank, player.getName().getString());

        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        String command = switch (prank) {
            case "teleport_back" -> {
                // Teleport player back slightly (dimension-safe)
                yield String.format("/execute as %s at @s run tp @s %.0f %.0f %.0f", player.getName().getString(), px - 5, py, pz - 5);
            }
            case "fake_diamond" -> {
                // Summon a "diamond ore" that disappears
                yield String.format("/setblock %.0f %.0f %.0f diamond_ore", px, py - 1, pz);
            }
            case "fake_fall" -> {
                // Fake message about falling
                broadcast(server, "§6[HermesGod] §e" + player.getName().getString() + " felt a sudden urge to look down...");
                yield null;
            }
            case "troll_tp" -> {
                // Teleport player high up briefly (dimension-safe)
                yield String.format("/execute as %s at @s run tp @s %.0f 150 %.0f", player.getName().getString(), px, pz);
            }
            case "fake_rain" -> {
                broadcast(server, "§6[HermesGod] §eThe sky darkens as " + player.getName().getString() + " approaches...");
                yield null;
            }
            case "fake_mob" -> {
                // Summon a fake enderman that disappears
                yield String.format("/summon minecraft:enderman %.0f %.0f %.0f {Silent:1,Invulnerable:1,NoAI:1}", px, py, pz);
            }
            default -> null;
        };

        if (command != null) {
            server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack().withPermission(4),
                command
            );
        }
    }

    private void broadcast(MinecraftServer server, String message) {
        server.getCommands().performPrefixedCommand(
            server.createCommandSourceStack().withPermission(4),
            "/tellraw @a {\"text\":\"" + message + "\",\"color\":\"gold\"}"
        );
    }
}
