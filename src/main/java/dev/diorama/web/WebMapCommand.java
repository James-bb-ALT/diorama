package dev.diorama.web;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import dev.diorama.share.WaypointCommand;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

/**
 * {@code /diorama-web status} and {@code /diorama-web redraw}, for operators: what the web map is
 * doing, and drawing every tile again. Registers {@code /diorama-server} too ({@link WaypointCommand}):
 * the page's markers are the server's waypoints, and {@code /diorama-web marker add|remove|list}
 * leads there, as it placed the markers before. Not under {@code /diorama}, which the client's own
 * commands take (waypoint sharing): an operator with Diorama typing a server command there would
 * reach the client's.
 */
public final class WebMapCommand {
	private WebMapCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		CommandNode<CommandSourceStack> waypoint = WaypointCommand.register(dispatcher);
		dispatcher.register(Commands.literal("diorama-web")
			//? if >=1.21.11 {
			.requires(Commands.hasPermission(net.minecraft.commands.CommandPermissionLevels.LEVEL_GAMEMASTERS))
			//?} else {
			/*.requires(source -> source.hasPermission(2))
			*///?}
			.then(Commands.literal("status").executes(context -> {
					WebMap map = WebMap.get();
					context.getSource().sendSuccess(() -> Component.literal(map == null
						? "The web map is off (web-map in config/" + WebSettings.FILE + ")"
						: "Web map: " + map.status()), false);
					return 1;
				}))
				.then(Commands.literal("redraw").executes(context -> {
					WebMap map = WebMap.get();
					if (map == null) {
						context.getSource().sendFailure(Component.literal("The web map is off (web-map in config/" + WebSettings.FILE + ")"));
						return 0;
					}
					map.redrawAll();
					context.getSource().sendSuccess(() -> Component.literal("Drawing the whole web map again"), true);
					return 1;
				}))
				// Where the server's waypoints were placed before they were more than the page's markers.
				.then(Commands.literal("marker").redirect(waypoint)));
	}
}
