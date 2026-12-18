package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.bake.TileKey;
import dev.diorama.render.MapTile;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Issue #509, as the player met it on a Paper server ({@code tall-build-server}): the chunk they
 * stand in stays under the clouds while land further north fills in.
 *
 * <p>A tile's rays start above the tallest block around it, and the map tilts, so the higher that
 * is the further south they start. A build a few chunks south of the player reaching near the top
 * of the world starts them past the last chunk the server sends. Ground whose rays start in a
 * chunk the client never had has to show anyway: the player is standing on it.
 *
 * <p>Needs {@code DIORAMA_REAL_SERVER=1}; {@code REAL_SERVER_KIND=paper} for the server the issue
 * was on.
 */
final class TallBuildServerTest {
	/** Three chunks south of the player, well inside the server's view distance. */
	private static final int PILLAR_SOUTH = 48;
	private static final int PILLAR_TOP = 300;
	private static final int VIEW = 6;

	private TallBuildServerTest() {
	}

	static void run(ClientGameTestContext context) {
		try (RealServer server = RealServer.start(false, "view-distance=" + VIEW, "simulation-distance=" + VIEW)) {
			int[] site = plains(server);
			int siteX = site[0];
			int siteZ = site[1];
			int pillarZ = siteZ + PILLAR_SOUTH;
			server.command("forceload add " + (siteX - 16) + " " + (pillarZ - 16) + " " + (siteX + 16) + " " + (pillarZ + 16));
			fillPillar(server, siteX, pillarZ);
			server.join(context);
			server.command("time set noon");
			server.command("weather clear");
			server.command("tp @a " + siteX + " " + (PILLAR_TOP + 4) + " " + siteZ);
			context.waitFor(mc -> mc.player != null && Math.abs(mc.player.getX() - siteX) < 2 && Math.abs(mc.player.getZ() - siteZ) < 2 && mc.player.onGround(), 2400);
			// Until the pillar is in the map: a bake from before it came is no answer.
			context.waitFor(mc -> {
				MapSession session = MapSession.get();
				var pillar = session == null ? null : session.map().worldChunk(siteX >> 4, pillarZ >> 4);
				return pillar != null && pillar.maxY >= PILLAR_TOP && session.map().chunkCount() > 60;
			}, 2400);
			DioramaClientTest.settle(context, 200);
			float known = 0;
			for (int i = 0; i < 30; i++) {
				known = context.computeOnClient(TallBuildServerTest::knownUnderPlayer);
				if (known > 0.9F) {
					break;
				}
				context.waitTicks(40);
			}
			int[] at = context.computeOnClient(mc -> new int[] {mc.player.getBlockX(), mc.player.getBlockY(), mc.player.getBlockZ()});
			boolean pillarSent = context.computeOnClient(mc -> mc.level.getChunkSource().getChunk(siteX >> 4, pillarZ >> 4, ChunkStatus.FULL, false) != null);
			int topY = context.computeOnClient(mc -> mc.level.getChunk(siteX >> 4, pillarZ >> 4).getHeight(Heightmap.Types.WORLD_SURFACE, siteX & 15, pillarZ & 15));
			Diorama.LOGGER.info("tall-build-server: player at {}, pillar chunk sent {}, top {}; known share of the player's chunk {}",
				java.util.Arrays.toString(at), pillarSent, topY, known);
			context.setScreen(MapScreen::new);
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(Projection.u(at[0] + 0.5, at[2] + 0.5),
				Projection.v(at[0] + 0.5, at[1], at[2] + 0.5), 2, TileKey.SURFACE));
			DioramaClientTest.settle(context, 40);
			java.nio.file.Path shot = context.takeScreenshot("tall-build-server");
			context.setScreen(() -> null);
			// What the picture shows is what counts: the ground around the player, in the middle of it.
			float cloud = cloudAroundMiddle(shot);
			Diorama.LOGGER.info("tall-build-server: share of cloud around the player in the picture {}", cloud);
			if (!pillarSent || topY < PILLAR_TOP - 1) {
				throw new AssertionError("The pillar never reached the client (sent " + pillarSent + ", top " + topY + "): the test no longer stands for #509");
			}
			if (cloud > 0.25F) {
				throw new AssertionError("The ground the player stands on is still under the clouds with a tall build south of it: "
					+ Math.round(cloud * 100) + "% of the picture around them is cloud");
			}
			RealServer.leave(context);
		}
	}

	/** Where the nearest plains are, as the server's console says: land with nothing tall of its own. */
	private static int[] plains(RealServer server) {
		java.util.regex.Pattern found = java.util.regex.Pattern.compile("minecraft:plains is at \\[(-?\\d+), (?:~|-?\\d+), (-?\\d+)\\]");
		server.command("locate biome minecraft:plains");
		for (int i = 0; i < 120; i++) {
			java.util.regex.Matcher m = found.matcher(server.console());
			if (m.find()) {
				return new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
			}
			sleep(500);
		}
		throw new AssertionError("The server never said where the nearest plains are");
	}

	/** The pillar, in a chunk kept loaded for it. The fill fails until the chunk has loaded. */
	private static void fillPillar(RealServer server, int x, int z) {
		String command = "fill " + x + " 40 " + z + " " + (x + 1) + " " + PILLAR_TOP + " " + (z + 1) + " stone";
		for (int i = 0; i < 60; i++) {
			long before = filled(server);
			server.command(command);
			for (int wait = 0; wait < 10 && filled(server) == before; wait++) {
				sleep(500);
			}
			if (filled(server) > before) {
				return;
			}
		}
		throw new AssertionError("The server never filled the pillar: " + command);
	}

	/**
	 * The share of a square in the middle of the screenshot, about a chunk across here, that is
	 * cloud: bright and nearly grey, which grass, sand, water and trees aren't. The player's marker
	 * in the middle is a few percent of it.
	 */
	private static float cloudAroundMiddle(java.nio.file.Path shot) {
		java.awt.image.BufferedImage image;
		try {
			image = javax.imageio.ImageIO.read(shot.toFile());
		} catch (java.io.IOException e) {
			throw new AssertionError(e);
		}
		int half = image.getHeight() / 10;
		int cx = image.getWidth() / 2;
		int cy = image.getHeight() / 2;
		int cloud = 0;
		int all = 0;
		for (int y = cy - half; y < cy + half; y++) {
			for (int x = cx - half; x < cx + half; x++) {
				int rgb = image.getRGB(x, y);
				int r = rgb >> 16 & 0xFF;
				int g = rgb >> 8 & 0xFF;
				int b = rgb & 0xFF;
				all++;
				if (Math.min(r, Math.min(g, b)) >= 185 && Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) <= 40) {
					cloud++;
				}
			}
		}
		return (float) cloud / all;
	}

	private static long filled(RealServer server) {
		return server.console().lines().filter(line -> line.contains("Successfully filled")).count();
	}

	private static void sleep(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	/**
	 * The share of the ground in the player's chunk the map shows rather than covering with
	 * clouds: the coverage the fog is drawn from, at each column's top block. Render thread.
	 */
	private static float knownUnderPlayer(Minecraft mc) {
		MapSession session = MapSession.get();
		if (session == null || mc.player == null) {
			return 0;
		}
		int cx = mc.player.getBlockX() >> 4;
		int cz = mc.player.getBlockZ() >> 4;
		var chunk = mc.level.getChunk(cx, cz);
		double cellUnits = (double) Projection.TILE_UNITS / Projection.COVERAGE_CELLS;
		float sum = 0;
		int count = 0;
		for (int lx = 0; lx < 16; lx++) {
			for (int lz = 0; lz < 16; lz++) {
				int x = (cx << 4) + lx;
				int z = (cz << 4) + lz;
				int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz) + 1;
				double u = Projection.u(x + 0.5, z + 0.5);
				double v = Projection.v(x + 0.5, y, z + 0.5);
				int tu = (int) Math.floor(u / Projection.TILE_UNITS);
				int tv = (int) Math.floor(v / Projection.TILE_UNITS);
				MapTile tile = session.map().want(new TileKey(TileKey.SURFACE, tu, tv), 0);
				count++;
				if (tile != null && tile.hasCoverage()) {
					int cellX = Math.min(Projection.COVERAGE_CELLS - 1, (int) Math.floor((u - tu * Projection.TILE_UNITS) / cellUnits));
					int cellY = Math.min(Projection.COVERAGE_CELLS - 1, (int) Math.floor((v - tv * Projection.TILE_UNITS) / cellUnits));
					sum += tile.coverage(cellX, cellY);
				}
			}
		}
		return count == 0 ? 0 : sum / count;
	}
}
