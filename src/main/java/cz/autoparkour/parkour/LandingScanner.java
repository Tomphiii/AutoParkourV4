package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;

/**
 * 3D PlatformGraph & FIFO Chain Scanner (v4):
 *
 * Řeší přesně bug z mapy se 2 generovanými bloky dopředu (Current -> N+1 -> N+2):
 * 1. Pokud existuje více nenavštívených nově vygenerovaných bloků, STARŠÍ z nich (nižší spawnSeq)
 *    je VŽDY blok N+1 a má absolutní přednost před novějším blokem N+2 (žádné přeskakování a otáčení o 180°!).
 * 2. Na prvním skoku (před vygenerováním prvního nového bloku) nasadí Chain Graph Ordering:
 *    pokud blok A leží blíže než B a z A jde skočit na B, B dostane penalizaci -600 (N+2), takže se vybere A (N+1)!
 */
public final class LandingScanner {

    public record JumpTarget(
            BlockPos blockPos,
            Vec3 landingCenter,
            BlockPos takeoffBlock,
            Vec3 takeoffEdge,
            double centerDistance,
            double estimatedGap,
            double deltaY,
            float yawToTarget,
            boolean isHardJump,
            boolean isolatedPillar,
            boolean newlySpawned,
            long spawnSeq,
            TrajectoryPlanner.JumpPlan plan,
            double score
    ) {
        public String shortLabel() {
            String gapStr = String.format("%.1fb", Math.max(0.0, estimatedGap));
            if (Math.abs(deltaY) >= 0.25) {
                String sign = deltaY > 0 ? "+" : "";
                return gapStr + " " + sign + String.format("%.1fy", deltaY);
            }
            return gapStr;
        }
    }

    public record LookaheadPreview(
            BlockPos blockPos,
            Vec3 landingCenter,
            double estimatedGap,
            double deltaY,
            float yawFromCurrentTarget
    ) {
        public String shortLabel() {
            String gapStr = String.format("%.1fb", Math.max(0.0, estimatedGap));
            if (Math.abs(deltaY) >= 0.25) {
                String sign = deltaY > 0 ? "+" : "";
                return gapStr + " " + sign + String.format("%.1fy", deltaY);
            }
            return gapStr;
        }
    }

    private static final class RawCandidate {
        final BlockPos blockPos;
        final Vec3 landingCenter;
        final BlockPos takeoffBlock;
        final Vec3 takeoffEdge;
        final double centerDist;
        final double estimatedGap;
        final double deltaY;
        final float yawToTarget;
        final long spawnSeq;
        final boolean isolatedPillar;
        double preScore;

        RawCandidate(
                BlockPos blockPos, Vec3 landingCenter, BlockPos takeoffBlock, Vec3 takeoffEdge,
                double centerDist, double estimatedGap, double deltaY, float yawToTarget,
                long spawnSeq, boolean isolatedPillar, double preScore
        ) {
            this.blockPos = blockPos;
            this.landingCenter = landingCenter;
            this.takeoffBlock = takeoffBlock;
            this.takeoffEdge = takeoffEdge;
            this.centerDist = centerDist;
            this.estimatedGap = estimatedGap;
            this.deltaY = deltaY;
            this.yawToTarget = yawToTarget;
            this.spawnSeq = spawnSeq;
            this.isolatedPillar = isolatedPillar;
            this.preScore = preScore;
        }
    }

    private LandingScanner() {}

    public static Optional<JumpTarget> findBestTarget(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            TrajectoryPlanner planner,
            LocalPlayer player,
            ParkourConfig config,
            WorldTracker tracker
    ) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        BlockPos startBlock = tracker.findSupportingBlock(cache, player);
        if (startBlock == null) {
            startBlock = BlockPos.containing(px, py - 0.1, pz);
        }

        Set<Long> currentPlatform = floodFillCurrentPlatform(cache, params, startBlock, py);

