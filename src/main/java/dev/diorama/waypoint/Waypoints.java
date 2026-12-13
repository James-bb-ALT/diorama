package dev.diorama.waypoint;

import dev.diorama.MapSession;
import dev.diorama.ServerRules;
import dev.diorama.Settings;
import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.jspecify.annotations.Nullable;

/** Making waypoints (where the player stands, at a picked spot, where they die) and going to them. */
public final class Waypoints {

	private Waypoints() {
	}

	public static @Nullable String dimension() {
		Minecraft mc = Minecraft.getInstance();
		return mc.level == null ? null : mc.level.dimension().identifier().toString();
	}

	/** A new, unsaved waypoint where the player stands, or at who they're watching through. */
	public static @Nullable Waypoint atPlayer() {
		Entity viewer = MapSession.viewer();
		String dimension = dimension();
		return viewer == null || dimension == null ? null : at(viewer.blockPosition(), dimension);
	}

	/** A new, unsaved waypoint at a block position, named and coloured so the next one differs. */
	public static @Nullable Waypoint at(BlockPos pos, String dimension) {
		WaypointStore store = WaypointStore.get();
		if (store == null) {
			return null;
		}
		int count = store.all().size() + 1;
		return new Waypoint("Waypoint " + count, pos.getX(), pos.getY(), pos.getZ(), dimension, freshColor());
	}

	/** A fresh random colour for a new waypoint, never close to the last waypoint's. */
	public static int freshColor() {
		WaypointStore store = WaypointStore.get();
		List<Waypoint> all = store == null ? List.of() : store.all();
		return WaypointColours.random(all.isEmpty() ? 0 : all.get(all.size() - 1).color);
	}

	/** A dimension's name for its folder: Overworld, Nether, End, or the id's path for a modded one. */
	public static net.minecraft.network.chat.Component dimensionName(String dimension) {
		return switch (dimension) {
			case "minecraft:overworld" -> net.minecraft.network.chat.Component.translatable("diorama.folder.overworld");
			case "minecraft:the_nether" -> net.minecraft.network.chat.Component.translatable("diorama.folder.nether");
			case "minecraft:the_end" -> net.minecraft.network.chat.Component.translatable("diorama.folder.end");
			default -> {
				String path = dimension.substring(dimension.indexOf(':') + 1).replace('_', ' ').replace('/', ' ');
				yield net.minecraft.network.chat.Component.literal(path.isEmpty() ? dimension : Character.toUpperCase(path.charAt(0)) + path.substring(1));
			}
		};
	}

	/** Adds a temporary waypoint at a block position: no editor, and it's never saved. */
	public static void addTemporary(BlockPos pos, String dimension) {
		WaypointStore store = WaypointStore.get();
		if (store == null) {
			return;
		}
		String name = net.minecraft.network.chat.Component.translatable("diorama.waypoint.temporary").getString();
		Waypoint temporary = new Waypoint(name, pos.getX(), pos.getY(), pos.getZ(), dimension, 0xFFFFFFFF);
		temporary.kind = Waypoint.Kind.TEMPORARY;
		// Everywhere, whatever new waypoints are set to: it's a spot to head for now, beam and all.
		store.add(temporary);
	}

	/**
	 * Whether Diorama offers teleporting at all: the player's Teleportation setting is on and the
	 * server doesn't turn it off. Off, Teleport is left out of every list and menu, as Add waypoint
	 * is with its setting off, rather than greyed out like a teleport the player may not use here.
	 */
	public static boolean teleportOn() {
		return Settings.get().allowTeleport && ServerRules.teleportAllowed();
	}

	/**
	 * The server only sends the commands a player may use, so teleporting is offered when it sent
	 * the teleport command's first word.
	 */
	public static boolean canTeleport() {
		return teleportOn() && mayUse(Settings.get().teleportCommand);
	}

	/**
	 * Whether teleporting into a dimension is on offer. To another one, the teleport is run through
	 * {@code /execute in}, as Xaero's World Map does. That only suits {@code /tp}: nothing says a
	 * server's own teleport command would still work through it, or take the player's dimension along.
	 * The server has to have the dimension, too: a waypoint can outlive one.
	 */
	public static boolean canTeleport(String dimension) {
		if (dimension.equals(dimension())) {
			return canTeleport();
		}
		var connection = Minecraft.getInstance().getConnection();
		if (connection == null || !Settings.get().teleportCommand.equals(Settings.DEFAULT_TELEPORT_COMMAND) || !canTeleport()) {
			return false;
		}
		var execute = serverCommands(connection).getChild("execute");
		return execute != null && execute.getChild("in") != null
			&& connection.levels().stream().anyMatch(level -> level.identifier().toString().equals(dimension));
	}

