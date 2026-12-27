package dev.noweatherhighercloud.cloud;

import com.mojang.blaze3d.textures.GpuTextureView;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;

/**
 * one frame's Distant Horizons LoD depth buffer together with everything the
 * cloud shaders need to turn its raw values into view distances.
 *
 * <p>DH writes the buffer with its own clip planes, so raw values are not
 * comparable with the main depth buffer. a stored value {@code w} becomes the
 * view distance</p>
 * <pre>
 *   e = w * scale + bias            (0 = far plane / empty, 1 = near plane)
 *   distance = near * far / (far * e + near * (1 - e))
 * </pre>
 *
 * @param view  the depth texture
 * @param scale see above; depends on DH's depth direction
 * @param bias  see above; depends on DH's depth direction
 * @param near  DH's near clip plane in blocks
 * @param far   DH's far clip plane in blocks
 */
record LodDepth(GpuTextureView view, float scale, float bias, float near, float far) {
    /** the shaders' LodDepth uniform; near = 0 tells them to skip the LoD test */
    static Vector4f uniform(@Nullable LodDepth depth) {
        return depth == null ? new Vector4f(0.0f)
                : new Vector4f(depth.scale, depth.bias, depth.near, depth.far);
    }
}
