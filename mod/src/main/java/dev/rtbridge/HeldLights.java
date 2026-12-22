package dev.rtbridge;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Light sources held by the player and by other mobs / players (torches, lanterns, glowstone, lava buckets...): each
 * becomes a light at the hand for the ray traced direct light, lit and coloured like the same block placed in the
 * world (a torch like a torch's light box, glowstone like a glowstone block), with shadows. While it runs, the pack's
 * own held light (an unshadowed light at the camera, deferred12) is switched off (its heldBlockLightValue reads 0).
 *
 * Record ({@link #RECORD_BYTES}, 16 uints): position (3 floats, TLAS space), kind (0: light box colour, 1: light-emitting
 * block colour) | pack material << 8, block id, texture rectangle min, max, middle (packed like the quad texcoords),
 * the holder's box (min, max: 6 floats; its shadow rays pass anything in it: the holder's own body, arm and the item),
 * 1 if a Physics Mod object (a swinging lantern: the lit haze takes it into its shadowed light grid, not per pixel), 1 unused.
 */
public final class HeldLights {
    static final int MAX = 64, RECORD_BYTES = 64; // (the shader's HELD_MAX: a village's swinging lanterns are 20-30)
    private static final double RANGE = 48.0;
    // Physics Mod's light objects (swinging lanterns): as far as the lit haze reaches (RtGiPass.LIT_HAZE_DISTANCE, 64)
    // and a little past it (at 48 a village's lanterns dropped out of the haze one by one as you walked away)
    private static final double PHYSICS_RANGE = 72.0;

    private record Look(int kind, int material, int id, int uvMin, int uvMax, int mid) {
    }

    private record Light(double x, double y, double z, Look look, double dist2, double[] box, boolean physics) {
    }

    private static final Map<BlockState, Look> looks = new HashMap<>();
    private static Object looksFor;
    private static volatile long lastUsedNanos;

    private HeldLights() {
    }

    private static long statFrames, statPhysics, statTotal;

    /** Average lights per frame since the last call (for the scene log line). */
    static String stats() {
        String s = statFrames == 0 ? "no held lights" : String.format("held lights %.1f per frame (%.1f from Physics Mod objects)",
                statTotal / (double) statFrames, statPhysics / (double) statFrames);
        statFrames = statPhysics = statTotal = 0;
        return s;
    }

    /** True while the ray traced held light runs (the pack's own held light is then off). */
    public static boolean replacesPackLight() {
        return System.nanoTime() - lastUsedNanos < 250_000_000L;
    }

    /** This frame's held lights into {@code dst} (room for {@code max} records), TLAS space; returns how many. */
    static int collect(long dst, int originX, int originY, int originZ, int max) {
        lastUsedNanos = System.nanoTime();
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return 0;
        Camera camera = mc.gameRenderer.mainCamera();
        Vec3 cp = camera.position();
        float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        Entity cameraEntity = camera.entity();
        List<Light> lights = new ArrayList<>();
        for (Entity e : mc.level.entitiesForRendering()) {
            if (!(e instanceof LivingEntity le)) continue;
            Vec3 p = le.getPosition(pt);
            if (p.distanceToSqr(cp) > RANGE * RANGE) continue;
            for (InteractionHand hand : InteractionHand.values()) {
                ItemStack stack = le.getItemInHand(hand);
                if (stack.isEmpty()) continue;
                BlockState state = lightState(stack);
                if (state == null) continue;
                Look look = look(state);
                if (look == null) continue;
                boolean right = (hand == InteractionHand.MAIN_HAND) == (le.getMainArm() == HumanoidArm.RIGHT);
                double x, y, z;
                if (e == cameraEntity && firstPerson) {
                    // where the first-person item is drawn: ahead, below and to the side of the eye
                    Vector3fc f = camera.forwardVector(), u = camera.upVector(), l = camera.leftVector();
                    double side = right ? -0.32 : 0.32;
                    x = cp.x + f.x() * 0.45 - u.x() * 0.3 + l.x() * side;
                    y = cp.y + f.y() * 0.45 - u.y() * 0.3 + l.y() * side;
                    z = cp.z + f.z() * 0.45 - u.z() * 0.3 + l.z() * side;
                } else {
                    double yaw = Math.toRadians(Mth.rotLerp(pt, le.yBodyRotO, le.yBodyRot));
                    double fx = -Math.sin(yaw), fz = Math.cos(yaw), rx = -Math.cos(yaw), rz = -Math.sin(yaw);
                    double s = le.getScale() * (right ? 1 : -1), f = le.getScale() * 0.2;
                    x = p.x + rx * 0.37 * s + fx * f;
                    y = p.y + le.getBbHeight() * 0.45;
                    z = p.z + rz * 0.37 * s + fz * f;
                }
                double dx = x - cp.x, dy = y - cp.y, dz = z - cp.z;
                // the holder: its bounding box, wider for the arms and the item
                double hw = le.getBbWidth() * 0.5 + 0.35 * le.getScale();
                double[] box = {p.x - hw, p.y - 0.05, p.z - hw, p.x + hw, p.y + le.getBbHeight() + 0.2, p.z + hw};
                lights.add(new Light(x, y, z, look, dx * dx + dy * dy + dz * dz, box, false));
            }
        }
        int before = lights.size();
        physicsLights(lights, cp);
        statFrames++;
        statPhysics += lights.size() - before;
        statTotal += Math.min(lights.size(), max);
        if (lights.size() > max) lights.sort((a, b) -> Double.compare(a.dist2, b.dist2));
        int n = Math.min(lights.size(), max);
        for (int i = 0; i < n; i++) {
            Light light = lights.get(i);
            long r = dst + (long) i * RECORD_BYTES;
            MemoryUtil.memPutFloat(r, (float) (light.x - originX));
            MemoryUtil.memPutFloat(r + 4, (float) (light.y - originY));
            MemoryUtil.memPutFloat(r + 8, (float) (light.z - originZ));
            MemoryUtil.memPutInt(r + 12, light.look.kind | light.look.material << 8);
            MemoryUtil.memPutInt(r + 16, light.look.id);
            MemoryUtil.memPutInt(r + 20, light.look.uvMin);
            MemoryUtil.memPutInt(r + 24, light.look.uvMax);
            MemoryUtil.memPutInt(r + 28, light.look.mid);
            for (int k = 0; k < 6; k++)
                MemoryUtil.memPutFloat(r + 32 + k * 4L, (float) (light.box[k] - (k % 3 == 0 ? originX : k % 3 == 1 ? originY : originZ)));
            MemoryUtil.memPutInt(r + 56, light.physics ? 1 : 0);
            MemoryUtil.memPutInt(r + 60, 0);
        }
        return n;
    }

    // ---- Physics Mod objects that are small light sources ---------------------------------------------
    // Physics Mod draws some blocks itself (lanterns linked under chains swing), so they are not in the section
    // meshes and get no light box. Such an object is found by its texture: triangles on the sprite of a small light
    // source block (torch, lantern...); it becomes a light at their centre, like a held one.

    /** A light-source sprite: texcoord rectangle (packed like the mesh texcoords) and its block. */
    private record GlowSprite(int u0, int v0, int u1, int v1, BlockState state) {
    }

    /** A mesh's light part: centre in model space and its block (none: NO_GLOW). */
    private record MeshGlow(float x, float y, float z, BlockState state) {
    }

    private static final MeshGlow NO_GLOW = new MeshGlow(0, 0, 0, null);
    private static final Map<PhysicsCapture.Mesh, MeshGlow> meshGlows = Collections.synchronizedMap(new WeakHashMap<>());
    private static List<GlowSprite> glowSprites;
    private static Object glowSpritesFor;

    private static void physicsLights(List<Light> lights, Vec3 cp) {
        List<PhysicsCapture.Instance> instances = PhysicsCapture.instances();
        if (instances.isEmpty()) return;
        double ox = PhysicsCapture.cameraX(), oy = PhysicsCapture.cameraY(), oz = PhysicsCapture.cameraZ();
        Vector3f p = new Vector3f();
        for (PhysicsCapture.Instance inst : instances) {
            MeshGlow glow = meshGlows.computeIfAbsent(inst.mesh(), HeldLights::findGlow);
            if (glow.state == null) continue;
            Look look = look(glow.state);
            if (look == null) continue;
            inst.toCamera().transformPosition(p.set(glow.x, glow.y, glow.z));
            double x = ox + p.x, y = oy + p.y, z = oz + p.z;
            double dx = x - cp.x, dy = y - cp.y, dz = z - cp.z, d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > PHYSICS_RANGE * PHYSICS_RANGE) continue;
            // its own triangles (and the chain just above) do not shadow it
            double[] box = {x - 0.45, y - 0.45, z - 0.45, x + 0.45, y + 0.7, z + 0.45};
            lights.add(new Light(x, y, z, look, d2, box, true));
        }
    }

    private static MeshGlow findGlow(PhysicsCapture.Mesh mesh) {
        List<GlowSprite> sprites = glowSprites();
        if (sprites.isEmpty()) return NO_GLOW;
        int[] tri = mesh.triangles(), tc = mesh.texcoords();
        float[] pos = mesh.positions();
        double sx = 0, sy = 0, sz = 0;
        int n = 0;
        BlockState state = null;
        for (int t = 0; t + 2 < tri.length; t += 3) {
            int u = 0, v = 0;
            for (int k = 0; k < 3; k++) {
                u += tc[tri[t + k]] & 0xFFFF;
                v += tc[tri[t + k]] >>> 16;
            }
            u /= 3;
            v /= 3;
            GlowSprite hit = null;
            for (GlowSprite gs : sprites) {
                if (u >= gs.u0 && u <= gs.u1 && v >= gs.v0 && v <= gs.v1) {
                    hit = gs;
                    break;
                }
            }
            if (hit == null || (state != null && hit.state != state)) continue;
            state = hit.state;
            for (int k = 0; k < 3; k++) {
                int i = tri[t + k] * 3;
                sx += pos[i];
                sy += pos[i + 1];
                sz += pos[i + 2];
            }
            n += 3;
        }
        if (n == 0) return NO_GLOW;
        return new MeshGlow((float) (sx / n), (float) (sy / n), (float) (sz / n), state);
    }

    /** The sprites of the blocks that are small light sources for the pack (light boxes). */
    private static List<GlowSprite> glowSprites() {
        BlockStateModelSet models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        if (glowSprites != null && glowSpritesFor == models) return glowSprites;
        List<GlowSprite> list = new ArrayList<>();
        try {
            Object2IntMap<BlockState> ids = WorldRenderingSettings.INSTANCE.getBlockStateIds();
            if (ids != null) {
                for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
                    {
                        if (state.getLightEmission() <= 0 || !ids.containsKey(state)) continue;
                        if (PackMaterials.voxelMaterial(ids.getInt(state)) != PackMaterials.GLOW_SOURCE) continue;
                        TextureAtlasSprite sprite = models.getParticleMaterial(state).sprite();
                        int a = pack(sprite.getU0(), sprite.getV0()), b = pack(sprite.getU1(), sprite.getV1());
                        GlowSprite gs = new GlowSprite(a & 0xFFFF, a >>> 16, b & 0xFFFF, b >>> 16, state);
                        boolean dup = false;
                        for (GlowSprite o : list) dup |= o.u0 == gs.u0 && o.v0 == gs.v0;
                        if (!dup) list.add(gs);
                    }
                }
            }
        } catch (RuntimeException e) {
            RTBridge.LOGGER.warn("[RTBridge] Ray tracing: no light-source sprites for Physics Mod objects: {}", e.toString());
        }
        glowSprites = list;
        glowSpritesFor = models;
        meshGlows.clear();
        return list;
    }

    /** The block whose light a held item gives (null: none). */
    private static BlockState lightState(ItemStack stack) {
        Item item = stack.getItem();
        if (item == Items.LAVA_BUCKET) return Blocks.LAVA.defaultBlockState();
        if (item instanceof BlockItem bi) {
            BlockState state = bi.getBlock().defaultBlockState();
            if (state.getLightEmission() > 0) return state;
        }
        return null;
    }

    private static Look look(BlockState state) {
        Minecraft mc = Minecraft.getInstance();
        BlockStateModelSet models = mc.getModelManager().getBlockStateModelSet();
        if (models != looksFor) { // resources reloaded: the sprites moved
            looks.clear();
            looksFor = models;
        }
        Look cached = looks.get(state);
        if (cached != null || looks.containsKey(state)) return cached;
        Look look = null;
        try {
            Object2IntMap<BlockState> ids = WorldRenderingSettings.INSTANCE.getBlockStateIds();
            int id = ids != null && ids.containsKey(state) ? ids.getInt(state) : -1;
            int material = PackMaterials.voxelMaterial(id);
            int kind = 0;
            if (RtEmitters.emits(material)) kind = 1;
            else if (material != PackMaterials.GLOW_SOURCE) id = 50; // not a pack light: a torch's colour
            TextureAtlasSprite sprite = models.getParticleMaterial(state).sprite();
            int uvMin = pack(sprite.getU0(), sprite.getV0()), uvMax = pack(sprite.getU1(), sprite.getV1());
            int mid = pack((sprite.getU0() + sprite.getU1()) * 0.5f, (sprite.getV0() + sprite.getV1()) * 0.5f);
            look = new Look(kind, material, id, uvMin, uvMax, mid);
        } catch (RuntimeException e) {
            RTBridge.LOGGER.warn("[RTBridge] Ray tracing: no held light look for {}: {}", state, e.toString());
        }
        looks.put(state, look);
        return look;
    }

    private static int pack(float u, float v) {
        return Math.clamp(Math.round(u * 32768f), 0, 0x7FFF) | Math.clamp(Math.round(v * 32768f), 0, 0x7FFF) << 16;
    }
}
