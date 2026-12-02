package dev.swordai.core.league;

import dev.swordai.core.rl.*;

import java.util.*;

/** AlphaZero-style arena outcome search + key-moment scene pool (Sword + Stage 6/7 SMP Shield/Axe/Gap/Pot/Pearl/Web/Totem macros). */
public final class MoveSearch {
	public enum Kind {
		AFTER_PUNISH_CRIT, COMBO_START, HOLD_COMBO, COUNTER_CRIT,
		OPP_SHIELD_UP, LOW_HP_GAP, DRAW_SWORD
	}

	/** Supervised heads on Pure Sword moments (never disturbs YAW/PITCH aim). */
	public static final int SUPERVISE_HEADS = HumanImitation.HumanPolicy.STYLE_HEADS
			| (1 << ActionSpace.USE_ITEM) | (1 << ActionSpace.HOTBAR_SLOT);
	/** Surgical SMP-only heads so SMP item searches never distort 52-0 Pure Sword melee movement/aim weights. */
	public static final int SMP_ITEM_HEADS = (1 << ActionSpace.USE_ITEM) | (1 << ActionSpace.HOTBAR_SLOT);

	public enum Candidate {
		CURRENT_POLICY(-1, -1, -1, -1, -1, 0),
		SPRINT_HIT_STRAFE_L(1, 1, 1, 0, 1, 4),
		SPRINT_HIT_STRAFE_R(1, 2, 1, 0, 1, 4),
		JUMP_CRIT_FORWARD(1, 0, 0, 1, 1, 10),
		WAIT_DEFLECT(0, 0, 0, 0, 0, 4),
		S_FLY_OUT(2, 0, 0, 1, 1, 4),
		UPPERCUT_CHASE(1, 0, 1, 1, 1, 6),
		// SMP Phase 1 + Stage 7 macros (only tested when kit contains the required item; evaluated purely by arena dmg/KO outcome)
		RAISE_SHIELD(2, 0, 0, 0, 0, 12),
		AXE_BREAK_SWORD_CRIT(1, 0, 1, 0, 1, 28),
		BACK_AND_EAT_GAP(2, 0, 0, 1, 0, 52),
		SPLASH_HEAL_POT(2, 0, 0, 0, 0, 12),
		PEARL_ESCAPE_REHEAL(1, 0, 1, 1, 0, 60),
		WEB_TRAP_AND_HEAL(2, 0, 0, 1, 0, 56),
		RE_TOTEM_OFFHAND(2, 0, 0, 0, 0, 10);

		public final int forward, strafe, sprint, jump, attack, macroTicks;
		Candidate(int f, int st, int sp, int j, int a, int mt) {
			forward = f; strafe = st; sprint = sp; jump = j; attack = a; macroTicks = mt;
		}

		public boolean isSmpMacro() {
			return this == RAISE_SHIELD || this == AXE_BREAK_SWORD_CRIT || this == BACK_AND_EAT_GAP
					|| this == SPLASH_HEAL_POT || this == PEARL_ESCAPE_REHEAL || this == WEB_TRAP_AND_HEAL || this == RE_TOTEM_OFFHAND;
		}

		/** Legacy sword-only helper (no item slots). */
		public void apply(int[] action, int tick, boolean canHit, boolean falling) {
			apply(action, tick, canHit, canHit, falling, -1, -1, -1, -1, -1, -1, -1, -1,
					false, false, false, false, true, false, false, false, false, 0f, -1, 1f);
		}

		/** Stage 6 overload (no Pearl/Web/Totem). */
		public void apply(int[] action, int tick, boolean canHit, boolean inReachAimed, boolean falling,
				int curSlot, int swordSlot, int axeSlot, int gapSlot, int healPotSlot, boolean hasShield, boolean oppShieldUp,
				boolean seenOppUsing, boolean facingEnemy, boolean gapDone, boolean potDone, float myPitchDeg, int awayYawBin) {
			apply(action, tick, canHit, inReachAimed, falling, curSlot, swordSlot, axeSlot, gapSlot, healPotSlot,
					-1, -1, -1, hasShield, false, oppShieldUp, seenOppUsing, facingEnemy, gapDone, potDone, false, false, myPitchDeg, awayYawBin, 1f);
		}

		/** Helper returning Target-Item Pointer action (1..9 = desired item slot; 0 only when no trained slot known). */
		private static int ptr(int targetSlot, int fallbackSlot) {
			int s = targetSlot >= 0 ? targetSlot : fallbackSlot;
			return s >= 0 && s < ObsSpec.HOTBAR_SLOTS ? (s + 1) : 0;
		}

