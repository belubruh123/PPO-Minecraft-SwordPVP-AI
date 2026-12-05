package dev.swordai.client;

import dev.swordai.OwnSwing;
import dev.swordai.SwordAi;
import dev.swordai.core.config.Config;
import dev.swordai.core.env.*;
import dev.swordai.core.league.*;
import dev.swordai.core.rl.*;
import dev.swordai.core.vision.ViewGeometry;
import dev.swordai.mixin.LivingEntityAccessor;
import dev.swordai.server.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Blocks;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * Staged rule-free league training (/swordai school) and dual-kit paired evaluation (/swordai school check):
 * Stage 2-5 = Pure Sword (distilled -> GRU -> VPT IDM + Human-KL -> MoveSearch);
 * Stage 6 = SMP Phase 1 Generalist (AlphaStar Pointer + 4-Expert MoE + 256-GRU + 5x5 Terrain + Sword/Axe/Shield/Gaps + randomized hotbar + terraced arena).
 */
final class LeagueSession implements AgentSession {
	enum Mode { TRAIN, CHECK }

	private static final int ROLLOUT = 4096, SWORD_MAX_EP_TICKS = 600, SMP_MAX_EP_TICKS = 1100, SMP_FULL_MAX_EP_TICKS = 1500, SETTLE = 4, SEARCH_EVERY = 25;
	private static final int SNAP_EVERY = 8, STAGE5_SNAP_EVERY = 25, DUEL_SYNC_EVERY = 200, MILESTONE_EVERY = 300, PRIOR_REFRESH_EVERY = 400, MAX_MILESTONES = 24;
	private static final float PRIOR_KL = 0.02f, STAGE4_PRIOR_KL = 0.015f, HUMAN_STYLE_KL = 0.12f;

	private final Minecraft mc;
	private final MinecraftServer server;
	private final Mode mode;
	private final int stage;
	private final Config cfg;
	private final FrameGrabber grabber = new FrameGrabber();
	private final Observer observer = new Observer();
	private final SessionClock clock = new SessionClock();
	private final StepFacts facts = new StepFacts();
	private final AimMotor motor;
	private final Obs obs = new Obs(), prevObs = new Obs();
	private final LeagueLearner.Decision dec = new LeagueLearner.Decision(), prevDec = new LeagueLearner.Decision();
	private final int[] lastAction = new int[ActionSpace.HEADS];
	private final Random rng = new Random();
	private final RoundRecorder recorder = new RoundRecorder();

	private final LeagueLearner learner;
	private final SwordNet priorNet, selfNet, netA, netB, swordMasterAnchor;
	private final SwordNet.Workspace wsA, wsB;
	private final League league = new League();
	private final InverseDynamics idm = new InverseDynamics(7L);
	private final HumanImitation humans = new HumanImitation();
	private final MoveSearch moveSearch = new MoveSearch();
	private final LeaguePilots.ExploiterPilot exploiter, humanChallenger;
	private final ObsMemory memCheck = new ObsMemory();
	private final List<CheckOpp> checkPool;
	private final Path benchDirA, benchDirB;

	private League.Match currentMatch;
	private EpisodePlan.KitMode currentKit = EpisodePlan.KitMode.SWORD_ONLY;
	private MoveSearch.SearchJob activeSearch;
	private int searchTick, checkPair, waitingEp, expectedPutBack, settleLeft, epTicks, epDone, activeLag, badUpdates, lowRamHits;
	private int ownCombo, oppCombo, critChain, ownSwingsSeen = OwnSwing.count();
	private int statClose, statOnBody, statClicks, statLowChg, statWhiffs, statSwings;
	private int statSmpTicks, statSlotSw, statSwapPanic, statShieldTicks, statUseFlips, statUseRuns, statUseRunTicks, statShieldBlocks, statAxeBreaks, statGapsEaten, statPotsUsed;
	private int statPearls, statGoodPearls, statBadPearls, statWebs, statWebHits, statBlocks, statRefills, statTotemPops, statBadTurns, statOffSteak, statLedgeTicks, statLedgeJumps;
	private final int[] chkClose = new int[2], chkOnBody = new int[2], chkClicks = new int[2], chkLowChg = new int[2], chkWhiffs = new int[2];
	private final int[] chkSmpTicks = new int[2], chkSlotSw = new int[2], chkSwapPanic = new int[2], chkShieldTicks = new int[2];
	private final int[] chkUseFlips = new int[2], chkUseRuns = new int[2], chkUseRunTicks = new int[2], chkShieldBlocks = new int[2], chkAxeBreaks = new int[2], chkGapsEaten = new int[2], chkPotsUsed = new int[2];
	private final int[] chkPearls = new int[2], chkGoodPearls = new int[2], chkBadPearls = new int[2], chkWebs = new int[2], chkWebHits = new int[2], chkBlocks = new int[2], chkRefills = new int[2], chkTotemPops = new int[2], chkBadTurns = new int[2], chkOffSteak = new int[2], chkLedgeTicks = new int[2], chkLedgeJumps = new int[2];
	private int lastSwapTick = -100, useRunLen, prevPotions, prevPearls, prevWebs, prevBlocks, prevTotems, prevHotbarHeals, prevBackpackHeals, lockHotbarTicksLeft, prevHeadMask = ActionSpace.PHASE1_HEADS;
	private float searchStartMyHp, searchStartBotHp, prevPhi, epDealt, epTaken, turnYaw, turnPitch, prevAbsorption, prevBotShieldCd;
	private float prevMyEffHp = 20f, prevDist = 4f, prevPitchDeg, prevPitchBeforeAct, prevYawTurnDeg, prevOwnSpeed, prevOwnStrength, prevOwnFireRes, prevHunger = 1f;
	private float emaAim = 0.88f, emaLow = 0.05f, emaWhf = 0.05f, emaSwWr = 0.50f, emaSmpWr = 0.50f;
	private boolean checkSideB, stopped, arenaRequested, resetPending, waitingPutBack, hasPrev, actedThisTick, clicked, usingItem, prevUseItem, clickResolved, humansBuiltWithIdm, phaseBAnnounced;
	private boolean oppWasBlockingOnSwing, prevHeldHealPot, prevHeldSpeedPot, prevHeldStrengthPot, prevHeldFireResPot, prevHeldSplashPot;
	private boolean prevHeldSword, prevHeldAxe, prevHeldGap, prevHeldPearl, prevHeldWeb, prevHeldBlock, prevOffhandSteakEat, prevPressedInvOpen, prevPressedInvClose, prevRefilledThisTick;
	private boolean prevSwitchedSlot, prevSwungSwordIntoShield;
	private int lastAxeBreakTick = -1000;
	private final SkillShaping.Events shapeEv = new SkillShaping.Events();
	private final SkillShaping.EpisodeBudget shapeBudget = new SkillShaping.EpisodeBudget();
	private final int[] prevDemoAction = new int[ActionSpace.HEADS];
	private float prevDemoWeight;
	private String checkOppName = "";
	private long totalTicks;
	private final long startedMs = System.currentTimeMillis();

	private record CheckOpp(String name, League.SparStyle spar, HumanImitation.HumanPolicy human, SwordNet net,
			EpisodePlan.KitMode kit, boolean terraced) {}

