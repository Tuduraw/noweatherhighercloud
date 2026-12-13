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
 * pass that has depth test NONE and depth write OFF (verified in
 * {@code BlazeDhApplyRenderer.createPipeline} of DH 3.4.1), so the main depth
 * buffer never contains LoD depth. depth-based cloud occlusion therefore cannot
 * see LoD mountains and clouds render in front of them.</p>
 *
 * <p>DH keeps the per-pixel LoD depth in its own frame buffer, but the depth
 * convention is NOT necessarily the main buffer's forward-Z one: the OpenGL
 * engine clears it with {@code glClearDepth(getDepthDirection().farDepth)} and
 * switches between {@code glDepthFunc(LEQUAL)} and {@code glDepthFunc(GEQUAL)}
 * - in the common REVERSE_Z case (which is what you get with Iris installed
 * but no shaderpack active, and with no Iris at all) the buffer is empty = 0.0
 * and near = 1.0, the exact opposite of the main depth buffer (empty = 1.0,
 * near = 0.0). comparing such a buffer directly against the main depth (or
 * against gl_FragCoord.z) therefore discards every cloud. the bridge hence
 * queries DH's own {@code getDepthDirection()} every frame and reports the
 * conversion through {@link #depthReverseZ()}; the shaders convert the sampled
 * depth with {@code mix(x, 1.0 - x, reverseZ)} before using it. the blaze3d
 * engine is FORWARD_Z unconditionally in DH 3.4.1, but is queried through the
 * same path so a future DH that changes it is picked up automatically.</p>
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
 * <p>the bridge resolves everything through reflection only - there is no
 * compile-time dependency on DH. Fabric loads the game and all mods through
 * one shared class loader, so DH's classes are reachable directly. lookups are
 * cheap (a couple of field reads per frame) and repeated every frame so
 * window resizes (where DH recreates its textures) are picked up
 * automatically. all failure modes fall back to {@code null} (= "no LoD depth
 * available"), and after a burst of consecutive runtime failures the bridge
 * disables itself permanently so a DH internal change can never spam or stall
 * the render thread. state changes are logged once each, so the effective
 * integration state can always be read from latest.log.</p>
 */
public final class DhDepthBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger("noweatherhighercloud");
    private static final String DH_MOD_ID = "distanthorizons";

    // blaze3d engine internals
    private static final String META_CLASS =
            "com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer";
    private static final String TEXTURE_IFACE =
            "com.seibel.distanthorizons.common.render.blaze.wrappers.texture.IDhBlazeTexture";
    // OpenGL engine internals (public API surface, stable across 3.x)
    private static final String RENDER_PROXY_CLASS =
            "com.seibel.distanthorizons.core.render.DhApiRenderProxy";
    private static final String DEPTH_ID_FIELD = "activeOpenGlDhDepthTextureId";
    // depth-direction query: each engine's render definition class. a throwaway
    // instance is enough - the constructors are trivial (super() + field init)
    // and getDepthDirection() reads static state only (verified in DH 3.4.1
    // bytecode), so no live DH object graph needs to be located.
    private static final String BLAZE_RENDER_DEF_CLASS =
            "com.seibel.distanthorizons.common.render.blaze.BlazeDhRenderApiDefinition";
    private static final String GL_RENDER_DEF_CLASS =
            "com.seibel.distanthorizons.common.render.openGl.GlDhRenderApiDefinition";
    private static final String DIRECTION_CLASS =
            "com.seibel.distanthorizons.api.enums.config.EDhApiDepthDirection";

    /** consecutive per-frame failures before the bridge gives up for good */
    private static final int FAILURE_LIMIT = 30;
    /** consecutive both-paths-null frames before the inactive diagnostic fires */
    private static final int NULL_DIAG_THRESHOLD = 120;

    // --- blaze3d engine state ---
    @Nullable
    private static Field blazeInstanceField;
    @Nullable
    private static Field blazeDepthField;
    @Nullable
    private static Method blazeViewMethod;
    private static boolean blazeResolved;
    private static boolean blazeResolveLogged;

    // --- OpenGL engine state ---
    @Nullable
    private static Field glDepthIdField;
    private static boolean glResolved;
    private static boolean glResolveLogged;
    /**
     * which engine produced the last successful {@link #depthView()} result
     * (true = OpenGL engine). {@link #depthReverseZ()} reads it instead of
     * re-probing both engine paths, which would waste work and double-count
     * reflection failures against the shared failure limit.
     */
    private static boolean glEngineActive;
    /** wrapper cache: rebuilt whenever DH's texture id or the viewport changes */
    @Nullable
    private static GpuTextureView glViewCache;
    private static int glIdCache = -1;
    private static int glWCache;
    private static int glHCache;

    // --- depth-direction state (shared by both engines) ---
    @Nullable
    private static Field farDepthField;
    private static boolean directionResolved;
    private static boolean directionResolveLogged;
    /**
     * consecutive direction-query failures, isolated from the shared failure
     * counter on purpose: a DH change that breaks getDepthDirection() must not
     * disable the whole bridge (the depth texture itself may still be fine),
     * it only stops the per-frame queries and leaves LoD occlusion off.
     */
    private static int directionFailures;
    private static boolean directionQueryDisabled;
    private static boolean directionDisableLogged;
    @Nullable
    private static Object blazeProbe;
    @Nullable
    private static Method blazeDirectionMethod;
    @Nullable
    private static Object glProbe;
    @Nullable
    private static Method glDirectionMethod;

    // --- clip-plane state (the projection DH's depth buffer was written with) ---
    /** {@code RenderUtil} class handle; null once resolution failed for good */
    @Nullable
    private static Class<?> renderUtilClass;
    @Nullable
    private static Method nearClipMethod;
    @Nullable
    private static Method nearOverrideMethod;
    @Nullable
    private static Method farClipMethod;
    private static boolean clipResolved;
    /** consecutive clip-plane query failures; isolated like the direction ones */
    private static int clipFailures;
    private static boolean clipQueryDisabled;
    private static boolean clipDisableLogged;

    // --- shared state ---
    private static boolean disabled;
    private static int failures;
    private static boolean successLogged;
    private static boolean nullDiagLogged;
    private static int nullViews;
    /** last reason both paths came up empty; included in the one-shot diagnostic */
    @Nullable
    private static String lastNullReason;
    @Nullable
    private static Throwable lastFailure;

    private DhDepthBridge() {
    }

    /**
     * the current frame's LoD depth texture view, or null when DH is absent,
     * disabled, not (yet) rendering, or incompatible. null means "fall back to
     * main-depth-only occlusion" - callers must treat it as a normal state.
     */
    @Nullable
    public static GpuTextureView depthView() {
        if (disabled || !FabricLoader.getInstance().isModLoaded(DH_MOD_ID)) {
            return null;
        }

        // try the blaze3d engine first; when DH runs on its OpenGL engine the
        // blaze wrappers are simply never created and this returns null
        GpuTextureView view = tryBlaze();
        String engine = "blaze3d";
        glEngineActive = false;
        if (view == null) {
            view = tryGl();
            engine = "opengl";
            glEngineActive = view != null;
        }

        if (view != null) {
            failures = 0;
            nullViews = 0;
            if (!successLogged) {
                successLogged = true;
                LOGGER.info("Distant Horizons LoD depth texture found ({} engine) - clouds will be occluded by LoD terrain (disable via clouds.lodOcclusion if needed)", engine);
            }
            return view;
        }
        return noteNull();
    }

    /**
     * the depth convention of the LoD depth buffer returned by {@link #depthView()},
     * as a conversion factor for the shaders:
     * <ul>
     *   <li>{@code 0.0} - forward-Z (empty = 1.0), identical to the main depth
     *       buffer; sample the depth as-is.</li>
     *   <li>{@code 1.0} - reverse-Z (empty = 0.0, near = 1.0); the shaders must
     *       convert with {@code 1.0 - x} before comparing against the main
     *       depth / gl_FragCoord.z.</li>
     *   <li>{@code -1.0} - not determinable (DH internals moved, or an
     *       unexpected direction value). callers must treat LoD occlusion as
     *       unavailable: guessing wrong erases every cloud, because an empty
     *       reverse-Z buffer reads as "occluder at the near plane" everywhere.</li>
     * </ul>
     *
     * <p>the query is repeated every frame (cheap: cached reflective handles,
     * one invoke on the engine depthView() resolved) because the OpenGL
     * engine's convention follows Iris at runtime - toggling a shaderpack
     * mid-session can flip it. the value is only meaningful right after
     * {@link #depthView()} returned a non-null view.</p>
     */
    public static float depthReverseZ() {
        if (disabled || directionQueryDisabled || !FabricLoader.getInstance().isModLoaded(DH_MOD_ID)) {
            return -1.0f;
        }
        // reuse the engine depthView() resolved for this frame instead of
        // re-probing both paths (wasted work + double-counted failures)
        boolean gl = glEngineActive;
        return reverseZOf(gl ? GL_RENDER_DEF_CLASS : BLAZE_RENDER_DEF_CLASS, gl);
    }

    /**
     * asks DH's own render definition of one engine which depth direction its
     * depth buffer uses, by instantiating the definition class (public no-arg
     * constructor) and reading {@code getDepthDirection().farDepth}:
     * FORWARD_Z = 1.0, REVERSE_Z = 0.0 (DH 3.4.1 enum values). anything else
     * yields -1.0 (refuse to guess).
     */
    private static float reverseZOf(String defClassName, boolean glEngine) {
        if (!directionResolved) {
            try {
                farDepthField = loadDhClass(DIRECTION_CLASS).getField("farDepth");
            } catch (Throwable t) {
                farDepthField = null;
                if (!directionResolveLogged) {
                    directionResolveLogged = true;
                    LOGGER.warn("Distant Horizons' depth-direction enum could not be located ({}); LoD occlusion will stay inactive rather than risk erasing clouds.", t.toString(), t);
                }
            }
            directionResolved = true;
        }
        if (farDepthField == null) {
            return -1.0f;
        }
        try {
            Class<?> defClass = loadDhClass(defClassName);
            Object probe;
            Method method;
            if (glEngine) {
                if (glProbe == null) {
                    glProbe = defClass.getDeclaredConstructor().newInstance();
                }
                if (glDirectionMethod == null) {
                    glDirectionMethod = defClass.getMethod("getDepthDirection");
                }
                probe = glProbe;
                method = glDirectionMethod;
            } else {
                if (blazeProbe == null) {
                    blazeProbe = defClass.getDeclaredConstructor().newInstance();
                }
                if (blazeDirectionMethod == null) {
                    blazeDirectionMethod = defClass.getMethod("getDepthDirection");
                }
                probe = blazeProbe;
                method = blazeDirectionMethod;
            }
            Object direction = method.invoke(probe);
            float farDepth = direction == null ? -1.0f : farDepthField.getFloat(direction);
            directionFailures = 0;
            if (farDepth == 1.0f) {
                return 0.0f; // FORWARD_Z: empty = 1.0, same as the main depth buffer
            }
            if (farDepth == 0.0f) {
                return 1.0f; // REVERSE_Z: empty = 0.0, needs the 1.0 - x conversion
            }
            return -1.0f; // unexpected direction value: refuse to guess
        } catch (Throwable t) {
            // isolated failure handling (see directionFailures): never touch the
            // shared bridge state, just stop querying after a burst of failures
            if (++directionFailures >= FAILURE_LIMIT && !directionDisableLogged) {
                directionQueryDisabled = true;
                directionDisableLogged = true;
                LOGGER.warn("Distant Horizons' depth direction could not be read ({}); LoD occlusion stays off rather than risk erasing clouds. Everything else keeps working.", t.toString(), t);
            }
            return -1.0f;
        }
    }

    /**
     * DH's own near clip plane in blocks - the near plane DH used when it
     * rewrote a copy of the world projection with its own clip planes
     * ({@code RenderUtil.setDhProjectionMatrix}: near =
     * {@code getNearClipPlaneInBlocks()}, capped at 7.5 unless a
     * height-based near override is active).
     *
     * <p>needed because DH's LoD depth buffer is written with THAT
     * projection, not with the world projection: its window depths live in
     * a different depth space (DH's far is its LoD radius, typically several
     * times the world far), so comparing its raw window depths against
     * cloud window depths from the world projection discards clouds that
     * are actually in front of the LoD surface. callers linearize both
     * depths to physical view distances with the two near/far pairs
     * before comparing. replicates the DH 3.4.1 logic exactly.</p>
     *
     * @return the near plane in blocks, or a negative value when it could
     *         not be determined (callers must then skip LoD occlusion)
     */
    public static float nearClipBlocks() {
        if (disabled || clipQueryDisabled || !FabricLoader.getInstance().isModLoaded(DH_MOD_ID)) {
            return -1.0f;
        }
        resolveClipMethods();
        if (nearClipMethod == null || nearOverrideMethod == null || farClipMethod == null) {
            return -1.0f;
        }
        try {
            float near = (Float) nearClipMethod.invoke(null);
            float override = (Float) nearOverrideMethod.invoke(null);
            // same branch structure as DH's setDhProjectionMatrix: the 7.5
            // cap only applies while the height-based override is disabled
            if (override == -1.0f) {
                near = Math.min(near, 7.5f);
            }
            clipFailures = 0;
            return near;
        } catch (Throwable t) {
            return noteClipFailure(t);
        }
    }

    /**
     * DH's own far clip plane in blocks ({@code RenderUtil
     * .getFarClipPlaneDistanceInBlocks()} - the LoD render distance), the
     * second half of the pair documented on {@link #nearClipBlocks()}.
     *
     * @return the far plane in blocks, or a negative value when it could
     *         not be determined (callers must then skip LoD occlusion)
     */
    public static float farClipBlocks() {
        if (disabled || clipQueryDisabled || !FabricLoader.getInstance().isModLoaded(DH_MOD_ID)) {
            return -1.0f;
        }
        resolveClipMethods();
        if (nearClipMethod == null || nearOverrideMethod == null || farClipMethod == null) {
            return -1.0f;
        }
        try {
            float far = (Float) farClipMethod.invoke(null);
            clipFailures = 0;
            return far;
        } catch (Throwable t) {
            return noteClipFailure(t);
        }
    }

    /** one-time reflective resolution of DH's three clip-plane statics */
    private static void resolveClipMethods() {
        if (clipResolved) {
            return;
        }
        clipResolved = true;
        try {
            renderUtilClass = loadDhClass("com.seibel.distanthorizons.core.util.RenderUtil");
            nearClipMethod = renderUtilClass.getMethod("getNearClipPlaneInBlocks");
            nearOverrideMethod = renderUtilClass.getMethod("getHeightBasedNearClipOverrideBlockDistance");
            farClipMethod = renderUtilClass.getMethod("getFarClipPlaneDistanceInBlocks");
        } catch (Throwable t) {
            nearClipMethod = null;
            nearOverrideMethod = null;
            farClipMethod = null;
            LOGGER.warn("Distant Horizons' clip-plane accessors could not be located ({}); LoD occlusion stays off rather than risk discarding clouds in the wrong depth space.", t.toString(), t);
        }
    }

    /** isolated failure handling for the clip-plane queries (same pattern as the direction ones) */
    private static float noteClipFailure(Throwable t) {
        if (++clipFailures >= FAILURE_LIMIT && !clipDisableLogged) {
            clipQueryDisabled = true;
            clipDisableLogged = true;
            LOGGER.warn("Distant Horizons' clip planes could not be read ({}); LoD occlusion stays off rather than risk discarding clouds in the wrong depth space.", t.toString(), t);
        }
        return -1.0f;
    }

    /**
     * blaze3d engine path: {@code BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper.getTextureView()}.
     * null when DH runs on the OpenGL engine, DH has not created the texture
     * yet, or the internals moved (logged once, path then stays off).
     */
    @Nullable
    private static GpuTextureView tryBlaze() {
        if (!blazeResolved) {
            try {
                Class<?> meta = loadDhClass(META_CLASS);
                Class<?> iface = loadDhClass(TEXTURE_IFACE);
                blazeInstanceField = meta.getField("INSTANCE");
                blazeDepthField = meta.getField("dhDepthTextureWrapper");
                blazeViewMethod = iface.getMethod("getTextureView");
            } catch (Throwable t) {
                blazeInstanceField = null;
                blazeDepthField = null;
                blazeViewMethod = null;
                if (!blazeResolveLogged) {
                    blazeResolveLogged = true;
                    LOGGER.debug("Distant Horizons blaze3d LoD depth texture could not be located ({}); trying the OpenGL engine path", t.toString());
                }
            }
            blazeResolved = true;
        }
        if (blazeInstanceField == null) {
            return null;
        }
        try {
            Object instance = blazeInstanceField.get(null);
            if (instance == null) {
                lastNullReason = "BlazeDhMetaRenderer.INSTANCE is null"; // DH not initialised yet
                return null;
            }
            Object wrapper = blazeDepthField.get(instance);
            if (wrapper == null) {
                lastNullReason = "dhDepthTextureWrapper is null"; // blaze engine not in use / not created yet
                return null;
            }
            Object view = blazeViewMethod.invoke(wrapper);
            if (!(view instanceof GpuTextureView gtv)) {
                lastNullReason = "getTextureView() returned " + view;
                return null;
            }
            return gtv;
        } catch (Throwable t) {
            noteFailure(t);
            return null;
        }
    }

    /**
     * OpenGL engine path: read {@code DhApiRenderProxy.activeOpenGlDhDepthTextureId}
     * (a plain GL texture name, &lt; 1 = not created yet) and wrap it into a
     * blaze3d texture view. the wrapper is cached and rebuilt when DH recreates
     * its texture (window resize) or the viewport changes.
     */
    @Nullable
    private static GpuTextureView tryGl() {
        if (!glResolved) {
            try {
                glDepthIdField = loadDhClass(RENDER_PROXY_CLASS).getField(DEPTH_ID_FIELD);
            } catch (Throwable t) {
                glDepthIdField = null;
                if (!glResolveLogged) {
                    glResolveLogged = true;
                    LOGGER.warn("Distant Horizons detected but its OpenGL-engine LoD depth texture accessor could not be located ({}); clouds will NOT be occluded by LoD terrain. This is harmless - everything else keeps working.",
                            t.toString(), t);
                }
            }
            glResolved = true;
        }
        if (glDepthIdField == null) {
            return null;
        }
        try {
            int glId = (int) glDepthIdField.getInt(null);
            if (glId < 1) {
                lastNullReason = "DH OpenGL engine has not created its LoD depth texture yet (id=" + glId + ")";
                return null;
            }
            MinecraftClient mc = MinecraftClient.getInstance();
            if (mc == null) {
                return null;
            }
            Framebuffer framebuffer = mc.getFramebuffer();
            // the wrapper dimensions are metadata only (the GL backend samples
            // purely by id); use the viewport so the metadata stays truthful
            int w = framebuffer != null ? framebuffer.textureWidth : 1;
            int h = framebuffer != null ? framebuffer.textureHeight : 1;
            if (glViewCache == null || glIdCache != glId || glWCache != w || glHCache != h) {
                // old wrapper is dropped without close() on purpose: it never
                // owned anything (GlTextureWrap.close is a no-op) and DH owns
                // the lifecycle of the underlying GL texture
                glViewCache = new GlTextureWrap.View(new GlTextureWrap.Texture(glId, w, h));
                glIdCache = glId;
                glWCache = w;
                glHCache = h;
            }
            return glViewCache;
        } catch (Throwable t) {
            noteFailure(t);
            return null;
        }
    }

    private static void noteFailure(Throwable t) {
        lastFailure = t;
        // DH internals moved/renamed: do not retry forever
        if (++failures >= FAILURE_LIMIT) {
            disabled = true;
            LOGGER.warn("Disabling Distant Horizons LoD occlusion after {} consecutive failures (clouds fall back to main-depth-only occlusion)", FAILURE_LIMIT, t);
        }
    }

    /**
     * bookkeeping for the "DH loaded but no depth view from either engine"
     * state; after ~2s of continuous nulls the reason is logged once, because
     * that is no longer a normal startup transient and the user should be able
     * to see why LoD occlusion is inactive in latest.log.
     */
    @Nullable
    private static GpuTextureView noteNull() {
        if (++nullViews == NULL_DIAG_THRESHOLD && !nullDiagLogged) {
            nullDiagLogged = true;
            LOGGER.warn("Distant Horizons LoD occlusion inactive: {} (checked {} times). Clouds fall back to main-depth-only occlusion.",
                    lastNullReason != null ? lastNullReason : "no LoD depth texture exposed", nullViews);
        }
        return null;
    }

    /**
     * loads a DH class. Fabric loads the game and all mods through one shared
     * class loader, so the caller's loader normally sees DH's classes; the
     * thread context loader (also the game loader) is the fallback.
     */
    private static Class<?> loadDhClass(String name) throws ClassNotFoundException {
        ClassLoader loader = DhDepthBridge.class.getClassLoader();
        if (loader == null) {
            loader = Thread.currentThread().getContextClassLoader();
        }
        return Class.forName(name, true, loader);
    }
}
