package cz.autoparkour.parkour;

import cz.autoparkour.config.ParkourConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;

/**
 * Plně autonomní AI řadič parkouru v4 (Zero-GC, 240Hz Native Mouse Turn, 100% Anti-Void):
 *
 * - Používá Entity#turn() na každém renderovacím snímku (240 FPS/Hz), takže aktualizuje yRot i yRotO
 *   přesně jako fyzická myš -> naprosto máslově plynulá kamera bez trhání ani po hodinách hraní!
 * - Přísný Target Lock + FIFO/Chain detekce (nikdy nepřeskočí bližší blok N+1 na N+2!).
 * - Deterministický cyklus: SETTLE -> ALIGN (s deadzone tlumením) -> SPRINT (s live Anti-Void Guardem
 *   a mikro-kroky na hraně) -> AIR_MPC -> bezpečný dopad!
 */
public class ParkourController {

    public enum State {
        OFF("VYPNUTO", 0xFF7D8596),
        SCANNING("HLEDÁ BLOK...", 0xFF9EA8BC),
        SETTLING("STABILIZACE", 0xFFF472B6),
        WALK_TO_EDGE("PŘESUN", 0xFF38BDF8),
        ALIGNING("SROVNÁNÍ", 0xFFF59E0B),
        SPRINTING("ROZBĚH", 0xFFFACC15),
        CHAIN_FLOW("ŘETĚZENÍ!", 0xFF22D3EE),
        JUMP_TRIGGER("ODRAZ!", 0xFF4ADE80),
        AIR_MPC("LET (MPC)", 0xFF34D399),
        ANTI_VOID("ANTI-VOID!", 0xFFFB7185);

        private final String label;
        private final int color;

        State(String label, int color) {
            this.label = label;
            this.color = color;
        }

        public String label() { return label; }
        public int color() { return color; }
    }

    private final ParkourConfig config;
    private final LocalWorldCache worldCache = new LocalWorldCache();
    private final PhysicsEngine.PlayerParams playerParams = new PhysicsEngine.PlayerParams();
    private final PhysicsEngine.SimCursor scratchCursor = new PhysicsEngine.SimCursor();
    private final TrajectoryPlanner planner = new TrajectoryPlanner();
    private final WorldTracker tracker = new WorldTracker();

    private State state = State.OFF;
    private LandingScanner.JumpTarget activeTarget = null;
    private LandingScanner.LookaheadPreview lookahead = null;

    // Deterministický interní pod-stav na zemi (SETTLE -> ALIGN -> SPRINT)
    private enum GroundPhase { SETTLE, WALK_TO_EDGE, ALIGN, SPRINT }
    private GroundPhase groundPhase = GroundPhase.SETTLE;

    private boolean wasOnGround = true;
    private int airTicks = 0;
    private int alignTicks = 0;
    private int settleTicks = 0;
    private int sprintTicks = 0;
    private int jumpCooldownTicks = 0;
    private int antiVoidAborts = 0;

    // 240Hz plynulé natáčení kamery přes Entity#turn()
    private boolean hasCameraGoal = false;
    private float goalYaw = 0.0f;
    private float goalPitch = 10.0f;
    private long lastFrameNanos = 0L;

    // Telemetrie pro HUD
    private double lastActualSpeed = 0.0;
    private double lastClearance = 0.0;
    private double lastTickComputeMs = 0.0;
    private int bestStreak = 0;
    private long sessionStartMs = 0L;
    private boolean hasPrevPos = false;
    private double prevX, prevZ;

    private boolean modUp = false;
    private boolean modDown = false;
    private boolean modLeft = false;
    private boolean modRight = false;
    private boolean modJump = false;
    private boolean modShift = false;
    private boolean modSprint = false;

    public ParkourController(ParkourConfig config) {
        this.config = config;
    }

    public State getState() { return state; }
    public LandingScanner.JumpTarget getActiveTarget() { return activeTarget; }
    public LandingScanner.LookaheadPreview getLookahead() { return lookahead; }
    public double getLastActualSpeed() { return lastActualSpeed; }
    public double getLastClearance() { return lastClearance; }
    public double getLastTickComputeMs() { return lastTickComputeMs; }
    public int getJumpStreak() { return tracker.getSuccessfulJumps(); }
    public int getBestStreak() { return bestStreak; }
    public int getAntiVoidAborts() { return antiVoidAborts; }