	LeagueSession(Minecraft mc, Mode mode) throws IOException {
		this.mc = mc; this.server = mc.getSingleplayerServer(); this.mode = mode;
		this.stage = SwordFiles.readLeagueStage(); this.cfg = SwordFiles.loadConfig(); this.motor = new AimMotor(cfg.aimResponse);
		Path ckpt = SwordFiles.schoolCheckpoint(), base = SwordFiles.baselineCheckpoint(), prior = SwordFiles.priorCheckpoint();
		Path swMasterPath = SwordFiles.anchorsDir().resolve("sword-master.bin");
		this.swordMasterAnchor = Files.exists(swMasterPath) ? LeagueLearner.loadActorOnly(swMasterPath) : null;
		if (swordMasterAnchor != null) swordMasterAnchor.gruEnabled = swordMasterAnchor.gruWeightNorm() > 0f;

		if (mode == Mode.TRAIN) {
			learner = new LeagueLearner(ROLLOUT, System.nanoTime());
			learner.ppo.enableParallel(learner.actor, learner.critic);
			if (Files.exists(ckpt)) learner.load(ckpt); else if (Files.exists(base)) learner.load(base);
			learner.setGruEnabled(stage >= 3);
			Path livePrior = SwordFiles.livePriorCheckpoint();
			boolean useLivePrior = stage == 5 && Files.exists(livePrior)
					&& (!Files.exists(base) || Files.getLastModifiedTime(livePrior).toMillis() > Files.getLastModifiedTime(base).toMillis());
			Path priorPath = useLivePrior ? livePrior : (stage >= 4 && Files.exists(base)) ? base : prior;
			priorNet = Files.exists(priorPath) ? LeagueLearner.loadActorOnly(priorPath) : null;
			if (priorNet != null) priorNet.gruEnabled = priorNet.gruWeightNorm() > 0f;
			selfNet = new SwordNet(2L); selfNet.gruEnabled = learner.actor.gruEnabled;
			LeagueLearner.copyWeights(learner.actor, selfNet);
			selfNet.params.dropOptimizerState();
			int loadedPool = 0;
			try { loadedPool = league.loadPool(SwordFiles.leaguePoolDir()); } catch (IOException ignored) {}
			if (loadedPool == 0) addAndPersistSnapshot("start", learner.actor);

			InverseDynamics logIdm = stage >= 4 ? idm : null;
			LeagueLearner expL = new LeagueLearner(2048, System.nanoTime() ^ 0x55AA55AAL);
			if (Files.exists(SwordFiles.exploiterCheckpoint())) { try { expL.load(SwordFiles.exploiterCheckpoint()); } catch (IOException ignored) {} }
			else LeagueLearner.copyWeights(learner.actor, expL.actor);
			expL.setGruEnabled(stage >= 3);
			exploiter = new LeaguePilots.ExploiterPilot(expL, priorNet, cfg.aimResponse, logIdm);

			if (stage >= 4) {
				try { idm.load(SwordFiles.idmCheckpoint()); } catch (IOException ignored) {}
				int synced = SwordFiles.syncExternalDuels();
				int nReal = humans.loadDirectory(SwordFiles.realFightsDir());
				if (nReal > 0) {
					humans.buildFromRealRounds(idm, 42L);
					league.setHumanOpponents(humans.opponents());
					humansBuiltWithIdm = idm.trainedSteps() >= 2048;
				}
				LeagueLearner humL = new LeagueLearner(2048, System.nanoTime() ^ 0x33CC33CCL);
				if (Files.exists(SwordFiles.humanChallengerCheckpoint())) { try { humL.load(SwordFiles.humanChallengerCheckpoint()); } catch (IOException ignored) {} }
				else LeagueLearner.copyWeights(learner.actor, humL.actor);
				humL.setGruEnabled(stage >= 3);
				humanChallenger = new LeaguePilots.ExploiterPilot(humL, priorNet, cfg.aimResponse, logIdm);
				if (!humans.opponents().isEmpty()) humanChallenger.setStylePrior(humans.opponents().get(0), HUMAN_STYLE_KL);
				SwordAi.LOGGER.info("League Stage {}: {} real rounds (+{} synced) -> {} clusters, pool={} snaps, prior={} (smpPrior={}), swordMaster={}",
						stage, nReal, synced, humans.opponents().size(), league.snapshotCount(), priorPath.getFileName(),
						priorNet != null && LeagueLearner.hasSmpWeights(priorNet), swordMasterAnchor != null);
			} else {
				humanChallenger = null;
			}
			netA = netB = null; wsA = wsB = null; checkPool = List.of(); benchDirA = benchDirB = null;
		} else {
			if (!Files.exists(ckpt)) throw new IOException("no candidate checkpoint at " + ckpt);
			if (!Files.exists(base)) throw new IOException("no baseline checkpoint at " + base);
			netA = LeagueLearner.loadActorOnly(ckpt); netB = LeagueLearner.loadActorOnly(base);
			wsA = netA.newWorkspace(); wsB = netB.newWorkspace();
			learner = null; priorNet = selfNet = null; exploiter = humanChallenger = null;
			try { idm.load(SwordFiles.idmCheckpoint()); } catch (IOException ignored) {}
			humans.loadDirectory(SwordFiles.realFightsDir()); humans.buildFromRealRounds(idm, 42L);
			List<CheckOpp> pool = new ArrayList<>();
			if (stage >= 8) {
				// Stage 8 3-way honest check (16 slots): Pure Sword (4) + Pot PvP w/ offhand Steak (6) + True Prot-IV SMP w/ Speed/Strength/FireRes/Gaps & terraced ledges (6)
				pool.add(new CheckOpp("sword-baseline", null, null, netB, EpisodePlan.KitMode.SWORD_ONLY, false));
				if (swordMasterAnchor != null) pool.add(new CheckOpp("sword-master", null, null, swordMasterAnchor, EpisodePlan.KitMode.SWORD_ONLY, false));
				var hps = humans.opponents();
				if (!hps.isEmpty()) {
					var h = hps.get(0);
					String c = h.name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", "-").replaceAll("^-|-$", "");
					pool.add(new CheckOpp("sword-human-" + (c.isEmpty() ? "real" : c), null, h, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				pool.add(new CheckOpp("sword-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));

				for (int i = 0; i < 3; i++) pool.add(new CheckOpp("pot-baseline", null, null, netB, EpisodePlan.KitMode.POT_PVP, i == 2));
				pool.add(new CheckOpp("pot-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.POT_PVP, false));
				pool.add(new CheckOpp("pot-combo-player", League.SparStyle.COMBO_PLAYER, null, null, EpisodePlan.KitMode.POT_PVP, true));
				pool.add(new CheckOpp("pot-mixer", League.SparStyle.MIXER, null, null, EpisodePlan.KitMode.POT_PVP, false));

				for (int i = 0; i < 3; i++) pool.add(new CheckOpp("smp-baseline", null, null, netB, EpisodePlan.KitMode.SMP_FULL, i % 2 == 1));
				pool.add(new CheckOpp("smp-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SMP_FULL, true));
				pool.add(new CheckOpp("smp-combo-player", League.SparStyle.COMBO_PLAYER, null, null, EpisodePlan.KitMode.SMP_FULL, true));
				pool.add(new CheckOpp("smp-mixer", League.SparStyle.MIXER, null, null, EpisodePlan.KitMode.SMP_FULL, true));
			} else if (stage >= 7) {
				// Stage 7 3-way honest check (16 slots): Pure Sword (6) + SMP Phase 1 (4) + SMP Full w/ Pearls/Webs/Totems/Food (6)
				for (int i = 0; i < 2; i++) pool.add(new CheckOpp("sword-baseline", null, null, netB, EpisodePlan.KitMode.SWORD_ONLY, false));
				if (swordMasterAnchor != null) {
					for (int i = 0; i < 2; i++) pool.add(new CheckOpp("sword-master", null, null, swordMasterAnchor, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				var hps = humans.opponents();
				if (!hps.isEmpty()) {
					var h = hps.get(0);
					String c = h.name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", "-").replaceAll("^-|-$", "");
					pool.add(new CheckOpp("sword-human-" + (c.isEmpty() ? "real" : c), null, h, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				pool.add(new CheckOpp("sword-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));

				for (int i = 0; i < 2; i++) pool.add(new CheckOpp("smp-baseline", null, null, netB, EpisodePlan.KitMode.SMP_PHASE1, i == 1));
				pool.add(new CheckOpp("smp-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SMP_PHASE1, false));
				pool.add(new CheckOpp("smp-mixer", League.SparStyle.MIXER, null, null, EpisodePlan.KitMode.SMP_PHASE1, true));

				for (int i = 0; i < 3; i++) pool.add(new CheckOpp("full-baseline", null, null, netB, EpisodePlan.KitMode.SMP_FULL, i % 2 == 1));
				pool.add(new CheckOpp("full-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SMP_FULL, false));
				pool.add(new CheckOpp("full-combo-player", League.SparStyle.COMBO_PLAYER, null, null, EpisodePlan.KitMode.SMP_FULL, true));
				pool.add(new CheckOpp("full-mixer", League.SparStyle.MIXER, null, null, EpisodePlan.KitMode.SMP_FULL, true));
			} else if (stage >= 6) {
				// Dual-kit honest check: 50% Pure Sword (random slot, verifying zero regression vs sword-master) + 50% SMP Phase 1 (random slots + terraces)
				for (int i = 0; i < 2; i++) pool.add(new CheckOpp("sword-baseline", null, null, netB, EpisodePlan.KitMode.SWORD_ONLY, false));
				if (swordMasterAnchor != null) {
					for (int i = 0; i < 2; i++) pool.add(new CheckOpp("sword-master", null, null, swordMasterAnchor, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				var hps = humans.opponents();
				for (int i = 0; i < 2 && !hps.isEmpty(); i++) {
					var h = hps.get(i % hps.size());
					String c = h.name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", "-").replaceAll("^-|-$", "");
					pool.add(new CheckOpp("sword-human-" + (c.isEmpty() ? "real" : c), null, h, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				pool.add(new CheckOpp("sword-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				pool.add(new CheckOpp("sword-jump-critter", League.SparStyle.JUMP_IN_CRITTER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));

				// SMP Phase 1 kit slots (half flat, half 1-block terraced arena, randomized hotbar order!)
				for (int i = 0; i < 4; i++) pool.add(new CheckOpp("smp-baseline", null, null, netB, EpisodePlan.KitMode.SMP_PHASE1, i % 2 == 1));
				pool.add(new CheckOpp("smp-crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SMP_PHASE1, false));
				pool.add(new CheckOpp("smp-jump-critter", League.SparStyle.JUMP_IN_CRITTER, null, null, EpisodePlan.KitMode.SMP_PHASE1, true));
				pool.add(new CheckOpp("smp-combo-player", League.SparStyle.COMBO_PLAYER, null, null, EpisodePlan.KitMode.SMP_PHASE1, false));
				pool.add(new CheckOpp("smp-mixer", League.SparStyle.MIXER, null, null, EpisodePlan.KitMode.SMP_PHASE1, true));
			} else {
				for (int i = 0; i < 4; i++) pool.add(new CheckOpp("baseline", null, null, netB, EpisodePlan.KitMode.SWORD_ONLY, false));
				Path ancDir = SwordFiles.anchorsDir();
				if (Files.isDirectory(ancDir)) {
					try (var s = Files.list(ancDir)) {
						for (Path p : s.filter(f -> f.getFileName().toString().endsWith(".bin")).sorted().toList()) {
							try {
								String tag = p.getFileName().toString().replaceFirst("\\.bin$", "").toLowerCase(Locale.ROOT)
										.replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
								pool.add(new CheckOpp("anchor-" + (tag.isEmpty() ? "fixed" : tag), null, null, LeagueLearner.loadActorOnly(p), EpisodePlan.KitMode.SWORD_ONLY, false));
							} catch (IOException ignored) {}
						}
					}
				}
				var hps = humans.opponents();
				for (int i = 0; i < 4 && !hps.isEmpty(); i++) {
					var h = hps.get(i % hps.size());
					String c = h.name.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", "-").replaceAll("^-|-$", "");
					pool.add(new CheckOpp("human-" + (c.isEmpty() ? "real" : c), null, h, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				try { league.loadPool(SwordFiles.leaguePoolDir()); } catch (IOException ignored) {}
				for (League.Snapshot hs : league.hardestHumanSnapshots(2)) {
					String tag = hs.id.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
					pool.add(new CheckOpp("rl-" + (tag.isEmpty() ? "hum" : tag), null, null, hs.net, EpisodePlan.KitMode.SWORD_ONLY, false));
				}
				pool.add(new CheckOpp("crit-spammer", League.SparStyle.CRIT_SPAMMER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				pool.add(new CheckOpp("jump-in-critter", League.SparStyle.JUMP_IN_CRITTER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				pool.add(new CheckOpp("combo-player", League.SparStyle.COMBO_PLAYER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));
				pool.add(new CheckOpp("mixer", League.SparStyle.MIXER, null, null, EpisodePlan.KitMode.SWORD_ONLY, false));
			}
			checkPool = pool; benchDirA = SwordFiles.benchDir().resolve("A"); benchDirB = SwordFiles.benchDir().resolve("B");
			Files.deleteIfExists(benchDirA.resolve("DONE"));
			Files.deleteIfExists(benchDirB.resolve("DONE"));
		}

		boolean fast = cfg.trainSpeed > 1f;
		int visFov = Math.min(cfg.visionFov, cfg.fov);
		float crop = ViewGeometry.cropFor(visFov, cfg.fov);
		OptionsGuard.apply(mc, cfg.fov, fast);
		if (fast) { WindowGuard.shrink(mc, crop, cfg.speedWindowRows); SwordAiClient.setTickMillis(50f / cfg.trainSpeed); }
		ViewGeometry.setFov(visFov); grabber.setCrop(crop); grabber.setSpeed(cfg.trainSpeed); grabber.setEnabled(true);
		KeyedSkin.setTarget(null); KeyedSkin.setShowReal(false); KeyedSkin.setActive(true);

		UUID meId = mc.player.getUUID();
		server.execute(() -> {
			ArenaServer.start(server, meId, cfg);
			if (mode == Mode.TRAIN && stage >= 4) ArenaServer.setInverseDynamics(idm);
			if (fast) ArenaServer.setSpeed(cfg.trainSpeed);
		});
		arenaRequested = true;
	}

	String startLine() {
		return mode == Mode.TRAIN
				? String.format(Locale.ROOT, "League training started (Stage %d, GRU256=%s, MoE=4, humans=%d, steps=%d).", stage, stage >= 3, humans.opponents().size(), learner.totalSteps)
				: String.format(Locale.ROOT, "Paired check started (A=%s vs B=%s, %d pool slots, stage %d).", SwordFiles.schoolCheckpoint().getFileName(), SwordFiles.baselineCheckpoint().getFileName(), checkPool.size(), stage);
	}

	@Override public boolean stopped() { return stopped; }
	@Override public boolean inControl() { return !stopped && (mc.screen == null || mc.screen instanceof InventoryScreen); }
	@Override public boolean wantsUseItem() { return usingItem; }
	@Override public boolean requestDebugDump() { return false; }
	@Override public String describe() { return mode == Mode.TRAIN ? ("league stage " + stage) : ("paired check pair " + checkPair); }
	@Override public void endTick() {
		if (stopped || !clicked || clickResolved) return;
		clickResolved = true;
		int made = OwnSwing.count();
		boolean hit = made != ownSwingsSeen;
		String kind = hit ? OwnSwing.lastKind() : "miss";
		if (hit) {
			ownSwingsSeen = made; statSwings++;
			if (oppWasBlockingOnSwing) observer.body().noteOpponentShieldBroken();
		} else {
			statWhiffs++; if (mode == Mode.CHECK) chkWhiffs[checkSideB ? 1 : 0]++;
		}
		if (mode == Mode.CHECK) recorder.swing(kind);
	}
	@Override public void worldDrawn() { if (!stopped && (mc.screen == null || mc.screen instanceof InventoryScreen)) grabber.worldDrawn(mc); }
	@Override public float viewYawLag(float pt) { return -(1f - pt) * turnYaw; }
	@Override public float viewPitchLag(float pt) { return -(1f - pt) * turnPitch; }

	@Override
	public void tick() {
		if (stopped) return;
		actedThisTick = false; turnYaw = turnPitch = 0f;
		LocalPlayer me = mc.player;
		if (me == null || mc.level == null) { stop("left the world"); return; }
		if (mc.screen != null && !(mc.screen instanceof InventoryScreen)) { AgentController.release(mc); return; }
		Truth truth = ArenaServer.truth();
		if (truth.error() != null) { stop("arena error: " + truth.error()); return; }
		if (!truth.active() || !truth.botReady() || truth.botUuid() == null) return;
		Player bot = mc.level.getPlayerByUUID(truth.botUuid()); if (bot == null) return;
		SeenLag.follow(bot.getUUID());
		boolean activeFight = !resetPending && !waitingPutBack && settleLeft == 0 && !arenaRequested;
		SeenLag.tick(activeFight);

		if (resetPending) { if (truth.episodeId() == waitingEp) return; resetPending = false; settleLeft = SETTLE; }
		if (waitingPutBack) {
			if (ArenaServer.scenesPutBack < expectedPutBack) return;
			waitingPutBack = false;
			MoveSearch.Moment m = activeSearch != null ? activeSearch.moment
					: (currentMatch != null ? currentMatch.startMoment : null);
			if (m != null) {
				((LivingEntityAccessor) me).swordai$setAttackStrengthTicker(SceneRecorder.agentTicker(m.arenaState));
				me.setSprinting(m.arenaState[13] > 0.5);
				int cat = SceneRecorder.agentItemCat(m.arenaState);
				if (cat > 0) {
					int idx = InventoryObs.findHotbarSlot(me, cat);
					if (idx >= 0) me.getInventory().setSelectedSlot(idx);
				} else if (cat == 0) {
					for (int i = 0; i < ObsSpec.HOTBAR_SLOTS; i++) {
						if (me.getInventory().getItem(i).isEmpty()) { me.getInventory().setSelectedSlot(i); break; }
					}
				}
				if (learner != null) learner.restoreMemory(m.hist, m.seen, m.hPrev);
			}
			return;
		}
		if (settleLeft > 0) {
			AgentController.release(mc);
			if (--settleLeft == 0 && (activeSearch != null || (currentMatch != null && currentMatch.startMoment != null))) {
				expectedPutBack = ArenaServer.scenesPutBack + 1; waitingPutBack = true; server.execute(ArenaServer::putBackScene);
			}
			return;
		}
		if (arenaRequested) { arenaRequested = false; requestNextEpisode(truth); return; }
		Opponents.keepView(mc, me);
		if (!observer.capture(grabber)) return;

		CombatLog.drain(facts);
		boolean koD = facts.koDealt, koT = facts.koTaken, dNow = facts.damageDealt > 0f, tNow = facts.damageTaken > 0f, dCrit = facts.critDealt;
		epDealt += facts.damageDealt; epTaken += facts.damageTaken;
		if (dNow) { clock.hitDealt(); ownCombo++; oppCombo = 0; critChain = dCrit ? critChain + 1 : 0; }
		if (tNow) { clock.hitTaken(); oppCombo++; ownCombo = 0; critChain = 0; }
		clock.tick();
		observer.body().updateExchange(dNow, dCrit, tNow);
		// Exact ground-truth SMP X-Ray telemetry (pure policy only: exclude forced MoveSearch macro rollouts!)
		int si = checkSideB ? 1 : 0;
		boolean purePolicy = activeSearch == null;
		if (purePolicy && facts.shieldBlocks > 0) {
			statShieldBlocks += facts.shieldBlocks; if (mode == Mode.CHECK) chkShieldBlocks[si] += facts.shieldBlocks;
		}
		float absNow = me.getAbsorptionAmount();
		boolean gapDoneNow = purePolicy && absNow > prevAbsorption + 1.0f;
		if (gapDoneNow) {
			statGapsEaten++; if (mode == Mode.CHECK) chkGapsEaten[si]++;
		}
		prevAbsorption = absNow;
		int potsNow = InventoryObs.countPotions(me);
		boolean potUsedNow = purePolicy && epTicks > 0 && prevPotions > potsNow;
		if (potUsedNow) {
			int used = prevPotions - potsNow;
			statPotsUsed += used; if (mode == Mode.CHECK) chkPotsUsed[si] += used;
		}
		prevPotions = potsNow;
		observer.fillGeometry(facts, me, bot);
		int pearlsNow = InventoryObs.countPearls(me);
		boolean pearlThrownNow = purePolicy && epTicks > 0 && prevPearls > pearlsNow;
		float meEffHpNow = me.getHealth() + me.getAbsorptionAmount();
		if (pearlThrownNow) {
			int thrown = prevPearls - pearlsNow;
			statPearls += thrown; if (mode == Mode.CHECK) chkPearls[si] += thrown;
			boolean goodEscape = prevMyEffHp <= 13.5f && Math.abs(facts.yawErrDeg) >= 95f && observer.body().rayCenter >= 0.24f
					&& prevPitchDeg >= -40f && prevPitchDeg <= 30f;
			boolean goodChase = prevMyEffHp >= 13.0f && facts.reachDist >= 9.5f && Math.abs(facts.yawErrDeg) <= 30f
					&& observer.body().rayCenter >= 0.28f;
			if (goodEscape || goodChase) {
				statGoodPearls += thrown; if (mode == Mode.CHECK) chkGoodPearls[si] += thrown;
			} else {
				statBadPearls += thrown; if (mode == Mode.CHECK) chkBadPearls[si] += thrown;
			}
		}
		prevPearls = pearlsNow;
		int websNow = InventoryObs.countWebs(me);
		boolean webPlacedNow = purePolicy && epTicks > 0 && prevWebs > websNow;
		float webDistToOpp = 99f;
		if (webPlacedNow) {
			int placed = prevWebs - websNow;
			statWebs += placed; if (mode == Mode.CHECK) chkWebs[si] += placed;
			webDistToOpp = nearestWebDistTo(bot);
			if (webDistToOpp <= 2.2f || InventoryObs.isInWeb(bot)) {
				statWebHits += placed; if (mode == Mode.CHECK) chkWebHits[si] += placed;
			}
		}
		prevWebs = websNow;
		int blocksNow = InventoryObs.countBlocks(me);
		boolean blockPlacedNow = purePolicy && epTicks > 0 && prevBlocks > blocksNow;
		boolean blockBetween = false;
		if (blockPlacedNow) {
			int placed = prevBlocks - blocksNow;
			statBlocks += placed; if (mode == Mode.CHECK) chkBlocks[si] += placed;
			blockBetween = hasCobbleBetween(me, bot);
		}
		prevBlocks = blocksNow;
		int totemsNow = InventoryObs.countTotems(me);
		if (purePolicy && epTicks > 0 && prevTotems > totemsNow) {
			int popped = prevTotems - totemsNow;
			statTotemPops += popped; if (mode == Mode.CHECK) chkTotemPops[si] += popped;
		}
		prevTotems = totemsNow;
		int hotbarHealsNow = InventoryObs.countHotbarHeals(me);
		int backpackHealsNow = InventoryObs.countBackpackHeals(me);
		// Strictly require backpack heal count to DROP while hotbar heal count RISES (zero F-swap offhand farming!).
		boolean refilledNow = purePolicy && epTicks > 0 && backpackHealsNow < prevBackpackHeals && hotbarHealsNow > prevHotbarHeals;
		if (refilledNow) {
			statRefills++; if (mode == Mode.CHECK) chkRefills[si]++;
		}
		prevHotbarHeals = hotbarHealsNow;
		prevBackpackHeals = backpackHealsNow;
		float botCdNow = truth.botShieldCd();
		boolean axeBrokeNow = botCdNow > prevBotShieldCd + 0.5f;
		if (axeBrokeNow) {
			lastAxeBreakTick = epTicks;
			observer.body().noteOpponentShieldBroken();
			if (purePolicy) { statAxeBreaks++; if (mode == Mode.CHECK) chkAxeBreaks[si]++; }
		}
		prevBotShieldCd = botCdNow;
		// Early-release Lock-In-Hand the instant the sub-skill executes so agent draws Sword and wins the round!
		if (lockHotbarTicksLeft > 0 && (gapDoneNow || potUsedNow || pearlThrownNow || webPlacedNow || blockPlacedNow || axeBrokeNow
				|| (epTicks > 2 && InventoryObs.isSword(me.getMainHandItem())))) {
			lockHotbarTicksLeft = 0;
		}
		if (purePolicy && isSmpKit()) {
			statSmpTicks++; if (mode == Mode.CHECK) chkSmpTicks[si]++;
			if (me.isBlocking() || (me.isUsingItem() && InventoryObs.isShield(me.getUseItem()))) {
				statShieldTicks++; if (mode == Mode.CHECK) chkShieldTicks[si]++;
			}
			// Anti-WTF Turn-Around Guard: flag turning > 120 deg away while healthy (>= 14 effHP) & in close melee (< 4.5 blocks)!
			if (epTicks > 8 && !me.isUsingItem() && meEffHpNow >= 14f
					&& facts.reachDist < 4.5f && Math.abs(facts.yawErrDeg) > 120f) {
				statBadTurns++; if (mode == Mode.CHECK) chkBadTurns[si]++;
			}
		}
		boolean invOpen = mc.screen instanceof InventoryScreen;
		boolean canRefill = stage >= 9 && isSmpKit()
				&& (invOpen || (backpackHealsNow > 0 && InventoryObs.hasEmptyHotbarSlot(me)));
		int baseMask = canRefill ? ActionSpace.ALL_HEADS : ActionSpace.PHASE1_HEADS;
		int stepMask = (mode == Mode.TRAIN && lockHotbarTicksLeft > 0)
				? (baseMask & ~(1 << ActionSpace.HOTBAR_SLOT) & ~(1 << ActionSpace.OFFHAND_SWAP))
				: baseMask;
		observer.fillObs(obs, me, bot, truth, facts, hasPrev ? lastAction : null, stepMask, clock, motor);

		BodyState bNow = observer.body();
		float shapeR = 0f;
		if (mode == Mode.TRAIN && stage >= 9 && isSmpKit() && hasPrev && activeSearch == null) {
			shapeEv.clear();
			shapeEv.epTick = epTicks;
			shapeEv.multiKit = true;
			shapeEv.oppShieldUp = truth.botShieldUp();
			shapeEv.oppInWeb = InventoryObs.isInWeb(bot);
			shapeEv.ownInWeb = bNow.ownInWeb;
			shapeEv.ownOnFire = bNow.ownOnFire;
			shapeEv.ownUsing = me.isUsingItem();
			shapeEv.holdingShield = me.isBlocking() || (me.isUsingItem() && InventoryObs.isShield(me.getUseItem()));
			shapeEv.invOpen = invOpen;
			shapeEv.pressedInvOpen = prevPressedInvOpen;
			shapeEv.pressedInvClose = prevPressedInvClose;
			shapeEv.switchedSlot = prevSwitchedSlot;
			shapeEv.swungSwordIntoShield = prevSwungSwordIntoShield;
			shapeEv.justBrokeShield = (epTicks - lastAxeBreakTick) <= 10;
			int prlSl = InventoryObs.findHotbarSlot(me, ObsSpec.SF_PEARL);
			shapeEv.pearlReady = prlSl >= 0 && !me.getCooldowns().isOnCooldown(me.getInventory().getItem(prlSl));
			shapeEv.heldSword = prevHeldSword;
			shapeEv.heldAxe = prevHeldAxe;
			shapeEv.heldGap = prevHeldGap;
			shapeEv.heldHealPot = prevHeldHealPot;
			shapeEv.heldSpeedPot = prevHeldSpeedPot;
			shapeEv.heldStrengthPot = prevHeldStrengthPot;
			shapeEv.heldFireResPot = prevHeldFireResPot;
			shapeEv.heldSplashPot = prevHeldSplashPot;
			shapeEv.heldPearl = prevHeldPearl;
			shapeEv.heldWeb = prevHeldWeb;
			shapeEv.heldBlock = prevHeldBlock;
			shapeEv.offhandSteakEat = prevOffhandSteakEat;
			shapeEv.axeBrokeNow = axeBrokeNow;
			shapeEv.gapDoneNow = gapDoneNow;
			shapeEv.healPotUsedNow = potUsedNow && prevHeldHealPot;
			shapeEv.speedPotUsedNow = potUsedNow && prevHeldSpeedPot;
			shapeEv.strengthPotUsedNow = potUsedNow && prevHeldStrengthPot;
			shapeEv.fireResPotUsedNow = potUsedNow && prevHeldFireResPot;
			shapeEv.gainedSpeedNow = bNow.ownSpeed > prevOwnSpeed + 0.05f;
			shapeEv.gainedStrengthNow = bNow.ownStrength > prevOwnStrength + 0.05f;
			shapeEv.gainedFireResNow = bNow.ownFireRes > prevOwnFireRes + 0.05f;
			shapeEv.pearlThrownNow = pearlThrownNow;
			shapeEv.webPlacedNow = webPlacedNow;
			shapeEv.blockPlacedNow = blockPlacedNow;
			shapeEv.refilledNow = refilledNow;
			shapeEv.myHp = meEffHpNow;
			shapeEv.prevMyHp = prevMyEffHp;
			shapeEv.oppHp = truth.botHealth();
			shapeEv.dist = facts.reachDist;
			shapeEv.prevDist = prevDist;
			shapeEv.yawErrDeg = facts.yawErrDeg;
			shapeEv.pitchDeg = prevPitchDeg;
			shapeEv.prevPitchDeg = prevPitchBeforeAct;
			shapeEv.yawTurnDeg = prevYawTurnDeg;
			shapeEv.rayCenter = bNow.rayCenter;
			shapeEv.ownSpeed = bNow.ownSpeed;
			shapeEv.ownStrength = bNow.ownStrength;
			shapeEv.ownFireRes = bNow.ownFireRes;
			shapeEv.prevOwnSpeed = prevOwnSpeed;
			shapeEv.prevOwnStrength = prevOwnStrength;
			shapeEv.prevOwnFireRes = prevOwnFireRes;
			shapeEv.hunger = bNow.hunger;
			shapeEv.prevHunger = prevHunger;
			shapeEv.absorption = bNow.absorption;
			shapeEv.ownUseTicks = bNow.ownUseTicks;
			shapeEv.webDistToOpp = webDistToOpp;
			shapeEv.blockBetween = blockBetween;
			shapeEv.hotbarHealPots = InventoryObs.countHotbarHealPots(me);
			shapeEv.hotbarHeals = hotbarHealsNow;
			shapeEv.backpackHeals = backpackHealsNow;
			shapeR = SkillShaping.reward(shapeEv, SkillShaping.scale(learner.critic.params.adamSteps), shapeBudget);
		}
		prevMyEffHp = meEffHpNow;
		prevDist = facts.reachDist;
		prevOwnSpeed = bNow.ownSpeed;
		prevOwnStrength = bNow.ownStrength;
		prevOwnFireRes = bNow.ownFireRes;
		prevHunger = bNow.hunger;
		prevPressedInvOpen = false;
		prevPressedInvClose = false;
		prevRefilledThisTick = false;
		prevSwitchedSlot = false;
		prevSwungSwordIntoShield = false;

		if (mode == Mode.CHECK) tickCheck(me, bot, truth, baseMask, dNow, tNow, koD, koT);
		else if (activeSearch != null) tickSearch(me, truth, koD, koT);
		else tickTrain(me, truth, stepMask, shapeR, dNow, tNow, dCrit, koD, koT);
		totalTicks++;
	}

	private float nearestWebDistTo(Player bot) {
		if (mc.level == null) return 99f;
		if (InventoryObs.isInWeb(bot)) return 0f;
		BlockPos c = bot.blockPosition();
		float best = 99f;
		for (int dx = -2; dx <= 2; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -2; dz <= 2; dz++) {
					BlockPos p = c.offset(dx, dy, dz);
					if (mc.level.getBlockState(p).is(Blocks.COBWEB)) {
						float d = (float) Math.sqrt(bot.distanceToSqr(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5));
						if (d < best) best = d;
					}
				}
			}
		}
		return best;
	}

	private boolean hasCobbleBetween(LocalPlayer me, Player bot) {
		if (mc.level == null) return false;
		double mx = me.getX(), my = me.getY(), mz = me.getZ();
		double bx = bot.getX(), bz = bot.getZ();
		double[] ts = {0.33, 0.50, 0.67};
		for (double t : ts) {
			int x = (int) Math.floor(mx + (bx - mx) * t);
			int z = (int) Math.floor(mz + (bz - mz) * t);
			int y = (int) Math.floor(my + 0.1);
			if (mc.level.getBlockState(new BlockPos(x, y, z)).is(Blocks.COBBLESTONE)
					|| mc.level.getBlockState(new BlockPos(x, y + 1, z)).is(Blocks.COBBLESTONE)) {
				return true;
			}
		}
		return false;
	}

	private boolean isSmpKit() {
		return currentKit != EpisodePlan.KitMode.SWORD_ONLY;
	}

	private int maxEpTicks() {
		return switch (currentKit) {
			case SMP_FULL -> SMP_FULL_MAX_EP_TICKS;
			case POT_PVP, SMP_PHASE1 -> SMP_MAX_EP_TICKS;
			case SWORD_ONLY -> SWORD_MAX_EP_TICKS;
		};
	}

	private boolean isStage8PhaseA() {
		return mode == Mode.TRAIN && stage == 8 && learner != null && learner.critic.params.adamSteps < 7680L;
	}

	private void tickTrain(LocalPlayer me, Truth truth, int stepMask, float shapeR, boolean dNow, boolean tNow, boolean dCrit, boolean koD, boolean koT) {
		boolean done = koD || koT || epTicks >= maxEpTicks();
		float meEffHp = me.getHealth() + me.getAbsorptionAmount();
		float phi = FixedReward.potential(meEffHp / 20f, truth.botHealth() / 20f, ownCombo, oppCombo,
				me.getAttackStrengthScale(0f), truth.botCharge(), facts.reachDist, done);
		if (hasPrev) {
			float r = FixedReward.step(facts.damageDealt, facts.damageTaken, koD, koT, prevPhi, phi) + shapeR;
			learner.record(prevObs, prevHeadMask, prevDec, r, done, prevDemoWeight > 0f ? prevDemoAction : null, prevDemoWeight);
			if (learner.rollout.isFull()) runUpdate(done ? 0f : learner.bootstrapValue(obs));
		}
		prevPhi = phi;
		if (stage >= 5 && stage < 8 && !done && epTicks > 8 && facts.reachDist < 6.0f && me.getHealth() > 3f && truth.botHealth() > 4f) {
			MoveSearch.Kind k = detectMoment(me, dCrit, dNow, tNow, truth);
			if (k != null) moveSearch.recordMoment(k, isSmpKit(), currentKit == EpisodePlan.KitMode.SMP_FULL,
					ArenaServer.sceneAt(truth.tick()), obs, learner.memory.hist, learner.memory.seen, learner.memory.hidden);
		}
		if (done) {
			if (currentMatch != null) {
				boolean won = koD || (!koT && epDealt > epTaken);
				league.recordOutcome(currentMatch, won);
				if (isSmpKit()) emaSmpWr += 0.05f * ((won ? 1f : 0f) - emaSmpWr);
				else emaSwWr += 0.05f * ((won ? 1f : 0f) - emaSwWr);
				if (currentMatch.kind == League.OpponentKind.EXPLOITER && exploiter != null) {
					exploiter.rounds++;
					float expWr = league.exploiterWinRate();
					if ((exploiter.rounds >= 60 && expWr >= 0.65f) || (exploiter.rounds >= 240 && expWr < 0.45f)) {
						boolean froze = expWr >= 0.55f;
						if (froze) addAndPersistSnapshot("exp" + exploiter.gen, exploiter.learner.actor);
						SwordNet snap = rng.nextBoolean() ? league.randomSnapshot(rng) : null;
						SwordNet seed = snap != null ? snap : learner.actor;
						SwordAi.LOGGER.info(String.format(Locale.ROOT,
								"AlphaStar exploiter gen %d %s (expWr=%.0f%% over %d rounds) -> reset to %s",
								exploiter.gen, froze ? "FROZEN into PFSP" : "unstuck", expWr * 100f, exploiter.rounds,
								snap != null ? "pfsp-snap" : "main"));
						exploiter.resetTo(seed, stage >= 3);
						league.resetExploiterStats();
					}
				} else if (currentMatch.kind == League.OpponentKind.HUMAN_CLONE && humanChallenger != null) {
					humanChallenger.rounds++;
					float hWr = league.humanChallengerWinRate();
					if ((humanChallenger.rounds >= 60 && hWr >= 0.58f) || humanChallenger.rounds >= 180) {
						boolean froze = hWr >= 0.45f;
						String stName = humanChallenger.styleName();
						if (froze) addAndPersistSnapshot("hum-" + stName + "-g" + humanChallenger.gen, humanChallenger.learner.actor);
						var hps = humans.opponents();
						if (!hps.isEmpty()) {
							humanChallenger.styleIdx = (humanChallenger.styleIdx + 1) % hps.size();
							humanChallenger.setStylePrior(hps.get(humanChallenger.styleIdx), HUMAN_STYLE_KL);
						}
						SwordAi.LOGGER.info(String.format(Locale.ROOT,
								"Human-KL challenger gen %d (%s) %s (hWr=%.0f%% over %d rounds) -> reset to main on %s",
								humanChallenger.gen, stName, froze ? "FROZEN into PFSP" : "rotated", hWr * 100f,
								humanChallenger.rounds, humanChallenger.styleName()));
						humanChallenger.resetTo(learner.actor, stage >= 3);
						league.resetHumanChallengerStats();
					}
				}
			}
			if (stage >= 5 && stage < 8 && ++epDone % SEARCH_EVERY == 0 && moveSearch.totalMoments() >= 4) {
				int sLag = rng.nextFloat() < 0.80f ? (1 + rng.nextInt(2)) : 0;
				SwordNet sOpp = rng.nextBoolean() ? league.randomSnapshot(rng) : null;
				activeSearch = moveSearch.startSearch(rng, sLag, sOpp != null ? sOpp : selfNet, false);
			}
			requestNextEpisode(truth); return;
		}
		learner.decide(obs, stepMask, false, 1f, dec);
		prevDemoWeight = (stage >= 9 && isSmpKit())
				? SkillKickstart.compute(true, obs.vec, obs.slots, shapeBudget.rewardedBlocks, prevDemoAction) : 0f;
		prevObs.copyFrom(obs); prevHeadMask = stepMask; System.arraycopy(dec.action, 0, prevDec.action, 0, ActionSpace.HEADS);
		prevDec.logp = dec.logp; prevDec.value = dec.value;
		System.arraycopy(dec.action, 0, lastAction, 0, ActionSpace.HEADS); hasPrev = true;
		int bpSlot = (mc.screen instanceof InventoryScreen) ? learner.bestBackpackSlot(obs.slots) : -1;
		applyAction(me, truth, dec.action, bpSlot);
		if (lockHotbarTicksLeft > 0) lockHotbarTicksLeft--;
		epTicks++;
	}

	private void tickSearch(LocalPlayer me, Truth truth, boolean koD, boolean koT) {
		float myHpNow = me.getHealth() + me.getAbsorptionAmount();
		float botHpNow = truth.botHealth();
		if (searchTick == 0) { searchStartMyHp = myHpNow; searchStartBotHp = botHpNow; }
		if (koD || koT || searchTick >= activeSearch.rolloutTicks()) {
			float netHpGain = (myHpNow - searchStartMyHp) - (botHpNow - searchStartBotHp);
			activeSearch.finishTrial(netHpGain, koD, koT);
			if (activeSearch.finished()) { moveSearch.commitSearch(activeSearch); activeSearch = null; }
			requestNextEpisode(truth); return;
		}
		learner.decide(obs, ActionSpace.PHASE1_HEADS, false, 1f, dec);
		MoveSearch.Candidate cand = activeSearch.currentCandidate();
		if (searchTick < cand.macroTicks) {
			boolean canHit = me.getAttackStrengthScale(0f) >= 0.90f && facts.onBody && facts.reachDist <= 3.05f;
			boolean critWindow = !me.onGround() && me.fallDistance > 0.0 && !me.isSprinting();
			cand.apply(dec.action, searchTick, canHit, critWindow);
		}
		if (searchTick == 0) {
			activeSearch.noteFirstStep(obs, learner.lastHistIn(), learner.lastSeenIn(), learner.lastHiddenIn(), dec.action);
		}
		System.arraycopy(dec.action, 0, lastAction, 0, ActionSpace.HEADS); hasPrev = true;
		applyAction(me, truth, dec.action, -1); searchTick++; epTicks++;
	}

	private void tickCheck(LocalPlayer me, Player bot, Truth truth, int headMask, boolean dNow, boolean tNow, boolean koD, boolean koT) {
		if (koD || koT || epTicks >= maxEpTicks()) {
			String side = checkSideB ? "B" : "A", ko = koD ? ", knockout" : koT ? ", knocked out" : "";
			SwordAi.LOGGER.info(String.format(Locale.ROOT, "school pair %d %s %s: dealt %.1f, taken %.1f, ticks %d%s",
					checkPair, side, checkOppName, epDealt, epTaken, epTicks, ko));
			String res = koD ? "won" : koT ? "lost" : "open";
			String benchTag = "baseline".equals(checkOppName) ? "h2h" : checkOppName;
			recorder.finishTo(checkSideB ? benchDirB : benchDirA, String.format(Locale.ROOT, "%04d-%s.txt.gz", checkPair, benchTag), res);
			if (checkSideB) {
				checkSideB = false; checkPair++;
				if (checkPair % 25 == 0) logCheckMechanics();
			} else checkSideB = true;
			requestNextEpisode(truth); return;
		}
		SwordNet net = checkSideB ? netB : netA; SwordNet.Workspace ws = checkSideB ? wsB : wsA;
		memCheck.pushSeen(obs.vec);
		net.forward(ws, ws.step, obs.peri, obs.fovea, obs.vec, obs.slots, obs.terrain, memCheck.hist, memCheck.seen, memCheck.hidden, memCheck.hidden);
		net.samplePlay(ws, ws.step, headMask, rng, dec.action);
		memCheck.pushAction(dec.action);
		System.arraycopy(dec.action, 0, lastAction, 0, ActionSpace.HEADS); hasPrev = true;
		int bpSlot = (mc.screen instanceof InventoryScreen) ? net.slotEncoder.bestBackpackSlot(obs.slots, ws.step.slotCache) : -1;
		applyAction(me, truth, dec.action, bpSlot); recorder.tick(me, bot, observer.body(), dec.action, dNow, tNow); epTicks++;
	}

	private void applyAction(LocalPlayer me, Truth truth, int[] a, int bpSlot) {
		int wantSlot = a[ActionSpace.HOTBAR_SLOT];
		int si = checkSideB ? 1 : 0;
		boolean purePolicy = activeSearch == null;
		boolean wasInvOpen = mc.screen instanceof InventoryScreen;
		prevPressedInvOpen = !wasInvOpen && a[ActionSpace.INVENTORY] == 1;
		prevPressedInvClose = wasInvOpen && a[ActionSpace.INVENTORY] == 1;
		prevRefilledThisTick = AgentController.applyInventory(mc, a, bpSlot);
		boolean didSwitch = !wasInvOpen && wantSlot >= 1 && wantSlot <= ObsSpec.HOTBAR_SLOTS && wantSlot - 1 != me.getInventory().getSelectedSlot();
		prevSwitchedSlot = didSwitch;
		if (purePolicy && didSwitch) {
			statSlotSw++; if (mode == Mode.CHECK) chkSlotSw[si]++;
			if (epTicks - lastSwapTick <= 3) {
				statSwapPanic++; if (mode == Mode.CHECK) chkSwapPanic[si]++;
			}
			lastSwapTick = epTicks;
		}
		prevPitchBeforeAct = me.getXRot();
		motor.step(ActionSpace.yawDegrees(a), ActionSpace.pitchDegrees(a));
		turnYaw = motor.yawRate(); turnPitch = motor.pitchRate();
		AgentController.apply(mc, a, turnYaw, turnPitch);
		actedThisTick = true;
		boolean invNow = mc.screen instanceof InventoryScreen;
		clicked = !invNow && a[ActionSpace.ATTACK] == 1;
		usingItem = !invNow && a[ActionSpace.USE_ITEM] == 1 && !clicked;
		ItemStack held = me.getMainHandItem();
		prevPitchDeg = me.getXRot();
		prevYawTurnDeg = Math.abs(turnYaw);
		prevHeldSword = InventoryObs.isSword(held);
		prevHeldAxe = InventoryObs.isAxe(held);
		prevHeldGap = InventoryObs.isGap(held);
		prevHeldHealPot = InventoryObs.isHealPot(held);
		prevHeldSpeedPot = InventoryObs.isSpeedPot(held);
		prevHeldStrengthPot = InventoryObs.isStrengthPot(held);
		prevHeldFireResPot = InventoryObs.isFireResPot(held);
		prevHeldSplashPot = InventoryObs.isSplashPotion(held);
		prevHeldPearl = InventoryObs.isPearl(held);
		prevHeldWeb = InventoryObs.isWeb(held);
		prevHeldBlock = InventoryObs.isBlock(held);
		prevOffhandSteakEat = usingItem && prevHeldSword && InventoryObs.isFood(me.getOffhandItem()) && !InventoryObs.isShield(me.getOffhandItem());
		prevSwungSwordIntoShield = clicked && prevHeldSword && truth.botShieldUp() && facts.reachDist <= 4.5f;
		if (purePolicy && isSmpKit()) {
			if (usingItem && !prevUseItem) {
				statUseFlips++; if (mode == Mode.CHECK) chkUseFlips[si]++;
				useRunLen = 1;
			} else if (usingItem) {
				useRunLen++;
			} else if (prevUseItem) {
				statUseRuns++; statUseRunTicks += useRunLen;
				if (mode == Mode.CHECK) { chkUseRuns[si]++; chkUseRunTicks[si] += useRunLen; }
				useRunLen = 0;
			}
			prevUseItem = usingItem;
			// Track accidental offhand-Steak right-clicks on Pot-PvP (target = 0!)
			if (prevOffhandSteakEat) {
				statOffSteak++; if (mode == Mode.CHECK) chkOffSteak[si]++;
			}
		}
		if (purePolicy && observer.body().stepAhead && me.onGround() && a[ActionSpace.FORWARD] == 1) {
			statLedgeTicks++; if (mode == Mode.CHECK) chkLedgeTicks[si]++;
			if (a[ActionSpace.JUMP] == 1) { statLedgeJumps++; if (mode == Mode.CHECK) chkLedgeJumps[si]++; }
		}
		oppWasBlockingOnSwing = clicked && truth.botShieldUp() && InventoryObs.isAxe(me.getMainHandItem());
		clickResolved = false;
		if (facts.reachDist < 4.5f) {
			statClose++; if (facts.onBody) statOnBody++;
			if (mode == Mode.CHECK) { chkClose[si]++; if (facts.onBody) chkOnBody[si]++; }
		}
		if (clicked) {
			statClicks++;
			boolean low = mc.player.getAttackStrengthScale(0f) < 0.85f && !oppWasBlockingOnSwing;
			if (low) statLowChg++;
			if (mode == Mode.CHECK) { chkClicks[si]++; if (low) chkLowChg[si]++; }
		}
	}

	private void flushUseRun() {
		if (prevUseItem && useRunLen > 0) {
			int si = checkSideB ? 1 : 0;
			statUseRuns++; statUseRunTicks += useRunLen;
			if (mode == Mode.CHECK) { chkUseRuns[si]++; chkUseRunTicks[si] += useRunLen; }
		}
		prevUseItem = false;
		useRunLen = 0;
	}

	private void logCheckMechanics() {
		SwordAi.LOGGER.info(String.format(Locale.ROOT,
				"check mechanics @ pair %d | A: aim %.1f%% lowChg %.1f%% whiff %.1f%% (%d clicks) smp(sw=%d/%dpan sh=%.0f%%[avg%.1ft,%dflp,%dblk] axBrk=%d gap=%d pot=%d prl=%d/%dgd/%dbad wb=%d/%dhit blk=%d rfl=%d tm=%d bTrn=%d offStk=%d ldgJmp=%d/%d) | B: aim %.1f%% lowChg %.1f%% whiff %.1f%% (%d clicks) smp(sw=%d/%dpan sh=%.0f%%[avg%.1ft,%dflp,%dblk] axBrk=%d gap=%d pot=%d prl=%d/%dgd/%dbad wb=%d/%dhit blk=%d rfl=%d tm=%d bTrn=%d offStk=%d ldgJmp=%d/%d)",
				checkPair,
				100f * chkOnBody[0] / Math.max(1, chkClose[0]), 100f * chkLowChg[0] / Math.max(1, chkClicks[0]), 100f * chkWhiffs[0] / Math.max(1, chkClicks[0]), chkClicks[0],
				chkSlotSw[0], chkSwapPanic[0], 100f * chkShieldTicks[0] / Math.max(1, chkSmpTicks[0]),
				(float) chkUseRunTicks[0] / Math.max(1, chkUseRuns[0]), chkUseFlips[0], chkShieldBlocks[0], chkAxeBreaks[0], chkGapsEaten[0], chkPotsUsed[0],
				chkPearls[0], chkGoodPearls[0], chkBadPearls[0], chkWebs[0], chkWebHits[0], chkBlocks[0], chkRefills[0], chkTotemPops[0], chkBadTurns[0], chkOffSteak[0], chkLedgeJumps[0], chkLedgeTicks[0],
				100f * chkOnBody[1] / Math.max(1, chkClose[1]), 100f * chkLowChg[1] / Math.max(1, chkClicks[1]), 100f * chkWhiffs[1] / Math.max(1, chkClicks[1]), chkClicks[1],
				chkSlotSw[1], chkSwapPanic[1], 100f * chkShieldTicks[1] / Math.max(1, chkSmpTicks[1]),
				(float) chkUseRunTicks[1] / Math.max(1, chkUseRuns[1]), chkUseFlips[1], chkShieldBlocks[1], chkAxeBreaks[1], chkGapsEaten[1], chkPotsUsed[1],
				chkPearls[1], chkGoodPearls[1], chkBadPearls[1], chkWebs[1], chkWebHits[1], chkBlocks[1], chkRefills[1], chkTotemPops[1], chkBadTurns[1], chkOffSteak[1], chkLedgeJumps[1], chkLedgeTicks[1]));
	}

	private void runUpdate(float bootstrap) {
		server.execute(() -> ArenaServer.setIdle(true)); AgentController.release(mc);
		float aimRate = (float) statOnBody / Math.max(1, statClose);
		float lowRate = (float) statLowChg / Math.max(1, statClicks);
		float whfRate = (float) statWhiffs / Math.max(1, statClicks);
		if (statClose >= 100) emaAim += 0.10f * (aimRate - emaAim);
		if (statClicks >= 10) { emaLow += 0.10f * (lowRate - emaLow); emaWhf += 0.10f * (whfRate - emaWhf); }

		float baseKl = stage >= 4 ? STAGE4_PRIOR_KL : PRIOR_KL;
		// OpenAI Five surgery warmup: when critic is newly initialized/reset (adamSteps < 384 = ~6 updates), keep prior KL high so noisy initial values never perturb the actor.
		float pKl = (learner.updates < 10 || learner.critic.params.adamSteps < 384) ? 0.50f : baseKl;
		boolean freezePtr = isStage8PhaseA();
		float kickW = stage >= 9 ? SkillKickstart.kickWeight(learner.critic.params.adamSteps) : 0f;
		int demoMask = stage >= 9 ? SkillKickstart.DEMO_HEADS : ActionSpace.ALL_HEADS;
		LeaguePpo.Stats s = learner.update(bootstrap, priorNet, pKl, kickW, freezePtr, demoMask);
		if (stage >= 8 && !freezePtr && !phaseBAnnounced) {
			phaseBAnnounced = true;
			SwordAi.LOGGER.info("Stage {} Phase B unlocked: pointer head unfrozen (criticAdamSteps={}, shapeScale={})",
					stage, learner.critic.params.adamSteps, String.format(Locale.ROOT, "%.2f", SkillShaping.scale(learner.critic.params.adamSteps)));
		}

		boolean nonFinite = !Float.isFinite(s.policyLoss) || !Float.isFinite(s.valueLoss) || learner.hasNonFiniteWeights();
		float lowLimit = stage >= 7 ? 0.55f : 0.35f;
		boolean severeDrop = !freezePtr && statClose >= 200 && statClicks >= 20 && (aimRate < 0.55f || whfRate > 0.30f || lowRate > lowLimit);
		badUpdates = severeDrop ? badUpdates + 1 : 0;
		if (nonFinite || badUpdates >= 10) {
			recoverFromCollapse(nonFinite ? "non-finite loss/weights"
					: String.format(Locale.ROOT, "sustained collapse aim=%.0f%% low=%.0f%% whf=%.0f%%", aimRate * 100f, lowRate * 100f, whfRate * 100f));
			statClose = statOnBody = statClicks = statLowChg = statWhiffs = statSwings = 0;
			server.execute(() -> ArenaServer.setIdle(false));
			return;
		}

		LeagueLearner.copyWeights(learner.actor, selfNet);
		float searchCe = 0f;
		if (stage >= 4 && learner.updates % DUEL_SYNC_EVERY == 0 && SwordFiles.syncExternalDuels() > 0) {
			int nReal = humans.loadDirectory(SwordFiles.realFightsDir());
			if (nReal > 0) {
				humans.buildFromRealRounds(idm, 42L + learner.updates);
				league.setHumanOpponents(humans.opponents());
				if (humanChallenger != null && !humans.opponents().isEmpty()) {
					humanChallenger.setStylePrior(humans.opponents().get(humanChallenger.styleIdx % humans.opponents().size()), HUMAN_STYLE_KL);
				}
				SwordAi.LOGGER.info("Auto-ingested new real duels: {} rounds -> {} clusters", nReal, humans.opponents().size());
			}
		}
		if (stage >= 4 && idm.sampleCount() >= 256) {
			idm.train(16, 64, 1e-3f, rng);
			boolean firstIdmBuild = !humansBuiltWithIdm && idm.trainedSteps() >= 2048;
			if (humans.roundCount() > 0 && (firstIdmBuild || learner.updates % 50 == 0)) {
				humans.buildFromRealRounds(idm, 42L + learner.updates);
				league.setHumanOpponents(humans.opponents());
				humansBuiltWithIdm = idm.trainedSteps() >= 2048;
				if (humanChallenger != null && !humans.opponents().isEmpty()) {
					int idx = humanChallenger.styleIdx % humans.opponents().size();
					humanChallenger.setStylePrior(humans.opponents().get(idx), HUMAN_STYLE_KL);
				}
			}
		}
		if (stage >= 5 && stage < 8 && moveSearch.targetCount() >= 8) {
			searchCe = moveSearch.trainActor(learner.actor, learner.ppo, 1, learner.ppo.lr * 0.25f, rng);
		}
		int snapEvery = stage >= 5 ? STAGE5_SNAP_EVERY : SNAP_EVERY;
		if (learner.updates % snapEvery == 0) addAndPersistSnapshot("u" + learner.updates, learner.actor);
		if (learner.updates % MILESTONE_EVERY == 0 && emaAim >= 0.80f && emaLow <= (stage >= 7 ? 0.22f : 0.12f) && emaWhf <= 0.09f) {
			saveMilestone(learner.updates);
		}
		// In Stage 6 keep priorNet pinned to frozen 52-0 sword-master.bin so Pure Sword stays 3x anchored without drifting!
		if (stage == 5 && priorNet != null && learner.updates % PRIOR_REFRESH_EVERY == 0
				&& emaAim >= 0.84f && emaLow <= 0.10f && emaWhf <= 0.07f && league.overallWinRate() >= 0.50f) {
			LeagueLearner.copyWeights(learner.actor, priorNet);
			priorNet.gruEnabled = learner.actor.gruEnabled;
			try { LeagueLearner.saveActorOnly(priorNet, SwordFiles.livePriorCheckpoint()); } catch (IOException ignored) {}
			SwordAi.LOGGER.info(String.format(Locale.ROOT,
					"PriorNet promoted at u=%d (ema aim=%.0f%% low=%.1f%% whf=%.1f%% wr=%.0f%%)",
					learner.updates, emaAim * 100f, emaLow * 100f, emaWhf * 100f, league.overallWinRate() * 100f));
		}
		saveAll();
		long freeRamMb = freeSystemRamMb();
		if (freeRamMb >= 0 && freeRamMb < 550) {
			if (++lowRamHits >= 2) {
				SwordAi.LOGGER.warn("[RAM-GUARD] OS free physical RAM dropped to {} MB — saving and exiting dev client to protect PC", freeRamMb);
				stop("low system RAM (" + freeRamMb + " MB)");
				mc.stop();
				return;
			}
		} else {
			lowRamHits = 0;
		}
		double secs = Math.max(1.0, (System.currentTimeMillis() - startedMs) / 1000.0);
		float shPct = 100f * statShieldTicks / Math.max(1, statSmpTicks);
		float shAvg = (float) statUseRunTicks / Math.max(1, statUseRuns);
		String stageTag = stage >= 9 ? String.format(Locale.ROOT, "9[k=%.2f,ce=%.2f]", kickW, s.demoCe)
				: (stage >= 8 ? (stage + (freezePtr ? "A" : "B")) : String.valueOf(stage));
		SwordAi.LOGGER.info(String.format(Locale.ROOT,
				"league update %d (stage %s), %d steps (%.0f/s): pol %.4f val %.4f kl %.4f ent %.3f pKl %.3f ev %.2f lr %.1e aim %.0f%% low %.1f%% whf %.1f%% gru|w| %.2f moe [%d/%d/%d/%d%%] smp(sw=%d/%dpan sh=%.0f%%[avg%.1ft,%dflp,%dblk] axBrk=%d gap=%d pot=%d prl=%d/%dgd/%dbad wb=%d/%dhit blk=%d rfl=%d tm=%d bTrn=%d offStk=%d ldgJmp=%d/%d) kitWr(sw=%.0f%% smp=%.0f%%) | %s",
				learner.updates, stageTag, learner.totalSteps, totalTicks / secs, s.policyLoss, s.valueLoss, s.approxKl, s.entropy, s.priorKl,
				s.explainedVar, s.lr, aimRate * 100f, lowRate * 100f, whfRate * 100f, learner.actor.gruWeightNorm(),
				Math.round(s.moeUsage[0] * 100f), Math.round(s.moeUsage[1] * 100f), Math.round(s.moeUsage[2] * 100f), Math.round(s.moeUsage[3] * 100f),
				statSlotSw, statSwapPanic, shPct, shAvg, statUseFlips, statShieldBlocks, statAxeBreaks, statGapsEaten, statPotsUsed,
				statPearls, statGoodPearls, statBadPearls, statWebs, statWebHits, statBlocks, statRefills, statTotemPops, statBadTurns, statOffSteak, statLedgeJumps, statLedgeTicks,
				emaSwWr * 100f, emaSmpWr * 100f, league.summary()));
		statClose = statOnBody = statClicks = statLowChg = statWhiffs = statSwings = 0;
		statSmpTicks = statSlotSw = statSwapPanic = statShieldTicks = statUseFlips = statUseRuns = statUseRunTicks = statShieldBlocks = statAxeBreaks = statGapsEaten = statPotsUsed = 0;
		statPearls = statGoodPearls = statBadPearls = statWebs = statWebHits = statBlocks = statRefills = statTotemPops = statBadTurns = statOffSteak = statLedgeTicks = statLedgeJumps = 0;
		server.execute(() -> ArenaServer.setIdle(false));
	}

	private void requestNextEpisode(Truth truth) {
		flushUseRun();
		AgentController.closeInventoryIfOpen(mc);
		observer.resetEpisode();
		observer.body().setItemReactionTicks(mode == Mode.TRAIN ? (3 + rng.nextInt(2)) : 3);
		clock.reset(); motor.reset(); if (learner != null) learner.resetEpisode(); memCheck.reset();
		hasPrev = false; usingItem = false; lastSwapTick = -100; prevPotions = 0; prevPearls = 0; prevWebs = 0; prevBlocks = 0; prevTotems = 0; prevHotbarHeals = 0; prevBackpackHeals = 0; lockHotbarTicksLeft = 0; prevHeadMask = ActionSpace.PHASE1_HEADS;
		shapeBudget.reset();
		prevPhi = epDealt = epTaken = prevAbsorption = prevBotShieldCd = 0f; epTicks = ownCombo = oppCombo = critChain = 0;
		prevMyEffHp = 20f; prevDist = 4f; prevPitchDeg = prevPitchBeforeAct = prevYawTurnDeg = prevOwnSpeed = prevOwnStrength = prevOwnFireRes = 0f; prevHunger = 1f;
		prevHeldHealPot = prevHeldSpeedPot = prevHeldStrengthPot = prevHeldFireResPot = prevHeldSplashPot = false;
		prevHeldSword = prevHeldAxe = prevHeldGap = prevHeldPearl = prevHeldWeb = prevHeldBlock = prevOffhandSteakEat = prevPressedInvOpen = prevPressedInvClose = prevRefilledThisTick = false;
		prevSwitchedSlot = prevSwungSwordIntoShield = false;
		prevDemoWeight = 0f;
		lastAxeBreakTick = -1000;
		EpisodePlan plan;
		if (mode == Mode.CHECK) {
			CheckOpp opp = checkPool.get(checkPair % checkPool.size()); checkOppName = opp.name();
			long seed = 0x517CC1B727220A95L ^ (checkPair * 0x9E3779B97F4A7C15L);
			plan = opp.net() != null ? EpisodePlan.ofPilot(new LeaguePilots.NetPilot(opp.net(), cfg.aimResponse, 0f, seed + 1L, null), seed, true)
					: opp.human() != null ? EpisodePlan.ofPilot(new LeaguePilots.HumanPilot(opp.human(), seed + 1L), seed, true)
					: EpisodePlan.ofSpar(opp.spar(), seed, true);
			plan.kitMode = opp.kit();
			plan.naturalRegen = opp.kit() == EpisodePlan.KitMode.SMP_FULL && (checkPair % 2 == 0);
			plan.randomizeSlots = stage >= 6;
			plan.terraced = opp.terraced();
			currentKit = plan.kitMode;
			int lagBit = (checkPool.size() % 2 == 1) ? (checkPair % 2) : (((checkPair / checkPool.size()) + checkPair) % 2);
			activeLag = (lagBit == 1) ? 2 : 0;
			plan.agentLag = activeLag; plan.botLag = activeLag; plan.botPing = activeLag; plan.agentKnockLag = activeLag > 0 ? 1 : 0;
			recorder.start(checkOppName);
		} else if (activeSearch != null) {
			searchTick = 0;
			activeLag = activeSearch.lag;
			SwordNet sOpp = activeSearch.opponent != null ? activeSearch.opponent : selfNet;
			plan = EpisodePlan.ofPilot(new LeaguePilots.NetPilot(sOpp, cfg.aimResponse, 1f, rng.nextLong(), null), 0xA1F0L + activeSearch.moment.kind.ordinal(), false);
			plan.kitMode = EpisodePlan.KitMode.SWORD_ONLY;
			plan.naturalRegen = false;
			plan.randomizeSlots = false;
			plan.terraced = false;
			currentKit = plan.kitMode;
			plan.agentLag = activeLag; plan.botLag = activeLag; plan.botPing = activeLag;
			plan.agentKnockLag = activeLag > 0 ? 1 : 0;
			plan.scene = activeSearch.moment.arenaState;
		} else {
			currentMatch = league.sampleMatch(rng, (stage >= 5 && stage < 8) ? moveSearch : null, true, stage >= 6);
			InverseDynamics logIdm = stage >= 4 ? idm : null;

			// Stage 8 multi-kit curriculum: 25% Pure Sword (5x anchored to 52-0) / 20% Pot PvP (Prot IV + offhand Steak, NO Shield) / 55% True SMP (Prot IV + Speed/Strength/FireRes + 6 Gaps + NO Instant Health)!
			boolean smpKit;
			boolean fullSmp;
			if (stage >= 8) {
				if (currentMatch.kind == League.OpponentKind.HUMAN_CLONE) {
					currentKit = EpisodePlan.KitMode.SWORD_ONLY;
				} else {
					float kr = rng.nextFloat();
					float swCutoff = currentMatch.kind == League.OpponentKind.SPAR_BOT ? 0.12f : 0.25f;
					if (kr < swCutoff) currentKit = EpisodePlan.KitMode.SWORD_ONLY;
					else if (kr < swCutoff + 0.22f) currentKit = EpisodePlan.KitMode.POT_PVP;
					else currentKit = EpisodePlan.KitMode.SMP_FULL;
				}
				smpKit = currentKit != EpisodePlan.KitMode.SWORD_ONLY;
				fullSmp = currentKit == EpisodePlan.KitMode.SMP_FULL;
			} else {
				float smpProb = currentMatch.kind == League.OpponentKind.SPAR_BOT ? 0.85f : (stage >= 7 ? 0.70f : 0.65f);
				smpKit = stage >= 6 && currentMatch.kind != League.OpponentKind.HUMAN_CLONE && rng.nextFloat() < smpProb;
				if (stage >= 5 && currentMatch.startMoment != null) smpKit = currentMatch.startMoment.smpKit;
				fullSmp = smpKit && stage >= 7 && (currentMatch.startMoment != null ? currentMatch.startMoment.fullSmpKit : rng.nextFloat() < 0.72f);
				currentKit = fullSmp ? EpisodePlan.KitMode.SMP_FULL : (smpKit ? EpisodePlan.KitMode.SMP_PHASE1 : EpisodePlan.KitMode.SWORD_ONLY);
			}

			SwordNet snapNet = currentMatch.snapshot != null ? currentMatch.snapshot.net : null;
			// On pure Sword snapshot rounds in Stage 6+, 40% face frozen anchors/sword-master.bin so Sword mastery never regresses!
			if (!smpKit && stage >= 6 && swordMasterAnchor != null && currentMatch.kind == League.OpponentKind.PAST_SNAPSHOT && rng.nextFloat() < 0.40f) {
				snapNet = swordMasterAnchor;
			}
			plan = switch (currentMatch.kind) {
				case LATEST_SELF -> EpisodePlan.ofPilot(new LeaguePilots.NetPilot(selfNet, cfg.aimResponse, 1f, rng.nextLong(), smpKit ? null : logIdm), 0L, false);
				case PAST_SNAPSHOT -> EpisodePlan.ofPilot(new LeaguePilots.NetPilot(snapNet != null ? snapNet : selfNet, cfg.aimResponse, 1f, rng.nextLong(), smpKit ? null : logIdm), 0L, false);
				case EXPLOITER -> EpisodePlan.ofPilot(exploiter, 0L, false);
				case HUMAN_CLONE -> EpisodePlan.ofPilot(humanChallenger != null ? humanChallenger : new LeaguePilots.HumanPilot(currentMatch.human, rng.nextLong()), 0L, false);
				case SPAR_BOT -> EpisodePlan.ofSpar(currentMatch.sparStyle, 0L, false);
			};
			plan.kitMode = currentKit;
			plan.naturalRegen = (fullSmp || currentKit == EpisodePlan.KitMode.POT_PVP) && rng.nextBoolean();
			plan.randomizeSlots = stage >= 6;
			plan.terraced = stage >= 8
					? (fullSmp ? rng.nextFloat() < 0.60f : currentKit == EpisodePlan.KitMode.POT_PVP ? rng.nextFloat() < 0.30f : false)
					: (stage >= 6 && (smpKit ? rng.nextFloat() < 0.50f : rng.nextFloat() < 0.20f));
			// Stage 8/9 sub-skill curriculum (Stage 9 uses 20% rare-trigger spawns w/o pointer lock since fading Kickstarting trains pointer from update 1):
			if (stage >= 8 && smpKit && (currentMatch.startMoment == null || plan.terraced)) {
				float lockProb = stage >= 9 ? 0.20f : (isStage8PhaseA() ? 0.60f : 0.15f);
				if (rng.nextFloat() < lockProb) {
					if (currentKit == EpisodePlan.KitMode.POT_PVP) {
						plan.startSubSkill = stage >= 9 ? (1 + rng.nextInt(3)) : (rng.nextBoolean() ? 1 : 2);
						lockHotbarTicksLeft = stage >= 9 ? 0 : (plan.startSubSkill == 1 ? 26 : plan.startSubSkill == 2 ? 38 : 0);
					} else if (fullSmp) {
						plan.startSubSkill = stage >= 9 ? (1 + rng.nextInt(5)) : (1 + rng.nextInt(4));
						lockHotbarTicksLeft = stage >= 9 ? 0 : ((plan.startSubSkill == 2 || plan.startSubSkill == 3) ? 40 : 22);
					}
				}
			}

			// Asymmetric high-ping sim-to-real (50% lagged AI vs 0-ping opponent, 30% symmetric lag, 20% LAN 0ms).
			float lagRoll = rng.nextFloat();
			if (lagRoll < 0.50f) {
				activeLag = 2 + rng.nextInt(2);
				plan.agentLag = activeLag;
				plan.agentKnockLag = 1 + rng.nextInt(2);
				plan.botLag = rng.nextInt(2);
				plan.botPing = 0;
			} else if (lagRoll < 0.80f) {
				activeLag = 1 + rng.nextInt(3);
				plan.agentLag = activeLag;
				plan.botLag = activeLag;
				plan.botPing = activeLag;
				plan.agentKnockLag = Math.max(1, activeLag - 1);
			} else {
				activeLag = 0;
				plan.agentLag = 0; plan.botLag = 0; plan.botPing = 0; plan.agentKnockLag = 0;
			}
			if (stage >= 5 && currentMatch.startMoment != null && !plan.terraced) {
				plan.scene = currentMatch.startMoment.arenaState;
			} else if (fullSmp && rng.nextFloat() < 0.15f) {
				// 15% post-Pearl distant 360-deg scouting spawns (12-24 blocks apart) so agent learns to scan & re-acquire far opponents.
				plan.maxBearingDeg = 180f;
				plan.minDistance = 12.0f;
				plan.maxDistance = 24.0f;
				observer.simulateLostSight(rng.nextInt(3) - 1);
			} else if (stage >= 8 && smpKit && rng.nextFloat() < 0.50f) {
				// Realistic SMP/Pot server opener spacing (10-15 blocks, matching real servers where players buff Speed II / Strength II before clash).
				plan.minDistance = 10.0f;
				plan.maxDistance = 15.0f;
			} else if (rng.nextFloat() < 0.20f) {
				// 20% 360-degree spawns including ultra-close (0.2-1.4 block) pass-through drills so lost-track vanishes.
				plan.maxBearingDeg = 180f;
				boolean passThrough = rng.nextBoolean();
				plan.minDistance = passThrough ? 0.2f : 2.2f;
				plan.maxDistance = passThrough ? 1.4f : 5.5f;
				observer.simulateLostSight(rng.nextInt(3) - 1);
			}
		}
		SeenLag.set(activeLag, 0f, 0);
		waitingEp = truth.episodeId(); resetPending = true;
		server.execute(() -> ArenaServer.reset(plan));
	}

	private MoveSearch.Kind detectMoment(LocalPlayer me, boolean dCrit, boolean dNow, boolean tNow, Truth truth) {
		if (dCrit && critChain >= 1) return MoveSearch.Kind.AFTER_PUNISH_CRIT;
		if (truth.botFalling() && facts.reachDist < 4.5f) return MoveSearch.Kind.COUNTER_CRIT;
		if (dNow && ownCombo >= 1 && ownCombo <= 3) return MoveSearch.Kind.HOLD_COMBO;
		if (!dNow && !tNow && facts.reachDist >= 2.2f && facts.reachDist <= 3.6f && mc.player.getAttackStrengthScale(0f) >= 0.95f
				&& clock.ticksSinceHitDealt > 20 && clock.ticksSinceHitTaken > 20 && rng.nextFloat() < 0.08f) return MoveSearch.Kind.COMBO_START;
		return null;
	}

	private void addAndPersistSnapshot(String id, SwordNet net) {
		int idx = league.addSnapshot(id, net);
		try { league.saveSnapshotSlot(SwordFiles.leaguePoolDir(), idx); }
		catch (IOException e) { SwordAi.LOGGER.warn("could not save PFSP slot " + idx, e); }
	}

	private void saveMilestone(long upd) {
		Path dir = SwordFiles.milestonesDir();
		try {
			Files.createDirectories(dir);
			Path dst = dir.resolve(String.format(Locale.ROOT, "u%07d.bin", upd));
			learner.save(dst);
			try (var stream = Files.list(dir)) {
				List<Path> all = stream.filter(p -> p.getFileName().toString().endsWith(".bin")).sorted().toList();
				for (int i = 0; i < all.size() - MAX_MILESTONES; i++) Files.deleteIfExists(all.get(i));
			}
			SwordAi.LOGGER.info("Saved healthy milestone {} (ema aim={}%, low={}%, whf={}%)",
					dst.getFileName(), Math.round(emaAim * 100f), String.format(Locale.ROOT, "%.1f", emaLow * 100f), String.format(Locale.ROOT, "%.1f", emaWhf * 100f));
		} catch (IOException e) { SwordAi.LOGGER.warn("could not save milestone", e); }
	}

	private void recoverFromCollapse(String reason) {
		Path fallback = SwordFiles.baselineCheckpoint();
		if (stage == 7) {
			Path smpAnchor = SwordFiles.anchorsDir().resolve("smp-core-run140.bin");
			if (Files.exists(smpAnchor)) fallback = smpAnchor;
		}
		Path dir = SwordFiles.milestonesDir();
		if (Files.isDirectory(dir)) {
			try (var stream = Files.list(dir)) {
				List<Path> all = stream.filter(p -> p.getFileName().toString().endsWith(".bin")).sorted().toList();
				if (!all.isEmpty()) fallback = all.get(all.size() - 1);
			} catch (IOException ignored) {}
		}
		try {
			if (Files.exists(fallback)) {
				learner.load(fallback);
				learner.setGruEnabled(stage >= 3);
				learner.ppo.lr = stage >= 7 ? 4.0e-5f : 1.0e-4f;
				LeagueLearner.copyWeights(learner.actor, selfNet);
				badUpdates = 0; emaAim = 0.88f; emaLow = 0.05f; emaWhf = 0.05f;
				saveAll();
				SwordAi.LOGGER.warn("[AUTO-RECOVERY] {} -> rolled back to {}", reason, fallback.getFileName());
			}
		} catch (IOException e) { SwordAi.LOGGER.error("[AUTO-RECOVERY] rollback failed", e); }
	}

	private static long freeSystemRamMb() {
		var bean = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
		if (bean instanceof com.sun.management.OperatingSystemMXBean os) return os.getFreeMemorySize() / (1024L * 1024L);
		return -1L;
	}

	private void saveAll() {
		try {
			learner.save(SwordFiles.schoolCheckpoint());
			if (exploiter != null) exploiter.learner.save(SwordFiles.exploiterCheckpoint());
			if (humanChallenger != null) humanChallenger.learner.save(SwordFiles.humanChallengerCheckpoint());
			if (stage >= 4 && idm.trainedSteps() > 0) idm.save(SwordFiles.idmCheckpoint());
			if (league.snapshotCount() > 0) league.savePoolMeta(SwordFiles.leaguePoolDir());
		} catch (IOException e) { SwordAi.LOGGER.warn("could not save checkpoints", e); }
	}

	@Override public boolean beforePlayerMoves() { if (!actedThisTick || stopped) return false; actedThisTick = false; AgentController.hold(mc, dec.action); return clicked; }

	@Override
	public void stop(String reason) {
		if (stopped) return;
		stopped = true;
		if (mode == Mode.TRAIN && learner != null) saveAll();
		if (mode == Mode.CHECK && benchDirA != null) {
			logCheckMechanics();
			try { Files.createDirectories(benchDirA); Files.writeString(benchDirA.resolve("DONE"), "ok\n");
				Files.createDirectories(benchDirB); Files.writeString(benchDirB.resolve("DONE"), "ok\n"); } catch (IOException ignored) {}
		}
		AgentController.closeInventoryIfOpen(mc);
		AgentController.release(mc); SwordAiClient.setTickMillis(0f);
		SeenLag.off(); KeyedSkin.setTarget(null); KeyedSkin.setActive(false); KeyedSkin.setShowReal(false);
		WindowGuard.restore(mc); OptionsGuard.restore(mc); grabber.close();
		server.execute(() -> ArenaServer.stop(server));
		SwordAi.LOGGER.info("Stopped ({}): {} ({} ticks)", reason, describe(), totalTicks);
		if (mc.player != null) mc.player.displayClientMessage(Component.literal("[SwordAI] Stopped (" + reason + ")."), false);
	}

	@Override
	public List<String> statusLines() {
		return mode == Mode.CHECK ? List.of("Check pair " + checkPair + (checkSideB ? " B " : " A ") + checkOppName)
				: List.of(String.format(Locale.ROOT, "Stage %d (%s): %d updates, %d steps | %s", stage, currentKit, learner.updates, learner.totalSteps, league.summary()));
	}
}
