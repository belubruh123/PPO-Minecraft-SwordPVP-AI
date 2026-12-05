package dev.swordai.core.league;

import dev.swordai.core.rl.ActionSpace;
import dev.swordai.core.rl.ObsSpec;

import java.util.Arrays;

/**
 * DeepMind Kickstarting / AlphaStar fading auxiliary distillation target for {@code HOTBAR_SLOT} and {@code INVENTORY}
 * (training ONLY, exact {@code 0.0f} on Pure Sword, fading linearly {@code 0.45 -> 0.00} over updates {@code 0..450}
 * so the remaining 16+ hours are 100% pure RL + self-play; ZERO play-time rules!).
 *
 * <p>Reads ONLY human-observable {@code obs.vec} and {@code obs.slots} (including the 3-4 tick human visual reaction
 * delay already baked into {@code SC_OPP_USING}), solving the 14,500:1 rare-item class imbalance that otherwise keeps
 * on-policy PPO trapped in single-slot pointer collapse.
 */
public final class SkillKickstart {
	/** Only HOTBAR_SLOT and INVENTORY receive fading kickstart gradients; aim/movement/attack/use remain 100% pure RL. */
	public static final int DEMO_HEADS = (1 << ActionSpace.HOTBAR_SLOT) | (1 << ActionSpace.INVENTORY);

	private SkillKickstart() {}

	/** Linearly fades kickstarting coefficient from 0.45 (update 0) to exact 0.00 by update 450 (~7.5 h). */
	public static float kickWeight(long criticAdamSteps) {
		long updates = criticAdamSteps / 64L;
		if (updates >= 450L) return 0f;
		return 0.45f * (1f - updates / 450f);
	}

