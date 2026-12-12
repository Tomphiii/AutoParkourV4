package cz.autoparkour.parkour;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.phys.Vec3;

/**
 * Zero-Allocation vanilla fyzikální engine pro Minecraft 26.3.
 * Pracuje výhradně nad LocalWorldCache a recyklovatelným SimCursor -> 0 alokací v cyklu!
 * Podporuje přesné vanilla pořadí (jumpFromGround -> getInputVector -> maybeBackOffFromEdge -> move -> drag),
 * 45° air-strafe normalizaci, lektvary (Speed/Slowness/Jump Boost), led, slime i soul sand.
 */
public final class PhysicsEngine {

    private static final double GRAVITY = 0.08;
    private static final double VERTICAL_DRAG = 0.98;
    private static final double AIR_DRAG = 0.91;
    private static final double BASE_JUMP_VY = 0.42;
    private static final double SPRINT_JUMP_BOOST = 0.20;
    private static final double BASE_WALK_SPEED = 0.10;
    private static final double SPRINT_MULT = 1.30;
    private static final double INPUT_SCALE = 0.98;
    private static final double AIR_ACCEL_WALK = 0.02;
    private static final double AIR_ACCEL_SPRINT = 0.026;

    private PhysicsEngine() {}

    /**
     * Recyklovatelný stav tělesa pro zero-allocation simulace.
     */
    public static final class SimCursor {
        public double x, y, z;
        public double vx, vy, vz;
        public boolean onGround;
        public boolean hitCeiling;
        public boolean hitWall;
        public boolean landedThisTick;

        public void setFromPlayer(LocalPlayer player) {
            this.x = player.getX();
            this.y = player.getY();
            this.z = player.getZ();
            Vec3 v = player.getDeltaMovement();
            this.vx = v.x;
            this.vy = v.y;
            this.vz = v.z;
            this.onGround = player.onGround();
            this.hitCeiling = false;
            this.hitWall = false;
            this.landedThisTick = false;
        }

        public void setAtRest(double x, double y, double z) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.vx = 0.0;
            this.vy = 0.0;
            this.vz = 0.0;
            this.onGround = true;
            this.hitCeiling = false;
            this.hitWall = false;
            this.landedThisTick = false;
        }

        public void copyFrom(SimCursor other) {
            this.x = other.x;
            this.y = other.y;
            this.z = other.z;
            this.vx = other.vx;
            this.vy = other.vy;
            this.vz = other.vz;
            this.onGround = other.onGround;
            this.hitCeiling = other.hitCeiling;
            this.hitWall = other.hitWall;
            this.landedThisTick = other.landedThisTick;
        }