		/**
		 * Applies macro on movement/item heads (leaves aim untouched except escape-turn during BACK_AND_EAT_GAP/PEARL_ESCAPE,
		 * pitch-down during SPLASH_HEAL_POT/WEB_TRAP, and pitch-up arc during PEARL_ESCAPE). Emits Target-Item Pointer slot IDs (1..9) on every tick!
		 */
		public void apply(int[] action, int tick, boolean canHit, boolean inReachAimed, boolean falling,
				int curSlot, int swordSlot, int axeSlot, int gapSlot, int healPotSlot,
				int pearlSlot, int webSlot, int totemSlot,
				boolean hasShield, boolean hasOffhandTotem, boolean oppShieldUp,
				boolean seenOppUsing, boolean facingEnemy, boolean gapDone, boolean potDone,
				boolean pearlDone, boolean webDone, float myPitchDeg, int awayYawBin, float rayAhead) {
			if (forward < 0) return;
			action[ActionSpace.USE_ITEM] = 0;
			action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
			action[ActionSpace.OFFHAND_SWAP] = 0;
			action[ActionSpace.INVENTORY] = 0;

			if (this == RE_TOTEM_OFFHAND) {
				action[ActionSpace.FORWARD] = 2;
				action[ActionSpace.STRAFE] = 0;
				action[ActionSpace.SPRINT] = 0;
				action[ActionSpace.JUMP] = 0;
				action[ActionSpace.ATTACK] = 0;
				if (!hasOffhandTotem && totemSlot >= 0) {
					if (curSlot != totemSlot) {
						action[ActionSpace.HOTBAR_SLOT] = totemSlot + 1;
					} else {
						action[ActionSpace.HOTBAR_SLOT] = totemSlot + 1;
						action[ActionSpace.OFFHAND_SWAP] = 1;
					}
				} else {
					action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
				}
				return;
			}
			if (this == PEARL_ESCAPE_REHEAL) {
				if (!pearlDone && pearlSlot >= 0) {
					action[ActionSpace.HOTBAR_SLOT] = pearlSlot + 1;
					if (awayYawBin >= 0) action[ActionSpace.YAW] = awayYawBin;
					// Pitch cleanly to -20 deg for a long open-air escape arc; throw ONLY when facing away & clear ahead (>= 8 blocks)!
					action[ActionSpace.PITCH] = InverseDynamics.nearestBin(-20f - myPitchDeg, ActionSpace.PITCH_BINS);
					action[ActionSpace.FORWARD] = facingEnemy ? 2 : 1;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = facingEnemy ? 0 : 1;
					action[ActionSpace.JUMP] = 0;
					action[ActionSpace.ATTACK] = 0;
					boolean clearEscape = !facingEnemy && rayAhead >= 0.25f && myPitchDeg <= -8f && myPitchDeg >= -40f;
					action[ActionSpace.USE_ITEM] = (curSlot == pearlSlot && clearEscape) ? 1 : 0;
					return;
				}
				// After pearling away -> eat Golden Apple (or Splash Heal Pot if no gap), then draw Sword!
				if (!gapDone && gapSlot >= 0) {
					action[ActionSpace.HOTBAR_SLOT] = gapSlot + 1;
					action[ActionSpace.FORWARD] = facingEnemy ? 2 : 1;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = 0;
					action[ActionSpace.JUMP] = 0;
					action[ActionSpace.ATTACK] = 0;
					action[ActionSpace.USE_ITEM] = (curSlot == gapSlot) ? 1 : 0;
					return;
				}
				action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
				action[ActionSpace.FORWARD] = 1;
				action[ActionSpace.SPRINT] = 1;
				action[ActionSpace.ATTACK] = (swordSlot < 0 || curSlot == swordSlot) && canHit ? 1 : 0;
				return;
			}
			if (this == WEB_TRAP_AND_HEAL) {
				if (!webDone && webSlot >= 0 && tick < 10) {
					// Look down toward enemy's feet (~42 deg), select Cobweb, place it!
					action[ActionSpace.HOTBAR_SLOT] = webSlot + 1;
					action[ActionSpace.PITCH] = InverseDynamics.nearestBin(42f - myPitchDeg, ActionSpace.PITCH_BINS);
					action[ActionSpace.FORWARD] = 2;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = 0;
					action[ActionSpace.JUMP] = 0;
					action[ActionSpace.ATTACK] = 0;
					action[ActionSpace.USE_ITEM] = (curSlot == webSlot && myPitchDeg >= 25f) ? 1 : 0;
					return;
				}
				// Web placed -> sprint-jump back/away then eat Gap!
				if (!gapDone && gapSlot >= 0) {
					action[ActionSpace.HOTBAR_SLOT] = gapSlot + 1;
					if (tick < 16 && awayYawBin >= 0) {
						action[ActionSpace.YAW] = awayYawBin;
						action[ActionSpace.PITCH] = InverseDynamics.nearestBin(-myPitchDeg, ActionSpace.PITCH_BINS);
						action[ActionSpace.FORWARD] = 1;
						action[ActionSpace.SPRINT] = 1;
						action[ActionSpace.JUMP] = (tick % 3 == 0) ? 1 : 0;
						action[ActionSpace.ATTACK] = 0;
					} else {
						action[ActionSpace.FORWARD] = facingEnemy ? 2 : 1;
						action[ActionSpace.SPRINT] = 0;
						action[ActionSpace.JUMP] = 0;
						action[ActionSpace.ATTACK] = 0;
						action[ActionSpace.USE_ITEM] = (curSlot == gapSlot) ? 1 : 0;
					}
					return;
				}
				action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
				action[ActionSpace.FORWARD] = 1;
				action[ActionSpace.SPRINT] = 1;
				action[ActionSpace.ATTACK] = (swordSlot < 0 || curSlot == swordSlot) && canHit ? 1 : 0;
				return;
			}

			if (this == RAISE_SHIELD) {
				action[ActionSpace.FORWARD] = tick < 2 ? 2 : 0;
				action[ActionSpace.STRAFE] = 0;
				action[ActionSpace.SPRINT] = 0;
				action[ActionSpace.JUMP] = 0;
				action[ActionSpace.ATTACK] = 0;
				action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
				action[ActionSpace.USE_ITEM] = hasShield ? 1 : 0;
				return;
			}
			if (this == AXE_BREAK_SWORD_CRIT) {
				action[ActionSpace.FORWARD] = 1;
				action[ActionSpace.STRAFE] = 0;
				action[ActionSpace.SPRINT] = 1;
				action[ActionSpace.JUMP] = 0;
				if ((seenOppUsing || oppShieldUp) && axeSlot >= 0) {
					if (curSlot != axeSlot) {
						// Switch to Axe once actor observation sees SC_OPP_USING=1 (human reaction delay consistent!).
						action[ActionSpace.HOTBAR_SLOT] = (seenOppUsing || tick >= 4) ? (axeSlot + 1) : ptr(curSlot, swordSlot);
						action[ActionSpace.ATTACK] = 0;
					} else {
						// Stay locked on Axe and disable raised shield on ANY axe hit (no 0.90 charge wait needed!).
						action[ActionSpace.HOTBAR_SLOT] = axeSlot + 1;
						action[ActionSpace.ATTACK] = (oppShieldUp && inReachAimed) ? 1 : 0;
					}
				} else {
					action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
					action[ActionSpace.ATTACK] = (swordSlot < 0 || curSlot == swordSlot) && canHit ? 1 : 0;
				}
				return;
			}
			if (this == BACK_AND_EAT_GAP) {
				if (gapDone || gapSlot < 0) {
					// Golden Apple finished -> draw Sword immediately and re-engage!
					action[ActionSpace.FORWARD] = 1;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = 1;
					action[ActionSpace.JUMP] = 0;
					action[ActionSpace.USE_ITEM] = 0;
					action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
					action[ActionSpace.ATTACK] = (swordSlot < 0 || curSlot == swordSlot) && canHit ? 1 : 0;
					return;
				}
				action[ActionSpace.HOTBAR_SLOT] = gapSlot + 1;
				if (tick < 12 && awayYawBin >= 0) {
					// Sprint-jump 180 deg away first to create safe Golden Apple eating distance.
					action[ActionSpace.YAW] = awayYawBin;
					action[ActionSpace.FORWARD] = 1;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = 1;
					action[ActionSpace.JUMP] = (tick % 3 == 0) ? 1 : 0;
					action[ActionSpace.ATTACK] = 0;
				} else {
					// Always move AWAY from opponent while eating (S if facing them, W if facing away!).
					action[ActionSpace.FORWARD] = facingEnemy ? 2 : 1;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = 0;
					action[ActionSpace.JUMP] = 0;
					action[ActionSpace.ATTACK] = 0;
					action[ActionSpace.USE_ITEM] = (curSlot == gapSlot) ? 1 : 0;
				}
				return;
			}
			if (this == SPLASH_HEAL_POT) {
				if (potDone || healPotSlot < 0) {
					// Splash potion thrown -> draw Sword and snap pitch back up to horizon!
					action[ActionSpace.HOTBAR_SLOT] = ptr(swordSlot, curSlot);
					if (myPitchDeg > 25f) action[ActionSpace.PITCH] = 0; // -18 deg/tick back up
					action[ActionSpace.FORWARD] = 1;
					action[ActionSpace.STRAFE] = 0;
					action[ActionSpace.SPRINT] = 1;
					action[ActionSpace.JUMP] = 0;
					action[ActionSpace.USE_ITEM] = 0;
					action[ActionSpace.ATTACK] = (swordSlot < 0 || curSlot == swordSlot) && canHit ? 1 : 0;
					return;
				}
				// Select Heal Pot, look straight down (+18 deg/tick), and throw directly at own feet once pitch >= 68 deg!
				action[ActionSpace.HOTBAR_SLOT] = healPotSlot + 1;
				action[ActionSpace.PITCH] = ActionSpace.PITCH_BINS.length - 1; // +18 deg/tick straight down
				action[ActionSpace.FORWARD] = 2;
				action[ActionSpace.STRAFE] = 0;
				action[ActionSpace.SPRINT] = 0;
				action[ActionSpace.JUMP] = 0;
				action[ActionSpace.ATTACK] = 0;
				action[ActionSpace.USE_ITEM] = (curSlot == healPotSlot && myPitchDeg >= 68f) ? 1 : 0;
				return;
			}

			// If spawned/stuck holding a non-weapon (Gap/Pot/Empty) during a melee macro, draw Sword on tick 0 cleanly.
			if (tick == 0 && swordSlot >= 0 && curSlot >= 0 && curSlot != swordSlot && curSlot != axeSlot) {
				action[ActionSpace.HOTBAR_SLOT] = swordSlot + 1;
				action[ActionSpace.FORWARD] = forward;
				action[ActionSpace.STRAFE] = strafe;
				action[ActionSpace.SPRINT] = sprint;
				action[ActionSpace.JUMP] = 0;
				action[ActionSpace.ATTACK] = 0;
				return;
			}
			action[ActionSpace.FORWARD] = (this == JUMP_CRIT_FORWARD && tick >= 1) ? 0 : forward;
			action[ActionSpace.STRAFE] = strafe;
			action[ActionSpace.SPRINT] = sprint;
			action[ActionSpace.JUMP] = (jump == 1 && tick == 0) ? 1 : 0;
			action[ActionSpace.ATTACK] = (this == JUMP_CRIT_FORWARD ? (falling && canHit) : (attack == 1 && canHit)) ? 1 : 0;
		}
	}

