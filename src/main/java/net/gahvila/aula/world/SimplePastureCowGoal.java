package net.gahvila.aula.world;

import net.kyori.adventure.sound.Sound;
import net.minestom.server.coordinate.Pos;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.EntityCreature;
import net.minestom.server.entity.Player;
import net.minestom.server.entity.ai.GoalSelector;
import net.minestom.server.instance.Instance;
import net.minestom.server.instance.block.Block;
import net.minestom.server.sound.SoundEvent;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Minimal, natural pasture AI for lobby cows.
 *
 * <p>Avoids Minestom's default A* {@code RandomStrollGoal} (which jumps over fences and ticks on a
 * fixed 2.5s cycle). Cows stay strictly on flat floor blocks with zero jumping, keep clearance from
 * fences and walls, idle for staggered random durations, smoothly turn their heads toward nearby
 * players or gentle random angles, and take short unhurried strolls inside their pen.</p>
 */
public final class SimplePastureCowGoal extends GoalSelector {

    private static final double WALK_SPEED_BPS = 1.75; // blocks/sec (calm vanilla cow stroll @ 4-tick cadence)
    private static final double MAX_HOME_RADIUS = 5.5;
    private static final double ACTIVE_PLAYER_RANGE_SQ = 48.0 * 48.0;
    private static final float MIN_WALK_VIEW_UPDATE_DEG = 12.0f;
    private static final float MIN_IDLE_VIEW_UPDATE_DEG = 5.0f;

    private final Pos homePos;
    private final int homeFloorY;

    private int stateTicksLeft;
    private boolean walking = false;
    private @Nullable Pos walkTarget;
    private int ticksUntilMoo;
    private int playerProximityCooldown = 0;
    private boolean playerNearby = false;
    private int walkVelocityTick = 0;

    public SimplePastureCowGoal(EntityCreature cow, Pos homePos) {
        super(cow);
        this.homePos = homePos;
        this.homeFloorY = homePos.blockY();
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        // Desync every cow on spawn so the herd never moves in synchronized waves
        this.stateTicksLeft = rng.nextInt(80, 320);
        this.ticksUntilMoo = rng.nextInt(140, 600);
    }

    @Override
    public boolean shouldStart() {
        return true;
    }

    @Override
    public void start() {
    }

    @Override
    public void tick(long time) {
        Instance instance = entityCreature.getInstance();
        if (instance == null || entityCreature.isRemoved()) {
            return;
        }

        // Sleep cow AI completely when no player is within 48 blocks of this pasture
        if (--playerProximityCooldown <= 0) {
            playerProximityCooldown = 40;
            playerNearby = hasNearbyPlayer(instance, homePos, ACTIVE_PLAYER_RANGE_SQ);
            if (!playerNearby && walking) {
                stopWalking(ThreadLocalRandom.current());
            }
        }
        if (!playerNearby) {
            return;
        }

        ThreadLocalRandom rng = ThreadLocalRandom.current();
        Pos pos = entityCreature.getPosition();

        // Gentle occasional ambient moo if a player is nearby
        if (!entityCreature.getEntityMeta().isSilent() && --ticksUntilMoo <= 0) {
            ticksUntilMoo = rng.nextInt(320, 760);
            for (Player viewer : instance.getPlayers()) {
                if (viewer.getPosition().distanceSquared(pos) <= 16.0 * 16.0) {
                    float pitch = 0.85f + rng.nextFloat() * 0.30f;
                    instance.playSound(
                            Sound.sound(SoundEvent.ENTITY_COW_AMBIENT, Sound.Source.NEUTRAL, 0.45f, pitch),
                            pos.x(), pos.y(), pos.z()
                    );
                    break;
                }
            }
        }

        if (walking && walkTarget != null) {
            tickWalking(instance, pos, rng);
        } else {
            tickIdle(instance, pos, rng);
        }
    }

