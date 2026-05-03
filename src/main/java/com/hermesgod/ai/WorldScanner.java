package com.hermesgod.ai;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * WorldScanner - Scans and summarizes world state for AI context
 *
 * Provides:
 * - Player positions and states
 * - Nearby entities
 * - World events (deaths, achievements)
 * - Ecosystem status (animal populations)
 */
public class WorldScanner {

    // Track last known states for change detection
    private final Map<UUID, PlayerSnapshot> lastPlayerSnapshots = new HashMap<>();
    private final List<WorldEvent> recentEvents = new ArrayList<>();

    /**
     * Get a summary of all players on the server
     */
    public String getPlayerSummary(MinecraftServer server) {
        if (server == null) return "No server";

        StringBuilder sb = new StringBuilder();
        List<ServerPlayer> players = server.getPlayerList().getPlayers();

        sb.append("Players online (").append(players.size()).append("):\n");
        for (ServerPlayer p : players) {
            sb.append("- ").append(p.getName().getString());
            sb.append(" @ (").append((int)p.getX()).append(", ").append((int)p.getY()).append(", ").append((int)p.getZ()).append(")");
            sb.append(" HP:").append((int)p.getHealth()).append("/20");
            sb.append(" Food:").append(p.getFoodData().getFoodLevel()).append("/20");
            sb.append(" XP:").append(p.experienceLevel).append("\n");
        }

        return sb.toString();
    }

    /**
     * Get entities near a specific position
     */
    public String getNearbyEntities(ServerPlayer player, int radius) {
        Level level = player.getCommandSenderWorld();
        Vec3 playerPos = player.position();

        Map<String, Integer> entityCounts = new HashMap<>();
        List<String> notableEntities = new ArrayList<>();

        for (Entity entity : level.getEntities(player, player.getBoundingBox().inflate(radius))) {
            String type = entity.getType().toString();
            String name = type.contains(":") ? type.split(":")[1] : type;

            entityCounts.merge(name, 1, Integer::sum);

            if (entity instanceof Monster) {
                notableEntities.add("Monster " + name + " @ " + (int)entity.getX() + "," + (int)entity.getY() + "," + (int)entity.getZ());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("Nearby entities in ").append(radius).append(" blocks:\n");
        for (Map.Entry<String, Integer> e : entityCounts.entrySet()) {
            sb.append("  ").append(e.getValue()).append("x ").append(e.getKey()).append("\n");
        }
        if (!notableEntities.isEmpty()) {
            sb.append("Threats:\n");
            for (String n : notableEntities) {
                sb.append("  ").append(n).append("\n");
            }
        }

        return sb.toString();
    }

    /**
     * Scan an area for specific blocks
     */
    public Map<String, Integer> scanArea(Level level, BlockPos center, int radius) {
        Map<String, Integer> blockCounts = new HashMap<>();

        for (int x = center.getX() - radius; x <= center.getX() + radius; x++) {
            for (int y = center.getY() - radius; y <= center.getY() + radius; y++) {
                for (int z = center.getZ() - radius; z <= center.getZ() + radius; z++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    BlockState state = level.getBlockState(pos);
                    Block block = state.getBlock();
                    String name = block.builtInRegistryHolder().key().location().getPath();

                    blockCounts.merge(name, 1, Integer::sum);
                }
            }
        }

        return blockCounts;
    }

    /**
     * Track player state changes for event detection
     */
    public void updatePlayerSnapshot(ServerPlayer player) {
        UUID uuid = player.getUUID();
        PlayerSnapshot current = new PlayerSnapshot(player);
        PlayerSnapshot last = lastPlayerSnapshots.get(uuid);

        if (last != null) {
            // Detect events
            if (current.health < last.health && current.health <= 0) {
                addEvent(new WorldEvent("player_death", player.getName().getString(), ""));
            }
            if (current.y < last.y - 10) {
                addEvent(new WorldEvent("player_fell", player.getName().getString(), ""));
            }
        }

        lastPlayerSnapshots.put(uuid, current);
    }

    private void addEvent(WorldEvent event) {
        recentEvents.add(event);
        // Keep only last 20 events
        while (recentEvents.size() > 20) {
            recentEvents.remove(0);
        }
    }

    public List<WorldEvent> getRecentEvents() {
        return new ArrayList<>(recentEvents);
    }

    public String getEventSummary() {
        if (recentEvents.isEmpty()) return "No recent events.";
        StringBuilder sb = new StringBuilder("Recent events:\n");
        for (WorldEvent e : recentEvents) {
            sb.append("- ").append(e).append("\n");
        }
        return sb.toString();
    }

    // Helper classes
    public static class PlayerSnapshot {
        public final String name;
        public final double x, y, z;
        public final int health;
        public final int food;
        public final String dimension;

        public PlayerSnapshot(ServerPlayer player) {
            this.name = player.getName().getString();
            this.x = player.getX();
            this.y = player.getY();
            this.z = player.getZ();
            this.health = (int) player.getHealth();
            this.food = player.getFoodData().getFoodLevel();
            this.dimension = player.getCommandSenderWorld().dimension().location().toString();
        }
    }

    public static class WorldEvent {
        public final String type;
        public final String player;
        public final String details;
        public final long timestamp;

        public WorldEvent(String type, String player, String details) {
            this.type = type;
            this.player = player;
            this.details = details;
            this.timestamp = System.currentTimeMillis();
        }

        @Override
        public String toString() {
            return String.format("[%s] %s: %s (%s)", type, player, details, timestamp);
        }
    }
}