	public static final int MACRO_TICKS = 4, ROLLOUT_TICKS = 32, SHIELD_ROLLOUT_TICKS = 56, GAP_ROLLOUT_TICKS = 68, REPEATS = 3, MAX_KEYFRAMES = 5;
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
		private final Candidate[] cands;
		private final double[] scoreSum;
		private final int[] trials;
		private final int[] kfCount;
		private final byte[][][] kfPeri, kfFovea, kfAct;
		private final float[][][] kfVec, kfSlots, kfTerrain, kfHist, kfSeen, kfHPrev;
		private final int[][] kfMask;
		private int ci, ri;

		SearchJob(Moment m, int lag, SwordNet opponent) {
			this.moment = m; this.lag = lag; this.opponent = opponent;
			this.cands = candidatesFor(m);
			int nc = cands.length;
			this.scoreSum = new double[nc];
			this.trials = new int[nc];
			this.kfCount = new int[nc];
			this.kfPeri = new byte[nc][MAX_KEYFRAMES][];
			this.kfFovea = new byte[nc][MAX_KEYFRAMES][];
			this.kfVec = new float[nc][MAX_KEYFRAMES][];
			this.kfSlots = new float[nc][MAX_KEYFRAMES][];
			this.kfTerrain = new float[nc][MAX_KEYFRAMES][];
			this.kfHist = new float[nc][MAX_KEYFRAMES][];
			this.kfSeen = new float[nc][MAX_KEYFRAMES][];
			this.kfHPrev = new float[nc][MAX_KEYFRAMES][];
			this.kfAct = new byte[nc][MAX_KEYFRAMES][ActionSpace.HEADS];
			this.kfMask = new int[nc][MAX_KEYFRAMES];
		}

