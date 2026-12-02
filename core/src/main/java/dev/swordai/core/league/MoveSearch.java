package dev.swordai.core.league;

import dev.swordai.core.rl.*;

import java.util.*;

/**
 * Pure key-moment scene pool (for League start-state replay diversity) + minimal Pure-Sword rollout search.
 * All hardcoded scripted SMP item macros were intentionally deleted in Stage 8 so multi-kit PvP is learned
 * purely by neural RL (PPO + UPGO + HL-Gauss + PFSP + optional VPT human demos), never bot-script cloning!
 */
public final class MoveSearch {
	public enum Kind {
		AFTER_PUNISH_CRIT, COMBO_START, HOLD_COMBO, COUNTER_CRIT
	}

	/** Supervised heads on Pure Sword moments (never disturbs YAW/PITCH aim). */
	public static final int SUPERVISE_HEADS = HumanImitation.HumanPolicy.STYLE_HEADS;

	public enum Candidate {
		CURRENT_POLICY(-1, -1, -1, -1, -1, 0),
		SPRINT_HIT_STRAFE_L(1, 1, 1, 0, 1, 4),
		SPRINT_HIT_STRAFE_R(1, 2, 1, 0, 1, 4),
		JUMP_CRIT_FORWARD(1, 0, 0, 1, 1, 10),
		WAIT_DEFLECT(0, 0, 0, 0, 0, 4),
		S_FLY_OUT(2, 0, 0, 1, 1, 4),
		UPPERCUT_CHASE(1, 0, 1, 1, 1, 6);

		public final int forward, strafe, sprint, jump, attack, macroTicks;
		Candidate(int f, int st, int sp, int j, int a, int mt) {
			forward = f; strafe = st; sprint = sp; jump = j; attack = a; macroTicks = mt;
		}

		public void apply(int[] action, int tick, boolean canHit, boolean falling) {
			if (forward < 0) return;
			action[ActionSpace.USE_ITEM] = 0;
			action[ActionSpace.OFFHAND_SWAP] = 0;
			action[ActionSpace.INVENTORY] = 0;
			action[ActionSpace.FORWARD] = (this == JUMP_CRIT_FORWARD && tick >= 1) ? 0 : forward;
			action[ActionSpace.STRAFE] = strafe;
			action[ActionSpace.SPRINT] = sprint;
			action[ActionSpace.JUMP] = (jump == 1 && tick == 0) ? 1 : 0;
			action[ActionSpace.ATTACK] = (this == JUMP_CRIT_FORWARD ? (falling && canHit) : (attack == 1 && canHit)) ? 1 : 0;
		}
	}

	public static final int MACRO_TICKS = 4, ROLLOUT_TICKS = 32, REPEATS = 3;
	public static final float MIN_MARGIN = 1.0f;

	public static final class Moment {
		public final Kind kind;
		public final boolean smpKit;
		public final boolean fullSmpKit;
		public final double[] arenaState;
		public final byte[] peri, fovea;
		public final float[] vec, slots, terrain, hist, seen, hPrev;
		Moment(Kind kind, boolean smpKit, boolean fullSmpKit, double[] state, Obs obs, float[] histIn, float[] seenIn, float[] hIn) {
			this.kind = kind; this.smpKit = smpKit; this.fullSmpKit = fullSmpKit; this.arenaState = state.clone();
			this.peri = obs.peri.clone(); this.fovea = obs.fovea.clone(); this.vec = obs.vec.clone();
			this.slots = obs.slots.clone(); this.terrain = obs.terrain.clone();
			this.hist = histIn.clone(); this.seen = seenIn.clone(); this.hPrev = hIn.clone();
		}
	}

	public static final class SearchJob {
		public final Moment moment;
		public final int lag;
		public final SwordNet opponent;
		private final Candidate[] cands = Candidate.values();
		private final double[] scoreSum = new double[cands.length];
		private final int[] trials = new int[cands.length];
		private final boolean[] hasKf = new boolean[cands.length];
		private final byte[][] kfPeri = new byte[cands.length][], kfFovea = new byte[cands.length][], kfAct = new byte[cands.length][ActionSpace.HEADS];
		private final float[][] kfVec = new float[cands.length][], kfSlots = new float[cands.length][], kfTerrain = new float[cands.length][];
		private final float[][] kfHist = new float[cands.length][], kfSeen = new float[cands.length][], kfHPrev = new float[cands.length][];
		private int ci, ri;

