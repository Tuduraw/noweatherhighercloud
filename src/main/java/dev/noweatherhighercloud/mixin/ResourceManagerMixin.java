package dev.noweatherhighercloud.mixin;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.resource.DirectoryResourcePack;
import net.minecraft.resource.ReloadableResourceManagerImpl;
import net.minecraft.resource.ResourcePack;
import net.minecraft.resource.ResourcePackInfo;
import net.minecraft.resource.ResourcePackSource;
import net.minecraft.resource.ResourceType;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * makes this mod's own assets (cloud shaders, translations) visible to the
 * game. Fabric Loader alone does not do that, Fabric API's resource loader
 * does; these few lines spare users that dependency. with Fabric API
 * installed the same files are simply found twice.
 */
@Mixin(ReloadableResourceManagerImpl.class)
public abstract class ResourceManagerMixin {
    @Shadow
    @Final
    private ResourceType type;

    @ModifyVariable(method = "reload", at = @At("HEAD"), argsOnly = true)
    private List<ResourcePack> noweatherhighercloud$addOwnAssets(List<ResourcePack> packs) {
        if (this.type != ResourceType.CLIENT_RESOURCES) {
            return packs;
        }
        String id = "noweatherhighercloud";
        ResourcePackInfo info = new ResourcePackInfo(id, Text.literal(id), ResourcePackSource.BUILTIN, Optional.empty());
        List<ResourcePack> all = new ArrayList<>();
        // lowest priority, so resource packs can still override the files
        FabricLoader.getInstance().getModContainer(id).orElseThrow().findPath("assets")
                .ifPresent(assets -> all.add(new DirectoryResourcePack(info, assets.getParent())));
        all.addAll(packs);
        return all;
    }
}
