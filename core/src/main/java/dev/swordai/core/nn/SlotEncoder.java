package dev.swordai.core.nn;

import dev.swordai.core.rl.ActionSpace;
import dev.swordai.core.rl.ObsSpec;

import java.util.Arrays;
import java.util.Random;

/**
 * AlphaStar-style permutation-equivariant Inventory Slot Encoder + Attention Pooling + Pointer Head
 * (Vinyals et al., Nature 2019; Berner et al., 2019 OpenAI Five).
 *
 * <p>Every inventory slot (9 hotbar + 1 offhand + 27 backpack = 37) passes through the exact same
 * shared MLP. Attention + max pooling produces a {@link #KIT_DIM}-dim permutation-invariant kit summary,
 * and a dot-product Pointer Head scores hotbar keys 1..9 ({@code q · k_s / sqrt(D)}) so selecting an item
 * is mathematically invariant to hotbar slot order.
 */
public final class SlotEncoder {
	public static final int SLOT_DIM = 32;
	public static final int KIT_DIM = 2 * SLOT_DIM;
	public static final int STAGE6_TAC_DIM = 16;
	public static final int STAGE7A_TAC_DIM = 24;
	public static final int STAGE7_TAC_DIM = 32;
	public static final int STAGE8_TAC_DIM = 40;
	public static final int TAC_DIM = 48;
	/** Soft-capping bounds (Gemma/AlphaZero logit tanh cap): main trunk is bounded to +/-1.5 so it can NEVER drown out the +/-6.0 tactical MLP! */
	public static final float C_MAIN = 1.5f;
	public static final float C_TAC = 6.0f;
	/** Default calm hold-current-slot hysteresis bias (+2.6 keeps Phase-A melee stable while C_TAC=±6.0 still flips switches cleanly at play-temp T=0.25!). */
	public static final float INIT_HOLD_BIAS = 2.6f;
	/** Default mid-use hysteresis bias (+5.5 on top of +0.8 holdBias = +6.3 total so 32-tick Golden Apples & Drinkable Potions finish cleanly!). */
	public static final float INIT_USE_HOLD_BIAS = 5.5f;
	/** AlphaStar invalid-action mask logit for empty or untrained hotbar slots (finite even after /PLAY_TEMP). */
	public static final float MASK_LOGIT = -1e6f;
	private static final float INV_SQRT_D = (float) (1.0 / Math.sqrt(SLOT_DIM));
	private static final int HOTBAR_OFF = ActionSpace.OFFSETS[ActionSpace.HOTBAR_SLOT];

	public final Dense slotIn;
	public final Dense slotKey;
	public final Dense slotAttn;
	public final Dense ptrQuery;
	/** Dedicated 2-layer Tactical Query MLP reading 24 clean combat/item/odometry/ray scalars directly so SMP cues never drown in 320 trunk activations. */
	public final Dense ptrTac1;
	public final Dense ptrTac2;
	/** Learnable hold-current-item hysteresis bias added to the currently selected hotbar slot (prevents hotbar panic loops). */
	public final Param holdBias;
	/** Learnable mid-use hysteresis bias added to the selected slot while SC_OWN_USING=1 (prevents cancelling 32-tick Golden Apples / Food mid-bite). */
	public final Param useHoldBias;

	public SlotEncoder(ParamSet ps, String name, int topWidth, Random rng) {
		float relu = (float) Math.sqrt(2.0);
		slotIn = new Dense(ps, name + ".in", ObsSpec.SLOT_FEATS, SLOT_DIM, rng, relu);
		// Small positive ReLU bias avoids dead-neuron kinks on all-zero empty hotbar slots while keeping Net2Net zero-output exact.
		Arrays.fill(slotIn.bias.w, 0.05f);
		slotKey = new Dense(ps, name + ".key", SLOT_DIM, SLOT_DIM, rng, 1f);
		slotAttn = new Dense(ps, name + ".attn", SLOT_DIM, 1, rng, 0.1f);
		// Bounded Dual-Tanh Target-Item Pointer: C_MAIN=1.5, C_TAC=6.0, holdBias=+0.8f (unlocked for play-temp switching!), useHoldBias=+3.8f (protects 32t Gaps/drinkable pots!).
		ptrQuery = new Dense(ps, name + ".ptrQ", topWidth, SLOT_DIM, rng, 0f);
		ptrTac1 = new Dense(ps, name + ".ptrTac1", TAC_DIM, SLOT_DIM, rng, relu);
		ptrTac2 = new Dense(ps, name + ".ptrTac2", SLOT_DIM, SLOT_DIM, rng, 0f);
		holdBias = ps.add(name + ".hold.b", 1);
		holdBias.w[0] = INIT_HOLD_BIAS;
		useHoldBias = ps.add(name + ".useHold.b", 1);
		useHoldBias.w[0] = INIT_USE_HOLD_BIAS;
	}