	/**
	 * Computes the class-balanced fading kickstart target for {@code HOTBAR_SLOT} and {@code INVENTORY} strictly from
	 * human-observable {@code vec} and {@code slots}. Writes {@code demoActionOut} and returns per-step sample weight
	 * ({@code 0.0f} if Pure Sword or no valid slot exists).
	 */
	public static float compute(boolean multiKit, float[] vec, float[] slots, int placedBlocks, int[] demoActionOut) {
		Arrays.fill(demoActionOut, 0);
		if (!multiKit || vec == null || slots == null) return 0f;

		int sword = -1, axe = -1, healPot = -1, speedPot = -1, strPot = -1, fireRes = -1;
		int gap = -1, pearl = -1, web = -1, block = -1, selected = -1;
		int hbHeals = 0, bpHeals = 0;
		boolean hasEmptyHb = false;

		for (int i = 0; i < ObsSpec.HOTBAR_SLOTS; i++) {
			int off = i * ObsSpec.SLOT_FEATS;
			if (slots[off + ObsSpec.SF_PRESENT] < 0.5f) {
				hasEmptyHb = true;
				continue;
			}
			if (slots[off + ObsSpec.SF_SELECTED] >= 0.5f) selected = i;
			if (slots[off + ObsSpec.SF_EFF_HEAL] >= 0.5f) hbHeals++;
			if (sword < 0 && slots[off + ObsSpec.SF_SWORD] >= 0.5f) sword = i;
			if (axe < 0 && slots[off + ObsSpec.SF_AXE] >= 0.5f) axe = i;
			if (slots[off + ObsSpec.SF_POTION] >= 0.5f) {
				if (healPot < 0 && slots[off + ObsSpec.SF_EFF_HEAL] >= 0.5f) healPot = i;
				else if (strPot < 0 && slots[off + ObsSpec.SF_EFF_STRENGTH] >= 0.5f) strPot = i;
				else if (speedPot < 0 && slots[off + ObsSpec.SF_EFF_SPEED] >= 0.5f) speedPot = i;
				else if (fireRes < 0 && slots[off + ObsSpec.SF_EFF_FIRE_RES] >= 0.5f) fireRes = i;
			}
			if (gap < 0 && slots[off + ObsSpec.SF_GAP] >= 0.5f && slots[off + ObsSpec.SF_EFF_HEAL] >= 0.5f) gap = i;
			if (pearl < 0 && slots[off + ObsSpec.SF_PEARL] >= 0.5f && slots[off + ObsSpec.SF_COOLDOWN] < 0.05f) pearl = i;
			if (web < 0 && slots[off + ObsSpec.SF_WEB] >= 0.5f) web = i;
			if (block < 0 && slots[off + ObsSpec.SF_BLOCK] >= 0.5f) block = i;
		}
		for (int b = 0; b < ObsSpec.BACKPACK_SLOTS; b++) {
			int off = (ObsSpec.OFFHAND_SLOT + 1 + b) * ObsSpec.SLOT_FEATS;
			if (slots[off + ObsSpec.SF_PRESENT] >= 0.5f && slots[off + ObsSpec.SF_EFF_HEAL] >= 0.5f) bpHeals++;
		}
		int ohOff = ObsSpec.OFFHAND_SLOT * ObsSpec.SLOT_FEATS;
		boolean hasOffhandShield = slots[ohOff + ObsSpec.SF_PRESENT] >= 0.5f && slots[ohOff + ObsSpec.SF_SHIELD] >= 0.5f;

		float hp = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH]; // (hp+abs)/20
		float dist = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_MEM_DIST] * 24f;
		float absorption = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_ABSORPTION];
		boolean ownUsing = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_USING] >= 0.5f;
		boolean oppUsing = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OPP_USING] >= 0.5f;
		boolean oppShieldDisabled = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OPP_SHIELD_DISABLED] >= 0.5f;
		float ownSpeed = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_SPEED];
		float ownStrength = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_STRENGTH];
		float ownFireRes = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_FIRE_RES];
		boolean ownOnFire = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OWN_ON_FIRE] >= 0.5f;
		boolean invOpen = vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_INV_OPEN] >= 0.5f;

		// 1. Retreat-first Backpack Refill (E): open when hotbar heals empty & safe; close once refilled or threatened
		if (invOpen) {
			boolean shouldClose = bpHeals == 0 || !hasEmptyHb || hbHeals >= 3 || dist < 3.5f;
			demoActionOut[ActionSpace.INVENTORY] = shouldClose ? 1 : 0;
			demoActionOut[ActionSpace.HOTBAR_SLOT] = 0; // don't supervise hotbar while InventoryScreen is open
			return 4.0f;
		}
		boolean wantOpenInv = hbHeals == 0 && bpHeals > 0 && hasEmptyHb && dist >= 4.5f;
		demoActionOut[ActionSpace.INVENTORY] = wantOpenInv ? 1 : 0;

		// 2. Protect active 32-tick eating/drinking (Gapple / Drinkable Buff) from mid-bite hotbar cancellation
		boolean holdingNonSword = selected >= 0 && selected != sword;
		if (ownUsing && holdingNonSword && !(hasOffhandShield && selected == axe)) {
			demoActionOut[ActionSpace.HOTBAR_SLOT] = 1 + selected;
			return wantOpenInv ? 4.5f : 2.0f;
		}

		int targetSlot;
		float weight;
		if (ownOnFire && ownFireRes < 0.05f && fireRes >= 0) {
			targetSlot = fireRes; weight = 4.0f;
		} else if (oppUsing && !oppShieldDisabled && dist <= 4.5f && axe >= 0) {
			targetSlot = axe; weight = 4.5f;
		} else if (hp <= 0.70f) {
			// Low HP priority: Splash Heal FIRST (over Gap/Steak!), then Pearl Escape / Web / Block / Gap!
			if (healPot >= 0) {
				targetSlot = healPot; weight = 4.5f;
			} else if (hp <= 0.52f && dist <= 6.5f && pearl >= 0) {
				targetSlot = pearl; weight = 4.5f;
			} else if (hp <= 0.65f && dist <= 3.8f && web >= 0) {
				targetSlot = web; weight = 4.0f;
			} else if (hp <= 0.68f && dist >= 3.2f && dist <= 5.2f && block >= 0 && placedBlocks < 2) {
				targetSlot = block; weight = 3.5f;
			} else if (gap >= 0) {
				targetSlot = gap; weight = 4.0f;
			} else {
				targetSlot = sword >= 0 ? sword : selected; weight = 0.5f;
			}
		} else if (dist >= 6.0f && hp >= 0.65f && ownStrength < 0.05f && strPot >= 0) {
			targetSlot = strPot; weight = 3.0f;
		} else if (dist >= 6.0f && hp >= 0.65f && ownSpeed < 0.05f && speedPot >= 0) {
			targetSlot = speedPot; weight = 3.0f;
		} else if (dist >= 8.0f && hp >= 0.65f && ownFireRes < 0.05f && fireRes >= 0) {
			targetSlot = fireRes; weight = 2.5f;
		} else if (hp >= 0.72f && dist >= 10.5f && pearl >= 0) {
			targetSlot = pearl; weight = 4.5f; // Pearl chase!
		} else if (hp >= 0.75f && dist >= 6.5f && absorption < 0.05f && gap >= 0) {
			targetSlot = gap; weight = 3.0f; // High-HP far pre-Gap when missing Absorption/Regen!
		} else {
			targetSlot = sword >= 0 ? sword : selected; weight = 0.5f; // Default: crisp neutral-melee Sword!
		}

		if (targetSlot < 0) return wantOpenInv ? 4.5f : 0f;
		demoActionOut[ActionSpace.HOTBAR_SLOT] = 1 + targetSlot;
		return wantOpenInv ? Math.max(weight, 4.5f) : weight;
	}
}
