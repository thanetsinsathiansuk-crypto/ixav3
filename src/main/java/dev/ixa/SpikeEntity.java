package dev.ixa;

import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;
import org.joml.Vector3f;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** One spike. The entity stays at its anchor; only the tip distance along DIR changes. */
public class SpikeEntity extends Entity {
    public static final int STAB = 0, PORTAL = 2;
    public static final double PORTAL_SPEED = 10;

    private static final EntityDataAccessor<Integer> MODE = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> DELAY = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> LIFE = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Float> WIDTH = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Float> LENGTH = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Float> MAX_TIP = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Vector3f> DIR = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.VECTOR3);

    private static final EntityDataAccessor<Integer> BOOM_AGE = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Float> BOOM_DIST = SynchedEntityData.defineId(SpikeEntity.class, EntityDataSerializers.FLOAT);
    public static final int BOOM_TICKS = 24, BOOM_RADIUS = 22;

    private UUID owner, target;
    private Vec3 lastSeen;
    private Vec3 safeSpot = Vec3.ZERO;
    private double carved;
    private final Set<UUID> hit = new HashSet<>();

    public SpikeEntity(EntityType<? extends SpikeEntity> type, Level level) {
        super(type, level);
        noPhysics = true;
        noCulling = true;
    }

    static void spawn(ServerLevel level, ServerPlayer owner, int mode, Vec3 anchor, Vec3 dir,
                      float width, float length, int delay, int life, LivingEntity target, double maxTip) {
        SpikeEntity s = new SpikeEntity(IxaMod.SPIKE.get(), level);
        s.setPos(anchor);
        s.owner = owner.getUUID();
        s.safeSpot = owner.position();
        s.target = target == null ? null : target.getUUID();
        s.lastSeen = target == null ? null : target.getBoundingBox().getCenter();
        s.entityData.set(MODE, mode);
        s.entityData.set(DELAY, delay);
        s.entityData.set(LIFE, life);
        s.entityData.set(WIDTH, width);
        s.entityData.set(LENGTH, length);
        s.entityData.set(MAX_TIP, (float) maxTip);
        s.entityData.set(DIR, dir.toVector3f());
        level.addFreshEntity(s);
    }

    @Override
    protected void defineSynchedData() {
        entityData.define(MODE, 0);
        entityData.define(BOOM_AGE, -1000);
        entityData.define(BOOM_DIST, 0F);
        entityData.define(DELAY, 0);
        entityData.define(LIFE, 40);
        entityData.define(WIDTH, 20F);
        entityData.define(LENGTH, 120F);
        entityData.define(MAX_TIP, 0F);
        entityData.define(DIR, new Vector3f(0, 1, 0));
    }

    public int mode() { return entityData.get(MODE); }
    public int delay() { return entityData.get(DELAY); }
    public int life() { return entityData.get(LIFE); }
    public float width() { return entityData.get(WIDTH); }
    public float length() { return entityData.get(LENGTH); }
    public int boomAge() { return entityData.get(BOOM_AGE); }
    public float boomDistance() { return entityData.get(BOOM_DIST); }
    public Vector3f dir() { return new Vector3f(entityData.get(DIR)); }

    /** Distance of the tip from the anchor at this age (ticks since spawn). */
    public double tipAt(float age) {
        float t = age - delay();
        if (t <= 0) return 0;
        if (mode() == STAB) {
            double max = entityData.get(MAX_TIP);
            if (age >= 26) { // pull back into the portal
                float back = Mth.clamp((age - 26) / 10F, 0, 1);
                return max * (1 - back * back);
            }
            return max * easeOut(Mth.clamp((t - 4) / 7F, 0, 1));
        }
        return Math.min(entityData.get(MAX_TIP), t * PORTAL_SPEED);
    }

    private static float easeOut(float x) {
        return 1 - (1 - x) * (1 - x) * (1 - x);
    }

    @Override
    public void tick() {
        // no super.tick(): anchors below the world must not be removed
        if (!(level() instanceof ServerLevel level)) return;
        if (tickCount >= life()) {
            discard();
            return;
        }
        if (target != null) {
            if (level.getEntity(target) instanceof LivingEntity t && t.isAlive()) lastSeen = t.getBoundingBox().getCenter();
            Vec3 to = lastSeen.subtract(position());
            if (boomAge() == -1000) {
                entityData.set(DIR, to.normalize().toVector3f());
                if (tipAt(tickCount) >= to.length()) boom(level, to.length()); // one blast per spike
            }
        }
        if (mode() == PORTAL && tickCount == life() - 10) burst(level);

        if (tickCount <= delay()) return;

        double tip = tipAt(tickCount);
        if (tip <= carved) return;
        Vec3 d = new Vec3(dir());
        Vec3 from = position().add(d.scale(carved));
        Vec3 to = position().add(d.scale(tip));
        double radius = width() / 2;
        BlockBreaker.add(level, from, to, radius, safeSpot);
        damage(level, from, to, radius);
        particles(level, ParticleTypes.EXPLOSION_EMITTER, to, 1, radius / 3);
        particles(level, ParticleTypes.LARGE_SMOKE, to, 30, radius / 2);
        if (tickCount % 4 == 0) Abilities.sound(level, to, 0.7F);
        carved = tip;
    }

    private void damage(ServerLevel level, Vec3 from, Vec3 to, double radius) {
        ServerPlayer p = owner == null ? null : level.getServer().getPlayerList().getPlayer(owner);
        if (p == null) return;
        float amount = mode() == PORTAL ? 100F : 150F;
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, new AABB(from, to).inflate(radius + 4))) {
            if (e == p || !e.isAlive() || hit.contains(e.getUUID())) continue;
            Vec3 c = e.getBoundingBox().getCenter();
            double reach = radius + e.getBbWidth() / 2;
            if (BlockBreaker.distSqr(c.x, c.y, c.z, from, to) > reach * reach) continue;
            hit.add(e.getUUID());
            e.invulnerableTime = 0; // let every spike land
            e.hurt(level.damageSources().playerAttack(p), amount);
        }
    }

    private void boom(ServerLevel level, double distance) {
        entityData.set(BOOM_AGE, tickCount);
        entityData.set(BOOM_DIST, (float) distance);
        Vec3 at = position().add(new Vec3(dir()).scale(distance));
        BlockBreaker.crater(level, at, BOOM_RADIUS, safeSpot);
        ServerPlayer p = owner == null ? null : level.getServer().getPlayerList().getPlayer(owner);
        if (p != null) {
            for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, new AABB(at, at).inflate(BOOM_RADIUS))) {
                if (e == p || e.distanceToSqr(at) > BOOM_RADIUS * BOOM_RADIUS) continue;
                e.invulnerableTime = 0;
                e.hurt(level.damageSources().playerAttack(p), 80F);
            }
        }
        particles(level, ParticleTypes.EXPLOSION_EMITTER, at, 8, 8);
        particles(level, ParticleTypes.SOUL_FIRE_FLAME, at, 120, 6);
        particles(level, ParticleTypes.FLAME, at, 150, 6);
        particles(level, new DustParticleOptions(new Vector3f(0.8F, 0F, 0.1F), 4F), at, 150, 10);
        particles(level, ParticleTypes.SONIC_BOOM, at, 3, 3);
        level.playSound(null, at.x, at.y, at.z, SoundEvents.GENERIC_EXPLODE, SoundSource.PLAYERS, 12F, 0.6F);
        level.playSound(null, at.x, at.y, at.z, SoundEvents.LIGHTNING_BOLT_THUNDER, SoundSource.PLAYERS, 8F, 1.2F);
    }

    private void burst(ServerLevel level) {
        Vec3 d = new Vec3(dir());
        for (int i = 0; i < 8; i++) {
            Vec3 at = position().add(d.scale(tipAt(tickCount) - i * length() / 10));
            particles(level, ParticleTypes.LARGE_SMOKE, at, 15, 5);
            particles(level, new DustParticleOptions(new Vector3f(0.6F, 0F, 0.05F), 4F), at, 20, 6);
        }
    }

    private static void particles(ServerLevel level, ParticleOptions type, Vec3 at, int count, double spread) {
        for (ServerPlayer p : level.players())
            level.sendParticles(p, type, true, at.x, at.y, at.z, count, spread, spread, spread, 0.05);
    }

    @Override protected void readAdditionalSaveData(CompoundTag tag) {}
    @Override protected void addAdditionalSaveData(CompoundTag tag) {}
    @Override public boolean shouldRenderAtSqrDistance(double distance) { return true; }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }
}
