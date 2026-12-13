package dev.diorama.test;

import dev.diorama.MapScreen;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.SettingsScreen;
import dev.diorama.render.MapViewport;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointEditScreen;
import dev.diorama.waypoint.WaypointListScreen;
import dev.diorama.waypoint.WaypointStore;
import java.util.List;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;

/**
 * Teleportation off ({@code teleport-off}): a player who may use /tp, first with the setting on, where
 * the waypoint list, the waypoint editor, a pin's menu and a spot's menu all offer Teleport; then with
 * Settings &gt; Waypoints &gt; Teleportation unticked as a player would, where none of them does.
 * The server's lock ({@code teleport-allowed=false}) is checked the same way in {@link ServerLocksTest}.
 */
final class TeleportOffTest {
	/** Settings' Waypoints tab. */
	static final int WAYPOINTS_TAB = 3;

	private TeleportOffTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("time set noon");
		context.waitFor(mc -> mc.player.onGround(), 600);
		context.runOnClient(mc -> {
			Settings.get().allowTeleport = true;
			Settings.get().save();
		});
		Waypoint camp = camp(context);

		offered(context, camp, true, "teleport-on");

		// Unticked in Settings, as a player would.
		context.setScreen(() -> new SettingsScreen(null));
		context.waitTicks(5);
		context.runOnClient(mc -> ((SettingsScreen) mc.gui.screen()).selectTab(WAYPOINTS_TAB));
		context.waitTicks(5);
		String label = net.minecraft.network.chat.Component.translatable("diorama.settings.teleportation").getString();
		AbstractWidget box = context.computeOnClient(mc -> {
			AbstractWidget widget = DioramaClientTest.widget(mc, label);
			if (widget == null || !widget.active) {
				throw new AssertionError("No active " + label + " checkbox on Settings' Waypoints tab");
			}
			DioramaClientTest.revealSetting(mc, widget);
			return widget;
		});
		DioramaClientTest.clickWidget(context, box);
		context.waitTicks(5);
		if (context.computeOnClient(mc -> Settings.get().allowTeleport)) {
			throw new AssertionError("Clicking " + label + " didn't turn teleporting off");
		}
		context.takeScreenshot("teleport-off-settings");
		context.setScreen(() -> null);

		offered(context, camp, false, "teleport-off");

		context.runOnClient(mc -> {
			Settings.get().allowTeleport = true;
			Settings.get().save();
			WaypointStore.get().remove(camp);
		});
	}

	/** A waypoint a few blocks from the player, on the ground, where the map shows its pin. */
	static Waypoint camp(ClientGameTestContext context) {
		BlockPos home = context.computeOnClient(mc -> mc.player.blockPosition());
		Waypoint camp = new Waypoint("Camp", home.getX() + 6, home.getY(), home.getZ() - 5, "minecraft:overworld", 0xFF3355FF);
		context.runOnClient(mc -> WaypointStore.get().add(camp));
		return camp;
	}

	/**
	 * Checks whether Teleport is {@code expected} in the waypoint list's selected row, the waypoint
	 * editor, the pin's menu on the map and a spot's menu, photographing each as {@code name}-*.
	 */
	static void offered(ClientGameTestContext context, Waypoint camp, boolean expected, String name) {
		List<String> wrong = new java.util.ArrayList<>();

		context.setScreen(() -> new WaypointListScreen(null));
		context.waitTicks(5);
		int[] row = context.computeOnClient(mc -> ((WaypointListScreen) mc.gui.screen()).rowCentre(camp));
		if (row == null) {
			throw new AssertionError("Camp has no row in view in the waypoint list");
		}
		DioramaClientTest.clickAtGui(context, row[0], row[1]);
		context.waitTicks(3);
		Button face = context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), "Face"));
		if (!face.isVisible()) {
			throw new AssertionError("Camp's row isn't selected: no Face button shows");
		}
		boolean listed = context.computeOnClient(mc -> shows(mc.gui.screen(), "Teleport"));
		if (listed != expected) {
			wrong.add("the list's row " + (listed ? "has" : "has no") + " Teleport");
		}
		context.takeScreenshot(name + "-list");

		context.setScreen(() -> new WaypointEditScreen(null, camp, false));
		context.waitTicks(5);
		boolean edited = context.computeOnClient(mc -> shows(mc.gui.screen(), "Teleport"));
		if (edited != expected) {
			wrong.add("the editor " + (edited ? "has" : "has no") + " Teleport");
		}
		context.takeScreenshot(name + "-editor");

		DioramaClientTest.openMapOnPlayer(context);
		DioramaClientTest.rightClickPin(context, new int[] {camp.x, camp.y, camp.z});
		List<String> pin = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).menu().labels());
		if (pin.contains("Teleport") != expected) {
			wrong.add("the pin's menu is " + pin);
		}
		context.takeScreenshot(name + "-pin-menu");

		DioramaClientTest.openMapOnPlayer(context);
		double[] at = context.computeOnClient(mc -> {
			MapViewport.View view = ((MapScreen) mc.gui.screen()).view();
			// Through the map's facing: the facing section, run before this one, leaves it east.
			double u = Projection.u(mc.player.getBlockX(), mc.player.getBlockZ()) - 9 + 0.5;
			double v = Projection.v(mc.player.getBlockX(), mc.player.getY(), mc.player.getZ()) + 12;
			double scale = mc.getWindow().getGuiScale();
			return new double[] {view.screenX(u) * scale, view.screenY(v) * scale};
		});
		DioramaClientTest.rightClickAt(context, at[0], at[1]);
		List<String> spot = context.computeOnClient(mc -> ((MapScreen) mc.gui.screen()).menu().labels());
		if (spot.contains("Teleport here") != expected) {
			wrong.add("the spot's menu is " + spot);
		}
		if (!spot.contains("Face here")) {
			wrong.add("the spot's menu lost Face here: " + spot);
		}
		context.takeScreenshot(name + "-spot-menu");
		context.setScreen(() -> null);

		if (!wrong.isEmpty()) {
			throw new AssertionError("Teleporting " + (expected ? "on" : "off") + " (" + name + "), but " + String.join("; ", wrong));
		}
	}

	/** Whether the screen shows a widget with this label. */
	private static boolean shows(Screen screen, String label) {
		for (GuiEventListener child : screen.children()) {
			if (child instanceof AbstractWidget widget && widget.isVisible() && widget.getMessage().getString().equals(label)) {
				return true;
			}
		}
		return false;
	}
}
