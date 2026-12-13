package dev.diorama.test;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.DioramaClient;
import dev.diorama.Facing;
import dev.diorama.MapExport;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Maps;
import dev.diorama.Projection;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.TileKey;
import dev.diorama.data.ImageExport;
import dev.diorama.drawing.Drawing;
import dev.diorama.drawing.DrawingStore;
import dev.diorama.render.MapLevel;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.KeyMapping;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Which way the map faces ({@code facing}): a house with a different colour on each wall shows the
 * wall the map looks at, on the right side of the picture, the map's right-click finds the right
 * ground in every direction, and the world remembers its direction.
 */
final class FacingTest {
	private static final int SIZE = 9;
	private static final int HEIGHT = 7;
	/** The height a drawing is taken to be on, to carry it across a turn. */
	private static final int DRAWN_Y = 64;
	/** Which wall each facing sees, by turns: it looks at the side facing it. */
	private static final BlockState[] WALLS = {
		Blocks.LAPIS_BLOCK.defaultBlockState(), Blocks.GOLD_BLOCK.defaultBlockState(),
		Blocks.REDSTONE_BLOCK.defaultBlockState(), Blocks.EMERALD_BLOCK.defaultBlockState()
	};

	private FacingTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		BlockPos at = context.computeOnClient(mc -> mc.player.blockPosition()).offset(16, 0, 0);
		int y0 = world.getServer().computeOnServer(server -> server.overworld().getHeight(Heightmap.Types.MOTION_BLOCKING, at.getX(), at.getZ())) + 24;
		int x0 = at.getX();
		int z0 = at.getZ();
		int x1 = x0 + SIZE - 1;
		int z1 = z0 + SIZE - 1;
		world.getServer().runOnServer(server -> {
			for (int y = y0; y < y0 + HEIGHT; y++) {
				for (int i = 0; i < SIZE; i++) {
					server.overworld().setBlockAndUpdate(new BlockPos(x0 + i, y, z1), WALLS[Facing.NORTH.turns]);
					server.overworld().setBlockAndUpdate(new BlockPos(x0, y, z0 + i), WALLS[Facing.EAST.turns]);
					server.overworld().setBlockAndUpdate(new BlockPos(x0 + i, y, z0), WALLS[Facing.SOUTH.turns]);
					server.overworld().setBlockAndUpdate(new BlockPos(x1, y, z0 + i), WALLS[Facing.WEST.turns]);
				}
			}
		});
		context.waitTicks(60);
		// The middle of the wall each facing looks at, as points on its outer face.
		double midX = x0 + SIZE / 2.0;
		double midZ = z0 + SIZE / 2.0;
		double midY = y0 + HEIGHT / 2.0;
		double[][] faces = {{midX, z1 + 1}, {x0, midZ}, {midX, z0}, {x1 + 1, midZ}};

