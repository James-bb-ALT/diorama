package dev.diorama.test;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.MapCoordinates;
import dev.diorama.MapScreen;
import dev.diorama.Projection;
import dev.diorama.bake.TileKey;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointStore;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;

/**
 * The map's Go to coordinates box ({@code go-to-coordinates}), used as a player would: the button,
 * coordinates typed or pasted, Enter. The view lands on the place, on mapped ground with the very
 * block in the middle of the screen though the text gave no height, and on land the map has never
 * seen. Text with no place in it says so and moves nothing, and while the box is open the map's
 * keys are letters. A waypoint's name lists the waypoints on the map with it in theirs, and the
 * view goes to the one picked with the keys or the mouse (#511).
 */
final class GoToCoordinatesTest {
	/** The flag for Ctrl held with a key: SDL's left Ctrl from 26.3, GLFW's before. */
	//? if >=26.3 {
	private static final int CONTROL = 64;
	/** The letter a shortcut is read by there: v, whatever key the layout has it on. */
	private static final int V_LETTER = 'v';
	//?} else {
	/*private static final int CONTROL = 2;
	private static final int V_LETTER = 0;
	*///?}

	/** {@code DIORAMA_GIF=1}: frames of a waypoint's name typed and picked, for a GIF. */
	private static final boolean GIF = "1".equals(System.getenv("DIORAMA_GIF"));
	private static int frames;

	private GoToCoordinatesTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		reads();
		world.getServer().runCommand("time set noon");
		context.waitFor(mc -> mc.player.onGround(), 600);
		// A flat patch, so the block asked for is one the map shows: behind a tree it would be hidden.
		BlockPos player = context.computeOnClient(mc -> mc.player.blockPosition());
		int px = player.getX();
		int py = player.getY();
		int pz = player.getZ();
		world.getServer().runCommand("fill " + (px - 12) + " " + py + " " + (pz - 12) + " " + (px + 12) + " " + (py + 12) + " " + (pz + 12) + " air");
		world.getServer().runCommand("fill " + (px - 12) + " " + (py - 1) + " " + (pz - 12) + " " + (px + 12) + " " + (py - 1) + " " + (pz + 12) + " grass_block");
		DioramaClientTest.settle(context, 40);
		DioramaClientTest.openMapOnPlayer(context);
		context.getInput().setCursorPos(0, 0);
		context.waitTicks(3);
		context.takeScreenshot("go-to-01-button");

