package com.hermesgod.commands;

import com.hermesgod.HermesGod;
import com.hermesgod.ai.HermesBrain;
import com.hermesgod.config.ModConfig;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import static net.minecraft.commands.Commands.literal;
import static net.minecraft.commands.Commands.argument;
import static com.mojang.brigadier.arguments.StringArgumentType.greedyString;
import static com.mojang.brigadier.arguments.StringArgumentType.string;

/**
 * HermesGod Commands - All /hermesgod commands for interacting with the AI
 * Registered in ServerStartingEvent to ensure server is fully initialized.
 */
public class HermesCommands {

    public static void register(MinecraftServer server) {
        CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();

        dispatcher.register(
            literal("hermesgod")
                .requires(src -> src.hasPermission(0))

                // /hermesgod mode <mode>
                .then(literal("mode")
                    .then(literal("disabled").executes(ctx -> setMode(ctx, "disabled")))
                    .then(literal("prank").executes(ctx -> setMode(ctx, "prank")))
                    .then(literal("eco").executes(ctx -> setMode(ctx, "eco")))
                    .then(argument("mode", StringArgumentType.string())
                        .executes(ctx -> setMode(ctx, StringArgumentType.getString(ctx, "mode"))))
                    .executes(ctx -> {
                        ctx.getSource().sendSuccess(() -> Component.literal(
                            "HermesGod Modes: disabled, prank, eco"
                        ), false);
                        return 1;
                    })
                )

                // /hermesgod status
                .then(literal("status").executes(ctx -> status(ctx)))

                // /hermesgod config
                .then(literal("config").executes(ctx -> config(ctx)))

                // /hermesgod reset
                .then(literal("reset").executes(ctx -> reset(ctx)))

                // /hermesgod interval <seconds> — fixed interval
                // /hermesgod interval <min> <max> — random interval between min and max
                // /hermesgod interval 0 — disable prank background thinking
                .then(literal("interval")
                    .then(argument("min", IntegerArgumentType.integer(0))
                        .executes(ctx -> setPrankInterval(ctx, false))
                        .then(argument("max", IntegerArgumentType.integer(0))
                            .executes(ctx -> setPrankInterval(ctx, true))
                        )
                    )
                )

                // /hermesgod api <apikey>
                .then(literal("api")
                    .then(argument("apikey", StringArgumentType.string())
                        .executes(ctx -> setApiKey(ctx)))
                )

                // /hermesgod model <modelname>
                .then(literal("model")
                    .then(argument("modelname", StringArgumentType.string())
                        .executes(ctx -> setModel(ctx)))
                )

                // /hermesgod url <providerurl>
                // Must use greedyString to handle URLs with / and : characters
                .then(literal("url")
                    .then(argument("providerurl", StringArgumentType.greedyString())
                        .executes(ctx -> setUrl(ctx)))
                )

                // /hermesgod maxtokens <number>
                .then(literal("maxtokens")
                    .then(argument("count", IntegerArgumentType.integer(1, 32000))
                        .executes(ctx -> setMaxTokens(ctx)))
                )
        );

        HermesGod.LOGGER.info("HermesGod commands registered");
    }

    private static int setMode(CommandContext<CommandSourceStack> ctx, String mode) {
        String[] validModes = {"disabled", "prank", "eco"};
        boolean valid = false;
        for (String m : validModes) {
            if (m.equals(mode)) {
                valid = true;
                break;
            }
        }

        if (valid) {
            ModConfig.currentMode = mode;
            ModConfig.prankEnabled = mode.equals("prank");
            ModConfig.saveConfig();
            ctx.getSource().sendSuccess(() -> Component.literal("HermesGod mode set to: " + mode), false);
            HermesGod.LOGGER.info("Mode set to: {}", mode);
        } else {
            ctx.getSource().sendFailure(Component.literal("Invalid mode: " + mode + ". Use: disabled, prank, eco"));
        }
        return 1;
    }

