package dev.swordai.core.league;

import dev.swordai.core.nn.Gru;
import dev.swordai.core.nn.Param;
import dev.swordai.core.nn.ParamSet;
import dev.swordai.core.nn.SlotEncoder;
import dev.swordai.core.rl.ActionSpace;
import dev.swordai.core.rl.Obs;
import dev.swordai.core.rl.ObsSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of the clean league architecture:
 * GRU exact BPTT gradients, SwordNet/SwordCritic gradients, Ng et al. potential-shaping invariance,
 * Net2Net weight surgery from legacy checkpoints, recurrent BPTT PPO, InverseDynamics (VPT),
 * HumanImitation on recorded real rounds, MoveSearch outcome selection, and League sampling.
 */
final class LeagueTest {

	@Test
	void gruBpttMatchesFiniteDifferences() {
		ParamSet ps = new ParamSet();
		Random rng = new Random(7L);
		int in = 6, hid = 5, steps = 4;
		Gru gru = new Gru(ps, "g", in, hid, rng);

		float[][] xs = new float[steps][in];
		float[][] target = new float[steps][hid];
		for (int t = 0; t < steps; t++) {
			for (int i = 0; i < in; i++) xs[t][i] = (float) rng.nextGaussian() * 0.5f;
			for (int i = 0; i < hid; i++) target[t][i] = (float) rng.nextGaussian() * 0.5f;
		}
		float[] h0 = new float[hid];
		for (int i = 0; i < hid; i++) h0[i] = (float) rng.nextGaussian() * 0.3f;

		Gru.StepCache[] caches = new Gru.StepCache[steps];
		float[][] hs = new float[steps][hid];
		for (int t = 0; t < steps; t++) {
			caches[t] = gru.newStepCache();
			gru.forward(xs[t], 0, t == 0 ? h0 : hs[t - 1], hs[t], caches[t]);
		}

		float[][] grads = ps.newGrads();
		Gru.Scratch scratch = gru.newScratch();
		float[] dH = new float[hid];
		float[] dHPrev = new float[hid];
		float[] dx = new float[in];
		for (int t = steps - 1; t >= 0; t--) {
			for (int i = 0; i < hid; i++) {
				dH[i] += hs[t][i] - target[t][i];
			}
			gru.backward(xs[t], 0, dH, caches[t], scratch, dx, 0, dHPrev, grads);
			System.arraycopy(dHPrev, 0, dH, 0, hid);
		}

		float eps = 3e-3f;
		double maxRel = 0;
		double maxAbs = 0;
		for (Param p : ps.params()) {
			for (int idx = 0; idx < p.w.length; idx += Math.max(1, p.w.length / 7)) {
				float orig = p.w[idx];
				p.w[idx] = orig + eps;
				double lp = gruLoss(gru, xs, h0, target);
				p.w[idx] = orig - eps;
				double lm = gruLoss(gru, xs, h0, target);
				p.w[idx] = orig;
				double num = (lp - lm) / (2 * eps);
				double ana = grads[p.id][idx];
				maxAbs = Math.max(maxAbs, Math.abs(num - ana));
				double rel = Math.abs(num - ana) / Math.max(1e-2, Math.abs(num) + Math.abs(ana));
				maxRel = Math.max(maxRel, rel);
			}
		}
		assertTrue(maxRel < 0.01 && maxAbs < 1e-3, "GRU BPTT gradient mismatch: maxRel=" + maxRel + " maxAbs=" + maxAbs);
	}

	private static double gruLoss(Gru gru, float[][] xs, float[] h0, float[][] target) {
		float[] hCur = h0.clone();
		float[] hNext = new float[h0.length];
		Gru.StepCache c = gru.newStepCache();
		double loss = 0;
		for (int t = 0; t < xs.length; t++) {
			gru.forward(xs[t], 0, hCur, hNext, c);
			for (int i = 0; i < hNext.length; i++) {
				double d = hNext[i] - target[t][i];
				loss += 0.5 * d * d;
			}
			System.arraycopy(hNext, 0, hCur, 0, hCur.length);
		}
		return loss;
	}

	@Test
	void potentialShapingIsStrictlyPolicyInvariant() {
		// Ng et al. (1999): discounted sum of (gamma * phi(s_{t+1}) - phi(s_t)) with phi(s_T)=0 equals -phi(s_0),
		// completely independent of any intermediate states visited.
		float[] phisA = {0.10f, 0.25f, -0.12f, 0.30f, 0.0f};
		float[] phisB = {0.10f, -0.30f, 0.05f, -0.20f, 0.0f};
		double sumA = 0, sumB = 0;
		double gPow = 1.0;
		for (int t = 0; t < phisA.length - 1; t++) {
			sumA += gPow * (FixedReward.GAMMA * phisA[t + 1] - phisA[t]);
			sumB += gPow * (FixedReward.GAMMA * phisB[t + 1] - phisB[t]);
			gPow *= FixedReward.GAMMA;
		}
		assertEquals(-phisA[0], sumA, 1e-5);
		assertEquals(sumA, sumB, 1e-5);
		assertEquals(0f, FixedReward.potential(1f, 0f, 5, 0, 1f, 0f, 2f, true));
	}

	@Test
	void recurrentPpoUpdateAndSaveLoadRoundTrip(@TempDir Path tmp) throws Exception {
		LeagueLearner learner = new LeagueLearner(128, 42L);
		SwordNet prior = new SwordNet(42L);
		LeagueLearner.copyWeights(learner.actor, prior);
		Random rng = new Random(99L);
		Obs obs = randomObs(rng);
		LeagueLearner.Decision dec = new LeagueLearner.Decision();

		for (int t = 0; t < 128; t++) {
			boolean done = (t % 32 == 31);
			learner.decide(obs, false, 1f, dec);
			int[] demo = (t % 4 == 0) ? dec.action.clone() : null;
			learner.record(obs, dec, done ? 1f : 0.01f, done, demo, demo != null ? 0.3f : 0f);
			obs = randomObs(rng);
		}
		LeaguePpo.Stats stats = learner.update(0f, prior, 0.02f, 0.3f);
		assertEquals(128, stats.steps);
		assertTrue(stats.epochsRun >= 1);
		assertTrue(Float.isFinite(stats.policyLoss) && Float.isFinite(stats.valueLoss));
		assertTrue(learner.actor.gruWeightNorm() > 0f, "GRU output projections should start learning from BPTT");

		Path ckpt = tmp.resolve("league.bin");
		learner.save(ckpt);
		LeagueLearner reloaded = new LeagueLearner(128, 999L);
		assertTrue(reloaded.load(ckpt));
		assertEquals(learner.totalSteps, reloaded.totalSteps);
		assertEquals(learner.updates, reloaded.updates);
		assertArrayEquals(learner.actor.params.params().get(0).w, reloaded.actor.params.params().get(0).w, 1e-6f);
	}

	@Test
	void inverseDynamicsLearnsKeysAndHumanImitationClustersPlaystyles(@TempDir Path tmp) throws Exception {
		InverseDynamics idm = new InverseDynamics(11L);
		Random rng = new Random(12L);
		float[][] tk = new float[InverseDynamics.WINDOW][InverseDynamics.TICK_DIM];
		float[] feat = new float[InverseDynamics.IN_DIM];
		int[] act = new int[ActionSpace.HEADS];

		// Generate synthetic 5-tick kinematic transitions matching client-lerped Minecraft physics.
		for (int i = 0; i < 800; i++) {
			int fwd = rng.nextInt(3);
			int str = rng.nextInt(3);
			int spr = fwd == 1 && rng.nextBoolean() ? 1 : 0;
			int jmp = rng.nextInt(6) == 0 ? 1 : 0;
			int atk = rng.nextInt(5) == 0 ? 1 : 0;
			act[ActionSpace.FORWARD] = fwd; act[ActionSpace.STRAFE] = str;
			act[ActionSpace.SPRINT] = spr; act[ActionSpace.JUMP] = jmp; act[ActionSpace.ATTACK] = atk;

			float velFwd = fwd == 1 ? (spr == 1 ? 0.28f : 0.21f) : (fwd == 2 ? -0.18f : 0f);
			float velSide = str == 1 ? -0.18f : (str == 2 ? 0.18f : 0f);
			float velUp = jmp == 1 ? 0.42f : 0f;
			InverseDynamics.packTick(3.2f, 0f, 0f, 0f, true, false, 1f, false, 0f, 0f, tk[0], 0);
			InverseDynamics.packTick(3.0f, 0f, 0f, 0f, true, false, 1f, false, 0f, 0f, tk[1], 0);
			InverseDynamics.packTick(2.8f, 0f, 0f, 0f, true, false, 1f, false, 0f, 0f, tk[2], 0);
			InverseDynamics.packTick(2.8f - velFwd * 0.5f, velFwd * 0.5f, velSide * 0.5f, velUp * 0.6f, jmp == 0, spr == 1,
					atk == 1 ? 0.1f : 1f, atk == 1, 0f, 0f, tk[3], 0);
			InverseDynamics.packTick(2.8f - velFwd, velFwd, velSide, velUp * 0.8f, jmp == 0, spr == 1,
					atk == 1 ? 0.18f : 1f, atk == 1, 0f, 0f, tk[4], 0);
			InverseDynamics.packWindow(tk[0], tk[1], tk[2], tk[3], tk[4], false, feat);
			idm.addSample(feat, act);
		}
		idm.train(100, 64, 3e-3f, rng);
		assertTrue(idm.lastAccuracy() > 0.85f, "5-tick IDM should learn keys cleanly, got acc=" + idm.lastAccuracy());
		Path idmFile = tmp.resolve("idm5.bin");
		idm.save(idmFile);
		InverseDynamics idmLoaded = new InverseDynamics(99L);
		assertTrue(idmLoaded.load(idmFile));
		assertEquals(idm.trainedSteps(), idmLoaded.trainedSteps());

		// Verify LaggedRecorder produces 5-tick client-lerped samples cleanly.
		InverseDynamics.LaggedRecorder rec = new InverseDynamics.LaggedRecorder();
		rec.idm = idmLoaded;
		int before = idmLoaded.sampleCount();
		for (int t = 0; t < 8; t++) {
			rec.record(0, 0, t * 0.2, 0f, 0f, 0f, true, true, false, 0, 0, 0, 3.0, 3f - t * 0.2f, act);
		}
		assertEquals(before + 4, idmLoaded.sampleCount(), "LaggedRecorder should emit 1 sample per tick after 5-tick warmup");

		// Verify playstyle-clustered HumanImitation on real recorded fights (if present on disk).
		Path realDir = Path.of("..", "run", "swordai", "real-fights");
		if (Files.isDirectory(realDir)) {
			HumanImitation hi = new HumanImitation();
			int loaded = hi.loadDirectory(realDir);
			assertTrue(loaded > 0);
			hi.buildFromRealRounds(idm, 7L);
			assertEquals(4, hi.opponents().size(), "Should build 3 playstyle clusters + all-humans");
			float[] st = new float[HumanImitation.STATE_DIM], pr = new float[ActionSpace.TOTAL_LOGITS];
			HumanImitation.HumanPolicy.packLiveState(2.2f, 0.96f, 0.5f, false, true, false, 0.1f, 0f, -0.1f, 0.1f, 0f, 0.8f, 0.8f, 12, 6, 1, 0, 0f, 0f, 2.4f, st);
			for (HumanImitation.HumanPolicy hp : hi.opponents()) {
				assertTrue(hp.trainingTicks >= 1000, "Each playstyle cluster should be data-rich: " + hp.name + "=" + hp.trainingTicks);
				hp.probs(st, pr);
				float pAtk = pr[ActionSpace.OFFSETS[ActionSpace.ATTACK] + 1];
				float sumAtk = pr[ActionSpace.OFFSETS[ActionSpace.ATTACK]] + pAtk;
				assertEquals(1.0f, sumAtk, 1e-4f);
				assertTrue(pAtk > 0.15f, "Charged falling in-reach human clone must swing: " + hp.name + " pAtk=" + pAtk);
			}
		}
	}

	@Test
	void humanStyleKlPullsMovementAndRespectsClickHygiene() {
		LeagueLearner learner = new LeagueLearner(128, 71L);
		SwordNet prior = new SwordNet(71L);
		LeagueLearner.copyWeights(learner.actor, prior);
		Random rng = new Random(73L);
		// Style target: strong S-tap (FORWARD=2) and ATTACK=1; verify PPO pulls FORWARD->2 while keeping ATTACK=0 when uncharged!
		float[] style = new float[ActionSpace.TOTAL_LOGITS];
		for (int h = 0; h < ActionSpace.HEADS; h++) {
			int off = ActionSpace.OFFSETS[h], sz = ActionSpace.SIZES[h];
			for (int k = 0; k < sz; k++) style[off + k] = 1f / sz;
		}
		int fwdOff = ActionSpace.OFFSETS[ActionSpace.FORWARD], atkOff = ActionSpace.OFFSETS[ActionSpace.ATTACK];
		style[fwdOff] = 0.02f; style[fwdOff + 1] = 0.03f; style[fwdOff + 2] = 0.95f;
		style[atkOff] = 0.05f; style[atkOff + 1] = 0.95f;

		Obs probe = randomObs(rng);
		probe.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_ATTACK_CHARGE] = 0.2f; // uncharged!
		probe.priv[ObsSpec.PV_IN_REACH] = 0f;
		SwordNet.Workspace ws = learner.actor.newWorkspace();
		float[] pBefore = new float[ActionSpace.TOTAL_LOGITS], pAfter = new float[ActionSpace.TOTAL_LOGITS];
		learner.actor.forward(ws, ws.step, probe.peri, probe.fovea, probe.vec, new float[ObsMemory.HIST], new float[ObsMemory.SEEN], new float[ObsMemory.GRU_HIDDEN], null);
		dev.swordai.core.rl.Policy.allProbs(ws.step.logits, pBefore);

