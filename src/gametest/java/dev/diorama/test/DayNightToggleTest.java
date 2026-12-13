package dev.diorama.test;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.bake.TileKey;
import dev.diorama.render.NightLook;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.components.Button;

/**
 * Day and night on the full map (#312): L and the sun and moon button show the map the other way
 * from what it shows, and a second press goes back to the player's own setting, World time
 * included. Only where the map has a night: not in a cave view.
 */
final class DayNightToggleTest {
	/** A floating platform away from the other tests, lit by glowstone and torches so the night shows. */
	private static final int X = 7300;
	private static final int Z = 40;
	private static final int Y = 140;
	private static final int HALF = 16;

	private DayNightToggleTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		Settings.DayNight before = context.computeOnClient(mc -> Settings.get().dayNight);
		double[] home = context.computeOnClient(mc -> new double[] {mc.player.getX(), mc.player.getY(), mc.player.getZ()});
		List<String> wrong = new ArrayList<>();
		world.getServer().runCommand("weather clear");
		world.getServer().runCommand("time set noon");
		world.getServer().runCommand("forceload add " + (X - HALF) + " " + (Z - HALF) + " " + (X + HALF) + " " + (Z + HALF));
		for (int i = 0; !world.getServer().computeOnServer(server -> loaded(server.overworld())); i++) {
			if (i > 2400) {
				throw new AssertionError("The platform's chunks never loaded");
			}
			context.waitTick();
		}
		world.getServer().runCommand("fill " + (X - HALF) + " " + Y + " " + (Z - HALF) + " " + (X + HALF) + " " + Y + " " + (Z + HALF) + " minecraft:grass_block");
		world.getServer().runCommand("setblock " + X + " " + (Y + 1) + " " + Z + " minecraft:glowstone");
		for (int[] at : new int[][] {{-8, -8}, {8, -8}, {-8, 8}, {8, 8}}) {
			world.getServer().runCommand("setblock " + (X + at[0]) + " " + (Y + 1) + " " + (Z + at[1]) + " minecraft:torch");
		}
		world.getServer().runCommand("tp @a " + X + " " + (Y + 2) + " " + (Z - 4));
		// The platform on the map, glowstone and all, before any picture of it.
		context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunk(X >> 4, Z >> 4) != null
			&& mc.level.getBlockState(new net.minecraft.core.BlockPos(X, Y + 1, Z)).is(net.minecraft.world.level.block.Blocks.GLOWSTONE), 1200);
		context.runOnClient(mc -> Settings.get().dayNight = Settings.DayNight.FOLLOW);
		openMap(context);

		// World time at noon: the sun, and L shows the night.
		check(wrong, context.computeOnClient(mc -> button(mc).isVisible()), "The day and night button should show on the sky view");
		hover(context);
		context.takeScreenshot("day-night-toggle-1-noon");
		press(context);
		check(wrong, setting(context) == Settings.DayNight.NIGHT, "L at noon should show the night, got " + setting(context));
		hover(context);
		context.takeScreenshot("day-night-toggle-2-night");
		// Again: back to World time, not Always day.
		press(context);
		check(wrong, setting(context) == Settings.DayNight.FOLLOW, "L again should go back to World time, got " + setting(context));

		// World time at midnight: a click on the button shows the day.
		world.getServer().runCommand("time set midnight");
		context.waitFor(mc -> mc.level.getSkyDarken() >= 10, 200);
		// The map eases into the night over a second and a half.
		context.waitTicks(60);
		DioramaClientTest.settle(context, 5);
		hover(context);
		context.takeScreenshot("day-night-toggle-3-midnight");
		click(context);
		check(wrong, setting(context) == Settings.DayNight.DAY, "The button at midnight should show the day, got " + setting(context));
		hover(context);
		context.takeScreenshot("day-night-toggle-4-midnight-day");
		click(context);
		check(wrong, setting(context) == Settings.DayNight.FOLLOW, "The button again should go back to World time, got " + setting(context));

		// A player who picked Always night in the settings comes back to it.
		context.runOnClient(mc -> Settings.get().dayNight = Settings.DayNight.NIGHT);
		press(context);
		check(wrong, setting(context) == Settings.DayNight.DAY, "L on Always night should show the day, got " + setting(context));
		press(context);
		check(wrong, setting(context) == Settings.DayNight.NIGHT, "L again should go back to Always night, got " + setting(context));

		// The switch is the setting, saved, and the minimap follows it: by day at midnight.
		press(context);
		context.setScreen(() -> null);
		Settings.DayNight saved = context.computeOnClient(mc -> Settings.reload().dayNight);
		check(wrong, saved == Settings.DayNight.DAY, "L should save Always day, the file has " + saved);
		context.waitTicks(5);
		float minimapNight = context.computeOnClient(mc -> NightLook.forView(MapSession.get().map(), TileKey.SURFACE));
		check(wrong, minimapNight == 0, "The minimap should be by day at midnight after L, its night is " + minimapNight);
		context.takeScreenshot("day-night-toggle-5-minimap-day");
		openMap(context);

		// In a cave view nothing gets dark: no button, and L does nothing.
		context.getInput().pressKey(InputConstants.KEY_C);
		context.waitTicks(5);
		boolean caves = context.computeOnClient(mc -> mc.gui.screen() instanceof MapScreen map && map.view() != null && map.view().layer() != TileKey.SURFACE);
		if (caves) {
			check(wrong, !context.computeOnClient(mc -> button(mc).isVisible()), "The day and night button should hide in a cave view");
			press(context);
			check(wrong, setting(context) == Settings.DayNight.DAY, "L in a cave view shouldn't change the setting, got " + setting(context));
		} else {
			wrong.add("C didn't switch to a cave view");
		}

		context.setScreen(() -> null);
		world.getServer().runCommand("forceload remove " + (X - HALF) + " " + (Z - HALF) + " " + (X + HALF) + " " + (Z + HALF));
		world.getServer().runCommand("tp @a " + home[0] + " " + home[1] + " " + home[2]);
		context.waitFor(mc -> mc.player.distanceToSqr(home[0], home[1], home[2]) < 4, 200);
		world.getServer().runCommand("time set noon");
		context.runOnClient(mc -> {
			Settings.get().dayNight = before;
			Settings.get().save();
		});
		if (!wrong.isEmpty()) {
			throw new AssertionError(String.join("; ", wrong));
		}
	}

	private static void openMap(ClientGameTestContext context) {
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(X, Z), Projection.v(X, Y, Z), 2.0, TileKey.SURFACE));
		DioramaClientTest.settle(context, 40);
	}

	private static Button button(net.minecraft.client.Minecraft mc) {
		return ((MapScreen) mc.gui.screen()).dayNightButton();
	}

	private static Settings.DayNight setting(ClientGameTestContext context) {
		return context.computeOnClient(mc -> Settings.get().dayNight);
	}

	private static void press(ClientGameTestContext context) {
		context.getInput().pressKey(InputConstants.KEY_L);
		context.waitTicks(5);
	}

	/** The mouse on the button, for its tooltip in the next picture. */
	private static void hover(ClientGameTestContext context) {
		double[] at = context.computeOnClient(mc -> {
			Button b = button(mc);
			double scale = mc.getWindow().getGuiScale();
			return new double[] {(b.getX() + b.getWidth() / 2.0) * scale, (b.getY() + b.getHeight() / 2.0) * scale};
		});
		context.getInput().setCursorPos(at[0], at[1]);
		context.waitTicks(3);
	}

	private static void click(ClientGameTestContext context) {
		hover(context);
		context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_LEFT);
		context.waitTicks(5);
	}

	private static void check(List<String> wrong, boolean right, String message) {
		if (!right) {
			wrong.add(message);
		}
	}

	private static boolean loaded(net.minecraft.server.level.ServerLevel level) {
		for (int cx = X - HALF >> 4; cx <= X + HALF >> 4; cx++) {
			for (int cz = Z - HALF >> 4; cz <= Z + HALF >> 4; cz++) {
				if (level.getChunkSource().getChunkNow(cx, cz) == null) {
					return false;
				}
			}
		}
		return true;
	}
}