        public double horizontalSpeed() {
            return Math.hypot(vx, vz);
        }
    }

    /**
     * Jednou za tick přečtené konstanty hráče (šířka, výška, lektvary, sprintovatelnost).
     */
    public static final class PlayerParams {
        public double halfW = 0.3;
        public double height = 1.8;
        public double speedMod = 1.0;
        public double jumpBoostExtra = 0.0;
        public boolean canSprint = true;

        public void capture(LocalPlayer player) {
            this.halfW = player.getBbWidth() * 0.5;
            this.height = player.getBbHeight();
            this.canSprint = player.getFoodData().getFoodLevel() > 6 || player.getAbilities().mayfly;

            double mult = 1.0;
            MobEffectInstance speed = player.getEffect(MobEffects.SPEED);
            if (speed != null) {
                mult *= 1.0 + 0.2 * (speed.getAmplifier() + 1);
            }
            MobEffectInstance slow = player.getEffect(MobEffects.SLOWNESS);
            if (slow != null) {
                mult *= Math.max(0.1, 1.0 - 0.15 * (slow.getAmplifier() + 1));
            }
            this.speedMod = mult;

            MobEffectInstance jb = player.getEffect(MobEffects.JUMP_BOOST);
            this.jumpBoostExtra = (jb != null) ? (0.1 * (jb.getAmplifier() + 1)) : 0.0;
        }
    }

    public static boolean canSprint(LocalPlayer player) {
        return player.getFoodData().getFoodLevel() > 6 || player.getAbilities().mayfly;
    }

    /**
     * Provede PŘESNĚ JEDEN tick vanilla fyziky in-place na objektu SimCursor (0 alokací!).
     */
    public static void stepInPlace(
            LocalWorldCache cache,
            PlayerParams params,
            SimCursor s,
            int forward,
            int strafe,
            boolean jump,
            boolean sprint,
            boolean sneak,
            float yawDeg
    ) {
        double x = s.x;
        double y = s.y;
        double z = s.z;
        double vx = s.vx;
        double vy = s.vy;
        double vz = s.vz;
        boolean wasOnGround = s.onGround;

        boolean sprintActive = sprint && forward > 0 && !sneak && params.canSprint;

        double yawRad = Math.toRadians(yawDeg);
        double sinYaw = Math.sin(yawRad);
        double cosYaw = Math.cos(yawRad);

        // 1. jumpFromGround() (probíhá při wasOnGround == true)
        if (jump && wasOnGround) {
            vy = BASE_JUMP_VY * cache.getJumpFactorAt(x, y, z) + params.jumpBoostExtra;
            if (sprintActive) {
                vx -= sinYaw * SPRINT_JUMP_BOOST;
                vz += cosYaw * SPRINT_JUMP_BOOST;
            }
        }

        // 2. Vanilla Entity#getInputVector (včetně přesné 45° strafe normalizace)
        float friction = wasOnGround ? cache.getFrictionBelow(x, y, z) : 0.6f;
        float speedFactor = wasOnGround ? cache.getSpeedFactorAt(x, y, z) : 1.0f;

        double sneakScale = sneak ? 0.3 : 1.0;
        double forwardImp = forward * sneakScale * INPUT_SCALE;
        double strafeImp = strafe * sneakScale * INPUT_SCALE;

        double sq = forwardImp * forwardImp + strafeImp * strafeImp;
        if (sq > 1.0) {
            double inv = 1.0 / Math.sqrt(sq);
            forwardImp *= inv;
            strafeImp *= inv;
        }

        double accel;
        if (wasOnGround) {
            double moveSpeed = BASE_WALK_SPEED * (sprintActive ? SPRINT_MULT : 1.0) * params.speedMod;
            double f3 = friction * friction * friction;
            accel = moveSpeed * (0.21600002 / Math.max(0.05, f3));
        } else {
            accel = (sprintActive ? AIR_ACCEL_SPRINT : AIR_ACCEL_WALK) * params.speedMod;
        }

        vx += (strafeImp * cosYaw - forwardImp * sinYaw) * accel;
        vz += (forwardImp * cosYaw + strafeImp * sinYaw) * accel;

        double hw = params.halfW;
        double h = params.height;

        // 2.5 Vanilla sneak edge protection (Entity#maybeBackOffFromEdge)
        if (sneak && wasOnGround && !jump && vy <= 0.0) {
            double step = 0.05;
            double dx = vx;
            double dz = vz;
            while (dx != 0.0 && cache.noCollision(x + dx - hw, y - 0.6, z - hw, x + dx + hw, y + h, z + hw)) {
                if (Math.abs(dx) < step) dx = 0.0;
                else dx -= Math.copySign(step, dx);
            }
            while (dz != 0.0 && cache.noCollision(x - hw, y - 0.6, z + dz - hw, x + hw, y + h, z + dz + hw)) {
                if (Math.abs(dz) < step) dz = 0.0;
                else dz -= Math.copySign(step, dz);
            }
            while (dx != 0.0 && dz != 0.0 && cache.noCollision(x + dx - hw, y - 0.6, z + dz - hw, x + dx + hw, y + h, z + dz + hw)) {
                if (Math.abs(dx) < step) dx = 0.0;
                else dx -= Math.copySign(step, dx);
                if (Math.abs(dz) < step) dz = 0.0;
                else dz -= Math.copySign(step, dz);
            }
            vx = dx;
            vz = dz;
        }

        // 3. Entity#move (osa Y, X, Z)
        boolean hitCeiling = false;
        boolean hitWall = false;
        boolean nowOnGround = false;

        if (Math.abs(vy) > 1e-7) {
            if (cache.noCollision(x - hw, y + vy, z - hw, x + hw, y + h + vy, z + hw)) {
                y += vy;
            } else if (vy > 0.0) {
                hitCeiling = true;
                double lo = 0.0, hi = vy;
                for (int i = 0; i < 6; i++) {
                    double mid = (lo + hi) * 0.5;
                    if (cache.noCollision(x - hw, y + mid, z - hw, x + hw, y + h + mid, z + hw)) lo = mid;
                    else hi = mid;
                }
                y += lo;
                vy = 0.0;
            } else {
                nowOnGround = true;
                double lo = 0.0, hi = -vy;
                for (int i = 0; i < 7; i++) {
                    double mid = (lo + hi) * 0.5;
                    if (cache.noCollision(x - hw, y - mid, z - hw, x + hw, y + h - mid, z + hw)) lo = mid;
                    else hi = mid;
                }
                y -= lo;
                vy = 0.0;
            }
        }

        if (Math.abs(vx) > 1e-7) {
            if (cache.noCollision(x + vx - hw, y, z - hw, x + vx + hw, y + h, z + hw)) {
                x += vx;
            } else {
                hitWall = true;
                double sign = Math.signum(vx);
                double lo = 0.0, hi = Math.abs(vx);
                for (int i = 0; i < 5; i++) {
                    double mid = (lo + hi) * 0.5;
                    if (cache.noCollision(x + sign * mid - hw, y, z - hw, x + sign * mid + hw, y + h, z + hw)) lo = mid;
                    else hi = mid;
                }
                x += sign * lo;
                vx = 0.0;
            }
        }

        if (Math.abs(vz) > 1e-7) {
            if (cache.noCollision(x - hw, y, z + vz - hw, x + hw, y + h, z + vz + hw)) {
                z += vz;
            } else {
                hitWall = true;
                double sign = Math.signum(vz);
                double lo = 0.0, hi = Math.abs(vz);
                for (int i = 0; i < 5; i++) {
                    double mid = (lo + hi) * 0.5;
                    if (cache.noCollision(x - hw, y, z + sign * mid - hw, x + hw, y + h, z + sign * mid + hw)) lo = mid;
                    else hi = mid;
                }
                z += sign * lo;
                vz = 0.0;
            }
        }

        if (!nowOnGround && vy <= 0.0) {
            nowOnGround = cache.isSupported(x, y, z, hw, h);
        }

        // 4. Drag na konci ticku (vanilla používá tření z počátku ticku)
        double drag = wasOnGround ? (friction * AIR_DRAG) : AIR_DRAG;
        vx *= drag * speedFactor;
        vz *= drag * speedFactor;

        if (!nowOnGround) {
            vy = (vy - GRAVITY) * VERTICAL_DRAG;
        } else {
            vy = 0.0;
        }

        s.x = x;
        s.y = y;
        s.z = z;
        s.vx = vx;
        s.vy = vy;
        s.vz = vz;
        s.onGround = nowOnGround;
        s.hitCeiling = hitCeiling;
        s.hitWall = hitWall;
        s.landedThisTick = !wasOnGround && nowOnGround;
    }

    public static float yawTo(double fromX, double fromZ, double toX, double toZ) {
        double dx = toX - fromX;
        double dz = toZ - fromZ;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f);
    }

    public static float yawTo(Vec3 from, Vec3 to) {
        return yawTo(from.x, from.z, to.x, to.z);
    }

    public static float pitchTo(double eyeX, double eyeY, double eyeZ, double tx, double ty, double tz) {
        double dx = tx - eyeX;
        double dy = ty - eyeY;
        double dz = tz - eyeZ;
        double horiz = Math.hypot(dx, dz);
        return (float) (-Mth.atan2(dy, Math.max(0.01, horiz)) * (180.0 / Math.PI));
    }

    public static float angleDelta(float currentDeg, float targetDeg) {
        return Mth.wrapDegrees(targetDeg - currentDeg);
    }
}
