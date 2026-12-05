package dev.swordai.core.league;

/**
 * OpenAI Five / DeepMind Capture-the-Flag style annealed dense skill-acquisition shaping (training ONLY,
 * zero play-time rules, exact {@code 0.0f} on Pure Sword rounds).
 *
 * <p>Guides multi-step Minecraft SMP & Pot-PvP techniques (Axe shield-break, foot-aimed Splash Heal at 5-7 hearts,
 * Speed/Strength/FireRes buff discrimination without panic-Strength, calm non-spinning Golden Apples,
 * Pearl escape & Pearl chase, Cobweb opponent-trap & self-trap+heal, Solid Block path-blocking,
 * and retreat-first Backpack Refill via E), then smoothly anneals down so pure win/loss strategy dominates.
 */
public final class SkillShaping {
	private SkillShaping() {}

	/** Hard per-episode ceiling on cumulative POSITIVE shaping so winning the round (+1.0) ALWAYS dominates over item farming! */
	public static final float MAX_EP_POS_SHAPING = 1.60f;
	/** Minimum ticks between rewarded switch-initiations for the same item category (prevents Sword<->Item oscillation farming). */
	public static final int SWITCH_CD_TICKS = 40;

	/** Anneals shaping smoothly from 1.0 (first ~700 Stage-9 updates / ~12 h) down to 0.35 by ~1400 updates (~24 h). */
	public static float scale(long criticAdamSteps) {
		long updates = criticAdamSteps / 64L;
		if (updates <= 700L) return 1.0f;
		if (updates >= 1400L) return 0.35f;
		float t = (updates - 700L) / 700f;
		return 1.0f - 0.65f * t;
	}

	/** Per-episode budget & per-category switch-cooldown tracker preventing any oscillation or item-spam farming. */
	public static final class EpisodeBudget {
		public int rewardedBlocks;
		public int rewardedRefills;
		public float posTotal;
		/** Last epTick a switch-initiation bonus fired for each category (0=Axe,1=Heal,2=Spd,3=Str,4=FireRes,5=Gap,6=Pearl,7=Web,8=Block,9=SwordAfterBreak). */
		public final int[] lastSwTick = new int[10];

		public EpisodeBudget() { reset(); }

		public void reset() {
			rewardedBlocks = 0; rewardedRefills = 0; posTotal = 0f;
			java.util.Arrays.fill(lastSwTick, -1000);
		}

		boolean claimSwitch(int cat, int epTick, int cd) {
			if (epTick - lastSwTick[cat] < cd) return false;
			lastSwTick[cat] = epTick;
			return true;
		}
	}

	/** Per-tick ground-truth combat & item transition snapshot (training-only). */
	public static final class Events {
		public int epTick;
		public boolean multiKit;
		public boolean oppShieldUp;
		public boolean oppInWeb;
		public boolean ownInWeb;
		public boolean ownOnFire;
		public boolean ownUsing;
		public boolean holdingShield;
		public boolean invOpen;
		public boolean pressedInvOpen;
		public boolean pressedInvClose;
		public boolean switchedSlot;
		public boolean swungSwordIntoShield;
		public boolean justBrokeShield;
		public boolean pearlReady;

		public boolean heldSword, heldAxe, heldGap, heldHealPot, heldSpeedPot, heldStrengthPot, heldFireResPot, heldSplashPot, heldPearl, heldWeb, heldBlock;
		public boolean offhandSteakEat;

		public boolean axeBrokeNow;
		public boolean gapDoneNow;
		public boolean healPotUsedNow;
		public boolean speedPotUsedNow;
		public boolean strengthPotUsedNow;
		public boolean fireResPotUsedNow;
		public boolean gainedSpeedNow;
		public boolean gainedStrengthNow;
		public boolean gainedFireResNow;
		public boolean pearlThrownNow;
		public boolean webPlacedNow;
		public boolean blockPlacedNow;
		public boolean refilledNow;