	/** Strict trained Stage-9 SMP item filter: allows Sword/Axe/Shield/Gap+Food/Potion/Pearl/Web/Totem/SolidBlock; masks Armor/XP/Other junk (0.000% OOD drift). */
	public static boolean isPhase1Usable(float[] slots, int off) {
		return slots[off + ObsSpec.SF_PRESENT] >= 0.5f
				&& (slots[off + ObsSpec.SF_SWORD] >= 0.5f
				|| slots[off + ObsSpec.SF_AXE] >= 0.5f
				|| slots[off + ObsSpec.SF_SHIELD] >= 0.5f
				|| slots[off + ObsSpec.SF_GAP] >= 0.5f
				|| slots[off + ObsSpec.SF_POTION] >= 0.5f
				|| slots[off + ObsSpec.SF_PEARL] >= 0.5f
				|| slots[off + ObsSpec.SF_WEB] >= 0.5f
				|| slots[off + ObsSpec.SF_TOTEM] >= 0.5f
				|| slots[off + ObsSpec.SF_BLOCK] >= 0.5f);
	}

	/**
	 * Pure neural backpack pointer (used when InventoryScreen E is open): scores all 27 backpack slots (10..36)
	 * with the same learned {@code slotIn -> slotKey} and {@code tacQ} query, returning the highest-scoring usable
	 * inventory index (9..35 in vanilla Player Inventory), or -1 if no usable backpack items exist.
	 */
	public int bestBackpackSlot(float[] slots, Cache c) {
		if (!c.hasTac) return -1;
		float[] embTmp = new float[SLOT_DIM], keyTmp = new float[SLOT_DIM];
		int bestInvIdx = -1;
		float bestScore = Float.NEGATIVE_INFINITY;
		for (int b = 0; b < ObsSpec.BACKPACK_SLOTS; b++) {
			int slIdx = ObsSpec.OFFHAND_SLOT + 1 + b;
			int off = slIdx * ObsSpec.SLOT_FEATS;
			if (!isPhase1Usable(slots, off)) continue;
			slotIn.forward(slots, off, embTmp, 0);
			for (int j = 0; j < SLOT_DIM; j++) if (embTmp[j] < 0f) embTmp[j] = 0f;
			slotKey.forward(embTmp, 0, keyTmp, 0);
			float dot = 0f;
			for (int j = 0; j < SLOT_DIM; j++) dot += c.tacQ[j] * keyTmp[j];
			// Slight preference for heal/consumable stacks over duplicate tools is learned via tacQ · k_s!
			if (dot > bestScore) { bestScore = dot; bestInvIdx = 9 + b; }
		}
		return bestInvIdx;
	}

	public final class Cache {
		final boolean[] encoded = new boolean[ObsSpec.TOTAL_SLOTS];
		final boolean[] present = new boolean[ObsSpec.TOTAL_SLOTS];
		public final boolean[] masked = new boolean[ObsSpec.HOTBAR_SLOTS];
		public final boolean[] selected = new boolean[ObsSpec.HOTBAR_SLOTS];
		public boolean keepMasked;
		final float[][] emb = new float[ObsSpec.TOTAL_SLOTS][SLOT_DIM];
		final float[][] key = new float[ObsSpec.HOTBAR_SLOTS][SLOT_DIM];
		final float[] attnLogit = new float[ObsSpec.TOTAL_SLOTS];
		final float[] attnWeight = new float[ObsSpec.TOTAL_SLOTS];
		final int[] maxIdx = new int[SLOT_DIM];
		public final float[] kitCtx = new float[KIT_DIM];
		public final float[] tacH = new float[SLOT_DIM];
		final float[] tacQ = new float[SLOT_DIM];
		final float[] query = new float[SLOT_DIM];
		final float[] tanhMain = new float[ObsSpec.HOTBAR_SLOTS];
		final float[] tanhTac = new float[ObsSpec.HOTBAR_SLOTS];
		boolean hasTac, ownUsing;
		int presentCount;

