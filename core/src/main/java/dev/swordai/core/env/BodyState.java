package dev.swordai.core.env;

import dev.swordai.core.rl.ObsBuilder;
import dev.swordai.core.rl.ObsSpec;
import dev.swordai.core.vision.ViewGeometry;

/** Client-observable body, opponent, item/shield, and GUI cursor state packed into {@link ObsSpec} scalars. */
public final class BodyState {
	public static final float VELOCITY_SCALE = 5f;
	public static final float EVENT_FADE_TICKS = 20f;
	public static final float SWORD_TICKS = 12.5f;
	private static final float HEIGHT_SCALE = 3f;
	private static final float STYLE_RATE = 1f / 60f;

	public float yaw, pitch, height, velRight, velUp, velForward, charge, health, hitsTakenInRow, oppHurt;
	public boolean onGround, sprinting, stale, oppOnGround = true, onTarget;
	public int ticksSinceHitDealt = 1000, ticksSinceHitTaken = 1000, oppTicksSinceSwing = 1000;
	public float oppVelRight, oppVelUp, oppVelForward;
	public int hitsDealtRow, exchangeOwnHits, exchangeOppHits, critChain;

	// SMP human-observable item, shield, spatial ray, HUD food/absorption, and Phase-2 GUI cursor state
	public boolean ownUsingItem, ownHeldSword = true, ownHeldAxe;
	public float ownUseTicks, ownShieldCooldown;
	public float ownWorldDx, ownWorldDz;
	public float rayCenter = 1f, rayLeft = 1f, rayRight = 1f;
	public float hunger = 1f, saturation = 0.25f, absorption;
	public float ownSpeed, ownStrength, ownFireRes, ownRegen;
	public boolean ownOnFire, ownInWeb, stepAhead;
	public boolean oppHeldSword = true, oppHeldAxe, oppUsingItem;
	public float oppUseTicks, oppShieldDisabled;
	public boolean invOpen;
	public float cursorX, cursorY;
	private boolean oppWasUsing;
	private int oppUseCount, oppShieldDisabledTicks;
	// AlphaStar 150-200 ms (3-4 tick) biological visual reaction delay on opponent item/shield changes (no frame-1 superhuman breaks).
	private static final int MAX_REACT = 6;
	private final boolean[] reactSw = new boolean[MAX_REACT], reactAx = new boolean[MAX_REACT], reactUse = new boolean[MAX_REACT];
	private int reactDelay = 3, reactHead, reactFill;

	private boolean oppWasSwinging;
	private int oppLastSwingTime, ticksSinceAnyHit = 1000;
	private float styleAway, styleEdge, styleDist = 0.5f;
	private final float[] view = new float[3];

	public void setHealth(float fraction) {
		health = fraction;
	}

	public void setMotion(double dx, double dy, double dz) {
		ownWorldDx = (float) dx;
		ownWorldDz = (float) dz;
		ViewGeometry.toYawFrame(dx, dy, dz, yaw, view);
		velRight = view[0]; velUp = view[1]; velForward = view[2];
	}

	public void setOpponentMotion(double dx, double dy, double dz) {
		ViewGeometry.toYawFrame(dx, dy, dz, yaw, view);
		oppVelRight = view[0]; oppVelUp = view[1]; oppVelForward = view[2];
	}

	public void noteOpponentSwing(boolean swinging, int swingTime) {
		boolean began = swinging && (!oppWasSwinging || swingTime < oppLastSwingTime);
		oppTicksSinceSwing = began ? 0 : Math.min(oppTicksSinceSwing + 1, 1000);
		oppWasSwinging = swinging;
		oppLastSwingTime = swingTime;
	}

	public void setItemReactionTicks(int ticks) {
		this.reactDelay = Math.max(0, Math.min(MAX_REACT - 1, ticks));
	}

	/** Tracks visibly raised opponent shield/item duration (with biological visual reaction delay) and 5-second disable countdown. */
	public void noteOpponentItem(boolean heldSword, boolean heldAxe, boolean usingItem) {
		boolean seenSw = heldSword, seenAx = heldAxe, seenUse = usingItem;
		if (reactDelay > 0) {
			reactSw[reactHead] = heldSword;
			reactAx[reactHead] = heldAxe;
			reactUse[reactHead] = usingItem;
			if (reactFill < reactDelay) {
				reactFill++;
				seenSw = true; seenAx = false; seenUse = false;
			} else {
				int idx = (reactHead - reactDelay + MAX_REACT) % MAX_REACT;
				seenSw = reactSw[idx];
				seenAx = reactAx[idx];
				seenUse = reactUse[idx];
			}
			reactHead = (reactHead + 1) % MAX_REACT;
		}
		this.oppHeldSword = seenSw;
		this.oppHeldAxe = seenAx;
		this.oppUsingItem = seenUse;
		if (seenUse) {
			oppUseCount = oppWasUsing ? Math.min(oppUseCount + 1, 100) : 1;
		} else {
			oppUseCount = 0;
		}
		oppWasUsing = seenUse;
		this.oppUseTicks = Math.min(1f, oppUseCount / 20f);
		if (oppShieldDisabledTicks > 0) oppShieldDisabledTicks--;
		this.oppShieldDisabled = oppShieldDisabledTicks / 100f;
	}