    private static int status(CommandContext<CommandSourceStack> ctx) {
        String intervalDisplay;
        if (ModConfig.prankIntervalMin == 0) {
            intervalDisplay = "disabled";
        } else if (ModConfig.prankIntervalMin == ModConfig.prankIntervalMax) {
            intervalDisplay = ModConfig.prankIntervalMin + "s";
        } else {
            intervalDisplay = ModConfig.prankIntervalMin + "s~" + ModConfig.prankIntervalMax + "s (random)";
        }

        int playerCount = ctx.getSource().getServer().getPlayerCount();
        String lastPrank = HermesGod.brain != null ? HermesBrain.lastPrankDescription : "N/A";
        int apiCalls = HermesGod.brain != null ? HermesBrain.apiCallCount : 0;
        String apiStatus;
        if (ModConfig.apiKey.isEmpty()) {
            apiStatus = "§cNot configured§r";
        } else if (apiCalls > 0) {
            apiStatus = "§aConnected§r (§7" + HermesBrain.apiCallCount + " calls§r)";
        } else {
            apiStatus = "§eConfigured, no calls yet§r";
        }

        String status = String.format(
            "§6=== HermesGod Status ===§r\n  Mode: §b%s§r\n  API: %s\n  Model: §7%s§r\n  Max Tokens: §b%d§r\n  Think Interval: §e%s§r\n  Chat Enabled: §a%s§r\n  Players Online: §e%d§r\n  Last Prank: §7%s",
            ModConfig.currentMode,
            apiStatus,
            ModConfig.modelName,
            ModConfig.maxTokens,
            intervalDisplay,
            ModConfig.chatEnabled ? "Yes" : "No",
            playerCount,
            lastPrank
        );
        ctx.getSource().sendSuccess(() -> Component.literal(status), false);
        return 1;
    }

    private static int config(CommandContext<CommandSourceStack> ctx) {
        String cfg = String.format(
            "HermesGod Config:\n  apiEndpoint: %s\n  modelName: %s\n  currentMode: %s\n  prankEnabled: %s\n  chatEnabled: %s\n  thinkIntervalSeconds: %d\n  maxTokens: %d\n  temperature: %.1f",
            ModConfig.apiEndpoint,
            ModConfig.modelName,
            ModConfig.currentMode,
            ModConfig.prankEnabled,
            ModConfig.chatEnabled,
            ModConfig.thinkIntervalSeconds,
            ModConfig.maxTokens,
            ModConfig.temperature
        );
        ctx.getSource().sendSuccess(() -> Component.literal(cfg), false);
        return 1;
    }

    private static int reset(CommandContext<CommandSourceStack> ctx) {
        if (HermesGod.brain != null) {
            HermesGod.brain.resetHistory();
        }
        ctx.getSource().sendSuccess(() -> Component.literal("HermesGod history reset"), false);
        return 1;
    }

    private static int setApiKey(CommandContext<CommandSourceStack> ctx) {
        String apikey = StringArgumentType.getString(ctx, "apikey");
        ModConfig.apiKey = apikey;
        ModConfig.saveConfig();
        ctx.getSource().sendSuccess(() -> Component.literal("API Key set successfully"), false);
        HermesGod.LOGGER.info("API Key configured");
        return 1;
    }

    private static int setModel(CommandContext<CommandSourceStack> ctx) {
        String model = StringArgumentType.getString(ctx, "modelname");
        ModConfig.modelName = model;
        ModConfig.saveConfig();
        ctx.getSource().sendSuccess(() -> Component.literal("Model set to: " + model), false);
        HermesGod.LOGGER.info("Model set to: {}", model);
        return 1;
    }

    private static int setUrl(CommandContext<CommandSourceStack> ctx) {
        String url = StringArgumentType.getString(ctx, "providerurl");
        ModConfig.apiEndpoint = url;
        ModConfig.saveConfig();
        ctx.getSource().sendSuccess(() -> Component.literal("API URL set to: " + url), false);
        HermesGod.LOGGER.info("API URL set to: {}", url);
        return 1;
    }

    private static int setMaxTokens(CommandContext<CommandSourceStack> ctx) {
        int count = IntegerArgumentType.getInteger(ctx, "count");
        ModConfig.maxTokens = count;
        ModConfig.saveConfig();
        ctx.getSource().sendSuccess(() -> Component.literal("Max tokens set to: " + count), false);
        HermesGod.LOGGER.info("Max tokens set to: {}", count);
        return 1;
    }

    private static int setPrankInterval(CommandContext<CommandSourceStack> ctx, boolean hasMax) {
        int min = IntegerArgumentType.getInteger(ctx, "min");
        int max = hasMax ? IntegerArgumentType.getInteger(ctx, "max") : min;

        // Enforce minimum of 3 seconds (unless explicitly set to 0 to disable)
        if (min > 0 && min < 3) { min = 3; }
        if (max > 0 && max < 3) { max = 3; }

        // Ensure min <= max
        if (min > max) { int tmp = min; min = max; max = tmp; }

        ModConfig.prankIntervalMin = min;
        ModConfig.prankIntervalMax = max;
        ModConfig.saveConfig();

        String msg;
        if (min == 0) {
            msg = "Prank background thinking disabled (interval = 0)";
        } else if (min == max) {
            msg = "Prank interval set to " + min + " seconds (fixed)";
        } else {
            msg = "Prank interval set to " + min + "-" + max + " seconds (random)";
        }
        ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
        HermesGod.LOGGER.info("Prank interval set: min={}, max={}", min, max);
        return 1;
    }
}
