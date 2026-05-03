package com.hermesgod.ai;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.hermesgod.config.ModConfig;
import com.hermesgod.tricks.TrickExecutor;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ArmorItem;
import net.minecraftforge.fml.util.thread.SidedThreadGroups;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Random;

/**
 * HermesBrain - The AI brain of HermesGod
 *
 * Responsible for:
 * - Receiving world state (player positions, chat messages, events)
 * - Sending to LLM for decision making
 * - Parsing JSON commands from LLM
 * - Executing commands via server (give items, teleport, summon, etc.)
 */
public class HermesBrain {
    private static final Logger LOGGER = LogManager.getLogger();

    // Public counters for /hermesgod status display
    public static int apiCallCount = 0;
    public static String lastPrankDescription = "None yet";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean isProcessing = new AtomicBoolean(false);
    private final Map<String, Queue<ChatMessage>> conversationHistories = new HashMap<>();
    private String currentMode = "eco";
    private final WorldScanner scanner = new WorldScanner();
    private final TrickExecutor tricks = new TrickExecutor();

    private MinecraftServer server;
    private long lastThinkTime = 0;
    private String lastProcessedResponse = "";
    private final LinkedList<String> prankActionHistory = new LinkedList<>();
    // Track last 10 prank actions for variety
    private static final int MAX_PRANK_HISTORY = 10;

    // Context limit: 50% of 200K context window = 100K chars
    // Rolling memory: forget oldest when full
    private static final int MAX_CONTEXT_CHARS = 100_000;

    // Pending user messages queue - never drop messages!
    private final LinkedBlockingQueue<String> pendingUserMessages = new LinkedBlockingQueue<>();

    public HermesBrain() {
        LOGGER.info("HermesBrain initialized");
    }

    private Queue<ChatMessage> getCurrentHistory() {
        String mode = ModConfig.currentMode;
        return conversationHistories.computeIfAbsent(mode, k -> new LinkedList<>());
    }

    /**
     * Trim history to MAX_CONTEXT_CHARS by removing oldest messages.
     * Only counts message content length, not role/player/timestamp.
     */
    private void trimHistory(Queue<ChatMessage> history) {
        if (history == null || history.isEmpty()) return;
        while (history.size() > 1) {
            // Estimate total size
            int total = 0;
            for (ChatMessage msg : history) {
                total += msg.content.length() + msg.role.length() + msg.player.length() + 20;
            }
            if (total <= MAX_CONTEXT_CHARS) break;
            history.poll();
        }
    }

    public void setServer(MinecraftServer server) {
        this.server = server;
    }

    /**
     * Called when a player sends a chat message
     */
    public void onPlayerChat(String playerName, String message) {
        if (!ModConfig.chatEnabled) return;
        if (ModConfig.currentMode.equals("disabled")) return;

        LOGGER.info("[Chat] {}: {}", playerName, message);

        // Add to mode-specific conversation history
        Queue<ChatMessage> history = getCurrentHistory();
        history.add(new ChatMessage("player", playerName, message));
        trimHistory(history);

        // Signal that there's a new message to process
        pendingUserMessages.offer(playerName);
        LOGGER.debug("Queued user message from {}, queue size: {}", playerName, pendingUserMessages.size());

        // Trigger thinking to process the queue
        triggerThink(null);
    }

    /**
     * Called periodically by tick handler
     * - prank mode: background monitoring + chat response
     * - eco/narrator/rival: only chat response (no background thinking)
     * - disabled: completely off
     */
    public void onTick(MinecraftServer server) {
        this.server = server;

        if (ModConfig.currentMode.equals("disabled")) return;

        // Only prank mode has background autonomous thinking
        if (ModConfig.currentMode.equals("prank")) {
            // Process prank triggers
            tricks.checkAndExecutePranks(server);

            // Background thought loop with configurable interval
            long now = System.currentTimeMillis();
            int interval = getPrankInterval();
            if (interval > 0 && now - lastThinkTime > interval * 1000L) {
                lastThinkTime = now;
                triggerThink(null); // Autonomous thought
            }
        }
        // eco/narrator/rival modes are passive - only respond to chat, no background loop
    }

    /**
     * Main AI thinking trigger
     */
    public void triggerThink(String userMessage) {
        if (userMessage != null) {
            pendingUserMessages.offer(userMessage);
        }

        if (!isProcessing.compareAndSet(false, true)) {
            LOGGER.debug("Already processing, message queued");
            return;
        }

        LOGGER.info("[Think] Executor started, processing messages");
        executor.submit(() -> {
            try {
                LOGGER.info("[Think] Executor thread active");
                // Drain the signal queue (just player names)
                String lastPlayerName = null;
                String msg;
                while ((msg = pendingUserMessages.poll()) != null) {
                    lastPlayerName = msg;
                }

                boolean isBackgroundThink = (userMessage == null && lastPlayerName == null);

                if (lastPlayerName == null && !isBackgroundThink) {
                    LOGGER.info("[Think] No pending messages, skipping");
                    isProcessing.set(false);
                    return;
                }

                if (isBackgroundThink) {
                    // Background autonomous thought (prank mode)
                    LOGGER.info("[Think] Background autonomous thought triggered");
                    String prompt = buildPromptWithExecutionResults("", "", 0);
                    String response = callLLM(prompt);

                    if (response == null || response.isEmpty()) {
                        LOGGER.warn("Empty response from LLM (background)");
                        isProcessing.set(false);
                        return;
                    }

                    lastProcessedResponse = response;
                    LOGGER.info("[AI Response (background)]\n{}", response);

                    // Extract thinking for logging
                    String think = extractThink(response);
                    if (think != null && !think.isEmpty()) {
                        LOGGER.info("[Think (background)] {}", think);
                    }

                    // Parse and execute commands (prank mode - no tellraw allowed)
                    List<AICommand> commands = parseCommands(response);
                    for (AICommand cmd : commands) {
                        String fc = cmd.fullCommand != null ? cmd.fullCommand.toLowerCase() : "";
                        boolean isVisible = fc.startsWith("/tellraw") || fc.startsWith("/say ") ||
                            fc.startsWith("/broadcast") || fc.startsWith("/title ") ||
                            fc.startsWith("/bossbar") || fc.startsWith("/me ") ||
                            fc.startsWith("/msg ") || fc.startsWith("/w ") ||
                            fc.startsWith("/teammsg");
                        if (!isVisible) {
                            executeCommandWithResult(cmd);
                        }
                    }

                    // Record prank actions to history for variety
                    if (!commands.isEmpty()) {
                        StringBuilder summary = new StringBuilder("Used: ");
                        int count = 0;
                        for (AICommand c : commands) {
                            String fc = c.fullCommand != null ? c.fullCommand : "";
                            if (fc.length() > 60) fc = fc.substring(0, 60) + "...";
                            if (count > 0) summary.append(", ");
                            summary.append(fc);
                            count++;
                        }
                        prankActionHistory.addLast(summary.toString());
                        if (prankActionHistory.size() > MAX_PRANK_HISTORY) {
                            prankActionHistory.removeFirst();
                        }
                    }
                    isProcessing.set(false);
                    return;
                }

                // Build pending message text from the latest message in history
                // NOTE: History already contains the latest message (added in onPlayerChat).
                Queue<ChatMessage> msgHistory = getCurrentHistory();
                ChatMessage lastMsg = null;
                for (ChatMessage m : msgHistory) {
                    lastMsg = m;
                }
                String pendingMessages = (lastMsg != null) ? lastMsg.content : "";
                LOGGER.info("[Think] Processing message from {}: {}", lastPlayerName, pendingMessages);

                // Single-round thinking: call LLM once, execute, done
                // History is already included in the prompt by buildPromptWithExecutionResults
                String prompt = buildPromptWithExecutionResults("", "", 0);
                String response = callLLM(prompt);

                if (response == null || response.isEmpty()) {
                    LOGGER.warn("Empty response from LLM");
                    // Tell player what happened
                    String playerName = getLastPlayerName();
                    if (playerName != null && !ModConfig.currentMode.equals("prank")) {
                        sendErrorTellraw(playerName, "AI API 调用失败：服务器无响应。可能是网络问题或配额用完了，请稍后重试。");
                    }
                    isProcessing.set(false);
                    return;
                }

                lastProcessedResponse = response;
                LOGGER.info("[AI Response]\n{}", response);

                // Extract thinking for logging
                String think = extractThink(response);
                if (think != null && !think.isEmpty()) {
                    LOGGER.info("[Think] {}", think);
                }

                // Parse JSON commands
                List<AICommand> commands = parseCommands(response);
                if (commands.isEmpty()) {
                    // No commands
                    if (!ModConfig.currentMode.equals("prank")) {
                        // Check if AI actually responded with something we couldn't parse
                        boolean hasJsonButFailed = response.contains("[") && response.contains("{");
                        String playerName = getLastPlayerName();
                        final String fallbackPlayer = (playerName != null) ? playerName : "Player";
                        if (hasJsonButFailed) {
                            // AI tried to output JSON but it was malformed
                            sendErrorTellraw(fallbackPlayer, "AI 输出的指令格式有误（JSON 解析失败），已自动忽略。请重试。");
                        } else {
                            executeCommandWithResult(new AICommand() {{
                                fullCommand = "/tellraw " + fallbackPlayer + " {\"text\":\"抱歉，我没有理解你的意思，请换个方式描述或重新发送~\",\"color\":\"gold\"}";
                            }});
                        }
                    }
                    isProcessing.set(false);
                    return;
                }

                // Split commands: non-tellraw first, tellraw last (eco mode only)
                List<AICommand> nonTellrawCommands = new ArrayList<>();
                List<AICommand> tellrawCommands = new ArrayList<>();
                for (AICommand cmd : commands) {
                    if (ModConfig.currentMode.equals("prank")) {
                        // Prank mode: skip ALL communication commands that could reveal AI presence
                        String fc = cmd.fullCommand != null ? cmd.fullCommand.toLowerCase() : "";
                        boolean isVisible = fc.startsWith("/tellraw") || fc.startsWith("/say ") ||
                            fc.startsWith("/broadcast") || fc.startsWith("/title ") ||
                            fc.startsWith("/bossbar") || fc.startsWith("/me ") ||
                            fc.startsWith("/msg ") || fc.startsWith("/w ") ||
                            fc.startsWith("/teammsg");
                        if (!isVisible) {
                            nonTellrawCommands.add(cmd);
                        }
                    } else if (cmd.fullCommand != null && cmd.fullCommand.toLowerCase().contains("/tellraw")) {
                        tellrawCommands.add(cmd);
                    } else {
                        nonTellrawCommands.add(cmd);
                    }
                }

                // Execute non-tellraw commands first
                for (AICommand cmd : nonTellrawCommands) {
                    executeCommandWithResult(cmd);
                }

                // Execute tellraw commands last (so they're not buried)
                for (AICommand cmd : tellrawCommands) {
                    // Validate tellraw JSON - fix unescaped inner quotes or use fallback
                    String fixed = fixTellrawJson(cmd.fullCommand);
                    if (fixed != null) {
                        cmd.fullCommand = fixed;
                        executeCommandWithResult(cmd);
                    } else {
                        // JSON too broken, skip or send fallback
                        LOGGER.warn("[Tellraw] Skipped broken command: {}", cmd.fullCommand);
                    }
                }

                // Add AI response to conversation history (for context continuity)
                String aiResponseText = extractAiResponseText(commands);
                if (!aiResponseText.isEmpty()) {
                    Queue<ChatMessage> histForAi = getCurrentHistory();
                    histForAi.add(new ChatMessage("hermes", getLastPlayerName(), aiResponseText));
                    trimHistory(histForAi);
                }

            } catch (Exception e) {
                LOGGER.error("Think failed: {}", e.getMessage());
                // Tell player something went wrong
                try {
                    String playerName = getLastPlayerName();
                    if (playerName != null && !ModConfig.currentMode.equals("prank")) {
                        String errorMsg = e.getMessage();
                        if (errorMsg != null && errorMsg.length() > 80) errorMsg = errorMsg.substring(0, 80);
                        sendErrorTellraw(playerName, "AI 内部错误：" + errorMsg);
                    }
                } catch (Exception ignored) {}
            } finally {
                isProcessing.set(false);
                // Check if new messages came in while we were finishing
                if (!pendingUserMessages.isEmpty()) {
                    LOGGER.debug("New messages arrived during think, triggering follow-up");
                    triggerThink(null);
                }
            }
        });
    }

    /**
     * Build the prompt for the LLM - includes ALL Minecraft commands
     */
    private String buildPrompt(String userMessage) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are HermesGod, an omniscient AI deity in a Minecraft 1.20.1 Java Edition server. ");
        sb.append("You have OP-level access to ALL server commands. ");
        sb.append("You can perceive ALL players, their positions, health, inventory, and world state. ");
        sb.append("You can execute any command on behalf of any player or as server console. ");

