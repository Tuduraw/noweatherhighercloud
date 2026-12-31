package dev.noweatherhighercloud.mixin;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.noweatherhighercloud.config.ConfigManager;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientCommandSource;
import net.minecraft.client.network.ClientPlayNetworkHandler;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** the client-only command {@code /nhc reload}: re-reads the config file */
@Mixin(ClientPlayNetworkHandler.class)
public abstract class ClientPlayNetworkHandlerMixin {
    @Shadow
    public abstract CommandDispatcher<ClientCommandSource> getCommandDispatcher();

    /** the server's command list replaces the client's: add ours for completion */
    @Inject(method = "onCommandTree", at = @At("TAIL"))
    private void noweatherhighercloud$addCommand(CallbackInfo ci) {
        getCommandDispatcher().register(LiteralArgumentBuilder.<ClientCommandSource>literal("nhc")
                .then(LiteralArgumentBuilder.literal("reload")));
    }

    @Inject(method = "sendChatCommand", at = @At("HEAD"), cancellable = true)
    private void noweatherhighercloud$runCommand(String command, CallbackInfo ci) {
        if (!command.trim().equals("nhc reload")) {
            return;
        }
        ci.cancel(); // never sent to the server
        String result = ConfigManager.load() ? "done" : "failed";
        MinecraftClient.getInstance().inGameHud.getChatHud()
                .addMessage(Text.translatable("noweatherhighercloud.reload." + result));
    }
}