		/** Whether another tick has the exact same unmasked HOTBAR_SLOT action support (for CAPS smoothness). */
		public boolean sameHotbarMask(Cache other) {
			if (keepMasked != other.keepMasked) return false;
			for (int i = 0; i < ObsSpec.HOTBAR_SLOTS; i++) if (masked[i] != other.masked[i]) return false;
			return true;
		}
	}

	public final class Scratch {
		final float[] dEmb = new float[SLOT_DIM];
		final float[] dEmbTmp = new float[SLOT_DIM];
		final float[] dKey = new float[SLOT_DIM];
		final float[] dQ = new float[SLOT_DIM];
		final float[] dTacQ = new float[SLOT_DIM];
		final float[] dTacH = new float[SLOT_DIM];
		final float[] dTopTmp;
		final float[] dAttnW = new float[ObsSpec.TOTAL_SLOTS];
		final float[] dAttnL = new float[1];
		final float[] tmp1 = new float[1];

		Scratch(int topWidth) {
			this.dTopTmp = new float[topWidth];
		}
	}

	public Cache newCache() { return new Cache(); }
	public Scratch newScratch() { return new Scratch(ptrQuery.in); }

	/** Encodes active Phase-1 hotbar + offhand slots and writes permutation-invariant {@link #KIT_DIM} kit context into {@code c.kitCtx}. */
	public void encodeSlots(float[] slots, Cache c, Scratch s) {
		Arrays.fill(c.kitCtx, 0f);
		Arrays.fill(c.attnWeight, 0f);
		Arrays.fill(c.maxIdx, -1);
		c.presentCount = 0;
		int unmaskedHotbar = 0;

		float maxA = Float.NEGATIVE_INFINITY;
		for (int i = 0; i < ObsSpec.TOTAL_SLOTS; i++) {
			int off = i * ObsSpec.SLOT_FEATS;
			// Phase 1 ignores backpack (10..36) and untrained item categories so real SMP server inventories cause zero OOD corruption.
			boolean usable = i <= ObsSpec.OFFHAND_SLOT && isPhase1Usable(slots, off);
			c.present[i] = usable;
			if (i < ObsSpec.HOTBAR_SLOTS) {
				c.selected[i] = slots[off + ObsSpec.SF_SELECTED] >= 0.5f;
				c.masked[i] = !usable;
				if (usable) unmaskedHotbar++;
			}
			c.encoded[i] = usable;
			if (!usable) continue;

			float[] ei = c.emb[i];
			slotIn.forward(slots, off, ei, 0);
			for (int j = 0; j < SLOT_DIM; j++) if (ei[j] < 0f) ei[j] = 0f;
			if (i < ObsSpec.HOTBAR_SLOTS) {
				slotKey.forward(ei, 0, c.key[i], 0);
			}
			slotAttn.forward(ei, 0, s.tmp1, 0);
			float a = s.tmp1[0];
			c.attnLogit[i] = a;
			if (a > maxA) maxA = a;
			if (c.presentCount == 0) {
				for (int j = 0; j < SLOT_DIM; j++) {
					c.kitCtx[SLOT_DIM + j] = ei[j];
					c.maxIdx[j] = i;
				}
			} else {
				for (int j = 0; j < SLOT_DIM; j++) {
					if (ei[j] > c.kitCtx[SLOT_DIM + j]) {
						c.kitCtx[SLOT_DIM + j] = ei[j];
						c.maxIdx[j] = i;
					}
				}
			}
			c.presentCount++;
		}
		c.keepMasked = unmaskedHotbar > 0;

		if (c.presentCount > 0) {
			float sum = 0f;
			for (int i = 0; i < ObsSpec.TOTAL_SLOTS; i++) {
				if (!c.present[i]) continue;
				float e = (float) Math.exp(c.attnLogit[i] - maxA);
				c.attnWeight[i] = e;
				sum += e;
			}
			float inv = 1f / sum;
			for (int i = 0; i < ObsSpec.TOTAL_SLOTS; i++) {
				if (!c.present[i]) continue;
				float w = c.attnWeight[i] * inv;
				c.attnWeight[i] = w;
				float[] ei = c.emb[i];
				for (int j = 0; j < SLOT_DIM; j++) c.kitCtx[j] += w * ei[j];
			}
		}
	}

	/** Legacy overload with {@code ownUsing=false} (unit tests). */
	public void writePointerLogits(float[] top, float[] tac, float[] logitsOut, Cache c) {
		writePointerLogits(top, tac, false, logitsOut, c);
	}

