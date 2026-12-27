package dev.noweatherhighercloud.mixin;

import dev.noweatherhighercloud.client.CloudKeybind;
import net.minecraft.client.option.GameOptions;
import net.minecraft.client.option.KeyBinding;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** registers the settings keybind before options.txt is parsed (see {@link CloudKeybind}) */
@Mixin(GameOptions.class)
public abstract class GameOptionsMixin {
    @Shadow
    @Final
    @Mutable
    public KeyBinding[] allKeys;

    @Inject(method = "load()V", at = @At("HEAD"))
    private void noweatherhighercloud$registerKeybind(CallbackInfo ci) {
        this.allKeys = CloudKeybind.appendTo(this.allKeys);
    }
}
