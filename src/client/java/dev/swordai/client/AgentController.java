package dev.swordai.client;

import dev.swordai.core.rl.ActionSpace;
import dev.swordai.core.rl.ObsSpec;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.inventory.ClickType;

/**
 * Turns the network's choice into exact human Minecraft inputs: mouse-look turns, movement keys,
 * hotbar key presses (1..9), offhand swap (F), right-click item use (Shield/Gap/Pot/Pearl/Web/Block),
 * vanilla attack, and vanilla InventoryScreen (E) Shift-click refill.
 */
final class AgentController {
	private static final double TURN_SCALE = 0.15;
	private static float remYaw, remPitch;
	private static int invClickCooldown;

	private AgentController() {
	}

	/**
	 * Executes neural INVENTORY (E) toggle and human-paced (200 ms) vanilla Shift-click backpack refill.
	 * Returns true if a backpack item was quick-moved on this tick.
	 */
	static boolean applyInventory(Minecraft mc, int[] action, int bestBackpackSlot) {
		LocalPlayer player = mc.player;
		if (player == null) return false;
		if (invClickCooldown > 0) invClickCooldown--;
		boolean invOpen = mc.screen instanceof InventoryScreen;
		if (action[ActionSpace.INVENTORY] == 1) {
			if (!invOpen && mc.screen == null) {
				mc.setScreen(new InventoryScreen(player));
				invClickCooldown = 3; // realistic 150 ms human reaction after opening inventory
			} else if (invOpen) {
				player.closeContainer();
				mc.setScreen(null);
			}
			return false;
		}
		if (invOpen && (action[ActionSpace.ATTACK] == 1 || action[ActionSpace.USE_ITEM] == 1)
				&& bestBackpackSlot >= 9 && bestBackpackSlot <= 35 && invClickCooldown <= 0 && mc.gameMode != null) {
			mc.gameMode.handleInventoryMouseClick(player.inventoryMenu.containerId, bestBackpackSlot, 0, ClickType.QUICK_MOVE, player);
			invClickCooldown = 4; // 200 ms human spacing between refill Shift-clicks
			return true;
		}
		return false;
	}

	static void closeInventoryIfOpen(Minecraft mc) {
		if (mc.screen instanceof InventoryScreen) {
			if (mc.player != null) mc.player.closeContainer();
			mc.setScreen(null);
		}
	}

	static void apply(Minecraft mc, int[] action, float yaw, float pitch) {
		LocalPlayer player = mc.player;
		if (player == null) return;
		if (mc.screen instanceof InventoryScreen) {
			Options o = mc.options;
			o.keyUp.setDown(false); o.keyDown.setDown(false); o.keyLeft.setDown(false); o.keyRight.setDown(false);
			o.keySprint.setDown(false); o.keyJump.setDown(false); o.keyUse.setDown(false);
			return;
		}
		if (yaw != 0f || pitch != 0f) {
			// Physical mouse-count GCD quantization matching vanilla Minecraft sensitivity formula (with residual carry).
			double sens = mc.options.sensitivity().get();
			double f = sens * 0.6 + 0.2;
			double gcd = Math.max(1e-4, f * f * f * 8.0 * TURN_SCALE);
			double wantYaw = yaw + remYaw, wantPitch = pitch + remPitch;
			long cy = Math.round(wantYaw / gcd), cp = Math.round(wantPitch / gcd);
			double qYaw = cy * gcd, qPitch = cp * gcd;
			remYaw = (float) (wantYaw - qYaw);
			remPitch = (float) (wantPitch - qPitch);
			if (cy != 0L || cp != 0L) {
				player.turn(qYaw / TURN_SCALE, qPitch / TURN_SCALE);
			}
		}
		int wantSlot = action[ActionSpace.HOTBAR_SLOT];
		if (wantSlot >= 1 && wantSlot <= ObsSpec.HOTBAR_SLOTS) {
			int idx = wantSlot - 1;
			if (idx != player.getInventory().getSelectedSlot()) {
				player.getInventory().setSelectedSlot(idx);
			}
		}
		if (action[ActionSpace.OFFHAND_SWAP] == 1 && mc.getConnection() != null) {
			mc.getConnection().send(new ServerboundPlayerActionPacket(
					ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND, BlockPos.ZERO, Direction.DOWN));
		}
		hold(mc, action);
	}

	static void hold(Minecraft mc, int[] action) {
		if (mc.screen instanceof InventoryScreen) return;
		Options o = mc.options;
		o.keyUp.setDown(action[ActionSpace.FORWARD] == 1);
		o.keyDown.setDown(action[ActionSpace.FORWARD] == 2);
		o.keyLeft.setDown(action[ActionSpace.STRAFE] == 1);
		o.keyRight.setDown(action[ActionSpace.STRAFE] == 2);
		o.keySprint.setDown(action[ActionSpace.SPRINT] == 1);
		o.keyJump.setDown(action[ActionSpace.JUMP] == 1);
		o.keyUse.setDown(action[ActionSpace.USE_ITEM] == 1 && action[ActionSpace.ATTACK] == 0);
	}

	static void release(Minecraft mc) {
		remYaw = remPitch = 0f;
		if (SwordAiClient.personPlays()) return;
		Options o = mc.options;
		o.keyUp.setDown(false);
		o.keyDown.setDown(false);
		o.keyLeft.setDown(false);
		o.keyRight.setDown(false);
		o.keySprint.setDown(false);
		o.keyJump.setDown(false);
		o.keyAttack.setDown(false);
		o.keyUse.setDown(false);
		if (mc.player != null && mc.player.isUsingItem() && mc.gameMode != null) {
			mc.gameMode.releaseUsingItem(mc.player);
		}
	}
}