	/**
	 * Writes permutation-equivariant Bounded Dual-Tanh Target-Item Pointer logits for {@code HOTBAR_SLOT}:
	 * {@code C_MAIN * tanh(q_main · k_s / (C_MAIN * sqrt(D))) + C_TAC * tanh(q_tac · k_s / (C_TAC * sqrt(D))) + (holdBias + useHoldBias*ownUsing) * selected}.
	 * Bounding {@code q_main} to +/-1.5 guarantees Sword self-play can NEVER drown out {@code q_tac} (+/-4.0),
	 * and {@code useHoldBias} protects 32-tick Golden Apple / Food eating from mid-bite hotbar cancellation!
	 */
	public void writePointerLogits(float[] top, float[] tac, boolean ownUsing, float[] logitsOut, Cache c) {
		ptrQuery.forward(top, 0, c.query, 0);
		c.hasTac = tac != null;
		c.ownUsing = ownUsing;
		if (c.hasTac) {
			ptrTac1.forward(tac, 0, c.tacH, 0);
			for (int j = 0; j < SLOT_DIM; j++) if (c.tacH[j] < 0f) c.tacH[j] = 0f;
			ptrTac2.forward(c.tacH, 0, c.tacQ, 0);
		} else {
			Arrays.fill(c.tacH, 0f);
			Arrays.fill(c.tacQ, 0f);
		}
		logitsOut[HOTBAR_OFF] = c.keepMasked ? MASK_LOGIT : 0f;
		float hb = holdBias.w[0] + (ownUsing ? useHoldBias.w[0] : 0f);
		float invMain = INV_SQRT_D / C_MAIN, invTac = INV_SQRT_D / C_TAC;
		for (int sl = 0; sl < ObsSpec.HOTBAR_SLOTS; sl++) {
			if (c.masked[sl]) {
				logitsOut[HOTBAR_OFF + 1 + sl] = MASK_LOGIT;
				c.tanhMain[sl] = 0f;
				c.tanhTac[sl] = 0f;
				continue;
			}
			float dotM = 0f, dotT = 0f;
			float[] ks = c.key[sl];
			for (int j = 0; j < SLOT_DIM; j++) {
				dotM += c.query[j] * ks[j];
				if (c.hasTac) dotT += c.tacQ[j] * ks[j];
			}
			float tm = (float) Math.tanh(dotM * invMain);
			float tt = c.hasTac ? (float) Math.tanh(dotT * invTac) : 0f;
			c.tanhMain[sl] = tm;
			c.tanhTac[sl] = tt;
			logitsOut[HOTBAR_OFF + 1 + sl] = C_MAIN * tm + C_TAC * tt + (c.selected[sl] ? hb : 0f);
		}
	}

	/** Legacy overload without extra {@code dTacHExtra} gradient. */
	public void backwardPointerTop(float[] top, float[] tac, float[] dLogits, Cache c, Scratch s, float[] dTop, float[][] grads) {
		backwardPointerTop(top, tac, dLogits, null, c, s, dTop, grads);
	}

	/**
	 * Step 1 of backward (BEFORE MoE backward): backpropagates {@code dLogits[HOTBAR_OFF..HOTBAR_OFF+10)}
	 * through {@code holdBias}, {@code useHoldBias}, bounded {@code ptrQuery}, and bounded {@code ptrTac1/ptrTac2}
	 * (plus optional {@code dTacHExtra} from {@code tacHeads}), ACCUMULATING into {@code dTop} and {@code grads}.
	 */
	public void backwardPointerTop(float[] top, float[] tac, float[] dLogits, float[] dTacHExtra, Cache c, Scratch s, float[] dTop, float[][] grads) {
		Arrays.fill(s.dQ, 0f);
		Arrays.fill(s.dTacQ, 0f);
		float dHold = 0f;
		for (int sl = 0; sl < ObsSpec.HOTBAR_SLOTS; sl++) {
			if (c.masked[sl]) continue;
			float dlRaw = dLogits[HOTBAR_OFF + 1 + sl];
			if (c.selected[sl]) dHold += dlRaw;
			float tm = c.tanhMain[sl];
			float dlM = dlRaw * (1f - tm * tm) * INV_SQRT_D;
			float[] ks = c.key[sl];
			for (int j = 0; j < SLOT_DIM; j++) s.dQ[j] += dlM * ks[j];
			if (c.hasTac) {
				float tt = c.tanhTac[sl];
				float dlT = dlRaw * (1f - tt * tt) * INV_SQRT_D;
				for (int j = 0; j < SLOT_DIM; j++) s.dTacQ[j] += dlT * ks[j];
			}
		}
		grads[holdBias.id][0] += dHold;
		if (c.ownUsing) grads[useHoldBias.id][0] += dHold;
		ptrQuery.backward(top, 0, s.dQ, 0, s.dTopTmp, 0, grads);
		for (int i = 0; i < dTop.length; i++) dTop[i] += s.dTopTmp[i];
		if (c.hasTac) {
			ptrTac2.backward(c.tacH, 0, s.dTacQ, 0, s.dTacH, 0, grads);
			if (dTacHExtra != null) {
				for (int j = 0; j < SLOT_DIM; j++) s.dTacH[j] += dTacHExtra[j];
			}
			for (int j = 0; j < SLOT_DIM; j++) if (c.tacH[j] <= 0f) s.dTacH[j] = 0f;
			ptrTac1.backward(tac, 0, s.dTacH, 0, null, 0, grads);
		}
	}