		LeagueLearner.Decision dec = new LeagueLearner.Decision();
		for (int u = 0; u < 3; u++) {
			for (int t = 0; t < 128; t++) {
				Obs o = randomObs(rng);
				o.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_ATTACK_CHARGE] = 0.2f; // uncharged!
				o.priv[ObsSpec.PV_IN_REACH] = 0f;
				learner.decide(o, false, 1f, dec);
				learner.record(o, dec, 0f, t % 32 == 31, null, 0f);
				learner.recordStyle(style, 0.25f);
			}
			learner.update(0f, prior, 0.01f, 0f);
		}
		learner.actor.forward(ws, ws.step, probe.peri, probe.fovea, probe.vec, new float[ObsMemory.HIST], new float[ObsMemory.SEEN], new float[ObsMemory.GRU_HIDDEN], null);
		dev.swordai.core.rl.Policy.allProbs(ws.step.logits, pAfter);
		assertTrue(pAfter[fwdOff + 2] > pBefore[fwdOff + 2] + 0.05f, "Style KL must pull FORWARD->S: " + pBefore[fwdOff + 2] + " -> " + pAfter[fwdOff + 2]);
		assertTrue(pAfter[atkOff + 1] < pBefore[atkOff + 1], "Uncharged click hygiene must prevent style KL from raising uncharged ATTACK: " + pBefore[atkOff + 1] + " -> " + pAfter[atkOff + 1]);
	}

	@Test
	void sightTrackerSaturatesQuicklyAfterPassThrough() {
		dev.swordai.core.rl.SightTracker st = new dev.swordai.core.rl.SightTracker();
		st.resetJustLost(0);
		float[] empty = new float[ObsSpec.STATS], vec = new float[ObsSpec.VEC];
		st.update(empty, 0f, 0f, 0f, 0f);
		st.write(vec);
		assertEquals(0.125f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_SINCE_SEEN], 1e-4f);
		assertEquals(0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_LAST_SEEN_SIDE], 1e-4f);
		for (int t = 0; t < 7; t++) st.update(empty, 0f, 0f, 0f, 0f);
		st.write(vec);
		assertEquals(1.0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_SINCE_SEEN], 1e-4f);
	}

	@Test
	void moveSearchSelectsBestOutcomePreservesAimAndReleasesWMidAir() {
		// Verify JUMP_CRIT_FORWARD releases W mid-air so vanilla ClientSprint clears, and only attacks when falling && canHit.
		int[] a = new int[ActionSpace.HEADS];
		a[ActionSpace.YAW] = 7; a[ActionSpace.PITCH] = 5; a[ActionSpace.FORWARD] = 1; a[ActionSpace.STRAFE] = 2; a[ActionSpace.SPRINT] = 1; a[ActionSpace.ATTACK] = 1;
		MoveSearch.Candidate.JUMP_CRIT_FORWARD.apply(a, 0, true, false);
		assertEquals(1, a[ActionSpace.FORWARD]); assertEquals(0, a[ActionSpace.SPRINT]);
		assertEquals(1, a[ActionSpace.JUMP]); assertEquals(0, a[ActionSpace.ATTACK]);
		assertEquals(7, a[ActionSpace.YAW]); assertEquals(5, a[ActionSpace.PITCH]);
		MoveSearch.Candidate.JUMP_CRIT_FORWARD.apply(a, 2, true, false);
		assertEquals(0, a[ActionSpace.FORWARD], "Mid-air tick must release W so ClientSprint drops sprint");
		assertEquals(0, a[ActionSpace.JUMP]); assertEquals(0, a[ActionSpace.ATTACK]);
		MoveSearch.Candidate.JUMP_CRIT_FORWARD.apply(a, 6, true, true);
		assertEquals(0, a[ActionSpace.FORWARD]); assertEquals(1, a[ActionSpace.ATTACK], "Falling + canHit must swing crit");
		MoveSearch.Candidate.JUMP_CRIT_FORWARD.apply(a, 6, false, true);
		assertEquals(0, a[ActionSpace.ATTACK], "Out-of-reach or uncharged must not swing");

		// Verify BodyState biological 3-tick (150 ms) opponent shield/item visual reaction delay!
		dev.swordai.core.env.BodyState bs = new dev.swordai.core.env.BodyState();
		bs.setItemReactionTicks(3);
		bs.noteOpponentItem(true, false, true); // tick 0: opp raises shield
		assertFalse(bs.oppUsingItem, "Tick 0 must not leak opponent shield instantaneously");
		bs.noteOpponentItem(true, false, true); // tick 1
		assertFalse(bs.oppUsingItem, "Tick 1 still within 150 ms reaction buffer");
		bs.noteOpponentItem(true, false, true); // tick 2
		assertFalse(bs.oppUsingItem, "Tick 2 still within 150 ms reaction buffer");
		bs.noteOpponentItem(true, false, true); // tick 3 (150 ms elapsed!)
		assertTrue(bs.oppUsingItem, "Tick 3 (150 ms) must observe opponent shield cleanly");

		MoveSearch ms = new MoveSearch();
		LeagueLearner learner = new LeagueLearner(64, 5L);
		Random rng = new Random(5L);
		Obs obs = randomObs(rng);
		double[] state = new double[28];
		ms.recordMoment(MoveSearch.Kind.AFTER_PUNISH_CRIT, false, state, obs, learner.memory.hist, learner.memory.seen, learner.memory.hidden);

		MoveSearch.SearchJob job = ms.startSearch(rng, 2, learner.actor);
		assertNotNull(job);
		assertEquals(2, job.lag);
		int[] dummyAct = new int[ActionSpace.HEADS];
		dummyAct[ActionSpace.YAW] = 7; dummyAct[ActionSpace.PITCH] = 5; dummyAct[ActionSpace.FORWARD] = 1; dummyAct[ActionSpace.JUMP] = 1; dummyAct[ActionSpace.ATTACK] = 1;
		while (!job.finished()) {
			MoveSearch.Candidate c = job.currentCandidate();
			job.noteFirstStep(obs, learner.lastHistIn(), learner.lastSeenIn(), learner.lastHiddenIn(), dummyAct);
			float dmgDealt = c == MoveSearch.Candidate.JUMP_CRIT_FORWARD ? 12f : 4f;
			job.finishTrial(dmgDealt, 4f, c == MoveSearch.Candidate.JUMP_CRIT_FORWARD, false);
		}
		assertEquals(MoveSearch.Candidate.JUMP_CRIT_FORWARD.ordinal(), job.winningCandidate());
		assertTrue(ms.commitSearch(job));
		assertEquals(1, ms.targetCount(), "Pure-Sword search commit must store winning first-step keyframe");

		for (int i = 0; i < 10; i++) {
			MoveSearch.SearchJob j2 = ms.startSearch(rng, 0, learner.actor);
			while (!j2.finished()) {
				MoveSearch.Candidate c = j2.currentCandidate();
				j2.noteFirstStep(obs, learner.lastHistIn(), learner.lastSeenIn(), learner.lastHiddenIn(), dummyAct);
				j2.finishTrial(c == MoveSearch.Candidate.JUMP_CRIT_FORWARD ? 14f : 2f, 4f, false, false);
			}
			ms.commitSearch(j2);
		}
		float ceBefore = ms.trainActor(learner.actor, learner.ppo, 1, 1e-3f, rng);
		float ceAfter = ms.trainActor(learner.actor, learner.ppo, 15, 2e-3f, rng);
		assertTrue(ceAfter < ceBefore, "Supervised search targets should decrease actor CE: " + ceBefore + " -> " + ceAfter);
		assertFalse(learner.hasNonFiniteWeights());
	}

	@Test
	void leaguePfspPoolPersistsAndReloadsAcrossRestarts(@TempDir Path tmp) throws Exception {
		League league = new League();
		SwordNet n1 = new SwordNet(101L); n1.gruEnabled = true;
		SwordNet n2 = new SwordNet(202L); n2.gruEnabled = false;
		int idx0 = league.addSnapshot("exp0", n1);
		int idx1 = league.addSnapshot("hum-crit-g1", n2);
		assertEquals(0, idx0); assertEquals(1, idx1);
		Path poolDir = tmp.resolve("league-pool");
		league.saveSnapshotSlot(poolDir, idx0);
		league.saveSnapshotSlot(poolDir, idx1);

		League reloaded = new League();
		assertEquals(2, reloaded.loadPool(poolDir));
		assertEquals(2, reloaded.snapshotCount());
		SwordNet picked = reloaded.randomSnapshot(new Random(3L));
		assertNotNull(picked);
		// Verify exact weights persisted via actor-only save/load.
		SwordNet checkN1 = LeagueLearner.loadActorOnly(poolDir.resolve("snap-00.bin"));
		assertArrayEquals(n1.params.params().get(0).w, checkN1.params.params().get(0).w, 1e-6f);
	}

	@Test
	void leagueSamplingAndKickstartingFade() {
		League league = new League();
		SwordNet net = new SwordNet(1L);
		league.addSnapshot("u25", net);
		league.addSnapshot("u50", net);
		Random rng = new Random(1L);
		float earlyDemo = league.demoWeight();
		for (int i = 0; i < 200; i++) {
			League.Match m = league.sampleMatch(rng, null, true);
			assertNotNull(m);
			league.recordOutcome(m, true);
		}
		assertTrue(league.demoWeight() < earlyDemo, "Demo weight should fade as win rate rises");
	}

	@Test
	void stage2ToStage3aNet2NetIsExactAndLearnsThroughGru(@TempDir Path tmp) throws Exception {
		LeagueLearner stage2 = new LeagueLearner(128, 17L);
		stage2.setGruEnabled(false);
		SwordNet prior = new SwordNet(17L);
		prior.gruEnabled = false;
		LeagueLearner.copyWeights(stage2.actor, prior);
		Random rng = new Random(23L);
		LeagueLearner.Decision dec = new LeagueLearner.Decision();

		for (int u = 0; u < 2; u++) {
			for (int t = 0; t < 128; t++) {
				Obs o = randomObs(rng);
				stage2.decide(o, false, 1f, dec);
				stage2.record(o, dec, (t % 32 == 31) ? 1f : 0.01f, t % 32 == 31, null, 0f);
			}
			stage2.update(0f, prior, 0.02f, 0f);
		}
		assertEquals(0f, stage2.actor.gruWeightNorm(), 1e-7f, "Stage 2 must keep GRU output weights exactly zero");
		Path ckpt = tmp.resolve("stage2.bin");
		stage2.save(ckpt);

		LeagueLearner s2Check = new LeagueLearner(128, 77L);
		assertTrue(s2Check.load(ckpt));
		s2Check.setGruEnabled(false);

		LeagueLearner stage3a = new LeagueLearner(128, 77L);
		assertTrue(stage3a.load(ckpt));
		stage3a.setGruEnabled(true);

		// Verify Adam bornAt protection on untrained GRU tensors.
		for (Param p : stage3a.actor.params.params()) {
			if (p.name.startsWith("gru.")) assertEquals(stage3a.actor.params.adamSteps, p.bornAt, "missing bornAt on " + p.name);
		}

		// Verify bit-for-bit identical actor logits AND critic values across a multi-step sequence before update 1.
		SwordNet.Workspace ws2 = s2Check.actor.newWorkspace(), ws3 = stage3a.actor.newWorkspace();
		ObsMemory m2 = new ObsMemory(), m3 = new ObsMemory();
		float[] h2 = new float[ObsMemory.GRU_HIDDEN], h3 = new float[ObsMemory.GRU_HIDDEN];
		for (int t = 0; t < 12; t++) {
			Obs o = randomObs(rng);
			m2.pushSeen(o.vec); m3.pushSeen(o.vec);
			s2Check.actor.forward(ws2, ws2.step, o.peri, o.fovea, o.vec, m2.hist, m2.seen, h2, h2);
			stage3a.actor.forward(ws3, ws3.step, o.peri, o.fovea, o.vec, m3.hist, m3.seen, h3, h3);
			assertArrayEquals(ws2.step.logits, ws3.step.logits, 1e-5f, "Stage 3a actor logits diverged from Stage 2 at tick " + t);
			assertEquals(s2Check.bootstrapValue(o), stage3a.bootstrapValue(o), 1e-5f, "Stage 3a critic diverged from Stage 2 at tick " + t);
		}

		// Snapshot GRU cell weights, run 2 Stage 3a recurrent PPO updates, and verify GRU cell weights actually update via BPTT.
		float[] gruInBefore = null, gruHidBefore = null;
		for (Param p : stage3a.actor.params.params()) {
			if (p.name.equals("gru.in.w")) gruInBefore = p.w.clone();
			if (p.name.equals("gru.hid.w")) gruHidBefore = p.w.clone();
		}
		assertNotNull(gruInBefore); assertNotNull(gruHidBefore);
		stage3a.resetEpisode();
		for (int u = 0; u < 2; u++) {
			for (int t = 0; t < 128; t++) {
				Obs o = randomObs(rng);
				stage3a.decide(o, false, 1f, dec);
				stage3a.record(o, dec, (t % 32 == 31) ? 1f : -0.01f, t % 32 == 31, null, 0f);
			}
			LeaguePpo.Stats st = stage3a.update(0f, prior, 0.02f, 0f);
			assertTrue(Float.isFinite(st.policyLoss) && Float.isFinite(st.valueLoss));
		}
		assertTrue(stage3a.actor.gruWeightNorm() > 0f, "Stage 3a GRU output projections should grow");
		double diffIn = 0, diffHid = 0;
		for (Param p : stage3a.actor.params.params()) {
			if (p.name.equals("gru.in.w")) for (int i = 0; i < p.w.length; i++) diffIn += Math.abs(p.w[i] - gruInBefore[i]);
			if (p.name.equals("gru.hid.w")) for (int i = 0; i < p.w.length; i++) diffHid += Math.abs(p.w[i] - gruHidBefore[i]);
		}
		assertTrue(diffIn > 1e-5 && diffHid > 1e-5, "BPTT must update gru.in.w and gru.hid.w: diffIn=" + diffIn + " diffHid=" + diffHid);
	}

	@Test
	void gruSolvesDelayedCueBeyondShortWindow() {
		// 14-tick memory task: cue appears ONLY at tick 0; ticks 1..14 are identical zeros (exceeding 8-tick seen & 10-tick hist).
		final int DELAY = 14;
		final int atkOff = ActionSpace.OFFSETS[ActionSpace.ATTACK];
		SwordNet net = new SwordNet(31L);
		net.gruEnabled = true;
		SwordNet.Workspace ws = net.newWorkspace();
		SwordNet.StepCache[] caches = new SwordNet.StepCache[DELAY + 1];
		for (int t = 0; t <= DELAY; t++) caches[t] = net.newStepCache();
		byte[] emptyPeri = new byte[ObsSpec.PERI_SIZE], emptyFovea = new byte[ObsSpec.FOVEA_SIZE];
		float[] emptyHist = new float[ObsMemory.HIST], emptySeen = new float[ObsMemory.SEEN];
		float[] zeroVec = new float[ObsSpec.VEC], posVec = new float[ObsSpec.VEC], negVec = new float[ObsSpec.VEC];
		for (int i = 0; i < 8; i++) { posVec[ObsSpec.VEC_SCALARS + i] = 1f; negVec[ObsSpec.VEC_SCALARS + i] = -1f; }
		float[] hCur = new float[ObsMemory.GRU_HIDDEN], dHNext = new float[ObsMemory.GRU_HIDDEN], dHPrev = new float[ObsMemory.GRU_HIDDEN];
		float[] probs = new float[ActionSpace.TOTAL_LOGITS];

		// First confirm non-GRU net gives identical logits for +cue and -cue at tick DELAY (cannot solve).
		SwordNet noGru = new SwordNet(31L);
		noGru.gruEnabled = false;
		SwordNet.Workspace wsNo = noGru.newWorkspace();
		float[] logitsPos = new float[2], logitsNeg = new float[2];
		for (int sign : new int[]{1, -1}) {
			Arrays.fill(hCur, 0f);
			for (int t = 0; t <= DELAY; t++) {
				float[] v = (t == 0) ? (sign > 0 ? posVec : negVec) : zeroVec;
				noGru.forward(wsNo, caches[t], emptyPeri, emptyFovea, v, emptyHist, emptySeen, hCur, hCur);
			}
			float[] dst = sign > 0 ? logitsPos : logitsNeg;
			dst[0] = caches[DELAY].logits[atkOff]; dst[1] = caches[DELAY].logits[atkOff + 1];
		}
		assertArrayEquals(logitsPos, logitsNeg, 1e-6f, "Feed-forward net without GRU must be blind to 14-tick-old cue");

		// Train GRU net via exact BPTT on paired (+cue -> 1, -cue -> 0) sequences.
		for (int step = 0; step < 60; step++) {
			dev.swordai.core.nn.ParamSet.zeroGrads(ws.grads);
			for (int sign : new int[]{1, -1}) {
				int target = sign > 0 ? 1 : 0;
				Arrays.fill(hCur, 0f);
				for (int t = 0; t <= DELAY; t++) {
					float[] v = (t == 0) ? (sign > 0 ? posVec : negVec) : zeroVec;
					net.forward(ws, caches[t], emptyPeri, emptyFovea, v, emptyHist, emptySeen, hCur, hCur);
				}
				dev.swordai.core.rl.Policy.softmax(caches[DELAY].logits, atkOff, 2, probs);
				Arrays.fill(dHNext, 0f);
				for (int t = DELAY; t >= 0; t--) {
					Arrays.fill(ws.dLogits, 0f);
					if (t == DELAY) {
						ws.dLogits[atkOff] = probs[atkOff] - (target == 0 ? 1f : 0f);
						ws.dLogits[atkOff + 1] = probs[atkOff + 1] - (target == 1 ? 1f : 0f);
					}
					float[] v = (t == 0) ? (sign > 0 ? posVec : negVec) : zeroVec;
					net.backward(ws, caches[t], emptyPeri, emptyFovea, v, null, null, emptyHist, emptySeen, dHNext, dHPrev, null);
					System.arraycopy(dHPrev, 0, dHNext, 0, ObsMemory.GRU_HIDDEN);
				}
			}
			dev.swordai.core.nn.Adam.step(net.params, ws.grads, 2e-3f, 0.5f, 1.0f);
		}
		int ok = 0;
		for (int sign : new int[]{1, -1}) {
			int target = sign > 0 ? 1 : 0;
			Arrays.fill(hCur, 0f);
			for (int t = 0; t <= DELAY; t++) {
				float[] v = (t == 0) ? (sign > 0 ? posVec : negVec) : zeroVec;
				net.forward(ws, caches[t], emptyPeri, emptyFovea, v, emptyHist, emptySeen, hCur, hCur);
			}
			int pick = caches[DELAY].logits[atkOff + 1] > caches[DELAY].logits[atkOff] ? 1 : 0;
			if (pick == target) ok++;
		}
		assertEquals(2, ok, "GRU with BPTT must solve 14-tick delayed cue cleanly");
	}

	@Test
	void moeBlockAndSlotEncoderMatchFiniteDifferences() {
		Random rng = new Random(1337L);
		// 1. Verify MoEBlock exact analytical gradients (including router softmax + Switch-Transformer balance grad)
		ParamSet mps = new ParamSet();
		dev.swordai.core.nn.MoEBlock moe = new dev.swordai.core.nn.MoEBlock(mps, "moe", 8, 10, 12, rng);
		// Perturb down weights slightly off zero so expert branch gradients are non-trivial!
		for (int e = 0; e < dev.swordai.core.nn.MoEBlock.EXPERTS; e++) {
			for (int i = 0; i < moe.down[e].weight.w.length; i++) moe.down[e].weight.w[i] = (float) rng.nextGaussian() * 0.25f;
		}
		float[] x = new float[8], rIn = new float[12], target = new float[8], out = new float[8], dOut = new float[8], dX = new float[8], dRIn = new float[12];
		float[] dGateBal = {0.03f, -0.02f, 0.01f, -0.02f};
		for (int i = 0; i < x.length; i++) { x[i] = (float) rng.nextGaussian() * 0.5f; target[i] = (float) rng.nextGaussian() * 0.5f; }
		for (int i = 0; i < rIn.length; i++) rIn[i] = (float) rng.nextGaussian() * 0.5f;
		dev.swordai.core.nn.MoEBlock.Cache mc = moe.newCache();
		dev.swordai.core.nn.MoEBlock.Scratch ms = moe.newScratch();
		float[][] mgr = mps.newGrads();
		moe.forward(x, rIn, out, mc);
		for (int i = 0; i < 8; i++) dOut[i] = out[i] - target[i];
		moe.backward(rIn, dOut, dGateBal, mc, ms, dX, dRIn, mgr);

		float eps = 2e-3f;
		double maxRel = 0;
		for (Param p : mps.params()) {
			for (int idx = 0; idx < p.w.length; idx += Math.max(1, p.w.length / 5)) {
				float orig = p.w[idx];
				p.w[idx] = orig + eps; double lp = moeLoss(moe, x, rIn, target, dGateBal);
				p.w[idx] = orig - eps; double lm = moeLoss(moe, x, rIn, target, dGateBal);
				p.w[idx] = orig;
				double num = (lp - lm) / (2 * eps), ana = mgr[p.id][idx];
				double rel = Math.abs(num - ana) / Math.max(1e-2, Math.abs(num) + Math.abs(ana));
				maxRel = Math.max(maxRel, rel);
			}
		}
		assertTrue(maxRel < 0.015, "MoEBlock gradient mismatch: maxRel=" + maxRel);

		// 2. Verify AlphaStar Bounded Dual-Tanh SlotEncoder + Tactical Query MLP exact analytical gradients (including holdBias, ptrTac1/ptrTac2 & OOD masking)
		ParamSet sps = new ParamSet();
		dev.swordai.core.nn.SlotEncoder se = new dev.swordai.core.nn.SlotEncoder(sps, "slot", 16, rng);
		for (int i = 0; i < se.ptrQuery.weight.w.length; i++) se.ptrQuery.weight.w[i] = (float) rng.nextGaussian() * 0.25f;
		for (int i = 0; i < se.ptrTac2.weight.w.length; i++) se.ptrTac2.weight.w[i] = (float) rng.nextGaussian() * 0.25f;
		// Keep holdBias/useHoldBias O(1) during float32 finite-diff check so tiny 1e-5 logit deltas aren't lost in float32 ulp cancellation.
		se.holdBias.w[0] = 0.8f;
		se.useHoldBias.w[0] = 0.6f;
		float[] slots = new float[ObsSpec.SLOTS_SIZE];
		putSlot(slots, 1, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(slots, 3, ObsSpec.SF_OTHER, 0.50f, 0f); // Untrained junk block: MUST be masked!
		putSlot(slots, 5, ObsSpec.SF_AXE, 0.85f, 0f);
		putSlot(slots, 7, ObsSpec.SF_PEARL, 0.50f, 0f); // Stage 7 unlocked Pearl: MUST be active!
		putSlot(slots, 9, ObsSpec.SF_SHIELD, 0.5f, 0.5f);
		float[] top = new float[16], tac = new float[dev.swordai.core.nn.SlotEncoder.TAC_DIM], dTop = new float[16], dLogits = new float[ActionSpace.TOTAL_LOGITS];
		float[] logits = new float[ActionSpace.TOTAL_LOGITS], kitTgt = new float[dev.swordai.core.nn.SlotEncoder.KIT_DIM], ptrTgt = new float[10];
		for (int i = 0; i < top.length; i++) top[i] = (float) rng.nextGaussian() * 0.5f;
		for (int i = 0; i < tac.length; i++) tac[i] = (float) rng.nextGaussian() * 0.5f;
		for (int i = 0; i < kitTgt.length; i++) kitTgt[i] = (float) rng.nextGaussian() * 0.3f;
		for (int i = 0; i < ptrTgt.length; i++) ptrTgt[i] = (float) rng.nextGaussian() * 0.3f;
		dev.swordai.core.nn.SlotEncoder.Cache sc = se.newCache();
		dev.swordai.core.nn.SlotEncoder.Scratch ss = se.newScratch();
		float[][] sgr = sps.newGrads();
		se.encodeSlots(slots, sc, ss);
		se.writePointerLogits(top, tac, true, logits, sc);
		int hbOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		float[] dKit = new float[dev.swordai.core.nn.SlotEncoder.KIT_DIM];
		for (int i = 0; i < dKit.length; i++) dKit[i] = sc.kitCtx[i] - kitTgt[i];
		// Verify Target-Item mask: empty slot 0, untrained SF_OTHER slot 3, and keep action 0 are masked; Sword(1), Axe(5), Pearl(7) active!
		assertTrue(sc.keepMasked && sc.masked[0] && sc.masked[3] && !sc.masked[1] && !sc.masked[5] && !sc.masked[7],
				"Empty & untrained SF_OTHER slots masked; held Sword (1), Axe (5) & Stage 7 Pearl (7) active under Target-Item Pointer");
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, logits[hbOff], 1e-3f);
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, logits[hbOff + 1 + 0], 1e-3f);
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, logits[hbOff + 1 + 3], 1e-3f);
		for (int i = 0; i < 10; i++) {
			boolean active = i == 0 ? !sc.keepMasked : !sc.masked[i - 1];
			dLogits[hbOff + i] = active ? (logits[hbOff + i] - ptrTgt[i]) : 0f;
		}
		se.backward(slots, top, tac, dLogits, dKit, sc, ss, dTop, sgr);

		float slotEps = 5e-3f;
		double maxRelSlot = 0, wNum = 0, wAna = 0;
		String wName = "";
		int wIdx = -1;
		for (Param p : sps.params()) {
			for (int idx = 0; idx < p.w.length; idx += Math.max(1, p.w.length / 5)) {
				float orig = p.w[idx];
				p.w[idx] = orig + slotEps; double lp = slotLoss(se, slots, top, tac, kitTgt, ptrTgt);
				p.w[idx] = orig - slotEps; double lm = slotLoss(se, slots, top, tac, kitTgt, ptrTgt);
				p.w[idx] = orig;
				double num = (lp - lm) / (2 * slotEps), ana = sgr[p.id][idx];
				double rel = Math.abs(num - ana) / Math.max(1e-2, Math.abs(num) + Math.abs(ana));
				if (rel > maxRelSlot) { maxRelSlot = rel; wName = p.name; wIdx = idx; wNum = num; wAna = ana; }
			}
		}
		assertTrue(maxRelSlot < 0.015, "SlotEncoder+Pointer gradient mismatch: maxRel=" + maxRelSlot
				+ " param=" + wName + "[" + wIdx + "] num=" + wNum + " ana=" + wAna);
	}

	private static double moeLoss(dev.swordai.core.nn.MoEBlock moe, float[] x, float[] rIn, float[] tgt, float[] dGateBal) {
		float[] out = new float[x.length];
		dev.swordai.core.nn.MoEBlock.Cache c = moe.newCache();
		moe.forward(x, rIn, out, c);
		double l = 0;
		for (int i = 0; i < out.length; i++) { double d = out[i] - tgt[i]; l += 0.5 * d * d; }
		for (int e = 0; e < dev.swordai.core.nn.MoEBlock.EXPERTS; e++) l += dGateBal[e] * c.gate[e];
		return l;
	}

	private static double slotLoss(dev.swordai.core.nn.SlotEncoder se, float[] slots, float[] top, float[] tac, float[] kitTgt, float[] ptrTgt) {
		dev.swordai.core.nn.SlotEncoder.Cache c = se.newCache();
		dev.swordai.core.nn.SlotEncoder.Scratch s = se.newScratch();
		float[] logits = new float[ActionSpace.TOTAL_LOGITS];
		se.encodeSlots(slots, c, s);
		se.writePointerLogits(top, tac, true, logits, c);
		int hbOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		double l = 0;
		for (int i = 0; i < kitTgt.length; i++) { double d = c.kitCtx[i] - kitTgt[i]; l += 0.5 * d * d; }
		for (int i = 0; i < 10; i++) {
			boolean active = i == 0 ? !c.keepMasked : !c.masked[i - 1];
			if (active) { double d = logits[hbOff + i] - ptrTgt[i]; l += 0.5 * d * d; }
		}
		return l;
	}

	@Test
	void pointerHeadIsStrictlyPermutationEquivariantAndImmuneToOodServerItems() {
		SwordNet net = new SwordNet(777L);
		Random rng = new Random(777L);
		// Give non-zero query weights so pointer scores differ strongly between Sword, Axe, Gap, Potion, and Empty slots.
		for (int i = 0; i < net.slotEncoder.ptrQuery.weight.w.length; i++) {
			net.slotEncoder.ptrQuery.weight.w[i] = (float) rng.nextGaussian() * 0.4f;
		}
		Obs a = randomObs(rng), b = new Obs();
		b.copyFrom(a);
		Arrays.fill(a.slots, 0f); Arrays.fill(b.slots, 0f);
		// Layout A (clean training arena): Sword in 0 (held), Axe in 2, Gap in 5, Heal Pot in 6, Pearl in 7, Web in 8, Shield in offhand
		putSlot(a.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(a.slots, 2, ObsSpec.SF_AXE, 0.85f, 0f);
		putSlot(a.slots, 5, ObsSpec.SF_GAP, 0.65f, 0f);
		putSlot(a.slots, 6, ObsSpec.SF_POTION, 1.00f, 0f);
		putSlot(a.slots, 7, ObsSpec.SF_PEARL, 0.50f, 0f);
		putSlot(a.slots, 8, ObsSpec.SF_WEB, 0.50f, 0f);
		putSlot(a.slots, 9, ObsSpec.SF_SHIELD, 0.5f, 0.5f);
		// Layout B (real SMP server with scrambled hotbar + untrained Armor/XP/Other + full backpack!):
		putSlot(b.slots, 7, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(b.slots, 1, ObsSpec.SF_AXE, 0.85f, 0f);
		putSlot(b.slots, 8, ObsSpec.SF_GAP, 0.65f, 0f);
		putSlot(b.slots, 3, ObsSpec.SF_POTION, 1.00f, 0f);
		putSlot(b.slots, 0, ObsSpec.SF_PEARL, 0.50f, 0f);
		putSlot(b.slots, 2, ObsSpec.SF_WEB, 0.50f, 0f);
		putSlot(b.slots, 4, ObsSpec.SF_ARMOR_XP, 0.50f, 0f);
		putSlot(b.slots, 5, ObsSpec.SF_OTHER, 0.50f, 0f);
		putSlot(b.slots, 9, ObsSpec.SF_SHIELD, 0.5f, 0.5f);
		for (int bp = 10; bp < 25; bp++) putSlot(b.slots, bp, ObsSpec.SF_ARMOR_XP, 0.85f, 0f);

		SwordNet.Workspace wsA = net.newWorkspace(), wsB = net.newWorkspace();
		float[] h0 = new float[ObsMemory.GRU_HIDDEN], hist = new float[ObsMemory.HIST], seen = new float[ObsMemory.SEEN];
		net.forward(wsA, wsA.step, a.peri, a.fovea, a.vec, a.slots, a.terrain, hist, seen, h0, null);
		net.forward(wsB, wsB.step, b.peri, b.fovea, b.vec, b.slots, b.terrain, hist, seen, h0, null);

		// Kit context & non-pointer heads MUST be bit-for-bit identical despite scrambled hotbar + OOD Armor/XP/Other/Backpack!
		assertArrayEquals(wsA.step.kitCtx(), wsB.step.kitCtx(), 1e-5f, "Kit context must be permutation-invariant & OOD-immune");
		int hb = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, wsA.step.logits[hb], 1e-3f);
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, wsB.step.logits[hb], 1e-3f);
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, wsB.step.logits[hb + 1 + 4], 1e-3f, "Untrained Armor/XP slot 4 must be masked");
		assertEquals(dev.swordai.core.nn.SlotEncoder.MASK_LOGIT, wsB.step.logits[hb + 1 + 5], 1e-3f, "Untrained Other slot 5 must be masked");
		assertEquals(wsA.step.logits[hb + 1 + 0], wsB.step.logits[hb + 1 + 7], 1e-5f, "Selected Sword pointer logit must follow slot 0->7");
		assertEquals(wsA.step.logits[hb + 1 + 2], wsB.step.logits[hb + 1 + 1], 1e-5f, "Axe pointer logit must follow slot 2->1");
		assertEquals(wsA.step.logits[hb + 1 + 5], wsB.step.logits[hb + 1 + 8], 1e-5f, "Gap pointer logit must follow slot 5->8");
		assertEquals(wsA.step.logits[hb + 1 + 6], wsB.step.logits[hb + 1 + 3], 1e-5f, "Heal Pot pointer logit must follow slot 6->3");
		assertEquals(wsA.step.logits[hb + 1 + 7], wsB.step.logits[hb + 1 + 0], 1e-5f, "Stage 7 Pearl pointer logit must follow slot 7->0");
		assertEquals(wsA.step.logits[hb + 1 + 8], wsB.step.logits[hb + 1 + 2], 1e-5f, "Stage 7 Web pointer logit must follow slot 8->2");
		assertEquals(wsA.step.logits[ActionSpace.OFFSETS[ActionSpace.USE_ITEM] + 1],
				wsB.step.logits[ActionSpace.OFFSETS[ActionSpace.USE_ITEM] + 1], 1e-5f, "USE_ITEM logit must be 100% OOD-immune");
	}

	@Test
	void capsTemporalSmoothnessMatchesFiniteDifferences() {
		Random rng = new Random(2026L);
		float[] zPrev = new float[ActionSpace.TOTAL_LOGITS], zCur = new float[ActionSpace.TOTAL_LOGITS];
		for (int i = 0; i < zPrev.length; i++) {
			zPrev[i] = (float) rng.nextGaussian() * 0.7f;
			zCur[i] = (float) rng.nextGaussian() * 0.7f;
		}
		float[] pPrev = new float[ActionSpace.TOTAL_LOGITS], pCur = new float[ActionSpace.TOTAL_LOGITS];
		dev.swordai.core.rl.Policy.allProbs(zPrev, pPrev);
		dev.swordai.core.rl.Policy.allProbs(zCur, pCur);
		float[] gPrev = new float[ActionSpace.TOTAL_LOGITS], gCur = new float[ActionSpace.TOTAL_LOGITS];
		float[] yawBins = new float[ActionSpace.YAW_BINS.length];
		for (int i = 0; i < yawBins.length; i++) yawBins[i] = ActionSpace.YAW_BINS[i] / 25f;

		LeaguePpo.addCapsProbGrad(ActionSpace.USE_ITEM, pPrev, pCur, 0.08f, gPrev, gCur);
		LeaguePpo.addCapsProbGrad(ActionSpace.HOTBAR_SLOT, pPrev, pCur, 0.05f, gPrev, gCur);
		LeaguePpo.addCapsExpectedGrad(ActionSpace.YAW, yawBins, pPrev, pCur, 0.004f, gPrev, gCur);

		float eps = 2e-3f;
		double maxErr = 0;
		for (int side = 0; side < 2; side++) {
			float[] z = side == 0 ? zPrev : zCur;
			float[] g = side == 0 ? gPrev : gCur;
			for (int h : new int[]{ActionSpace.USE_ITEM, ActionSpace.HOTBAR_SLOT, ActionSpace.YAW}) {
				int off = ActionSpace.OFFSETS[h], n = ActionSpace.SIZES[h];
				for (int i = 0; i < n; i++) {
					float orig = z[off + i];
					z[off + i] = orig + eps; double lp = capsLoss(zPrev, zCur, yawBins);
					z[off + i] = orig - eps; double lm = capsLoss(zPrev, zCur, yawBins);
					z[off + i] = orig;
					double num = (lp - lm) / (2 * eps);
					maxErr = Math.max(maxErr, Math.abs(num - g[off + i]));
				}
			}
		}
		assertTrue(maxErr < 1e-4, "CAPS temporal smoothness gradient mismatch: maxErr=" + maxErr);
	}

	private static double capsLoss(float[] zPrev, float[] zCur, float[] yawBins) {
		float[] pp = new float[ActionSpace.TOTAL_LOGITS], pc = new float[ActionSpace.TOTAL_LOGITS];
		dev.swordai.core.rl.Policy.allProbs(zPrev, pp);
		dev.swordai.core.rl.Policy.allProbs(zCur, pc);
		double l = 0;
		for (int[] hc : new int[][]{{ActionSpace.USE_ITEM, 80}, {ActionSpace.HOTBAR_SLOT, 50}}) {
			int off = ActionSpace.OFFSETS[hc[0]], n = ActionSpace.SIZES[hc[0]];
			double coef = hc[1] / 1000.0;
			for (int i = 0; i < n; i++) { double d = pc[off + i] - pp[off + i]; l += 0.5 * coef * d * d; }
		}
		int yOff = ActionSpace.OFFSETS[ActionSpace.YAW];
		double mp = 0, mc = 0;
		for (int i = 0; i < yawBins.length; i++) { mp += pp[yOff + i] * yawBins[i]; mc += pc[yOff + i] * yawBins[i]; }
		l += 0.5 * 0.004 * (mc - mp) * (mc - mp);
		return l;
	}

	@Test
	void net2NetSurgeryFromRealSwordMasterAnchorPreservesWeightsAndLearnsSmp() throws Exception {
		Path swordMaster = Path.of("..", "run", "swordai", "anchors", "sword-master.bin");
		if (!Files.exists(swordMaster)) return;
		LeagueLearner learner = new LeagueLearner(128, 99L);
		assertTrue(learner.load(swordMaster), "Must load legacy Stage 5 sword-master.bin cleanly via Net2Net surgery");
		assertFalse(learner.hasNonFiniteWeights(), "No NaN/Inf weights after Net2Net surgery");
		assertTrue(learner.actor.gruWeightNorm() > 1.0f, "Must preserve trained Stage 5 GRU weights: norm=" + learner.actor.gruWeightNorm());
		assertFalse(LeagueLearner.hasSmpWeights(learner.actor), "Freshly surgeried actor must have zero SMP output weights on tick 0");

		// Verify neutral SMP biases hold steady on tick 0 (do not spam USE_ITEM, OFFHAND_SWAP, or INVENTORY)
		SwordNet.Workspace ws = learner.actor.newWorkspace();
		Obs probe = randomObs(new Random(5L));
		putSlot(probe.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		learner.actor.forward(ws, ws.step, probe.peri, probe.fovea, probe.vec, probe.slots, probe.terrain,
				new float[ObsMemory.HIST], new float[ObsMemory.SEEN], new float[ObsMemory.GRU_HIDDEN], null);
		float[] p = new float[ActionSpace.TOTAL_LOGITS];
		dev.swordai.core.rl.Policy.allProbs(ws.step.logits, p);
		assertTrue(p[ActionSpace.OFFSETS[ActionSpace.USE_ITEM]] > 0.75f, "Tick-0 USE_ITEM=0 should dominate when SC_OWN_USING=0");
		assertTrue(p[ActionSpace.OFFSETS[ActionSpace.OFFHAND_SWAP]] > 0.85f, "Tick-0 OFFHAND_SWAP=0 should dominate");
		// Verify Schmitt-trigger useHoldBias sustains USE_ITEM=1 cleanly once SC_OWN_USING=1 with Shield (solves 1.8t Bernoulli shield flicking!)
		putSlot(probe.slots, ObsSpec.OFFHAND_SLOT, ObsSpec.SF_SHIELD, 0.5f, 0.5f);
		probe.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_USING] = 1f;
		learner.actor.forward(ws, ws.step, probe.peri, probe.fovea, probe.vec, probe.slots, probe.terrain,
				new float[ObsMemory.HIST], new float[ObsMemory.SEEN], new float[ObsMemory.GRU_HIDDEN], null);
		dev.swordai.core.rl.Policy.allProbs(ws.step.logits, p);
		assertTrue(p[ActionSpace.OFFSETS[ActionSpace.USE_ITEM] + 1] > 0.75f, "Schmitt-trigger useHoldBias must sustain USE_ITEM=1 when SC_OWN_USING=1: " + p[ActionSpace.OFFSETS[ActionSpace.USE_ITEM] + 1]);

		// Run 1 PPO update anchored to surgeried sword-master priorNet and confirm MoE + Pointer + Terrain start learning!
		SwordNet prior = LeagueLearner.loadActorOnly(swordMaster);
		Random rng = new Random(12L);
		LeagueLearner.Decision dec = new LeagueLearner.Decision();
		for (int t = 0; t < 128; t++) {
			Obs o = randomObs(rng);
			putSlot(o.slots, t % 9, ObsSpec.SF_SWORD, 0.85f, 1f);
			putSlot(o.slots, (t + 3) % 9, ObsSpec.SF_AXE, 0.85f, 0f);
			o.terrain[17] = 0.5f; // 1-block step directly ahead
			learner.decide(o, ActionSpace.PHASE1_HEADS, false, 1f, dec);
			learner.record(o, ActionSpace.PHASE1_HEADS, dec, (t % 32 == 31) ? 1f : 0.01f, t % 32 == 31, null, 0f);
		}
		LeaguePpo.Stats st = learner.update(0f, prior, 0.02f, 0f);
		assertTrue(Float.isFinite(st.policyLoss) && Float.isFinite(st.valueLoss));
		assertTrue(LeagueLearner.hasSmpWeights(learner.actor), "MoE / Pointer / Kit weights must receive gradients on update 1");
		for (int e = 0; e < dev.swordai.core.nn.MoEBlock.EXPERTS; e++) {
			assertTrue(st.moeUsage[e] > 0.10f && st.moeUsage[e] < 0.45f, "MoE expert " + e + " usage balanced: " + st.moeUsage[e]);
		}
	}

	@Test
	void hlGaussCriticMatchesFiniteDifferences() {
		SwordCritic critic = new SwordCritic(31415L);
		Random rng = new Random(31415L);
		float[] vec = new float[ObsSpec.VEC], priv = new float[ObsSpec.PRIV];
		float[] gru = new float[ObsMemory.GRU_HIDDEN], kit = new float[dev.swordai.core.nn.SlotEncoder.KIT_DIM], terr = new float[ObsSpec.TERRAIN_SIZE];
		for (int i = 0; i < vec.length; i++) vec[i] = (float) rng.nextGaussian() * 0.3f;
		for (int i = 0; i < priv.length; i++) priv[i] = (float) rng.nextGaussian() * 0.3f;
		for (int i = 0; i < kit.length; i++) kit[i] = (float) rng.nextGaussian() * 0.3f;
		for (int i = 0; i < terr.length; i++) terr[i] = (float) rng.nextGaussian() * 0.3f;

		float[] tgtProbs = new float[SwordCritic.BINS];
		SwordCritic.hlGaussTarget(0.85f, tgtProbs);
		double sumP = 0;
		for (float q : tgtProbs) { assertTrue(q >= 0f); sumP += q; }
		assertEquals(1.0, sumP, 1e-5, "HL-Gauss target histogram must sum to 1.0");

		SwordCritic.Workspace ws = critic.newWorkspace();
		ParamSet.zeroGrads(ws.grads);
		critic.forward(ws, vec, priv, gru, kit, terr);
		float ce = critic.backwardHlGauss(ws, 0.85f, 0.5f);
		assertTrue(Float.isFinite(ce) && ce > 0f);

		float eps = 2e-3f;
		double maxRel = 0;
		for (Param p : critic.params.params()) {
			for (int idx = 0; idx < p.w.length; idx += Math.max(1, p.w.length / 5)) {
				float orig = p.w[idx];
				p.w[idx] = orig + eps; double lp = hlLoss(critic, vec, priv, gru, kit, terr, 0.85f, 0.5f);
				p.w[idx] = orig - eps; double lm = hlLoss(critic, vec, priv, gru, kit, terr, 0.85f, 0.5f);
				p.w[idx] = orig;
				double num = (lp - lm) / (2 * eps), ana = ws.grads[p.id][idx];
				double rel = Math.abs(num - ana) / Math.max(1e-2, Math.abs(num) + Math.abs(ana));
				maxRel = Math.max(maxRel, rel);
			}
		}
		assertTrue(maxRel < 0.015, "HL-Gauss Critic gradient mismatch: maxRel=" + maxRel);
	}

	private static double hlLoss(SwordCritic critic, float[] vec, float[] priv, float[] gru, float[] kit, float[] terr, float target, float weight) {
		SwordCritic.Workspace ws = critic.newWorkspace();
		critic.forward(ws, vec, priv, gru, kit, terr);
		return weight * critic.backwardHlGauss(ws, target, 1f);
	}

	@Test
	void upgoPropagatesPositiveHorizonWithoutPunishingLaterBlunder() {
		LeagueRollout r = new LeagueRollout(4);
		Obs o = new Obs();
		int[] a = new int[ActionSpace.HEADS];
		float[] zH = new float[ObsMemory.HIST], zS = new float[ObsMemory.SEEN], zG = new float[ObsMemory.GRU_HIDDEN];
		// Step 0: smart Web/Pearl setup (r=0, V=0.1); Step 1: heals big (+0.8, V=0.5); Step 2: later blunder (-1.0, V=0.7, done)
		r.add(o, zH, zS, zG, ActionSpace.PHASE1_HEADS, a, -1f, 0.10f, 0.0f, false, null, 0f);
		r.add(o, zH, zS, zG, ActionSpace.PHASE1_HEADS, a, -1f, 0.50f, 0.80f, false, null, 0f);
		r.add(o, zH, zS, zG, ActionSpace.PHASE1_HEADS, a, -1f, 0.70f, -1.0f, true, null, 0f);
		r.computeGae(0f, 0.99f, 0.95f);
		// Step 2 blundered (-1.0 < V=0.7) -> UPGO bootstraps step 1 at V(2)=0.70 instead of -1.0!
		// So G_1 = 0.80 + 0.99 * 0.70 = 1.493 (> V_1=0.50), G_0 = 0 + 0.99 * 1.493 = 1.478 (> V_0=0.10)!
		assertEquals(0f, r.upgoAdv[2], 1e-5f, "Blunder step must have 0 UPGO advantage");
		assertTrue(r.upgoAdv[1] > 0.9f, "Step 1 healing must keep positive UPGO credit despite later blunder: " + r.upgoAdv[1]);
		assertTrue(r.upgoAdv[0] > 1.3f, "Step 0 setup must propagate UPGO credit across horizon: " + r.upgoAdv[0]);
	}

	@Test
	void visualOdometryCompassTracksTurnAndPearlTeleport() {
		dev.swordai.core.rl.SightTracker st = new dev.swordai.core.rl.SightTracker();
		float[] seen = new float[ObsSpec.STATS], empty = new float[ObsSpec.STATS], vec = new float[ObsSpec.VEC];
		// Facing yaw=0 (+Z), opponent visible dead center at ~4 blocks ahead!
		float appH = dev.swordai.core.vision.ViewGeometry.apparentSize(1.8f, 4.0f);
		seen[ObsSpec.ST_ANY_VISIBLE] = 1f;
		seen[ObsSpec.ST_ANY_X] = 0f;
		seen[ObsSpec.ST_TOP] = appH * 0.5f;
		seen[ObsSpec.ST_BOTTOM] = -appH * 0.5f;
		st.update(seen, 0f, 0f, 0f, 0f, 0f, 0f);
		st.write(vec);
		assertEquals(0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_SIN_YAW], 1e-3f);
		assertEquals(1f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_COS_YAW], 1e-3f);
		assertEquals(4f / 24f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST], 0.02f);
		assertEquals(0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_AGE], 1e-4f);

		// Turn 180 deg away (yaw=180) and Pearl 20 blocks backward along -Z (ownDz = -20): enemy is now ~24 blocks dead behind!
		st.update(empty, 180f, 0f, 180f, 0f, 0f, -20f);
		st.write(vec);
		assertEquals(0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_SIN_YAW], 1e-3f);
		assertEquals(-1f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_COS_YAW], 1e-3f, "Opponent must read dead behind (-1)");
		assertEquals(1.0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST], 0.02f, "Post-pearl distance must read ~24 blocks (1.0)");
		assertEquals(0.01f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_AGE], 1e-4f, "5s memory clock = 1/100 after 1 unseen tick");

		// Turn 90 deg right (yaw=90 -> facing -X; enemy at +Z is 90 deg LEFT -> sinYaw = -1, cosYaw = 0)!
		st.update(empty, 90f, 0f, 90f, 0f, 0f, 0f);
		st.write(vec);
		assertEquals(-1f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_SIN_YAW], 1e-3f, "Facing -X, enemy at +Z must be 90 deg left (-1)");
		assertEquals(0f, vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_COS_YAW], 1e-3f);
	}

	@Test
	void smpOnlySupervisedStepPreservesPureSwordAndHeldItemBlindWeightsExact() {
		LeagueLearner learner = new LeagueLearner(128, 888L);
		Random rng = new Random(888L);
		// Snapshot EVERY param outside isSmpSearchParam (all Pure Sword core + held-item-blind kit.*/ar.use.*/use.*/tac.heads.b/slot.hold.b/slot.useHold.b)!
		java.util.Map<String, float[]> before = new java.util.HashMap<>();
		for (Param p : learner.actor.params.params()) {
			if (!SwordNet.isSmpSearchParam(p.name)) before.put(p.name, p.w.clone());
		}
		assertTrue(before.containsKey("kit.heads.w") && before.containsKey("ar.use.w") && before.containsKey("use.hold.b")
				&& before.containsKey("tac.heads.b") && before.containsKey("slot.hold.b") && before.containsKey("slot.useHold.b"),
				"Held-item-blind USE_ITEM / hysteresis params must be frozen during smpOnly supervised steps");
		Obs o = randomObs(rng);
		putSlot(o.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(o.slots, 4, ObsSpec.SF_AXE, 0.85f, 0f);
		byte[] act = new byte[ActionSpace.HEADS];
		act[ActionSpace.HOTBAR_SLOT] = 5; act[ActionSpace.USE_ITEM] = 1; act[ActionSpace.PITCH] = 10;
		int smpItemHeads = ActionSpace.PHASE1_HEADS & ~ActionSpace.SWORD_HEADS;
		int[] masks = {smpItemHeads | (1 << ActionSpace.PITCH)};
		float ce = learner.ppo.supervisedStep(learner.actor, new byte[][]{o.peri}, new byte[][]{o.fovea}, new float[][]{o.vec},
				new float[][]{o.slots}, new float[][]{o.terrain}, new float[][]{new float[ObsMemory.HIST]},
				new float[][]{new float[ObsMemory.SEEN]}, new float[][]{new float[ObsMemory.GRU_HIDDEN]},
				new byte[][]{act}, masks, 1, 1e-3f, smpItemHeads, true);
		assertTrue(Float.isFinite(ce) && ce > 0f);
		// EVERY single Pure Sword AND held-item-blind param must be BIT-FOR-BIT identical (0.000 drift)!
		for (Param p : learner.actor.params.params()) {
			if (!SwordNet.isSmpSearchParam(p.name)) {
				assertArrayEquals(before.get(p.name), p.w, 0f, "SMP-only step must NOT modify param: " + p.name);
			}
		}
	}

	@Test
	void stage8Net2NetSurgeryFromSwordMasterAndStage7PreservesWeightsAndZeroOod() throws Exception {
		Path[] anchors = {
				Path.of("..", "run", "swordai", "anchors", "sword-master.bin"),
				Path.of("..", "run", "swordai", "anchors", "smp-stage7-run145.bin")
		};
		for (Path anchor : anchors) {
			if (!Files.exists(anchor)) continue;
			LeagueLearner learner = new LeagueLearner(128, 146L);
			assertTrue(learner.load(anchor), "Must Net2Net-upgrade anchor to Stage 8 (VEC=165, SLOT_FEATS=24, TAC_DIM=40): " + anchor);
			assertFalse(learner.hasNonFiniteWeights(), "No NaN/Inf weights after Stage 8 surgery: " + anchor);
			assertTrue(learner.actor.gruWeightNorm() > 5.0f, "Must preserve 256-GRU weights: " + learner.actor.gruWeightNorm());
			assertEquals(SlotEncoder.INIT_HOLD_BIAS, learner.actor.slotEncoder.holdBias.w[0], 1e-5f,
					"Stage 8 upgrade must unlock slot.hold.b -> 0.8f so play-temp T=0.65 can initiate item switches");
			assertTrue(learner.actor.slotEncoder.useHoldBias.w[0] >= 3.5f, "useHoldBias must remain high for mid-bite Gaps/drinkable pots");

			// Verify 0.000000 OOD drift when adding Armor/XP/Other & Backpack slots alongside scrambled SMP hotbar:
			Obs clean = randomObs(new Random(99L));
			Arrays.fill(clean.slots, 0f);
			putSlot(clean.slots, 2, ObsSpec.SF_SWORD, 0.85f, 1f);
			putSlot(clean.slots, 6, ObsSpec.SF_POTION, 1.0f, 0f);
			Obs noisy = new Obs();
			noisy.copyFrom(clean);
			putSlot(noisy.slots, 0, ObsSpec.SF_OTHER, 0.5f, 0f);
			putSlot(noisy.slots, 4, ObsSpec.SF_ARMOR_XP, 0.85f, 0f);
			putSlot(noisy.slots, 15, ObsSpec.SF_GAP, 0.65f, 0f); // backpack slot
			SwordNet.Workspace ws = learner.actor.newWorkspace();
			float[] zH = new float[ObsMemory.HIST], zS = new float[ObsMemory.SEEN], zG = new float[ObsMemory.GRU_HIDDEN];
			learner.actor.forward(ws, ws.step, clean.peri, clean.fovea, clean.vec, clean.slots, clean.terrain, zH, zS, zG, null);
			float[] baseLogits = ws.step.logits.clone();
			learner.actor.forward(ws, ws.step, noisy.peri, noisy.fovea, noisy.vec, noisy.slots, noisy.terrain, zH, zS, zG, null);
			for (int h = 0; h < ActionSpace.HEADS; h++) {
				if (h == ActionSpace.HOTBAR_SLOT) continue; // noisy hotbar slots are masked to -1e6 while valid slots stay identical
				int off = ActionSpace.OFFSETS[h];
				for (int i = 0; i < ActionSpace.SIZES[h]; i++) {
					assertEquals(baseLogits[off + i], ws.step.logits[off + i], 1e-6f, "OOD items must cause 0.000000 drift on head " + h);
				}
			}
			int hOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
			assertEquals(baseLogits[hOff + 1 + 2], ws.step.logits[hOff + 1 + 2], 1e-6f, "Sword pointer logit must be OOD-invariant");
			assertEquals(baseLogits[hOff + 1 + 6], ws.step.logits[hOff + 1 + 6], 1e-6f, "Potion pointer logit must be OOD-invariant");
			assertTrue(ws.step.logits[hOff + 1] <= SlotEncoder.MASK_LOGIT * 0.5f, "SF_OTHER hotbar slot must be hard-masked");
		}
	}

	@Test
	void stage8CompositionalOffhandAndPotionSlotsDistinct() {
		assertEquals(25, ObsSpec.SLOT_FEATS);
		assertEquals(165, ObsSpec.VEC);
		assertEquals(48, SlotEncoder.TAC_DIM);
		SwordNet net = new SwordNet(146L);
		// Give slotIn/ptrTac2/tacHeads non-zero weights so compositional differences propagate cleanly to logits:
		Random rng = new Random(146L);
		for (Param p : net.params.params()) {
			if (p.name.equals("slot.ptrTac2.w") || p.name.equals("tac.heads.w") || p.name.equals("kit.heads.w")) {
				for (int i = 0; i < p.w.length; i++) p.w[i] = (float) (rng.nextGaussian() * 0.25);
			}
		}
		Obs base = randomObs(rng);
		Arrays.fill(base.slots, 0f);
		putSlot(base.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		base.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] = 1f;

		// 1) Offhand Shield vs Offhand Cooked Beef (Pot PvP):
		Obs offShield = new Obs(); offShield.copyFrom(base);
		putSlot(offShield.slots, ObsSpec.OFFHAND_SLOT, ObsSpec.SF_SHIELD, 0.5f, 0.5f);
		Obs offSteak = new Obs(); offSteak.copyFrom(base);
		putSlot(offSteak.slots, ObsSpec.OFFHAND_SLOT, ObsSpec.SF_GAP, 0.2f, 0.5f);
		offSteak.slots[ObsSpec.OFFHAND_SLOT * ObsSpec.SLOT_FEATS + ObsSpec.SF_FOOD_VALUE] = 0.40f;

		SwordNet.Workspace ws = net.newWorkspace();
		float[] zH = new float[ObsMemory.HIST], zS = new float[ObsMemory.SEEN], zG = new float[ObsMemory.GRU_HIDDEN];
		net.forward(ws, ws.step, offShield.peri, offShield.fovea, offShield.vec, offShield.slots, offShield.terrain, zH, zS, zG, null);
		float[] lShield = ws.step.logits.clone();
		net.forward(ws, ws.step, offSteak.peri, offSteak.fovea, offSteak.vec, offSteak.slots, offSteak.terrain, zH, zS, zG, null);
		float diffOffhand = 0f;
		for (int i = 0; i < lShield.length; i++) diffOffhand = Math.max(diffOffhand, Math.abs(lShield[i] - ws.step.logits[i]));
		assertTrue(diffOffhand > 1e-3f, "Offhand Shield vs Offhand Steak must produce distinct logits: " + diffOffhand);

		// 2) Compositional Potions: Splash Heal II vs Drinkable Speed II vs Splash Speed II vs Strength II vs Fire Res:
		int[][] potConfigs = {
				{1, ObsSpec.SF_EFF_HEAL},
				{0, ObsSpec.SF_EFF_SPEED},
				{1, ObsSpec.SF_EFF_SPEED},
				{0, ObsSpec.SF_EFF_STRENGTH},
				{0, ObsSpec.SF_EFF_FIRE_RES}
		};
		float[][] potLogits = new float[potConfigs.length][];
		for (int k = 0; k < potConfigs.length; k++) {
			Obs o = new Obs(); o.copyFrom(base);
			putSlot(o.slots, 3, ObsSpec.SF_POTION, 1.0f, 0f);
			int pOff = 3 * ObsSpec.SLOT_FEATS;
			o.slots[pOff + ObsSpec.SF_IS_SPLASH] = potConfigs[k][0];
			o.slots[pOff + potConfigs[k][1]] = 1.0f;
			net.forward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain, zH, zS, zG, null);
			potLogits[k] = ws.step.logits.clone();
		}
		for (int a = 0; a < potConfigs.length; a++) {
			for (int b = a + 1; b < potConfigs.length; b++) {
				float maxD = 0f;
				for (int i = 0; i < potLogits[a].length; i++) maxD = Math.max(maxD, Math.abs(potLogits[a][i] - potLogits[b][i]));
				assertTrue(maxD > 1e-4f, "Compositional potion pair (" + a + "," + b + ") must be distinguishable: " + maxD);
			}
		}
	}

	@Test
	void stage8ContextGatedPriorKlReleasesLedgeJumpAndMultiKitActions() {
		Random rng = new Random(146L);
		SwordNet prior = new SwordNet(520L);
		// Build a learner with slightly perturbed actor so KL != 0 whenever priorMask != 0:
		LeagueLearner lFlat = new LeagueLearner(64, 146L);
		LeagueLearner lMulti = new LeagueLearner(64, 146L);
		LeagueLearner lLedge = new LeagueLearner(64, 146L);
		LeagueLearner.Decision dec = new LeagueLearner.Decision();
		for (int t = 0; t < 64; t++) {
			Obs oFlat = randomObs(rng);
			oFlat.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] = 1f;
			oFlat.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH] = 1.0f;
			oFlat.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OPP_USING] = 0f;
			oFlat.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_ON_FIRE] = 0f;
			oFlat.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_IN_WEB] = 0f;
			oFlat.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_STEP_AHEAD] = 0f;
			oFlat.priv[ObsSpec.PV_KIT_HAS_SHIELD] = 0f;
			oFlat.priv[ObsSpec.PV_KIT_HAS_AXE] = 0f;
			putSlot(oFlat.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
			boolean done = (t == 63);
			lFlat.decide(oFlat, ActionSpace.SWORD_HEADS, false, 1f, dec);
			lFlat.record(oFlat, ActionSpace.SWORD_HEADS, dec, done ? 1f : 0f, done, null, 0f);

			// Multi-kit (Pot PvP / SMP) while holding a non-Sword item (Pot/Axe/Gap/Pearl/Web): priorKl MUST be exact 0.0!
			Obs oMulti = new Obs(); oMulti.copyFrom(oFlat);
			oMulti.priv[ObsSpec.PV_KIT_HAS_AXE] = 1f; // multiKit=true (covers BOTH Pot PvP & SMP!)
			oMulti.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] = 0f;
			oMulti.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH] = 0.45f;
			Arrays.fill(oMulti.slots, 0f);
			putSlot(oMulti.slots, 0, ObsSpec.SF_SWORD, 0.85f, 0f);
			putSlot(oMulti.slots, 2, ObsSpec.SF_POTION, 1.0f, 1f);
			lMulti.decide(oMulti, ActionSpace.PHASE1_HEADS, false, 1f, dec);
			lMulti.record(oMulti, ActionSpace.PHASE1_HEADS, dec, done ? 1f : 0f, done, null, 0f);

			// 1-block ledge ahead on Pure Sword with only JUMP head unlocked -> priorKl on JUMP MUST be exact 0.0!
			Obs oLedge = new Obs(); oLedge.copyFrom(oFlat);
			oLedge.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_STEP_AHEAD] = 1f;
			int jumpOnly = 1 << ActionSpace.JUMP;
			lLedge.decide(oLedge, jumpOnly, false, 1f, dec);
			lLedge.record(oLedge, jumpOnly, dec, done ? 1f : 0f, done, null, 0f);
		}
		LeaguePpo.Stats sFlat = lFlat.update(0f, prior, 0.02f, 0f);
		LeaguePpo.Stats sMulti = lMulti.update(0f, prior, 0.02f, 0f);
		LeaguePpo.Stats sLedge = lLedge.update(0f, prior, 0.02f, 0f);
		assertTrue(sFlat.priorKl > 1e-4f, "Flat Pure Sword must stay anchored to priorNet: " + sFlat.priorKl);
		assertEquals(0f, sMulti.priorKl, 1e-7f, "Multi-kit non-Sword ticks must have ZERO priorKl tether");
		assertEquals(0f, sLedge.priorKl, 1e-7f, "1-block ledge stepAhead=1 must have ZERO JUMP priorKl tether");
	}

	@Test
	void stage8v2ConsumableAimGateAndExplorationUnblockGradientsExact() {
		SwordNet net = new SwordNet(147L);
		Random rng = new Random(147L);
		for (Param p : net.params.params()) {
			if (p.name.equals("tac.heads.w") || p.name.equals("heads.w") || p.name.equals("ar.use.w") || p.name.equals("ar.attack.w")) {
				for (int i = 0; i < p.w.length; i++) p.w[i] = (float) (rng.nextGaussian() * 0.2);
			}
		}
		Obs o = randomObs(rng);
		Arrays.fill(o.slots, 0f);
		o.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_STEP_AHEAD] = 1f;
		o.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_AXE] = 1f;
		o.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OPP_USING] = 1f;
		putSlot(o.slots, 2, ObsSpec.SF_POTION, 1.0f, 1f);
		putSlot(o.slots, ObsSpec.OFFHAND_SLOT, ObsSpec.SF_GAP, 0.2f, 0.5f);
		o.slots[ObsSpec.OFFHAND_SLOT * ObsSpec.SLOT_FEATS + ObsSpec.SF_FOOD_VALUE] = 0.4f;

		float[] zH = new float[ObsMemory.HIST], zS = new float[ObsMemory.SEEN], zG = new float[ObsMemory.GRU_HIDDEN];
		byte[] act = new byte[ActionSpace.HEADS]; act[ActionSpace.FORWARD] = 1; act[ActionSpace.HOTBAR_SLOT] = 3;
		float[] weights = new float[ActionSpace.TOTAL_LOGITS];
		int hbOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT], hbEnd = hbOff + ActionSpace.SIZES[ActionSpace.HOTBAR_SLOT];
		for (int i = 0; i < weights.length; i++) weights[i] = (i >= hbOff && i < hbEnd) ? 0f : (float) rng.nextGaussian();

		SwordNet.Workspace ws = net.newWorkspace();
		net.forward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain, zH, zS, zG, null);
		net.condition(ws, ws.step, act);
		ParamSet.zeroGrads(ws.grads);
		System.arraycopy(weights, 0, ws.dLogits, 0, weights.length);
		net.backward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain, zH, zS, null, null, null);

		Param[] checkParams = {net.terrStepBias, net.axeBreakBias, net.smpAimGate, net.itemUseBias};
		float eps = 1e-3f;
		for (Param p : checkParams) {
			float analytic = ws.grads[p.id][0];
			float orig = p.w[0];
			p.w[0] = orig + eps;
			net.forward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain, zH, zS, zG, null);
			net.condition(ws, ws.step, act);
			double lPlus = 0.0; for (int i = 0; i < weights.length; i++) lPlus += (double) weights[i] * ws.step.logits[i];
			p.w[0] = orig - eps;
			net.forward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain, zH, zS, zG, null);
			net.condition(ws, ws.step, act);
			double lMinus = 0.0; for (int i = 0; i < weights.length; i++) lMinus += (double) weights[i] * ws.step.logits[i];
			p.w[0] = orig;
			double numeric = (lPlus - lMinus) / (2.0 * eps);
			assertEquals(numeric, analytic, 1e-2, "Gradient mismatch for " + p.name);
		}
		// Verify Stage 8 Phase A freezePointer keeps ptrQ/ptrTac2/hold.b bit-for-bit frozen while tacHeads & slot.ptrTac1 & itemUseBias train freely!
		LeagueLearner l = new LeagueLearner(64, 148L);
		java.util.Map<String, float[]> ptrBefore = new java.util.HashMap<>();
		for (Param p : l.actor.params.params()) if (SwordNet.isPointerOutputParam(p.name)) ptrBefore.put(p.name, p.w.clone());
		float itemUseBefore = l.actor.itemUseBias.w[0];
		LeagueLearner.Decision dec = new LeagueLearner.Decision();
		for (int t = 0; t < 64; t++) {
			Obs o2 = randomObs(rng);
			Arrays.fill(o2.slots, 0f);
			putSlot(o2.slots, 0, ObsSpec.SF_SWORD, 0.85f, 0f);
			putSlot(o2.slots, 2, ObsSpec.SF_POTION, 1.0f, 1f);
			o2.priv[ObsSpec.PV_KIT_HAS_AXE] = 1f;
			int lockMask = ActionSpace.PHASE1_HEADS & ~(1 << ActionSpace.HOTBAR_SLOT) & ~(1 << ActionSpace.OFFHAND_SWAP);
			l.decide(o2, lockMask, false, 1f, dec);
			assertEquals(0, dec.action[ActionSpace.HOTBAR_SLOT], "Lock-In-Hand mask must prevent tick-0 hotbar switches");
			l.record(o2, lockMask, dec, t == 63 ? 1f : 0f, t == 63, null, 0f);
		}
		l.update(0f, null, 0f, 0f, true);
		for (Param p : l.actor.params.params()) {
			if (SwordNet.isPointerOutputParam(p.name)) assertArrayEquals(ptrBefore.get(p.name), p.w, 0f, "Phase A freezePointer must freeze " + p.name);
		}
		assertNotEquals(itemUseBefore, l.actor.itemUseBias.w[0], "Phase A must still train consumable itemUseBias freely");
	}

	@Test
	void tacHeadsStrictlyZeroOnSwordAndActiveOnSmpItem() {
		SwordNet net = new SwordNet(144L);
		Random rng = new Random(144L);
		Obs oSw = randomObs(rng), oPot = new Obs();
		oPot.copyFrom(oSw);
		Arrays.fill(oSw.slots, 0f); Arrays.fill(oPot.slots, 0f);
		oSw.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] = 1f;
		oSw.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_AXE] = 0f;
		oPot.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] = 0f;
		oPot.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_AXE] = 0f;
		putSlot(oSw.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(oSw.slots, 3, ObsSpec.SF_POTION, 1.00f, 0f);
		putSlot(oPot.slots, 0, ObsSpec.SF_SWORD, 0.85f, 0f);
		putSlot(oPot.slots, 3, ObsSpec.SF_POTION, 1.00f, 1f);
		float[] zH = new float[ObsMemory.HIST], zS = new float[ObsMemory.SEEN], zG = new float[ObsMemory.GRU_HIDDEN];
		SwordNet.Workspace ws = net.newWorkspace();
		net.forward(ws, ws.step, oSw.peri, oSw.fovea, oSw.vec, oSw.slots, oSw.terrain, zH, zS, zG, null);
		float[] swBefore = ws.step.logits.clone();
		net.forward(ws, ws.step, oPot.peri, oPot.fovea, oPot.vec, oPot.slots, oPot.terrain, zH, zS, zG, null);
		float[] potBefore = ws.step.logits.clone();

		// Perturb tac.heads.w strongly (simulating heavy Pot PITCH-down & USE=1 training):
		Param tacW = null;
		for (Param p : net.params.params()) if (p.name.equals("tac.heads.w")) { tacW = p; break; }
		assertNotNull(tacW);
		for (int i = 0; i < tacW.w.length; i++) tacW.w[i] = 1.5f;

		net.forward(ws, ws.step, oSw.peri, oSw.fovea, oSw.vec, oSw.slots, oSw.terrain, zH, zS, zG, null);
		assertArrayEquals(swBefore, ws.step.logits, 0f, "Holding Sword MUST receive 0.000000 logits from tacHeads");
		ParamSet.zeroGrads(ws.grads);
		Arrays.fill(ws.dLogits, 1f);
		net.backward(ws, ws.step, oSw.peri, oSw.fovea, oSw.vec, oSw.slots, oSw.terrain, zH, zS, null, null, null);
		for (float g : ws.grads[tacW.id]) assertEquals(0f, g, 0f, "Holding Sword MUST produce 0.000000 grad on tac.heads.w");

		net.forward(ws, ws.step, oPot.peri, oPot.fovea, oPot.vec, oPot.slots, oPot.terrain, zH, zS, zG, null);
		float maxPotDiff = 0f;
		for (int i = 0; i < potBefore.length; i++) maxPotDiff = Math.max(maxPotDiff, Math.abs(ws.step.logits[i] - potBefore[i]));
		assertTrue(maxPotDiff > 1.0f, "Holding Pot MUST activate tacHeads strongly: diff=" + maxPotDiff);
	}

	@Test
	void net2NetSurgeryFromStage6Run140AnchorPreservesWeightsAndProtectsMidBiteGaps() throws Exception {
		Path run140 = Path.of("..", "run", "swordai", "anchors", "smp-core-run140.bin");
		if (!Files.exists(run140)) return;
		LeagueLearner learner = new LeagueLearner(128, 141L);
		assertTrue(learner.load(run140), "Must load Stage 6 Run 140 anchor via exact Net2Net surgery (148->158, ptrTac 16->24, HL-Gauss critic)");
		assertFalse(learner.hasNonFiniteWeights(), "No NaN/Inf weights after Stage 6 -> Stage 7 surgery");
		assertTrue(learner.actor.gruWeightNorm() > 5.0f, "Must preserve Stage 6 256-GRU weights: " + learner.actor.gruWeightNorm());
		assertEquals(0L, learner.critic.params.adamSteps, "Fresh 51-bin HL-Gauss critic must trigger surgery warmup");

		// Verify slot.useHold.b protects a mid-bite 32-tick Golden Apple from cancelling back to Sword!
		Obs probe = randomObs(new Random(42L));
		Arrays.fill(probe.vec, 0f);
		probe.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH] = 0.35f;
		probe.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_USING] = 1.0f;
		putSlot(probe.slots, 0, ObsSpec.SF_SWORD, 0.85f, 0f);
		putSlot(probe.slots, 2, ObsSpec.SF_GAP, 0.65f, 1f);
		putSlot(probe.slots, 9, ObsSpec.SF_SHIELD, 0.50f, 0.5f);
		SwordNet.Workspace ws = learner.actor.newWorkspace();
		learner.actor.forward(ws, ws.step, probe.peri, probe.fovea, probe.vec, probe.slots, probe.terrain,
				new float[ObsMemory.HIST], new float[ObsMemory.SEEN], new float[ObsMemory.GRU_HIDDEN], null);
		float[] p = new float[ActionSpace.TOTAL_LOGITS];
		dev.swordai.core.rl.Policy.allProbs(ws.step.logits, p);
		float pGapHold = p[ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT] + 1 + 2];
		assertTrue(pGapHold > 0.85f, "Stage 7 slot.useHold.b must hold Gap while eating (was 31% in Run 140!): got " + pGapHold);
	}

	@Test
	void parallelPpoMatchesSequentialExact() {
		LeagueLearner seq = new LeagueLearner(256, 77L);
		LeagueLearner par = new LeagueLearner(256, 77L);
		par.ppo.enableParallel(par.actor, par.critic);
		SwordNet prior = new SwordNet(77L);
		LeagueLearner.copyWeights(seq.actor, prior);
		Random rng = new Random(1234L);
		LeagueLearner.Decision dec = new LeagueLearner.Decision();
		for (int t = 0; t < 256; t++) {
			Obs o = randomObs(rng);
			putSlot(o.slots, t % 9, ObsSpec.SF_SWORD, 0.85f, 1f);
			putSlot(o.slots, (t + 2) % 9, ObsSpec.SF_PEARL, 0.50f, 0f);
			boolean done = (t % 64 == 63);
			seq.decide(o, ActionSpace.PHASE1_HEADS, false, 1f, dec);
			seq.record(o, ActionSpace.PHASE1_HEADS, dec, done ? 1f : 0.01f, done, null, 0f);
			par.rollout.add(o, seq.lastHistIn(), seq.lastSeenIn(), seq.lastHiddenIn(), ActionSpace.PHASE1_HEADS,
					dec.action, dec.logp, dec.value, done ? 1f : 0.01f, done, null, 0f);
		}
		LeaguePpo.Stats sSeq = seq.update(0f, prior, 0.02f, 0f);
		LeaguePpo.Stats sPar = par.update(0f, prior, 0.02f, 0f);
		assertEquals(sSeq.policyLoss, sPar.policyLoss, 1e-5f);
		assertEquals(sSeq.valueLoss, sPar.valueLoss, 1e-5f);
		assertEquals(sSeq.approxKl, sPar.approxKl, 1e-5f);
		for (int i = 0; i < seq.actor.params.params().size(); i++) {
			assertArrayEquals(seq.actor.params.params().get(i).w, par.actor.params.params().get(i).w, 1e-5f,
					"Parallel PPO actor param mismatch: " + seq.actor.params.params().get(i).name);
		}
		for (int i = 0; i < seq.critic.params.params().size(); i++) {
			assertArrayEquals(seq.critic.params.params().get(i).w, par.critic.params.params().get(i).w, 1e-5f,
					"Parallel PPO critic param mismatch: " + seq.critic.params.params().get(i).name);
		}
	}

	@Test
	void stage9ZeroLeakOffhandUseItemGateAndExactGradients() {
		SwordNet net = new SwordNet(149L);
		Random rng = new Random(149L);
		for (Param p : net.params.params()) {
			if (p.name.equals("heads.w") || p.name.equals("kit.heads.w") || p.name.equals("ar.use.w")
					|| p.name.equals("gru.heads.w") || p.name.equals("hist.heads.w") || p.name.equals("seen.heads.w")
					|| p.name.equals("terr.heads.w")) {
				for (int i = 0; i < p.w.length; i++) p.w[i] = (float) (rng.nextGaussian() * 0.25);
			}
		}
		Obs oSteak = randomObs(rng);
		Arrays.fill(oSteak.slots, 0f);
		oSteak.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] = 1f;
		oSteak.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_AXE] = 0f;
		oSteak.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_USING] = 1f;
		oSteak.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HUNGER] = 0.85f; // high hunger -> useHoldBias must NOT hold offhand Steak!
		oSteak.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_INV_OPEN] = 0f;
		putSlot(oSteak.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(oSteak.slots, ObsSpec.OFFHAND_SLOT, ObsSpec.SF_GAP, 0.40f, 0.5f);
		oSteak.slots[ObsSpec.OFFHAND_SLOT * ObsSpec.SLOT_FEATS + ObsSpec.SF_FOOD_VALUE] = 1.0f;

		Obs oShield = new Obs();
		oShield.copyFrom(oSteak);
		Arrays.fill(oShield.slots, ObsSpec.OFFHAND_SLOT * ObsSpec.SLOT_FEATS, (ObsSpec.OFFHAND_SLOT + 1) * ObsSpec.SLOT_FEATS, 0f);
		putSlot(oShield.slots, ObsSpec.OFFHAND_SLOT, ObsSpec.SF_SHIELD, 0.5f, 0.5f);

		float[] hIn = new float[ObsMemory.GRU_HIDDEN], hist = new float[ObsMemory.HIST], seen = new float[ObsMemory.SEEN];
		for (int i = 0; i < hIn.length; i++) hIn[i] = (float) rng.nextGaussian() * 0.4f;
		for (int i = 0; i < hist.length; i++) hist[i] = (float) rng.nextGaussian() * 0.4f;
		for (int i = 0; i < seen.length; i++) seen[i] = (float) rng.nextGaussian() * 0.4f;

		SwordNet.Workspace ws = net.newWorkspace();
		int useAt = ActionSpace.OFFSETS[ActionSpace.USE_ITEM];
		net.forward(ws, ws.step, oSteak.peri, oSteak.fovea, oSteak.vec, oSteak.slots, oSteak.terrain, hist, seen, hIn, null);
		float steakUse0 = ws.step.logits[useAt], steakUse1 = ws.step.logits[useAt + 1];
		net.forward(ws, ws.step, oShield.peri, oShield.fovea, oShield.vec, oShield.slots, oShield.terrain, hist, seen, hIn, null);
		float shieldUse1Before = ws.step.logits[useAt + 1];

		// Inject massive +5.0 SMP Shield-blocking weights into EVERY offhand-blind head (heads/gru/hist/seen/terr)!
		for (Param p : net.params.params()) {
			if (p.name.equals("heads.w") || p.name.equals("gru.heads.w") || p.name.equals("hist.heads.w")
					|| p.name.equals("seen.heads.w") || p.name.equals("terr.heads.w")) {
				int inDim = p.w.length / ActionSpace.TOTAL_LOGITS;
				for (int j = 0; j < inDim; j++) p.w[(useAt + 1) * inDim + j] += 5.0f;
			}
		}
		// Offhand Steak MUST have EXACT 0.000000 leak from those offhand-blind heads!
		net.forward(ws, ws.step, oSteak.peri, oSteak.fovea, oSteak.vec, oSteak.slots, oSteak.terrain, hist, seen, hIn, null);
		assertEquals(steakUse0, ws.step.logits[useAt], 0f, "Offhand Steak USE=0 must have 0.000000 Shield leak");
		assertEquals(steakUse1, ws.step.logits[useAt + 1], 0f, "Offhand Steak USE=1 must have 0.000000 Shield leak");
		// Offhand Shield MUST receive the Shield-blocking logits strongly!
		net.forward(ws, ws.step, oShield.peri, oShield.fovea, oShield.vec, oShield.slots, oShield.terrain, hist, seen, hIn, null);
		assertTrue(Math.abs(ws.step.logits[useAt + 1] - shieldUse1Before) > 1.0f, "Offhand Shield must still receive trunk/GRU USE_ITEM logits");

		// Finite-difference exact gradient verification on BOTH useMainAllowed=false (Steak) and useMainAllowed=true (Shield)!
		byte[] act = new byte[ActionSpace.HEADS]; act[ActionSpace.FORWARD] = 1; act[ActionSpace.HOTBAR_SLOT] = 1;
		float[] weights = new float[ActionSpace.TOTAL_LOGITS];
		int hbOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT], hbEnd = hbOff + ActionSpace.SIZES[ActionSpace.HOTBAR_SLOT];
		for (int i = 0; i < weights.length; i++) weights[i] = (i >= hbOff && i < hbEnd) ? 0f : (float) rng.nextGaussian();
		float eps = 1e-3f;
		for (Obs testObs : new Obs[]{oSteak, oShield}) {
			net.forward(ws, ws.step, testObs.peri, testObs.fovea, testObs.vec, testObs.slots, testObs.terrain, hist, seen, hIn, null);
			net.condition(ws, ws.step, act);
			ParamSet.zeroGrads(ws.grads);
			System.arraycopy(weights, 0, ws.dLogits, 0, weights.length);
			net.backward(ws, ws.step, testObs.peri, testObs.fovea, testObs.vec, testObs.slots, testObs.terrain, hist, seen, null, null, null);
			for (Param p : net.params.params()) {
				if (!p.name.equals("heads.b") && !p.name.equals("kit.heads.w") && !p.name.equals("ar.use.w")
						&& !p.name.equals("use.hold.b") && !p.name.equals("heads.w")) continue;
				int step = Math.max(1, p.w.length / 8);
				for (int idx = 0; idx < p.w.length; idx += step) {
					float orig = p.w[idx], ana = ws.grads[p.id][idx];
					p.w[idx] = orig + eps;
					net.forward(ws, ws.step, testObs.peri, testObs.fovea, testObs.vec, testObs.slots, testObs.terrain, hist, seen, hIn, null);
					net.condition(ws, ws.step, act);
					double lp = 0; for (int i = 0; i < weights.length; i++) lp += (double) weights[i] * ws.step.logits[i];
					p.w[idx] = orig - eps;
					net.forward(ws, ws.step, testObs.peri, testObs.fovea, testObs.vec, testObs.slots, testObs.terrain, hist, seen, hIn, null);
					net.condition(ws, ws.step, act);
					double lm = 0; for (int i = 0; i < weights.length; i++) lm += (double) weights[i] * ws.step.logits[i];
					p.w[idx] = orig;
					double num = (lp - lm) / (2.0 * eps);
					assertEquals(num, ana, 2e-2, "Stage 9 Zero-Leak USE gate grad mismatch on " + p.name + "[" + idx + "]");
				}
			}
		}
	}

	@Test
	void stage9SkillShapingRewardsAllTechniquesAndZeroOnPureSword() {
		assertEquals(1.0f, SkillShaping.scale(0L), 1e-6f);
		assertEquals(1.0f, SkillShaping.scale(700L * 64L), 1e-6f);
		assertTrue(SkillShaping.scale(1050L * 64L) > 0.60f && SkillShaping.scale(1050L * 64L) < 0.75f);
		assertEquals(0.35f, SkillShaping.scale(1400L * 64L), 1e-6f);
		assertEquals(0.35f, SkillShaping.scale(5000L * 64L), 1e-6f);

		SkillShaping.Events e = new SkillShaping.Events();
		// Pure Sword MUST receive exact 0.0f regardless of events!
		e.clear(); e.multiKit = false; e.axeBrokeNow = true; e.healPotUsedNow = true;
		assertEquals(0f, SkillShaping.reward(e, 1f), 0f, "Pure Sword must receive exact 0.0f shaping");

		// Foot-aimed Splash Heal at 6 hearts vs throwing far away vs panic-Strength:
		e.clear(); e.multiKit = true; e.healPotUsedNow = true; e.prevMyHp = 12f; e.myHp = 20f; e.pitchDeg = 72f;
		assertTrue(SkillShaping.reward(e, 1f) >= 0.25f, "Foot-aimed Splash Heal must be strongly rewarded");
		e.clear(); e.multiKit = true; e.healPotUsedNow = true; e.prevMyHp = 12f; e.myHp = 12f; e.pitchDeg = 5f;
		assertTrue(SkillShaping.reward(e, 1f) <= -0.25f, "Horizontal far-thrown Splash Heal must be punished");
		e.clear(); e.multiKit = true; e.strengthPotUsedNow = true; e.myHp = 8f; e.dist = 3f; e.prevOwnStrength = 0f;
		assertTrue(SkillShaping.reward(e, 1f) <= -0.35f, "Panic-splashing Strength at low HP must be strongly punished");

		// Non-spinning Gap vs spinning Gap:
		e.clear(); e.multiKit = true; e.heldGap = true; e.ownUsing = true; e.myHp = 12f; e.dist = 5f; e.yawTurnDeg = 2f;
		assertTrue(SkillShaping.reward(e, 1f) > 0f, "Calm retreating Gap eating must be rewarded");
		e.yawTurnDeg = 35f;
		assertTrue(SkillShaping.reward(e, 1f) < 0f, "Spinning in circles while eating Gap must be punished");

		// Pearl Escape + Pearl Chase vs Bad face-Pearl:
		e.clear(); e.multiKit = true; e.pearlThrownNow = true; e.myHp = 11f; e.yawErrDeg = 160f; e.rayCenter = 0.6f; e.pitchDeg = -10f;
		assertTrue(SkillShaping.reward(e, 1f) >= 0.25f, "Pearl-Escape must be rewarded");
		e.clear(); e.multiKit = true; e.pearlThrownNow = true; e.myHp = 18f; e.dist = 13f; e.yawErrDeg = 10f; e.rayCenter = 0.6f;
		assertTrue(SkillShaping.reward(e, 1f) >= 0.20f, "Pearl-Chase must be rewarded");
		e.clear(); e.multiKit = true; e.pearlThrownNow = true; e.myHp = 18f; e.dist = 3f; e.yawErrDeg = 5f; e.rayCenter = 0.5f;
		assertTrue(SkillShaping.reward(e, 1f) <= -0.25f, "Point-blank face Pearl must be punished");

		// Web trap opponent & Self-trap + Heal:
		e.clear(); e.multiKit = true; e.webPlacedNow = true; e.webDistToOpp = 1.1f;
		assertTrue(SkillShaping.reward(e, 1f) >= 0.25f, "Web trapping opponent must be rewarded");
		e.clear(); e.multiKit = true; e.webPlacedNow = true; e.webDistToOpp = 3.5f; e.myHp = 10f; e.dist = 3.5f; e.hotbarHeals = 2;
		assertTrue(SkillShaping.reward(e, 1f) >= 0.20f, "Tactical self-web + heal window must be rewarded");

		// Solid Block path-blocking (capped at 2/round) + Inventory Refill (capped at 3/round) + global episode positive cap <= 1.60f!
		SkillShaping.EpisodeBudget b = new SkillShaping.EpisodeBudget();
		e.clear(); e.multiKit = true; e.myHp = 12f; e.blockPlacedNow = true; e.blockBetween = true; e.dist = 3.2f;
		assertTrue(SkillShaping.reward(e, 1f, b) >= 0.18f, "First solid block blocking chase path must be rewarded");
		assertTrue(SkillShaping.reward(e, 1f, b) >= 0.18f, "Second solid block must be rewarded");
		assertEquals(0f, SkillShaping.reward(e, 1f, b), 1e-6f, "3rd+ block in one round must give 0 reward (anti-block-spam cap)");
		e.clear(); e.multiKit = true; e.refilledNow = true; e.dist = 6.5f;
		for (int k = 0; k < 10; k++) SkillShaping.reward(e, 1f, b);
		assertTrue(b.posTotal <= SkillShaping.MAX_EP_POS_SHAPING + 1e-5f, "Episode positive shaping must never exceed cap: " + b.posTotal);
		e.clear(); e.multiKit = true; e.pressedInvClose = true; e.hotbarHeals = 2;
		assertTrue(SkillShaping.reward(e, 1f) >= 0.08f, "Closing inventory after refill must be rewarded");
	}

	@Test
	void stage9SolidBlockAndNeuralBackpackPointer() {
		SwordNet net = new SwordNet(149L);
		Random rng = new Random(149L);
		for (Param p : net.params.params()) {
			if (p.name.equals("slot.ptrTac2.w")) for (int i = 0; i < p.w.length; i++) p.w[i] = (float) (rng.nextGaussian() * 0.3);
		}
		Obs o = randomObs(rng);
		Arrays.fill(o.slots, 0f);
		putSlot(o.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(o.slots, 4, ObsSpec.SF_BLOCK, 0.50f, 0f);
		putSlot(o.slots, 5, ObsSpec.SF_OTHER, 0.50f, 0f);
		// Put junk in backpack slot 10 (inv idx 9) and Heal Pot in backpack slot 14 (inv idx 13)!
		putSlot(o.slots, 10, ObsSpec.SF_OTHER, 0.50f, 0f);
		putSlot(o.slots, 14, ObsSpec.SF_POTION, 1.00f, 0f);
		o.slots[14 * ObsSpec.SLOT_FEATS + ObsSpec.SF_EFF_HEAL] = 1.0f;

		SwordNet.Workspace ws = net.newWorkspace();
		net.forward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain,
				new float[ObsMemory.HIST], new float[ObsMemory.SEEN], new float[ObsMemory.GRU_HIDDEN], null);
		int hbOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		assertTrue(ws.step.logits[hbOff + 1 + 4] > SlotEncoder.MASK_LOGIT * 0.5f, "SF_BLOCK hotbar slot must be unmasked & selectable");
		assertTrue(ws.step.logits[hbOff + 1 + 5] <= SlotEncoder.MASK_LOGIT * 0.5f, "SF_OTHER hotbar slot must stay hard-masked");
		int bpSlot = net.slotEncoder.bestBackpackSlot(o.slots, ws.step.slotCache);
		assertEquals(13, bpSlot, "Neural backpack pointer must select usable Heal Pot slot (inv idx 13) and skip SF_OTHER junk");
	}

	@Test
	void stage9v3HotbarReverseKlNeverVanishesAndSwitchCooldownPreventsFarming() {
		// 1. Reverse-KL on HOTBAR_SLOT must match exact finite-difference of -coef*(1/K)*sum log p_j AND stay non-zero as p -> 0!
		ParamSet ps = new ParamSet();
		SlotEncoder se = new SlotEncoder(ps, "slot", 16, new Random(151L));
		float[] slots = new float[ObsSpec.SLOTS_SIZE];
		putSlot(slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(slots, 2, ObsSpec.SF_AXE, 0.85f, 0f);
		putSlot(slots, 5, ObsSpec.SF_POTION, 1.0f, 0f);
		SlotEncoder.Cache sc = se.newCache();
		se.encodeSlots(slots, sc, se.newScratch());
		int hbOff = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		float[] z = new float[ActionSpace.TOTAL_LOGITS];
		Arrays.fill(z, SlotEncoder.MASK_LOGIT);
		z[hbOff + 1 + 0] = 12.0f; // collapsed Sword!
		z[hbOff + 1 + 2] = -6.0f; // dead Axe (p ~ 1e-8)!
		z[hbOff + 1 + 5] = -6.0f; // dead Potion (p ~ 1e-8)!
		float[] p = new float[ActionSpace.TOTAL_LOGITS], g = new float[ActionSpace.TOTAL_LOGITS];
		dev.swordai.core.rl.Policy.allProbs(z, p);
		float coef = LeaguePpo.HOTBAR_REV_KL;
		LeaguePpo.addHotbarReverseKlGrad(sc, p, coef, g);
		// Dead slots MUST receive a strong negative dL/dz (pushing logits UP!), NOT 0 like Shannon entropy!
		assertTrue(g[hbOff + 1 + 2] < -0.001f, "Reverse-KL must rescue dead Axe slot even when p~1e-8: " + g[hbOff + 1 + 2]);
		assertTrue(g[hbOff + 1 + 5] < -0.001f, "Reverse-KL must rescue dead Pot slot even when p~1e-8: " + g[hbOff + 1 + 5]);
		assertEquals(0f, g[hbOff], 0f, "Masked keep slot must receive 0.0 gradient");
		assertEquals(0f, g[hbOff + 1 + 1], 0f, "Masked empty slot must receive 0.0 gradient");
		assertEquals(0f, g[hbOff + 1 + 0] + g[hbOff + 1 + 2] + g[hbOff + 1 + 5], 1e-6f, "Active Reverse-KL grads must sum to 0");

		// Finite-diff check on non-extreme logits:
		z[hbOff + 1 + 0] = 2.0f; z[hbOff + 1 + 2] = -0.5f; z[hbOff + 1 + 5] = 0.3f;
		dev.swordai.core.rl.Policy.allProbs(z, p);
		Arrays.fill(g, 0f);
		LeaguePpo.addHotbarReverseKlGrad(sc, p, coef, g);
		float eps = 1e-3f;
		for (int sl : new int[]{0, 2, 5}) {
			int idx = hbOff + 1 + sl;
			float orig = z[idx];
			z[idx] = orig + eps; double lp = revKlLoss(z, hbOff, coef);
			z[idx] = orig - eps; double lm = revKlLoss(z, hbOff, coef);
			z[idx] = orig;
			assertEquals((lp - lm) / (2 * eps), g[idx], 1e-4, "Reverse-KL finite-diff mismatch on slot " + sl);
		}

		// 2. Context-matched switch shaping + 40-tick anti-oscillation cooldown + neutral-melee switch penalty!
		SkillShaping.EpisodeBudget b = new SkillShaping.EpisodeBudget();
		SkillShaping.Events ev = new SkillShaping.Events();
		ev.clear(); ev.multiKit = true; ev.epTick = 10; ev.switchedSlot = true; ev.heldAxe = true; ev.oppShieldUp = true; ev.dist = 3.0f;
		assertTrue(SkillShaping.reward(ev, 1f, b) >= 0.20f, "First switch to Axe vs Shield must be rewarded");
		ev.epTick = 14; // oscillating back 4 ticks later -> cooldown blocks switch bonus!
		assertTrue(SkillShaping.reward(ev, 1f, b) <= 0.05f, "Oscillating Axe switch within 40t cooldown must not re-claim bonus");
		ev.clear(); ev.multiKit = true; ev.epTick = 20; ev.switchedSlot = true; ev.heldGap = true; ev.myHp = 20f; ev.dist = 3.0f;
		assertTrue(SkillShaping.reward(ev, 1f, b) <= -0.05f, "Pointless neutral-melee switch to Gap at 20 HP must be penalized");
		ev.clear(); ev.multiKit = true; ev.epTick = 25; ev.swungSwordIntoShield = true; ev.heldSword = true;
		assertTrue(SkillShaping.reward(ev, 1f, b) <= -0.05f, "Swinging Sword into raised Shield must be penalized");
		// User priority checklist: high HP + far + no absorption -> Gap; low hunger + far -> Steak; duplicate Strength -> -0.20; return to Sword in neutral melee -> +0.18!
		ev.clear(); ev.multiKit = true; ev.epTick = 30; ev.switchedSlot = true; ev.heldGap = true; ev.myHp = 20f; ev.dist = 8.0f; ev.absorption = 0f;
		assertTrue(SkillShaping.reward(ev, 1f, b) >= 0.18f, "High-HP far pre-Gap when missing Absorption must be rewarded");
		ev.clear(); ev.multiKit = true; ev.epTick = 35; ev.heldSword = true; ev.ownUsing = true; ev.offhandSteakEat = true; ev.hunger = 0.50f; ev.dist = 6.0f;
		assertTrue(SkillShaping.reward(ev, 1f, b) > 0f, "Eating offhand Steak at low hunger & far distance must be rewarded");
		ev.clear(); ev.multiKit = true; ev.epTick = 40; ev.switchedSlot = true; ev.heldStrengthPot = true; ev.ownStrength = 0.7f; ev.myHp = 20f; ev.dist = 3.0f;
		assertTrue(SkillShaping.reward(ev, 1f, b) <= -0.18f, "Switching to Strength when already buffed must be strongly penalized");
		ev.clear(); ev.multiKit = true; ev.epTick = 45; ev.switchedSlot = true; ev.heldSword = true; ev.myHp = 20f; ev.dist = 3.5f;
		assertTrue(SkillShaping.reward(ev, 1f, b) >= 0.15f, "Returning to Sword in neutral melee must be rewarded");
	}

	private static double revKlLoss(float[] z, int hbOff, float coef) {
		float[] p = new float[ActionSpace.TOTAL_LOGITS];
		dev.swordai.core.rl.Policy.allProbs(z, p);
		return -coef / 3.0 * (Math.log(p[hbOff + 1 + 0]) + Math.log(p[hbOff + 1 + 2]) + Math.log(p[hbOff + 1 + 5]));
	}

	@Test
	void stage9v5FadingPointerKickstartSeparatesAllSlotsWithZeroSwordDrift() {
		assertEquals(0.45f, SkillKickstart.kickWeight(0L), 1e-6f);
		assertTrue(SkillKickstart.kickWeight(225L * 64L) > 0.20f && SkillKickstart.kickWeight(225L * 64L) < 0.25f);
		assertEquals(0.0f, SkillKickstart.kickWeight(450L * 64L), 1e-6f);
		assertEquals(0.0f, SkillKickstart.kickWeight(999L * 64L), 1e-6f);

		int[] demo = new int[ActionSpace.HEADS];
		Obs base = new Obs();
		base.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH] = 1.0f;
		base.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST] = 3.2f / 24f;
		base.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_SPEED] = 0.8f;
		base.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_STRENGTH] = 0.8f;
		putSlot(base.slots, 0, ObsSpec.SF_SWORD, 0.85f, 1f);
		putSlot(base.slots, 1, ObsSpec.SF_AXE, 0.85f, 0f);
		putSlot(base.slots, 2, ObsSpec.SF_GAP, 0.65f, 0f); base.slots[2 * ObsSpec.SLOT_FEATS + ObsSpec.SF_EFF_HEAL] = 0.6f;
		putSlot(base.slots, 3, ObsSpec.SF_POTION, 1.0f, 0f); base.slots[3 * ObsSpec.SLOT_FEATS + ObsSpec.SF_EFF_HEAL] = 1f; base.slots[3 * ObsSpec.SLOT_FEATS + ObsSpec.SF_IS_SPLASH] = 1f;
		putSlot(base.slots, 4, ObsSpec.SF_POTION, 0.75f, 0f); base.slots[4 * ObsSpec.SLOT_FEATS + ObsSpec.SF_EFF_STRENGTH] = 1f;
		putSlot(base.slots, 6, ObsSpec.SF_PEARL, 0.50f, 0f);
		// Pure Sword MUST get exact 0.0f kickstart weight:
		assertEquals(0f, SkillKickstart.compute(false, base.vec, base.slots, 0, demo), 0f);
		// Priority verification (user 5-point checklist):
		assertTrue(SkillKickstart.compute(true, base.vec, base.slots, 0, demo) > 0f);
		assertEquals(1, demo[ActionSpace.HOTBAR_SLOT], "Neutral melee -> Sword (slot 0 -> action 1)");
		Obs oSh = new Obs(); oSh.copyFrom(base); oSh.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OPP_USING] = 1f;
		SkillKickstart.compute(true, oSh.vec, oSh.slots, 0, demo);
		assertEquals(2, demo[ActionSpace.HOTBAR_SLOT], "oppShield -> Axe (slot 1 -> action 2)");
		Obs oLow = new Obs(); oLow.copyFrom(base); oLow.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH] = 0.45f;
		SkillKickstart.compute(true, oLow.vec, oLow.slots, 0, demo);
		assertEquals(4, demo[ActionSpace.HOTBAR_SLOT], "Low HP with Splash Heal + Gap -> prioritize Splash Heal FIRST (slot 3 -> action 4)");
		Obs oStr = new Obs(); oStr.copyFrom(base); oStr.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST] = 8.0f / 24f; oStr.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_STRENGTH] = 0f;
		SkillKickstart.compute(true, oStr.vec, oStr.slots, 0, demo);
		assertEquals(5, demo[ActionSpace.HOTBAR_SLOT], "Unbuffed safe distance -> Strength Pot (slot 4 -> action 5)");
		Obs oChase = new Obs(); oChase.copyFrom(base); oChase.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST] = 13.0f / 24f;
		SkillKickstart.compute(true, oChase.vec, oChase.slots, 0, demo);
		assertEquals(7, demo[ActionSpace.HOTBAR_SLOT], "Healthy & opp >= 10.5b -> Pearl Chase (slot 6 -> action 7)");
		Obs oPreGap = new Obs(); oPreGap.copyFrom(base); oPreGap.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST] = 8.0f / 24f;
		SkillKickstart.compute(true, oPreGap.vec, oPreGap.slots, 0, demo);
		assertEquals(3, demo[ActionSpace.HOTBAR_SLOT], "High HP, far, buffed, no Absorption -> Pre-Gap (slot 2 -> action 3)");

		// End-to-end neural separation proof: 55 mini-updates with fading Kickstarting cleanly separates all 5 states!
		LeagueLearner learner = new LeagueLearner(64, 153L);
		learner.ppo.lr = 5e-4f;
		learner.ppo.maxLr = 1e-3f;
		learner.ppo.klStop = 1.0f;
		Obs[] states = {base, oSh, oLow, oStr, oChase};
		int[] wantSlots = {0, 1, 3, 4, 6};
		LeagueLearner.Decision dec = new LeagueLearner.Decision();
		for (int upd = 0; upd < 55; upd++) {
			for (int t = 0; t < 64; t++) {
				Obs o = states[t % states.length];
				o.priv[ObsSpec.PV_KIT_HAS_AXE] = 1f;
				float w = SkillKickstart.compute(true, o.vec, o.slots, 0, demo);
				learner.decide(o, ActionSpace.PHASE1_HEADS, false, 1f, dec);
				learner.record(o, ActionSpace.PHASE1_HEADS, dec, 0f, t == 63, demo, w);
			}
			learner.update(0f, null, 0f, 0.45f, false, SkillKickstart.DEMO_HEADS);
		}
		SwordNet.Workspace ws = learner.actor.newWorkspace();
		int hb = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		float[] zH = new float[ObsMemory.HIST], zS = new float[ObsMemory.SEEN], zG = new float[ObsMemory.GRU_HIDDEN];
		for (int i = 0; i < states.length; i++) {
			Obs o = states[i];
			learner.actor.forward(ws, ws.step, o.peri, o.fovea, o.vec, o.slots, o.terrain, zH, zS, zG, null);
			int best = -1; float bestV = -1e9f;
			for (int s = 0; s < 9; s++) if (ws.step.logits[hb + 1 + s] > bestV) { bestV = ws.step.logits[hb + 1 + s]; best = s; }
			assertEquals(wantSlots[i], best, "Pure neural SlotEncoder must separate tactical state " + i + " cleanly");
		}
	}

	private static void putSlot(float[] slots, int idx, int cat, float tier, float selected) {
		int off = idx * ObsSpec.SLOT_FEATS;
		slots[off + ObsSpec.SF_PRESENT] = 1f;
		slots[off + cat] = 1f;
		slots[off + ObsSpec.SF_TIER] = tier;
		slots[off + ObsSpec.SF_COUNT] = 0.16f;
		slots[off + ObsSpec.SF_DURABILITY] = 1f;
		slots[off + ObsSpec.SF_SELECTED] = selected;
	}

	private static Obs randomObs(Random rng) {
		Obs o = new Obs();
		for (int i = 0; i < o.vec.length; i++) o.vec[i] = (float) rng.nextGaussian() * 0.2f;
		for (int i = 0; i < o.priv.length; i++) o.priv[i] = (float) rng.nextGaussian() * 0.2f;
		for (int i = 0; i < o.terrain.length; i++) o.terrain[i] = (float) rng.nextGaussian() * 0.1f;
		Arrays.fill(o.peri, (byte) 0);
		Arrays.fill(o.fovea, (byte) 0);
		o.peri[10] = 1;
		o.fovea[10] = 1;
		return o;
	}
}