		public float myHp;           // health + absorption (0..24)
		public float prevMyHp;
		public float oppHp;
		public float dist;
		public float prevDist;
		public float yawErrDeg;      // signed angle to opponent (-180..180)
		public float pitchDeg;       // own pitch (-90..+90; +90 = straight down)
		public float prevPitchDeg;
		public float yawTurnDeg;     // abs yaw turn this tick
		public float rayCenter;      // 0..1 (/32 blocks)
		public float ownSpeed, ownStrength, ownFireRes;
		public float prevOwnSpeed, prevOwnStrength, prevOwnFireRes;
		public float hunger;         // 0..1
		public float prevHunger;     // 0..1
		public float absorption;     // 0..1
		public float ownUseTicks;    // 0..1 (/20t)
		public float webDistToOpp;   // meters from placed web to opp (99 if none)
		public boolean blockBetween; // placed solid block between self and pursuing opp
		public int hotbarHealPots;   // count of Splash Heal II pots in hotbar
		public int hotbarHeals;      // count of Heal Pots + Gaps in hotbar
		public int backpackHeals;    // count of Heal Pots + Gaps in backpack

		public void clear() {
			epTick = 0;
			multiKit = oppShieldUp = oppInWeb = ownInWeb = ownOnFire = ownUsing = holdingShield = invOpen = pressedInvOpen = pressedInvClose = false;
			switchedSlot = swungSwordIntoShield = justBrokeShield = pearlReady = false;
			heldSword = heldAxe = heldGap = heldHealPot = heldSpeedPot = heldStrengthPot = heldFireResPot = heldSplashPot = heldPearl = heldWeb = heldBlock = false;
			offhandSteakEat = false;
			axeBrokeNow = gapDoneNow = healPotUsedNow = speedPotUsedNow = strengthPotUsedNow = fireResPotUsedNow = false;
			gainedSpeedNow = gainedStrengthNow = gainedFireResNow = pearlThrownNow = webPlacedNow = blockPlacedNow = refilledNow = false;
			myHp = prevMyHp = oppHp = 20f;
			dist = prevDist = 4f;
			yawErrDeg = pitchDeg = prevPitchDeg = yawTurnDeg = 0f;
			rayCenter = 1f;
			ownSpeed = ownStrength = ownFireRes = prevOwnSpeed = prevOwnStrength = prevOwnFireRes = 0f;
			hunger = prevHunger = 1f;
			absorption = ownUseTicks = 0f;
			webDistToOpp = 99f;
			blockBetween = false;
			hotbarHealPots = hotbarHeals = backpackHeals = 0;
		}
	}

	/** Stateless convenience overload for unit tests (uses fresh unspent budget). */
	public static float reward(Events e, float scale) {
		return reward(e, scale, null);
	}