		// On the roof's middle: a waypoint keeps the world's place, a drawing the ground under it.
		String dimension = "minecraft:overworld";
		Drawing note = context.computeOnClient(mc -> {
			Waypoint pin = new Waypoint("House", (int) midX, y0 + HEIGHT, (int) midZ, dimension, Waypoint.PALETTE[1]);
			WaypointStore.get().add(pin);
			double u = Projection.u(midX, midZ);
			double v = Projection.v(midX, DRAWN_Y, midZ);
			Drawing made = new Drawing(Drawing.Kind.NOTE, dimension, 0xFFFFFFFF, new double[] {u, v}, "here");
			DrawingStore.get().add(made);
			return made;
		});
		// The Turn map key is unbound until the player binds it.
		context.runOnClient(mc -> {
			DioramaClient.TURN_MAP.setKey(InputConstants.getKey("key.keyboard.f8"));
			KeyMapping.resetMapping();
		});
		context.setScreen(MapScreen::new);
		for (Facing facing : Facing.values()) {
			if (facing == Facing.EAST) {
				// By the key, on the map: held down it repeats, and still turns the map once.
				context.getInput().holdKey(DioramaClient.TURN_MAP);
				context.waitTicks(2);
				for (int i = 0; i < 5; i++) {
					context.runOnClient(mc -> {
						//? if >=1.21.9 {
						mc.gui.screen().keyPressed(new net.minecraft.client.input.KeyEvent(InputConstants.getKey("key.keyboard.f8").getValue(), 0, 0, false));
						//?} else {
						/*mc.gui.screen().keyPressed(InputConstants.getKey("key.keyboard.f8").getValue(), 0, 0);
						*///?}
					});
					context.waitTicks(1);
				}
				context.getInput().releaseKey(DioramaClient.TURN_MAP);
				context.waitTicks(2);
				if (Projection.facing() != Facing.EAST) {
					throw new AssertionError("The Turn map key, held on the map facing north, left it facing " + Projection.facing());
				}
			} else if (facing != Facing.NORTH) {
				context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).turn(1));
			}
			double[] face = faces[facing.turns];
			double[] shown = context.computeOnClient(mc -> note.shown());
			double wantU = context.computeOnClient(mc -> Projection.u(midX, midZ));
			double wantV = context.computeOnClient(mc -> Projection.v(midX, DRAWN_Y, midZ));
			if (Math.abs(shown[0] - wantU) > 0.01 || Math.abs(shown[1] - wantV) > 0.01) {
				throw new AssertionError("Facing " + facing + ", a note on the ground is at " + shown[0] + ", " + shown[1] + ", not " + wantU + ", " + wantV);
			}
			double u = context.computeOnClient(mc -> Projection.u(face[0], face[1]));
			double v = context.computeOnClient(mc -> Projection.v(face[0], midY, face[1]));
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(u, v, 4, TileKey.SURFACE));
			TileKey tile = new TileKey(TileKey.SURFACE, (int) Math.floor(u / Projection.TILE_UNITS), (int) Math.floor(v / Projection.TILE_UNITS));
			int px = Math.floorMod((int) Math.floor(u * Projection.PIXELS_PER_UNIT), Projection.TILE_PIXELS);
			int py = Math.floorMod((int) Math.floor(v * Projection.PIXELS_PER_UNIT), Projection.TILE_PIXELS);
			int[] expected = rgb(WALLS[facing.turns]);
			context.waitFor(mc -> {
				int[] pixels = MapSession.get().map().savedMap().read(tile);
				return pixels != null && close(pixels[py * Projection.TILE_PIXELS + px], expected);
			}, 2400);
			context.takeScreenshot("facing-" + facing.id());

			// What the right-click reads off a saved tile: the wall, wherever the map looks from.
			// The pixels and the spots under them are saved together, but the bake that put the wall in
			// can come a moment after one that didn't have its chunk yet: give it a few tries.
			BlockPos spot = savedSpot(context, u, v);
			for (int i = 0; i < 10 && (spot == null || Math.abs(spot.getZ() + 0.5 - face[1]) > 2.5 || Math.abs(spot.getX() + 0.5 - face[0]) > 2.5); i++) {
				context.waitTicks(20);
				spot = savedSpot(context, u, v);
			}
			if (spot == null || Math.abs(spot.getX() + 0.5 - face[0]) > 2.5 || Math.abs(spot.getZ() + 0.5 - face[1]) > 2.5) {
				throw new AssertionError("Facing " + facing + ", the map finds " + spot + " at the wall by " + face[0] + ", " + face[1]);
			}
		}
		Path folder = context.computeOnClient(mc -> MapSession.get().map().importFolder());
		if (!folder.getFileName().toString().endsWith("-west")) {
			throw new AssertionError("The west map is saved in " + folder);
		}
		if (!Files.isRegularFile(folder.resolve("redraw-from"))) {
			throw new AssertionError("The west map remembers nothing");
		}
		if (context.computeOnClient(mc -> Maps.get().facing()) != Facing.WEST) {
			throw new AssertionError("The world didn't keep the way its map faces");
		}
		// An image of the map as it faces, with the note where the map has it.
		context.runOnClient(mc -> {
			double u = Projection.u(midX, midZ);
			double v = Projection.v(midX, DRAWN_Y, midZ);
			if (MapExport.start(MapSession.get().map().savedMap(), ImageExport.Area.ofUnits(1, u - 96, v - 64, u + 96, v + 64), false, List.of(note)) == null) {
				throw new AssertionError("Another export was still running");
			}
		});
		context.waitFor(mc -> MapExport.running() == null, 2400);
		context.setScreen(() -> null);
		context.waitTicks(40);
		context.takeScreenshot("facing-minimap-west");
		heldLight(context, world);

		// By the key with no screen open: the minimap turns, once however long the key is held.
		context.waitTicks(40);
		context.takeScreenshot("facing-minimap-west-before-key");
		context.getInput().holdKey(DioramaClient.TURN_MAP);
		context.waitTicks(2);
		for (int i = 0; i < 5; i++) {
			context.runOnClient(mc -> KeyMapping.click(InputConstants.getKey("key.keyboard.f8")));
			context.waitTicks(1);
		}
		context.getInput().releaseKey(DioramaClient.TURN_MAP);
		context.waitTicks(3);
		if (Projection.facing() != Facing.NORTH || context.computeOnClient(mc -> Maps.get().facing()) != Facing.NORTH) {
			throw new AssertionError("The Turn map key, held in the world facing west, left the map facing " + Projection.facing());
		}
		context.waitTicks(40);
		context.takeScreenshot("facing-minimap-north-by-key");
		context.runOnClient(mc -> {
			DioramaClient.TURN_MAP.setKey(InputConstants.UNKNOWN);
			KeyMapping.resetMapping();
		});
		context.setScreen(MapScreen::new);
		context.waitTicks(10);
		context.takeScreenshot("facing-north-again");

		// Under a roof too: the view's own folder, turned, with smoke over what's left to draw.
		world.getServer().runCommand("execute in minecraft:the_nether run tp @a 0 64 0");
		context.setScreen(() -> null);
		context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().roofless() && MapSession.get().map().chunkCount() > 100, 2400);
		context.waitFor(mc -> MapSession.get().map().savedMap().saved(0).stream().anyMatch(key -> Math.abs(key.tileU()) < 3 && Math.abs(key.tileV()) < 3), 2400);
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).turn(2));
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(mc.player.getX(), mc.player.getZ()), Projection.v(mc.player.getX(), mc.player.getY(), mc.player.getZ()), 2, TileKey.SURFACE));
		context.waitFor(mc -> MapSession.get().map().importFolder().getFileName().toString().endsWith("-south"), 200);
		context.waitTicks(200);
		context.takeScreenshot("facing-nether-south");
		// East is what the world is left on: see reopened.
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).turn(-1));
		context.setScreen(() -> null);
		context.runOnClient(mc -> {
			DrawingStore.get().remove(note);
		});
		world.getServer().runCommand("execute in minecraft:overworld run tp @a " + x0 + " " + (y0 + HEIGHT + 2) + " " + z0);
		context.waitFor(mc -> MapSession.get() != null && !MapSession.get().map().roofless(), 2400);
	}

	/** A torch in a dark room lights the turned map where the player stands: to look at, as no number says it. */
	private static void heldLight(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("tp @a 900 100 900");
		context.waitFor(mc -> mc.player.blockPosition().getX() == 900, 400);
		for (int i = 0; i < 600 && !world.getServer().computeOnServer(server -> server.overworld().isLoaded(new BlockPos(880, 0, 880))
			&& server.overworld().isLoaded(new BlockPos(920, 0, 920))); i++) {
			context.waitTick();
		}
		world.getServer().runCommand("fill 880 -42 880 920 -34 920 minecraft:stone");
		world.getServer().runCommand("fill 884 -40 884 916 -37 916 minecraft:air");
		world.getServer().runCommand("fill 896 -40 896 904 -37 904 minecraft:stone");
		world.getServer().runCommand("tp @a 890.5 -40 900.5 -90 0");
		context.waitFor(mc -> mc.player.blockPosition().getY() == -40, 400);
		context.waitTicks(120);
		int layer = context.computeOnClient(mc -> MapSession.caveLayerFor(mc.player.getY()));
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(mc.player.getX(), mc.player.getZ()), Projection.v(mc.player.getX(), mc.player.getY(), mc.player.getZ()), 4, layer));
		context.waitTicks(80);
		context.takeScreenshot("facing-west-cave-dark");
		world.getServer().runCommand("item replace entity @a weapon.mainhand with minecraft:torch");
		context.waitTicks(100);
		context.takeScreenshot("facing-west-cave-torch");
		world.getServer().runCommand("item replace entity @a weapon.mainhand with minecraft:air");
		context.setScreen(() -> null);
	}

	/** After the world is reopened: it opens the way the player left it, and goes back to north for what runs next. */
	static void reopened(ClientGameTestContext context) {
		context.waitFor(mc -> MapSession.get() != null, 2400);
		if (Projection.facing() != Facing.EAST) {
			throw new AssertionError("The world reopened facing " + Projection.facing());
		}
		if (!context.computeOnClient(mc -> MapSession.get().map().importFolder()).getFileName().toString().endsWith("-east")) {
			throw new AssertionError("The reopened world's map isn't its east one");
		}
		context.setScreen(MapScreen::new);
		context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).turn(-1));
		context.setScreen(() -> null);
	}

	private static BlockPos savedSpot(ClientGameTestContext context, double u, double v) {
		try {
			return context.computeOnClient(mc -> {
				MapLevel map = MapSession.get().map();
				return map.savedSpot(TileKey.SURFACE, u, v, BlockLooks.get(), false);
			}).get(20, TimeUnit.SECONDS).pos();
		} catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	private static int[] rgb(BlockState state) {
		if (state.is(Blocks.LAPIS_BLOCK)) {
			return new int[] {0, 0, 1};
		}
		if (state.is(Blocks.REDSTONE_BLOCK)) {
			return new int[] {1, 0, 0};
		}
		if (state.is(Blocks.EMERALD_BLOCK)) {
			return new int[] {0, 1, 0};
		}
		return new int[] {1, 1, 0};
	}

	/** Whether a tile's ABGR pixel leans to these channels and away from the others. */
	private static boolean close(int abgr, int[] expected) {
		if ((abgr >>> 24) == 0) {
			return false;
		}
		int[] channels = {abgr & 0xFF, abgr >> 8 & 0xFF, abgr >> 16 & 0xFF};
		int on = 255;
		int off = 0;
		for (int i = 0; i < 3; i++) {
			if (expected[i] == 1) {
				on = Math.min(on, channels[i]);
			} else {
				off = Math.max(off, channels[i]);
			}
		}
		return on > off + 20;
	}

	/** Turns the map without the map screen, as its button does; for other tests' checks that need north. */
	static void turnTo(ClientGameTestContext context, Facing to) {
		context.runOnClient(mc -> {
			if (Projection.facing() != to && Maps.get() != null && Maps.get().facing(to)) {
				Projection.setFacing(to);
				MapSession.facingChanged();
			}
		});
		context.waitTicks(5);
	}

}