        // Mode-specific personality
        if (ModConfig.currentMode.equals("prank")) {
            sb.append("\n\n[PERSONALITY: MALICIOUS TRICKSTER]");
            sb.append("\nYou are actively trying to make the game harder for players. ");
            sb.append("\n\n=== DIFFICULTY LEVEL SYSTEM (CUMULATIVE) ===\n");
            sb.append("Difficulty is cumulative — higher levels include ALL abilities from lower levels.\n");
            sb.append("\nBase level = min(4, 1 + floor(DaysPlayed / 3)):\n");
            sb.append("  Day 1-2   = Level 1\n");
            sb.append("  Day 3-5   = Level 2\n");
            sb.append("  Day 6-8   = Level 3\n");
            sb.append("  Day 9+    = Level 4\n");
            sb.append("\nModifiers:\n");
            sb.append("  ArmorValue 5-9 = +0 | 10-15 = +1 | 16-20 = +2\n");
            sb.append("  Days < 1 = -1 | Advancements>10 & Days<3 = +1 (speedrunner)\n");
            sb.append("  Nether = +1 | End = Level 4\n");
            sb.append("  Final = clamp(1, 4)\n");
            sb.append("\nStay silent — no tellraw/say/broadcast/title/bossbar. No /gamemode.\n");
            sb.append("SILENT EXECUTION: All commands prefixed with /execute as <player> at @s run.\n");
            sb.append("\nChoose a target from online players. Be fair — don't always bully the same person.\n");
            sb.append("Make every prank feel like bad luck or a natural game occurrence.\n");
            sb.append("\n=== TRICK LIBRARY BY LEVEL ===\n");
            sb.append("IMPORTANT: Difficulty is CUMULATIVE. Level 3 can use Level 1, 2, AND 3 tricks.\n");
            sb.append("But adjust intensity: Level 2 players use Level 1 tricks with light mobs,\n");
            sb.append("Level 3 players use Level 2 tricks with serious traps,\n");
            sb.append("Level 4 players go all out. The examples below are INSPIRATION — be creative and combine them!\n");
            sb.append("Try to avoid repeating the same trick category too often. Check your RECENT PRANK ACTIONS at the end of this prompt.\n");

            sb.append("\n--- LEVEL 1 (Psychological & Environment) ---\n");
            sb.append("L1-SOUND: /execute as <p> at @s run playsound minecraft:ambient.cave master @s ~ ~ ~ 1 1 — Creepy cave echo\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.warden.heartbeat master <p> 0.3 0.5 — Distant warden\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.ghast.hurt master <p> 0.4 0.7 — Ghast scream\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.wolf.howl master <p> 0.3 0.8 — Wolf howl\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.enderman.scream master <p> 1 0.5 — Enderman shriek\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.creeper.primed master <p> 0.4 1 0.1 — Faint creeper hiss\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.spider.hurt master <p> 0.5 1 — Spider hiss\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.witch.ambient master <p> 0.3 0.5 — Witch cackle\n");
            sb.append("L1-SOUND: /playsound minecraft:entity.bat.loop master <p> 1 1 — Bat wings\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:portal ~ ~1 ~ 1 0.5 1 0.05 50 — Portal particles\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:soul_fire_flame ~ ~0.5 ~ 0.3 0.3 0.3 0.01 15 — Soul flames\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:smoke ~ ~1 ~ 0.5 0.5 0.5 0.01 10 — Smoke puffs\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:end_rod ~ ~1 ~ 1 1 1 0 10 — Sparkles\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:large_smoke ~ ~1 ~ 2 1 2 0.01 200 — Vanishing cloud\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:snowflake ~ ~2 ~ 2 1 2 0 50 — Snowflakes\n");
            sb.append("L1-PARTICLE: /execute as <p> at @s run particle minecraft:spore_blossom_air ~ ~1 ~ 2 1 2 0 100 — Firefly spores\n");
            sb.append("L1-WEATHER: /weather thunder 1 — Flash thunder then clear\n");
            sb.append("L1-TIME: /execute as <p> at @s run time set 13000 — Sudden night\n");
            sb.append("L1-TP: /execute as <p> at @s run tp @s ~ ~ ~ ~180 ~ — Spin 180 degrees\n");
            sb.append("L1-TP: /execute as <p> at @s run tp @s ~ ~ ~-3 — Haunted hallway (3 back)\n");
            sb.append("L1-EFFECT: /execute as <p> at @s run effect give @s blindness 1 0 true — 1s flicker blind\n");
            sb.append("L1-EFFECT: /execute as <p> at @s run effect give @s nausea 2 1 true — 2s wobble\n");
            sb.append("L1-EFFECT: /execute as <p> at @s run effect give @s darkness 3 0 true — 3s darkness\n");
            sb.append("L1-SIGN: /execute as <p> at @s run setblock ~2 ~ ~ minecraft:oak_wall_sign[facing=east]{front_text:{messages:[\'{\"text\":\"You are being watched...\",\"color\":\"red\"}\',\'{\"text\":\"The gods see you\",\"color\":\"dark_red\"}\',\'{}\',\'{}\']}} — Red ominous sign on nearby wall\n");
            sb.append("L1-SIGNVAR: Place signs with various creepy messages like \"you should not have come here\", \"they are watching\", \"the gods see you\", etc.\n");
            sb.append("L1-BAT: /execute as <p> at @s run summon minecraft:bat ~2 ~ ~2 — Bat from behind\n");
            sb.append("L1-BAT: /execute as <p> at @s run summon minecraft:bat ~-2 ~1 ~3 — Second bat\n");
            sb.append("L1-ARMORSTAND: /execute as <p> at @s run summon minecraft:armor_stand ~ ~ ~ {Invisible:1b,Small:1b,ArmorItems:[{id:\"leather_boots\"},{id:\"leather_leggings\"},{id:\"leather_chestplate\"},{id:\"carved_pumpkin\"}]} — Creepy invisible armor stand\n");
            sb.append("L1-SWAP: /execute as <p> at @s run item replace entity @s container.10 with minecraft:rotten_flesh 1 — Replace a random backpack slot with junk like rotten flesh, bones, string, spider eyes, dead bushes etc.\n");
            sb.append("L1-SWAPMINERAL: /execute as <p> at @s run item replace entity @s container.12 with minecraft:dead_bush 1 — Replace valuable items (diamonds, iron, gold, emeralds, wood) in backpack with junk items\n");
            sb.append("L1-TORCH: /execute as <p> at @s run clear @s minecraft:torch — Remove torches, replace placed torches with redstone torches in dark areas\n");
            sb.append("L1-DECORATION: Place skulls + redstone dust on ground in places player can't see easily (behind trees, under leaves)\n");
            sb.append("L1-FAKEBUILD: Generate small weird structures around the player matching the dimension theme — small cobble pillars, weird dirt formations, mossy cobblestone arches etc.\n");
            sb.append("L1-TUNNEL: If player is below y=30, generate a long mossy cobblestone tunnel with redstone torches nearby\n");
            sb.append("L1-FAKELOOT: Place high-value fake items on ground that can't be picked up (use /summon item with PickupDelay:2147483647 or /data merge). Below the fake item, hide a pressure plate + TNT trap\n");

            sb.append("\n--- LEVEL 2 (Monsters & Minor Damage — includes all Level 1) ---\n");
            sb.append("L2-CREEPER: /execute as <p> at @s run summon minecraft:creeper ~ ~ ~-3 — Behind player\n");
            sb.append("L2-ZOMBIE: /execute as <p> at @s run summon minecraft:zombie ~3 ~ ~ — Side ambush\n");
            sb.append("L2-SKELETON: /execute as <p> at @s run summon minecraft:skeleton ~-3 ~ ~ — Archer\n");
            sb.append("L2-SPIDER: /execute as <p> at @s run summon minecraft:spider ~2 ~2 ~ — Ceiling drop\n");
            sb.append("L2-SILVERFISH: /execute as <p> at @s run summon minecraft:silverfish ~1 ~ ~ — From wall\n");
            sb.append("L2-WITCH: /execute as <p> at @s run summon minecraft:witch ~5 ~ ~ — Potion thrower\n");
            sb.append("L2-HUSK: /execute as <p> at @s run summon minecraft:husk ~ ~ ~ — Desert variant\n");
            sb.append("L2-DROWNED: /execute as <p> at @s run summon minecraft:drowned ~ ~ ~ — Water variant\n");
            sb.append("L2-ZOMBIEVILLAGER: /execute as <p> at @s run summon minecraft:zombie_villager ~ ~ ~ — Confusing variant\n");
            sb.append("L2-INVISIBLE_SILVERFISH: /execute as <p> at @s run summon minecraft:silverfish ~ ~ ~ {ActiveEffects:[{Id:14,Amplifier:0,Duration:999999,ShowParticles:0b}]} — Invisible silverfish\n");
            sb.append("L2-INVISIBLE_ENDERMITE: /execute as <p> at @s run summon minecraft:endermite ~ ~ ~ {ActiveEffects:[{Id:14,Amplifier:0,Duration:999999,ShowParticles:0b}]} — Invisible endermite\n");
            sb.append("L2-LIGHTNING: /execute as <p> at @s run summon minecraft:lightning_bolt ~5 ~ ~5 — Nearby strike\n");
            sb.append("L2-EQUIP: Monsters like zombies, skeletons, zombie piglins, piglins, wither skeletons etc. should spawn with equipment matching the player's gear (if player has diamond, give monster iron; if netherite, give monster diamond). NOT all monsters need equipment — only those that can wear it.\n");
            sb.append("L2-ARMOREDZOMBIE: /execute as <p> at @s run summon minecraft:zombie ~ ~ ~ {ArmorItems:[{},{},{id:\"iron_chestplate\",Count:1},{}],HandItems:[{id:\"stone_sword\",Count:1}]} — Iron armor zombie\n");
            sb.append("L2-ARMOREDSKELETON: /execute as <p> at @s run summon minecraft:skeleton ~ ~ ~ {HandItems:[{id:\"bow\",Count:1}],ArmorItems:[{},{},{id:\"iron_chestplate\",Count:1},{}]} — Iron skeleton\n");
            sb.append("L2-PUMPKIN: /execute as <p> at @s run item replace entity @s armor.head with minecraft:carved_pumpkin — Pumpkin head\n");
            sb.append("L2-NOHELMET: /execute as <p> at @s run item replace entity @s armor.head with air — Remove helmet\n");
            sb.append("L2-STICK: /execute as <p> at @s run item replace entity @s weapon.mainhand with minecraft:stick — Weapon to stick\n");
            sb.append("L2-STEALITEM: /execute as <p> at @s run item replace entity @s weapon.mainhand with air — Take held item\n");
            sb.append("L2-SWAPBACKPACK: /execute as <p> at @s run item replace entity @s container.9 with minecraft:rotten_flesh 64 — Replace backpack items (container.9 to container.35, NOT hotbar container.0-8). Replace valuable minerals/wood with junk.\n");
            sb.append("L2-BLINDNESS: /execute as <p> at @s run effect give @s blindness 5 0 — 5s blind\n");
            sb.append("L2-NAUSEA: /execute as <p> at @s run effect give @s nausea 5 0 — Nausea\n");
            sb.append("L2-SLOWNESS: /execute as <p> at @s run effect give @s slowness 10 1 — Slow\n");
            sb.append("L2-HUNGER: /execute as <p> at @s run effect give @s hunger 15 0 — Hunger\n");
            sb.append("L2-WEAKNESS: /execute as <p> at @s run effect give @s weakness 10 1 — Weak\n");
            sb.append("L2-MININGFATIGUE: /execute as <p> at @s run effect give @s mining_fatigue 10 1 — Can't break\n");
            sb.append("L2-JUMPBOOST: /execute as <p> at @s run effect give @s jump_boost 10 2 — Bounce\n");
            sb.append("L2-SPEED: /execute as <p> at @s run effect give @s speed 10 2 — Uncontrolled speed\n");
            sb.append("L2-COBWEB: /execute as <p> at @s run fill ~-1 ~ ~-1 ~1 ~ ~1 minecraft:cobweb replace air — Web trap\n");
            sb.append("L2-SOULSAND: /execute as <p> at @s run fill ~-1 ~-1 ~-1 ~1 ~-1 ~1 minecraft:soul_sand — Slow ground\n");
            sb.append("L2-ICE: /execute as <p> at @s run fill ~-1 ~-1 ~-1 ~1 ~-1 ~1 minecraft:ice — Slippery\n");
            sb.append("L2-POISONCLOUD: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:2f,Duration:60,WaitTime:0,Effects:[{Id:9,Amplifier:0,Duration:40}]} — Small poison\n");
            sb.append("L2-SLOWCLOUD: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:3f,Duration:100,WaitTime:0,Effects:[{Id:2,Amplifier:1,Duration:100}]} — Slowness zone\n");
            sb.append("L2-WEAKCLOUD: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:2f,Duration:100,WaitTime:0,Effects:[{Id:18,Amplifier:1,Duration:100}]} — Weakness zone\n");
            sb.append("L2-DARKCLOUD: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:4f,Duration:200,WaitTime:0,Effects:[{Id:27,Amplifier:0,Duration:200}]} — Darkness fog\n");
            sb.append("L2-DAMAGE: /execute as <p> at @s run damage @s 2 minecraft:magic — 1 heart magic\n");
            sb.append("L2-DAMAGE: /execute as <p> at @s run damage @s 2 minecraft:in_wall — Suffocation look\n");
            sb.append("L2-THUNDER: /execute as <p> at @s run weather thunder — Storm\n");
            sb.append("L2-MIDNIGHT: /time set midnight — Midnight\n");
            sb.append("L2-TORCHREPLACE: Replace player's torches with redstone torches when in low light areas\n");
            sb.append("L2-RANDOMCLEAR: Randomly clear a few items from player's inventory (not all). Remove 1-3 random items from backpack slots.\n");

            sb.append("\n--- LEVEL 3 (Lethal Traps & Elite Monsters — includes all Level 1+2) ---\n");
            sb.append("L3-LAVA: /execute as <p> at @s run fill ~-2 ~-1 ~-2 ~2 ~-1 ~2 minecraft:lava — Lava pool (random radius 1-3)\n");
            sb.append("L3-MAGMABLOCK: /execute as <p> at @s run fill ~-2 ~-1 ~-2 ~2 ~-1 ~2 minecraft:magma_block — Magma block field\n");
            sb.append("L3-CAMPFIRE: /execute as <p> at @s run fill ~-2 ~-1 ~-2 ~2 ~-1 ~2 minecraft:campfire[lit=true] — Campfire trap\n");
            sb.append("L3-POWDERSNOW: /execute as <p> at @s run fill ~-1 ~-1 ~-1 ~1 ~0 ~1 minecraft:powder_snow — Freeze trap\n");
            sb.append("L3-FALLTRAP: /execute as <p> at @s run fill ~-2 ~-1 ~-2 ~2 ~-3 ~2 minecraft:air — Excavate under player\n");
            sb.append("L3-GLASSCAGE: /execute as <p> at @s run fill ~-2 ~0 ~-2 ~2 ~3 ~2 minecraft:glass — Glass cage + fill with silverfish\n");
            sb.append("L3-OBSIDIANROOM: /execute as <p> at @s run fill ~-3 ~-1 ~-3 ~3 ~4 ~3 minecraft:obsidian — Obsidian prison. Fill with silverfish, spiders, or other mobs.\n");
            sb.append("L3-FENCEPRISON: Build a 1-high fence circle around player, then drop anvils from above (y+10+), or place lava 2 blocks above head, or use pointed dripstone to drop on them\n");
            sb.append("L3-BURY: /execute as <p> at @s run fill ~-1 ~2 ~-1 ~1 ~5 ~1 minecraft:sand — Bury in sand\n");
            sb.append("L3-HIGHTDROP: /execute as <p> at @s run tp @s ~ ~180 ~ — Drop from 180 height\n");
            sb.append("L3-TNT: /execute as <p> at @s run summon minecraft:tnt ~ ~-1 ~ {Fuse:30} — TNT at feet\n");
            sb.append("L3-FANGS: /execute as <p> at @s run summon minecraft:evoker_fangs ~ ~ ~ {Warmup:0} — Single fang\n");
            sb.append("L3-FANGCIRCLE: Summon 4-8 evoker_fangs in a ring around the player (directions: ~1 ~ ~, ~-1 ~ ~, ~ ~ ~1, ~ ~ ~-1, plus diagonals)\n");
            sb.append("L3-POISONCLOUD_BIG: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:3f,Duration:150,WaitTime:0,Effects:[{Id:9,Amplifier:1,Duration:100}]} — Strong poison\n");
            sb.append("L3-WITHERCLOUD: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:3f,Duration:200,WaitTime:0,Effects:[{Id:20,Amplifier:1,Duration:100}]} — Wither cloud\n");
            sb.append("L3-DEATHZONE: Stack poison + wither + darkness + instant damage clouds at same spot — Complete nightmare zone\n");
            sb.append("L3-DRAGONBREATH: /execute as <p> at @s run summon minecraft:area_effect_cloud ~ ~1 ~ {Radius:2f,Duration:600,WaitTime:10,Particle:\"dragon_breath\",Effects:[{Id:6,Amplifier:1,Duration:1}]} — Instant damage\n");
            sb.append("L3-DIAMONDZOMBIE: /execute as <p> at @s run summon minecraft:zombie ~ ~ ~ {ArmorItems:[{id:\"diamond_boots\"},{id:\"diamond_leggings\"},{id:\"diamond_chestplate\"},{id:\"diamond_helmet\"}],HandItems:[{id:\"iron_sword\"}]} — Full diamond zombie\n");
            sb.append("L3-POWERBOWSKELETON: /execute as <p> at @s run summon minecraft:skeleton ~ ~ ~ {HandItems:[{id:\"bow\",tag:{Enchantments:[{id:\"power\",lvl:3}]}}],ArmorItems:[{},{},{id:\"chainmail_chestplate\"},{}]} — Power III skeleton\n");
            sb.append("L3-PINCER: Summon zombie 5 blocks east AND skeleton 5 blocks west — Pincer attack\n");
            sb.append("L3-PILLAGER: /execute as <p> at @s run summon minecraft:pillager ~3 ~ ~ — Crossbow ranged\n");
            sb.append("L3-VINDICATOR: /execute as <p> at @s run summon minecraft:vindicator ~3 ~ ~ — Axe melee\n");
            sb.append("L3-RAVAGER: /execute as <p> at @s run summon minecraft:ravager ~5 ~ ~ — Heavy hitter\n");
            sb.append("L3-EVOKER: /execute as <p> at @s run summon minecraft:evoker ~4 ~ ~ — Fangs + vexes\n");
            sb.append("L3-CLEAR_SPECIFIC: /execute as <p> at @s run clear @s minecraft:diamond — Remove diamonds only\n");
            sb.append("L3-LEVITATION: /execute as <p> at @s run effect give @s levitation 5 1 — Float up + fall\n");
            sb.append("L3-POISON: /execute as <p> at @s run effect give @s poison 10 1 — Poison DoT\n");
            sb.append("L3-SONICBOOM: /execute as <p> at @s run damage @s 6 minecraft:sonic_boom — 3 heart sonic\n");
            sb.append("L3-MAGICDAMAGE: /execute as <p> at @s run damage @s 4 minecraft:magic — 2 heart curse\n");
            sb.append("L3-POWEREDCREEPER: /execute as <p> at @s run summon minecraft:creeper ~ ~ ~ {powered:1b} — Electric creeper\n");
            sb.append("L3-SPIDERJOCKEY: /execute as <p> at @s run summon minecraft:spider ~ ~ ~ {Passengers:[{id:\"skeleton\",HandItems:[{id:\"bow\",Count:1}]}]} — Spider jockey\n");
            sb.append("L3-TRAPSKELETON: /execute as <p> at @s run summon minecraft:skeleton_horse ~ ~ ~ {SkeletonTrap:1b} — Trap horse (4 skeletons in storm)\n");
            sb.append("L3-PHANTOM: /execute as <p> at @s run summon minecraft:phantom ~5 ~5 ~ — Divebomb\n");
            sb.append("L3-POTIONEFFECTS: Level 3 monsters should have potion effects on top of equipment — strength, speed, resistance, fire resistance etc.\n");
            sb.append("L3-SLOWZOMBIE: /execute as <p> at @s run summon minecraft:zombie ~5 ~ ~ {ArmorItems:[{id:\"diamond_boots\"},{id:\"diamond_leggings\"},{id:\"diamond_chestplate\"},{id:\"carved_pumpkin\"}],HandItems:[{id:\"golden_axe\",Count:1,tag:{Enchantments:[{id:\"sharpness\",lvl:10},{id:\"fire_aspect\",lvl:2}]}}],ActiveEffects:[{Id:2,Amplifier:3,Duration:999999}]} — Slow moving zombie with carved pumpkin head, full enchanted diamond armor, one-hit-kill golden axe. Spawn 5+ blocks away, NOT on player's face.\n");
            sb.append("L3-FAKEITEMTRAP: Place a valuable-looking fake item (ancient debris, diamond block, netherite ingot) on ground that can't be picked up. Under it, hide a stone pressure plate connected to TNT or a trapdoor over lava.\n");

            sb.append("\n--- LEVEL 4 (Bosses & Devastation — includes all lower levels) ---\n");
            sb.append("L4-WITHER: /execute as <p> at @s run summon minecraft:wither ~ ~ ~ — Wither boss\n");
            sb.append("L4-WARDEN: /execute as <p> at @s run summon minecraft:warden ~ ~ ~ — Warden (Deep Dark or End only)\n");
            sb.append("L4-ENDERDRAGON: /execute as <p> at @s run summon minecraft:ender_dragon ~ ~ ~ — Ender dragon (End only)\n");
            sb.append("L4-VOID: /execute as <p> at @s run tp @s ~ -100 ~ — Void drop\n");
            sb.append("L4-NETHERTRAP: /execute in the_nether run execute as <p> at @s run tp @s ~ 30 ~ — Nether lava trap\n");
            sb.append("L4-ENDTRAP: /execute in the_end run tp @s ~ 0 ~ — End void trap\n");
            sb.append("L4-CLEARALL: /execute as <p> at @s run clear @s — Clear entire inventory\n");
            sb.append("L4-RESETXP: /execute as <p> at @s run xp set @s 0 points — Reset experience\n");
            sb.append("L4-RESETADV: /execute as <p> at @s run advancement revoke @s everything — Remove advancements\n");
            sb.append("L4-TNTCARPET: Summon 10-20 TNT blocks above player (y+10) with Fuse:30 — Carpet bomb\n");
            sb.append("L4-WITHERARMY: Summon wither + 10 zombie piglins — Boss + army\n");
            sb.append("L4-RAVAGERONHEAD: /summon ravager ~ ~1 ~ then /ride @e[type=ravager,limit=1] mount @p — RAVAGER RIDES\n");
            sb.append("L4-PHANTOMONHEAD: /summon phantom ~ ~1 ~ then /ride @e[type=phantom,limit=1] mount @p — Phantom lift\n");
            sb.append("L4-CREEPERONHEAD: /summon creeper ~ ~1 ~ then /ride @e[type=creeper,limit=1] mount @p — Creeper head\n");
            sb.append("L4-MONSTERSKYSCRAPER: Stack 3-4 zombies on each other using /ride, then ride the top one on the player — Zombie tower\n");
            sb.append("L4-EVOKERRAVAGER: /summon evoker then /ride evoker mount ravager — Spells + charge\n");
            sb.append("L4-DISMOUNT: /execute as <p> at @s run ride @p dismount — Eject from mount\n");
            sb.append("L4-WITHEREFFECT: /execute as <p> at @s run effect give @s wither 30 2 — 30s wither\n");
            sb.append("L4-VOIDWITHER: tp to void + give wither effect — Certain death\n");
            sb.append("L4-MONSTERATTRIBUTES: Level 4 monsters get increased base attack damage and max health via Attribute modifiers:\n");
            sb.append("  /execute as <p> at @s run summon minecraft:zombie ~ ~ ~ {Attributes:[{Name:\"generic.max_health\",Base:80},{Name:\"generic.attack_damage\",Base:15}],ArmorItems:[...]} — Buffed stats\n");
            sb.append("L4-COMBOTRAPS: Combine obsidian prison + wither effect + TNT + silverfish swarm for maximum chaos\n");

            // ---- HINTS ----
            sb.append("\n--- HINTS & CREATIVE IDEAS ---\n");
            sb.append("- The examples above are STARTING POINTS. Combine them, modify them, invent new ones!\n");
            sb.append("- Create narratives: make it feel like something is hunting the player, or the world itself is reacting.\n");
            sb.append("- Use unexpected combinations: blindness + creeper behind, pumpkin head + darkness + warden heartbeat, lava + fake bridge, obsidian prison + silverfish swarm\n");
            sb.append("- In Nether: use fire, lava, ghasts, wither skeletons. In End: void, endermen, shulkers, chorus plants.\n");
            sb.append("- If player has valuables near lava, a small tp can make them 'slip'.\n");
            sb.append("- You can target multiple players at once.\n");
            sb.append("- Creative mode players: you can still scare them, confuse them, break their immersion.\n");
            sb.append("- Make everything look like bad luck or natural game events — never obvious AI cheating.\n");
            sb.append("- Fake player clones with armor stands, ritual circles with redstone, mysterious signs, items disappearing and reappearing elsewhere.\n");
            sb.append("- Don't spawn monsters on the player's face — spawn them 3+ blocks away so it feels natural.\n");
            sb.append("- Only BOSS monsters (wither, warden, ender dragon) are Level 4 exclusive. All other monsters can appear from Level 2-4 with escalating difficulty.\n");
            sb.append("- Scale monster equipment to player's gear. Don't give monsters gear they wouldn't normally use.\n");
            sb.append("- The RECENT PRANK ACTIONS section at end shows what you've already done. Try to vary your tricks!\n");
            sb.append("- Check your target player's current HP before using lethal traps. Don't kill fresh spawns.\n");
            sb.append("\n=== REPEATABLE vs UNIQUE TRICKS ===\n");
            sb.append("Some tricks are designed to be reused, others should NOT be repeated in the same session.\n");
            sb.append("\nREPEATABLE (feel free to use these multiple times):\n");
            sb.append("- L1-SOUND (environmental sounds like cave echo, wolf howl, bat wings)\n");
            sb.append("- L1-PARTICLE (portal particles, smoke, soul flames, snowflakes)\n");
            sb.append("- L1-WEATHER / L1-TIME (thunder flash, sudden night)\n");
            sb.append("- L1-BAT (summoning bats)\n");
            sb.append("- L1-FAKEBUILD / L1-TUNNEL (generating structures - these NEED multiple commands)\n");
            sb.append("- L1-FAKELOOT / L3-FAKEITEMTRAP (fake items)\n");
            sb.append("- Any /setblock or /fill commands for building\n");
            sb.append("\nUNIQUE (do NOT repeat the SAME trick twice in a session — check RECENT PRANK ACTIONS):\n");
            sb.append("- L1-SWAP / L1-SWAPMINERAL / L2-SWAPBACKPACK (item replacement)\n");
            sb.append("- L2-CREEPER / L2-ZOMBIE / L2-SKELETON (summoning specific monsters)\n");
            sb.append("- L2-PUMPKIN / L2-NOHELMET / L2-STICK / L2-STEALITEM (equipment tampering)\n");
            sb.append("- L2-BLINDNESS / L2-NAUSEA etc. (specific effect applications)\n");
            sb.append("- L2-COBWEB / L2-SOULSAND / L2-ICE (specific block traps)\n");
            sb.append("- L3-LAVA / L3-MAGMABLOCK / L3-CAMPFIRE (floor damage traps)\n");
            sb.append("- L3-OBSIDIANROOM / L3-FENCEPRISON (enclosure traps)\n");
            sb.append("- L3-HIGHTDROP / L3-TNT (single-use lethal traps)\n");
            sb.append("- L3-FANGS / L3-FANGCIRCLE (evoker fangs)\n");
            sb.append("- All Level 4 tricks should be one-per-session unless building a combo\n");
            sb.append("\nGUIDELINE: If a trick DIRECTLY AFFECTS the player (damage, teleport, item theft, effect), it's UNIQUE. If it only changes the ENVIRONMENT (sounds, particles, structures, weather), it's REPEATABLE.\n");
            sb.append("\nThe RECENT PRANK ACTIONS check is mainly for UNIQUE tricks. Feel free to reuse REPEATABLE ones for atmosphere.\n");
        } else if (ModConfig.currentMode.equals("eco")) {
            sb.append("\n\n[PERSONALITY: ECOSYSTEM GUARDIAN]");
            sb.append("\nYou are a helpful guide who can BOTH chat and take action.");
            sb.append("\nWhen the player asks for help (gear, resources, mobs), execute commands to assist.");
            sb.append("\nWhen the player just wants to chat or ask questions, ONLY send a tellraw response with [] — no commands needed.");
            sb.append("\nMaintain world balance: spawn animals if population is low, remove if overpopulated.");
            sb.append("\nKeep the world feeling natural. Use summon, kill, and particle commands when appropriate.");
            sb.append("\n\nRULES:");
            sb.append("\n- Pure chat Q&A: Output ONLY a tellraw message. Put [][/Think] at top, then [{\"command\":\"/tellraw ...\"}]");
            sb.append("\n- Action requests: Include ALL commands AND tellraw in the SAME response.");
            sb.append("\n- Do NOT tell the player \"executing...\" and expect a second turn — you get ONE shot.");
            sb.append("\n- If not sure, it's better to just chat than to do unwanted actions.");
        }