	/** Computes dense skill-acquisition shaping reward for one training tick (strictly 0 on Pure Sword; positive total capped per episode!). */
	public static float reward(Events e, float scale, EpisodeBudget budget) {
		if (!e.multiKit || scale <= 0f) return 0f;
		float r = 0f;
		float absYawErr = Math.abs(e.yawErrDeg);

		boolean neutralMelee = e.myHp > 14.5f && !e.oppShieldUp && e.dist <= 5.5f && !e.ownOnFire;
		boolean needPreGap = e.myHp >= 15.0f && e.dist >= 6.5f && e.absorption < 0.05f;
		boolean needGap = (e.myHp <= 14.5f && e.hotbarHealPots == 0) || needPreGap;

		// 0. Context-matched Switch-Initiation Shaping (exact priority: Sword in neutral melee; Splash Heal first at low HP near opp;
		//    Gap at high HP & far opp when missing Absorption/Regen or low HP w/o Splash Heals; Buffs only when unbuffed & safe; Axe vs Shield!)
		if (e.switchedSlot) {
			boolean matched = false;
			if (e.heldAxe && e.oppShieldUp && e.dist <= 4.5f) {
				matched = true;
				if (budget == null || budget.claimSwitch(0, e.epTick, SWITCH_CD_TICKS)) r += 0.24f;
			} else if (e.heldHealPot && e.myHp <= 14.5f) {
				matched = true;
				if (budget == null || budget.claimSwitch(1, e.epTick, SWITCH_CD_TICKS)) r += 0.24f;
			} else if (e.heldSpeedPot && e.ownSpeed < 0.05f && e.dist >= 6.0f && e.myHp > 12.5f) {
				matched = true;
				if (budget == null || budget.claimSwitch(2, e.epTick, 60)) r += 0.20f;
			} else if (e.heldStrengthPot && e.ownStrength < 0.05f && e.dist >= 6.0f && e.myHp > 12.5f) {
				matched = true;
				if (budget == null || budget.claimSwitch(3, e.epTick, 60)) r += 0.20f;
			} else if (e.heldFireResPot && e.ownFireRes < 0.05f && (e.ownOnFire || e.dist >= 7.0f)) {
				matched = true;
				if (budget == null || budget.claimSwitch(4, e.epTick, 60)) r += 0.20f;
			} else if (e.heldGap && needGap) {
				matched = true;
				if (budget == null || budget.claimSwitch(5, e.epTick, 50)) r += 0.22f;
			} else if (e.heldPearl && e.pearlReady && ((e.myHp <= 12.5f && e.dist <= 7.0f) || (e.myHp >= 13.5f && e.dist >= 10.0f))) {
				matched = true;
				if (budget == null || budget.claimSwitch(6, e.epTick, 50)) r += 0.20f;
			} else if (e.heldWeb && !e.oppInWeb && e.dist <= 4.2f && (e.myHp <= 13.5f || e.oppShieldUp)) {
				matched = true;
				if (budget == null || budget.claimSwitch(7, e.epTick, 50)) r += 0.20f;
			} else if (e.heldBlock && e.myHp <= 14.0f && e.dist >= 1.8f && e.dist <= 5.0f && (budget == null || budget.rewardedBlocks < 2)) {
				matched = true;
				if (budget == null || budget.claimSwitch(8, e.epTick, 50)) r += 0.16f;
			} else if (e.heldSword) {
				matched = true;
				if ((e.justBrokeShield || neutralMelee) && (budget == null || budget.claimSwitch(9, e.epTick, 30))) r += 0.18f;
			}
			if (!matched) {
				boolean badBuff = (e.heldStrengthPot && (e.ownStrength >= 0.15f || e.myHp <= 12.5f))
						|| (e.heldSpeedPot && (e.ownSpeed >= 0.15f || e.myHp <= 12.5f))
						|| (e.heldFireResPot && e.ownFireRes >= 0.15f);
				r -= badBuff ? 0.20f : 0.10f; // strongly block duplicate-buff / panic-Strength / pointless melee switches!
			}
		}

		// Neutral-melee Sword dwell + anti-idle-item & anti-turtle-shield nudges:
		if (neutralMelee) {
			if (e.heldSword) r += 0.012f;
			else if (!e.ownUsing) r -= 0.020f; // don't sit on Potions/Items in healthy close melee — draw Sword!
		}
		if (e.holdingShield && e.ownUseTicks >= 0.80f && !e.oppShieldUp) {
			r -= 0.012f; // discourage passive 3-5s shield turtling; keep crisp 5-12t reactive blocks!
		}

		// Opportunity-cost nudges while stubbornly holding Sword despite glaring tactical triggers:
		if (e.swungSwordIntoShield) r -= 0.08f; // don't mash Sword into a raised Shield — draw Axe!
		if (e.heldSword && e.myHp <= 12.0f && e.hotbarHealPots > 0) r -= 0.015f; // heal instead of dying with unused Heal Pots!
		else if (e.heldSword && e.myHp <= 11.5f && e.hotbarHealPots == 0 && e.hotbarHeals > 0 && e.dist >= 4.0f) r -= 0.012f;

		// 1. Offhand Steak priority: NEVER eat in melee or when full; DO eat when hungry (<70%) & opponent is far (>=5b)!
		if (e.offhandSteakEat) {
			if (e.hunger >= 0.70f || e.dist < 4.5f) r -= 0.12f;
			else if (e.dist >= 5.0f) r += 0.015f;
		}
		if (e.hunger > e.prevHunger + 0.10f && e.dist >= 4.5f) {
			r += 0.20f; // finished eating food/Steak safely at low hunger & far distance!
		}

		// 2. Axe Shield-Break: break opponent's Shield cleanly, then snap back to Sword
		if (e.axeBrokeNow) {
			r += 0.30f;
		} else if (e.heldAxe) {
			if (e.oppShieldUp && e.dist <= 4.5f) r += 0.02f;
			else if (!e.oppShieldUp && e.dist <= 4.5f) r -= 0.015f;
		}

		// 3. Splash Heal II: heal at 5-7 hearts (<=14.5 HP) staring straight down at feet (>=58 deg), NEVER throw far away!
		if (e.healPotUsedNow) {
			boolean goodHp = e.prevMyHp <= 14.5f;
			boolean goodPitch = e.pitchDeg >= 58f;
			boolean actuallyHealed = (e.myHp - e.prevMyHp) >= 2.0f;
			if (goodHp && goodPitch) {
				r += actuallyHealed ? 0.32f : 0.24f;
			} else if (!goodPitch) {
				r -= 0.30f; // threw splash heal far away / into opponent!
			} else if (e.prevMyHp > 16.5f) {
				r -= 0.18f; // wasted heal pot at high HP
			}
		} else if (e.heldHealPot && e.heldSplashPot && e.myHp <= 14.5f) {
			// Pre-aim shaping: look straight down at feet BEFORE splashing!
			if (e.pitchDeg >= 58f) r += 0.015f;
			else if (e.pitchDeg > e.prevPitchDeg + 3f) r += 0.010f;
		}

		// 4. Adaptive Buff Potions (Speed II / Strength II / Fire Res): buff when unbuffed, NEVER panic-splash Strength when low HP!
		if (e.gainedSpeedNow && e.prevOwnSpeed < 0.05f) r += 0.22f;
		if (e.gainedStrengthNow && e.prevOwnStrength < 0.05f) r += 0.22f;
		if (e.gainedFireResNow && e.prevOwnFireRes < 0.05f) r += (e.ownOnFire ? 0.30f : 0.18f);
		if (e.speedPotUsedNow) {
			if (e.prevOwnSpeed >= 0.15f) r -= 0.25f; // wasted duplicate speed
			else if (e.myHp <= 10.0f && e.dist < 5.0f) r -= 0.35f; // panic-splashed speed to heal!
			else if (e.heldSplashPot && e.pitchDeg < 50f) r -= 0.20f; // splashed far away
		}
		if (e.strengthPotUsedNow) {
			if (e.prevOwnStrength >= 0.15f) r -= 0.25f; // wasted duplicate strength
			else if (e.myHp <= 10.0f && e.dist < 5.0f) r -= 0.40f; // panic-splashed strength to heal!
			else if (e.heldSplashPot && e.pitchDeg < 50f) r -= 0.20f;
		}
		if (e.fireResPotUsedNow) {
			if (e.prevOwnFireRes >= 0.15f) r -= 0.25f;
			else if (e.heldSplashPot && e.pitchDeg < 50f) r -= 0.20f;
		}

		// 5. Golden Apple: eat cleanly at <=14.5 HP while backing/retreating, NEVER spinning in circles!
		if (e.gapDoneNow) {
			r += (e.prevMyHp <= 15.0f || e.dist >= 4.5f) ? 0.30f : 0.10f;
		} else if (e.heldGap && e.ownUsing) {
			if (e.yawTurnDeg >= 18f) {
				r -= 0.025f; // kills spinning in circles while eating gapple!
			} else if (e.myHp <= 15.0f && (e.dist >= 4.0f || e.dist > e.prevDist + 0.03f)) {
				r += 0.010f;
			}
		}

		// 6. Ender Pearl: BOTH Pearl-Escape (low HP, facing away into open space) AND Pearl-Chase (healthy, enemy far >= 9.5b)!
		if (e.pearlThrownNow) {
			boolean openAhead = e.rayCenter >= 0.24f;
			if (e.myHp <= 13.5f && absYawErr >= 95f && openAhead && e.pitchDeg >= -40f && e.pitchDeg <= 30f) {
				r += 0.32f; // clean Pearl-Escape!
			} else if (e.myHp >= 13.0f && e.dist >= 9.5f && absYawErr <= 30f && e.rayCenter >= 0.28f) {
				r += 0.28f; // clean Pearl-Chase!
			} else {
				r -= 0.30f; // bad Pearl (into close opponent face or point-blank wall)!
			}
		}

		// 7. Cobweb: BOTH Trap-Opponent (web on opponent) AND Self-Trap + Heal (low HP while pursued with heal available)!
		if (e.webPlacedNow) {
			if (e.webDistToOpp <= 2.2f || e.oppInWeb) {
				r += 0.32f; // trapped opponent cleanly!
			} else if (e.myHp <= 12.5f && e.dist <= 4.8f && e.hotbarHeals > 0) {
				r += 0.24f; // tactical self-trap / cut-off web to buy heal window!
			} else {
				r -= 0.12f; // wasted web nowhere near combat
			}
		}

		// 8. Solid Building Blocks: place block between self & pursuing opponent (max 2 rewarded blocks/round to prevent block-spam farming!)
		if (e.blockPlacedNow) {
			boolean canRewardBlk = budget == null || budget.rewardedBlocks < 2;
			if (e.blockBetween && e.dist >= 1.5f && e.dist <= 5.5f) {
				if (canRewardBlk) {
					r += 0.20f;
					if (budget != null) budget.rewardedBlocks++;
				}
			} else if (e.myHp <= 14.0f && e.dist <= 5.0f && canRewardBlk) {
				r += 0.08f;
				if (budget != null) budget.rewardedBlocks++;
			} else if (e.dist > 7.0f && e.myHp > 15.0f) {
				r -= 0.06f; // random block spam out of combat
			}
		}

		// 9. Inventory Refill (E): retreat first when hotbar heals empty & backpack has heals, refill (max 3 rewarded refills/round), close!
		if (e.refilledNow) {
			boolean canRewardRfl = budget == null || budget.rewardedRefills < 3;
			if (canRewardRfl) {
				r += (e.dist >= 4.5f || absYawErr >= 95f) ? 0.26f : 0.12f;
				if (budget != null) budget.rewardedRefills++;
			}
		}
		if (e.hotbarHeals == 0 && e.backpackHeals > 0 && !e.invOpen) {
			if (e.dist > e.prevDist + 0.06f && (absYawErr >= 90f || e.dist >= 5.0f)) {
				r += 0.008f; // run away to create safe refill window!
			}
		}
		if (e.pressedInvOpen) {
			if (e.hotbarHeals >= 2 || e.backpackHeals == 0) {
				r -= 0.20f; // don't open inventory when hotbar still has heals or backpack is empty
			} else if (e.dist < 3.8f && absYawErr < 95f) {
				r -= 0.20f; // don't open inventory right in an opponent's face!
			} else if (e.hotbarHeals == 0 && e.backpackHeals > 0 && e.dist >= 4.5f) {
				r += 0.08f; // smart safe-distance inventory open to refill!
			}
		}
		if (e.pressedInvClose && e.hotbarHeals > 0) {
			r += 0.10f; // closed inventory cleanly after refilling!
		}
		if (e.invOpen && (e.backpackHeals == 0 || e.hotbarHeals >= 3 || e.dist < 3.5f)) {
			r -= 0.06f; // don't linger in open inventory once refilled or opponent closes in!
		}

		float out = Math.max(-0.5f, Math.min(0.4f, r)) * scale;
		if (budget != null && out > 0f) {
			float rem = Math.max(0f, MAX_EP_POS_SHAPING * scale - budget.posTotal);
			if (out > rem) out = rem;
			budget.posTotal += out;
		}
		return out;
	}
}
