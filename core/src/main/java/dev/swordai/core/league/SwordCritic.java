package dev.swordai.core.league;

import dev.swordai.core.nn.Dense;
import dev.swordai.core.nn.ParamSet;
import dev.swordai.core.nn.ResBlock;
import dev.swordai.core.nn.SlotEncoder;
import dev.swordai.core.rl.ObsSpec;

import java.util.Random;

/**
 * Asymmetric DeepMind HL-Gauss 51-bin Distributional Critic (Farebrother et al., ICML 2024):
 * reads the observation vector, kit summary, local terrain, training-only privileged ground truth,
 * and detached 256-unit GRU hidden state. Trained by categorical cross-entropy against Gaussian-smoothed
 * returns over [-2.5, +2.5]; returns exact expected value E[V]. Never runs at play time.
 */
public final class SwordCritic {
	public static final int IN = ObsSpec.VEC + ObsSpec.PRIV + ObsMemory.GRU_HIDDEN + SlotEncoder.KIT_DIM + ObsSpec.TERRAIN_SIZE;
	static final int HIDDEN = 384;
	public static final int BINS = 51;
	public static final float V_MIN = -2.5f, V_MAX = 2.5f;
	public static final float BIN_W = (V_MAX - V_MIN) / BINS;
	public static final float SIGMA = 0.75f * BIN_W;
	private static final float INV_SQRT2 = (float) (1.0 / Math.sqrt(2.0));
	private static final float[] CENTERS = new float[BINS];
	private static final float[] EDGES = new float[BINS + 1];

	static {
		for (int i = 0; i <= BINS; i++) EDGES[i] = V_MIN + i * BIN_W;
		for (int i = 0; i < BINS; i++) CENTERS[i] = V_MIN + (i + 0.5f) * BIN_W;
	}

	public final ParamSet params = new ParamSet();
	private final Dense l1;
	private final Dense l2;
	private final ResBlock block;
	private final Dense out;

	public SwordCritic(long seed) {
		Random rng = new Random(seed);
		float relu = (float) Math.sqrt(2.0);
		l1 = new Dense(params, "critic.l1", IN, HIDDEN, rng, relu);
		zeroGruInputWeights();
		l2 = new Dense(params, "critic.l2", HIDDEN, HIDDEN, rng, relu);
		block = new ResBlock(params, "critic.block", HIDDEN, HIDDEN, rng);
		out = new Dense(params, "critic.hl.out", HIDDEN, BINS, rng, 0.01f);
	}

	/** Zeroes the GRU input slice of {@code critic.l1} (and its Adam moments) for exact Net2Net continuity. */
	public void zeroGruInputWeights() {
		int start = (ObsSpec.VEC + ObsSpec.PRIV) * HIDDEN;
		int end = (ObsSpec.VEC + ObsSpec.PRIV + ObsMemory.GRU_HIDDEN) * HIDDEN;
		java.util.Arrays.fill(l1.weight.w, start, end, 0f);
		java.util.Arrays.fill(l1.weight.m, start, end, 0f);
		java.util.Arrays.fill(l1.weight.v, start, end, 0f);
	}

	public final class Workspace {
		final float[] in = new float[IN];
		final float[] h1 = new float[HIDDEN];
		final float[] h2 = new float[HIDDEN];
		final float[] top = new float[HIDDEN];
		final ResBlock.Cache cache = block.newCache();
		final float[] logits = new float[BINS];
		final float[] probs = new float[BINS];
		final float[] targetProbs = new float[BINS];
		final float[] dLogits = new float[BINS];
		final float[] dH1 = new float[HIDDEN];
		final float[] dH2 = new float[HIDDEN];
		float lastValue;
		public final float[][] grads = params.newGrads();
	}

	public Workspace newWorkspace() {
		return new Workspace();
	}