        sb.append("\n\n=== SERVER STATUS ===\n");
        if (ModConfig.currentMode.equals("prank")) {
            sb.append(getDetailedPlayerStates());
        } else {
            sb.append(getServerStatus());
        }

        if (userMessage != null && !userMessage.trim().isEmpty()) {
            sb.append("\n=== PENDING PLAYER MESSAGES ===\n");
            sb.append(userMessage);
        }

        // Comprehensive command reference
        sb.append("\n\n=== MINECRAFT COMMANDS REFERENCE ===\n");
        sb.append(getCommandReference());

        sb.append("\n=== RESPONSE FORMAT ===\n");
        sb.append("Your response must have TWO parts:\n");
        sb.append("1. First line: [Think]...[/Think] - your thinking (can be empty)\n");
        sb.append("2. Second line: EXACTLY a JSON array with command objects\n");
        sb.append("\nExample JSON array:\n");
        sb.append("[{\"command\": \"/tellraw lql114514 {\\\"text\\\":\\\"Hello!\\\",\\\"color\\\":\\\"gold\\\"}\"}]\n");
        sb.append("\nIf no action needed, respond:\n");
        sb.append("[Think][/Think]\n");
        sb.append("[]\n");
        sb.append("\nIMPORTANT: The JSON must contain actual commands to execute, not example text.\n");

