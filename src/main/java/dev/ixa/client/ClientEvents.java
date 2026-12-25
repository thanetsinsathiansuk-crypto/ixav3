package dev.ixa.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.ixa.IxaMod;
import dev.ixa.Net;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.world.InteractionHand;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.client.event.RegisterGuiOverlaysEvent;
import net.minecraftforge.client.event.RegisterKeyMappingsEvent;
import net.minecraftforge.client.event.EntityRenderersEvent;
import net.minecraftforge.client.event.RenderHandEvent;
import net.minecraftforge.client.event.ViewportEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.lwjgl.glfw.GLFW;

@Mod.EventBusSubscriber(modid = IxaMod.ID, value = Dist.CLIENT)
public class ClientEvents {
    private static final KeyMapping BARRAGE = key("barrage", GLFW.GLFW_KEY_V);
    private static final KeyMapping EXECUTE = key("execute", GLFW.GLFW_KEY_C);
    private static int barrageLeft, executeLeft;
    private static boolean attackHeld, aiming;
    private static int shake, flash, relockDelay;
    private static int lockId = -1;
    private static double zoomedFov = 14;
    private static final double ACQUIRE_DEGREES = 2.5, BREAK_DEGREES = 6;

    private static KeyMapping key(String name, int code) {
        return new KeyMapping("key.ixalance." + name, InputConstants.Type.KEYSYM, code, "key.categories.ixalance");
    }

    public static void setCooldowns(int barrage, int execute) {
        barrageLeft = barrage;
        executeLeft = execute;
    }

    private static boolean holding() {
        var p = Minecraft.getInstance().player;
        return p != null && p.getMainHandItem().is(IxaMod.LANCE.get());
    }

    @SubscribeEvent
    public static void onAttack(InputEvent.InteractionKeyMappingTriggered event) {
        if (!event.isAttack() || !holding()) return;
        event.setCanceled(true);
        event.setSwingHand(false);
        if (attackHeld) return; // one spike per click
        attackHeld = true;
        Minecraft.getInstance().player.swing(InteractionHand.MAIN_HAND);
        Net.CHANNEL.sendToServer(new Net.Cast(0, -1));
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        Minecraft mc = Minecraft.getInstance();
        if (!mc.options.keyAttack.isDown()) attackHeld = false;
        if (mc.player == null) {
            barrageLeft = executeLeft = 0;
            return;
        }
        if (mc.isPaused()) return;
        if (barrageLeft > 0) barrageLeft--;
        if (executeLeft > 0) executeLeft--;
        while (BARRAGE.consumeClick()) { /* V is handled as hold to aim, release to throw */ }
        boolean wants = BARRAGE.isDown() && holding() && barrageLeft == 0 && mc.screen == null;
        if (aiming && !wants && !BARRAGE.isDown() && holding() && mc.screen == null)
            Net.CHANNEL.sendToServer(new Net.Cast(1, lockId));
        aiming = wants;
        if (aiming) updateLock(mc);
        else lockId = -1;
        if (shake > 0) shake--;
        if (flash > 0) flash--;
        for (var e : mc.level.entitiesForRendering()) {
            if (e instanceof dev.ixa.SpikeEntity s && s.boomAge() != -1000) {
                int since = s.tickCount - s.boomAge();
                if (since >= 0 && since <= 1) shake = Math.max(shake, 12);
            }
            if (!(e instanceof dev.ixa.ThrownLance t) || t.impactAge() == -1000 || t.missed()) continue;
            int since = t.tickCount - t.impactAge();
            if (since >= 0 && since <= 2) {
                shake = 30;
                flash = 8;
            }
        }
        while (EXECUTE.consumeClick()) if (holding()) Net.CHANNEL.sendToServer(new Net.Cast(2, -1));
    }

    private static double angleTo(net.minecraft.client.player.LocalPlayer p, net.minecraft.world.entity.Entity e) {
        var to = e.getBoundingBox().getCenter().subtract(p.getEyePosition()).normalize();
        return Math.toDegrees(Math.acos(net.minecraft.util.Mth.clamp(to.dot(p.getLookAngle()), -1, 1)));
    }

    private static boolean visible(net.minecraft.client.player.LocalPlayer p, net.minecraft.world.entity.Entity e) {
        return p.level().clip(new net.minecraft.world.level.ClipContext(p.getEyePosition(), e.getBoundingBox().getCenter(),
                net.minecraft.world.level.ClipContext.Block.VISUAL, net.minecraft.world.level.ClipContext.Fluid.NONE, p))
                .getType() == net.minecraft.world.phys.HitResult.Type.MISS;
    }

    /** Acquires a mob near the crosshair, gently holds the view on it, and lets go if the player turns away. */
    private static void updateLock(Minecraft mc) {
        var p = mc.player;
        if (relockDelay > 0) relockDelay--;
        if (lockId >= 0) {
            var t = mc.level.getEntity(lockId);
            if (t == null || !t.isAlive()) {
                lockId = -1;
            } else if (angleTo(p, t) > BREAK_DEGREES) {
                lockId = -1;
                relockDelay = 15;
            } else {
                var to = t.getBoundingBox().getCenter().subtract(p.getEyePosition());
                float yaw = (float) Math.toDegrees(Math.atan2(-to.x, to.z));
                float pitch = (float) -Math.toDegrees(Math.atan2(to.y, to.horizontalDistance()));
                p.setYRot(p.getYRot() + net.minecraft.util.Mth.wrapDegrees(yaw - p.getYRot()) * 0.3F);
                p.setXRot(p.getXRot() + (pitch - p.getXRot()) * 0.3F);
            }
            return;
        }
        if (relockDelay > 0) return;
        double best = ACQUIRE_DEGREES;
        for (var e : mc.level.entitiesForRendering()) {
            if (e == p || !(e instanceof net.minecraft.world.entity.LivingEntity) || !e.isAlive()
                    || e instanceof net.minecraft.world.entity.decoration.ArmorStand || e.isSpectator()) continue;
            double a = angleTo(p, e);
            if (a < best && p.distanceTo(e) <= 400 && visible(p, e)) {
                best = a;
                lockId = e.getId();
            }
        }
    }