		SearchJob(Moment m, int lag, SwordNet opponent) {
			this.moment = m; this.lag = lag; this.opponent = opponent;
		}

		public int rolloutTicks() { return ROLLOUT_TICKS; }
		public boolean finished() { return ci >= cands.length; }
		public Candidate currentCandidate() { return cands[Math.min(ci, cands.length - 1)]; }

		public void noteFirstStep(Obs obs, float[] histIn, float[] seenIn, float[] hIn, int[] a) {
			if (ci >= cands.length || ri > 0 || hasKf[ci] || obs == null) return;
			hasKf[ci] = true;
			kfPeri[ci] = obs.peri.clone(); kfFovea[ci] = obs.fovea.clone(); kfVec[ci] = obs.vec.clone();
			kfSlots[ci] = obs.slots.clone(); kfTerrain[ci] = obs.terrain.clone();
			kfHist[ci] = histIn.clone(); kfSeen[ci] = seenIn.clone(); kfHPrev[ci] = hIn.clone();
			for (int h = 0; h < ActionSpace.HEADS; h++) kfAct[ci][h] = (byte) a[h];
		}

		public void finishTrial(float netHpGain, boolean koD, boolean koT) {
			scoreSum[ci] += netHpGain + (koD ? 10f : 0f) - (koT ? 10f : 0f);
			trials[ci]++;
			if (++ri >= REPEATS) { ri = 0; ci++; }
		}

		public void finishTrial(float dealt, float taken, boolean koD, boolean koT) {
			finishTrial(dealt - taken, koD, koT);
		}

		public int winningCandidate() {
			if (trials[0] == 0) return -1;
			double bestMean = scoreSum[0] / trials[0] + MIN_MARGIN; int best = -1;
			for (int i = 1; i < cands.length; i++) {
				if (trials[i] > 0 && hasKf[i]) {
					double m = scoreSum[i] / trials[i];
					if (m > bestMean) { bestMean = m; best = i; }
				}
			}
			return best;
		}
		public byte[] candidateAction(int i) { return kfAct[i]; }
	}

	private static final int PER_KIND = 48, BUCKETS = Kind.values().length, PER_BUCKET = 256, TARGET_CAP = BUCKETS * PER_BUCKET, BATCH = 32;
	private final Moment[][] moments = new Moment[BUCKETS][PER_KIND];
	private final int[] mSize = new int[BUCKETS], mNext = new int[BUCKETS];
	private final byte[][] tPeri = new byte[TARGET_CAP][ObsSpec.PERI_SIZE], tFovea = new byte[TARGET_CAP][ObsSpec.FOVEA_SIZE];
	private final float[][] tVec = new float[TARGET_CAP][ObsSpec.VEC], tSlots = new float[TARGET_CAP][ObsSpec.SLOTS_SIZE];
	private final float[][] tTerrain = new float[TARGET_CAP][ObsSpec.TERRAIN_SIZE];
	private final float[][] tHist = new float[TARGET_CAP][ObsMemory.HIST], tSeen = new float[TARGET_CAP][ObsMemory.SEEN];
	private final float[][] tHPrev = new float[TARGET_CAP][ObsMemory.GRU_HIDDEN];
	private final byte[][] tAction = new byte[TARGET_CAP][ActionSpace.HEADS];
	private final byte[][] bPeri = new byte[BATCH][], bFovea = new byte[BATCH][], bAct = new byte[BATCH][];
	private final float[][] bVec = new float[BATCH][], bSlots = new float[BATCH][], bTerrain = new float[BATCH][];
	private final float[][] bHist = new float[BATCH][], bSeen = new float[BATCH][], bHPrev = new float[BATCH][];
	private final int[] bucketSize = new int[BUCKETS], bucketNext = new int[BUCKETS], activeBuckets = new int[BUCKETS];
	private long searchesDone, targetsFound;

	public void recordMoment(Kind kind, double[] state, Obs obs, float[] histIn, float[] seenIn, float[] hIn) {
		recordMoment(kind, false, false, state, obs, histIn, seenIn, hIn);
	}

	public void recordMoment(Kind kind, boolean smpKit, double[] state, Obs obs, float[] histIn, float[] seenIn, float[] hIn) {
		recordMoment(kind, smpKit, false, state, obs, histIn, seenIn, hIn);
	}