	public float forward(Workspace ws, float[] vec, float[] priv, float[] gruHidden, float[] kitCtx, float[] terrain) {
		int o = 0;
		System.arraycopy(vec, 0, ws.in, o, ObsSpec.VEC); o += ObsSpec.VEC;
		System.arraycopy(priv, 0, ws.in, o, ObsSpec.PRIV); o += ObsSpec.PRIV;
		System.arraycopy(gruHidden, 0, ws.in, o, ObsMemory.GRU_HIDDEN); o += ObsMemory.GRU_HIDDEN;
		if (kitCtx != null) System.arraycopy(kitCtx, 0, ws.in, o, SlotEncoder.KIT_DIM);
		else java.util.Arrays.fill(ws.in, o, o + SlotEncoder.KIT_DIM, 0f);
		o += SlotEncoder.KIT_DIM;
		if (terrain != null) System.arraycopy(terrain, 0, ws.in, o, ObsSpec.TERRAIN_SIZE);
		else java.util.Arrays.fill(ws.in, o, o + ObsSpec.TERRAIN_SIZE, 0f);
		l1.forward(ws.in, 0, ws.h1, 0);
		relu(ws.h1);
		l2.forward(ws.h1, 0, ws.h2, 0);
		relu(ws.h2);
		System.arraycopy(ws.h2, 0, ws.top, 0, HIDDEN);
		block.forward(ws.top, 0, ws.cache);
		out.forward(ws.top, 0, ws.logits, 0);
		float max = ws.logits[0];
		for (int i = 1; i < BINS; i++) if (ws.logits[i] > max) max = ws.logits[i];
		float sum = 0f;
		for (int i = 0; i < BINS; i++) {
			float e = (float) Math.exp(ws.logits[i] - max);
			ws.probs[i] = e;
			sum += e;
		}
		float inv = 1f / sum, expVal = 0f;
		for (int i = 0; i < BINS; i++) {
			ws.probs[i] *= inv;
			expVal += ws.probs[i] * CENTERS[i];
		}
		ws.lastValue = expVal;
		return expVal;
	}

	/** Exact HL-Gauss cross-entropy backward w.r.t. categorical logits; returns the HL-Gauss CE loss. */
	public float backwardHlGauss(Workspace ws, float targetReturn, float weight) {
		hlGaussTarget(targetReturn, ws.targetProbs);
		float ce = 0f;
		for (int i = 0; i < BINS; i++) {
			float q = ws.targetProbs[i], p = ws.probs[i];
			if (q > 1e-12f) ce -= q * (float) Math.log(Math.max(p, 1e-12f));
			ws.dLogits[i] = weight * (p - q);
		}
		backwardLogits(ws);
		return ce;
	}

	/** Backpropagates scalar gradient {@code dValue} through expected value {@code sum_k p_k * c_k} (unit tests). */
	public void backward(Workspace ws, float dValue) {
		for (int i = 0; i < BINS; i++) {
			ws.dLogits[i] = dValue * ws.probs[i] * (CENTERS[i] - ws.lastValue);
		}
		backwardLogits(ws);
	}

	private void backwardLogits(Workspace ws) {
		out.backward(ws.top, 0, ws.dLogits, 0, ws.dH2, 0, ws.grads);
		block.backward(ws.dH2, 0, ws.cache, ws.grads);
		gate(ws.dH2, ws.h2);
		l2.backward(ws.h1, 0, ws.dH2, 0, ws.dH1, 0, ws.grads);
		gate(ws.dH1, ws.h1);
		l1.backward(ws.in, 0, ws.dH1, 0, null, 0, ws.grads);
	}

	/** Computes exact normalized HL-Gauss categorical target distribution over {@link #BINS} bins. */
	public static void hlGaussTarget(float y, float[] out) {
		float yc = Math.max(V_MIN, Math.min(V_MAX, y));
		float invS = 1f / SIGMA;
		float prev = normalCdf((EDGES[0] - yc) * invS);
		float sum = 0f;
		for (int i = 0; i < BINS; i++) {
			float cur = normalCdf((EDGES[i + 1] - yc) * invS);
			float p = Math.max(0f, cur - prev);
			out[i] = p;
			sum += p;
			prev = cur;
		}
		if (sum > 1e-12f) {
			float inv = 1f / sum;
			for (int i = 0; i < BINS; i++) out[i] *= inv;
		} else {
			int idx = Math.max(0, Math.min(BINS - 1, (int) ((yc - V_MIN) / BIN_W)));
			java.util.Arrays.fill(out, 0f);
			out[idx] = 1f;
		}
	}

	private static float normalCdf(float z) {
		return 0.5f * (1f + erf(z * INV_SQRT2));
	}

	/** Abramowitz & Stegun 7.1.26 erf approximation (max error < 1.5e-7). */
	private static float erf(float x) {
		float sign = x < 0f ? -1f : 1f;
		double ax = Math.abs((double) x);
		double t = 1.0 / (1.0 + 0.3275911 * ax);
		double poly = t * (0.254829592 + t * (-0.284496736 + t * (1.421413741 + t * (-1.453152027 + t * 1.061405429))));
		double y = 1.0 - poly * Math.exp(-ax * ax);
		return (float) (sign * y);
	}

	private static void relu(float[] a) {
		for (int i = 0; i < a.length; i++) if (a[i] < 0f) a[i] = 0f;
	}

	private static void gate(float[] grad, float[] act) {
		for (int i = 0; i < grad.length; i++) if (act[i] <= 0f) grad[i] = 0f;
	}
}