    private void tickIdle(Instance instance, Pos pos, ThreadLocalRandom rng) {
        // Send a single target-yaw glance: vanilla clients smoothly interpolate head & body turns natively
        if (rng.nextInt(160) == 0) {
            Player nearest = findNearestPlayer(instance, pos, 5.5);
            float targetYaw;
            if (nearest != null && rng.nextDouble() < 0.65) {
                double dx = nearest.getPosition().x() - pos.x();
                double dz = nearest.getPosition().z() - pos.z();
                targetYaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
            } else {
                targetYaw = wrapDegrees(pos.yaw() + (float) rng.nextDouble(-65.0, 65.0));
            }
            if (Math.abs(wrapDegrees(targetYaw - pos.yaw())) >= MIN_IDLE_VIEW_UPDATE_DEG) {
                entityCreature.setView(targetYaw, 0f);
            }
        }

        if (--stateTicksLeft <= 0) {
            // ~55% chance to take a short calm stroll, ~45% chance to keep grazing/idling
            if (rng.nextDouble() < 0.55) {
                Pos target = pickSafeTarget(instance, pos, rng);
                if (target != null) {
                    this.walkTarget = target;
                    this.walking = true;
                    this.walkVelocityTick = 0;
                    this.stateTicksLeft = rng.nextInt(40, 85); // ~2.0-4.2s stroll
                    return;
                }
            }
            this.stateTicksLeft = rng.nextInt(120, 360); // 6-18s calm grazing pause
        }
    }

    private void tickWalking(Instance instance, Pos pos, ThreadLocalRandom rng) {
        Pos target = this.walkTarget;
        if (target == null || --stateTicksLeft <= 0) {
            stopWalking(rng);
            return;
        }

        double dx = target.x() - pos.x();
        double dz = target.z() - pos.z();
        double distSq = dx * dx + dz * dz;
        if (distSq <= 0.16) { // arrived within 0.4 blocks
            stopWalking(rng);
            return;
        }

        double dist = Math.sqrt(distSq);
        double dirX = dx / dist;
        double dirZ = dz / dist;

        // Abort immediately if the space ahead is blocked by a fence, wall, or drop-off
        double probeX = pos.x() + dirX * 0.62;
        double probeZ = pos.z() + dirZ * 0.62;
        if (!isStandableSpot(instance, probeX, homeFloorY, probeZ)) {
            stopWalking(rng);
            return;
        }

        // Refresh horizontal velocity every 4 ticks (5 Hz); update facing only when turning significantly
        if ((walkVelocityTick++ & 3) == 0) {
            float desiredYaw = (float) Math.toDegrees(Math.atan2(-dirX, dirZ));
            if (Math.abs(wrapDegrees(desiredYaw - pos.yaw())) >= MIN_WALK_VIEW_UPDATE_DEG) {
                entityCreature.setView(desiredYaw, 0f);
            }
            double curVy = entityCreature.getVelocity().y();
            double clampedVy = curVy > 0.0 ? 0.0 : curVy;
            entityCreature.setVelocity(new Vec(dirX * WALK_SPEED_BPS, clampedVy, dirZ * WALK_SPEED_BPS));
        }
    }

    private static boolean hasNearbyPlayer(Instance instance, Pos anchor, double maxDistSq) {
        int chunkRadius = Math.max(1, (int) Math.ceil(Math.sqrt(maxDistSq) / 16.0));
        final boolean[] found = {false};
        instance.getEntityTracker().nearbyEntitiesByChunkRange(
                anchor,
                chunkRadius,
                net.minestom.server.instance.EntityTracker.Target.PLAYERS,
                p -> {
                    if (!found[0] && p.getPosition().distanceSquared(anchor) <= maxDistSq) {
                        found[0] = true;
                    }
                }
        );
        return found[0];
    }

    private void stopWalking(ThreadLocalRandom rng) {
        this.walking = false;
        this.walkTarget = null;
        this.stateTicksLeft = rng.nextInt(120, 360); // 6-18s relaxed grazing pause
        Vec v = entityCreature.getVelocity();
        entityCreature.setVelocity(new Vec(0.0, v.y() > 0.0 ? 0.0 : v.y(), 0.0));
    }

