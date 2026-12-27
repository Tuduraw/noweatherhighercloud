package dev.noweatherhighercloud.cloud;

import com.mojang.blaze3d.textures.GpuTextureView;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * soft runtime bridge to Distant Horizons' LoD depth texture.
 *
 * <p>problem: DH composites its LoD terrain into the main framebuffer with a
 * pass that has depth test NONE and depth write OFF, so the main depth buffer
 * never contains LoD depth. depth-based cloud occlusion therefore cannot see
 * LoD mountains and clouds render in front of them.</p>
 *
 * <p>DH 3.x has two rendering engines and which one is active depends on the
 * user's configuration ({@code renderingEngine = AUTO} resolves to the OpenGL
 * engine on many setups, e.g. MC 1.21.11):</p>
 * <ul>
 *   <li><b>blaze3d engine</b>: the depth lives in
 *       {@code BlazeDhMetaRenderer.dhDepthTextureWrapper} and is handed out
 *       as a blaze3d {@link GpuTextureView} directly.</li>
 *   <li><b>OpenGL engine</b>: the depth lives in a plain GL texture whose
 *       name is published as {@code DhApiRenderProxy.activeOpenGlDhDepthTextureId}
 *       (set during DH's render pass setup, i.e. before any later frame
 *       content samples it). {@link GlTextureWrap} adapts that id into a
 *       blaze3d texture view so the normal bind path can sample it.</li>
 * </ul>
 *
 * <p>depth convention (verified against DH 3.4.1 and 3.5.0,
 * {@code RenderUtil.setDhProjectionMatrix}): DH copies the world projection
 * and rewrites its clip planes, in one of two directions that can change at
 * runtime (the OpenGL engine follows Iris), so it is queried every frame:</p>
 * <ul>
 *   <li>{@code FORWARD_Z}: a standard -1..1 projection; window depth runs
 *       from 0 (near) to 1 (far, empty).</li>
 *   <li>{@code REVERSE_Z}: clip-space depth runs from 1 (near) to 0 (far),
 *       but GL's default clip control still applies the usual
 *       {@code ndc * 0.5 + 0.5} mapping, so drawn texels hold 1.0 (near) to
 *       0.5 (far) while empty ones keep the clear value 0.0.</li>
 * </ul>
 *
 * <p>the bridge resolves everything through reflection only - there is no
 * compile-time dependency on DH. the handles are resolved once, the values
 * are read every frame so window resizes (where DH recreates its textures)
 * are picked up automatically. every failure mode falls back to {@code null}
 * (= "no LoD occlusion", never a guess: a wrong guess erases clouds), and
 * after a burst of consecutive failures the bridge disables itself so a DH
 * internal change can never spam or stall the render thread. state changes
 * are logged once each, so the effective integration state can always be read
 * from latest.log.</p>
 */