		// Typed, without a height, on ground the map shows: the block lands in the middle of the screen.
		int x = px + 7;
		int z = pz - 5;
		clickGoButton(context);
		context.takeScreenshot("go-to-02-box");
		context.getInput().typeChars(x + ", " + z);
		context.waitTicks(3);
		context.takeScreenshot("go-to-03-typed");
		context.getInput().pressKey(InputConstants.KEY_RETURN);
		context.waitFor(mc -> {
			int[] mark = ((MapScreen) mc.gui.screen()).goMark();
			return mark != null && mark[3] == 1;
		}, 200);
		DioramaClientTest.settle(context, 10);
		context.takeScreenshot("go-to-04-arrived");
		int[] mark = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goMark());
		if (mark[0] != x || mark[1] != py || mark[2] != z) {
			throw new AssertionError("Typing " + x + ", " + z + " marked " + java.util.Arrays.toString(mark) + ", and the ground there is at " + py);
		}
		expectCentre(context, x, mark[1], z, "After typing " + x + ", " + z);
		if (context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goBox().isVisible())) {
			throw new AssertionError("The box stayed open after Enter took the view to the place");
		}
		// What the map itself says is in the middle of the screen: that column.
		double[] middle = context.computeOnClient(mc -> new double[] {mc.gui.screen().width * mc.getWindow().getGuiScale() / 2.0, mc.gui.screen().height * mc.getWindow().getGuiScale() / 2.0});
		DioramaClientTest.rightClickAt(context, middle[0], middle[1]);
		int[] spot = DioramaClientTest.menuSpot(context);
		context.takeScreenshot("go-to-05-menu-there");
		if (spot[0] != x || spot[2] != z) {
			throw new AssertionError("After going to " + x + ", " + z + " the block in the middle of the screen is " + spot[0] + ", " + spot[1] + ", " + spot[2]);
		}
		pressEscape(context);

		// Pasted, the line F3+C copies, far out where nothing is mapped: its own height is used as it is.
		context.runOnClient(mc -> mc.keyboardHandler.setClipboard("/execute in " + ((MapScreen) mc.gui.screen()).dimension() + " run tp @s 5000.50 80.00 -7000.50 90.00 0.00"));
		clickGoButton(context);
		// Ctrl+V. From 1.21.9 the key press itself says Ctrl is down, which the test's own key presses leave out.
		context.getInput().holdControl();
		//? if >=1.21.9 {
		context.runOnClient(mc -> mc.gui.screen().keyPressed(new net.minecraft.client.input.KeyEvent(InputConstants.KEY_V, V_LETTER, CONTROL, false)));
		//?} else {
		/*context.getInput().pressKey(InputConstants.KEY_V);
		*///?}
		context.getInput().releaseControl();
		context.waitTicks(3);
		String pasted = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goBox().getValue());
		if (!pasted.contains("5000.50 80.00 -7000.50")) {
			throw new AssertionError("Ctrl+V in the box left it with: " + pasted);
		}
		context.getInput().pressKey(InputConstants.KEY_RETURN);
		context.waitTicks(5);
		mark = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goMark());
		if (mark == null || mark[0] != 5000 || mark[1] != 80 || mark[2] != -7001 || mark[3] != 1) {
			throw new AssertionError("The pasted F3+C line marked " + java.util.Arrays.toString(mark));
		}
		expectCentre(context, 5000, 80, -7001, "After pasting the F3+C line");
		context.getInput().setCursorPos(0, 0);
		context.waitTicks(3);
		context.takeScreenshot("go-to-06-unexplored");

		// No height and nothing mapped there: the view still goes, to where most ground is.
		clickGoButton(context);
		context.getInput().typeChars("9000 -9000");
		context.getInput().pressKey(InputConstants.KEY_RETURN);
		context.waitTicks(10);
		mark = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goMark());
		if (mark == null || mark[0] != 9000 || mark[2] != -9000 || mark[3] != 0) {
			throw new AssertionError("9000 -9000 on unmapped land marked " + java.util.Arrays.toString(mark));
		}
		expectCentre(context, 9000, mark[1], -9000, "After typing 9000 -9000");

		// Text with no place in it: said above the box, which stays open, and the view stays put.
		double[] before = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).centre());
		clickGoButton(context);
		context.getInput().typeChars("my base");
		context.getInput().pressKey(InputConstants.KEY_RETURN);
		context.waitTicks(3);
		context.takeScreenshot("go-to-07-no-coordinates");
		String problem = context.computeOnClient(mc -> {
			MapScreen map = (MapScreen) mc.gui.screen();
			return map.goBox().isVisible() ? map.goProblem() : "box closed";
		});
		if (problem == null || !problem.startsWith("Nothing found")) {
			throw new AssertionError("Enter on text without coordinates: " + problem);
		}
		// The map's keys are letters while the box is open: C doesn't switch to caves, Space doesn't recenter.
		context.getInput().pressKey(InputConstants.KEY_C);
		context.getInput().pressKey(InputConstants.KEY_SPACE);
		context.waitTicks(3);
		double[] after = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).centre());
		int layer = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).view().layer());
		if (layer != TileKey.SURFACE || after[0] != before[0] || after[1] != before[1]) {
			throw new AssertionError("C and Space acted on the map while the coordinates box was open");
		}
		// Esc puts the box away and leaves the map open.
		pressEscape(context);
		context.runOnClient(mc -> {
			if (!(mc.gui.screen() instanceof MapScreen map) || map.goBox().isVisible()) {
				throw new AssertionError("Esc with the coordinates box open didn't just close the box");
			}
		});

		// A place in a dimension with no map: said above the open box, and the view stays.
		clickGoButton(context);
		context.getInput().typeChars("/execute in diorama:nowhere run tp @s 1.5 70.0 2.5 0.0 0.0");
		context.getInput().pressKey(InputConstants.KEY_RETURN);
		context.waitTicks(3);
		context.getInput().setCursorPos(0, 0);
		context.waitTicks(3);
		context.takeScreenshot("go-to-08-no-map");
		String noMap = context.computeOnClient(mc -> {
			MapScreen map = (MapScreen) mc.gui.screen();
			return map.goBox().isVisible() ? map.goProblem() : "box closed";
		});
		after = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).centre());
		if (noMap == null || !noMap.startsWith("No map of") || after[0] != before[0] || after[1] != before[1]) {
			throw new AssertionError("Going to a dimension that has no map said: " + noMap);
		}
		pressEscape(context);

		// The mark is still there after a visit to another screen and back.
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).goTo("300 70 300"));
		context.runOnClient(mc -> {
			MapScreen map = (MapScreen) mc.gui.screen();
			mc.gui.setScreen(new dev.diorama.SettingsScreen(map));
			mc.gui.setScreen(map);
		});
		context.waitTicks(3);
		mark = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goMark());
		if (mark == null || mark[0] != 300) {
			throw new AssertionError("The mark was gone after opening Settings over the map and coming back");
		}

		waypointNames(context, px, py, pz);
		context.setScreen(() -> null);
	}

	/**
	 * A waypoint's name typed in: the box lists the waypoints on this map with it in their name, the
	 * name starting with it first, and Down, Enter, a click and Tab go to one. Each letter typed picks
	 * the best match again. Another dimension's waypoint isn't offered, and coordinates are never
	 * taken for a name.
	 */
	private static void waypointNames(ClientGameTestContext context, int px, int py, int pz) {
		List<Waypoint> made = context.computeOnClient(mc -> {
			WaypointStore store = WaypointStore.get();
			String here = ((MapScreen) mc.gui.screen()).dimension();
			List<Waypoint> out = List.of(
				new Waypoint("Back Base", px + 9, py, pz + 9, here, Waypoint.PALETTE[2]),
				new Waypoint("Base Camp", px - 8, py, pz + 6, here, Waypoint.PALETTE[4]),
				new Waypoint("Nether Base", 10, 70, 10, "minecraft:the_nether", Waypoint.PALETTE[0]),
				// A name that reads as coordinates.
				new Waypoint("120 64", px + 5, py, pz - 9, here, Waypoint.PALETTE[5]));
			out.forEach(store::add);
			return out;
		});
		try {
			// Back over the player, where the map is drawn.
			context.getInput().pressKey(InputConstants.KEY_SPACE);
			DioramaClientTest.settle(context, 10);
			context.getInput().setCursorPos(0, 0);
			frame(context, 3);
			clickGoButton(context);
			context.getInput().setCursorPos(0, 0);
			frame(context, 2);
			for (char letter : "base".toCharArray()) {
				context.getInput().typeChars(String.valueOf(letter));
				frame(context, 2);
			}
			context.waitTicks(3);
			context.takeScreenshot("go-to-09-waypoint-names");
			List<String> offered = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goSuggestions());
			if (!offered.equals(List.of("Base Camp", "Back Base"))) {
				throw new AssertionError("Typing base offered " + offered + ", not Base Camp then Back Base");
			}
			context.getInput().pressKey(InputConstants.KEY_DOWN);
			frame(context, 3);
			context.getInput().pressKey(InputConstants.KEY_RETURN);
			context.waitTicks(3);
			expectWaypoint(context, made.get(0), "Down and Enter after typing base");
			frame(context, 6);
			context.getInput().setCursorPos(0, 0);
			DioramaClientTest.settle(context, 10);
			context.takeScreenshot("go-to-10-at-waypoint");

			// Back Base is the best match for b and ba, Base Camp for bas: Enter goes to the best for the whole text.
			clickGoButton(context);
			for (char letter : "base".toCharArray()) {
				context.getInput().typeChars(String.valueOf(letter));
				context.waitTicks(1);
			}
			context.getInput().pressKey(InputConstants.KEY_RETURN);
			context.waitTicks(3);
			expectWaypoint(context, made.get(1), "Enter after typing base letter by letter");

			// A click on the row.
			clickGoButton(context);
			context.getInput().typeChars("camp");
			context.waitTicks(3);
			float[] row = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goSuggestionCentre(0));
			DioramaClientTest.clickAtGui(context, row[0], row[1]);
			context.waitTicks(3);
			expectWaypoint(context, made.get(1), "Clicking Base Camp in the list");

			// Tab writes the name in the box, which keeps the keys, and Enter goes there.
			clickGoButton(context);
			context.getInput().typeChars("bac");
			context.getInput().pressKey(InputConstants.KEY_TAB);
			context.waitTicks(2);
			context.runOnClient(mc -> {
				MapScreen map = (MapScreen) mc.gui.screen();
				if (!map.goBox().getValue().equals("Back Base") || map.getFocused() != map.goBox()) {
					throw new AssertionError("Tab after bac left the box with " + map.goBox().getValue() + ", focused " + (map.getFocused() == map.goBox()));
				}
			});
			context.getInput().pressKey(InputConstants.KEY_RETURN);
			context.waitTicks(3);
			expectWaypoint(context, made.get(0), "Tab and Enter after typing bac");

			// Coordinates are the place, whatever a waypoint is called: nothing is offered for them, and
			// Enter goes to X 120, Z 64, not to the waypoint called that.
			clickGoButton(context);
			context.getInput().typeChars("120 64");
			context.waitTicks(2);
			List<String> forNumbers = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goSuggestions());
			if (!forNumbers.isEmpty()) {
				throw new AssertionError("Coordinates offered waypoints: " + forNumbers);
			}
			context.getInput().pressKey(InputConstants.KEY_RETURN);
			context.waitTicks(3);
			int[] typed = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goMark());
			if (typed == null || typed[0] != 120 || typed[2] != 64) {
				throw new AssertionError("120 64 typed went to " + java.util.Arrays.toString(typed) + ", not X 120, Z 64");
			}
			// That waypoint picked with Tab is the waypoint, though the box then says 120 64.
			clickGoButton(context);
			context.getInput().typeChars("120");
			context.getInput().pressKey(InputConstants.KEY_TAB);
			context.getInput().pressKey(InputConstants.KEY_RETURN);
			context.waitTicks(3);
			expectWaypoint(context, made.get(3), "Tab and Enter on the waypoint called 120 64");
		} finally {
			context.runOnClient(mc -> made.forEach(WaypointStore.get()::remove));
		}
	}

	/** Under {@link #GIF}, {@code count} frames a few ticks apart. */
	private static void frame(ClientGameTestContext context, int count) {
		for (int i = 0; GIF && i < count; i++) {
			context.waitTicks(3);
			context.takeScreenshot(String.format("go-to-gif-%02d", frames++));
		}
	}

	/** The view went to the waypoint, marked with its own height, and the box is put away. */
	private static void expectWaypoint(ClientGameTestContext context, Waypoint waypoint, String when) {
		int[] mark = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goMark());
		if (mark == null || mark[0] != waypoint.x || mark[1] != waypoint.y || mark[2] != waypoint.z || mark[3] != 1) {
			throw new AssertionError(when + " marked " + java.util.Arrays.toString(mark) + ", not " + waypoint.name + " at " + waypoint.x + ", " + waypoint.y + ", " + waypoint.z);
		}
		expectCentre(context, waypoint.x, waypoint.y, waypoint.z, when);
		if (context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).goBox().isVisible())) {
			throw new AssertionError(when + " left the box open");
		}
	}

	private static void clickGoButton(ClientGameTestContext context) {
		double[] at = context.computeOnClient(mc -> {
			MapScreen map = (MapScreen) mc.gui.screen();
			double scale = mc.getWindow().getGuiScale();
			return new double[] {(map.goButton().getX() + 10) * scale, (map.goButton().getY() + 10) * scale};
		});
		DioramaClientTest.moveCursor(context, at[0], at[1]);
		context.getInput().pressMouse(InputConstants.MOUSE_BUTTON_LEFT);
		// At once, before a frame is drawn: the first key after the click is the box's.
		context.runOnClient(mc -> {
			MapScreen map = (MapScreen) mc.gui.screen();
			if (!map.goBox().isVisible() || map.getFocused() != map.goBox()) {
				throw new AssertionError("Clicking Go to coordinates didn't open its box ready to type in");
			}
		});
	}

	private static void pressEscape(ClientGameTestContext context) {
		//? if >=1.21.9 {
		context.runOnClient(mc -> mc.gui.screen().keyPressed(new net.minecraft.client.input.KeyEvent(InputConstants.KEY_ESCAPE, 0, 0, false)));
		//?} else {
		/*context.runOnClient(mc -> mc.gui.screen().keyPressed(InputConstants.KEY_ESCAPE, 0, 0));
		*///?}
		context.waitTicks(2);
	}

	private static void expectCentre(ClientGameTestContext context, int x, int y, int z, String when) {
		double[] centre = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).centre());
		double u = Projection.u(x + 0.5, z + 0.5);
		double v = Projection.v(x + 0.5, y, z + 0.5);
		if (Math.abs(centre[0] - u) > 1e-6 || Math.abs(centre[1] - v) > 1e-6) {
			throw new AssertionError(when + " the view's middle is " + centre[0] + ", " + centre[1] + ", not " + u + ", " + v + " (" + x + ", " + y + ", " + z + ")");
		}
	}

	/** Every shape of coordinates the box reads, and text it must leave alone. */
	private static void reads() {
		read("120 -340", 120, null, -340, null);
		read("120, 64, -340", 120, 64, -340, null);
		read("120 64 -340", 120, 64, -340, null);
		read("[120, 64, -340]", 120, 64, -340, null);
		read("  -12,7  ", -12, null, 7, null);
		read("x: 120, z: -340", 120, null, -340, null);
		read("X=120 Y=64 Z=-340", 120, 64, -340, null);
		read("Z: -340 X: 120", 120, null, -340, null);
		read("[name:\"Base\", x:120, y:64, z:-340, dim:minecraft:the_nether]", 120, 64, -340, "minecraft:the_nether");
		read("/tp 120 64 -340", 120, 64, -340, null);
		read("/tp @s 120 64 -340", 120, 64, -340, null);
		read("/execute in minecraft:overworld run tp @s 120.50 64.00 -340.50 90.00 0.00", 120, 64, -341, "minecraft:overworld");
		read("<Alex> xaero-waypoint:Base:B:120:64:-340:5:false:0:Internal-the-nether-waypoints", 120, 64, -340, "minecraft:the_nether");
		read("xaero-waypoint:Base:B:120:~:-340:5:false:0:Internal-overworld-waypoints", 120, null, -340, "minecraft:overworld");
		read("120.9 -0.5", 120, null, -1, null);
		// VoxelMap's line, with its name out of quotes, and Charted's.
		read("[name:Base x:200, x:120, y:64, z:-340, dim:minecraft:the_nether, icon:skull]", 120, 64, -340, "minecraft:the_nether");
		read("<Alex> Base: 120 64 -340 (nether, #d24c4c)", 120, 64, -340, "minecraft:the_nether");
		read("Base: 120 -340 (#d24c4c)", 120, null, -340, "minecraft:overworld");
		read("Base: 120 64 -340 (icon:castle)", 120, 64, -340, "minecraft:overworld");
		// A name in quotes is no place to look for coordinates.
		read("[name:\"Base x:200\", x:120, y:80, z:-340, dim:minecraft:the_nether]", 120, 80, -340, "minecraft:the_nether");
		read("[name:\"Y64 Base 7\", x:120, y:80, z:-340]", 120, 80, -340, null);
		// The game reads a dimension without a namespace as its own.
		read("/execute in the_nether run tp @s 120 64 -340", 120, 64, -340, "minecraft:the_nether");
		read("/minecraft:tp 120 64 -340", 120, 64, -340, null);
		read("x:120 z:-340 dim:the_nether", 120, null, -340, "minecraft:the_nether");
		read("[name:\"xaero-waypoint:Base:B:120:64:-340:5:false:0:Internal-the-nether-waypoints\", x:1, y:2, z:3, dim:minecraft:overworld]", 1, 2, 3, "minecraft:overworld");
		read("[name:\"Base \\\" x:200\", x:120, y:80, z:-340]", 120, 80, -340, null);
		for (String none : new String[] {"", "   ", "my base", "120", "1 2 3 4", "40000000 0", "0 99999 0", "minecraft:overworld", "x: 5",
			"/tp @s ~ 64 -340", "/tp @s ^1 ^2 ^3", "/tp Alex 12 40", "/teleport ~5 ~ ~-5", "/minecraft:teleport @s ~ 64 -340", "~ 64 -340",
			"/tp Alex Steve", "/tp @e[type=cow, limit=1] 1 2 3", "[name:\"Base, x:200, z:5",
			// A sentence, two places at once, a command that goes somewhere else than its numbers say: the whole text has to be the place.
			"Meet at 120, 64, -340.", "Base x: 120 z: -340. Portal x: 800 z: 950", "x: 1 x: 2 z: 3",
			"/execute in minecraft:the_nether at @s run tp @s 120 64 -340", "/execute as @s in minecraft:the_nether run tp @s 120 64 -340",
			"/tp 12345 120 64 -340", "/tp @e[name=\"Base 5\"] 120 64 -340", "Base: 120 64 -340", "Base: 120 64 -340 (soon)",
			"Chunk bounds: 120 64 -340 128 (nether)", "Meet at [x:120, y:64, z:-340] or [x:500, y:60, z:900]"}) {
			MapCoordinates.Place place = MapCoordinates.parse(none);
			if (place != null) {
				throw new AssertionError("\"" + none + "\" was read as " + place);
			}
		}
	}

	private static void read(String text, int x, Integer y, int z, String dimension) {
		MapCoordinates.Place expected = new MapCoordinates.Place(x, y, z, dimension);
		MapCoordinates.Place place = MapCoordinates.parse(text);
		if (!expected.equals(place)) {
			throw new AssertionError("\"" + text + "\" was read as " + place + ", not " + expected);
		}
	}
}
