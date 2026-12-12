package cz.autoparkour.parkour;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Zero-Allocation FIFO Spawn Tracker pro procedurální (generovací) parkour!
 *
 * Klíčový objev pro mapy se 2 vygenerovanými bloky dopředu (Current, N+1, N+2):
 * - Sleduje přesné pořadí vygenerování (monotonní spawnSeq: 1, 2, 3, ...).
 * - Když existují 2 nenavštívené nově vygenerované bloky, STARŠÍ z nich (menší spawnSeq)
 *   je VŽDY blok N+1 a novější je blok N+2! Díky tomu AI nikdy nepřeskočí N+1!
 * - Čte přímo z LocalWorldCache pomocí packed long klíčů (0 BlockPos alokací v cyklu!).
 */
public final class WorldTracker {

    private static final int TRACK_RAD_XZ = 6;
    private static final int TRACK_DOWN_Y = 4;
    private static final int TRACK_UP_Y = 4;
    private static final long NEW_TTL_TICKS = 400L;
    private static final long VISITED_TTL_TICKS = 500L;

    private long tickCounter = 0L;
    private long nextSpawnSeq = 0L;
    private boolean hasLastPos = false;
    private double lastX, lastY, lastZ;

    private boolean hasLastScanCenter = false;
    private int lastCenterX, lastCenterY, lastCenterZ;

    private Set<Long> prevSolid = new HashSet<>(256);
    private Set<Long> currSolid = new HashSet<>(256);

    // Packed BlockPos long -> monotonní pořadové číslo vygenerování (menší = starší = N+1!)
    private final Map<Long, Long> spawnSeqMap = new HashMap<>(64);
    private final Map<Long, Long> spawnTickMap = new HashMap<>(64);
    private final Map<Long, Long> visitedTickMap = new HashMap<>(64);

    private float flowYaw = Float.NaN;
    private int successfulJumps = 0;
    private boolean hasLastStanding = false;
    private int lastStandX, lastStandY, lastStandZ;

    public void reset() {
        prevSolid.clear();
        currSolid.clear();
        spawnSeqMap.clear();
        spawnTickMap.clear();
        visitedTickMap.clear();
        hasLastScanCenter = false;
        hasLastPos = false;
        hasLastStanding = false;
        nextSpawnSeq = 0L;
    }

    public int getSuccessfulJumps() { return successfulJumps; }
    public float getFlowYaw() { return flowYaw; }
    public boolean hasFlowYaw() { return !Float.isNaN(flowYaw); }

    public long getSpawnSeq(int x, int y, int z) {
        Long seq = spawnSeqMap.get(BlockPos.asLong(x, y, z));
        return seq == null ? 0L : seq;
    }

    public boolean isNewlySpawned(int x, int y, int z) {
        return getSpawnSeq(x, y, z) > 0L;
    }

    public boolean isRecentlyVisited(int x, int y, int z) {
        Long ts = visitedTickMap.get(BlockPos.asLong(x, y, z));
        return ts != null && (tickCounter - ts) <= VISITED_TTL_TICKS;
    }

    public void markVisited(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        visitedTickMap.put(key, tickCounter);
        spawnSeqMap.remove(key);
        spawnTickMap.remove(key);
    }

    public void onJumpLanded(int newX, int newY, int newZ) {
        if (hasLastStanding && (lastStandX != newX || lastStandY != newY || lastStandZ != newZ)) {
            double dx = newX - lastStandX;
            double dz = newZ - lastStandZ;
            if (Math.hypot(dx, dz) >= 1.15) {
                successfulJumps++;
                float jumpYaw = PhysicsEngine.yawTo(
                        lastStandX + 0.5, lastStandZ + 0.5,
                        newX + 0.5, newZ + 0.5
                );
                if (Float.isNaN(flowYaw)) {
                    flowYaw = jumpYaw;
                } else {
                    float diff = PhysicsEngine.angleDelta(flowYaw, jumpYaw);
                    flowYaw = Mth.wrapDegrees(flowYaw + diff * 0.55f);
                }
            }
        }
        lastStandX = newX;
        lastStandY = newY;
        lastStandZ = newZ;
        hasLastStanding = true;
        markVisited(newX, newY, newZ);
    }

