package dev.diorama.test;

import dev.diorama.MinimapHud;
import dev.diorama.Settings;
import java.util.Arrays;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;

/**
 * With the real Inventory HUD+ installed (opt-in: {@code inventory-hud}): an effect of each kind,
 * first in the game's own icons, which move beside the minimap in the top-right corner, then with
 * Inventory HUD+ drawing them on the left instead. The minimap stays in the corner both times.
 */
final class InventoryHudTest {
	private InventoryHudTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		context.runOnClient(mc -> {
			Settings s = Settings.get();
			s.minimapCorner = Settings.Corner.TOP_RIGHT;
			s.minimapSize = 96;
			s.minimapPixelsPerBlock = 2;
			s.save();
		});
		context.runOnClient(mc -> potionHud(false));
		context.waitTicks(5);
		java.nio.file.Path bare = context.takeScreenshot("inventory-hud-00-no-effects");
		MinimapPositionTest.giveEffects(world, "haste", "weakness");
		context.waitTicks(20);
		expectInCorner(context, "with the game's own effect icons");
		java.nio.file.Path game = context.takeScreenshot("inventory-hud-01-game-icons");
		int frameLeft = context.computeOnClient(mc -> MinimapHud.covered()[0]);
		MinimapPositionTest.expectIcon(context, bare, game, frameLeft - 28, 1, "the game's beneficial icon beside the minimap");
		context.runOnClient(mc -> potionHud(true));
		context.waitTicks(20);
		expectInCorner(context, "with Inventory HUD+'s effect icons");
		context.takeScreenshot("inventory-hud-02-icons-moved");
		context.runOnClient(mc -> potionHud(false));
		world.getServer().runCommand("effect clear @a");
	}

	private static void expectInCorner(ClientGameTestContext context, String what) {
		context.runOnClient(mc -> {
			int[] box = MinimapHud.shown();
			int width = mc.getWindow().getGuiScaledWidth();
			if (box == null || box[1] != MinimapHud.MARGIN || box[0] + box[2] != width - MinimapHud.MARGIN) {
				throw new AssertionError("The minimap should stay in the top-right corner " + what + ", got " + Arrays.toString(box) + " on a " + width + " wide screen");
			}
		});
	}

	/** Inventory HUD+'s own potion HUD, which stops the game drawing its icons while it's on. */
	private static void potionHud(boolean on) {
		try {
			// As its settings screen does it: the saved setting, and the switch its HUD reads.
			Class<?> common = Class.forName("dlovin.inventoryhud.InventoryHUDCommon");
			Object config = common.getMethod("getConfig").invoke(null);
			Class.forName("dlovin.inventoryhud.platform.ConfigAccess").getMethod("setPotions", boolean.class).invoke(config, on);
			common.getField("potionHUD").setBoolean(null, on);
		} catch (ClassNotFoundException e) {
			throw new AssertionError("inventory-hud needs Inventory HUD+ installed", e);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError("Inventory HUD+ has no potion HUD switch where this test looks", e);
		}
	}
}
