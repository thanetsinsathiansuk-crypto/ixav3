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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkHooks;
import org.joml.Vector3f;

import java.util.UUID;

/** The thrown lance. The entity stays at the launch point; the lance position is derived from its age. */
public class ThrownLance extends Entity {
    public static final double SPEED = 20, RANGE = 400;
    public static final int RADIUS = 75; // 150 blocks wide
    public static final int BOOM_TICKS = 30, RETURN_TICKS = 16;

    private static final EntityDataAccessor<Integer> OWNER = SynchedEntityData.defineId(ThrownLance.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Integer> IMPACT = SynchedEntityData.defineId(ThrownLance.class, EntityDataSerializers.INT);
    private static final EntityDataAccessor<Vector3f> POS = SynchedEntityData.defineId(ThrownLance.class, EntityDataSerializers.VECTOR3);
    private static final EntityDataAccessor<Vector3f> DIR = SynchedEntityData.defineId(ThrownLance.class, EntityDataSerializers.VECTOR3);
    private static final EntityDataAccessor<Boolean> MISSED = SynchedEntityData.defineId(ThrownLance.class, EntityDataSerializers.BOOLEAN);
    private static final int MAX_CHASE = 200;

    private UUID ownerId, targetId;
    private Vec3 lastSeen;
    private boolean hitsBlock;
    private double maxDistance, travelled;
    /** Client side interpolation of the offset from the launch point. */
    private Vector3f previous = new Vector3f(), shown = new Vector3f();

    public ThrownLance(EntityType<? extends ThrownLance> type, Level level) {
        super(type, level);
        noPhysics = true;
        noCulling = true;
    }

    static void spawn(ServerLevel level, ServerPlayer p, LivingEntity target) {
        ThrownLance t = new ThrownLance(IxaMod.THROWN.get(), level);
        Vec3 start = p.getEyePosition(), look = p.getLookAngle();
        HitResult block = level.clip(new ClipContext(start, start.add(look.scale(RANGE)),
                ClipContext.Block.COLLIDER, ClipContext.Fluid.ANY, p));
        t.setPos(start);
        t.ownerId = p.getUUID();
        if (target != null) {
            t.targetId = target.getUUID();
            t.lastSeen = target.getBoundingBox().getCenter();
        }
        t.hitsBlock = block.getType() != HitResult.Type.MISS;
        t.maxDistance = block.getLocation().distanceTo(start);
        t.entityData.set(OWNER, p.getId());
        t.entityData.set(DIR, look.toVector3f());
        p.getMainHandItem().getOrCreateTag().putLong(IxaItem.BACK_AT, level.getGameTime() + 300);
        level.addFreshEntity(t);
    }

    @Override
    protected void defineSynchedData() {
        entityData.define(OWNER, 0);
        entityData.define(IMPACT, -1000);
        entityData.define(POS, new Vector3f());
        entityData.define(MISSED, false);
        entityData.define(DIR, new Vector3f(0, 0, 1));
    }

    public int ownerEntityId() { return entityData.get(OWNER); }
    /** Age at which the lance hit, or -1000 while still flying. */
    public int impactAge() { return entityData.get(IMPACT); }
    public Vector3f offset() { return new Vector3f(entityData.get(POS)); }
    public Vector3f offset(float partial) { return new Vector3f(previous).lerp(shown, partial); }
    public boolean missed() { return entityData.get(MISSED); }
    public Vector3f dir() { return new Vector3f(entityData.get(DIR)); }

    @Override
    public void tick() {
        if (!(level() instanceof ServerLevel level)) {
            previous = shown;
            shown = offset();
            return;
        }
        ServerPlayer p = level.getServer().getPlayerList().getPlayer(ownerId);
        if (p == null || p.level() != level || !p.isAlive()) {
            discard();
            return;
        }
        if (impactAge() == -1000) {
            if (targetId != null) chase(level, p);
            else fly(level, p);
        } else if (tickCount >= impactAge() + BOOM_TICKS + RETURN_TICKS) {
            setBackAt(p, 0);
            level.playSound(null, p.getX(), p.getY(), p.getZ(), SoundEvents.TRIDENT_RETURN, SoundSource.PLAYERS, 3.0F, 0.8F);
            discard();
        }
    }

    private Vec3 here() {
        return position().add(new Vec3(offset()));
    }

    @Override
    public void moveTo(Vec3 point) {
        entityData.set(POS, point.subtract(position()).toVector3f());
    }

    /** Locked on: steer at the target every tick, passing through walls, until it connects. */
    private void chase(ServerLevel level, ServerPlayer p) {
        if (level.getEntity(targetId) instanceof LivingEntity t && t.isAlive()) lastSeen = t.getBoundingBox().getCenter();
        Vec3 from = here(), to = lastSeen.subtract(from);
        entityData.set(DIR, to.normalize().toVector3f());
        if (to.length() <= SPEED || tickCount >= MAX_CHASE) {
            Vec3 at = to.length() <= SPEED ? lastSeen : from;
            moveTo(at);
            explode(level, p, at);
            return;
        }
        Vec3 next = from.add(to.normalize().scale(SPEED));
        moveTo(next);
        particle(level, ParticleTypes.SOUL_FIRE_FLAME, next, 20, 0.8);
    }

    private void fly(ServerLevel level, ServerPlayer p) {
        Vec3 d = new Vec3(dir());
        Vec3 a = here();
        travelled = Math.min(travelled + SPEED, maxDistance);
        Vec3 b = position().add(d.scale(travelled));
        Vec3 hit = null;
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, new AABB(a, b).inflate(2))) {
            if (e == p || !e.isAlive() || e.isSpectator()) continue;
            AABB box = e.getBoundingBox().inflate(1);
            Vec3 at = box.contains(a) ? a : box.clip(a, b).orElse(null);
            if (at != null && (hit == null || at.distanceToSqr(a) < hit.distanceToSqr(a))) hit = at;
        }
        moveTo(hit != null ? hit : b);
        particle(level, ParticleTypes.SOUL_FIRE_FLAME, b, 20, 0.8);
        if (hit != null) {
            explode(level, p, hit);
        } else if (travelled >= maxDistance) {
            if (hitsBlock) explode(level, p, b);
            else { // nothing within range: come straight back
                entityData.set(MISSED, true);
                entityData.set(IMPACT, tickCount - BOOM_TICKS);
                setBackAt(p, level.getGameTime() + RETURN_TICKS);
            }
        }
    }

    private void explode(ServerLevel level, ServerPlayer p, Vec3 at) {
        entityData.set(IMPACT, tickCount);
        setBackAt(p, level.getGameTime() + BOOM_TICKS + RETURN_TICKS);
        BlockBreaker.crater(level, at, RADIUS, p.position());
        for (LivingEntity e : level.getEntitiesOfClass(LivingEntity.class, new AABB(at, at).inflate(RADIUS))) {
            if (e == p || e.distanceToSqr(at) > RADIUS * RADIUS) continue;
            e.invulnerableTime = 0;
            e.hurt(level.damageSources().playerAttack(p), 2000F);
        }
        particle(level, ParticleTypes.EXPLOSION_EMITTER, at, 120, 25);
        particle(level, ParticleTypes.FLAME, at, 1500, 20);
        particle(level, ParticleTypes.SOUL_FIRE_FLAME, at, 1000, 30);
        particle(level, ParticleTypes.LARGE_SMOKE, at, 800, 35);
        particle(level, new DustParticleOptions(new Vector3f(0.8F, 0F, 0.1F), 4F), at, 1500, 40);
        particle(level, ParticleTypes.SONIC_BOOM, at, 30, 20);
        for (int i = 0; i < 12; i++) {
            LightningBolt bolt = EntityType.LIGHTNING_BOLT.create(level);
            if (bolt == null) continue;
            double angle = Math.PI * 2 * i / 12, r = 20 + (i % 3) * 20;
            bolt.moveTo(at.x + Math.cos(angle) * r, at.y, at.z + Math.sin(angle) * r);
            bolt.setVisualOnly(true);
            level.addFreshEntity(bolt);
        }
        level.playSound(null, at.x, at.y, at.z, SoundEvents.GENERIC_EXPLODE, SoundSource.PLAYERS, 30F, 0.5F);
        level.playSound(null, at.x, at.y, at.z, SoundEvents.LIGHTNING_BOLT_THUNDER, SoundSource.PLAYERS, 30F, 0.6F);
        level.playSound(null, at.x, at.y, at.z, SoundEvents.WARDEN_SONIC_BOOM, SoundSource.PLAYERS, 30F, 0.5F);
    }

    private static void setBackAt(ServerPlayer p, long time) {
        for (int i = 0; i < p.getInventory().getContainerSize(); i++) {
            ItemStack s = p.getInventory().getItem(i);
            if (s.is(IxaMod.LANCE.get()) && s.hasTag() && s.getTag().contains(IxaItem.BACK_AT))
                s.getTag().putLong(IxaItem.BACK_AT, time);
        }
    }

    private static void particle(ServerLevel level, ParticleOptions type, Vec3 at, int count, double spread) {
        for (ServerPlayer p : level.players())
            level.sendParticles(p, type, true, at.x, at.y, at.z, count, spread, spread, spread, 0.3);
    }

    @Override protected void readAdditionalSaveData(CompoundTag tag) {}
    @Override protected void addAdditionalSaveData(CompoundTag tag) {}
    @Override public boolean shouldRenderAtSqrDistance(double distance) { return true; }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }
}
