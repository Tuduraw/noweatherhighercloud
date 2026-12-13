package dev.noweatherhighercloud.client;

import dev.noweatherhighercloud.NoWeatherHigherCloud;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.GameOptions;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import org.jspecify.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * the keybind that opens {@link CloudSettingsScreen} (default: K).
 *
 * the binding is created lazily on the first client tick, because adding it
 * to {@code GameOptions.allKeys} (and restoring a user-rebound key from
 * options.txt) requires a fully constructed {@code MinecraftClient}.
 *
 * key events are delivered to every {@link KeyBinding} instance through
 * KeyBinding's static registries, so the binding works even if the
 * allKeys registration below fails; it would then only be missing from the
 * vanilla Keybinds screen and from options.txt persistence.
 */
public final class CloudKeybind {
    private static final Logger LOGGER = LoggerFactory.getLogger(NoWeatherHigherCloud.MOD_ID);
    /** also the options.txt entry name: "key_" + id (vanilla scheme) */
    private static final String ID = "key.noweatherhighercloud.settings";

    @Nullable
    private static KeyBinding binding;

    private CloudKeybind() {
    }

    /** called once per client tick: registers the binding on first run, then polls it */
    public static void onTick() {
        if (binding == null) {
            binding = new KeyBinding(ID, InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_K, KeyBinding.Category.MISC);
            addToControlsList(binding);
            restoreSavedBinding(binding);
        }
        if (binding.wasPressed()) {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client.currentScreen == null) {
                client.setScreen(new CloudSettingsScreen());
            }
        }
    }

    /**
     * appends the binding to {@code GameOptions.allKeys} so it shows up in
     * the vanilla Keybinds screen (Options > Keybinds) and is persisted to
     * options.txt. the field is final, so a copied array is swapped in via
     * reflection; any failure here is non-fatal (see class comment).
     *
     * the field cannot be looked up by name: at runtime the game runs with
     * intermediary mappings, so "allKeys" is named field_XXXXX and string
     * literals in mod code are not remapped. instead the field is located
     * structurally: allKeys is the only instance KeyBinding[] array of
     * GameOptions that contains {@code attackKey} (hotbarKeys and debugKeys
     * are smaller subsets that do not), and it is also the longest of them.
     */
    private static void addToControlsList(KeyBinding keyBinding) {
        try {
            GameOptions options = MinecraftClient.getInstance().options;
            Field target = null;
            int longest = -1;
            for (Field field : GameOptions.class.getDeclaredFields()) {
                if (field.getType() != KeyBinding[].class
                        || java.lang.reflect.Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                field.setAccessible(true);
                KeyBinding[] array = (KeyBinding[]) field.get(options);
                if (array == null || array.length <= longest) {
                    continue;
                }
                boolean containsAttack = false;
                for (KeyBinding kb : array) {
                    if (kb == options.attackKey) {
                        containsAttack = true;
                        break;
                    }
                }
                if (containsAttack) {
                    longest = array.length;
                    target = field;
                }
            }            if (target == null) {
                throw new IllegalStateException("no allKeys-like KeyBinding[] field found");
            }
            KeyBinding[] vanilla = (KeyBinding[]) target.get(options);
            KeyBinding[] extended = Arrays.copyOf(vanilla, vanilla.length + 1);
            extended[vanilla.length] = keyBinding;
            target.set(options, extended);
        } catch (Throwable t) {
            LOGGER.warn("Could not add the cloud settings keybind to the controls list; the key still works", t);
        }
    }

    /**
     * options.txt is read during game startup, before mods can register
     * their own bindings, so a key rebound by the user would otherwise be
     * ignored on the next start. the saved binding is applied here instead.
     */
    private static void restoreSavedBinding(KeyBinding keyBinding) {
        try {
            Path file = FabricLoader.getInstance().getGameDir().resolve("options.txt");
            if (!Files.isRegularFile(file)) {
                return;
            }
            String prefix = "key_" + keyBinding.getId() + ":";
            for (String line : Files.readAllLines(file)) {
                if (line.startsWith(prefix)) {
                    InputUtil.Key saved = InputUtil.fromTranslationKey(line.substring(prefix.length()));
                    if (saved.getCode() != InputUtil.UNKNOWN_KEY.getCode()) {
                        keyBinding.setBoundKey(saved);
                        // re-register the static key -> binding dispatch tables
                        KeyBinding.updateKeysByCode();
                    }
                    return;
                }
            }
        } catch (Exception e) {
            LOGGER.warn("Could not restore the saved cloud settings key from options.txt", e);
        }
    }
}
