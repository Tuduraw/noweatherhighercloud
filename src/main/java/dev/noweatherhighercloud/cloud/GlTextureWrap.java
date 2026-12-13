package dev.noweatherhighercloud.cloud;

import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.TextureFormat;
import net.minecraft.client.texture.GlTexture;
import net.minecraft.client.texture.GlTextureView;

/**
 * adapters that expose an already-existing native OpenGL texture to the
 * blaze3d pipeline as a {@link com.mojang.blaze3d.textures.GpuTextureView}.
 *
 * <p>Distant Horizons can run on its OpenGL rendering engine (it is selected
 * automatically on many setups, e.g. MC 1.21.11 with engine = AUTO). that
 * engine keeps the LoD depth in a plain GL texture whose id is published as
 * {@code DhApiRenderProxy.activeOpenGlDhDepthTextureId}. blaze3d's GL backend
 * samples textures purely by their GL id (see the sampler branch of
 * {@code GlCommandEncoder}: it binds {@code ((GlTexture)view.texture()).glId}
 * and nothing else of consequence), so wrapping the foreign id in the GL
 * backend's own {@link GlTexture}/{@link GlTextureView} types makes the
 * texture bindable through the normal {@code RenderPass#bindTexture} path.</p>
 *
 * <p>ownership rules - this wrapper is a read-only observer:</p>
 * <ul>
 *   <li>{@link #close()} is overridden to a no-op on both classes, so neither
 *       blaze3d nor accidental double-close can ever delete DH's GL texture
 *       (the base {@code GlTexture.close()} would call
 *       {@code glDeleteTexture} on the wrapped id when the refcount is 0).</li>
 *   <li>the texture is never written to, attached or copied - only sampled -
 *       so no GL layout/synchronisation concerns apply (this is the GL
 *       backend; there are no explicit layout transitions anyway).</li>
 *   <li>{@code USAGE_TEXTURE_BINDING} is used (never the cubemap bit): the
 *       backend binds the id as {@code GL_TEXTURE_2D}, which is what DH's
 *       depth texture is (created with {@code glTexImage2D}).</li>
 * </ul>
 */
final class GlTextureWrap {
    private GlTextureWrap() {
    }

    /**
     * read-only wrapper around an existing GL texture name. never owns or
     * deletes the underlying object.
     */
    static final class Texture extends GlTexture {
        Texture(int glId, int width, int height) {
            super(GpuTexture.USAGE_TEXTURE_BINDING, "NHC wrapped foreign GL texture",
                    TextureFormat.DEPTH32, width, height, 1, 1, glId);
        }

        @Override
        public void close() {
            // no-op on purpose: the wrapped texture belongs to someone else
            // (Distant Horizons). deleting it here would corrupt DH.
        }

        @Override
        public boolean isClosed() {
            return false;
        }
    }

    /**
     * read-only view of a {@link Texture}; base mip 0, single level - the
     * backend only uses the view for its glId, base level and level count.
     */
    static final class View extends GlTextureView {
        View(Texture texture) {
            super(texture, 0, 1);
        }

        @Override
        public void close() {
            // no-op on purpose, see Texture#close()
        }

        @Override
        public boolean isClosed() {
            return false;
        }
    }
}
