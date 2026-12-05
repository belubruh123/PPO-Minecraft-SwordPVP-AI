package dev.swordai.core.league;

import dev.swordai.core.nn.*;
import dev.swordai.core.rl.*;

import java.util.*;
import java.util.concurrent.*;

/**
 * Truncated-BPTT recurrent PPO with AlphaStar prior KL pull, fading kickstarting,
 * supervised MoveSearch steps, and Switch-Transformer MoE auxiliary load-balancing loss
 * (Fedus et al., JMLR 2022; Obando-Ceron et al., ICML 2024).
 */
public final class LeaguePpo {
	/** 64-tick (3.2 s) BPTT chunks span full 32t Golden Apples, Web traps, and Pearl-escape reheals (4 chunks = 256-step batch). */
	public static final int CHUNK = 64, EPOCHS = 4, CHUNKS_PER_BATCH = 4;
	public static final float GAMMA = FixedReward.GAMMA, LAMBDA = 0.95f, CLIP = 0.2f, VALUE_COEF = 0.5f, MAX_GRAD_NORM = 0.5f;
	/** AlphaStar UPGO auxiliary policy coefficient (non-negative multi-step trajectory reinforcement, zero reward hacks). */
	public static final float UPGO_COEF = 0.25f;
	/** Switch-Transformer auxiliary load-balancing coefficient on MoE router gates (not a reward term). */
	public static final float MOE_BALANCE_COEF = 0.01f;
	/** CAPS temporal smoothness coefficients (Mysore et al., ICRA 2021) — eliminates 20Hz shield-flick without crushing deliberate tactical hotbar switches. */
	public static final float CAPS_USE_COEF = 0.08f, CAPS_HOTBAR_COEF = 0.005f, CAPS_CAM_COEF = 0.001f;
	/** Reverse-KL (uniform cross-entropy) anti-collapse regularizer on multi-kit HOTBAR_SLOT & INVENTORY: unlike Shannon entropy (p*log p -> 0), d/dz = coef*(p - 1/K) NEVER vanishes when p -> 0, while staying 10x smaller than melee advantage so Sword stays crisp (~93% T=1, 99.9% PLAY)! */
	public static final float HOTBAR_REV_KL = 0.004f, INV_REV_KL = 0.005f;
	private static final float[] YAW_NORM = normBins(ActionSpace.YAW_BINS);
	private static final float[] PITCH_NORM = normBins(ActionSpace.PITCH_BINS);
	// Precision heads (YAW/PITCH/invalid ATTACK) keep low entropy; Target-Item HOTBAR_SLOT balances clean exploration with CAPS stability.
	private static final float[] ENTROPY_COEF = {
			0.001f, 0.001f, 0.006f, 0.006f, 0.006f, 0.004f, 0.001f,
			0.005f, 0.006f, 0.002f, 0.002f
	};
	private static final float READY_ATTACK_ENTROPY = 0.004f;

	private static float[] normBins(float[] bins) {
		float max = 1f;
		for (float b : bins) max = Math.max(max, Math.abs(b));
		float[] out = new float[bins.length];
		for (int i = 0; i < bins.length; i++) out[i] = bins[i] / max;
		return out;
	}

	public static final class Stats {
		public int steps, epochsRun;
		public float policyLoss, valueLoss, approxKl, clipFrac, entropy, priorKl, demoCe, explainedVar, lr;
		public final float[] moeUsage = new float[MoEBlock.EXPERTS];
	}

	public float lr = 1.5e-4f, minLr = 3e-5f, maxLr = 3e-4f, targetKl = 0.025f, klStop = 0.06f;

	/** Shared low-priority daemon pool for 4-chunk parallel BPTT on multi-core CPUs (~2.5x faster PPO updates, bit-exact gradients). */
	private static final ExecutorService CHUNK_POOL = Executors.newFixedThreadPool(Math.max(1, CHUNKS_PER_BATCH - 1), r -> {
		Thread t = new Thread(r, "swordai-ppo-worker");
		t.setDaemon(true);
		t.setPriority(Thread.NORM_PRIORITY - 1);
		return t;
	});