	/** Called when our axe visibly disables the opponent's raised shield (vanilla 100-tick = 5.0 s cooldown). */
	public void noteOpponentShieldBroken() {
		oppShieldDisabledTicks = 100;
		oppShieldDisabled = 1f;
	}

	public void resetOpponentSwing() {
		oppTicksSinceSwing = 1000;
		oppWasSwinging = false;
		oppLastSwingTime = 0;
		oppOnGround = true;
		oppHurt = 0f;
		onTarget = false;
		hitsDealtRow = exchangeOwnHits = exchangeOppHits = critChain = 0;
		ticksSinceAnyHit = 1000;
		styleAway = styleEdge = 0f;
		styleDist = 0.5f;
		ownUsingItem = false; ownUseTicks = 0f; ownShieldCooldown = 0f;
		ownWorldDx = 0f; ownWorldDz = 0f;
		rayCenter = rayLeft = rayRight = 1f;
		hunger = 1f; saturation = 0.25f; absorption = 0f;
		ownSpeed = ownStrength = ownFireRes = ownRegen = 0f;
		ownOnFire = ownInWeb = stepAhead = false;
		ownHeldSword = true; ownHeldAxe = false;
		oppHeldSword = true; oppHeldAxe = false; oppUsingItem = false;
		oppUseTicks = 0f; oppShieldDisabled = 0f;
		oppWasUsing = false; oppUseCount = 0; oppShieldDisabledTicks = 0;
		reactHead = 0; reactFill = 0;
		invOpen = false; cursorX = 0f; cursorY = 0f;
	}

	public void updateExchange(boolean dealtNow, boolean dealtCrit, boolean takenNow) {
		if (dealtNow || takenNow) {
			if (ticksSinceAnyHit >= 20) exchangeOwnHits = exchangeOppHits = critChain = 0;
			ticksSinceAnyHit = 0;
		} else if (ticksSinceAnyHit < 1000 && ++ticksSinceAnyHit == 20) {
			exchangeOwnHits = exchangeOppHits = critChain = 0;
		}
		if (dealtNow) {
			hitsDealtRow++;
			exchangeOwnHits++;
			critChain = dealtCrit ? critChain + 1 : 0;
		}
		if (takenNow) {
			hitsDealtRow = 0;
			exchangeOppHits++;
		}
	}

	public float opponentCharge() {
		return Math.min(1f, oppTicksSinceSwing / SWORD_TICKS);
	}

	public static float apparentDistance(float[] v) {
		if (v[ObsSpec.VEC_STATS + ObsSpec.ST_ANY_VISIBLE] < 0.5f) return Float.MAX_VALUE;
		float h = v[ObsSpec.VEC_STATS + ObsSpec.ST_TOP] - v[ObsSpec.VEC_STATS + ObsSpec.ST_BOTTOM];
		return h <= 1e-4f ? Float.MAX_VALUE : ViewGeometry.apparentSize(1.8f, 1f) / h;
	}