		private static boolean hasHotbarItem(float[] slots, int cat, float minTier) {
			for (int i = 0; i < ObsSpec.HOTBAR_SLOTS; i++) {
				int o = i * ObsSpec.SLOT_FEATS;
				if (slots[o + ObsSpec.SF_PRESENT] >= 0.5f && slots[o + cat] >= 0.5f && slots[o + ObsSpec.SF_TIER] >= minTier) return true;
			}
			return false;
		}

		private static Candidate[] candidatesFor(Moment m) {
			if (!m.smpKit) {
				return new Candidate[] {
						Candidate.CURRENT_POLICY, Candidate.SPRINT_HIT_STRAFE_L, Candidate.SPRINT_HIT_STRAFE_R,
						Candidate.JUMP_CRIT_FORWARD, Candidate.WAIT_DEFLECT, Candidate.S_FLY_OUT, Candidate.UPPERCUT_CHASE
				};
			}
			if (m.kind == Kind.OPP_SHIELD_UP) {
				return new Candidate[] {
						Candidate.CURRENT_POLICY, Candidate.AXE_BREAK_SWORD_CRIT, Candidate.RAISE_SHIELD, Candidate.WAIT_DEFLECT
				};
			}
			if (m.kind == Kind.LOW_HP_GAP) {
				// Unified AlphaZero low-HP survival competition: pit ALL available survival macros head-to-head on the EXACT same moment -> keep ONLY the single arena winner!
				List<Candidate> cs = new ArrayList<>();
				cs.add(Candidate.CURRENT_POLICY);
				float hp = m.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_HEALTH];
				if (hasHotbarItem(m.slots, ObsSpec.SF_POTION, 0.95f)) cs.add(Candidate.SPLASH_HEAL_POT);
				if (hasHotbarItem(m.slots, ObsSpec.SF_GAP, 0.60f)) cs.add(Candidate.BACK_AND_EAT_GAP);
				if (m.fullSmpKit) {
					if (hasHotbarItem(m.slots, ObsSpec.SF_WEB, 0f)) cs.add(Candidate.WEB_TRAP_AND_HEAL);
					if (hp <= 0.55f && hasHotbarItem(m.slots, ObsSpec.SF_PEARL, 0f)) cs.add(Candidate.PEARL_ESCAPE_REHEAL);
					boolean offTotem = m.slots[ObsSpec.OFFHAND_SLOT * ObsSpec.SLOT_FEATS + ObsSpec.SF_TOTEM] >= 0.5f;
					if (hp <= 0.42f && !offTotem && hasHotbarItem(m.slots, ObsSpec.SF_TOTEM, 0f)) cs.add(Candidate.RE_TOTEM_OFFHAND);
				}
				if (cs.size() == 1) cs.add(Candidate.RAISE_SHIELD);
				return cs.toArray(new Candidate[0]);
			}
			if (m.kind == Kind.DRAW_SWORD) {
				return new Candidate[] {
						Candidate.CURRENT_POLICY, Candidate.SPRINT_HIT_STRAFE_L, Candidate.JUMP_CRIT_FORWARD, Candidate.RAISE_SHIELD
				};
			}
			return new Candidate[] {
					Candidate.CURRENT_POLICY, Candidate.SPRINT_HIT_STRAFE_L, Candidate.JUMP_CRIT_FORWARD,
					Candidate.WAIT_DEFLECT, Candidate.RAISE_SHIELD, Candidate.AXE_BREAK_SWORD_CRIT
			};
		}

		public int rolloutTicks() {
			Candidate c = currentCandidate();
			if (c == Candidate.BACK_AND_EAT_GAP || c == Candidate.PEARL_ESCAPE_REHEAL || c == Candidate.WEB_TRAP_AND_HEAL) return GAP_ROLLOUT_TICKS;
			if (moment.kind == Kind.OPP_SHIELD_UP) return SHIELD_ROLLOUT_TICKS;
			return ROLLOUT_TICKS;
		}
		public boolean finished() { return ci >= cands.length; }
		public Candidate currentCandidate() { return cands[Math.min(ci, cands.length - 1)]; }

		public void noteFirstStep(Obs obs, float[] histIn, float[] seenIn, float[] hIn, int[] a) {
			noteStep(0, -1, false, obs, histIn, seenIn, hIn, a);
		}

		/** Legacy overload without curSlot/potDone (keeps unit test compatibility). */
		public void noteStep(int tick, Obs obs, float[] histIn, float[] seenIn, float[] hIn, int[] a) {
			noteStep(tick, -1, false, obs, histIn, seenIn, hIn, a);
		}

		/** Captures tick-0 plus multi-step SMP transition keyframes (real slot switches, axe breaks, balanced consumable USE, foot-splash pot). */
		public void noteStep(int tick, int curSlot, boolean potDone, Obs obs, float[] histIn, float[] seenIn, float[] hIn, int[] a) {
			if (ci >= cands.length || ri > 0 || kfCount[ci] >= MAX_KEYFRAMES || obs == null) return;
			Candidate c = cands[ci];
			int heldSlot = curSlot;
			if (heldSlot < 0 && obs.slots != null) {
				for (int s = 0; s < ObsSpec.HOTBAR_SLOTS; s++) {
					if (obs.slots[s * ObsSpec.SLOT_FEATS + ObsSpec.SF_SELECTED] >= 0.5f) { heldSlot = s; break; }
				}
			}
			boolean holdingSword = heldSlot >= 0 && heldSlot < ObsSpec.HOTBAR_SLOTS && obs.slots != null
					&& obs.slots[heldSlot * ObsSpec.SLOT_FEATS + ObsSpec.SF_SWORD] >= 0.5f;
			boolean holdingAxe = heldSlot >= 0 && heldSlot < ObsSpec.HOTBAR_SLOTS && obs.slots != null
					&& obs.slots[heldSlot * ObsSpec.SLOT_FEATS + ObsSpec.SF_AXE] >= 0.5f;
			boolean holdingConsumable = heldSlot >= 0 && heldSlot < ObsSpec.HOTBAR_SLOTS && obs.slots != null
					&& (obs.slots[heldSlot * ObsSpec.SLOT_FEATS + ObsSpec.SF_GAP] >= 0.5f
					|| obs.slots[heldSlot * ObsSpec.SLOT_FEATS + ObsSpec.SF_POTION] >= 0.5f
					|| obs.slots[heldSlot * ObsSpec.SLOT_FEATS + ObsSpec.SF_PEARL] >= 0.5f
					|| obs.slots[heldSlot * ObsSpec.SLOT_FEATS + ObsSpec.SF_WEB] >= 0.5f);
			int hb = a[ActionSpace.HOTBAR_SLOT];
			boolean switchedSlot = hb >= 1 && hb <= ObsSpec.HOTBAR_SLOTS && (heldSlot < 0 || hb - 1 != heldSlot);
			boolean skipWaitTick0 = (tick == 0 && c == Candidate.AXE_BREAK_SWORD_CRIT && !switchedSlot && a[ActionSpace.ATTACK] == 0);
			// Contrastive neutral-Sword keyframes: teach ptrTac to STAY ON SWORD when holding Sword at high HP & opponent NOT shielding (prevents unprovoked Sword<->Axe panic!)
			boolean neutralSwordHold = holdingSword && !switchedSlot
					&& ((moment.kind == Kind.DRAW_SWORD && (tick == 1 || tick == 3))
					|| (c == Candidate.AXE_BREAK_SWORD_CRIT && tick >= 6 && obs.vec[ObsSpec.VEC_SCALARS + ObsSpec.SC_OPP_USING] < 0.5f && a[ActionSpace.ATTACK] == 1));
			boolean take = (tick == 0 && !skipWaitTick0)
					|| switchedSlot
					|| neutralSwordHold
					|| a[ActionSpace.OFFHAND_SWAP] == 1
					|| (c == Candidate.AXE_BREAK_SWORD_CRIT && holdingAxe && (a[ActionSpace.ATTACK] == 1 || tick == 5))
					|| ((c == Candidate.SPLASH_HEAL_POT || c == Candidate.WEB_TRAP_AND_HEAL || c == Candidate.PEARL_ESCAPE_REHEAL)
							&& (tick == 1 || tick == 2 || a[ActionSpace.USE_ITEM] == 1))
					|| (c == Candidate.BACK_AND_EAT_GAP && holdingConsumable && (tick == 2 || (a[ActionSpace.USE_ITEM] == 1 && (tick == 14 || tick == 24))))
					|| (c != Candidate.BACK_AND_EAT_GAP && holdingConsumable && a[ActionSpace.USE_ITEM] == 1 && (tick == 6 || tick == 14 || tick == 24));
			if (!take) return;
			int k = kfCount[ci]++;
			kfPeri[ci][k] = obs.peri.clone();
			kfFovea[ci][k] = obs.fovea.clone();
			kfVec[ci][k] = obs.vec.clone();
			kfSlots[ci][k] = obs.slots.clone();
			kfTerrain[ci][k] = obs.terrain.clone();
			kfHist[ci][k] = histIn.clone();
			kfSeen[ci][k] = seenIn.clone();
			kfHPrev[ci][k] = hIn.clone();
			boolean smpMoment = moment.smpKit && moment.kind.ordinal() >= Kind.OPP_SHIELD_UP.ordinal();
			int mask;
			if (smpMoment) {
				// Supervise HOTBAR_SLOT always; supervise USE_ITEM ONLY when holding a non-weapon consumable (Gap/Pot/Pearl/Web) — BOTH 0 (aiming/wall/high-HP) AND 1 (ready/eating) — NEVER on Sword/Axe so Sword+Shield stays 100% pure PPO!
				mask = (1 << ActionSpace.HOTBAR_SLOT);
				if (holdingConsumable) {
					mask |= (1 << ActionSpace.USE_ITEM);
				}
				if (c == Candidate.BACK_AND_EAT_GAP || c == Candidate.PEARL_ESCAPE_REHEAL || c == Candidate.WEB_TRAP_AND_HEAL) {
					mask |= (1 << ActionSpace.FORWARD);
				}
				if (c == Candidate.PEARL_ESCAPE_REHEAL) {
					mask |= (1 << ActionSpace.YAW) | (1 << ActionSpace.PITCH);
				}
				if (c == Candidate.WEB_TRAP_AND_HEAL) {
					mask |= (1 << ActionSpace.PITCH);
				}
				if (c == Candidate.RE_TOTEM_OFFHAND && a[ActionSpace.OFFHAND_SWAP] == 1) {
					mask |= (1 << ActionSpace.OFFHAND_SWAP);
				}
				if (c == Candidate.AXE_BREAK_SWORD_CRIT && holdingAxe) mask |= (1 << ActionSpace.ATTACK);
				if (c == Candidate.SPLASH_HEAL_POT && (!potDone || a[ActionSpace.USE_ITEM] == 1)) mask |= (1 << ActionSpace.PITCH);
			} else {
				mask = SUPERVISE_HEADS | ((c == Candidate.SPLASH_HEAL_POT && (!potDone || a[ActionSpace.USE_ITEM] == 1)) ? (1 << ActionSpace.PITCH) : 0);
			}
			kfMask[ci][k] = mask;
			for (int h = 0; h < ActionSpace.HEADS; h++) kfAct[ci][k][h] = (byte) a[h];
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
				if (trials[i] > 0 && kfCount[i] > 0) {
					double m = scoreSum[i] / trials[i];
					if (m > bestMean) { bestMean = m; best = i; }
				}
			}
			return best;
		}
		public byte[] candidateAction(int i) { return kfAct[i][0]; }
		int keyframeMask(int i, int k) { return kfMask[i][k]; }
	}

	private static final int PER_KIND = 48, BUCKETS = Kind.values().length, PER_BUCKET = 256, TARGET_CAP = BUCKETS * PER_BUCKET, BATCH = 32;
	private final Moment[][] moments = new Moment[Kind.values().length][PER_KIND];
	private final int[] mSize = new int[Kind.values().length], mNext = new int[Kind.values().length];
	private final byte[][] tPeri = new byte[TARGET_CAP][ObsSpec.PERI_SIZE], tFovea = new byte[TARGET_CAP][ObsSpec.FOVEA_SIZE];
	private final float[][] tVec = new float[TARGET_CAP][ObsSpec.VEC], tSlots = new float[TARGET_CAP][ObsSpec.SLOTS_SIZE];
	private final float[][] tTerrain = new float[TARGET_CAP][ObsSpec.TERRAIN_SIZE];
	private final float[][] tHist = new float[TARGET_CAP][ObsMemory.HIST], tSeen = new float[TARGET_CAP][ObsMemory.SEEN];
	private final float[][] tHPrev = new float[TARGET_CAP][ObsMemory.GRU_HIDDEN];
	private final byte[][] tAction = new byte[TARGET_CAP][ActionSpace.HEADS];
	private final int[] tHeadMask = new int[TARGET_CAP];
	private final byte[][] bPeri = new byte[BATCH][], bFovea = new byte[BATCH][], bAct = new byte[BATCH][];
	private final float[][] bVec = new float[BATCH][], bSlots = new float[BATCH][], bTerrain = new float[BATCH][];
	private final float[][] bHist = new float[BATCH][], bSeen = new float[BATCH][], bHPrev = new float[BATCH][];
	private final int[] bMask = new int[BATCH];
	private final int[] bucketSize = new int[BUCKETS], bucketNext = new int[BUCKETS], activeBuckets = new int[BUCKETS];
	private int freshWins;
	private long searchesDone, targetsFound;
	private final long[] kindWins = new long[Kind.values().length];
	private final long[] candWins = new long[Candidate.values().length];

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
	public int smpTargetCount() {
		int s = 0;
		for (int b = Kind.OPP_SHIELD_UP.ordinal(); b < BUCKETS; b++) s += bucketSize[b];
		return s;
	}
	public long searchesDone() { return searchesDone; }
	public long targetsFound() { return targetsFound; }
	public String smpWinsSummary() {
		return "ax=" + candWins[Candidate.AXE_BREAK_SWORD_CRIT.ordinal()]
				+ " gp=" + candWins[Candidate.BACK_AND_EAT_GAP.ordinal()]
				+ " pot=" + candWins[Candidate.SPLASH_HEAL_POT.ordinal()]
				+ " prl=" + candWins[Candidate.PEARL_ESCAPE_REHEAL.ordinal()]
				+ " wb=" + candWins[Candidate.WEB_TRAP_AND_HEAL.ordinal()]
				+ " tm=" + candWins[Candidate.RE_TOTEM_OFFHAND.ordinal()]
				+ " drw=" + kindWins[Kind.DRAW_SWORD.ordinal()];
	}

	public boolean consumeFreshWins() {
		if (freshWins <= 0) return false;
		freshWins = 0;
		return true;
	}

	public Moment sampleMoment(Random rng) { return sampleMoment(rng, false); }

	public Moment sampleMoment(Random rng, boolean smpFocus) {
		if (smpFocus && rng.nextFloat() < 0.85f) {
			int firstSmp = Kind.OPP_SHIELD_UP.ordinal();
			int smpNonEmpty = 0;
			for (int k = firstSmp; k < mSize.length; k++) if (mSize[k] > 0) smpNonEmpty++;
			if (smpNonEmpty > 0) {
				int pick = rng.nextInt(smpNonEmpty);
				for (int k = firstSmp; k < mSize.length; k++) if (mSize[k] > 0 && pick-- == 0) return moments[k][rng.nextInt(mSize[k])];
			}
		}
		int nonEmpty = 0; for (int c : mSize) if (c > 0) nonEmpty++;
		if (nonEmpty == 0) return null;
		int pick = rng.nextInt(nonEmpty);
		for (int k = 0; k < mSize.length; k++) if (mSize[k] > 0 && pick-- == 0) return moments[k][rng.nextInt(mSize[k])];
		return null;
	}

	public SearchJob startSearch(Random rng) { return startSearch(rng, 0, null, false); }
	public SearchJob startSearch(Random rng, int lag, SwordNet opponent) { return startSearch(rng, lag, opponent, false); }
	public SearchJob startSearch(Random rng, int lag, SwordNet opponent, boolean smpFocus) {
		Moment m = sampleMoment(rng, smpFocus);
		return m == null ? null : new SearchJob(m, lag, opponent);
	}

	public boolean commitSearch(SearchJob job) {
		if (job == null || !job.finished()) return false;
		searchesDone++;
		int win = job.winningCandidate();
		if (win < 0 || job.kfCount[win] <= 0) return false;
		// Store strictly in the moment's own bucket so unified LOW_HP_GAP never splits into contradictory colliding buckets!
		int bucket = job.moment.kind.ordinal();
		for (int k = 0; k < job.kfCount[win]; k++) {
			int i = bucket * PER_BUCKET + bucketNext[bucket];
			System.arraycopy(job.kfPeri[win][k], 0, tPeri[i], 0, ObsSpec.PERI_SIZE);
			System.arraycopy(job.kfFovea[win][k], 0, tFovea[i], 0, ObsSpec.FOVEA_SIZE);
			System.arraycopy(job.kfVec[win][k], 0, tVec[i], 0, ObsSpec.VEC);
			System.arraycopy(job.kfSlots[win][k], 0, tSlots[i], 0, ObsSpec.SLOTS_SIZE);
			System.arraycopy(job.kfTerrain[win][k], 0, tTerrain[i], 0, ObsSpec.TERRAIN_SIZE);
			System.arraycopy(job.kfHist[win][k], 0, tHist[i], 0, ObsMemory.HIST);
			System.arraycopy(job.kfSeen[win][k], 0, tSeen[i], 0, ObsMemory.SEEN);
			System.arraycopy(job.kfHPrev[win][k], 0, tHPrev[i], 0, ObsMemory.GRU_HIDDEN);
			System.arraycopy(job.kfAct[win][k], 0, tAction[i], 0, ActionSpace.HEADS);
			tHeadMask[i] = job.kfMask[win][k];
			bucketNext[bucket] = (bucketNext[bucket] + 1) % PER_BUCKET;
			bucketSize[bucket] = Math.min(bucketSize[bucket] + 1, PER_BUCKET);
		}
		targetsFound++;
		freshWins++;
		kindWins[job.moment.kind.ordinal()]++;
		candWins[job.cands[win].ordinal()]++;
		return true;
	}

	public float trainActor(SwordNet actor, LeaguePpo ppo, int steps, float lr, Random rng) {
		return trainActor(actor, ppo, steps, lr, rng, false);
	}

	/**
	 * Samples uniformly across non-empty moment buckets. When {@code smpOnly} is true (Stage 7),
	 * trains exclusively on SMP tactical buckets (Axe/Gap/Pot/Pearl/Web/Totem/DrawSword) AND masks gradients
	 * strictly to SMP modules so 52-0 Pure Sword weights experience 0.000 drift!
	 */
	public float trainActor(SwordNet actor, LeaguePpo ppo, int steps, float lr, Random rng, boolean smpOnly) {
		int startB = smpOnly ? Kind.OPP_SHIELD_UP.ordinal() : 0;
		int total = 0, nActive = 0;
		for (int b = startB; b < BUCKETS; b++) {
			if (bucketSize[b] > 0) {
				activeBuckets[nActive++] = b;
				total += bucketSize[b];
			}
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
				bMask[i] = tHeadMask[idx];
			}
			ceSum += ppo.supervisedStep(actor, bPeri, bFovea, bVec, bSlots, bTerrain, bHist, bSeen, bHPrev, bAct, bMask, n, lr, SUPERVISE_HEADS, smpOnly);
		}
		return ceSum / steps;
	}
}
