package dev.noweatherhighercloud.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.jspecify.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.util.Arrays;

/**
 * the keybind that opens {@link CloudSettingsScreen} (default: K).
 *
 * it is added to {@code GameOptions.allKeys} by GameOptionsMixin right before
 * options.txt is read, so vanilla itself lists it in the Keybinds screen and
 * loads/saves the user's choice. registering any later loses a rebound key:
 * the MinecraftClient constructor rewrites options.txt immediately after
 * loading it, dropping every key that is not in allKeys at that point.
 */
public final class CloudKeybind {
    /** also the options.txt entry name: "key_" + id (vanilla scheme) */
    private static final String ID = "key.noweatherhighercloud.settings";

    @Nullable
    private static KeyBinding binding;

    private CloudKeybind() {
    }

    /** returns {@code keys} with the settings keybind appended (once) */
    public static KeyBinding[] appendTo(KeyBinding[] keys) {
        if (binding == null) {
            binding = new KeyBinding(ID, InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, KeyBinding.Category.MISC);
        }
        if (Arrays.asList(keys).contains(binding)) {
            return keys;
        }
        KeyBinding[] extended = Arrays.copyOf(keys, keys.length + 1);
        extended[keys.length] = binding;
        return extended;
    }

    /** called once per client tick */
    public static void onTick() {
        boolean pressed = false;
        while (binding != null && binding.wasPressed()) {
            pressed = true; // drain all queued presses, open the screen once
        }
        MinecraftClient client = MinecraftClient.getInstance();
        if (pressed && client.currentScreen == null) {
            client.setScreen(new CloudSettingsScreen());
        }
    }
}
