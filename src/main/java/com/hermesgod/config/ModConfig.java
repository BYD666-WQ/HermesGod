package com.hermesgod.config;

import net.minecraftforge.fml.loading.FMLPaths;
import com.google.gson.GsonBuilder;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public class ModConfig {
    private static final Logger LOGGER = LogManager.getLogger();

    // API Configuration
    public static String apiEndpoint = "https://api.minimaxi.com/v1/chat/completions";
    public static String apiKey = "";
    public static String modelName = "MiniMax-M2.7-highspeed";

    // Mode settings
    public static String currentMode = "disabled"; // disabled, prank, narrator, eco, rival
    public static boolean prankEnabled = false;
    public static boolean chatEnabled = true;

    // AI settings
    public static int thinkIntervalSeconds = 30;
    /** Minimum prank interval (seconds). Set to 0 to disable prank background thinking. */
    public static int prankIntervalMin = 30;
    /** Maximum prank interval (seconds). If > min, uses random interval between min and max. */
    public static int prankIntervalMax = 30;
    public static int maxTokens = 8000;
    public static double temperature = 0.8;

    public static void register() {
        loadConfig();
    }

    public static void loadConfig() {
        java.nio.file.Path configPath = FMLPaths.CONFIGDIR.get().resolve("hermesgod.json");
        try {
            if (java.nio.file.Files.exists(configPath)) {
                String content = java.nio.file.Files.readString(configPath);
                com.google.gson.JsonObject json = com.google.gson.JsonParser.parseString(content).getAsJsonObject();

                if (json.has("apiEndpoint")) apiEndpoint = json.get("apiEndpoint").getAsString();
                if (json.has("apiKey")) apiKey = json.get("apiKey").getAsString();
                if (json.has("modelName")) modelName = json.get("modelName").getAsString();
                if (json.has("currentMode")) currentMode = json.get("currentMode").getAsString();
                if (json.has("prankEnabled")) prankEnabled = json.get("prankEnabled").getAsBoolean();
                if (json.has("chatEnabled")) chatEnabled = json.get("chatEnabled").getAsBoolean();
                if (json.has("thinkIntervalSeconds")) thinkIntervalSeconds = json.get("thinkIntervalSeconds").getAsInt();
                if (json.has("prankIntervalMin")) prankIntervalMin = json.get("prankIntervalMin").getAsInt();
                if (json.has("prankIntervalMax")) prankIntervalMax = json.get("prankIntervalMax").getAsInt();
                if (json.has("maxTokens")) maxTokens = json.get("maxTokens").getAsInt();
                if (json.has("temperature")) temperature = json.get("temperature").getAsDouble();

                LOGGER.info("HermesGod config loaded from {}", configPath);
            } else {
                saveConfig();
            }
        } catch (Exception e) {
            LOGGER.error("Failed to load config: {}", e.getMessage());
        }
    }

    public static void saveConfig() {
        java.nio.file.Path configPath = FMLPaths.CONFIGDIR.get().resolve("hermesgod.json");
        try {
            com.google.gson.JsonObject json = new com.google.gson.JsonObject();
            json.addProperty("apiEndpoint", apiEndpoint);
            json.addProperty("apiKey", apiKey);
            json.addProperty("modelName", modelName);
            json.addProperty("currentMode", currentMode);
            json.addProperty("prankEnabled", prankEnabled);
            json.addProperty("chatEnabled", chatEnabled);
            json.addProperty("thinkIntervalSeconds", thinkIntervalSeconds);
            json.addProperty("prankIntervalMin", prankIntervalMin);
            json.addProperty("prankIntervalMax", prankIntervalMax);
            json.addProperty("maxTokens", maxTokens);
            json.addProperty("temperature", temperature);

            java.nio.file.Files.writeString(configPath, new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(json));
            LOGGER.info("HermesGod config saved to {}", configPath);
        } catch (Exception e) {
            LOGGER.error("Failed to save config: {}", e.getMessage());
        }
    }
}