    public double getJumpsPerMinute() {
        int j = tracker.getSuccessfulJumps();
        if (j <= 0 || sessionStartMs == 0L) return 0.0;
        double mins = Math.max(0.05, (System.currentTimeMillis() - sessionStartMs) / 60000.0);
        return j / mins;
    }

    public boolean isModUp() { return modUp; }
    public boolean isModDown() { return modDown; }
    public boolean isModLeft() { return modLeft; }
    public boolean isModRight() { return modRight; }
    public boolean isModJump() { return modJump; }
    public boolean isModShift() { return modShift; }
    public boolean isModSprint() { return modSprint; }

    public void onToggle(Minecraft mc, boolean enabled) {
        if (!enabled) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.OFF;
            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
        } else {
            tracker.reset();
            sessionStartMs = System.currentTimeMillis();
            antiVoidAborts = 0;
            activeTarget = null;
            lookahead = null;
            hasCameraGoal = false;
            groundPhase = GroundPhase.SETTLE;
            alignTicks = 0;
            settleTicks = 0;
            sprintTicks = 0;
            state = State.SCANNING;
        }
    }

    /**
     * 240Hz / 240 FPS máslově plynulá kamera pomocí nativního Entity#turn()!
     * Aktualizuje yRot/xRot I yRotO/xRotO současně -> nulové trhání na 240Hz monitoru!
     */
    public void onRenderFrame(Minecraft mc) {
        long now = System.nanoTime();
        if (lastFrameNanos == 0L) {
            lastFrameNanos = now;
            return;
        }
        double dt = (now - lastFrameNanos) * 1e-9;
        lastFrameNanos = now;
        if (dt <= 0.0 || dt > 0.05) dt = 0.00416; // fallback 240Hz

        LocalPlayer player = mc.player;
        if (!config.enabled || config.mode != ParkourConfig.Mode.AUTO_PILOT
                || !hasCameraGoal || player == null || mc.gui.screen() != null) {
            return;
        }

        double alpha = 1.0 - Math.exp(-config.cameraSmoothness * dt);
        double maxStep = config.maxCameraDegPerSec * dt;

        double diffYaw = PhysicsEngine.angleDelta(player.getYRot(), goalYaw);
        double stepYaw = Mth.clamp(diffYaw * alpha, -maxStep, maxStep);
        if (Math.abs(diffYaw) < 0.02) {
            stepYaw = 0.0;
        }

        double stepPitch = 0.0;
        if (config.autoPitch) {
            double diffPitch = goalPitch - player.getXRot();
            stepPitch = Mth.clamp(diffPitch * alpha * 0.72, -maxStep * 0.6, maxStep * 0.6);
            if (Math.abs(diffPitch) < 0.02) {
                stepPitch = 0.0;
            }
        }

        if (stepYaw != 0.0 || stepPitch != 0.0) {
            // Entity#turn(yawDelta / 0.15, pitchDelta / 0.15) simuluje nativní pohyb myši bez interpolačních lagů!
            player.turn(stepYaw / 0.15, stepPitch / 0.15);
        }
    }

    public void onStartClientTick(Minecraft mc) {
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;

        if (!config.enabled || player == null || level == null || mc.gui.screen() != null) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = config.enabled ? State.SCANNING : State.OFF;
            activeTarget = null;
            lookahead = null;
            hasPrevPos = false;
            return;
        }

        if (player.isInWater() || player.isInLava() || player.onClimbable()
                || player.isFallFlying() || player.getAbilities().flying || player.isPassenger()) {
            releaseAllModKeys(mc);
            hasCameraGoal = false;
            state = State.SCANNING;
            activeTarget = null;
            lookahead = null;
            hasPrevPos = false;
            return;
        }

        long t0 = System.nanoTime();

        // 1. Jednorázový zero-allocation snapshot okolí (15x13x15) a parametrů hráče
        worldCache.capture(level, player);
        playerParams.capture(player);

        double curX = player.getX();
        double curZ = player.getZ();
        if (hasPrevPos) {
            lastActualSpeed = Math.hypot(curX - prevX, curZ - prevZ);
        } else {
            lastActualSpeed = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);
        }
        prevX = curX;
        prevZ = curZ;
        hasPrevPos = true;

        // 2. Aktualizace FIFO spawn trackeru přímo z LocalWorldCache
        tracker.updateFromCache(worldCache, player);
        if (tracker.getSuccessfulJumps() > bestStreak) {
            bestStreak = tracker.getSuccessfulJumps();
        }
        if (tracker.getSuccessfulJumps() == 0 && sessionStartMs == 0L) {
            sessionStartMs = System.currentTimeMillis();
        }

        if (jumpCooldownTicks > 0) jumpCooldownTicks--;
        setKeyJump(mc, false);

        boolean onGround = player.onGround();

        // 3. Detekce dopadu (přechod VZDUCH -> ZEM)
        if (onGround && !wasOnGround) {
            airTicks = 0;
            alignTicks = 0;
            settleTicks = 0;
            sprintTicks = 0;

            BlockPos landedOn = tracker.findSupportingBlock(worldCache, player);
            if (landedOn != null) {
                tracker.onJumpLanded(landedOn.getX(), landedOn.getY(), landedOn.getZ());
                if (tracker.getSuccessfulJumps() > bestStreak) {
                    bestStreak = tracker.getSuccessfulJumps();
                }
            }

            // Odemkni cíl a okamžitě najdi další blok N+1!
            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
        }

        wasOnGround = onGround;

        if (config.mode == ParkourConfig.Mode.EDGE_ASSIST) {
            hasCameraGoal = false;
            handleEdgeAssist(mc, player, onGround);
        } else {
            handleAutoPilot(mc, player, onGround);
        }

        lastTickComputeMs = (System.nanoTime() - t0) * 1e-6;
    }

    // =========================================================================
    //  PLNĚ AUTONOMNÍ ZERO-VOID AUTO-PILOT AI v4
    // =========================================================================

    private void handleAutoPilot(Minecraft mc, LocalPlayer player, boolean onGround) {
        // 1. VE VZDUCHU -> Closed-Loop Air MPC (nulové alokace!)
        if (!onGround) {
            airTicks++;
            state = State.AIR_MPC;
            setKeyShift(mc, false);

            if (activeTarget != null) {
                if (airTicks == 2) {
                    lookahead = LandingScanner.findLookaheadFrom(worldCache, playerParams, config, tracker, activeTarget).orElse(null);
                }

                TrajectoryPlanner.AirControl ctrl = planner.computeBestAirControl(
                        worldCache, playerParams, player,
                        activeTarget.blockPos(),
                        activeTarget.landingCenter(),
                        activeTarget.isolatedPillar(),
                        activeTarget.plan(),
                        airTicks
                );

                if (ctrl.landsOnTarget()) {
                    lastClearance = ctrl.predictedClearance();
                }

                setCameraGoal(player, ctrl.yawDeg(), activeTarget.landingCenter());
                applyMoveKeys(mc, player, ctrl.forward(), ctrl.strafe(), ctrl.sprint(), false);
            } else {
                applyMoveKeys(mc, player, 1, 0, config.autoSprint, false);
            }
            return;
        }

        // 2. NA ZEMI: Zkontroluj platnost zamčeného cíle (Target Lock proti oscilaci!)
        if (activeTarget != null && !isTargetStillValid(activeTarget)) {
            activeTarget = null;
            lookahead = null;
            groundPhase = GroundPhase.SETTLE;
        }

        // Pokud nemáme zamčený cíl, najdi nejlepšího N+1 kandidáta (FIFO + Chain Ordering)
        if (activeTarget == null) {
            Optional<LandingScanner.JumpTarget> found = LandingScanner.findBestTarget(
                    worldCache, playerParams, planner, player, config, tracker
            );
            if (found.isPresent()) {
                activeTarget = found.get();
                lastClearance = activeTarget.plan().edgeClearance();
                lookahead = LandingScanner.findLookaheadFrom(worldCache, playerParams, config, tracker, activeTarget).orElse(null);

                // Rozhodni počáteční fázi: pokud jde o 100% jistý přímý řetěz rovně, přeskoč SETTLE!
                TrajectoryPlanner.JumpPlan p = activeTarget.plan();
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), p.takeoffYaw()));
                if (p.strategy() == TrajectoryPlanner.Strategy.CHAIN_SPRINT && !p.needRunwayAlign() && yawErr < 8.0f) {
                    groundPhase = GroundPhase.SPRINT;
                } else {
                    groundPhase = GroundPhase.SETTLE;
                    settleTicks = 0;
                }
            } else {
                state = State.SCANNING;
                hasCameraGoal = false;
                // Bezpečně zastav, dokud se nevygeneruje další blok
                Vec3 v = player.getDeltaMovement();
                if (Math.hypot(v.x, v.z) > 0.02) {
                    applySafeBrake(mc, player);
                } else {
                    releaseAllModKeys(mc);
                }
                return;
            }
        }

        TrajectoryPlanner.JumpPlan plan = activeTarget.plan();

        // 3. FÁZE SETTLE: Bezpečné zklidnění dopadu na 1x1 bloku (žádné sklouznutí do voidu!)
        if (groundPhase == GroundPhase.SETTLE) {
            settleTicks++;
            state = State.SETTLING;
            setCameraGoal(player, plan.takeoffYaw(), activeTarget.landingCenter());

            Vec3 v = player.getDeltaMovement();
            double spd = Math.hypot(v.x, v.z);

            if (!config.airBrake || spd <= 0.022 || settleTicks >= 6) {
                // Přepočti čistý plán ze stabilní pozice
                replanLockedTarget(player);
                if (activeTarget == null) return;
                plan = activeTarget.plan();

                double distToEdge = Math.hypot(
                        player.getX() - activeTarget.takeoffEdge().x,
                        player.getZ() - activeTarget.takeoffEdge().z
                );
                double distToStart = Math.hypot(
                        player.getX() - plan.runwayStartPos().x,
                        player.getZ() - plan.runwayStartPos().z
                );

                if (distToEdge > 1.85 && distToStart > 1.55) {
                    groundPhase = GroundPhase.WALK_TO_EDGE;
                } else if (plan.needRunwayAlign()) {
                    groundPhase = GroundPhase.ALIGN;
                    alignTicks = 0;
                } else {
                    groundPhase = GroundPhase.SPRINT;
                    sprintTicks = 0;
                }
            } else {
                applySafeBrake(mc, player);
                return;
            }
        }

        // 4. FÁZE WALK_TO_EDGE: Přesun po větší startovní platformě k odrazovému okraji
        if (groundPhase == GroundPhase.WALK_TO_EDGE) {
            state = State.WALK_TO_EDGE;
            Vec3 wp = plan.needRunwayAlign() ? plan.runwayStartPos() : activeTarget.takeoffEdge();
            double distWp = Math.hypot(wp.x - player.getX(), wp.z - player.getZ());
            if (distWp <= 1.25) {
                groundPhase = plan.needRunwayAlign() ? GroundPhase.ALIGN : GroundPhase.SPRINT;
                alignTicks = 0;
                sprintTicks = 0;
            } else {
                float walkYaw = PhysicsEngine.yawTo(player.getX(), player.getZ(), wp.x, wp.z);
                setCameraGoal(player, walkYaw, activeTarget.landingCenter());

                scratchCursor.setFromPlayer(player);
                PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, true, false, walkYaw);
                if (!scratchCursor.onGround) {
                    groundPhase = GroundPhase.SETTLE;
                    settleTicks = 0;
                    applySafeBrake(mc, player);
                    return;
                }
                float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), walkYaw));
                applyMoveKeys(mc, player, yawErr < 35.0f ? 1 : 0, 0, distWp > 2.2 && yawErr < 20.0f, false);
                return;
            }
        }

        // 5. FÁZE ALIGN: Přesné a klidné postavení na startovní fázi s deadzone tlumením (0 oscilace!)
        if (groundPhase == GroundPhase.ALIGN) {
            alignTicks++;
            state = State.ALIGNING;
            setCameraGoal(player, plan.takeoffYaw(), activeTarget.landingCenter());

            Vec3 start = plan.runwayStartPos();
            double dx = start.x - player.getX();
            double dz = start.z - player.getZ();
            double err = Math.hypot(dx, dz);
            float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), plan.takeoffYaw()));
            double spd = Math.hypot(player.getDeltaMovement().x, player.getDeltaMovement().z);

            double tol = (alignTicks < 16) ? 0.075 : 0.14;

            // Hotovo -> bezpečně srovnáno na pozici i úhlu -> startujeme SPRINT!
            if ((err <= tol && yawErr <= 3.0f && spd <= 0.032) || (alignTicks >= 24 && yawErr <= 4.5f)) {
                groundPhase = GroundPhase.SPRINT;
                sprintTicks = 0;
            } else if (err <= tol) {
                // Uvnitř deadzone -> nech jen dojet kameru a zklidni rychlost v Shiftu (žádné ping-pong cukání!)
                applyMoveKeys(mc, player, 0, 0, false, true);
                return;
            } else {
                double rad = Math.toRadians(player.getYRot());
                double fwdX = -Math.sin(rad);
                double fwdZ = Math.cos(rad);
                double leftX = Math.cos(rad);
                double leftZ = Math.sin(rad);

                double localFwd = dx * fwdX + dz * fwdZ;
                double localLeft = dx * leftX + dz * leftZ;

                int cf = localFwd > 0.03 ? 1 : (localFwd < -0.03 ? -1 : 0);
                int cs = localLeft > 0.03 ? 1 : (localLeft < -0.03 ? -1 : 0);

                // Ověř, jestli 1 normální krok zůstane bezpečně na bloku; u okraje nebo blízko cíle zapni Shift
                scratchCursor.setFromPlayer(player);
                PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, cf, cs, false, false, false, player.getYRot());
                boolean needSneak = !scratchCursor.onGround || err < 0.26;
                applyMoveKeys(mc, player, cf, cs, false, needSneak);
                return;
            }
        }

        // 6. FÁZE SPRINT: Rozběh + LIVE ANTI-VOID GUARD + MIKRO-KROKY + OVĚŘENÝ ODRAZ!
        executeGuardedSprint(mc, player, activeTarget);
    }

    private void executeGuardedSprint(
            Minecraft mc,
            LocalPlayer player,
            LandingScanner.JumpTarget target
    ) {
        TrajectoryPlanner.JumpPlan plan = target.plan();
        float aimYaw = (plan.neoSide() != 0 || plan.strategy() == TrajectoryPlanner.Strategy.CORNER_STRAIGHT)
                ? plan.takeoffYaw()
                : PhysicsEngine.yawTo(player.getX(), player.getZ(), target.landingCenter().x, target.landingCenter().z);

        setCameraGoal(player, aimYaw, target.landingCenter());
        float yawErr = Math.abs(PhysicsEngine.angleDelta(player.getYRot(), aimYaw));

        // Nikdy nerozbíhej sprint, dokud není kamera přesně na cíli!
        if (yawErr > 6.5f && sprintTicks == 0) {
            state = State.ALIGNING;
            applySafeBrake(mc, player);
            return;
        }

        // Jednoduchý sousední výskok +1y
        if (plan.strategy() == TrajectoryPlanner.Strategy.STEP_UP) {
            applyMoveKeys(mc, player, 1, 0, false, false);
            if (jumpCooldownTicks == 0) {
                triggerJump(mc, player, false);
            }
            return;
        }

        boolean useSprint = plan.useSprint() && config.autoSprint && playerParams.canSprint;
        sprintTicks++;

        // LIVE ANTI-VOID GUARD: vyhodnoť skutečný stav hráče v přesné vanilla fyzice!
        TrajectoryPlanner.EdgeDecision decision = planner.evaluateLiveSprintTick(
                worldCache, playerParams, player,
                target.blockPos(), target.landingCenter(),
                plan, player.getYRot()
        );

        switch (decision.type()) {
            case KEEP_SPRINTING -> {
                state = (plan.strategy() == TrajectoryPlanner.Strategy.CHAIN_SPRINT)
                        ? State.CHAIN_FLOW
                        : State.SPRINTING;
                applyMoveKeys(mc, player, 1, 0, useSprint, false);
            }
            case MICRO_WALK -> {
                state = State.SPRINTING;
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 1, 0, false, false);
            }
            case MICRO_COAST -> {
                state = State.SPRINTING;
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 0, 0, false, false);
            }
            case MICRO_SNEAK -> {
                state = State.SPRINTING;
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 1, 0, false, true);
            }
            case JUMP_NOW -> {
                lastClearance = decision.predictedClearance();
                applyMoveKeys(mc, player, 1, 0, useSprint, false);
                if (jumpCooldownTicks == 0) {
                    triggerJump(mc, player, useSprint);
                    sprintTicks = 0;
                }
            }
            case ABORT_SHIFT -> {
                // ANTI-VOID ZÁCHRANA! Skok by minul -> zabrzdi Shiftem PŘED hranou a srovnej se znovu!
                antiVoidAborts++;
                state = State.ANTI_VOID;
                sprintTicks = 0;
                groundPhase = GroundPhase.SETTLE;
                settleTicks = 0;
                applyMoveKeys(mc, player, -1, 0, false, true);
            }
        }
    }

    private void replanLockedTarget(LocalPlayer player) {
        if (activeTarget == null) return;
        BlockPos startBlk = tracker.findSupportingBlock(worldCache, player);
        if (startBlk == null) {
            startBlk = BlockPos.containing(player.getX(), player.getY() - 0.1, player.getZ());
        }
        TrajectoryPlanner.JumpPlan fresh = planner.planJump(
                worldCache, playerParams, player,
                startBlk, activeTarget.blockPos(), activeTarget.landingCenter(), activeTarget.takeoffEdge(),
                config.neoJumps, config.runwayOptimizer, config.strafe45Boost
        );
        if (fresh != null && fresh.verified()) {
            activeTarget = new LandingScanner.JumpTarget(
                    activeTarget.blockPos(), activeTarget.landingCenter(),
                    startBlk, fresh.takeoffEdgePos(),
                    activeTarget.centerDistance(), activeTarget.estimatedGap(),
                    activeTarget.deltaY(), fresh.takeoffYaw(),
                    activeTarget.isHardJump(), activeTarget.isolatedPillar(),
                    activeTarget.newlySpawned(), activeTarget.spawnSeq(),
                    fresh, activeTarget.score()
            );
            lastClearance = fresh.edgeClearance();
        } else {
            // Pokud se cíl stal nedosažitelným, odemkni a přepočti znovu
            activeTarget = null;
        }
    }

    // =========================================================================
    //  REŽIM EDGE ASSIST
    // =========================================================================

    private void handleEdgeAssist(Minecraft mc, LocalPlayer player, boolean onGround) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);

        if (!onGround) {
            airTicks++;
            state = State.AIR_MPC;
            setKeyShift(mc, false);
            return;
        }

        if (settleTicks > 0) {
            settleTicks--;
            state = State.SETTLING;
            setKeySprint(mc, false);
            setKeyShift(mc, true);
            if (settleTicks == 0) setKeyShift(mc, false);
            return;
        } else {
            setKeyShift(mc, false);
        }

        boolean movingForward = mc.options.keyUp.isDown() && !mc.options.keyShift.isDown();
        if (!movingForward) {
            setKeySprint(mc, false);
            state = State.SCANNING;
            return;
        }

        boolean sprint = config.autoSprint && playerParams.canSprint;
        if (sprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }

        scratchCursor.setFromPlayer(player);
        PhysicsEngine.stepInPlace(worldCache, playerParams, scratchCursor, 1, 0, false, sprint, false, player.getYRot());
        if ((!scratchCursor.onGround || scratchCursor.hitWall) && jumpCooldownTicks == 0) {
            triggerJump(mc, player, sprint);
            return;
        }

        state = State.SPRINTING;
    }

    // =========================================================================
    //  POMOCNÉ METODY
    // =========================================================================

    private boolean isTargetStillValid(LandingScanner.JumpTarget target) {
        BlockPos p = target.blockPos();
        if (!worldCache.isSolidAt(p.getX(), p.getY(), p.getZ())) {
            return false;
        }
        return !tracker.isRecentlyVisited(p.getX(), p.getY(), p.getZ())
                || tracker.isNewlySpawned(p.getX(), p.getY(), p.getZ());
    }

    private void applySafeBrake(Minecraft mc, LocalPlayer player) {
        Vec3 v = player.getDeltaMovement();
        double speed = Math.hypot(v.x, v.z);
        int cmdFwd = 0;
        int cmdStr = 0;
        if (speed > 0.035) {
            double rad = Math.toRadians(player.getYRot());
            double fwdX = -Math.sin(rad);
            double fwdZ = Math.cos(rad);
            double leftX = Math.cos(rad);
            double leftZ = Math.sin(rad);
            double velFwd = v.x * fwdX + v.z * fwdZ;
            double velLeft = v.x * leftX + v.z * leftZ;
            if (velFwd > 0.025) cmdFwd = -1;
            else if (velFwd < -0.025) cmdFwd = 1;
            if (velLeft > 0.025) cmdStr = -1;
            else if (velLeft < -0.025) cmdStr = 1;
        }
        applyMoveKeys(mc, player, cmdFwd, cmdStr, false, true);
    }

    private void triggerJump(Minecraft mc, LocalPlayer player, boolean sprint) {
        if (sprint && playerParams.canSprint) {
            player.setSprinting(true);
            setKeySprint(mc, true);
        }
        setKeyShift(mc, false);
        setKeyJump(mc, true);
        jumpCooldownTicks = 3;
        state = State.JUMP_TRIGGER;
    }

    private void setCameraGoal(LocalPlayer player, float targetYaw, Vec3 lookTarget) {
        this.goalYaw = targetYaw;
        if (config.autoPitch && lookTarget != null) {
            float desired = PhysicsEngine.pitchTo(
                    player.getX(), player.getY() + 1.62, player.getZ(),
                    lookTarget.x, lookTarget.y, lookTarget.z
            );
            this.goalPitch = Mth.clamp(desired, -15.0f, 34.0f);
        } else {
            this.goalPitch = player.getXRot();
        }
        this.hasCameraGoal = true;
    }

    private void applyMoveKeys(
            Minecraft mc,
            LocalPlayer player,
            int forward,
            int strafe,
            boolean sprint,
            boolean sneak
    ) {
        setKeyUp(mc, forward > 0);
        setKeyDown(mc, forward < 0);
        setKeyLeft(mc, strafe > 0);
        setKeyRight(mc, strafe < 0);
        setKeyShift(mc, sneak);

        boolean wantSprint = sprint && forward > 0 && !sneak && playerParams.canSprint;
        setKeySprint(mc, wantSprint);
        if (wantSprint) {
            player.setSprinting(true);
        }
    }

    private void setKeyUp(Minecraft mc, boolean down) {
        if (down) { mc.options.keyUp.setDown(true); modUp = true; }
        else if (modUp) { mc.options.keyUp.setDown(false); modUp = false; }
    }

    private void setKeyDown(Minecraft mc, boolean down) {
        if (down) { mc.options.keyDown.setDown(true); modDown = true; }
        else if (modDown) { mc.options.keyDown.setDown(false); modDown = false; }
    }

    private void setKeyLeft(Minecraft mc, boolean down) {
        if (down) { mc.options.keyLeft.setDown(true); modLeft = true; }
        else if (modLeft) { mc.options.keyLeft.setDown(false); modLeft = false; }
    }

    private void setKeyRight(Minecraft mc, boolean down) {
        if (down) { mc.options.keyRight.setDown(true); modRight = true; }
        else if (modRight) { mc.options.keyRight.setDown(false); modRight = false; }
    }

    private void setKeyJump(Minecraft mc, boolean down) {
        if (down) { mc.options.keyJump.setDown(true); modJump = true; }
        else if (modJump) { mc.options.keyJump.setDown(false); modJump = false; }
    }

    private void setKeyShift(Minecraft mc, boolean down) {
        if (down) { mc.options.keyShift.setDown(true); modShift = true; }
        else if (modShift) { mc.options.keyShift.setDown(false); modShift = false; }
    }

    private void setKeySprint(Minecraft mc, boolean down) {
        if (down) { mc.options.keySprint.setDown(true); modSprint = true; }
        else if (modSprint) { mc.options.keySprint.setDown(false); modSprint = false; }
    }

    public void releaseAllModKeys(Minecraft mc) {
        setKeyUp(mc, false);
        setKeyDown(mc, false);
        setKeyLeft(mc, false);
        setKeyRight(mc, false);
        setKeyJump(mc, false);
        setKeyShift(mc, false);
        setKeySprint(mc, false);
        settleTicks = 0;
        alignTicks = 0;
        sprintTicks = 0;
    }
}
