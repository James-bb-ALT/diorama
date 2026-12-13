package dev.diorama.test;

import dev.diorama.MapScreen;
import dev.diorama.Projection;
import dev.diorama.render.MapViewport;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointListScreen;
import dev.diorama.waypoint.WaypointStore;
import dev.diorama.waypoint.WorldProjection;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * Face ({@code face-waypoint}, issue #428): turning the camera to a waypoint instead of teleporting.
 * Used as a player would, with the player looking the other way each time: the waypoint list's
 * Face button, the Face line of a pin's menu on the map, and Face here on a spot of the map. Each
 * leaves the game with the waypoint's marker on the crosshair. A Nether waypoint can be faced from
 * the Overworld only once its folder shows here, and then at its spot here, at eight times its x and z.
 */
final class FaceWaypointTest {
	private static final String OVERWORLD = "minecraft:overworld";
	private static final String NETHER = "minecraft:the_nether";
	/** How far off the crosshair the marker may end up, in GUI pixels. */
	private static final float ON_CROSSHAIR = 2;

	private FaceWaypointTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("time set noon");
		context.waitFor(mc -> mc.player.onGround(), 600);
		BlockPos home = context.computeOnClient(mc -> mc.player.blockPosition());
		// Up on a pillar north-east, so Face has to turn the player round and tilt their head up.
		Waypoint lookout = new Waypoint("Lookout", home.getX() + 34, home.getY() + 9, home.getZ() - 21, OVERWORLD, 0xFF3355FF);
		world.getServer().runCommand("fill " + lookout.x + " " + home.getY() + " " + lookout.z + " " + lookout.x + " " + lookout.y + " " + lookout.z + " gold_block");
		context.runOnClient(mc -> WaypointStore.get().add(lookout));

		// The list's Face button.
		lookAway(context, world, home, lookout);
		context.takeScreenshot("face-1-looking-away");
		context.setScreen(() -> new WaypointListScreen(null));
		context.waitTicks(5);
		int[] row = context.computeOnClient(mc -> ((WaypointListScreen) mc.gui.screen()).rowCentre(lookout));
		if (row == null) {
			throw new AssertionError("Lookout has no row in view in the waypoint list");
		}
		DioramaClientTest.clickAtGui(context, row[0], row[1]);
		Button face = context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), "Face"));
		if (!face.isVisible() || !face.active) {
			throw new AssertionError("The selected row's Face button is " + (face.isVisible() ? "off" : "hidden"));
		}
		context.takeScreenshot("face-2-list");
		// Moved onto the button a frame before the click, as a hand does: the game turns the player by
		// the mouse's moves in the frame a screen closes in, and the cursor jumped there in no time would turn them.
		DioramaClientTest.clickWidget(context, face);
		context.waitTicks(3);
		facing(context, lookout.x, lookout.y, lookout.z, "the list's Face");
		DioramaClientTest.settle(context, 10);
		context.takeScreenshot("face-3-after-list");

		// A pin's menu on the map.
		lookAway(context, world, home, lookout);
		DioramaClientTest.openMapOnPlayer(context);
		DioramaClientTest.rightClickPin(context, new int[] {lookout.x, lookout.y, lookout.z});
		List<String> labels = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).menu().labels());
		if (labels.indexOf("Face") < 0 || labels.indexOf("Face") + 1 != labels.indexOf("Teleport")) {
			throw new AssertionError("The pin's menu should have Face just before Teleport: " + labels);
		}
		context.takeScreenshot("face-4-pin-menu");
		DioramaClientTest.clickMenu(context, "Face");
		facing(context, lookout.x, lookout.y, lookout.z, "the pin menu's Face");

		// Face here, on ground south-west of the player that has no waypoint.
		lookAway(context, world, home, lookout);
		DioramaClientTest.openMapOnPlayer(context);
		double[] at = context.computeOnClient(mc -> {
			MapViewport.View view = ((MapScreen) mc.gui.screen()).view();
			double u = mc.player.getBlockX() - 14 + 0.5;
			double v = Projection.v(mc.player.getY(), mc.player.getZ()) + 18;
			double scale = mc.getWindow().getGuiScale();
			return new double[] {view.screenX(u) * scale, view.screenY(v) * scale};
		});
		DioramaClientTest.rightClickAt(context, at[0], at[1]);
		int[] spot = DioramaClientTest.menuSpot(context);
		context.takeScreenshot("face-5-spot-menu");
		DioramaClientTest.clickMenu(context, "Face here");
		facing(context, spot[0], spot[1], spot[2], "Face here");
		DioramaClientTest.settle(context, 10);
		context.takeScreenshot("face-6-after-face-here");

		// Another dimension's waypoint: off until its folder shows here, then faced at its spot here.
		Waypoint hub = new Waypoint("Hub", Math.floorDiv(home.getX(), 8) + 3, home.getY() + 4, Math.floorDiv(home.getZ(), 8) + 4, NETHER, 0xFFFFC53D);
		context.runOnClient(mc -> WaypointStore.get().add(hub));
		lookAway(context, world, home, lookout);
		openFolder(context, NETHER, hub);
		if (context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), "Face").active)) {
			throw new AssertionError("Face is on for a Nether waypoint that doesn't show in the Overworld");
		}
		context.takeScreenshot("face-7-nether-off");
		context.runOnClient(mc -> WaypointStore.get().setShownIn(OVERWORLD, NETHER, true));
		openFolder(context, NETHER, hub);
		DioramaClientTest.clickWidget(context, context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), "Face")));
		context.waitTicks(3);
		facing(context, hub.x * 8, hub.y, hub.z * 8, "Face on the Nether's Hub");
		DioramaClientTest.settle(context, 10);
		context.takeScreenshot("face-8-after-nether-hub");

		context.runOnClient(mc -> {
			WaypointStore.get().setShownIn(OVERWORLD, NETHER, false);
			WaypointStore.get().remove(lookout);
			WaypointStore.get().remove(hub);
		});
		world.getServer().runCommand("fill " + lookout.x + " " + home.getY() + " " + lookout.z + " " + lookout.x + " " + lookout.y + " " + lookout.z + " air");
	}

	/** Back home, turned away from the Lookout and looking at the ground, with no screen open. */
	private static void lookAway(ClientGameTestContext context, TestSingleplayerContext world, BlockPos home, Waypoint lookout) {
		context.setScreen(() -> null);
		int awayX = 2 * home.getX() - lookout.x;
		int awayZ = 2 * home.getZ() - lookout.z;
		world.getServer().runCommand("tp @a " + home.getX() + " " + home.getY() + " " + home.getZ() + " facing " + awayX + " " + (home.getY() - 6) + " " + awayZ);
		context.waitFor(mc -> mc.player.blockPosition().closerThan(home, 1.5) && mc.player.getXRot() > 5, 200);
		DioramaClientTest.settle(context, 10);
	}

	/** The waypoint list on a dimension's folder, with {@code waypoint}'s row selected. */
	private static void openFolder(ClientGameTestContext context, String dimension, Waypoint waypoint) {
		context.setScreen(() -> {
			WaypointListScreen list = new WaypointListScreen(null);
			list.showDimension(dimension);
			return list;
		});
		context.waitTicks(5);
		int[] row = context.computeOnClient(mc -> ((WaypointListScreen) mc.gui.screen()).rowCentre(waypoint));
		if (row == null) {
			throw new AssertionError(waypoint.name + " has no row in view in the " + dimension + " folder");
		}
		DioramaClientTest.clickAtGui(context, row[0], row[1]);
	}

	/**
	 * Checks the game is back in the world with the marker of a waypoint at that block on the
	 * crosshair, as the player sees it: where the frame drawn puts the marker, a pixel or two at most
	 * from the middle of the screen.
	 */
	private static void facing(ClientGameTestContext context, int x, int y, int z, String what) {
		context.waitFor(mc -> mc.gui.screen() == null, 100);
		context.waitTicks(3);
		String off = context.computeOnClient(mc -> {
			float width = mc.getWindow().getGuiScaledWidth();
			float height = mc.getWindow().getGuiScaledHeight();
			float[] screen = WorldProjection.project(x + 0.5, y + 1.0, z + 0.5, width, height);
			if (screen == null) {
				return "behind the camera, looking " + look(mc);
			}
			double miss = Math.hypot(screen[0] - width / 2, screen[1] - height / 2);
			return miss <= ON_CROSSHAIR ? null : Math.round(miss) + " GUI pixels off the crosshair, looking " + look(mc);
		});
		if (off != null) {
			throw new AssertionError("After " + what + ", the marker at " + x + ", " + y + ", " + z + " is " + off);
		}
	}

	private static String look(Minecraft mc) {
		Vec3 eye = mc.player.getEyePosition();
		return "yaw " + Math.round(mc.player.getYRot()) + " pitch " + Math.round(mc.player.getXRot()) + " from " + Math.round(eye.x) + ", " + Math.round(eye.y) + ", " + Math.round(eye.z);
	}
}