	public void recordMoment(Kind kind, boolean smpKit, boolean fullSmpKit, double[] state, Obs obs, float[] histIn, float[] seenIn, float[] hIn) {
		if (state == null) return;
		int k = kind.ordinal();
		moments[k][mNext[k]] = new Moment(kind, smpKit, fullSmpKit, state, obs, histIn, seenIn, hIn);
		mNext[k] = (mNext[k] + 1) % PER_KIND;
		mSize[k] = Math.min(mSize[k] + 1, PER_KIND);
	}

	public int totalMoments() { int s = 0; for (int c : mSize) s += c; return s; }
	public int targetCount() { int s = 0; for (int c : bucketSize) s += c; return s; }
	public long searchesDone() { return searchesDone; }
	public long targetsFound() { return targetsFound; }

	public Moment sampleMoment(Random rng) { return sampleMoment(rng, false); }

	public Moment sampleMoment(Random rng, boolean unused) {
		int nonEmpty = 0; for (int c : mSize) if (c > 0) nonEmpty++;
		if (nonEmpty == 0) return null;
		int pick = rng.nextInt(nonEmpty);
		for (int k = 0; k < mSize.length; k++) if (mSize[k] > 0 && pick-- == 0) return moments[k][rng.nextInt(mSize[k])];
		return null;
	}

	public SearchJob startSearch(Random rng) { return startSearch(rng, 0, null, false); }
	public SearchJob startSearch(Random rng, int lag, SwordNet opponent) { return startSearch(rng, lag, opponent, false); }
	public SearchJob startSearch(Random rng, int lag, SwordNet opponent, boolean unused) {
		Moment m = sampleMoment(rng);
		return m == null ? null : new SearchJob(m, lag, opponent);
	}

	public boolean commitSearch(SearchJob job) {
		if (job == null || !job.finished()) return false;
		searchesDone++;
		int win = job.winningCandidate();
		if (win < 0 || !job.hasKf[win]) return false;
		int bucket = job.moment.kind.ordinal();
		int i = bucket * PER_BUCKET + bucketNext[bucket];
		System.arraycopy(job.kfPeri[win], 0, tPeri[i], 0, ObsSpec.PERI_SIZE);
		System.arraycopy(job.kfFovea[win], 0, tFovea[i], 0, ObsSpec.FOVEA_SIZE);
		System.arraycopy(job.kfVec[win], 0, tVec[i], 0, ObsSpec.VEC);
		System.arraycopy(job.kfSlots[win], 0, tSlots[i], 0, ObsSpec.SLOTS_SIZE);
		System.arraycopy(job.kfTerrain[win], 0, tTerrain[i], 0, ObsSpec.TERRAIN_SIZE);
		System.arraycopy(job.kfHist[win], 0, tHist[i], 0, ObsMemory.HIST);
		System.arraycopy(job.kfSeen[win], 0, tSeen[i], 0, ObsMemory.SEEN);
		System.arraycopy(job.kfHPrev[win], 0, tHPrev[i], 0, ObsMemory.GRU_HIDDEN);
		System.arraycopy(job.kfAct[win], 0, tAction[i], 0, ActionSpace.HEADS);
		bucketNext[bucket] = (bucketNext[bucket] + 1) % PER_BUCKET;
		bucketSize[bucket] = Math.min(bucketSize[bucket] + 1, PER_BUCKET);
		targetsFound++;
		return true;
	}

	public float trainActor(SwordNet actor, LeaguePpo ppo, int steps, float lr, Random rng) {
		int total = 0, nActive = 0;
		for (int b = 0; b < BUCKETS; b++) {
			if (bucketSize[b] > 0) { activeBuckets[nActive++] = b; total += bucketSize[b]; }
		}
		if (total < 4 || nActive == 0) return 0f;
		int n = Math.min(BATCH, total); float ceSum = 0f;
		for (int s = 0; s < steps; s++) {
			for (int i = 0; i < n; i++) {
				int b = activeBuckets[rng.nextInt(nActive)];
				int idx = b * PER_BUCKET + rng.nextInt(bucketSize[b]);
				bPeri[i] = tPeri[idx]; bFovea[i] = tFovea[idx]; bVec[i] = tVec[idx];
				bSlots[i] = tSlots[idx]; bTerrain[i] = tTerrain[idx];
				bHist[i] = tHist[idx]; bSeen[i] = tSeen[idx]; bHPrev[i] = tHPrev[idx]; bAct[i] = tAction[idx];
			}
			ceSum += ppo.supervisedStep(actor, bPeri, bFovea, bVec, bSlots, bTerrain, bHist, bSeen, bHPrev, bAct, n, lr, SUPERVISE_HEADS);
		}
		return ceSum / steps;
	}
}