    private @Nullable Pos pickSafeTarget(Instance instance, Pos from, ThreadLocalRandom rng) {
        for (int attempt = 0; attempt < 12; attempt++) {
            double angle = rng.nextDouble() * Math.PI * 2.0;
            double distance = 1.2 + rng.nextDouble() * 2.2;
            double tx = from.x() + Math.cos(angle) * distance;
            double tz = from.z() + Math.sin(angle) * distance;

            // Keep cows gently tethered within their home pasture area
            double homeDx = tx - homePos.x();
            double homeDz = tz - homePos.z();
            if ((homeDx * homeDx + homeDz * homeDz) > MAX_HOME_RADIUS * MAX_HOME_RADIUS) {
                continue;
            }

            if (isPathClear(instance, from.x(), from.z(), tx, tz, homeFloorY)) {
                return new Pos(tx, homeFloorY, tz);
            }
        }
        return null;
    }

    private static boolean isPathClear(Instance instance, double x0, double z0, double x1, double z1, int floorY) {
        double dx = x1 - x0;
        double dz = z1 - z0;
        double dist = Math.hypot(dx, dz);
        int steps = Math.max(2, (int) Math.ceil(dist / 0.4));
        for (int i = 1; i <= steps; i++) {
            double t = (double) i / steps;
            double sx = x0 + dx * t;
            double sz = z0 + dz * t;
            if (!isStandableSpot(instance, sx, floorY, sz)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks that a cow (width ~0.9 -> half-width 0.48) can stand at {@code (x, floorY, z)} without
     * touching any fence, wall, door, solid obstacle, or stepping off a ledge.
     */
    private static boolean isStandableSpot(Instance instance, double x, int floorY, double z) {
        // Check 4 corners of cow's footprint (0.46 radius keeps comfortable margin from fences)
        final double r = 0.46;
        return isBlockClear(instance, x - r, floorY, z - r)
                && isBlockClear(instance, x + r, floorY, z - r)
                && isBlockClear(instance, x - r, floorY, z + r)
                && isBlockClear(instance, x + r, floorY, z + r)
                && isSolidFloor(instance, (int) Math.floor(x), floorY - 1, (int) Math.floor(z));
    }

    private static boolean isBlockClear(Instance instance, double x, int y, double z) {
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) {
            return false;
        }
        Block feet = instance.getBlock(bx, y, bz);
        Block head = instance.getBlock(bx, y + 1, bz);
        return isPassable(feet) && isPassable(head);
    }

    private static boolean isPassable(Block block) {
        if (block.air()) {
            return true;
        }
        if (block.liquid()) {
            return false;
        }
        String key = block.key().value();
        // Explicitly treat all fences, walls, gates, doors, and solid blocks as impassable
        if (key.contains("fence") || key.contains("wall") || key.endsWith("_door") || key.endsWith("_trapdoor")) {
            return false;
        }
        return !block.solid();
    }

    private static boolean isSolidFloor(Instance instance, int bx, int by, int bz) {
        if (!instance.isChunkLoaded(bx >> 4, bz >> 4)) {
            return false;
        }
        Block below = instance.getBlock(bx, by, bz);
        if (below.air() || below.liquid()) {
            return false;
        }
        String key = below.key().value();
        if (key.contains("fence") || key.contains("wall")) {
            return false;
        }
        return below.solid();
    }

    private static @Nullable Player findNearestPlayer(Instance instance, Pos pos, double maxDist) {
        double bestSq = maxDist * maxDist;
        final double[] bestDist = {bestSq};
        final Player[] best = {null};
        int chunkRadius = Math.max(1, (int) Math.ceil(maxDist / 16.0));
        instance.getEntityTracker().nearbyEntitiesByChunkRange(
                pos,
                chunkRadius,
                net.minestom.server.instance.EntityTracker.Target.PLAYERS,
                p -> {
                    double dSq = p.getPosition().distanceSquared(pos);
                    if (dSq < bestDist[0]) {
                        bestDist[0] = dSq;
                        best[0] = p;
                    }
                }
        );
        return best[0];
    }

    private static float wrapDegrees(float deg) {
        float wrapped = deg % 360.0f;
        if (wrapped >= 180.0f) wrapped -= 360.0f;
        if (wrapped < -180.0f) wrapped += 360.0f;
        return wrapped;
    }

    @Override
    public boolean shouldEnd() {
        return false;
    }

    @Override
    public void end() {
        this.walking = false;
        this.walkTarget = null;
    }
}