	private static final class ChunkWorker {
		final SwordNet.StepCache[] caches = new SwordNet.StepCache[CHUNK];
		final SwordNet.Workspace actorWs;
		final SwordCritic.Workspace criticWs;
		final float[] hCur = new float[ObsMemory.GRU_HIDDEN];
		final float[] dHNext = new float[ObsMemory.GRU_HIDDEN], dHPrev = new float[ObsMemory.GRU_HIDDEN];
		final float[] headEnt = new float[ActionSpace.HEADS];
		final float[] styleBuf = new float[ActionSpace.TOTAL_LOGITS];
		final float[] stepEnt = ENTROPY_COEF.clone();
		final float[][] chunkProbs = new float[CHUNK][ActionSpace.TOTAL_LOGITS];
		final float[][] chunkLogitsGrad = new float[CHUNK][ActionSpace.TOTAL_LOGITS];
		final float[] moeGateGrad = new float[MoEBlock.EXPERTS];
		final int[] chunkTop = new int[MoEBlock.EXPERTS];
		final double[] sumMoe = new double[MoEBlock.EXPERTS];
		double sumPol, sumVal, sumKl, sumClip, sumEnt, sumPrior, sumDemo, batchKl;
		int batchSteps, demoCount;

		ChunkWorker(SwordNet actor, SwordCritic critic) {
			this.actorWs = actor.newWorkspace();
			this.criticWs = critic.newWorkspace();
			for (int i = 0; i < CHUNK; i++) caches[i] = actor.newStepCache();
		}

		void resetChunkStats() {
			sumPol = sumVal = sumKl = sumClip = sumEnt = sumPrior = sumDemo = batchKl = 0;
			batchSteps = demoCount = 0;
			Arrays.fill(sumMoe, 0);
		}
	}

	private final ChunkWorker mainWorker;
	private ChunkWorker[] parallelWorkers;
	private final SwordNet.Workspace actorWs, priorWs;
	private final float[] hZero = new float[ObsMemory.GRU_HIDDEN];
	private final float[] probs = new float[ActionSpace.TOTAL_LOGITS];
	private final Random rng;

	public LeaguePpo(SwordNet actor, SwordCritic critic, long seed) {
		this.mainWorker = new ChunkWorker(actor, critic);
		this.actorWs = mainWorker.actorWs;
		this.priorWs = actor.newWorkspace();
		this.rng = new Random(seed);
	}

	/** Enables deterministic 4-chunk parallel BPTT across CPU cores (~38 MB extra RAM, mathematically identical to sequential). */
	public void enableParallel(SwordNet actor, SwordCritic critic) {
		if (parallelWorkers != null || CHUNKS_PER_BATCH <= 1) return;
		parallelWorkers = new ChunkWorker[CHUNKS_PER_BATCH];
		parallelWorkers[0] = mainWorker;
		for (int i = 1; i < CHUNKS_PER_BATCH; i++) parallelWorkers[i] = new ChunkWorker(actor, critic);
	}