	public void write(float[] v, boolean enemyVisible) {
		ObsBuilder.writeScalar(v, ObsSpec.SC_HEIGHT, height / HEIGHT_SCALE);
		ObsBuilder.writeScalar(v, ObsSpec.SC_ON_GROUND, onGround ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_VEL_FORWARD, velForward * VELOCITY_SCALE);
		ObsBuilder.writeScalar(v, ObsSpec.SC_VEL_RIGHT, velRight * VELOCITY_SCALE);
		ObsBuilder.writeScalar(v, ObsSpec.SC_VEL_UP, velUp * VELOCITY_SCALE);
		ObsBuilder.writeScalar(v, ObsSpec.SC_PITCH, pitch / 90f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_ATTACK_CHARGE, charge);
		ObsBuilder.writeScalar(v, ObsSpec.SC_HEALTH, health);
		ObsBuilder.writeScalar(v, ObsSpec.SC_SPRINTING, sprinting ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_SINCE_HIT_DEALT, Math.max(0f, 1f - ticksSinceHitDealt / EVENT_FADE_TICKS));
		ObsBuilder.writeScalar(v, ObsSpec.SC_SINCE_HIT_TAKEN, Math.max(0f, 1f - ticksSinceHitTaken / EVENT_FADE_TICKS));
		ObsBuilder.writeScalar(v, ObsSpec.SC_HITS_TAKEN_ROW, hitsTakenInRow);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_CHARGE, opponentCharge());
		ObsBuilder.writeScalar(v, ObsSpec.SC_FRAME_STALE, stale ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_HURT, oppHurt);
		ObsBuilder.writeScalar(v, ObsSpec.SC_ON_TARGET, onTarget ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_FALLING, (!onGround && velUp < -0.02f) ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_HITS_DEALT_ROW, Math.min(5, hitsDealtRow) / 5f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_EXCHANGE_OWN_HITS, Math.min(5, exchangeOwnHits) / 5f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_EXCHANGE_OPP_HITS, Math.min(5, exchangeOppHits) / 5f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_CRIT_CHAIN, Math.min(4, critChain) / 4f);

		// SMP human-observable scalars
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_USING, ownUsingItem ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_USE_TICKS, ownUseTicks);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_SHIELD_CD, ownShieldCooldown);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_HELD_SWORD, ownHeldSword ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_HELD_AXE, ownHeldAxe ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_SHIELD_DISABLED, oppShieldDisabled);
		ObsBuilder.writeScalar(v, ObsSpec.SC_INV_OPEN, invOpen ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_CURSOR_X, cursorX);
		ObsBuilder.writeScalar(v, ObsSpec.SC_CURSOR_Y, cursorY);
		ObsBuilder.writeScalar(v, ObsSpec.SC_RAY_CENTER, rayCenter);
		ObsBuilder.writeScalar(v, ObsSpec.SC_RAY_LEFT, rayLeft);
		ObsBuilder.writeScalar(v, ObsSpec.SC_RAY_RIGHT, rayRight);
		ObsBuilder.writeScalar(v, ObsSpec.SC_HUNGER, hunger);
		ObsBuilder.writeScalar(v, ObsSpec.SC_SATURATION, saturation);
		ObsBuilder.writeScalar(v, ObsSpec.SC_ABSORPTION, absorption);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_SPEED, ownSpeed);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_STRENGTH, ownStrength);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_FIRE_RES, ownFireRes);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_REGEN, ownRegen);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_ON_FIRE, ownOnFire ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_OWN_IN_WEB, ownInWeb ? 1f : 0f);
		ObsBuilder.writeScalar(v, ObsSpec.SC_STEP_AHEAD, stepAhead ? 1f : 0f);

		if (enemyVisible) {
			ObsBuilder.writeScalar(v, ObsSpec.SC_REL_VEL_FORWARD, (oppVelForward - velForward) * VELOCITY_SCALE);
			ObsBuilder.writeScalar(v, ObsSpec.SC_REL_VEL_RIGHT, (oppVelRight - velRight) * VELOCITY_SCALE);
			ObsBuilder.writeScalar(v, ObsSpec.SC_REL_VEL_UP, (oppVelUp - velUp) * VELOCITY_SCALE);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_ON_GROUND, oppOnGround ? 1f : 0f);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_VEL_UP, oppVelUp * VELOCITY_SCALE);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_FALLING, (!oppOnGround && oppVelUp < -0.02f) ? 1f : 0f);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_HELD_SWORD, oppHeldSword ? 1f : 0f);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_HELD_AXE, oppHeldAxe ? 1f : 0f);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_USING, oppUsingItem ? 1f : 0f);
			ObsBuilder.writeScalar(v, ObsSpec.SC_OPP_USE_TICKS, oppUseTicks);
			float dist = Math.min(8f, apparentDistance(v));
			float away = oppVelForward * VELOCITY_SCALE;
			boolean edge = dist >= 3f && dist <= 4.6f && Math.abs(away) < 0.3f;
			styleAway += STYLE_RATE * (away - styleAway);
			styleEdge += STYLE_RATE * ((edge ? 1f : 0f) - styleEdge);
			styleDist += STYLE_RATE * (dist / 8f - styleDist);
		}
		ObsBuilder.writeScalar(v, ObsSpec.SC_STYLE_AWAY, styleAway);
		ObsBuilder.writeScalar(v, ObsSpec.SC_STYLE_EDGE, styleEdge);
		ObsBuilder.writeScalar(v, ObsSpec.SC_STYLE_DIST, styleDist);
	}
}
