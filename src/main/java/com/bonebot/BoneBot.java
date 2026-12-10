package com.bonebot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * BoneBot: ON/OFF key (default R).
 * Loop: /shop -> Mob Drops -> buy Bone until inventory full -> /orders -> pick order with price >= MIN_PRICE
 *       -> Deliver Items (shift-click bones) -> close -> Confirm Delivery -> click Confirm -> repeat.
 */
public class BoneBot implements ClientModInitializer {
	// ---- settings ----
	static final double MIN_PRICE = 150;     // only orders paying >= this per bone
	static final int ACTION_DELAY = 4;       // ticks between actions (20 ticks = 1 sec)
	static final int RETRY_DELAY = 100;      // wait when no matching order is found
	static final int BUYS_PER_ACTION = 2;    // bone-buy clicks per action
	// ------------------

	static final Pattern PRICE = Pattern.compile("\\$\\s*([\\d.,]+)\\s*([kKmMbB]?)\\s*each");

	private static KeyBinding toggleKey;
	private boolean enabled = false;
	private int delay = 0;
	private int noScreenTicks = 0;
	private boolean stuckWithBones = false;

	@Override
	public void onInitializeClient() {
		toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
			"key.bonebot.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R,
			KeyBinding.Category.create(Identifier.of("bonebot", "main"))));
		ClientTickEvents.END_CLIENT_TICK.register(this::tick);
	}

	private void say(MinecraftClient c, String msg) {
		if (c.player != null) c.player.sendMessage(Text.literal("[BoneBot] " + msg), true);
	}

	private void tick(MinecraftClient c) {
		while (toggleKey.wasPressed()) {
			enabled = !enabled;
			delay = 0;
			say(c, enabled ? "ON" : "OFF");
		}
		if (!enabled || c.player == null || c.interactionManager == null) return;
		if (delay > 0) { delay--; return; }

		ClientPlayerEntity p = c.player;

		if (c.currentScreen instanceof GenericContainerScreen gcs) {
			noScreenTicks = 0;
			String title = gcs.getTitle().getString();
			GenericContainerScreenHandler h = gcs.getScreenHandler();
			int containerSize = h.getRows() * 9;

			if (title.contains("Mob Drops")) {
				if (inventoryFull(p)) { stuckWithBones = true; p.closeHandledScreen(); delay = ACTION_DELAY; return; }
				int s = findByItem(h, containerSize, Items.BONE);
				if (s >= 0) for (int i = 0; i < BUYS_PER_ACTION; i++)
					c.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.PICKUP, p);
				delay = ACTION_DELAY;
			} else if (title.contains("Deliver Items")) {
				int moved = 0;
				for (int i = containerSize; i < h.slots.size() && moved < 3; i++) {
					if (h.getSlot(i).getStack().isOf(Items.BONE)) {
						c.interactionManager.clickSlot(h.syncId, i, 0, SlotActionType.QUICK_MOVE, p);
						moved++;
					}
				}
				if (moved == 0) { stuckWithBones = false; p.closeHandledScreen(); } // server then opens "Confirm Delivery"
				delay = ACTION_DELAY;
			} else if (title.contains("Confirm Delivery")) {
				int s = findByName(h, containerSize, "confirm");
				if (s >= 0) c.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.PICKUP, p);
				delay = ACTION_DELAY * 2;
			} else if (title.contains("Orders")) {
				int s = findGoodOrder(c, h, containerSize);
				if (s >= 0) {
					c.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.PICKUP, p);
					delay = ACTION_DELAY * 2;
				} else {
					say(c, "No $" + (long) MIN_PRICE + "+ order found, retrying...");
					p.closeHandledScreen();
					delay = RETRY_DELAY;
				}
			} else if (title.contains("Shop")) {
				int s = findByName(h, containerSize, "mob drops");
				if (s >= 0) c.interactionManager.clickSlot(h.syncId, s, 0, SlotActionType.PICKUP, p);
				delay = ACTION_DELAY * 2;
			}
			return;
		}

		// no GUI open: decide what to do next
		if (c.currentScreen != null) return;
		if (++noScreenTicks < ACTION_DELAY) return;
		noScreenTicks = 0;
		if (inventoryFull(p)) {
			p.networkHandler.sendChatCommand("orders");
		} else if (countBones(p) > 0 && stuckWithBones) {
			p.networkHandler.sendChatCommand("orders");
		} else {
			p.networkHandler.sendChatCommand("shop");
		}
		delay = ACTION_DELAY * 3;
	}

	private boolean inventoryFull(ClientPlayerEntity p) {
		return p.getInventory().getEmptySlot() == -1;
	}

	private int countBones(ClientPlayerEntity p) {
		int n = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack st = p.getInventory().getStack(i);
			if (st.isOf(Items.BONE)) n += st.getCount();
		}
		return n;
	}

	private int findByItem(GenericContainerScreenHandler h, int size, Item item) {
		for (int i = 0; i < size; i++) if (h.getSlot(i).getStack().isOf(item)) return i;
		return -1;
	}

	private int findByName(GenericContainerScreenHandler h, int size, String needle) {
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (!st.isEmpty() && st.getName().getString().toLowerCase().contains(needle)) return i;
		}
		return -1;
	}

	/** Finds the best order (highest price) that is >= MIN_PRICE and is for Bone. */
	private int findGoodOrder(MinecraftClient c, GenericContainerScreenHandler h, int size) {
		int best = -1; double bestPrice = -1;
		for (int i = 0; i < size; i++) {
			ItemStack st = h.getSlot(i).getStack();
			if (st.isEmpty()) continue;
			StringBuilder sb = new StringBuilder();
			for (Text t : st.getTooltip(Item.TooltipContext.DEFAULT, c.player, TooltipType.BASIC))
				sb.append(t.getString()).append('\n');
			String all = sb.toString();
			if (!all.contains("Bone")) continue;
			Matcher m = PRICE.matcher(all);
			if (!m.find()) continue;
			double v;
			try { v = Double.parseDouble(m.group(1).replace(",", "")); } catch (Exception e) { continue; }
			switch (m.group(2).toLowerCase()) {
				case "k" -> v *= 1e3; case "m" -> v *= 1e6; case "b" -> v *= 1e9; default -> {}
			}
			if (v >= MIN_PRICE && v > bestPrice) { bestPrice = v; best = i; }
		}
		return best;
	}
}