	private static boolean mayUse(String command) {
		var connection = Minecraft.getInstance().getConnection();
		return connection != null && serverCommands(connection).getChild(command.split(" ", 2)[0]) != null;
	}

	/** The commands the server lets the player use, as it sent them. */
	public static com.mojang.brigadier.tree.RootCommandNode<?> serverCommands(net.minecraft.client.multiplayer.ClientPacketListener connection) {
		//? if >=26.4 {
		// From 26.4 the client keeps them in a SuggestionBox, which doesn't hand its tree out.
		try {
			if (dispatcher == null) {
				java.lang.reflect.Field field = net.minecraft.commands.CommandBox.class.getDeclaredField("dispatcher");
				field.setAccessible(true);
				dispatcher = field;
			}
			return ((com.mojang.brigadier.CommandDispatcher<?>) dispatcher.get(connection.commandSuggestions())).getRoot();
		} catch (ReflectiveOperationException | RuntimeException e) {
			return new com.mojang.brigadier.tree.RootCommandNode<>();
		}
		//?} else {
		/*return connection.getCommands().getRoot();
		*///?}
	}
	//? if >=26.4 {
	private static java.lang.reflect.@Nullable Field dispatcher;
	//?}

	/** Sends the player's teleport command, {@code /tp} unless they changed it, to a block position in a dimension. */
	public static void teleport(String dimension, int x, int y, int z) {
		LocalPlayer player = Minecraft.getInstance().player;
		String command = (dimension.equals(dimension()) ? "" : "execute in " + dimension + " run ") + Settings.get().teleportCommand
			.replace("{x}", Integer.toString(x))
			.replace("{y}", Integer.toString(y))
			.replace("{z}", Integer.toString(z));
		// The command packet holds 256 characters; a longer one throws instead of sending. A menu
		// left open while the server's lock came in can still be clicked, so that's checked here too.
		if (player != null && command.length() <= 256 && teleportOn()) {
			player.connection.sendCommand(command);
		}
	}

	/**
	 * Where a waypoint stands in the player's dimension: the waypoint itself in its own dimension,
	 * the copy at this dimension's coordinates for one of a dimension shown here too
	 * ({@link WaypointStore#shownIn}), else null.
	 */
	public static @Nullable Waypoint standingHere(Waypoint waypoint) {
		String here = dimension();
		WaypointStore store = WaypointStore.get();
		if (here == null || store == null) {
			return null;
		}
		if (waypoint.dimension.equals(here)) {
			return waypoint;
		}
		for (Waypoint shown : store.shownIn(here)) {
			if (shown.original != null && shown.id.equals(waypoint.id)) {
				return shown;
			}
		}
		return null;
	}

	/** Whether the camera is the player's own, to turn: not someone they're spectating through. */
	public static boolean canFace() {
		Minecraft mc = Minecraft.getInstance();
		return mc.player != null && mc.getCameraEntity() == mc.player;
	}

