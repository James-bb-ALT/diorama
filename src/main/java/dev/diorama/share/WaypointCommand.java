package dev.diorama.share;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.arguments.StringArgument;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.tree.CommandNode;
import java.util.List;
import java.util.Locale;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

/**
 * {@code /diorama-server waypoint add|remove|list}, for operators: the waypoints every player
 * with Diorama sees ({@link OperatorWaypoints}), which the web map shows as its markers. Not under
 * {@code /diorama}, which the client's own commands take (waypoint sharing): an operator with
 * Diorama typing a server command there would reach the client's.
 */
public final class WaypointCommand {
	private WaypointCommand() {
	}

	/** Registers the command; returns its {@code waypoint} node, which {@code /diorama-web marker} leads to as well. */
	public static CommandNode<CommandSourceStack> register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("diorama-server")
			//? if >=1.21.11 {
			.requires(Commands.hasPermission(net.minecraft.commands.CommandPermissionLevels.LEVEL_GAMEMASTERS))
			//?} else {
			/*.requires(source -> source.hasPermission(2))
			*///?}
			.then(Commands.literal("waypoint")
				.then(Commands.literal("add").then(Commands.argument("name", StringArgument.greedyString()).executes(WaypointCommand::add)))
				.then(Commands.literal("remove").then(Commands.argument("name", StringArgument.greedyString())
					//? if >=26.4 {
					// From 26.4 a command's suggestions are the game's kind, worked out on the server.
					.suggests(net.minecraft.commands.suggestions.SuggestionProviders.serverOnly((server, context, builder) -> names(server, builder)))
					//?} else {
					/*.suggests((context, builder) -> names(context.getSource().getServer(), builder))
					*///?}
					.executes(WaypointCommand::remove)))
				.then(Commands.literal("list").executes(WaypointCommand::list))));
		return dispatcher.getRoot().getChild("diorama-server").getChild("waypoint");
	}

	/** The names of the server's waypoints that start as typed. */
	private static java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> names(net.minecraft.server.MinecraftServer server, com.mojang.brigadier.suggestion.SuggestionsBuilder builder) {
		OperatorWaypoints waypoints = OperatorWaypoints.of(server);
		if (waypoints != null) {
			String typed = builder.getRemaining().toLowerCase(Locale.ROOT);
			waypoints.all().stream().map(OperatorWaypoints.Placed::name).filter(name -> name.toLowerCase(Locale.ROOT).startsWith(typed)).forEach(builder::suggest);
		}
		return builder.buildFuture();
	}

	/** The server's waypoints, or null after telling the operator they can't be changed. */
	private static OperatorWaypoints waypoints(CommandContext<CommandSourceStack> context, boolean changing) {
		OperatorWaypoints waypoints = OperatorWaypoints.of(context.getSource().getServer());
		if (waypoints == null) {
			context.getSource().sendFailure(Component.literal("The server's waypoints aren't loaded yet"));
			return null;
		}
		if (changing && !waypoints.writable()) {
			context.getSource().sendFailure(Component.literal("The server's waypoints file (" + OperatorWaypoints.STORE + " in the world folder) can't be read. Mend or delete it, then restart"));
			return null;
		}
		return waypoints;
	}

	/** A waypoint where the operator stands, or where {@code execute positioned} puts the command. */
	private static int add(CommandContext<CommandSourceStack> context) {
		OperatorWaypoints waypoints = waypoints(context, true);
		if (waypoints == null) {
			return 0;
		}
		String name = StringArgument.getString(context, "name").strip();
		if (name.isEmpty() || name.length() > OperatorWaypoints.LONGEST_NAME) {
			context.getSource().sendFailure(Component.literal("A waypoint's name is 1 to " + OperatorWaypoints.LONGEST_NAME + " characters"));
			return 0;
		}
		OperatorWaypoints.Placed before = waypoints.named(name);
		if (before == null && waypoints.all().size() >= OperatorWaypoints.MOST) {
			context.getSource().sendFailure(Component.literal("The server has " + OperatorWaypoints.MOST + " waypoints, which is the most it takes"));
			return 0;
		}
		String dimension = context.getSource().getLevel().dimension().identifier().toString();
		BlockPos at = BlockPos.containing(context.getSource().getPosition());
		// Under its name as first typed: adding it again moves it.
		OperatorWaypoints.Placed placed = new OperatorWaypoints.Placed(before == null ? name : before.name(), dimension, at.getX(), at.getY(), at.getZ());
		if (!waypoints.put(placed)) {
			context.getSource().sendFailure(Component.literal("Couldn't save the server's waypoints; see the server log"));
			return 0;
		}
		String where = at.getX() + ", " + at.getY() + ", " + at.getZ();
		context.getSource().sendSuccess(() -> Component.literal((before == null ? "Added " : "Moved ") + placed.name() + " at " + where + " for every player with Diorama"
			+ (waypoints.sent(placed) ? "" : ", though they don't see it while the map is off in this dimension")), true);
		return 1;
	}

	private static int remove(CommandContext<CommandSourceStack> context) {
		OperatorWaypoints waypoints = waypoints(context, true);
		if (waypoints == null) {
			return 0;
		}
		String name = StringArgument.getString(context, "name").strip();
		OperatorWaypoints.Placed placed = waypoints.named(name);
		if (placed == null) {
			context.getSource().sendFailure(Component.literal("The server has no waypoint named " + name));
			return 0;
		}
		if (!waypoints.remove(placed)) {
			context.getSource().sendFailure(Component.literal("Couldn't save the server's waypoints; see the server log"));
			return 0;
		}
		context.getSource().sendSuccess(() -> Component.literal("Removed the server's waypoint " + placed.name()), true);
		return 1;
	}

	private static int list(CommandContext<CommandSourceStack> context) {
		OperatorWaypoints waypoints = waypoints(context, false);
		if (waypoints == null) {
			return 0;
		}
		List<OperatorWaypoints.Placed> all = waypoints.all();
		if (all.isEmpty()) {
			context.getSource().sendSuccess(() -> Component.literal("The server has no waypoints. /diorama-server waypoint add <name> places one where you stand"), false);
			return 1;
		}
		StringBuilder list = new StringBuilder("The server's waypoints:");
		for (OperatorWaypoints.Placed placed : all) {
			list.append("\n").append(placed.name()).append(": ").append(placed.x()).append(", ").append(placed.y()).append(", ").append(placed.z())
				.append(" in ").append(placed.dimension()).append(waypoints.sent(placed) ? "" : " (not shown: the map is off in that dimension)");
		}
		context.getSource().sendSuccess(() -> Component.literal(list.toString()), false);
		return all.size();
	}
}