    /** Projects the locked mob onto the screen and draws a target frame around it. */
    private static void lockBox(net.minecraft.client.gui.GuiGraphics g, net.minecraft.client.gui.Font font,
                                int w, int h, float partial) {
        Minecraft mc = Minecraft.getInstance();
        net.minecraft.world.entity.Entity t = lockId < 0 ? null : mc.level.getEntity(lockId);
        if (t == null) return;
        var cam = mc.gameRenderer.getMainCamera();
        var rel = t.getPosition(partial).add(0, t.getBbHeight() / 2, 0).subtract(cam.getPosition()).toVector3f();
        float z = rel.dot(cam.getLookVector());
        if (z <= 0.1F) return;
        double scale = h / 2.0 / Math.tan(Math.toRadians(zoomedFov) / 2) / z;
        int x = (int) (w / 2.0 - rel.dot(cam.getLeftVector()) * scale);
        int y = (int) (h / 2.0 - rel.dot(cam.getUpVector()) * scale);
        int s = (int) Math.max(10, Math.min(h * 0.4, Math.max(t.getBbHeight(), t.getBbWidth()) * scale * 0.7));
        int c = 0xFFFF2030, k = s / 2;
        for (int sx : new int[]{-1, 1}) {
            for (int sy : new int[]{-1, 1}) {
                int cx = x + sx * s, cy = y + sy * s;
                g.fill(Math.min(cx, cx - sx * k), cy - 1, Math.max(cx, cx - sx * k), cy + 1, c);
                g.fill(cx - 1, Math.min(cy, cy - sy * k), cx + 1, Math.max(cy, cy - sy * k), c);
            }
        }
        g.drawString(font, "LOCKED", x - font.width("LOCKED") / 2, y - s - 12, c);
    }

    @SubscribeEvent
    public static void zoom(ViewportEvent.ComputeFov event) {
        if (aiming) {
            zoomedFov = event.getFOV() * 0.2;
            event.setFOV(zoomedFov);
        }
    }

    @SubscribeEvent
    public static void hand(RenderHandEvent event) {
        if (aiming) event.setCanceled(true);
    }

    @SubscribeEvent
    public static void camera(ViewportEvent.ComputeCameraAngles event) {
        if (shake <= 0) return;
        double time = System.nanoTime() / 1.0E7;
        float power = shake / 30F * 3F;
        event.setRoll(event.getRoll() + (float) Math.sin(time) * power);
        event.setPitch(event.getPitch() + (float) Math.cos(time * 1.3) * power);
    }

    private static void scope(net.minecraft.client.gui.GuiGraphics g, net.minecraft.client.gui.Font font, int w, int h) {
        int cx = w / 2, cy = h / 2, r = h * 45 / 100;
        for (int y = 0; y < h; y++) {
            int dy = y - cy;
            int half = Math.abs(dy) < r ? (int) Math.sqrt(r * r - dy * dy) : 0;
            g.fill(0, y, cx - half, y + 1, 0xFF000000);
            g.fill(cx + half, y, w, y + 1, 0xFF000000);
        }
        g.fill(cx - r, cy, cx - 4, cy + 1, 0xFFB0081C);
        g.fill(cx + 4, cy, cx + r, cy + 1, 0xFFB0081C);
        g.fill(cx, cy - r, cx + 1, cy - 4, 0xFFB0081C);
        g.fill(cx, cy + 4, cx + 1, cy + r, 0xFFB0081C);
        g.fill(cx, cy, cx + 1, cy + 1, 0xFFFF0000);
        var player = Minecraft.getInstance().player;
        var hit = player.pick(400, 1F, false);
        String text = hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS
                ? "---" : (int) hit.getLocation().distanceTo(player.getEyePosition()) + " m";
        g.drawString(font, text, cx + 8, cy + 8, 0xFF5555);
    }

    @Mod.EventBusSubscriber(modid = IxaMod.ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static class Setup {
        @SubscribeEvent
        public static void renderers(EntityRenderersEvent.RegisterRenderers e) {
            e.registerEntityRenderer(IxaMod.SPIKE.get(), SpikeRenderer::new);
            e.registerEntityRenderer(IxaMod.THROWN.get(), ThrownRenderer::new);
        }

        @SubscribeEvent
        public static void keys(RegisterKeyMappingsEvent e) {
            e.register(BARRAGE);
            e.register(EXECUTE);
        }

        @SubscribeEvent
        public static void hud(RegisterGuiOverlaysEvent e) {
            e.registerAboveAll("scope", (gui, g, partial, w, h) -> {
                if (aiming) {
                    scope(g, gui.getFont(), w, h);
                    lockBox(g, gui.getFont(), w, h, partial);
                }
                if (flash > 0) g.fill(0, 0, w, h, (flash * 25) << 24 | 0xFFE0E0);
            });
            e.registerAboveAll("cooldowns", (gui, g, partial, w, h) -> {
                if (!holding()) return;
                g.drawString(gui.getFont(), label("V", barrageLeft), w / 2 + 100, h - 32, 0xFFFFFF);
                g.drawString(gui.getFont(), label("C", executeLeft), w / 2 + 100, h - 20, 0xFFFFFF);
            });
        }

        private static String label(String key, int ticks) {
            return key + ": " + (ticks > 0 ? (ticks + 19) / 20 + "s" : "READY");
        }
    }
}