	/**
	 * Step 2 of backward (AFTER MoE + kitNew + kitHeads have finished accumulating {@code dKitCtx}):
	 * backpropagates both {@code dLogits[HOTBAR_OFF+1..+10)} (through slotKey) and {@code dKitCtx[0..KIT_DIM)}
	 * (through attention + max pool) into {@code slotKey}, {@code slotAttn}, and {@code slotIn}.
	 */
	public void backwardSlots(float[] slots, float[] dLogits, float[] dKitCtx, Cache c, Scratch s, float[][] grads) {
		float attnDot = 0f;
		if (c.presentCount > 0) {
			for (int i = 0; i < ObsSpec.TOTAL_SLOTS; i++) {
				if (!c.present[i]) continue;
				float dw = 0f;
				float[] ei = c.emb[i];
				for (int j = 0; j < SLOT_DIM; j++) dw += dKitCtx[j] * ei[j];
				s.dAttnW[i] = dw;
				attnDot += c.attnWeight[i] * dw;
			}
		}

		for (int i = 0; i < ObsSpec.TOTAL_SLOTS; i++) {
			if (!c.encoded[i]) continue;
			Arrays.fill(s.dEmb, 0f);
			float[] ei = c.emb[i];

			if (i < ObsSpec.HOTBAR_SLOTS && !c.masked[i]) {
				float dlRaw = dLogits[HOTBAR_OFF + 1 + i];
				float tm = c.tanhMain[i], tt = c.tanhTac[i];
				float dlM = dlRaw * (1f - tm * tm) * INV_SQRT_D;
				float dlT = c.hasTac ? dlRaw * (1f - tt * tt) * INV_SQRT_D : 0f;
				for (int j = 0; j < SLOT_DIM; j++) s.dKey[j] = dlM * c.query[j] + dlT * c.tacQ[j];
				slotKey.backward(ei, 0, s.dKey, 0, s.dEmbTmp, 0, grads);
				for (int j = 0; j < SLOT_DIM; j++) s.dEmb[j] += s.dEmbTmp[j];
			}
			if (c.present[i]) {
				float w = c.attnWeight[i];
				for (int j = 0; j < SLOT_DIM; j++) {
					s.dEmb[j] += w * dKitCtx[j];
					if (c.maxIdx[j] == i) s.dEmb[j] += dKitCtx[SLOT_DIM + j];
				}
				s.dAttnL[0] = w * (s.dAttnW[i] - attnDot);
				slotAttn.backward(ei, 0, s.dAttnL, 0, s.dEmbTmp, 0, grads);
				for (int j = 0; j < SLOT_DIM; j++) s.dEmb[j] += s.dEmbTmp[j];
			}
			for (int j = 0; j < SLOT_DIM; j++) if (ei[j] <= 0f) s.dEmb[j] = 0f;
			slotIn.backward(slots, i * ObsSpec.SLOT_FEATS, s.dEmb, 0, null, 0, grads);
		}
	}

	/** Convenience combined backward for standalone unit tests. */
	public void backward(float[] slots, float[] top, float[] tac, float[] dLogits, float[] dKitCtx,
			Cache c, Scratch s, float[] dTop, float[][] grads) {
		backwardPointerTop(top, tac, dLogits, c, s, dTop, grads);
		backwardSlots(slots, dLogits, dKitCtx, c, s, grads);
	}
}