        int cx = Mth.floor(px);
        int cy = Mth.floor(py - 0.05);
        int cz = Mth.floor(pz);

        int radius = Math.min(LocalWorldCache.RAD_XZ - 1, Mth.ceil(config.scanRadius));
        int maxUp = 1;
        MobEffectInstance jb = player.getEffect(MobEffects.JUMP_BOOST);
        if (jb != null) {
            maxUp += (jb.getAmplifier() + 1);
        }

        float referenceYaw = tracker.hasFlowYaw() ? tracker.getFlowYaw() : player.getYRot();
        float playerYaw = player.getYRot();

        List<RawCandidate> candidates = new ArrayList<>(24);

        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                double horizFromPlayer = Math.hypot(dx, dz);
                if (horizFromPlayer < 0.9 || horizFromPlayer > config.scanRadius + 0.5) continue;

                for (int dy = maxUp; dy >= -5; dy--) {
                    int wx = cx + dx;
                    int wy = cy + dy;
                    int wz = cz + dz;

                    if (!cache.isSolidAt(wx, wy, wz)) continue;
                    long key = BlockPos.asLong(wx, wy, wz);
                    if (currentPlatform.contains(key)) continue;

                    double topY = cache.getTopY(wx, wy, wz);
                    double deltaY = topY - py;
                    double maxReachY = 1.25 + (jb != null ? 0.65 * (jb.getAmplifier() + 1) : 0.0);
                    if (deltaY > maxReachY || deltaY < -5.5) continue;

                    if (config.avoidHazards && (cache.isHazardAt(wx, wy, wz) || cache.isHazardAt(wx, wy + 1, wz))) {
                        continue;
                    }

                    double tcx = cache.getCenterX(wx, wy, wz);
                    double tcz = cache.getCenterZ(wx, wy, wz);
                    if (!cache.hasSpace(tcx, topY + 0.02, tcz, params.halfW - 0.02, params.height)) {
                        continue;
                    }

                    long spawnSeq = tracker.getSpawnSeq(wx, wy, wz);
                    boolean newlySpawned = spawnSeq > 0L;
                    boolean visited = tracker.isRecentlyVisited(wx, wy, wz);
                    if (visited && !newlySpawned) continue;

                    BlockPos takeoffBlock = findClosestPlatformBlock(currentPlatform, tcx, tcz, startBlock);
                    double ax = cache.getCenterX(takeoffBlock.getX(), takeoffBlock.getY(), takeoffBlock.getZ());
                    double az = cache.getCenterZ(takeoffBlock.getX(), takeoffBlock.getY(), takeoffBlock.getZ());

                    double distFromTakeoff = Math.hypot(tcx - ax, tcz - az);
                    double maxHorizReach = deltaY >= 0.5 ? 5.25 : (deltaY <= -1.0 ? 6.4 : 5.75);
                    if (distFromTakeoff > maxHorizReach) continue;

                    boolean hasGap = hasAirGapBetween(cache, ax, py, az, tcx, tcz);
                    if (!hasGap && Math.abs(deltaY) < 0.35) continue;

                    float yawToTarget = PhysicsEngine.yawTo(ax, az, tcx, tcz);
                    float yawDiffLook = Math.abs(PhysicsEngine.angleDelta(playerYaw, yawToTarget));
                    float yawDiffFlow = Math.abs(PhysicsEngine.angleDelta(referenceYaw, yawToTarget));

                    if (!config.omnidirectionalScan && !newlySpawned && yawDiffLook > 75.0f) continue;

                    Vec3 takeoffEdge = TrajectoryPlanner.findBestEdgeOnPlatform(cache, params, ax, py, az, tcx, tcz);
                    double estimatedGap = Math.max(0.0, distFromTakeoff - 1.0);
                    boolean isolated = isIsolatedPlatform(cache, wx, wy, wz);

                    // Základní skóre (preferuje BLIŽŠÍ dosažitelný blok, ne vzdálenější!)
                    double preScore = 100.0
                            - distFromTakeoff * 14.0
                            - yawDiffFlow * 0.45
                            - yawDiffLook * 0.25;
                    if (deltaY >= 0.4) preScore += 14.0;
                    if (deltaY < -1.5) preScore -= Math.abs(deltaY) * 14.0;
                    if (isolated) preScore += 18.0;

                    double walkDist = Math.hypot(ax - px, az - pz);
                    preScore -= walkDist * 6.0;

                    candidates.add(new RawCandidate(
                            new BlockPos(wx, wy, wz),
                            new Vec3(tcx, topY, tcz),
                            takeoffBlock,
                            takeoffEdge,
                            distFromTakeoff,
                            estimatedGap,
                            deltaY,
                            yawToTarget,
                            spawnSeq,
                            isolated,
                            preScore
                    ));
                }
            }
        }

        if (candidates.isEmpty()) {
            return Optional.empty();
        }

        // =====================================================================
        //  FIFO SPAWN-ORDER + CHAIN GRAPH ORDERING (JÁDRO PRO 2-BLOKOVÝ PARKOUR!)
        // =====================================================================

        // 1. Zjisti nejnižší (nejstarší) nenavštívené spawnSeq
        long minSpawnSeq = Long.MAX_VALUE;
        int spawnedCount = 0;
        for (RawCandidate c : candidates) {
            if (c.spawnSeq > 0L) {
                spawnedCount++;
                if (c.spawnSeq < minSpawnSeq) {
                    minSpawnSeq = c.spawnSeq;
                }
            }
        }

        if (spawnedCount >= 2) {
            // Máme 2+ nově vygenerované bloky (N+1 a N+2) -> STRICT FIFO!
            // Nejstarší nenavštívený (minSpawnSeq) = N+1 dostane masivní bonus +800!
            for (RawCandidate c : candidates) {
                if (c.spawnSeq == minSpawnSeq) {
                    c.preScore += 800.0;
                } else if (c.spawnSeq > minSpawnSeq) {
                    c.preScore -= 400.0; // N+2 (novější) nesmí předběhnout N+1!
                }
            }
        } else if (spawnedCount == 1) {
            // Přechod po 1. skoku: N+1 existoval před zapnutím (spawnSeq == 0), N+2 se právě vygeneroval (spawnSeq > 0)!
            RawCandidate newly = null;
            for (RawCandidate c : candidates) {
                if (c.spawnSeq > 0L) {
                    newly = c;
                    break;
                }
            }
            boolean bridged = false;
            if (newly != null) {
                for (RawCandidate pre : candidates) {
                    if (pre.spawnSeq == 0L) {
                        double dPreToNew = Math.hypot(
                                newly.landingCenter.x - pre.landingCenter.x,
                                newly.landingCenter.z - pre.landingCenter.z
                        );
                        double dyPreToNew = newly.landingCenter.y - pre.landingCenter.y;
                        if (dPreToNew <= 5.4 && dyPreToNew <= 1.25 && dyPreToNew >= -4.0) {
                            // pre je přesně N+1, které spojuje Current -> pre -> newly (N+2)!
                            pre.preScore += 750.0;
                            newly.preScore -= 350.0;
                            bridged = true;
                        }
                    }
                }
                if (!bridged) {
                    newly.preScore += 500.0;
                }
            }
        }

        // 2. Chain Graph Check (vždy platí pro start i pro běžné parkour mapy!):
        // Pokud existuje jiný kandidát C, který je blíže než B a z C jde skočit na B, pak C je před B -> penalizuj B!
        for (RawCandidate b : candidates) {
            for (RawCandidate c : candidates) {
                if (b == c) continue;
                // Nikdy nepenalizuj nejstarší FIFO blok
                if (spawnedCount >= 2 && b.spawnSeq == minSpawnSeq) continue;

                if (c.centerDist < b.centerDist - 0.12) {
                    double dCB = Math.hypot(
                            b.landingCenter.x - c.landingCenter.x,
                            b.landingCenter.z - c.landingCenter.z
                    );
                    double dyCB = b.landingCenter.y - c.landingCenter.y;
                    if (dCB >= 1.2 && dCB <= 5.4 && dyCB <= 1.25 && dyCB >= -4.0) {
                        b.preScore -= 600.0;
                        break;
                    }
                }
            }
        }

        // Seřaď kandidáty a fyzikálně ověř top 8 přes Zero-Alloc TrajectoryPlanner!
        candidates.sort(Comparator.comparingDouble((RawCandidate c) -> c.preScore).reversed());

        int limit = Math.min(8, candidates.size());
        JumpTarget bestVerified = null;

        for (int i = 0; i < limit; i++) {
            RawCandidate c = candidates.get(i);
            TrajectoryPlanner.JumpPlan plan = planner.planJump(
                    cache, params, player,
                    c.takeoffBlock, c.blockPos, c.landingCenter, c.takeoffEdge,
                    config.neoJumps, config.runwayOptimizer, config.strafe45Boost
            );
            if (plan == null || !plan.verified()) {
                continue;
            }

            boolean isHard = (c.deltaY >= 0.45 && c.estimatedGap >= 2.15)
                    || c.estimatedGap >= 3.05
                    || plan.useStrafe45()
                    || plan.strategy() == TrajectoryPlanner.Strategy.CORNER_STRAIGHT
                    || plan.neoSide() != 0;

            double finalScore = c.preScore + Math.min(0.35, plan.edgeClearance()) * 30.0;
            if (plan.neoSide() != 0) finalScore -= 15.0;

            JumpTarget jt = new JumpTarget(
                    c.blockPos, c.landingCenter, c.takeoffBlock, c.takeoffEdge,
                    c.centerDist, c.estimatedGap, c.deltaY, c.yawToTarget,
                    isHard, c.isolatedPillar, c.spawnSeq > 0L, c.spawnSeq, plan, finalScore
            );

            if (bestVerified == null || jt.score() > bestVerified.score()) {
                bestVerified = jt;
            }

            // Pokud je #1 FIFO/Chain kandidát fyzikálně ověřený, ber ho rovnou (maximální rychlost a stabilita!)
            if (i == 0 && c.preScore > 400.0) {
                return Optional.of(jt);
            }
        }

        return Optional.ofNullable(bestVerified);
    }

    /**
     * Prediktivní náhled přespříštího bloku (N+2) pro HUD.
     */
    public static Optional<LookaheadPreview> findLookaheadFrom(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            ParkourConfig config,
            WorldTracker tracker,
            JumpTarget currentTarget
    ) {
        Vec3 origin = currentTarget.landingCenter();
        int ox = currentTarget.blockPos().getX();
        int oy = currentTarget.blockPos().getY();
        int oz = currentTarget.blockPos().getZ();
        float incomingYaw = currentTarget.yawToTarget();

        LookaheadPreview best = null;
        double bestScore = -1e9;

        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                double dist = Math.hypot(dx, dz);
                if (dist < 1.5 || dist > 5.4) continue;

                for (int dy = 1; dy >= -3; dy--) {
                    int wx = ox + dx;
                    int wy = oy + dy;
                    int wz = oz + dz;
                    if (!cache.isSolidAt(wx, wy, wz)) continue;
                    if (wx == ox && wy == oy && wz == oz) continue;
                    if (tracker.isRecentlyVisited(wx, wy, wz) && !tracker.isNewlySpawned(wx, wy, wz)) continue;

                    double topY = cache.getTopY(wx, wy, wz);
                    double deltaY = topY - origin.y;
                    if (deltaY > 1.25 || deltaY < -3.5) continue;
                    if (config.avoidHazards && cache.isHazardAt(wx, wy, wz)) continue;

                    double tcx = cache.getCenterX(wx, wy, wz);
                    double tcz = cache.getCenterZ(wx, wy, wz);
                    if (!cache.hasSpace(tcx, topY + 0.02, tcz, params.halfW - 0.02, params.height)) continue;

                    float yaw = PhysicsEngine.yawTo(origin.x, origin.z, tcx, tcz);
                    float turn = Math.abs(PhysicsEngine.angleDelta(incomingYaw, yaw));
                    long seq = tracker.getSpawnSeq(wx, wy, wz);

                    double score = 100.0 - dist * 10.0 - turn * 0.4 + (seq > currentTarget.spawnSeq() ? 300.0 : 0.0);
                    if (score > bestScore) {
                        bestScore = score;
                        best = new LookaheadPreview(
                                new BlockPos(wx, wy, wz),
                                new Vec3(tcx, topY, tcz),
                                Math.max(0.0, dist - 1.0),
                                deltaY,
                                yaw
                        );
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    private static Set<Long> floodFillCurrentPlatform(
            LocalWorldCache cache,
            PhysicsEngine.PlayerParams params,
            BlockPos startBlock,
            double playerY
    ) {
        Set<Long> result = new HashSet<>(32);
        Queue<BlockPos> queue = new ArrayDeque<>(32);
        result.add(startBlock.asLong());
        queue.add(startBlock.immutable());

        int sx = startBlock.getX();
        int sz = startBlock.getZ();
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

        while (!queue.isEmpty() && result.size() < 36) {
            BlockPos cur = queue.poll();
            for (int[] d : dirs) {
                int nx = cur.getX() + d[0];
                int ny = cur.getY();
                int nz = cur.getZ() + d[1];
                if (Math.abs(nx - sx) > 4 || Math.abs(nz - sz) > 4) continue;
                long key = BlockPos.asLong(nx, ny, nz);
                if (result.contains(key)) continue;
                if (!cache.isSolidAt(nx, ny, nz)) continue;

                double topY = cache.getTopY(nx, ny, nz);
                if (Math.abs(topY - playerY) > 0.45) continue;
                double cx = cache.getCenterX(nx, ny, nz);
                double cz = cache.getCenterZ(nx, ny, nz);
                if (!cache.hasSpace(cx, topY + 0.02, cz, params.halfW, params.height)) continue;

                result.add(key);
                queue.add(new BlockPos(nx, ny, nz));
            }
        }
        return result;
    }

    private static BlockPos findClosestPlatformBlock(Set<Long> platform, double tx, double tz, BlockPos fallback) {
        BlockPos best = fallback;
        double bestDistSq = Double.MAX_VALUE;
        for (long key : platform) {
            int bx = BlockPos.getX(key);
            int by = BlockPos.getY(key);
            int bz = BlockPos.getZ(key);
            double dx = (bx + 0.5) - tx;
            double dz = (bz + 0.5) - tz;
            double dSq = dx * dx + dz * dz;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = new BlockPos(bx, by, bz);
            }
        }
        return best;
    }

    private static boolean hasAirGapBetween(
            LocalWorldCache cache,
            double fx, double fy, double fz,
            double tx, double tz
    ) {
        int steps = 7;
        for (int i = 1; i < steps; i++) {
            double t = (double) i / steps;
            double sx = Mth.lerp(t, fx, tx);
            double sz = Mth.lerp(t, fz, tz);
            int bx = Mth.floor(sx);
            int by = Mth.floor(fy - 0.15);
            int bz = Mth.floor(sz);
            if (!cache.isSolidAt(bx, by, bz)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIsolatedPlatform(LocalWorldCache cache, int wx, int wy, int wz) {
        int solidNeighbors = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (cache.isSolidAt(wx + dx, wy, wz + dz)) {
                    solidNeighbors++;
                }
            }
        }
        return solidNeighbors <= 2;
    }
}
