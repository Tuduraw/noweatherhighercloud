package dev.noweatherhighercloud;

import dev.noweatherhighercloud.config.ConfigManager;
import net.fabricmc.api.ClientModInitializer;

public class NoWeatherHigherCloud implements ClientModInitializer {
    public static final String MOD_ID = "noweatherhighercloud";

    @Override
    public void onInitializeClient() {
        ConfigManager.init();
    }
}