	/**
	 * Turns the player to look at the spot a waypoint at a block position has its marker in the
	 * world, the shortest way round, as moving the mouse would: a way out found without teleporting
	 * (issue #428). Right above or below it, the player looks straight up or down and keeps their heading.
	 */
	public static void face(int x, int y, int z) {
		// Checked again here: a menu offering Face may have stayed open since the server put the camera on someone else.
		if (!canFace()) {
			return;
		}
		LocalPlayer player = Minecraft.getInstance().player;
		// The marker's spot, as WaypointHud draws it: the middle of the block's top.
		var eye = player.getEyePosition();
		double dx = x + 0.5 - eye.x;
		double dy = y + 1.0 - eye.y;
		double dz = z + 0.5 - eye.z;
		double flat = Math.sqrt(dx * dx + dz * dz);
		float yaw = player.getYRot();
		if (flat > 1.0E-3) {
			yaw += net.minecraft.util.Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz)) - yaw);
		}
		float pitch = flat > 1.0E-3 || Math.abs(dy) > 1.0E-3 ? (float) -Math.toDegrees(Math.atan2(dy, flat)) : player.getXRot();
		player.setYRot(yaw);
		player.setXRot(pitch);
		// Snapped: the frame after doesn't swing over from where the player was looking.
		player.yRotO = yaw;
		player.xRotO = pitch;
	}

	private static boolean wasSleeping;

	/**
	 * Keeps a bed waypoint where the player last lay down to sleep, one per dimension, moved when
	 * they sleep somewhere else. Lying down is what the client sees of the server setting their
	 * respawn point, on any bed that sets one. Called every tick.
	 */
	public static void watchSleep(Minecraft mc) {
		LocalPlayer player = mc.player;
		boolean sleeping = player != null && player.isSleeping();
		if (sleeping && !wasSleeping && Settings.get().bedMarkers) {
			// On joining a server the world may not be known yet; until it is, try again each tick.
			sleeping = player.getSleepingPos().map(Waypoints::slept).orElse(true);
		}
		wasSleeping = sleeping;
	}

	/** Puts the bed pin on a bed; false if there's no world to keep it in yet. */
	private static boolean slept(BlockPos pos) {
		WaypointStore store = WaypointStore.get();
		String dimension = dimension();
		if (store == null || dimension == null) {
			return false;
		}
		//? if >=26.3 {
		// A straw bed is for a night away: the respawn point stays where it was, and so does the pin.
		var level = Minecraft.getInstance().level;
		if (level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.AbstractBedBlock bed && bed.getBedRule(level, pos).canSetSpawn() == net.minecraft.world.attribute.BedRule.Rule.NEVER) {
			return true;
		}
		//?}
		for (Waypoint waypoint : store.in(dimension)) {
			if (waypoint.kind == Waypoint.Kind.BED) {
				waypoint.x = pos.getX();
				waypoint.y = pos.getY();
				waypoint.z = pos.getZ();
				store.changed();
				return true;
			}
		}
		Waypoint bed = new Waypoint(Waypoint.BED_NAME, pos.getX(), pos.getY(), pos.getZ(), dimension, 0xFFE5484D);
		bed.kind = Waypoint.Kind.BED;
		bed.icon = dev.diorama.render.WaypointIcons.BED;
		store.add(bed);
		return true;
	}

	/** How close the player has to come back to a death marker to remove it: Xaero's Minimap's distance. */
	public static final double DEATH_REACHED = 4;
	/** A new death marker is left alone this long, as in Xaero's Minimap, so respawning on the spot doesn't take it at once. */
	private static final long DEATH_GRACE_MS = 5000;

	/**
	 * Removes the death markers the player has come back to, unless they hid them: those in their
	 * dimension on the map in use. Called every tick.
	 */
	public static void watchDeaths(Minecraft mc) {
		LocalPlayer player = mc.player;
		// While the death screen is up, the player still stands where they died. With any screen open
		// it waits, so a pin doesn't go from under its editor or the waypoint list.
		Settings settings = Settings.get();
		if (player == null || !player.isAlive() || mc.gui.screen() != null || !settings.removeReachedDeaths) {
			return;
		}
		WaypointStore store = WaypointStore.get();
		String dimension = dimension();
		if (store == null || dimension == null) {
			return;
		}
		long now = System.currentTimeMillis();
		for (Waypoint waypoint : store.all()) {
			// Reached only where it can be seen on the way, as in Xaero's: in the world or on the minimap.
			boolean seen = (settings.waypointsInWorld && store.shownOn(waypoint, Waypoint.Surface.WORLD))
				|| (settings.minimap && settings.waypointsOnMap && store.shownOn(waypoint, Waypoint.Surface.MINIMAP));
			if (waypoint.kind == Waypoint.Kind.DEATH && waypoint.dimension.equals(dimension) && now - waypoint.created > DEATH_GRACE_MS
				&& seen && waypoint.distanceTo(player.getX(), player.getY(), player.getZ()) < DEATH_REACHED) {
				store.remove(waypoint);
			}
		}
	}

	/** Adds a death marker where the player stands. Called when the server reports their death. */
	public static void died(LocalPlayer player) {
		if (!Settings.get().deathMarkers) {
			return;
		}
		WaypointStore store = WaypointStore.get();
		String dimension = dimension();
		if (store == null || dimension == null) {
			return;
		}
		BlockPos pos = player.blockPosition();
		Waypoint death = new Waypoint(Waypoint.deathName(LocalTime.now()), pos.getX(), pos.getY(), pos.getZ(), dimension, 0xFF60646C);
		death.kind = Waypoint.Kind.DEATH;
		store.add(death);
	}
}