final class DhDepthBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("noweatherhighercloud");

    private static final String DH = "com.seibel.distanthorizons.";
    private static final String BLAZE = DH + "common.render.blaze.";

    /** consecutive per-frame failures before the bridge gives up for good */
    private static final int FAILURE_LIMIT = 30;
    /** consecutive frames without a depth texture before the inactive diagnostic fires */
    private static final int NULL_DIAG_THRESHOLD = 120;

    /** true when DH is absent, incompatible, or failed too often */
    private static boolean disabled = !FabricLoader.getInstance().isModLoaded("distanthorizons");
    private static boolean resolved;
    private static int failures;
    private static boolean successLogged;
    private static int nullFrames;
    private static String nullReason = "no LoD depth texture exposed";

    // blaze3d engine texture; the handles are null when this DH version has no such engine
    @Nullable
    private static Field blazeInstance;
    private static Field blazeDepthWrapper;
    private static Method blazeTextureView;

    // OpenGL engine texture; null when it could not be located
    @Nullable
    private static Field glDepthId;
    /** wrapper cache: rebuilt whenever DH's texture id or the viewport changes */
    @Nullable
    private static GpuTextureView glView;
    private static int glViewId;
    private static int glViewWidth;
    private static int glViewHeight;

    // the projection DH's depth buffer is written with
    private static final DepthDirection BLAZE_DIRECTION =
            new DepthDirection(BLAZE + "BlazeDhRenderApiDefinition");
    private static final DepthDirection GL_DIRECTION =
            new DepthDirection(DH + "common.render.openGl.GlDhRenderApiDefinition");
    private static Field farDepth;
    private static Method nearClip;
    private static Method nearClipOverride;
    private static Method farClip;

    private DhDepthBridge() {
    }

    /**
     * the current frame's LoD depth, or null when DH is absent, not (yet)
     * rendering, or incompatible. null means "fall back to main-depth-only
     * occlusion" - callers must treat it as a normal state.
     */
    @Nullable
    static LodDepth current() {
        if (disabled) {
            return null;
        }
        try {
            if (!resolved) {
                resolve();
                resolved = true;
            }
            // when DH runs on its OpenGL engine the blaze texture is simply
            // never created and blazeView() returns null
            GpuTextureView view = blazeView();
            boolean blaze = view != null;
            if (!blaze) {
                view = glView();
            }
            if (view == null) {
                if (++nullFrames == NULL_DIAG_THRESHOLD) {
                    LOGGER.warn("Distant Horizons LoD occlusion inactive: {} (checked {} times). Clouds fall back to main-depth-only occlusion.",
                            nullReason, nullFrames);
                }
                return null;
            }
            LodDepth depth = describe(view, blaze ? BLAZE_DIRECTION : GL_DIRECTION);
            failures = 0;
            if (!successLogged) {
                successLogged = true;
                LOGGER.info("Distant Horizons LoD depth texture found ({} engine) - clouds will be occluded by LoD terrain (disable via clouds.lodOcclusion if needed)",
                        blaze ? "blaze3d" : "opengl");
            }
            return depth;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // a failed resolve() cannot recover; per-frame reads get a few tries
            if (!resolved || ++failures >= FAILURE_LIMIT) {
                disabled = true;
                LOGGER.warn("Distant Horizons' LoD depth could not be located or read; clouds will NOT be occluded by LoD terrain. This is harmless - everything else keeps working.", e);
            }
            return null;
        }
    }

    /** one-time lookup of all reflective handles; throws when a mandatory one is missing */
    private static void resolve() throws ReflectiveOperationException {
        Class<?> renderUtil = Class.forName(DH + "core.util.RenderUtil");
        nearClip = renderUtil.getMethod("getNearClipPlaneInBlocks");
        nearClipOverride = renderUtil.getMethod("getHeightBasedNearClipOverrideBlockDistance");
        farClip = renderUtil.getMethod("getFarClipPlaneDistanceInBlocks");
        farDepth = Class.forName(DH + "api.enums.config.EDhApiDepthDirection").getField("farDepth");

        ReflectiveOperationException blazeError = null;
        try {
            Class<?> meta = Class.forName(BLAZE + "BlazeDhMetaRenderer");
            blazeDepthWrapper = meta.getField("dhDepthTextureWrapper");
            blazeTextureView = Class.forName(BLAZE + "wrappers.texture.IDhBlazeTexture").getMethod("getTextureView");
            blazeInstance = meta.getField("INSTANCE");
        } catch (ReflectiveOperationException e) {
            blazeError = e;
        }
        try {
            glDepthId = Class.forName(DH + "core.render.DhApiRenderProxy").getField("activeOpenGlDhDepthTextureId");
        } catch (ReflectiveOperationException e) {
            if (blazeError != null) {
                e.addSuppressed(blazeError);
                throw e; // neither engine is reachable
            }
        }
    }

    /** {@code BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper.getTextureView()} */
    @Nullable
    private static GpuTextureView blazeView() throws ReflectiveOperationException {
        if (blazeInstance == null) {
            return null;
        }
        Object instance = blazeInstance.get(null);
        Object wrapper = instance == null ? null : blazeDepthWrapper.get(instance);
        return wrapper != null && blazeTextureView.invoke(wrapper) instanceof GpuTextureView view ? view : null;
    }

    /** wraps {@code DhApiRenderProxy.activeOpenGlDhDepthTextureId}, a plain GL texture name */
    @Nullable
    private static GpuTextureView glView() throws ReflectiveOperationException {
        if (glDepthId == null) {
            return null;
        }
        int id = glDepthId.getInt(null);
        if (id < 1) {
            nullReason = "DH has not created its LoD depth texture yet (OpenGL id " + id + ")";
            return null;
        }
        // the wrapper dimensions are metadata only (the GL backend samples
        // purely by id); use the viewport so the metadata stays truthful
        Framebuffer framebuffer = MinecraftClient.getInstance().getFramebuffer();
        int width = framebuffer.textureWidth;
        int height = framebuffer.textureHeight;
        if (glView == null || glViewId != id || glViewWidth != width || glViewHeight != height) {
            // the old wrapper is dropped without close() on purpose: it never
            // owned anything, DH owns the underlying GL texture
            glView = new GlTextureWrap.View(new GlTextureWrap.Texture(id, width, height));
            glViewId = id;
            glViewWidth = width;
            glViewHeight = height;
        }
        return glView;
    }

    /** pairs the texture with the projection DH wrote it with (see the class comment) */
    private static LodDepth describe(GpuTextureView view, DepthDirection direction) throws ReflectiveOperationException {
        // same branch structure as DH's setDhProjectionMatrix: the 7.5 cap
        // only applies while the height-based override is disabled
        float near = (Float) nearClip.invoke(null);
        if ((Float) nearClipOverride.invoke(null) == -1.0f) {
            near = Math.min(near, 7.5f);
        }
        float far = (Float) farClip.invoke(null);
        if (!(near > 0.0f && far > near)) {
            throw new IllegalStateException("unusable DH clip planes: near " + near + ", far " + far);
        }
        float empty = direction.farDepth();
        if (empty == 1.0f) {
            return new LodDepth(view, -1.0f, 1.0f, near, far); // FORWARD_Z: e = 1 - w
        }
        if (empty == 0.0f) {
            return new LodDepth(view, 2.0f, -1.0f, near, far); // REVERSE_Z: e = 2w - 1
        }
        throw new IllegalStateException("unknown DH depth direction: far depth " + empty);
    }

    /**
     * asks one engine's render definition for its depth direction. a
     * throwaway instance is enough: the constructors are trivial and
     * {@code getDepthDirection()} reads static state only.
     */
    private static final class DepthDirection {
        private final String className;
        private Object definition;
        private Method query;

        DepthDirection(String className) {
            this.className = className;
        }

        float farDepth() throws ReflectiveOperationException {
            if (this.query == null) {
                Class<?> type = Class.forName(this.className);
                this.definition = type.getDeclaredConstructor().newInstance();
                this.query = type.getMethod("getDepthDirection");
            }
            return farDepth.getFloat(this.query.invoke(this.definition));
        }
    }
}