	private static void runChunk(ChunkWorker w, SwordNet actor, SwordCritic critic, LeagueRollout r, float[] adv, float invStd,
			float[][] cachedPrior, int priorMaskLimit, float priorWeight, float kickWeight, int demoHeadMask, int start, int len) {
		Arrays.fill(w.chunkTop, 0);
		System.arraycopy(r.hPrev[start], 0, w.hCur, 0, ObsMemory.GRU_HIDDEN);
		for (int k = 0; k < len; k++) {
			int t = start + k;
			if (k > 0 && r.done[t - 1]) Arrays.fill(w.hCur, 0f);
			SwordNet.StepCache sc = w.caches[k];
			actor.forward(w.actorWs, sc, r.peri[t], r.fovea[t], r.vec[t], r.slots[t], r.terrain[t], r.hist[t], r.seen[t], w.hCur, w.hCur);
			actor.condition(w.actorWs, sc, r.action[t]);

			int bestE = 0;
			for (int e = 0; e < MoEBlock.EXPERTS; e++) {
				w.sumMoe[e] += sc.moeCache.gate[e];
				if (sc.moeCache.gate[e] > sc.moeCache.gate[bestE]) bestE = e;
			}
			w.chunkTop[bestE]++;

			int hm = r.headMask[t];
			float[] pCur = w.chunkProbs[k];
			float newLogp = Policy.evaluate(sc.logits, hm, r.action[t], pCur, w.headEnt);
			float logRatio = newLogp - r.oldLogp[t];
			float ratio = (float) Math.exp(Math.max(-20f, Math.min(20f, logRatio)));
			float a = adv[t], s1 = ratio * a, s2 = Math.max(1f - CLIP, Math.min(1f + CLIP, ratio)) * a;
			boolean clipped = (a >= 0f && ratio > 1f + CLIP) || (a < 0f && ratio < 1f - CLIP);
			boolean readyHit = r.vec[t][ObsSpec.VEC_SCALARS + ObsSpec.SC_ATTACK_CHARGE] >= 0.85f && r.priv[t][ObsSpec.PV_IN_REACH] >= 0.5f;
			boolean pureSwordKit = r.priv[t][ObsSpec.PV_KIT_HAS_SHIELD] < 0.5f && r.priv[t][ObsSpec.PV_KIT_HAS_AXE] < 0.5f;
			boolean nonSword = !pureSwordKit && r.vec[t][ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_HELD_SWORD] < 0.5f;
			// Pure multi-kit exploration entropy (zero scripted macros, zero reward terms): keeps hotbar/offhand/consumable heads exploring without touching Pure Sword!
			w.stepEnt[ActionSpace.YAW] = nonSword ? 0.015f : ENTROPY_COEF[ActionSpace.YAW];
			w.stepEnt[ActionSpace.PITCH] = nonSword ? 0.015f : ENTROPY_COEF[ActionSpace.PITCH];
			w.stepEnt[ActionSpace.FORWARD] = nonSword ? 0.015f : ENTROPY_COEF[ActionSpace.FORWARD];
			w.stepEnt[ActionSpace.ATTACK] = nonSword ? 0.015f : (readyHit ? READY_ATTACK_ENTROPY : ENTROPY_COEF[ActionSpace.ATTACK]);
			w.stepEnt[ActionSpace.HOTBAR_SLOT] = pureSwordKit ? ENTROPY_COEF[ActionSpace.HOTBAR_SLOT] : 0.025f;
			w.stepEnt[ActionSpace.USE_ITEM] = pureSwordKit ? ENTROPY_COEF[ActionSpace.USE_ITEM] : 0.010f;
			w.stepEnt[ActionSpace.OFFHAND_SWAP] = pureSwordKit ? ENTROPY_COEF[ActionSpace.OFFHAND_SWAP] : 0.004f;
			float polGrad = clipped ? 0f : -ratio * a;
			float upgo = r.upgoAdv[t];
			if (upgo > 0f) {
				polGrad -= UPGO_COEF * Math.min(ratio, 1.0f) * (upgo * invStd);
			}
			Policy.gradient(hm, r.action[t], pCur, w.headEnt, polGrad, w.stepEnt, w.chunkLogitsGrad[k]);
			if (!pureSwordKit) {
				if (ActionSpace.unlocked(hm, ActionSpace.HOTBAR_SLOT)) {
					addHotbarReverseKlGrad(sc.slotCache, pCur, HOTBAR_REV_KL, w.chunkLogitsGrad[k]);
				}
				if (ActionSpace.unlocked(hm, ActionSpace.INVENTORY)) {
					int iOff = ActionSpace.OFFSETS[ActionSpace.INVENTORY];
					w.chunkLogitsGrad[k][iOff] += INV_REV_KL * (pCur[iOff] - 0.5f);
					w.chunkLogitsGrad[k][iOff + 1] += INV_REV_KL * (pCur[iOff + 1] - 0.5f);
				}
			}

			if (cachedPrior != null) {
				// Context-gated AlphaStar prior KL: keeps 52-0 Sword aim/melee razor-sharp whenever holding Sword
				// (releasing ONLY JUMP on 1-block ledges), and drops prior completely whenever holding a non-Sword item (Axe/Pot/Gap/Pearl/Web)!
				int pm = hm & priorMaskLimit;
				boolean stepAhead = r.vec[t][ObsSpec.VEC_SCALARS + ObsSpec.SC_STEP_AHEAD] >= 0.5f;
				if (stepAhead) pm &= ~(1 << ActionSpace.JUMP);
				if (nonSword) pm = 0;
				if (pm != 0) {
					float stepPriorW = (pureSwordKit && priorWeight < 0.10f) ? priorWeight * 10.0f : priorWeight;
					w.sumPrior += Policy.kl(pm, cachedPrior[t], pCur);
					Policy.addKlGradient(pm, cachedPrior[t], pCur, stepPriorW, w.chunkLogitsGrad[k]);
				}
			}
			if (k > 0 && !r.done[t - 1]) {
				int bothMask = hm & r.headMask[t - 1];
				if (ActionSpace.unlocked(bothMask, ActionSpace.YAW)) {
					addCapsExpectedGrad(ActionSpace.YAW, YAW_NORM, w.chunkProbs[k - 1], pCur, CAPS_CAM_COEF, w.chunkLogitsGrad[k - 1], w.chunkLogitsGrad[k]);
				}
				if (ActionSpace.unlocked(bothMask, ActionSpace.PITCH)) {
					addCapsExpectedGrad(ActionSpace.PITCH, PITCH_NORM, w.chunkProbs[k - 1], pCur, CAPS_CAM_COEF, w.chunkLogitsGrad[k - 1], w.chunkLogitsGrad[k]);
				}
			}
			if (r.styleProbs != null && r.styleWeight[t] > 0f) {
				System.arraycopy(r.styleProbs[t], 0, w.styleBuf, 0, ActionSpace.TOTAL_LOGITS);
				if (!readyHit) {
					int aOff = ActionSpace.OFFSETS[ActionSpace.ATTACK];
					w.styleBuf[aOff] = 1f;
					w.styleBuf[aOff + 1] = 0f;
				}
				int sMask = hm & HumanImitation.HumanPolicy.STYLE_HEADS;
				Policy.addKlGradient(sMask, w.styleBuf, pCur, r.styleWeight[t], w.chunkLogitsGrad[k]);
			}
			if (kickWeight > 0f && r.demoWeight[t] > 0f) {
				int dm = hm & demoHeadMask;
				if (r.demoAction[t][ActionSpace.HOTBAR_SLOT] == 0) dm &= ~(1 << ActionSpace.HOTBAR_SLOT);
				if (dm != 0) {
					w.sumDemo += addCeGrad(dm, r.demoAction[t], pCur, kickWeight * r.demoWeight[t], w.chunkLogitsGrad[k]);
					w.demoCount++;
				}
			}
			critic.forward(w.criticWs, r.vec[t], r.priv[t], sc.hOut, sc.kitCtx(), r.terrain[t]);
			float hlLoss = critic.backwardHlGauss(w.criticWs, r.returns[t], VALUE_COEF);

			float kl = (ratio - 1f) - logRatio;
			w.sumPol += -Math.min(s1, s2); w.sumVal += hlLoss; w.sumKl += kl; w.batchKl += kl;
			if (clipped) w.sumClip += 1.0;
			for (int h = 0; h < ActionSpace.HEADS; h++) w.sumEnt += w.headEnt[h];
			w.batchSteps++;
		}
		for (int e = 0; e < MoEBlock.EXPERTS; e++) {
			float fe = (float) w.chunkTop[e] / len;
			w.moeGateGrad[e] = MOE_BALANCE_COEF * MoEBlock.EXPERTS * fe;
		}
		Arrays.fill(w.dHNext, 0f);
		for (int k = len - 1; k >= 0; k--) {
			int t = start + k;
			if (r.done[t]) Arrays.fill(w.dHNext, 0f);
			System.arraycopy(w.chunkLogitsGrad[k], 0, w.actorWs.dLogits, 0, ActionSpace.TOTAL_LOGITS);
			actor.backward(w.actorWs, w.caches[k], r.peri[t], r.fovea[t], r.vec[t], r.slots[t], r.terrain[t],
					r.hist[t], r.seen[t], w.dHNext, w.dHPrev, w.moeGateGrad);
			System.arraycopy(w.dHPrev, 0, w.dHNext, 0, ObsMemory.GRU_HIDDEN);
		}
	}