    /**
     * Aktualizuje sledování bloků přímo z LocalWorldCache (extrémně rychlé, 0 BlockPos alokací).
     */
    public void updateFromCache(LocalWorldCache cache, LocalPlayer player) {
        tickCounter++;
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();

        // Detekce teleportu / pádu na spawn (posun > 5 bloků za 1 tick)
        if (hasLastPos) {
            double dSq = (px - lastX) * (px - lastX) + (py - lastY) * (py - lastY) + (pz - lastZ) * (pz - lastZ);
            if (dSq > 25.0) {
                reset();
                successfulJumps = 0;
                flowYaw = player.getYRot();
            }
        }
        lastX = px;
        lastY = py;
        lastZ = pz;
        hasLastPos = true;

        if (Float.isNaN(flowYaw)) {
            flowYaw = player.getYRot();
        }

        if (player.onGround()) {
            BlockPos under = findSupportingBlock(cache, player);
            if (under != null) {
                if (!hasLastStanding) {
                    lastStandX = under.getX();
                    lastStandY = under.getY();
                    lastStandZ = under.getZ();
                    hasLastStanding = true;
                }
                markVisited(under.getX(), under.getY(), under.getZ());
            }
        }

        if ((tickCounter & 15) == 0) {
            pruneMap(spawnTickMap, spawnSeqMap, NEW_TTL_TICKS);
            pruneMap(visitedTickMap, null, VISITED_TTL_TICKS);
        }

        int cx = Mth.floor(px);
        int cy = Mth.floor(py);
        int cz = Mth.floor(pz);

        currSolid.clear();
        for (int dy = -TRACK_DOWN_Y; dy <= TRACK_UP_Y; dy++) {
            int wy = cy + dy;
            for (int dz = -TRACK_RAD_XZ; dz <= TRACK_RAD_XZ; dz++) {
                int wz = cz + dz;
                for (int dx = -TRACK_RAD_XZ; dx <= TRACK_RAD_XZ; dx++) {
                    int wx = cx + dx;
                    if (cache.isSolidAt(wx, wy, wz)) {
                        long key = BlockPos.asLong(wx, wy, wz);
                        currSolid.add(key);

                        if (hasLastScanCenter
                                && isInsidePrevWindow(wx, wy, wz)
                                && !prevSolid.contains(key)) {
                            // Skutečně NOVĚ VYGENEROVANÝ blok (předchozí tick zde byl vzduch!)
                            if (!spawnSeqMap.containsKey(key)) {
                                nextSpawnSeq++;
                                spawnSeqMap.put(key, nextSpawnSeq);
                            }
                            spawnTickMap.put(key, tickCounter);
                            visitedTickMap.remove(key);
                        }
                    }
                }
            }
        }

        // Prohoď sety bez alokace
        Set<Long> tmp = prevSolid;
        prevSolid = currSolid;
        currSolid = tmp;

        lastCenterX = cx;
        lastCenterY = cy;
        lastCenterZ = cz;
        hasLastScanCenter = true;
    }

    public BlockPos findSupportingBlock(LocalWorldCache cache, LocalPlayer player) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double hw = player.getBbWidth() * 0.5 - 0.01;

        double bestDist = Double.MAX_VALUE;
        int bestX = 0, bestY = 0, bestZ = 0;
        boolean found = false;

        for (int p = 0; p < 5; p++) {
            double sx = px + (p == 0 ? 0.0 : ((p == 1 || p == 3) ? -hw : hw));
            double sz = pz + (p == 0 ? 0.0 : ((p == 1 || p == 2) ? -hw : hw));
            int bx = Mth.floor(sx);
            int by = Mth.floor(py - 0.06);
            int bz = Mth.floor(sz);

            double topY = cache.getTopY(bx, by, bz);
            if (!Double.isNaN(topY) && Math.abs(topY - py) <= 0.25) {
                double d = Math.hypot((bx + 0.5) - px, (bz + 0.5) - pz);
                if (d < bestDist) {
                    bestDist = d;
                    bestX = bx;
                    bestY = by;
                    bestZ = bz;
                    found = true;
                }
            }
        }
        return found ? new BlockPos(bestX, bestY, bestZ) : null;
    }

    private boolean isInsidePrevWindow(int wx, int wy, int wz) {
        return Math.abs(wx - lastCenterX) <= TRACK_RAD_XZ
                && Math.abs(wz - lastCenterZ) <= TRACK_RAD_XZ
                && (wy - lastCenterY) >= -TRACK_DOWN_Y
                && (wy - lastCenterY) <= TRACK_UP_Y;
    }

    private void pruneMap(Map<Long, Long> tickMap, Map<Long, Long> companionMap, long ttl) {
        Iterator<Map.Entry<Long, Long>> it = tickMap.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Long, Long> e = it.next();
            if ((tickCounter - e.getValue()) > ttl) {
                if (companionMap != null) {
                    companionMap.remove(e.getKey());
                }
                it.remove();
            }
        }
    }
}