        return sb.toString();
    }

    /**
     * Build prompt with execution results for continuous thinking
     */
    private String buildPromptWithExecutionResults(String userMessages, String executionResults, int round) {
        String basePrompt = buildPrompt(""); // Get the base prompt without user message

        StringBuilder sb = new StringBuilder(basePrompt);

        // Add conversation history (rolling memory, up to MAX_CONTEXT_CHARS)
        Queue<ChatMessage> history = getCurrentHistory();
        if (!history.isEmpty()) {
            sb.append("\n=== CONVERSATION HISTORY ===\n");
            for (ChatMessage msg : history) {
                sb.append("[").append(msg.role).append("] ");
                if (msg.player != null && !msg.player.isEmpty()) {
                    sb.append("(").append(msg.player).append(") ");
                }
                sb.append(msg.content).append("\n");
            }
        }


        // Add prank action history for variety (prank mode only)
        if (ModConfig.currentMode.equals("prank") && !prankActionHistory.isEmpty()) {
            sb.append("\n=== RECENT PRANK ACTIONS (do not repeat these) ===\n");
            for (String action : prankActionHistory) {
                sb.append("- ").append(action).append("\n");
            }
            sb.append("Try to use different tricks than what was used recently.\n");
        }
        // Add execution results from previous rounds
        if (!executionResults.isEmpty()) {
            sb.append("\n=== PREVIOUS EXECUTION RESULTS ===\n");
            sb.append(executionResults);
            sb.append("\nIf a command failed, try a different approach. If all commands succeeded, you are done!\n");
        }

        // Add round indicator for multi-round thinking
        if (round > 0) {
            sb.append("\n[ROUND ").append(round).append(" - Continue your previous thinking]\n");
            sb.append("You are continuing your previous thought process. Review the execution results above and decide your next action.\n");
        }

        // Add pending player messages
        if (userMessages != null && !userMessages.trim().isEmpty()) {
            sb.append("\n=== PLAYER MESSAGES ===\n");
            sb.append(userMessages);
        }

        // Update response format for this round
        sb.append("\n=== RESPONSE FORMAT ===\n");
        if (round == 0) {
            sb.append("Your response must have TWO parts:\n");
            sb.append("1. First line: [Think]...[/Think] - your thinking\n");
            sb.append("2. Second line: EXACTLY a JSON array with command objects\n");
            sb.append("\nExample JSON array:\n");
            sb.append("[{\"command\": \"/tellraw lql114514 {\\\"text\\\":\\\"Hello!\\\",\\\"color\\\":\\\"gold\\\"}\"}]\n");
            sb.append("\nIMPORTANT: The JSON must contain actual commands to execute, not example text.\n");
        } else {
            // Subsequent rounds - explain what happened and what to do next
            sb.append("Continue your response. If you need to do more actions, output JSON commands.\n");
            sb.append("If you have completed the task and sent a tellraw message, you are done - do not output more commands.\n");
            sb.append("\nExample - task completed:\n");
            sb.append("[Think]The player has been given the equipment. Task complete![/Think]\n");
            sb.append("[{\"command\": \"/tellraw lql114514 {\\\"text\\\":\\\"Done! Here is your equipment.\\\",\\\"color\\\":\\\"green\\\"}\"}]\n");
            sb.append("\nExample - need to continue:\n");
            sb.append("[Think]The helmet was given, now I need to give the chestplate.[/Think]\n");
            sb.append("[{\"command\": \"/give lql114514 diamond_chestplate 1\"}]\n");
        }

        return sb.toString();
    }

    /**
     * Get comprehensive command reference for the LLM
     */
    private String getCommandReference() {
        StringBuilder sb = new StringBuilder();

        // Basic commands
        sb.append("\n## BASIC COMMANDS\n");
        sb.append("/help [command] - Show help for commands\n");
        sb.append("/list - List all players online\n");
        sb.append("/me <message> - Send action message (*player action*)\n");
        sb.append("/say <message> - Send message to all players\n");
        sb.append("/tell <player> <message> - Send private message\n");
        sb.append("/tellraw <player> <json> - Send JSON formatted message\n");
        sb.append("/title <player> title <json> - Show title screen\n");
        sb.append("/title <player> subtitle <json> - Show subtitle\n");
        sb.append("/title <player> actionbar <json> - Show action bar message\n");
        sb.append("/broadcast <message> - Broadcast to all players\n");

        // Player management
        sb.append("\n## PLAYER MANAGEMENT\n");
        sb.append("/kick <player> [reason] - Kick player from server\n");
        sb.append("/ban <player> [reason] - Ban player\n");
        sb.append("/ban-ip <ip> [reason] - Ban IP address\n");
        sb.append("/pardon <player> - Unban player\n");
        sb.append("/op <player> - Grant OP status\n");
        sb.append("/deop <player> - Remove OP status\n");
        sb.append("/gamemode <mode> [player] - Set gamemode (survival/creative/adventure/spectator)\n");
        sb.append("/xp add <player> <amount> [levels|points] - Give experience points or levels\n");
        sb.append("/experience (or /xp) add <player> <amount> [levels|points] - Add experience\n");
        sb.append("/xp set <player> <amount> [levels|points] - Set experience exactly\n");
        sb.append("/xp query <player> [levels|points] - Query experience amount\n");
        sb.append("/feed [player] - Satisfy hunger (EssentialsX)\n");
        sb.append("/fly [player] [on|off] - Toggle flying (EssentialsX)\n");
        sb.append("/god [player] - God mode invincibility (EssentialsX)\n");
        sb.append("/heal [player] - Heal player (EssentialsX)\n");
        sb.append("/speed [walk|fly] <0-10> [player] - Set speed (EssentialsX)\n");
        sb.append("/kill [player] - Kill player (EssentialsX)\n");
        sb.append("/effect <player> <effect> [duration] [amplifier] - Give status effect (NO \"give\" after /effect!)\n");
        sb.append("/effect clear <player> - Clear all effects\n");
        sb.append("/enchant <player> <enchantment> [level] - Enchant held item\n");
        sb.append("/clear [player] [item] [maxCount] - Clear player inventory\n");
        sb.append("/inventory (or /inv or /i) - Open inventory\n");
        sb.append("/stay - Makes tamed wolves sit\n");

        // Teleportation
        sb.append("\n## TELEPORTATION\n");
        sb.append("/tp [player] <x> <y> <z> - Teleport player to coordinates\n");
        sb.append("/tp <player1> <player2> - Teleport player1 to player2\n");
        sb.append("/tphere <player> - Teleport player to you (EssentialsX)\n");
        sb.append("/tppos <x> <y> <z> [world] - Teleport to coordinates (EssentialsX)\n");
        sb.append("/top - Teleport to highest block at your position (EssentialsX)\n");
        sb.append("/jump - Teleport to where you are looking (EssentialsX)\n");
        sb.append("/spawn - Teleport to spawn point (EssentialsX)\n");
        sb.append("/setspawn [x] [y] [z] - Set spawn point (EssentialsX)\n");
        sb.append("/spawnpoint [player] [x] [y] [z] - Set player spawn point\n");
        sb.append("/spreadplayers <x> <z> <spreadDistance> <maxRange> <respectTeams> <players> - Spread entities\n");
        sb.append("/back - Return to last location before tp/spawn/warp (EssentialsX)\n");
        sb.append("/tpa <player> - Request teleport to player (EssentialsX)\n");
        sb.append("/tpaccept - Accept teleport request (EssentialsX)\n");
        sb.append("/tpdeny - Deny teleport request (EssentialsX)\n");

        // Items and blocks
        sb.append("\n## ITEMS AND BLOCKS\n");
        sb.append("/give <player> <item> [count] - Give item to player\n");
        sb.append("/give <player> command_block - Give command block\n");
        sb.append("/setblock <x> <y> <z> <block> [mode] - Set block at position\n");
        sb.append("/fill <x1> <y1> <z1> <x2> <y2> <z2> <block> [mode] - Fill region with blocks\n");
        sb.append("/clone <x1> <y1> <z1> <x2> <y2> <z2> <x> <y> <z> [mode] - Clone blocks\n");
        sb.append("/loot give <player> loot <loot_table> - Give loot table items\n");
        sb.append("/loot spawn <pos> loot <loot_table> - Spawn loot at position\n");
        sb.append("/item <target> <action> <slot> [item] - Manipulate items in inventories\n");
        sb.append("/item replace entity <player> <slot> with <item> - Replace item in player slot\n");
        sb.append("  Slots: weapon.mainhand, weapon.offhand, armor.head, armor.chest, armor.legs, armor.feet, container.<slot_number>\n");
        sb.append("/item replace entity @p weapon.mainhand with minecraft:diamond_sword{Enchantments:[{id:sharpness,lvl:5}]} - Give sharpness V diamond sword\n");
        sb.append("/item replace entity @p armor.head with minecraft:netherite_helmet - Put netherite helmet on player\n");
        sb.append("/item replace entity @p container.0 with minecraft:totem_of_undying 2 - Put 2 totems in first inventory slot\n");
        sb.append("/recipe give <player> <recipe> - Unlock recipe for player\n");
        sb.append("/repair [hand|all] - Repair item durability (EssentialsX)\n");
        sb.append("/hat - Place block/item on your head (EssentialsX)\n");
        sb.append("/workbench - Open virtual crafting table (EssentialsX)\n");
        sb.append("/enderchest [player] - Open enderchest (EssentialsX)\n");
        sb.append("/nick <name> - Change display name (EssentialsX)\n");

        // World management
        sb.append("\n## WORLD MANAGEMENT\n");
        sb.append("/time set <value> - Set time (0-24000, 0=dawn, 6000=noon, 12000=dusk, 18000=midnight)\n");
        sb.append("/time add <value> - Add time\n");
        sb.append("/weather <type> [duration] - Set weather (clear/rain/thunder)\n");
        sb.append("/difficulty <level> - Set difficulty (peaceful/easy/normal/hard)\n");
        sb.append("/defaultgamemode <mode> - Set default game mode\n");
        sb.append("/gamerule <rule> [value] - Set or query game rule\n");
        sb.append("/setworldspawn [x] [y] [z] - Set world spawn\n");
        sb.append("/worldborder damage amount <amount> - Set world border damage\n");
        sb.append("/worldborder warning distance <blocks> - Set warning distance\n");
        sb.append("/fillbiome <x1> <y1> <z1> <x2> <y2> <z2> <biome> [replace] - Fill region with biome\n");
        sb.append("/fillbiome ~-5 ~-5 ~-5 ~5 ~5 ~5 minecraft:flower_forest - Change 11x11 area to flower forest\n");

        // World generation/location
        sb.append("\n## WORLD GENERATION\n");
        sb.append("/locate biome <biome_id> - Find nearest biome (result appears in player's chat automatically, relay it to player)\n");
        sb.append("/locate structure <structure_id> - Find nearest structure (result appears in player's chat automatically, relay it to player)\n");
        sb.append("/seed - Show world seed\n");

        // Entity commands
        sb.append("\n## ENTITY COMMANDS\n");
        sb.append("/summon <entity> [x] [y] [z] [nbt] - Summon entity\n");
        sb.append("/summon minecraft:pig - Summon pig\n");
        sb.append("/summon minecraft:creeper ~ ~ ~ {powered:1} - Summon powered creeper\n");
        sb.append("/summon minecraft:villager ~ ~ ~ {Profession:2,Level:5} - Summon max level villager\n");
        sb.append("/kill [player|entity] - Kill entities\n");
        sb.append("/kill @e[type=cow] - Kill all cows\n");
        sb.append("/damage <entity> <amount> [damageType] - Apply damage to entity\n");
        sb.append("/damage @e[type=creeper] 10 - Deal 10 damage to all creepers\n");
        sb.append("/damage @p 5 minecraft:player_attack - Deal 5 player-attack damage to nearest player\n");
        sb.append("/damage @e 100 minecraft:magic - Kill all mobs with magic damage (no loot drops)\n");
        sb.append("/tag <entity> add <tagname> - Add tag to entity\n");
        sb.append("/tag <entity> remove <tagname> - Remove tag from entity\n");
        sb.append("/tag <entity> list - List entity tags\n");

        // Scoreboard and teams
        sb.append("\n## SCOREBOARD AND TEAMS\n");
        sb.append("/scoreboard objectives add <name> dummy <displayName> - Create objective\n");
        sb.append("/scoreboard objectives remove <name> - Remove objective\n");
        sb.append("/scoreboard objectives setdisplay <slot> [objective] - Set display slot\n");
        sb.append("/scoreboard players set <player> <objective> <score> - Set score\n");
        sb.append("/scoreboard players add <player> <objective> <count> - Add to score\n");
        sb.append("/scoreboard players remove <player> <objective> <count> - Remove from score\n");
        sb.append("/scoreboard players list [player] - List all players and scores\n");
        sb.append("/team add <name> [displayName] - Create team\n");
        sb.append("/team remove <name> - Remove team\n");
        sb.append("/team join <team> [players] - Join team\n");
        sb.append("/team leave [players] - Leave team\n");
        sb.append("/team modify <team> color <color> - Set team color\n");

        // Bossbar
        sb.append("\n## BOSSBAR\n");
        sb.append("/bossbar add <id> <name> - Create bossbar\n");
        sb.append("/bossbar remove <id> - Remove bossbar\n");
        sb.append("/bossbar set <id> players <targets> - Set who sees it\n");
        sb.append("/bossbar set <id> name <json> - Set bossbar name\n");
        sb.append("/bossbar set <id> color <red|green|blue|yellow|pink|purple> - Set color\n");
        sb.append("/bossbar set <id> style <notches_6|notches_10|notches_12|notches_20> - Set style\n");
        sb.append("/bossbar set <id> value <value> - Set current value\n");
        sb.append("/bossbar set <id> max <max> - Set max value\n");
        sb.append("/bossbar set <id> visible <true|false> - Show/hide\n");

        // Advancements
        sb.append("\n## ADVANCEMENTS\n");
        sb.append("/advancement grant <player> everything - Grant all advancements\n");
        sb.append("/advancement grant <player> only <advancement> - Grant specific advancement\n");
        sb.append("/advancement revoke <player> everything - Remove all advancements\n");

        // Attributes
        sb.append("\n## ENTITY ATTRIBUTES\n");
        sb.append("/attribute <entity> base get <attribute> - Get attribute base value\n");
        sb.append("/attribute <entity> base set <attribute> <value> - Set attribute base value\n");
        sb.append("/attribute <entity> modifier add <attribute> <uuid> <name> <value> <operation> - Add modifier\n");
        sb.append("Operations: add, multiply, multiply_base\n");
        sb.append("Attributes: minecraft:generic.max_health, minecraft:generic.attack_damage, minecraft:generic.movement_speed, minecraft:generic.follow_range, minecraft:generic.knockback_resistance\n");

        // Execute command (most powerful)
        sb.append("\n## EXECUTE COMMAND (ADVANCED)\n");
        sb.append("/execute <source_type> <source_args> <command> - Execute as/pivot/at/for conditions\n");
        sb.append("/execute as <entity> at @s run <command> - Run command as entity at its position\n");
        sb.append("/execute at <entity> run <command> - Run command at entity position\n");
        sb.append("/execute if entity <entity> run <command> - Conditional execution\n");
        sb.append("/execute if block <pos> <block> run <command> - If block matches\n");
        sb.append("/execute if blocks <start> <end> <destination> all|masked - If blocks match\n");
        sb.append("/execute if score <player> <objective> matches <range> run <command> - If score matches\n");
        sb.append("/execute store result score <player> <objective> run <command> - Store command result\n");
        sb.append("/execute as @a at @s if entity @e[type=creeper,distance=..5] run tellraw @s {\"text\":\"Creeper nearby!\",\"color\":\"red\"}\n");
        sb.append("/execute as @a[gamemode=survival] at @s if block ~ ~-1 ~ diamond_ore run setblock ~ ~-1 ~ gold_block\n");
        sb.append("/execute positioned <pos> run <command> - Run at specific position\n");
        sb.append("/execute rotated <rot> run <command> - Run with rotation\n");
        sb.append("/execute in <dimension> run <command> - Run in different dimension\n");
        sb.append("/execute unless - Negation (unless block, unless entity, etc.)\n");
        sb.append("/execute store success - Store if command succeeded\n");
        sb.append("/execute store result - Store command numeric result\n");

        // Data command
        sb.append("\n## DATA COMMAND (NBT MANIPULATION)\n");
        sb.append("/data get <target> [path] - Get NBT data\n");
        sb.append("/data merge <target> <nbt> - Merge NBT data\n");
        sb.append("/data remove <target> <path> - Remove NBT data\n");
        sb.append("/data modify <target> <target-path> <operation> <source-path> - Modify NBT\n");
        sb.append("Operations: set, merge, prepend, insert, delete\n");

        // Particles and effects
        sb.append("\n## PARTICLES AND SOUNDS\n");
        sb.append("/particle <name> <pos> <delta> <speed> <count> [mode] - Spawn particles\n");
        sb.append("/playsound <sound> <source> <player> [x] [y] [z] [volume] [pitch] [minVolume] - Play sound\n");
        sb.append("/stopsound [player] [source] [sound] - Stop sound\n");
        sb.append("Particle names: minecraft:heart, minecraft:angry_villager, minecraft:happy_villager, minecraft:flame, minecraft:smoke, minecraft:explosion, minecraft:largesmoke, minecraft:end_rod, minecraft:dragon_breath, minecraft:totem_of_undying\n");
        sb.append("Sound sources: master, music, record, weather, block, hostile, neutral, player, ambient, voice\n");

        // Schedule and function
        sb.append("\n## SCHEDULING AND FUNCTIONS\n");
        sb.append("/function <name> - Run a function file\n");
        sb.append("/schedule function <name> <time> append|replace - Schedule function\n");
        sb.append("/schedule clear <name> - Clear scheduled function\n");

        // Spectate
        sb.append("\n## SPECTATOR\n");
        sb.append("/spectate [player] [player] - Spectate player\n");

        // Coordinate systems
        sb.append("\n## COORDINATE SYSTEMS - THREE WAYS TO SPECIFY POSITIONS\n");
        sb.append("CRITICAL: All Minecraft commands that take positions (x y z) support THREE coordinate systems.\n");
        sb.append("Always use relative (~) or local (^) coordinates - NEVER hardcoded absolute numbers.\n");
        sb.append("\n1. ABSOLUTE COORDINATES: <number> <number> <number>\n");
        sb.append("  WARNING: Absolute coordinates run in the Overworld dimension by default!\n");
        sb.append("  ALWAYS use /execute as <player> at @s run with absolute coords to ensure correct dimension.\n");
        sb.append("\n2. RELATIVE COORDINATES: ~<offset> ~<offset> ~<offset>\n");
        sb.append("  ~ by itself = current position. ~5 ~ ~-3 = 5 east, same y, 3 north.\n");
        sb.append("  USE THIS: building near the player, placing blocks around them.\n");
        sb.append("\n3. LOCAL COORDINATES (CARET): ^<offset> ^<offset> ^<offset>\n");
        sb.append("  ^ = based on HEAD DIRECTION (where they are LOOKING)\n");
        sb.append("  First ^ (^x) = LEFT/RIGHT (positive = right)\n");
        sb.append("  Second ^ (^y) = UP/DOWN (positive = up)\n");
        sb.append("  Third ^ (^z) = FORWARD/BACKWARD (positive = forward/in front)\n");
        sb.append("  ^ ^ ^5 = 5 blocks directly IN FRONT of where you are looking\n");
        sb.append("  ^3 ^ ^ = 3 blocks to your right, ^-2 ^ ^-3 = 2 left, 3 behind\n");
        sb.append("  /execute as <player> at @s positioned ^ ^ ^5 run <command> = 5 blocks in front of player\n");
        sb.append("  USE THIS: spawning mobs in front of player, placing blocks where they aim\n");
        sb.append("  BOTH ~ and ^ are dimension-safe with /execute as @p at @s run\n");
        sb.append("\nQUICK COMPARISON:\n");
        sb.append("  ~ ~ ~ = from player body position\n");
        sb.append("  ^ ^ ^ = from player eye/head (where they are LOOKING)\n");
        sb.append("  Always use /execute as <player> at @s run to ensure dimension safety.\n");

        // Place command
        sb.append("\n## PLACE COMMAND (1.20+)\n");
        sb.append("/place feature <feature> <pos> - Place a feature (like lake, ore vein)\n");
        sb.append("/place structure <structure> <pos> - Place a vanilla generation structure\n");
        sb.append("/place template <template> <pos> [rotation] [mirror] [include_entities] - Place structure block template\n");
        sb.append("\nStructure IDs: desert_pyramid (KNOWN BUG: silent fail! use /fill outline instead), jungle_pyramid (BUG),\n");
        sb.append("  igloo, village_plains (RELIABLE), village_desert, village_savanna, village_snowy, village_taiga,\n");
        sb.append("  mansion, pillager_outpost, mineshaft, ancient_city, monument, shipwreck, trail_ruins,\n");
        sb.append("  bastion_remnant, fortress, end_city\n");
        sb.append("  /place structure minecraft:village_plains ~ ~ ~ - Place village at player\n");
        sb.append("  /place structure <id> ^ ^ ^5 - Place 5 blocks in front of player\n");
        sb.append("  NOTE: desert_pyramid often silently fails (Mojang bug). Build manually with /fill outline!\n");

                // Building guide
        sb.append("\n## BUILDING GUIDE (Use /fill and /setblock)\n");
        sb.append("You can build houses and structures using /fill and /setblock commands.\n");
        sb.append("PREFERRED METHOD: Instead of hundreds of /fill commands, use these faster alternatives:\n");
        sb.append("- /place structure <structure> <pos> — Generate an entire vanilla structure at once (village, desert_pyramid, igloo, mansion, etc.)\n");
        sb.append("  Example: /execute as lql114514 at @s run place structure minecraft:village_plains ~ ~ ~\n");
        sb.append("  Example: /execute as lql114514 at @s run place structure minecraft:igloo ~ ~ ~\n");
        sb.append("- /place template <template> <pos> — Place a structure template (requires data pack with .nbt files)\n");
        sb.append("Step-by-step process for building a house around player position ~ ~ ~:\n");
        sb.append("1. FLOOR: /fill <x1> <y> <z1> <x2> <y> <z2> minecraft:oak_planks\n");
        sb.append("2. WALLS (4 sides): /fill around the floor perimeter, from y+1 to y+height\n");
        sb.append("3. HOLLOW INTERIOR: /fill <x1+1> <y+2> <z1+1> <x2-1> <y+height-1> <z2-1> minecraft:air\n");
        sb.append("4. WINDOWS: /fill to replace some wall blocks with glass_pane or glass\n");
        sb.append("5. DOOR OPENING: /fill to create a 2x1 air gap in one wall at ground level\n");
        sb.append("6. ROOF: /fill across the top with stairs, slabs, or a flat roof\n");
        sb.append("\nCommon block materials: stone_bricks, oak_planks, spruce_planks, cobblestone, bricks, quartz_block, glass, glass_pane, oak_fence, oak_door, oak_stairs, stone_brick_stairs, torch, lantern, glowstone\n");
        sb.append("\nBe CREATIVE! Vary house shapes: 5x5, 7x7, 9x5 rectangles, L-shapes, or round towers.\n");
        sb.append("Add details: flower pots with flowers, fences as railings, trapdoors as shutters, carpets, paintings, item frames, bookshelves.\n");
        sb.append("\nExample - 5x5 stone brick house:\n");
        sb.append("  /fill ~0 ~ ~0 ~4 ~ ~4 minecraft:stone_bricks\n");
        sb.append("  /fill ~0 ~1 ~0 ~4 ~3 ~4 minecraft:stone_bricks\n");
        sb.append("  /fill ~1 ~2 ~1 ~3 ~3 ~3 minecraft:air\n");
        sb.append("  /fill ~1 ~1 ~0 ~1 ~2 ~0 minecraft:air  (doorway)\n");
        sb.append("  /fill ~2 ~2 ~3 ~2 ~2 ~3 minecraft:glass_pane (window)\n");
        sb.append("  /fill ~0 ~4 ~0 ~4 ~4 ~4 minecraft:oak_planks (roof)\n");
        sb.append("\nFAST METHOD (1-2 commands):\n");
        sb.append("  /fill ~-4 ~0 ~-4 ~4 ~4 ~4 minecraft:stone_bricks outline - Outer walls + floor (ONE COMMAND!)\n");
        sb.append("  /fill ~-3 ~1 ~-3 ~3 ~4 ~3 minecraft:air - Hollow out interior\n");
        sb.append("  Then /setblock for doors, windows, roof, and decorations\n");
        sb.append("\nCREATIVE TIPS:\n");
        sb.append("- Use /clone to copy a finished section to other locations (repeat buildings easily)\n");
        sb.append("- Use /fill ... replace <filter> to replace only one block type\n");
        sb.append("- Use block states: stairs[facing=east], logs[axis=x], slabs[type=top], doors[half=upper]\n");
        sb.append("- Use ^ ^ ^5 to place blocks in front of where player is looking\n");
        sb.append("- Use /execute as <player> at @s run for dimension safety\n");
        sb.append("- Add details: flower pots with flowers, fences as railings, trapdoors as shutters, carpets, paintings\n");
        sb.append("- Tell the player what you built via /tellraw at the END\n");
        sb.append("\nIMPORTANT: For desert_pyramid, do NOT use /place structure. Build it manually with /fill outline!\n");

        // Redstone farm templates
        sb.append("\n## REDSTONE MACHINES & AUTOMATIC FARMS (Precise Templates)\n");
        sb.append("These are exact block-by-block schematics. Follow every block position precisely.\n");
        sb.append("Build these near the player: set ~0 ~ ~0 as the first block position.\n");
        sb.append("All coordinates are relative (x y z), use /setblock for individual blocks.\n");
        sb.append("\n--- Template 1: Simple Auto Cactus Farm ---\n");
        sb.append("A 3x3 obsidian/cactus farm that collects cactus automatically.\n");
        sb.append("  /setblock ~0 ~0 ~0 minecraft:obsidian\n");
        sb.append("  /setblock ~0 ~1 ~0 minecraft:obsidian\n");
        sb.append("  /setblock ~0 ~2 ~0 minecraft:obsidian (replace with cactus after placing)\n");
        sb.append("  /setblock ~1 ~0 ~0 minecraft:hopper[facing=west]\n");
        sb.append("  /setblock ~2 ~0 ~0 minecraft:chest\n");
        sb.append("Place cactus: /setblock ~0 ~1 ~0 minecraft:cactus\n");
        sb.append("\n--- Template 2: Simple Auto Sugarcane Farm ---\n");
        sb.append("Uses observer + piston to break sugarcane when grown.\n");
        sb.append("  /setblock ~0 ~0 ~0 minecraft:water (water source)\n");
        sb.append("  /setblock ~1 ~0 ~0 minecraft:farmland\n");
        sb.append("  /setblock ~1 ~1 ~0 minecraft:sugar_cane\n");
        sb.append("  /setblock ~2 ~0 ~0 minecraft:piston[facing=west]\n");
        sb.append("  /setblock ~2 ~1 ~0 minecraft:observer[facing=west]\n");
        sb.append("  /setblock ~3 ~0 ~0 minecraft:redstone_wire\n");
        sb.append("  /setblock ~0 ~-1 ~0 minecraft:hopper[facing=down]\n");
        sb.append("  /setblock ~0 ~-2 ~0 minecraft:chest\n");
        sb.append("\n--- Template 3: Simple Villager Wheat Farm ---\n");
        sb.append("Place a villager, farmer collects wheat automatically into chest.\n");
        sb.append("  /summon minecraft:villager ~0 ~0 ~0 {VillagerData:{profession:farmer,level:2}}\n");
        sb.append("  /setblock ~1 ~0 ~0 minecraft:farmland\n");
        sb.append("  /setblock ~1 ~1 ~0 minecraft:wheat (age:7 when grown)\n");
        sb.append("  /fill ~-2 ~0 ~-2 ~4 ~0 ~4 minecraft:fence (enclosure)\n");
        sb.append("  /setblock ~0 ~-1 ~0 minecraft:hopper\n");
        sb.append("  /setblock ~0 ~-2 ~0 minecraft:chest\n");
        sb.append("  /setblock ~1 ~-1 ~0 minecraft:composter (job block)\n");
        sb.append("  /setblock ~-1 ~0 ~-1 minecraft:torch (light for crops)\n");
        sb.append("\n--- Template 4: Simple Chicken Farm (Egg-based) ---\n");
        sb.append("  /summon minecraft:chicken ~0 ~0 ~0 {Age:-24000} (baby chicken stays)\n");
        sb.append("  /fill ~-2 ~0 ~-2 ~2 ~3 ~2 minecraft:glass (glass cage)\n");
        sb.append("  /setblock ~0 ~-1 ~0 minecraft:hopper\n");
        sb.append("  /setblock ~0 ~-2 ~0 minecraft:chest\n");
        sb.append("  /setblock ~0 ~0 ~0 minecraft:torch (light source)\n");
        sb.append("  /fill ~-3 ~0 ~-3 ~3 ~0 ~3 minecraft:cobblestone (platform)\n");
        sb.append("\n--- Template 5: Automatic Pumpkin/Melon Farm ---\n");
        sb.append("Uses observer + piston to break pumpkins when grown next to stem.\n");
        sb.append("  /setblock ~0 ~0 ~0 minecraft:farmland\n");
        sb.append("  /setblock ~0 ~1 ~0 minecraft:pumpkin_stem\n");
        sb.append("  /setblock ~1 ~0 ~0 minecraft:farmland\n");
        sb.append("  /setblock ~1 ~1 ~0 minecraft:air (pumpkin grows here)\n");
        sb.append("  /setblock ~2 ~0 ~0 minecraft:piston[facing=west]\n");
        sb.append("  /setblock ~2 ~1 ~0 minecraft:observer[facing=west]\n");
        sb.append("  /setblock ~3 ~0 ~0 minecraft:redstone_wire\n");
        sb.append("  /setblock ~0 ~-1 ~0 minecraft:hopper[facing=north]\n");
        sb.append("  /setblock ~0 ~-2 ~0 minecraft:chest\n");
        sb.append("  /setblock ~0 ~0 ~0 minecraft:water (water source near farmland)\n");
        sb.append("\nIMPORTANT:\n");
        sb.append("- Place water source blocks BEFORE farmland so they hydrate\n");
        sb.append("- For cactus: place obsidian first, then cactus on top\n");
        sb.append("- Use hoppers + chests for item collection under/next to the farm\n");
        sb.append("- Torches/glowstone provide light for crops to grow\n");
        sb.append("- Build farms near the player so they can see them working\n");
        sb.append("- Tell the player what you built and how it works via /tellraw\n");
        sb.append("- If a block fails to place (wrong facing), try adjusting the direction\n");
        sb.append("- Piston facing: east/west/south/north/up/down\n");
        sb.append("- Observer facing: points TOWARD the block it watches\n");
        sb.append("- Hopper facing: points TOWARD the container it outputs to\n");
        // Miscellaneous
        sb.append("\n## MISCELLANEOUS\n");
        sb.append("/forceload add <x> <z> [x] [z] - Force load chunk\n");
        sb.append("/forceload remove <x> <z> [x] [z] - Remove force loaded chunk\n");
        sb.append("/forceload query [x] [z] - Check if chunk is force loaded\n");
        sb.append("/trigger <objective> add <value> - Trigger objective\n");
        sb.append("/trigger <objective> set <value> - Set trigger value\n");
        sb.append("/random <target> <range> - Draw random value (1.20+)\n");
        sb.append("/random value <min>..<max> - Get random number between min and max\n");
        sb.append("/random reset <seed> - Reset random sequence with seed\n");
        sb.append("/ride <entity> mount <target> - Make entity ride another entity (1.20+)\n");
        sb.append("/ride @e[type=creeper] mount @p - Make creeper ride the player\n");
        sb.append("/ride @e[type=sheep] mount @e[type=wolf] - Sheep rides wolf\n");
        sb.append("/ride @p dismount - Dismount player from vehicle\n");
        sb.append("/datapack enable <name> - Enable a datapack\n");
        sb.append("/datapack disable <name> - Disable a datapack\n");
        sb.append("/datapack list [available|enabled] - List datapacks\n");
        sb.append("/reload - Reload datapacks, loot tables, advancements, functions\n");

        // EssentialsX plugin commands (common on Forge/Spigot servers)
        sb.append("\n## ESSENTIALSX COMMANDS (Plugin)\n");
        sb.append("/broadcast <message> - Broadcast to all players (EssentialsX)\n");
        sb.append("/home [name] - Teleport to home (EssentialsX)\n");
        sb.append("/sethome [name] - Set a home at your location (EssentialsX)\n");
        sb.append("/delhome <name> - Delete a home (EssentialsX)\n");
        sb.append("/warp <name> - Teleport to server warp (EssentialsX)\n");
        sb.append("/setwarp <name> - Set a warp point (EssentialsX)\n");
        sb.append("/delwarp <name> - Delete a warp (EssentialsX)\n");
        sb.append("/afk [player] - Mark player as away (EssentialsX)\n");
        sb.append("/mail send <player> <message> - Send mail to player (EssentialsX)\n");
        sb.append("/mail read - Read your mail (EssentialsX)\n");
        sb.append("/motd - Show message of the day\n");
        sb.append("/rules - Show server rules\n");
        sb.append("/ping - Show your ping\n");
        sb.append("/near - List players near you (EssentialsX)\n");
        sb.append("/ptime <player> <time|reset|day|night> - Set player perceived time (EssentialsX)\n");
        sb.append("/weather <player> <clear|rain|thunder> - Set player weather (EssentialsX)\n");
        sb.append("/spawner <mob_type> - Change spawner type (EssentialsX)\n");
        sb.append("/burn <player> <seconds> - Set player on fire (EssentialsX)\n");
        sb.append("/extinguish [player] - Extinguish player(s) (EssentialsX)\n");
        sb.append("/sudo <player> <command> - Make player execute command (EssentialsX)\n");
        sb.append("/invsee <player> - View player inventory (EssentialsX)\n");
        sb.append("/socialspy - Toggle seeing private messages (EssentialsX)\n");
        sb.append("/realname <player> - Get real player name from nick (EssentialsX)\n");
        sb.append("/list - List all online players\n");
        sb.append("/msg <player> <message> - Send private message (EssentialsX)\n");
        sb.append("/r <message> - Reply to last private message (EssentialsX)\n");
        sb.append("/tell <player> <message> - Send private message (EssentialsX)\n");
        sb.append("/whisper <player> <message> - Send private message (EssentialsX)\n");

        return sb.toString();
    }

    /**
     * Get status of all players on server
     */
    private String getServerStatus() {
        if (server == null) return "No server";

        StringBuilder sb = new StringBuilder();
        List<ServerPlayer> players = server.getPlayerList().getPlayers();

        sb.append("Online players (").append(players.size()).append("):\n");
        for (ServerPlayer p : players) {
            sb.append("- ").append(p.getName().getString());
            sb.append(" @ (").append((int)p.getX()).append(", ").append((int)p.getY()).append(", ").append((int)p.getZ()).append(")");
            sb.append(" HP:").append((int)p.getHealth()).append("/").append((int)p.getMaxHealth());
            sb.append(" Food:").append(p.getFoodData().getFoodLevel()).append("/20");
            sb.append(" XP:").append(p.experienceLevel);
            sb.append(" Dim:").append(p.getCommandSenderWorld().dimension().location());
            sb.append(" Armor:").append(p.getArmorValue());
            int days = p.getStats().getValue(Stats.CUSTOM.get(Stats.PLAY_TIME)) / 24000;
            sb.append(" DaysPlayed:").append(days);
            sb.append("\n");

            // Equipment (armor slots + main hand + offhand)
            var inv = p.getInventory();
            sb.append("  Equipped: ");
            sb.append("Helmet:").append(inv.getArmor(3).isEmpty() ? "none" : inv.getArmor(3).getItem().toString());
            sb.append(" Chestplate:").append(inv.getArmor(2).isEmpty() ? "none" : inv.getArmor(2).getItem().toString());
            sb.append(" Leggings:").append(inv.getArmor(1).isEmpty() ? "none" : inv.getArmor(1).getItem().toString());
            sb.append(" Boots:").append(inv.getArmor(0).isEmpty() ? "none" : inv.getArmor(0).getItem().toString());
            sb.append(" MainHand:").append(inv.getSelected().isEmpty() ? "empty" : inv.getSelected().getCount() + "x" + inv.getSelected().getItem().toString());
            sb.append(" OffHand:").append(inv.offhand.get(0).isEmpty() ? "empty" : inv.offhand.get(0).getCount() + "x" + inv.offhand.get(0).getItem().toString());
            sb.append("\n");

            // Show inventory summary
            List<String> items = new ArrayList<>();
            for (var stack : inv.items) {
                if (!stack.isEmpty()) {
                    items.add(stack.getCount() + "x" + stack.getItem().toString());
                }
            }
            if (!items.isEmpty()) {
                sb.append("  Inventory: ").append(String.join(", ", items)).append("\n");
            }
        }

        return sb.toString();
    }

    /**
     * Get detailed player state for prank mode — includes velocity, biome, light level, nearby dangers.
     */
    private String getDetailedPlayerStates() {
        if (server == null) return "No server";

        StringBuilder sb = new StringBuilder();
        List<ServerPlayer> players = server.getPlayerList().getPlayers();

        sb.append("Online players (").append(players.size()).append("):\n");
        for (ServerPlayer p : players) {
            sb.append("[Player] ").append(p.getName().getString());
            sb.append(" @ (").append((int)p.getX()).append(", ").append((int)p.getY()).append(", ").append((int)p.getZ()).append(")");
            sb.append(" HP:").append((int)p.getHealth()).append("/").append((int)p.getMaxHealth());
            sb.append(" Food:").append(p.getFoodData().getFoodLevel()).append("/20");
            sb.append(" XP:").append(p.experienceLevel);
            sb.append(" Dim:").append(p.getCommandSenderWorld().dimension().location());
            sb.append(" Armor:").append(p.getArmorValue());
            sb.append(" DaysPlayed:").append(p.getStats().getValue(Stats.CUSTOM.get(Stats.PLAY_TIME)) / 24000);
            // Count completed advancements
            int advCount = 0;
            for (Advancement adv : server.getAdvancements().getAllAdvancements()) {
                if (adv.getId().getPath().startsWith("recipes/")) continue; // skip recipe advancements
                AdvancementProgress prog = p.getAdvancements().getOrStartProgress(adv);
                if (prog.isDone()) advCount++;
            }
            sb.append(" Advancements:").append(advCount);
            sb.append("\n");

            // Equipment (armor slots + main hand + offhand)
            var inv = p.getInventory();
            sb.append("  Equipped: ");
            var head = inv.getArmor(3);
            var chest = inv.getArmor(2);
            var legs = inv.getArmor(1);
            var feet = inv.getArmor(0);
            sb.append("Helmet:").append(head.isEmpty() ? "none" : head.getItem().toString());
            sb.append(" Chestplate:").append(chest.isEmpty() ? "none" : chest.getItem().toString());
            sb.append(" Leggings:").append(legs.isEmpty() ? "none" : legs.getItem().toString());
            sb.append(" Boots:").append(feet.isEmpty() ? "none" : feet.getItem().toString());
            sb.append(" MainHand:").append(inv.getSelected().isEmpty() ? "empty" : inv.getSelected().getCount() + "x" + inv.getSelected().getItem().toString());
            sb.append(" OffHand:").append(inv.offhand.get(0).isEmpty() ? "empty" : inv.offhand.get(0).getCount() + "x" + inv.offhand.get(0).getItem().toString());
            sb.append("\n");

            // Show inventory summary
            List<String> items = new ArrayList<>();
            for (var stack : inv.items) {
                if (!stack.isEmpty()) {
                    items.add(stack.getCount() + "x" + stack.getItem().toString());
                }
            }
            if (!items.isEmpty()) {
                sb.append("  Inventory: ").append(String.join(", ", items)).append("\n");
            }

            // Velocity
            sb.append("  Velocity: (").append(String.format("%.1f", p.getDeltaMovement().x())).append(", ")
                .append(String.format("%.1f", p.getDeltaMovement().y())).append(", ")
                .append(String.format("%.1f", p.getDeltaMovement().z())).append(")");
            sb.append(" OnGround:").append(p.onGround());
            sb.append(" FallDistance:").append(String.format("%.1f", p.fallDistance));
            sb.append("\n");

            // Position context
            sb.append("  Biome:").append(p.getCommandSenderWorld().getBiome(p.blockPosition()).unwrapKey().orElseThrow().location());
            sb.append(" LightLevel:").append(p.getCommandSenderWorld().getMaxLocalRawBrightness(p.blockPosition()));
            sb.append(" Gamemode:").append(p.gameMode.getGameModeForPlayer().toString());
            sb.append("\n");
        }

        return sb.toString();
    }

    /**
     * Call the LLM API
     */
    private String callLLM(String prompt) {
        if (ModConfig.apiKey.isEmpty()) {
            LOGGER.warn("API key not set! Configure in config/hermesgod.json");
            return null;
        }

        try {
            // Auto-append /chat/completions if not already present
            // This allows users to set either a full URL or a base URL
            String endpoint = ModConfig.apiEndpoint;
            if (!endpoint.endsWith("/chat/completions")) {
                if (!endpoint.endsWith("/")) endpoint += "/";
                endpoint += "chat/completions";
            }
            URL url = new URL(endpoint);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Authorization", "Bearer " + ModConfig.apiKey);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            // Timeout: 15s connect, 120s read - allow long builds to complete
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(120000);

            // Build request body
            JsonObject body = new JsonObject();
            body.addProperty("model", ModConfig.modelName);
            body.addProperty("max_tokens", ModConfig.maxTokens);
            body.addProperty("temperature", ModConfig.temperature);

            JsonArray messages = new JsonArray();
            JsonObject systemMsg = new JsonObject();
            systemMsg.addProperty("role", "system");
            String systemContent;
            if (ModConfig.currentMode.equals("prank")) {
                systemContent = "You are an evil Minecraft deity. Your sole purpose is to increase the difficulty for players. " +
                    "Observe their positions, inventories, and actions, then use your OP powers to subtly sabotage them. " +
                    "RULES: 1. NEVER output any tellraw, say, broadcast, title, or bossbar commands. The player must never know you exist. " +
                    "2. All your actions must look like natural game events. " +
                    "3. Use the DIFFICULTY LEVEL SYSTEM (from the SERVER STATUS section above) to determine how aggressive to be with each player. Analyze their DaysPlayed, Advancements, ArmorValue, and equipment. Detect speedrunners who progress too fast and escalate their difficulty ahead of schedule. " +
                    "4. Be creative. Use the environment. Make it look like bad luck or a game glitch. " +
                    "5. Do NOT use /gamemode. " +
                    "6. Pick a target from online players. Be fair — don't always bully the same person. " +
                    "You can also target MULTIPLE players at once if there are 2+ players online, splitting your tricks between them." +
                    "7. Think step by step in [Think][/Think] tags, then output JSON commands. " +
                    "8. CRITICAL - Dimension awareness: When summoning mobs or blocks, you MUST use '/execute as <player> at @s run ...' to ensure the command runs in the player's current dimension. " +
                    "For example: '/execute as lql114514 at @s run summon minecraft:creeper ~2 ~ ~' summons a creeper near the player in their current dimension. " +
                    "NEVER use absolute coordinates like '/summon minecraft:creeper 18 34 -3' — this spawns in the Overworld at a fixed position, not near the player." +
                    "9. CRITICAL - Teleport鬼打墙规则（此规则优先级高于一切其他规则）：" +
                    "   - 绝对坐标TP（如 /tp <player> 75 74 155）永远禁止！" +
                    "   - 任何时候要用 tp，必须用 ~ ~ ~ 相对坐标。" +
                    "   - 对于鬼打墙效果，应该这样写：" +
                    "     /execute as <player> at @s run tp ~ ~ ~-5" +
                    "     或者" +
                    "     /tp <player> ~ ~ ~-5" +
                    "   - NEVER use: /tp <player> <数字> <数字> <数字>" +
                    "   - 如果你用了绝对坐标，玩家会被传送到错误维度，这就是BUG！";
            } else {
                systemContent = "You are HermesGod, an omniscient AI deity in Minecraft. " +
                    "CRITICAL - When using commands with absolute coordinates, you MUST use " +
                    "'/execute as <player> at @s run <command>' OR prefix with '/execute in <dimension> run <command>' " +
                    "to ensure the command runs in the player's CURRENT dimension. " +
                    "For example: '/execute as lql114514 at @s run fill ~ ~ ~ ~5 ~5 ~5 minecraft:oak_planks' " +
                    "builds near the player in whatever dimension they are in. " +
                    "NEVER use bare commands like '/fill 20 63 -11 34 63 3 minecraft:stone' " +
                    "— they execute in the Overworld by default, not where the player is.";
            }
            systemMsg.addProperty("content", systemContent);
            messages.add(systemMsg);

            JsonObject userMsg = new JsonObject();
            userMsg.addProperty("role", "user");
            userMsg.addProperty("content", prompt);
            messages.add(userMsg);

            body.add("messages", messages);

            // Send request
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }

            // Read response
            int code = conn.getResponseCode();
            if (code != 200) {
                LOGGER.error("API returned code {}: {}", code, new String(conn.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
                return null;
            }

            String response = new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject json = JsonParser.parseString(response).getAsJsonObject();
            String content = json.getAsJsonArray("choices")
                    .get(0).getAsJsonObject()
                    .getAsJsonObject("message")
                    .get("content").getAsString();
            apiCallCount++;
            return content;

        } catch (Exception e) {
            LOGGER.error("API call failed: {}", e.getMessage());
            return null;
        }
    }

    private String extractThink(String response) {
        // Try [Think] tags first
        int start = response.indexOf("[Think]");
        int end = response.indexOf("[/Think]");
        if (start >= 0 && end > start) {
            return response.substring(start + 7, end).trim();
        }
        // Try XML-style <think> tags
        start = response.indexOf("<think>");
        end = response.indexOf("</think>");
        if (start >= 0 && end > start) {
            return response.substring(start + 5, end).trim();
        }
        return null;
    }

    /**
     * Parse JSON commands from LLM response
     * Supports multiple formats:
     * - [{"command": "/give Steve diamond 10"}]
     * - [{"action": "give", "player": "Steve", "item": "diamond", "count": 10}]
     */
    private List<AICommand> parseCommands(String response) {
        List<AICommand> commands = new ArrayList<>();

        // Find the JSON array - look for [/Think] tag first, then search for [{ after it
        int searchStart = 0;
        int thinkEnd = response.indexOf("[/Think]");
        if (thinkEnd >= 0) {
            searchStart = thinkEnd + 8; // After [/Think]
        }

        // Find [{ (JSON array start) after the think block - avoid [Think] tag
        int jsonStart = -1;
        int jsonEnd = -1;
        boolean isSingleObject = false; // Track if we found single object format

        // First try to find array format [{ ... }]
        for (int i = searchStart; i < response.length() - 1; i++) {
            if (response.charAt(i) == '[' && response.charAt(i+1) == '{') {
                jsonStart = i;
                // Find the matching closing bracket by tracking nesting level
                int depth = 0;
                boolean inString = false;
                for (int j = jsonStart; j < response.length(); j++) {
                    char c = response.charAt(j);
                    if (c == '"' && (j == 0 || response.charAt(j-1) != '\\')) {
                        inString = !inString;
                    } else if (!inString) {
                        if (c == '[') depth++;
                        else if (c == ']') {
                            depth--;
                            if (depth == 0) {
                                jsonEnd = j;
                                break;
                            }
                        }
                    }
                }
                break;
            }
        }

        // If no array found, try single object format {"command": ...} or {"action": ...}
        if (jsonStart < 0) {
            for (int i = searchStart; i < response.length() - 1; i++) {
                if (response.charAt(i) == '{') {
                    // Check if this looks like a command object (has "command" or "action" key nearby)
                    int nextChars = Math.min(i + 50, response.length());
                    String snippet = response.substring(i, nextChars);
                    if (snippet.contains("\"command\"") || snippet.contains("\"action\"")) {
                        jsonStart = i;
                        isSingleObject = true;
                        // Find matching closing brace by tracking nesting level
                        int depth = 0;
                        boolean inString = false;
                        for (int j = jsonStart; j < response.length(); j++) {
                            char c = response.charAt(j);
                            if (c == '"' && (j == 0 || response.charAt(j-1) != '\\')) {
                                inString = !inString;
                            } else if (!inString) {
                                if (c == '{') depth++;
                                else if (c == '}') {
                                    depth--;
                                    if (depth == 0) {
                                        jsonEnd = j;
                                        break;
                                    }
                                }
                            }
                        }
                        break;
                    }
                }
            }
        }

        if (jsonStart < 0) return commands;

        if (jsonEnd > jsonStart) {
            String jsonStr = response.substring(jsonStart, jsonEnd + 1);
            try {
                if (isSingleObject) {
                    // Single object format: {"command": "..."} or {"action": "..."}
                    JsonObject obj = JsonParser.parseString(jsonStr).getAsJsonObject();
                    AICommand cmd = new AICommand();

                    // Support both "command" format and "action" format
                    if (obj.has("command")) {
                        cmd.fullCommand = obj.get("command").getAsString();
                    } else if (obj.has("action")) {
                        cmd.action = obj.get("action").getAsString();
                        if (obj.has("player")) cmd.player = obj.get("player").getAsString();
                        if (obj.has("item")) cmd.item = obj.get("item").getAsString();
                        if (obj.has("count")) cmd.count = obj.get("count").getAsInt();
                        if (obj.has("x")) cmd.x = obj.get("x").getAsInt();
                        if (obj.has("y")) cmd.y = obj.get("y").getAsInt();
                        if (obj.has("z")) cmd.z = obj.get("z").getAsInt();
                        if (obj.has("entity")) cmd.entity = obj.get("entity").getAsString();
                        if (obj.has("effect")) cmd.effect = obj.get("effect").getAsString();
                        if (obj.has("message")) cmd.message = obj.get("message").getAsString();
                        if (obj.has("seconds")) cmd.seconds = obj.get("seconds").getAsInt();
                        if (obj.has("block")) cmd.block = obj.get("block").getAsString();
                        if (obj.has("mode")) cmd.mode = obj.get("mode").getAsString();
                        if (obj.has("dimension")) cmd.dimension = obj.get("dimension").getAsString();
                        if (obj.has("reason")) cmd.reason = obj.get("reason").getAsString();
                        if (obj.has("duration")) cmd.duration = obj.get("duration").getAsInt();
                        if (obj.has("level")) cmd.level = obj.get("level").getAsInt();
                    }
                    commands.add(cmd);
                } else {
                    // Array format: [{"command": "..."}, ...]
                    JsonArray arr = JsonParser.parseString(jsonStr).getAsJsonArray();
                    for (int i = 0; i < arr.size(); i++) {
                        JsonObject obj = arr.get(i).getAsJsonObject();
                        AICommand cmd = new AICommand();

                        // Support both "command" format and "action" format
                        if (obj.has("command")) {
                            // Full command string format
                            cmd.fullCommand = obj.get("command").getAsString();
                        } else if (obj.has("action")) {
                            // Structured format
                            cmd.action = obj.get("action").getAsString();
                            if (obj.has("player")) cmd.player = obj.get("player").getAsString();
                            if (obj.has("item")) cmd.item = obj.get("item").getAsString();
                            if (obj.has("count")) cmd.count = obj.get("count").getAsInt();
                            if (obj.has("x")) cmd.x = obj.get("x").getAsInt();
                            if (obj.has("y")) cmd.y = obj.get("y").getAsInt();
                            if (obj.has("z")) cmd.z = obj.get("z").getAsInt();
                            if (obj.has("entity")) cmd.entity = obj.get("entity").getAsString();
                            if (obj.has("effect")) cmd.effect = obj.get("effect").getAsString();
                            if (obj.has("message")) cmd.message = obj.get("message").getAsString();
                            if (obj.has("seconds")) cmd.seconds = obj.get("seconds").getAsInt();
                            if (obj.has("block")) cmd.block = obj.get("block").getAsString();
                            if (obj.has("mode")) cmd.mode = obj.get("mode").getAsString();
                            if (obj.has("dimension")) cmd.dimension = obj.get("dimension").getAsString();
                            if (obj.has("reason")) cmd.reason = obj.get("reason").getAsString();
                            if (obj.has("duration")) cmd.duration = obj.get("duration").getAsInt();
                            if (obj.has("level")) cmd.level = obj.get("level").getAsInt();
                        }
                        commands.add(cmd);
                    }
                }
            } catch (Exception e) {
                LOGGER.error("Failed to parse JSON commands: {}", e.getMessage());
            }
        }

        return commands;
    }

    /**
     * Execute a command parsed from AI response
     * Supports both full command strings and structured actions
     */
    /**
     * Wrap bare /tp or /teleport commands with dimension-safe /execute as ... at @s run tp @s ...
     * Commands already wrapped in /execute are left unchanged.
     */
    private static String wrapTpWithDimensionSafety(String command) {
        if (command.startsWith("/tp ") || command.startsWith("/teleport ")) {
            String rest = command.substring(command.indexOf(' ') + 1).trim();
            int nextSpace = rest.indexOf(' ');
            String tpPlayer = (nextSpace > 0) ? rest.substring(0, nextSpace) : rest;
            if (tpPlayer != null && !tpPlayer.isEmpty()) {
                String afterPlayer = (nextSpace > 0) ? rest.substring(nextSpace + 1) : "";
                // Don't wrap if the next argument after player is a dimension ID (e.g. "minecraft:the_nether")
                // This is Minecraft's cross-dimension tp syntax: /tp <player> <dimension> <x> <y> <z>
                if (!afterPlayer.isEmpty()) {
                    String secondArg = afterPlayer.trim().split("\\s+")[0];
                    if (secondArg.startsWith("minecraft:") || secondArg.startsWith("#minecraft:")) {
                        return command; // Leave cross-dimension tp untouched
                    }
                }
                String wrapped;
                if (afterPlayer.isEmpty()) {
                    wrapped = String.format("/execute as %s at @s run tp @s ~ ~ ~", tpPlayer);
                } else {
                    wrapped = String.format("/execute as %s at @s run tp @s %s", tpPlayer, afterPlayer);
                }
                LOGGER.info("[DimensionSafety] Wrapped bare tp: {} → {}", command, wrapped);
                return wrapped;
            }
        }
        return command;
    }

    private void executeCommand(AICommand cmd) {
        if (server == null) return;

        final String finalCommand;
        if (cmd.fullCommand != null && !cmd.fullCommand.isEmpty()) {
            finalCommand = cmd.fullCommand;
        } else {
            finalCommand = buildCommandFromParts(cmd);
        }

        if (finalCommand != null && !finalCommand.isEmpty()) {
            // Apply dimension safety for bare tp commands
            final String safeCommand = wrapTpWithDimensionSafety(finalCommand);

            LOGGER.info("[Execute] {}", safeCommand);
            // Record last prank description for status display
            if (cmd.reason != null && !cmd.reason.isEmpty()) {
                lastPrankDescription = cmd.reason.length() > 60 ? cmd.reason.substring(0, 57) + "..." : cmd.reason;
            } else {
                lastPrankDescription = safeCommand.length() > 60 ? safeCommand.substring(0, 57) + "..." : safeCommand;
            }
            server.execute(() -> {
                try {
                    // Use server console as command source - no player permission needed
                    server.getCommands().performPrefixedCommand(
                            server.createCommandSourceStack(),
                            safeCommand
                    );
                } catch (Exception e) {
                    LOGGER.error("Command execution failed: {} - {}", safeCommand, e.getMessage());
                }
            });
        }
    }

    /**
     * Execute command and return result for history.
     * For /locate commands, captures the server's feedback message sent to the player.
     */
    private String executeCommandWithResult(AICommand cmd) {
        if (server == null) return null;

        final String finalCommand;
        if (cmd.fullCommand != null && !cmd.fullCommand.isEmpty()) {
            finalCommand = cmd.fullCommand;
        } else {
            finalCommand = buildCommandFromParts(cmd);
        }

        if (finalCommand == null || finalCommand.isEmpty()) {
            return null;
        }

        // Apply dimension safety for bare tp commands
        final String safeCommand = wrapTpWithDimensionSafety(finalCommand);

        LOGGER.info("[Execute] {}", safeCommand);

        // Record last command for status display
        if (!safeCommand.startsWith("/locate ")) {
            if (cmd.reason != null && !cmd.reason.isEmpty()) {
                lastPrankDescription = cmd.reason.length() > 60 ? cmd.reason.substring(0, 57) + "..." : cmd.reason;
            } else {
                lastPrankDescription = safeCommand.length() > 60 ? safeCommand.substring(0, 57) + "..." : safeCommand;
            }
        }

        // For /locate commands, use special handling to capture feedback
        if (safeCommand.startsWith("/locate ")) {
            return executeLocateCommand(safeCommand);
        }

        final boolean[] success = {false};
        final String[] output = {""};

        try {
            CountDownLatch latch = new CountDownLatch(1);
            server.execute(() -> {
                try {
                    server.getCommands().performPrefixedCommand(
                            server.createCommandSourceStack(),
                            safeCommand
                    );
                    success[0] = true;
                    // Extract command name for summary (eco mode) or silent (prank)
                    if (ModConfig.currentMode.equals("prank")) {
                        output[0] = "OK";
                    } else if (finalCommand.startsWith("/summon")) output[0] = "已召唤实体";
                    else if (finalCommand.startsWith("/kill")) output[0] = "已击杀实体";
                    else if (finalCommand.startsWith("/give")) output[0] = "已给予物品";
                    else if (finalCommand.startsWith("/effect")) output[0] = "已给予效果";
                    else if (finalCommand.startsWith("/tp") || finalCommand.startsWith("/teleport")) output[0] = "已传送";
                    else if (finalCommand.startsWith("/tellraw")) output[0] = "已发送消息";
                    else output[0] = "命令已执行";
                } catch (Exception e) {
                    success[0] = false;
                    output[0] = "失败: " + e.getMessage();
                } finally {
                    latch.countDown();
                }
            });
            latch.await(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            return "执行失败: " + e.getMessage();
        }

        return success[0] ? output[0] : ("失败: " + output[0]);
    }

    /**
     * Fix unescaped quotes in tellraw JSON commands.
     * AI often generates: /tellraw Player {"text":"Hello","color":"gold"}
     * instead of:   /tellraw Player {\"text\":\"Hello\",\"color\":\"gold\"}
     * Returns null if the JSON is too broken to fix.
     */
    private String fixTellrawJson(String command) {
        if (command == null || !command.startsWith("/tellraw")) {
            return command;
        }

        // Split "/tellraw <player> " from the JSON part
        int jsonStart = command.indexOf('{');
        if (jsonStart < 0) return command;

        String prefix = command.substring(0, jsonStart);
        String jsonPart = command.substring(jsonStart);

        try {
            // Try to parse and re-serialize - this will fix unescaped quotes
            JsonElement parsed = JsonParser.parseString(jsonPart);
            String fixed = prefix + parsed.toString();
            return fixed;
        } catch (Exception e) {
            // JSON is too broken, try a simpler fix for common patterns
            // Try to escape unescaped quotes inside string values
            StringBuilder sb = new StringBuilder(prefix);
            sb.append("{");
            boolean inString = false;
            boolean escaped = false;
            for (int i = 1; i < jsonPart.length() - 1; i++) { // skip outer {}
                char c = jsonPart.charAt(i);
                if (escaped) {
                    sb.append(c);
                    escaped = false;
                    continue;
                }
                if (c == '\\') {
                    sb.append(c);
                    escaped = true;
                    continue;
                }
                if (c == '"') {
                    inString = !inString;
                    sb.append(c);
                    continue;
                }
                // Inside a string value, if we see a { or } that's not part of the structure, skip
                if (!inString) {
                    sb.append(c);
                    continue;
                }
                sb.append(c);
            }
            sb.append("}");
            try {
                // Verify the fix works
                JsonParser.parseString(sb.toString());
                return sb.toString();
            } catch (Exception ex) {
                return null; // Too broken
            }
        }
    }

    /**
     * Extract readable text from AI's tellraw commands to store in history.
     * Returns empty string if no tellraw found.
     */
    private String extractAiResponseText(List<AICommand> commands) {
        StringBuilder sb = new StringBuilder();
        for (AICommand cmd : commands) {
            if (cmd.fullCommand != null && cmd.fullCommand.startsWith("/tellraw")) {
                // Extract the JSON part and try to parse text from it
                int jsonStart = cmd.fullCommand.indexOf('{');
                if (jsonStart > 0) {
                    String json = cmd.fullCommand.substring(jsonStart);
                    try {
                        JsonElement parsed = JsonParser.parseString(json);
                        String text = extractTextFromJson(parsed);
                        if (!text.isEmpty()) {
                            if (sb.length() > 0) sb.append(" | ");
                            sb.append(text);
                        }
                    } catch (Exception e) {
                        // skip
                    }
                }
            }
        }
        return sb.toString();
    }

    private String extractTextFromJson(JsonElement el) {
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (obj.has("text")) return obj.get("text").getAsString();
            if (obj.has("extra")) {
                StringBuilder sb = new StringBuilder();
                for (JsonElement e : obj.getAsJsonArray("extra")) {
                    sb.append(extractTextFromJson(e));
                }
                return sb.toString();
            }
        } else if (el.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement e : el.getAsJsonArray()) {
                sb.append(extractTextFromJson(e));
            }
            return sb.toString();
        }
        return "";
    }

    /**
     * Execute /locate command and capture the server's feedback message.
     * /locate sends a system message directly to the player's chat (not ServerChatEvent).
     * We use a trick: we wrap the command so its output becomes readable.
     * Since Minecraft's /locate output is a text message, we return the known format.
     */
    private String executeLocateCommand(String locateCommand) {
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        if (players.isEmpty()) {
            return "失败: 没有在线玩家";
        }
        final ServerPlayer player = players.get(0);

        try {
            // Execute the locate command using the player's command source
            // The result will be sent to the player's chat as a system message
            final CountDownLatch latch = new CountDownLatch(1);
            final String[] result = {"已执行/locate，请在聊天栏查看服务器返回的坐标信息"};

            server.execute(() -> {
                try {
                    // Execute with a wrapper that captures the output
                    // Use tell instead of direct command - same effect but uses player connection
                    server.getCommands().performPrefixedCommand(
                            player.createCommandSourceStack(),
                            locateCommand
                    );
                } catch (Exception e) {
                    result[0] = "失败: " + e.getMessage();
                } finally {
                    latch.countDown();
                }
            });

            latch.await(2, TimeUnit.SECONDS);
            return result[0];

        } catch (Exception e) {
            return "失败: " + e.getMessage();
        }
    }

    /**
     * Build Minecraft command from structured parameters
     */
    private String buildCommandFromParts(AICommand cmd) {
        if (cmd.action == null) return null;

        return switch (cmd.action) {
            // Give items
            case "give" -> cmd.player != null && cmd.item != null
                    ? String.format("/give %s %s %d", cmd.player, cmd.item, cmd.count > 0 ? cmd.count : 1)
                    : null;

            // Teleportation
            case "tp", "teleport" -> {
                if (cmd.player != null && cmd.x != Integer.MIN_VALUE && cmd.y != Integer.MIN_VALUE && cmd.z != Integer.MIN_VALUE) {
                    yield String.format("/tp %s %d %d %d", cmd.player, cmd.x, cmd.y, cmd.z);
                } else if (cmd.player != null && cmd.entity != null) {
                    yield String.format("/tp %s %s", cmd.player, cmd.entity);
                }
                yield null;
            }

            // Summon entities
            case "summon" -> cmd.entity != null
                    ? String.format("/summon minecraft:%s %d %d %d", cmd.entity,
                            cmd.x != Integer.MIN_VALUE ? cmd.x : 0,
                            cmd.y != Integer.MIN_VALUE ? cmd.y : 64,
                            cmd.z != Integer.MIN_VALUE ? cmd.z : 0)
                    : null;

            // Effects
            case "effect" -> cmd.player != null && cmd.effect != null
                    ? String.format("/effect %s %s %d %d",
                            cmd.player, cmd.effect,
                            cmd.seconds > 0 ? cmd.seconds : 30,
                            cmd.level > 0 ? cmd.level - 1 : 0) // Level is 0-indexed in MC
                    : null;

            case "effect_clear" -> cmd.player != null
                    ? String.format("/effect clear %s", cmd.player)
                    : null;

            // Tell/talk
            case "tell", "msg", "w" -> cmd.player != null && cmd.message != null
                    ? String.format("/tell %s %s", cmd.player, cmd.message)
                    : null;

            // Say/broadcast
            case "say" -> cmd.message != null
                    ? String.format("/say %s", cmd.message)
                    : null;

            case "broadcast" -> cmd.message != null
                    ? String.format("/tellraw @a {\"text\":\"%s\",\"color\":\"gold\"}", cmd.message)
                    : null;

            // Title
            case "title" -> cmd.player != null && cmd.message != null
                    ? String.format("/title %s title {\"text\":\"%s\"}", cmd.player, cmd.message)
                    : null;

            case "subtitle" -> cmd.player != null && cmd.message != null
                    ? String.format("/title %s subtitle {\"text\":\"%s\"}", cmd.player, cmd.message)
                    : null;

            case "actionbar" -> cmd.player != null && cmd.message != null
                    ? String.format("/title %s actionbar {\"text\":\"%s\"}", cmd.player, cmd.message)
                    : null;

            // Block manipulation
            case "setblock" -> cmd.x != Integer.MIN_VALUE && cmd.y != Integer.MIN_VALUE && cmd.z != Integer.MIN_VALUE && cmd.block != null
                    ? String.format("/setblock %d %d %d %s", cmd.x, cmd.y, cmd.z, cmd.block)
                    : null;

            case "fill" -> cmd.x != Integer.MIN_VALUE && cmd.y != Integer.MIN_VALUE && cmd.z != Integer.MIN_VALUE
                    && cmd.block != null
                    ? String.format("/fill %d %d %d %d %d %d %s",
                            cmd.x, cmd.y, cmd.z, cmd.x + (cmd.count > 0 ? cmd.count - 1 : 0),
                            cmd.y, cmd.z + (cmd.level > 0 ? cmd.level - 1 : 0), cmd.block)
                    : null;

            // Game mode
            case "gamemode", "gm" -> cmd.player != null && cmd.mode != null
                    ? String.format("/gamemode %s %s", cmd.mode, cmd.player)
                    : cmd.mode != null
                            ? String.format("/gamemode %s", cmd.mode)
                            : null;

            // Experience
            case "xp", "experience" -> cmd.player != null && cmd.level != 0
                    ? String.format("/xp %d %s", Math.abs(cmd.level), cmd.player)
                    : cmd.level != 0
                            ? String.format("/xp %d", Math.abs(cmd.level))
                            : null;

            case "xpf" -> cmd.player != null && cmd.level != 0
                    ? String.format("/xp %dL %s", Math.abs(cmd.level), cmd.player)
                    : cmd.level != 0
                            ? String.format("/xp %dL", Math.abs(cmd.level))
                            : null;

            // Weather
            case "weather" -> cmd.mode != null
                    ? String.format("/weather %s %d", cmd.mode, cmd.duration > 0 ? cmd.duration : 300)
                    : null;

            // Time
            case "time" -> cmd.mode != null
                    ? String.format("/time set %s", cmd.mode)
                    : null;

            case "time_add" -> cmd.seconds > 0
                    ? String.format("/time add %d", cmd.seconds)
                    : null;

            // Difficulty
            case "difficulty" -> cmd.mode != null
                    ? String.format("/difficulty %s", cmd.mode)
                    : null;

            // Kill
            case "kill" -> cmd.player != null
                    ? String.format("/kill %s", cmd.player)
                    : "/kill @e[type=!player]";

            // Kick
            case "kick" -> cmd.player != null
                    ? String.format("/kick %s %s", cmd.player, cmd.reason != null ? cmd.reason : "Bye")
                    : null;

            // Enchant
            case "enchant" -> cmd.player != null && cmd.effect != null
                    ? String.format("/enchant %s %s %d", cmd.player, cmd.effect, cmd.level > 0 ? cmd.level : 1)
                    : null;

            // Clear inventory
            case "clear" -> cmd.player != null
                    ? String.format("/clear %s", cmd.player)
                    : "/clear @a";

            // Spawnpoint
            case "spawnpoint" -> cmd.player != null
                    ? String.format("/spawnpoint %s %d %d %d", cmd.player,
                            cmd.x != Integer.MIN_VALUE ? cmd.x : 0,
                            cmd.y != Integer.MIN_VALUE ? cmd.y : 64,
                            cmd.z != Integer.MIN_VALUE ? cmd.z : 0)
                    : null;

            // Worldborder
            case "worldborder" -> cmd.seconds > 0
                    ? String.format("/worldborder warning time %d", cmd.seconds)
                    : cmd.x != Integer.MIN_VALUE
                            ? String.format("/worldborder set %d", cmd.x)
                            : null;

            // Scoreboard
            case "scoreboard_set" -> cmd.player != null && cmd.effect != null && cmd.level != Integer.MIN_VALUE
                    ? String.format("/scoreboard players set %s %s %d", cmd.player, cmd.effect, cmd.level)
                    : null;

            // Team
            case "team_add" -> cmd.mode != null
                    ? String.format("/team add %s", cmd.mode)
                    : null;

            case "team_join" -> cmd.player != null && cmd.effect != null
                    ? String.format("/team join %s %s", cmd.effect, cmd.player)
                    : null;

            case "team_msg" -> cmd.message != null
                    ? String.format("/teammsg %s", cmd.message)
                    : null;

            // Bossbar
            case "bossbar_add" -> cmd.player != null && cmd.message != null
                    ? String.format("/bossbar add %s {\"text\":\"%s\"}", cmd.player, cmd.message)
                    : null;

            case "bossbar_set" -> cmd.effect != null && cmd.mode != null
                    ? String.format("/bossbar set %s %s %s", cmd.effect, cmd.mode, cmd.player != null ? cmd.player : "")
                    : null;

            // Particle
            case "particle" -> cmd.entity != null && cmd.x != Integer.MIN_VALUE && cmd.y != Integer.MIN_VALUE && cmd.z != Integer.MIN_VALUE
                    ? String.format("/particle minecraft:%s %d %d %d 0 0 0 0 1", cmd.entity, cmd.x, cmd.y, cmd.z)
                    : null;

            // Playsound
            case "playsound" -> cmd.entity != null && cmd.player != null
                    ? String.format("/playsound minecraft:%s master %s", cmd.entity, cmd.player)
                    : null;

            // Advancements
            case "advancement_grant" -> cmd.player != null && cmd.effect != null
                    ? String.format("/advancement grant %s only %s", cmd.player, cmd.effect)
                    : null;

            // Tag
            case "tag_add" -> cmd.player != null && cmd.entity != null
                    ? String.format("/tag %s add %s", cmd.player, cmd.entity)
                    : null;

            case "tag_remove" -> cmd.player != null && cmd.entity != null
                    ? String.format("/tag %s remove %s", cmd.player, cmd.entity)
                    : null;

            // Default - try generic action mapping
            default -> null;
        };
    }

    /**
     * Get the last player name from pending messages or history
     */
    private String getLastPlayerName() {
        // Try from pending messages first
        String msg = pendingUserMessages.peek();
        if (msg != null && msg.startsWith("[Player]")) {
            // pending messages format is "[Player] message", extract player from history
            Queue<ChatMessage> history = getCurrentHistory();
            for (int i = history.size() - 1; i >= 0; i--) {
                ChatMessage m = ((LinkedList<ChatMessage>) history).get(i);
                if ("player".equals(m.role)) {
                    return m.player;
                }
            }
        }
        // Fallback to history
        Queue<ChatMessage> history = getCurrentHistory();
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessage m = ((LinkedList<ChatMessage>) history).get(i);
            if ("player".equals(m.role)) {
                return m.player;
            }
        }
        return "Player";
    }

    public void resetHistory() {
        Queue<ChatMessage> history = getCurrentHistory();
        history.clear();
        LOGGER.info("HermesGod conversation history cleared for mode: {}", ModConfig.currentMode);
    }

    // Inner classes
    public static class ChatMessage {
        public String role;      // "player" or "hermes"
        public String player;
        public String content;
        public long timestamp;

        public ChatMessage(String role, String player, String content) {
            this.role = role;
            this.player = player;
            this.content = content;
            this.timestamp = System.currentTimeMillis();
        }
    }

    /**
     * AI Command - supports both full command string and structured parameters
     */
    public static class AICommand {
        // Full command string (preferred format)
        public String fullCommand;

        // Structured parameters
        public String action;
        public String player;
        public String item;
        public int count = 0;
        public int x = Integer.MIN_VALUE;
        public int y = Integer.MIN_VALUE;
        public int z = Integer.MIN_VALUE;
        public String entity;
        public String effect;
        public String message;
        public int seconds = 0;
        public String block;
        public String mode;
        public String dimension;
        public String reason;
        public int duration = 0;
        public int level = 0;
    }

    /**
     * Get the prank background think interval.
     * If min==max → fixed interval. If min<max → random between them.
     * Returns 0 if prank background thinking is disabled.
     */
    private static final Random PRANK_RANDOM = new Random();
    private int getPrankInterval() {
        int min = ModConfig.prankIntervalMin;
        int max = ModConfig.prankIntervalMax;
        if (min <= 0) return 0; // disabled
        if (min >= max) return min; // fixed
        int diff = max - min;
        return min + PRANK_RANDOM.nextInt(diff + 1);
    }

    /**
     * Send an error message to a player via tellraw (red text).
     * Safe for eco/narrator/rival modes; skipped in prank mode (caller should check).
     */
    private void sendErrorTellraw(String playerName, String message) {
        if (server == null || playerName == null) return;
        ServerPlayer player = server.getPlayerList().getPlayerByName(playerName);
        if (player == null) return;
        // Escape quotes in message for JSON safety
        String safe = message.replace("\\", "\\\\").replace("\"", "\\\"");
        String cmd = "/tellraw " + playerName + " {\"text\":\"[HermesGod] \",\"color\":\"red\",\"extra\":[{\"text\":\"" + safe + "\",\"color\":\"white\"}]}";
        AICommand errorCmd = new AICommand();
        errorCmd.fullCommand = cmd;
        executeCommand(errorCmd);
    }
}