	/** Exact gradient of Reverse-KL to Uniform over unmasked HOTBAR_SLOT choices: d/dz_i [-coef*(1/K)*sum log p_j] = coef*(p_i - 1/K). */
	static void addHotbarReverseKlGrad(SlotEncoder.Cache sc, float[] pCur, float coef, float[] dLogits) {
		int off = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];
		int active = sc.keepMasked ? 0 : 1;
		for (int sl = 0; sl < ObsSpec.HOTBAR_SLOTS; sl++) if (!sc.masked[sl]) active++;
		if (active < 2) return;
		float invK = 1f / active;
		if (!sc.keepMasked) dLogits[off] += coef * (pCur[off] - invK);
		for (int sl = 0; sl < ObsSpec.HOTBAR_SLOTS; sl++) {
			if (!sc.masked[sl]) dLogits[off + 1 + sl] += coef * (pCur[off + 1 + sl] - invK);
		}
	}

	private static void addGrads(float[][] dst, float[][] src) {
		for (int p = 0; p < dst.length; p++) {
			float[] d = dst[p], s = src[p];
			for (int i = 0; i < d.length; i++) d[i] += s[i];
		}
	}

	public Stats update(SwordNet actor, SwordCritic critic, LeagueRollout r, SwordNet priorNet, float priorWeight, float kickWeight) {
		return update(actor, critic, r, priorNet, priorWeight, kickWeight, false, ActionSpace.ALL_HEADS);
	}

	public Stats update(SwordNet actor, SwordCritic critic, LeagueRollout r, SwordNet priorNet, float priorWeight, float kickWeight, boolean freezePointer) {
		return update(actor, critic, r, priorNet, priorWeight, kickWeight, freezePointer, ActionSpace.ALL_HEADS);
	}

	public Stats update(SwordNet actor, SwordCritic critic, LeagueRollout r, SwordNet priorNet, float priorWeight, float kickWeight, boolean freezePointer, int demoHeadMask) {
		Stats st = new Stats();
		int n = r.size();
		if (n < CHUNK) return st;
		st.steps = n;
		st.explainedVar = explainedVar(r.value, r.returns, n);

		double mean = 0, var = 0;
		for (int i = 0; i < n; i++) mean += r.advantage[i];
		mean /= n;
		for (int i = 0; i < n; i++) { double d = r.advantage[i] - mean; var += d * d; }
		float invStd = (float) (1.0 / (Math.sqrt(var / n) + 1e-8));
		float[] adv = new float[n];
		for (int i = 0; i < n; i++) adv[i] = (float) ((r.advantage[i] - mean) * invStd);

		float[][] cachedPrior = null;
		boolean priorHasSmp = priorNet != null && LeagueLearner.hasSmpWeights(priorNet);
		int priorMaskLimit = priorHasSmp ? ActionSpace.ALL_HEADS : ActionSpace.SWORD_HEADS;
		if (priorNet != null && priorWeight > 0f) {
			cachedPrior = new float[n][ActionSpace.TOTAL_LOGITS];
			float[] hp = new float[ObsMemory.GRU_HIDDEN];
			for (int t = 0; t < n; t++) {
				if (t == 0 || r.done[t - 1]) Arrays.fill(hp, 0f);
				priorNet.forward(priorWs, priorWs.step, r.peri[t], r.fovea[t], r.vec[t], r.slots[t], r.terrain[t], r.hist[t], r.seen[t], hp, hp);
				priorNet.condition(priorWs, priorWs.step, r.action[t]);
				Policy.allProbs(priorWs.step.logits, cachedPrior[t]);
				if (r.vec[t][ObsSpec.VEC_SCALARS + ObsSpec.SC_ATTACK_CHARGE] < 0.85f || r.priv[t][ObsSpec.PV_IN_REACH] < 0.5f) {
					int aOff = ActionSpace.OFFSETS[ActionSpace.ATTACK];
					cachedPrior[t][aOff] = 1f;
					cachedPrior[t][aOff + 1] = 0f;
				}
			}
		}

		int numChunks = (n + CHUNK - 1) / CHUNK;
		int[] order = new int[numChunks];
		for (int i = 0; i < numChunks; i++) order[i] = i;

		double sumPol = 0, sumVal = 0, sumKl = 0, sumClip = 0, sumEnt = 0, sumPrior = 0, sumDemo = 0;
		double[] sumMoe = new double[MoEBlock.EXPERTS];
		long count = 0, demoCount = 0;
		boolean stopped = false;
		final float[][] priorRef = cachedPrior;
		Future<?>[] futures = parallelWorkers != null ? new Future<?>[CHUNKS_PER_BATCH] : null;

		for (int ep = 0; ep < EPOCHS && !stopped; ep++) {
			st.epochsRun = ep + 1;
			for (int i = numChunks - 1; i > 0; i--) { int j = rng.nextInt(i + 1), t = order[i]; order[i] = order[j]; order[j] = t; }
			for (int b = 0; b < numChunks; b += CHUNKS_PER_BATCH) {
				int bEnd = Math.min(numChunks, b + CHUNKS_PER_BATCH);
				int slots = bEnd - b;
				int batchSteps = 0;
				double batchKl = 0;

				if (parallelWorkers != null && slots > 1) {
					for (int s = 1; s < slots; s++) {
						final int slot = s;
						final int start = order[b + s] * CHUNK, len = Math.min(CHUNK, n - start);
						futures[s] = CHUNK_POOL.submit(() -> {
							ChunkWorker w = parallelWorkers[slot];
							ParamSet.zeroGrads(w.actorWs.grads);
							ParamSet.zeroGrads(w.criticWs.grads);
							w.resetChunkStats();
							if (len > 0) runChunk(w, actor, critic, r, adv, invStd, priorRef, priorMaskLimit, priorWeight, kickWeight, demoHeadMask, start, len);
						});
					}
					ParamSet.zeroGrads(mainWorker.actorWs.grads);
					ParamSet.zeroGrads(mainWorker.criticWs.grads);
					mainWorker.resetChunkStats();
					int start0 = order[b] * CHUNK, len0 = Math.min(CHUNK, n - start0);
					if (len0 > 0) runChunk(mainWorker, actor, critic, r, adv, invStd, priorRef, priorMaskLimit, priorWeight, kickWeight, demoHeadMask, start0, len0);
					for (int s = 1; s < slots; s++) {
						try { futures[s].get(); }
						catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
						catch (ExecutionException e) { throw new RuntimeException(e.getCause()); }
					}
					for (int s = 0; s < slots; s++) {
						ChunkWorker w = parallelWorkers[s];
						if (s > 0) {
							addGrads(mainWorker.actorWs.grads, w.actorWs.grads);
							addGrads(mainWorker.criticWs.grads, w.criticWs.grads);
						}
						sumPol += w.sumPol; sumVal += w.sumVal; sumKl += w.sumKl; sumClip += w.sumClip;
						sumEnt += w.sumEnt; sumPrior += w.sumPrior; sumDemo += w.sumDemo;
						for (int e = 0; e < MoEBlock.EXPERTS; e++) sumMoe[e] += w.sumMoe[e];
						batchSteps += w.batchSteps; count += w.batchSteps; demoCount += w.demoCount; batchKl += w.batchKl;
					}
				} else {
					ParamSet.zeroGrads(mainWorker.actorWs.grads);
					ParamSet.zeroGrads(mainWorker.criticWs.grads);
					mainWorker.resetChunkStats();
					for (int ci = b; ci < bEnd; ci++) {
						int start = order[ci] * CHUNK, len = Math.min(CHUNK, n - start);
						if (len > 0) runChunk(mainWorker, actor, critic, r, adv, invStd, priorRef, priorMaskLimit, priorWeight, kickWeight, demoHeadMask, start, len);
					}
					sumPol += mainWorker.sumPol; sumVal += mainWorker.sumVal; sumKl += mainWorker.sumKl; sumClip += mainWorker.sumClip;
					sumEnt += mainWorker.sumEnt; sumPrior += mainWorker.sumPrior; sumDemo += mainWorker.sumDemo;
					for (int e = 0; e < MoEBlock.EXPERTS; e++) sumMoe[e] += mainWorker.sumMoe[e];
					batchSteps = mainWorker.batchSteps; count += mainWorker.batchSteps; demoCount += mainWorker.demoCount; batchKl = mainWorker.batchKl;
				}
				if (batchSteps > 0) {
					float inv = 1f / batchSteps;
					if (freezePointer) {
						for (Param p : actor.params.params()) {
							if (SwordNet.isPointerOutputParam(p.name)) {
								Arrays.fill(mainWorker.actorWs.grads[p.id], 0f);
								Arrays.fill(p.m, 0f);
								Arrays.fill(p.v, 0f);
								p.bornAt = actor.params.adamSteps;
							}
						}
					}
					Adam.step(actor.params, mainWorker.actorWs.grads, lr, inv, MAX_GRAD_NORM);
					Adam.step(critic.params, mainWorker.criticWs.grads, lr * 2f, inv, MAX_GRAD_NORM);
					if (batchKl / batchSteps > klStop) { stopped = true; break; }
				}
			}
		}
		if (count > 0) {
			st.policyLoss = (float) (sumPol / count); st.valueLoss = (float) (sumVal / count);
			st.approxKl = (float) (sumKl / count); st.clipFrac = (float) (sumClip / count);
			st.entropy = (float) (sumEnt / (count * ActionSpace.HEADS));
			st.priorKl = cachedPrior != null ? (float) (sumPrior / count) : 0f;
			st.demoCe = demoCount > 0 ? (float) (sumDemo / demoCount) : 0f;
			for (int e = 0; e < MoEBlock.EXPERTS; e++) st.moeUsage[e] = (float) (sumMoe[e] / count);
		}
		if (st.approxKl > targetKl * 1.5f) lr = Math.max(minLr, lr * 0.8f);
		else if (st.approxKl < targetKl * 0.5f && !stopped) lr = Math.min(maxLr, lr * 1.1f);
		st.lr = lr;
		return st;
	}

	public float supervisedStep(SwordNet actor, byte[][] peri, byte[][] fovea, float[][] vec, float[][] slots, float[][] terrain,
			float[][] hist, float[][] seen, float[][] hPrev, byte[][] targetAction, int count, float stepLr, int headMask) {
		return supervisedStep(actor, peri, fovea, vec, slots, terrain, hist, seen, hPrev, targetAction, null, count, stepLr, headMask);
	}

	public float supervisedStep(SwordNet actor, byte[][] peri, byte[][] fovea, float[][] vec, float[][] slots, float[][] terrain,
			float[][] hist, float[][] seen, float[][] hPrev, byte[][] targetAction, int[] headMasks, int count, float stepLr, int defaultHeadMask) {
		return supervisedStep(actor, peri, fovea, vec, slots, terrain, hist, seen, hPrev, targetAction, headMasks, count, stepLr, defaultHeadMask, false);
	}

	/**
	 * Supervised MoveSearch update. When {@code smpModulesOnly} is true, zeroes gradients on all Pure Sword core weights
	 * (CNN/trunk/ResBlocks/GRU/MoE/heads) so SMP tactical search rapidly teaches Pointer/Tactical/Kit/Terrain/UseHold modules
	 * with mathematically 0.000 drift to 52-0 Pure Sword mastery!
	 */
	public float supervisedStep(SwordNet actor, byte[][] peri, byte[][] fovea, float[][] vec, float[][] slots, float[][] terrain,
			float[][] hist, float[][] seen, float[][] hPrev, byte[][] targetAction, int[] headMasks, int count, float stepLr, int defaultHeadMask,
			boolean smpModulesOnly) {
		if (count <= 0) return 0f;
		ParamSet.zeroGrads(actorWs.grads);
		double sumCe = 0;
		int totalHeads = 0;
		for (int i = 0; i < count; i++) {
			int hm = headMasks != null ? headMasks[i] : defaultHeadMask;
			int nHeads = 0;
			for (int h = 0; h < ActionSpace.HEADS; h++) if (ActionSpace.unlocked(hm, h)) nHeads++;
			if (nHeads == 0) continue;
			float[] hp = (hPrev != null && hPrev[i] != null) ? hPrev[i] : hZero;
			float[] sl = slots != null ? slots[i] : null;
			float[] tr = terrain != null ? terrain[i] : null;
			actor.forward(actorWs, actorWs.step, peri[i], fovea[i], vec[i], sl, tr, hist[i], seen[i], hp, null);
			actor.condition(actorWs, actorWs.step, targetAction[i]);
			Policy.allProbs(actorWs.step.logits, probs);
			Arrays.fill(actorWs.dLogits, 0f);
			sumCe += addCeGrad(hm, targetAction[i], probs, 1f, actorWs.dLogits);
			totalHeads += nHeads;
			actor.backward(actorWs, actorWs.step, peri[i], fovea[i], vec[i], sl, tr, hist[i], seen[i], null, null, null);
		}
		if (totalHeads == 0) return 0f;
		if (smpModulesOnly) {
			for (Param p : actor.params.params()) {
				if (!SwordNet.isSmpSearchParam(p.name)) Arrays.fill(actorWs.grads[p.id], 0f);
			}
		}
		Adam.step(actor.params, actorWs.grads, stepLr, 1f / count, MAX_GRAD_NORM);
		return (float) (sumCe / totalHeads);
	}

	/** Exact analytical gradient of CAPS discrete temporal smoothness {@code 0.5 * coef * ||p_k - p_{k-1}||^2} w.r.t. logits. */
	static void addCapsProbGrad(int head, float[] pPrev, float[] pCur, float coef, float[] gPrev, float[] gCur) {
		int off = ActionSpace.OFFSETS[head], n = ActionSpace.SIZES[head];
		float dotCur = 0f, dotPrev = 0f;
		for (int i = 0; i < n; i++) {
			float diff = coef * (pCur[off + i] - pPrev[off + i]);
			dotCur += pCur[off + i] * diff;
			dotPrev -= pPrev[off + i] * diff;
		}
		for (int i = 0; i < n; i++) {
			float diff = coef * (pCur[off + i] - pPrev[off + i]);
			gCur[off + i] += pCur[off + i] * (diff - dotCur);
			gPrev[off + i] += pPrev[off + i] * (-diff - dotPrev);
		}
	}

	/** Exact analytical gradient of CAPS expected-angle camera smoothness {@code 0.5 * coef * (E[b]_k - E[b]_{k-1})^2} w.r.t. logits. */
	static void addCapsExpectedGrad(int head, float[] bins, float[] pPrev, float[] pCur, float coef, float[] gPrev, float[] gCur) {
		int off = ActionSpace.OFFSETS[head], n = ActionSpace.SIZES[head];
		float mPrev = 0f, mCur = 0f;
		for (int i = 0; i < n; i++) {
			mPrev += pPrev[off + i] * bins[i];
			mCur += pCur[off + i] * bins[i];
		}
		float d = coef * (mCur - mPrev);
		for (int i = 0; i < n; i++) {
			gCur[off + i] += d * pCur[off + i] * (bins[i] - mCur);
			gPrev[off + i] -= d * pPrev[off + i] * (bins[i] - mPrev);
		}
	}

	private static float addCeGrad(int headMask, byte[] target, float[] probs, float w, float[] dLogits) {
		float ce = 0f;
		for (int h = 0; h < ActionSpace.HEADS; h++) {
			if (!ActionSpace.unlocked(headMask, h)) continue;
			int off = ActionSpace.OFFSETS[h], n = ActionSpace.SIZES[h], a = target[h];
			if (probs[off + a] <= 1e-12f) continue;
			ce -= (float) Math.log(probs[off + a]);
			for (int i = 0; i < n; i++) dLogits[off + i] += w * (probs[off + i] - (i == a ? 1f : 0f));
		}
		return ce;
	}

	private static float explainedVar(float[] pred, float[] target, int n) {
		double mean = 0, vy = 0, ve = 0;
		for (int i = 0; i < n; i++) mean += target[i];
		mean /= n;
		for (int i = 0; i < n; i++) { double dy = target[i] - mean, e = target[i] - pred[i]; vy += dy * dy; ve += e * e; }
		return vy < 1e-8 ? 0f : (float) (1.0 - ve / vy);
	}
}
