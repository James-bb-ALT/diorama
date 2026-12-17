package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Projection;
import dev.diorama.Settings;
import dev.diorama.WorldKey;
import dev.diorama.bake.TileKey;
import dev.diorama.data.ChunkSnapshot;
import dev.diorama.data.TileStore;
import dev.diorama.render.MapLevel;
import dev.diorama.render.MapTile;
import dev.diorama.render.SavedChunkImport;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Surface tile persistence across exploring, eviction, force-loading, and Save & Quit on a
 * singleplayer world opened to LAN ({@code surface-save}):
 *
 * <ul>
 *   <li>Land explored just before Save & Quit reaches disk even when background bakes and chunk
 *       snapshots are still queued ({@link MapLevel#close()}).
 *   <li>A partial surface bake whose tile was evicted from the GPU while it baked is still saved to
 *       {@link TileStore}.
 *   <li>Outer edge chunks loaded live but left undrawn (waiting on chunks south of them) are not
 *       marked {@code Progress.LIVE} in {@code saved-chunks.bin}, so {@link SavedChunkImport} draws
 *       them once the land around them is saved.
 * </ul>
 */
final class SurfaceSaveTest {
	private SurfaceSaveTest() {
	}

	static void run(ClientGameTestContext context) {
		List<String> failures = new ArrayList<>();
		boolean fillBefore = context.computeOnClient(mc -> Settings.get().mapSavedChunks);
		int viewBefore = context.computeOnClient(mc -> mc.options.renderDistance().get());
		try {
			unsavedFlushedOnQuit(context, failures);
			evictedPartialBakeSaved(context, failures);
			undrawnEdgeChunksNotMarkedLive(context, failures);
		} finally {
			context.runOnClient(mc -> {
				Settings.get().mapSavedChunks = fillBefore;
				mc.options.renderDistance().set(viewBefore);
			});
		}
		Diorama.LOGGER.info("SurfaceSaveTest summary: {} failures: {}", failures.size(), failures);
		if (!failures.isEmpty()) {
			throw new AssertionError("Surface save failures:\n- " + String.join("\n- ", failures));
		}
	}

	/**
	 * Opens the world to LAN, flies across a pre-generated 900-block strip at render distance 12
	 * with {@code mapSavedChunks} off, then immediately hits Save & Quit. Checks the saved
	 * {@link TileStore} on disk directly before reopening can re-bake chunks around the player, and
	 * photographs the route from spawn after reopening.
	 */
	private static void unsavedFlushedOnQuit(ClientGameTestContext context, List<String> failures) {
		context.runOnClient(mc -> Settings.get().mapSavedChunks = false);
		Map<Long, double[]> seen = new HashMap<>();
		Map<Long, double[]> unsavedSamples = new HashMap<>();
		Path[] storeFolder = new Path[1];
		int[] startPos = new int[2];
		int[] endPos = new int[2];
		int[] backlogCounts = new int[2];
		TileKey[] pendingTile = new TileKey[1];
		int[] pendingPixel = new int[1];
		int[] pendingBeforeRgb = new int[1];
		boolean[] pendingQueued = new boolean[1];
		TileKey[] unsavedTile = new TileKey[1];
		int[] unsavedPixel = new int[1];
		int[] unsavedBeforeRgb = new int[1];
		boolean[] unsavedQueued = new boolean[1];
		String[] keyBefore = new String[1];
		TestWorldSave save;
		try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(s -> {
			s.setName("Diorama Surface Save 1");
			s.setSeed("surface-save-1");
			s.setGameMode(net.minecraft.client.gui.screens.worldselection.WorldCreationUiState.SelectedGameMode.CREATIVE);
		}).create()) {
			save = world.getWorldSave();
			context.runOnClient(mc -> mc.options.renderDistance().set(12));
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 100, 2400);
			DioramaClientTest.waitUntilGenerated(context, world);
			DioramaClientTest.settle(context, 60);

			keyBefore[0] = context.computeOnClient(mc -> WorldKey.current());
			openLan(world);
			context.waitTicks(5);
			String keyAfterLan = context.computeOnClient(mc -> WorldKey.current());
			if (!java.util.Objects.equals(keyBefore[0], keyAfterLan)) {
				failures.add("WorldKey changed after Open to LAN: " + keyBefore[0] + " -> " + keyAfterLan);
			}

			int[] start = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getZ()});
			startPos[0] = start[0];
			startPos[1] = start[1];
			// Pre-generate the corridor so the server delivers chunks steadily during flight.
			int blocks = 900;
			for (int x = (start[0] & ~15) - 256; x < start[0] + blocks + 256; x += 256) {
				for (int z = (start[1] & ~15) - 256; z < start[1] + 256; z += 256) {
					makeGround(context, world, x, z);
				}
			}
			DioramaClientTest.waitUntilGenerated(context, world);
			DioramaClientTest.settle(context, 60);

			// Fly east across the corridor at ~35 blocks/s with only the minimap open, then Save & Quit at once.
			world.getServer().runCommand("tp @a " + start[0] + " 160 " + start[1] + " -90 0");
			context.waitTicks(20);
			context.runOnClient(mc -> {
				mc.player.getAbilities().flying = true;
				mc.player.getAbilities().setFlyingSpeed(0.05F * 35.0F / 21.6F);
			});
			net.minecraft.client.KeyMapping keyUp = context.computeOnClient(mc -> mc.options.keyUp);
			net.minecraft.client.KeyMapping keySprint = context.computeOnClient(mc -> mc.options.keySprint);
			context.getInput().holdKey(keyUp);
			context.getInput().holdKey(keySprint);
			try {
				for (int tick = 0; tick < 6000; tick++) {
					context.waitTick();
					int posX = context.computeOnClient(mc -> {
						mc.player.getAbilities().flying = true;
						return mc.player.blockPosition().getX();
					});
					int flown = posX - start[0];
					if (tick % 10 == 0) {
						context.runOnClient(mc -> noteSeen(mc, seen));
					}
					int mod = Math.floorMod(posX, Projection.TILE_UNITS);
					if (flown >= blocks && mod >= 56 && mod <= 104) {
						break;
					}
				}
			} finally {
				context.getInput().releaseKey(keyUp);
				context.getInput().releaseKey(keySprint);
			}
			// Place two deterministic 7x7 markers so Save & Quit must flush both queues:
			// 1. An emerald patch one tile west (off-minimap, inside render distance) snapshotted into MapLevel.unsaved.
			// 2. A gold patch beneath the player still waiting in MapSession.pending at disconnect.
			int[] endAt = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getZ()});
			int unsavedX = endAt[0] - Projection.TILE_UNITS;
			int unsavedZ = endAt[1];
			int unsavedY = world.getServer().computeOnServer(s -> s.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, unsavedX, unsavedZ)) + 12;
			unsavedTile[0] = tileAt(unsavedX, unsavedY + 1, unsavedZ);
			unsavedPixel[0] = pixelAt(unsavedX, unsavedY + 1, unsavedZ);
			long unsavedChunk = ChunkSnapshot.key(unsavedX >> 4, unsavedZ >> 4);
			int markerY = world.getServer().computeOnServer(s -> s.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, endAt[0], endAt[1])) + 12;
			pendingTile[0] = tileAt(endAt[0], markerY + 1, endAt[1]);
			pendingPixel[0] = pixelAt(endAt[0], markerY + 1, endAt[1]);
			long markerChunk = ChunkSnapshot.key(endAt[0] >> 4, endAt[1] >> 4);
			// Wait for unsavedTile to be completely idle before placing the emerald patch so an older flight bake
			// cannot race into inFlight or re-queue it with timestamp 0L during the pending delay.
			context.waitFor(mc -> !mapKeys(MapSession.get().map(), MapLevel.class, "unsaved").contains(unsavedTile[0])
				&& !setContains(MapSession.get().map(), MapLevel.class, "inFlight", unsavedTile[0]), 600);
			context.runOnClient(mc -> {
				TileStore store = MapSession.get().map().savedMap();
				int[] ux = store.read(unsavedTile[0]);
				unsavedBeforeRgb[0] = ux == null ? 0 : ux[unsavedPixel[0]];
				int[] px = store.read(pendingTile[0]);
				pendingBeforeRgb[0] = px == null ? 0 : px[pendingPixel[0]];
			});
			world.getServer().runOnServer(server -> {
				for (int dx = -3; dx <= 3; dx++) {
					for (int dz = -3; dz <= 3; dz++) {
						server.overworld().setBlockAndUpdate(new BlockPos(unsavedX + dx, unsavedY, unsavedZ + dz), Blocks.EMERALD_BLOCK.defaultBlockState());
					}
				}
			});
			context.waitFor(mc -> mapKeys(MapSession.get(), MapSession.class, "pending").contains(unsavedChunk), 40);
			context.waitFor(mc -> !mapKeys(MapSession.get(), MapSession.class, "pending").contains(unsavedChunk)
				&& mapKeys(MapSession.get().map(), MapLevel.class, "unsaved").contains(unsavedTile[0]), 160);
			world.getServer().runOnServer(server -> {
				for (int dx = -3; dx <= 3; dx++) {
					for (int dz = -3; dz <= 3; dz++) {
						server.overworld().setBlockAndUpdate(new BlockPos(endAt[0] + dx, markerY, endAt[1] + dz), Blocks.GOLD_BLOCK.defaultBlockState());
					}
				}
			});
			context.waitFor(mc -> mapKeys(MapSession.get(), MapSession.class, "pending").contains(markerChunk), 40);
			context.runOnClient(mc -> {
				noteSeen(mc, seen);
				MapSession s = MapSession.get();
				MapLevel m = s.map();
				TileStore store = m.savedMap();
				endPos[0] = mc.player.blockPosition().getX();
				endPos[1] = mc.player.blockPosition().getZ();
				storeFolder[0] = store.folder();
				backlogCounts[0] = mapSize(s, MapSession.class, "pending");
				backlogCounts[1] = mapSize(m, MapLevel.class, "unsaved");
				pendingQueued[0] = mapKeys(s, MapSession.class, "pending").contains(markerChunk);
				unsavedQueued[0] = !mapKeys(s, MapSession.class, "pending").contains(unsavedChunk)
					&& mapKeys(m, MapLevel.class, "unsaved").contains(unsavedTile[0])
					&& !setContains(m, MapLevel.class, "inFlight", unsavedTile[0]);
				Map<TileKey, int[]> beforeCache = new HashMap<>();
				// Also record any interior flight chunks whose surface tile is queued in MapLevel.unsaved
				// (not yet baking) and whose pixel is currently absent in TileStore before Save & Quit.
				java.util.Set<Object> unsavedSet = new java.util.HashSet<>(mapKeys(m, MapLevel.class, "unsaved"));
				for (Map.Entry<Long, double[]> e : seen.entrySet()) {
					long key = e.getKey();
					if (!m.chunksNow().containsKey(key)) {
						continue;
					}
					int cx = (int) (key >> 32);
					int cz = (int) (long) key;
					if (!isInterior(seen, cx, cz)) {
						continue;
					}
					double[] uv = e.getValue();
					TileKey tk = new TileKey(TileKey.SURFACE, (int) Math.floor(uv[0] / Projection.TILE_UNITS), (int) Math.floor(uv[1] / Projection.TILE_UNITS));
					if (unsavedSet.contains(tk) && !setContains(m, MapLevel.class, "inFlight", tk) && pixelMissing(store, beforeCache, uv)) {
						unsavedSamples.put(key, uv);
					}
				}
			});
			String backlog = context.computeOnClient(mc -> {
				MapSession s = MapSession.get();
				MapLevel m = s.map();
				return "pending=" + backlogCounts[0]
					+ " unsaved=" + backlogCounts[1]
					+ " dirty=" + mapSize(m, MapLevel.class, "dirty")
					+ " inFlight=" + m.bakingCount()
					+ " chunks=" + m.chunkCount()
					+ " pendingMarkerQueued=" + pendingQueued[0]
					+ " unsavedMarkerQueued=" + unsavedQueued[0]
					+ " unsavedSamples=" + unsavedSamples.size();
			});
			Diorama.LOGGER.info("SurfaceSave 1 before Save & Quit: {} (seen {} chunks)", backlog, seen.size());
			if (endPos[0] - startPos[0] < blocks) {
				failures.add("Flight timed out after only " + (endPos[0] - startPos[0]) + " of " + blocks + " blocks");
			}
			if (!pendingQueued[0] || (!unsavedQueued[0] && unsavedSamples.isEmpty())) {
				failures.add("Save & Quit test did not exercise both queues (pendingMarkerQueued="
					+ pendingQueued[0] + ", unsavedMarkerQueued=" + unsavedQueued[0]
					+ ", unsavedSamples=" + unsavedSamples.size() + ")");
			}
		}
		context.waitFor(mc -> MapSession.get() == null, 400);
		int[] diskStats = checkSavedOnDisk(storeFolder[0], seen, unsavedSamples);
		int pendingAfterRgb = readPixelOnDisk(storeFolder[0], pendingTile[0], pendingPixel[0]);
		int unsavedAfterRgb = readPixelOnDisk(storeFolder[0], unsavedTile[0], unsavedPixel[0]);
		Diorama.LOGGER.info("SurfaceSave 1 on disk right after Save & Quit: {}/{} interior chunks missing (pending marker: {}->{}, unsaved marker: {}->{}, {}/{} unsaved samples missing), {}/{} total missing",
			diskStats[0], diskStats[1], Integer.toHexString(pendingBeforeRgb[0]), Integer.toHexString(pendingAfterRgb),
			Integer.toHexString(unsavedBeforeRgb[0]), Integer.toHexString(unsavedAfterRgb),
			diskStats[4], diskStats[5], diskStats[2], diskStats[3]);
		if (diskStats[0] > 0) {
			failures.add("Unsaved tiles dropped on Save & Quit: " + diskStats[0] + "/" + diskStats[1]
				+ " interior explored chunks missing on disk (total " + diskStats[2] + "/" + diskStats[3] + ")");
		}
		if (pendingAfterRgb == pendingBeforeRgb[0] || (pendingAfterRgb >>> 24) == 0) {
			failures.add("Pending marker chunk dropped on Save & Quit (rgb stayed " + Integer.toHexString(pendingBeforeRgb[0])
				+ " -> " + Integer.toHexString(pendingAfterRgb) + ")");
		}
		if (unsavedAfterRgb == unsavedBeforeRgb[0] || (unsavedAfterRgb >>> 24) == 0) {
			failures.add("Unsaved marker tile dropped on Save & Quit (rgb stayed " + Integer.toHexString(unsavedBeforeRgb[0])
				+ " -> " + Integer.toHexString(unsavedAfterRgb) + ")");
		}
		if (diskStats[4] > 0) {
			failures.add("Unsaved-queue chunks dropped on Save & Quit: " + diskStats[4] + "/" + diskStats[5]);
		}
		// Reopen, immediately teleport back to start (away from the dropped end of the route), and photograph the map.
		try (TestSingleplayerContext reopened = save.open()) {
			context.waitFor(mc -> MapSession.get() != null && mc.player != null, 2400);
			reopened.getServer().runCommand("tp @a " + (startPos[0] - 400) + " 160 " + startPos[1]);
			context.waitTicks(20);
			String keyReopened = context.computeOnClient(mc -> WorldKey.current());
			if (!java.util.Objects.equals(keyBefore[0], keyReopened)) {
				failures.add("WorldKey changed after reopen: " + keyBefore[0] + " -> " + keyReopened);
			}
			context.setScreen(MapScreen::new);
			double midU = (startPos[0] + endPos[0]) / 2.0;
			double midV = Projection.v(70, startPos[1]);
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(midU, midV, 0.3, TileKey.SURFACE));
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("surface-save-01-route-after-quit");
			context.setScreen(() -> null);
		}
	}

	/**
	 * Land explored just before changing dimension reaches disk ({@code dimension-save}). Flies east
	 * across a pre-generated strip with {@code mapSavedChunks} off, as on a server, where nothing
	 * draws the land from the save later, then goes to the Nether at once. Checks the Overworld's
	 * saved tiles on disk, and photographs the route after coming back far from it.
	 */
	static void dimensionChange(ClientGameTestContext context) {
		List<String> failures = new ArrayList<>();
		boolean fillBefore = context.computeOnClient(mc -> Settings.get().mapSavedChunks);
		int viewBefore = context.computeOnClient(mc -> mc.options.renderDistance().get());
		context.runOnClient(mc -> Settings.get().mapSavedChunks = false);
		// Whether the land gets saved, not whether a boat VM traces it within the player's time limit.
		MapLevel.switchLikeLeavingForTests = true;
		Map<Long, double[]> seen = new HashMap<>();
		Path[] storeFolder = new Path[1];
		int[] startPos = new int[2];
		int[] endPos = new int[2];
		int[] queued = new int[2];
		try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(s -> {
			s.setName("Diorama Dimension Save");
			s.setSeed("dimension-save-1");
			s.setGameMode(net.minecraft.client.gui.screens.worldselection.WorldCreationUiState.SelectedGameMode.CREATIVE);
		}).create()) {
			context.runOnClient(mc -> mc.options.renderDistance().set(12));
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 100, 2400);
			DioramaClientTest.waitUntilGenerated(context, world);
			DioramaClientTest.settle(context, 60);
			int[] start = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getZ()});
			startPos[0] = start[0];
			startPos[1] = start[1];
			int blocks = 700;
			for (int x = (start[0] & ~15) - 256; x < start[0] + blocks + 256; x += 256) {
				for (int z = (start[1] & ~15) - 256; z < start[1] + 256; z += 256) {
					makeGround(context, world, x, z);
				}
			}
			DioramaClientTest.waitUntilGenerated(context, world);
			DioramaClientTest.settle(context, 60);

			world.getServer().runCommand("tp @a " + start[0] + " 160 " + start[1] + " -90 0");
			context.waitTicks(20);
			context.runOnClient(mc -> {
				mc.player.getAbilities().flying = true;
				mc.player.getAbilities().setFlyingSpeed(0.05F * 35.0F / 21.6F);
			});
			net.minecraft.client.KeyMapping keyUp = context.computeOnClient(mc -> mc.options.keyUp);
			net.minecraft.client.KeyMapping keySprint = context.computeOnClient(mc -> mc.options.keySprint);
			context.getInput().holdKey(keyUp);
			context.getInput().holdKey(keySprint);
			try {
				for (int tick = 0; tick < 6000; tick++) {
					context.waitTick();
					int posX = context.computeOnClient(mc -> {
						mc.player.getAbilities().flying = true;
						return mc.player.blockPosition().getX();
					});
					if (tick % 10 == 0) {
						context.runOnClient(mc -> noteSeen(mc, seen));
					}
					if (posX - start[0] >= blocks) {
						break;
					}
				}
			} finally {
				context.getInput().releaseKey(keyUp);
				context.getInput().releaseKey(keySprint);
			}
			Map<Long, double[]> loaded = new HashMap<>();
			String backlog = context.computeOnClient(mc -> {
				noteSeen(mc, seen);
				noteLoaded(mc, loaded, start[0] - 256, start[1] - 256, start[0] + blocks + 256, start[1] + 256);
				MapSession s = MapSession.get();
				MapLevel m = s.map();
				storeFolder[0] = m.savedMap().folder();
				endPos[0] = mc.player.blockPosition().getX();
				endPos[1] = mc.player.blockPosition().getZ();
				queued[0] = mapSize(s, MapSession.class, "pending");
				queued[1] = mapSize(m, MapLevel.class, "unsaved");
				return "pending=" + queued[0] + " unsaved=" + queued[1]
					+ " inFlight=" + m.bakingCount() + " chunks=" + m.chunkCount();
			});
			Diorama.LOGGER.info("DimensionSave before going to the Nether: {} (seen {} chunks)", backlog, seen.size());
			if (endPos[0] - startPos[0] < blocks) {
				failures.add("Flight timed out after only " + (endPos[0] - startPos[0]) + " of " + blocks + " blocks");
			}
			if (queued[0] == 0 || queued[1] == 0) {
				failures.add("The flight left nothing queued to save (pending=" + queued[0] + ", unsaved=" + queued[1] + "), so the trip tests nothing");
			}
			int sessions = context.computeOnClient(mc -> MapSession.started());
			world.getServer().runCommand("execute in minecraft:the_nether run tp @a 0 100 0");
			context.waitFor(mc -> MapSession.started() > sessions && MapSession.get() != null && MapSession.get().isFor(mc.level)
				&& mc.level.dimension() == net.minecraft.world.level.Level.NETHER, 1200);
			// Every chunk the client had loaded that the sky view can draw: the chunks beside it and south
			// of it, which the camera's rays cross, were loaded too.
			Map<Long, double[]> drawable = new HashMap<>();
			for (Map.Entry<Long, double[]> e : loaded.entrySet()) {
				int cx = (int) (e.getKey() >> 32);
				int cz = (int) (long) e.getKey();
				boolean all = true;
				for (int dx = -1; dx <= 1 && all; dx++) {
					for (int dz = -1; dz <= 6 && all; dz++) {
						all = loaded.containsKey(ChunkSnapshot.key(cx + dx, cz + dz));
					}
				}
				if (all) {
					drawable.put(e.getKey(), e.getValue());
				}
			}
			// Read as the Nether's map opens: the Overworld's is saved by then, for whatever opens it next.
			int[] disk = checkSavedOnDisk(storeFolder[0], seen, drawable);
			Diorama.LOGGER.info("DimensionSave on disk after going to the Nether: {}/{} interior mapped chunks missing, {}/{} loaded chunks missing",
				disk[0], disk[1], disk[4], disk[5]);
			if (disk[4] > 0) {
				TileStore store = new TileStore(storeFolder[0]);
				try {
					List<String> missing = new ArrayList<>();
					Map<TileKey, int[]> cache = new HashMap<>();
					for (Map.Entry<Long, double[]> e : drawable.entrySet()) {
						if (pixelMissing(store, cache, e.getValue())) {
							missing.add((int) (e.getKey() >> 32) + "," + (int) (long) e.getKey());
						}
					}
					Diorama.LOGGER.info("DimensionSave missing chunks: {}", missing);
				} finally {
					store.close();
				}
			}
			if (disk[0] > 0 || disk[4] > 0) {
				failures.add("Land loaded before going to the Nether is missing from the saved map: " + disk[4] + "/" + disk[5]
					+ " loaded chunks, " + disk[0] + "/" + disk[1] + " interior mapped chunks");
			}

			// Back in the Overworld, far west of the route, so nothing near the route loads again.
			int backX = startPos[0] - 400;
			world.getServer().runCommand("execute in minecraft:overworld run tp @a " + backX + " 160 " + startPos[1]);
			context.waitFor(mc -> mc.level.dimension() == net.minecraft.world.level.Level.OVERWORLD && MapSession.get() != null
				&& MapSession.get().isFor(mc.level), 1200);
			context.waitTicks(40);
			context.setScreen(MapScreen::new);
			double midU = (startPos[0] + endPos[0]) / 2.0;
			double midV = Projection.v(70, startPos[1]);
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(midU, midV, 0.3, TileKey.SURFACE));
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("dimension-save-01-route-after-nether");
			// The far end of the route, where the land loaded last before the trip.
			double endU = startPos[0] + blocks + 64;
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(endU, midV, 1.0, TileKey.SURFACE));
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("dimension-save-02-route-end-after-nether");
			context.setScreen(() -> null);
		} finally {
			MapLevel.switchLikeLeavingForTests = false;
			context.runOnClient(mc -> {
				Settings.get().mapSavedChunks = fillBefore;
				mc.options.renderDistance().set(viewBefore);
			});
		}
		Diorama.LOGGER.info("DimensionSave summary: {} failures: {}", failures.size(), failures);
		if (!failures.isEmpty()) {
			throw new AssertionError("Dimension save failures:\n- " + String.join("\n- ", failures));
		}
	}

	/**
	 * A resident surface tile starts a partial bake for a surface change, then gets evicted from
	 * {@code MapLevel.tiles} while its partial bake is in flight (with the player far away so the
	 * minimap does not re-bake it). Verifies the patch still reaches {@link TileStore} on disk.
	 */
	private static void evictedPartialBakeSaved(ClientGameTestContext context, List<String> failures) {
		context.runOnClient(mc -> Settings.get().mapSavedChunks = false);
		TestWorldSave save;
		TileKey[] targetTile = new TileKey[1];
		int[] targetPixel = new int[1];
		int[] beforeRgb = new int[1];
		int[] markerPos = new int[3];
		Path[] storeFolder = new Path[1];
		try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(s -> {
			s.setName("Diorama Surface Save 2");
			s.setSeed("surface-save-2");
			s.setGameMode(net.minecraft.client.gui.screens.worldselection.WorldCreationUiState.SelectedGameMode.CREATIVE);
		}).create()) {
			save = world.getWorldSave();
			context.runOnClient(mc -> mc.options.renderDistance().set(8));
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 100, 2400);
			openLan(world);
			DioramaClientTest.waitUntilGenerated(context, world);
			DioramaClientTest.settle(context, 100);

			// Pick a spot near the player, wait for its tile to be resident and saved.
			int[] at = context.computeOnClient(mc -> new int[] {mc.player.blockPosition().getX(), mc.player.blockPosition().getZ()});
			int ground = world.getServer().computeOnServer(s -> s.overworld().getHeight(Heightmap.Types.WORLD_SURFACE, at[0] + 6, at[1] + 6));
			markerPos[0] = at[0] + 6;
			markerPos[1] = ground + 8;
			markerPos[2] = at[1] + 6;
			targetTile[0] = tileAt(markerPos[0], markerPos[1] + 1, markerPos[2]);
			targetPixel[0] = pixelAt(markerPos[0], markerPos[1] + 1, markerPos[2]);
			context.setScreen(MapScreen::new);
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(markerPos[0], Projection.v(markerPos[1], markerPos[2]), 2.0, TileKey.SURFACE));
			DioramaClientTest.settle(context, 60);
			context.waitFor(mc -> MapSession.get().map().peek(targetTile[0]) != null && MapSession.get().map().savedMap().read(targetTile[0]) != null, 600);
			beforeRgb[0] = context.computeOnClient(mc -> MapSession.get().map().savedMap().read(targetTile[0])[targetPixel[0]]);

			// Hide minimap so it does not re-request targetTile after eviction.
			boolean minimapWasOn = context.computeOnClient(mc -> Settings.get().minimap);
			context.runOnClient(mc -> Settings.get().minimap = false);
			try {
				// Place a 7x7 gold block platform to trigger a partial bake on targetTile.
				world.getServer().runOnServer(server -> {
					for (int dx = -3; dx <= 3; dx++) {
						for (int dz = -3; dz <= 3; dz++) {
							server.overworld().setBlockAndUpdate(new BlockPos(markerPos[0] + dx, markerPos[1], markerPos[2] + dz), Blocks.GOLD_BLOCK.defaultBlockState());
						}
					}
				});
				boolean caughtInFlight = false;
				for (int tick = 0; tick < 200; tick++) {
					context.waitTick();
					boolean evicted = context.computeOnClient(mc -> {
						MapLevel map = MapSession.get().map();
						if (setContains(map, MapLevel.class, "inFlight", targetTile[0]) && map.peek(targetTile[0]) != null) {
							removeFromMap(map, MapLevel.class, "tiles", targetTile[0]);
							// Close MapScreen in the same client tick so it never renders another frame wanting targetTile.
							mc.gui.setScreen(null);
							return true;
						}
						return false;
					});
					if (evicted) {
						caughtInFlight = true;
						break;
					}
				}
				context.setScreen(() -> null);
				// Wait for the partial bake to finish and check TileStore immediately before anything else can bake it.
				context.waitFor(mc -> MapSession.get().map().bakingCount() == 0, 600);
				boolean stayedEvicted = context.computeOnClient(mc -> MapSession.get().map().peek(targetTile[0]) == null);
				int afterRgb = context.computeOnClient(mc -> {
					storeFolder[0] = MapSession.get().map().savedMap().folder();
					return MapSession.get().map().savedMap().read(targetTile[0])[targetPixel[0]];
				});
				Diorama.LOGGER.info("SurfaceSave 2 evicted partial bake: caughtInFlight={}, stayedEvicted={}, beforeRgb={}, afterRgb={}",
					caughtInFlight, stayedEvicted, Integer.toHexString(beforeRgb[0]), Integer.toHexString(afterRgb));
				if (!caughtInFlight) {
					failures.add("Evicted partial bake test did not catch partial bake in flight");
				} else if (!stayedEvicted) {
					failures.add("Evicted partial bake test got a full bake (tile was re-inserted into MapLevel.tiles)");
				} else if (afterRgb == beforeRgb[0]) {
					failures.add("Evicted partial bake was dropped without saving to TileStore (pixel stayed " + Integer.toHexString(beforeRgb[0]) + ")");
				}
				// Move far away before restoring the minimap, so the minimap does not re-bake targetTile before Save & Quit.
				world.getServer().runCommand("tp @a " + (markerPos[0] + 1500) + " 160 " + markerPos[2]);
				context.waitTicks(20);
				DioramaClientTest.waitUntilGenerated(context, world);
				context.waitTicks(20);
			} finally {
				context.runOnClient(mc -> Settings.get().minimap = minimapWasOn);
			}
		}
		context.waitFor(mc -> MapSession.get() == null, 400);
		int diskRgb = readPixelOnDisk(storeFolder[0], targetTile[0], targetPixel[0]);
		Diorama.LOGGER.info("SurfaceSave 2 evicted partial bake on disk after quit: diskRgb={}", Integer.toHexString(diskRgb));
		if (diskRgb == beforeRgb[0] || (diskRgb >>> 24) == 0) {
			failures.add("Evicted partial bake did not persist to disk after Save & Quit (diskRgb=" + Integer.toHexString(diskRgb)
				+ ", beforeRgb=" + Integer.toHexString(beforeRgb[0]) + ")");
		}
		try (TestSingleplayerContext reopened = save.open()) {
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 50, 2400);
			context.setScreen(MapScreen::new);
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(markerPos[0], Projection.v(markerPos[1], markerPos[2]), 2.5, TileKey.SURFACE));
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("surface-save-02-evicted-partial-after-quit");
			context.setScreen(() -> null);
		}
	}

	/**
	 * Singleplayer with {@code mapSavedChunks} on, opened to LAN: outer south edge chunks loaded
	 * live are left undrawn until chunks south of them load. Verifies {@code handOverLiveChunks}
	 * does not mark those undrawn chunks {@code Progress.LIVE}, so force-loading the land around
	 * them allows {@link SavedChunkImport} to draw them cleanly.
	 */
	private static void undrawnEdgeChunksNotMarkedLive(ClientGameTestContext context, List<String> failures) {
		context.runOnClient(mc -> {
			Settings.get().mapSavedChunks = true;
			mc.options.renderDistance().set(8);
		});
		Object[] upgradeState = new Object[5];
		try (TestSingleplayerContext world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(s -> {
			s.setName("Diorama Surface Save 3");
			s.setSeed("surface-save-3");
			s.setGameMode(net.minecraft.client.gui.screens.worldselection.WorldCreationUiState.SelectedGameMode.CREATIVE);
		}).create()) {
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().savedChunks() != null && MapSession.get().map().chunkCount() > 100, 2400);
			openLan(world);
			DioramaClientTest.waitUntilGenerated(context, world);
			DioramaClientTest.settle(context, 120);
			context.waitFor(mc -> mapSize(MapSession.get().map(), MapLevel.class, "unsaved") == 0
				&& MapSession.get().map().bakingCount() == 0, 2400);
			context.waitTicks(80);
			SavedChunkImport importer = context.computeOnClient(mc -> MapSession.get().savedChunks());
			// Open MapScreen so SavedChunkImport runs at map-open speed even with LAN keeping the world unpaused.
			context.setScreen(MapScreen::new);
			int initialListings = importer.listings();
			context.runOnClient(mc -> importer.rescanSoon());
			context.waitFor(mc -> importer.listings() > initialListings && importer.idle(), 3600);
			context.setScreen(() -> null);

			// Collect all live chunks that are still transparent in TileStore (south edge), and count how many were marked LIVE.
			List<int[]> transparentLive = new ArrayList<>();
			int[] markedLiveCount = new int[1];
			context.runOnClient(mc -> {
				MapLevel map = MapSession.get().map();
				TileStore store = map.savedMap();
				for (long key : map.chunksNow().keySet()) {
					int cx = (int) (key >> 32);
					int cz = (int) key;
					if (!mc.level.getChunkSource().hasChunk(cx, cz)) {
						continue;
					}
					int x = cx * 16 + 8;
					int z = cz * 16 + 8;
					int y = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
					TileKey tk = tileAt(x, y, z);
					int[] pixels = store.read(tk);
					int p = pixelAt(x, y, z);
					if (pixels == null || (pixels[p] >>> 24) == 0) {
						transparentLive.add(new int[] {cx, cz, x, y, z});
						if (isMarkedLive(importer, cx, cz)) {
							markedLiveCount[0]++;
						}
					}
				}
			});
			Diorama.LOGGER.info("SurfaceSave 3: {} transparent live edge chunks, {} wrongly marked Progress.LIVE",
				transparentLive.size(), markedLiveCount[0]);
			if (transparentLive.isEmpty()) {
				failures.add("Edge chunk test found no transparent live edge chunks");
				return;
			}
			if (markedLiveCount[0] > 0) {
				failures.add("Undrawn live edge chunks marked Progress.LIVE: " + markedLiveCount[0] + " of " + transparentLive.size());
			}
			// Pick one transparent edge chunk, move away so client and server unload it, force-load a 5x7 area around/south of it on the server, unload, save, and rescan.
			int[] c = transparentLive.get(0);
			int[] upgradeTarget = null;
			for (int[] other : transparentLive) {
				if (Math.abs(other[0] - c[0]) >= 5 || Math.abs(other[1] - c[1]) >= 5) {
					upgradeTarget = other;
					break;
				}
			}
			world.getServer().runCommand("tp @a " + (c[2] + 2000) + " 160 " + c[4]);
			context.waitTicks(20);
			DioramaClientTest.waitUntilGenerated(context, world);
			context.waitTicks(40);
			forceloadAndSave(context, world, c);
			context.setScreen(MapScreen::new);
			int listingsBefore = importer.listings();
			int drawnBefore = importer.drawnCount();
			context.runOnClient(mc -> importer.rescanSoon());
			context.waitFor(mc -> importer.listings() > listingsBefore && importer.idle(), 3600);

			String diag = context.computeOnClient(mc -> {
				TileStore store = MapSession.get().map().savedMap();
				TileKey tk = tileAt(c[2], c[3], c[4]);
				int[] pixels = store.read(tk);
				int px = pixels == null ? 0 : pixels[pixelAt(c[2], c[3], c[4])];
				StringBuilder sb = new StringBuilder();
				sb.append("c=").append(c[0]).append(',').append(c[1])
					.append(" y=").append(c[3])
					.append(" tile=").append(tk)
					.append(" px=").append(Integer.toHexString(px))
					.append(" drawn=").append(drawnBefore).append("->").append(importer.drawnCount());
				for (int dz = 0; dz <= 4; dz++) {
					sb.append(" [").append(c[0]).append(',').append(c[1] + dz).append(":live=")
						.append(isMarkedLive(importer, c[0], c[1] + dz))
						.append(",prog=").append(progressTime(importer, c[0], c[1] + dz))
						.append(",reg=").append(regionTime(importer, c[0], c[1] + dz))
						.append(']');
				}
				return sb.toString();
			});
			Diorama.LOGGER.info("SurfaceSave 3 after forceload: {}", diag);
			boolean stillMissing = context.computeOnClient(mc -> {
				TileStore store = MapSession.get().map().savedMap();
				TileKey tk = tileAt(c[2], c[3], c[4]);
				int[] pixels = store.read(tk);
				return pixels == null || (pixels[pixelAt(c[2], c[3], c[4])] >>> 24) == 0;
			});
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(c[2], Projection.v(c[3], c[4]), 1.0, TileKey.SURFACE));
			DioramaClientTest.settle(context, 40);
			context.takeScreenshot("surface-save-03-edge-after-forceload");
			context.setScreen(() -> null);
			if (stillMissing) {
				failures.add("Edge chunk " + c[0] + "," + c[1] + " stayed missing even after force-loading around it and SavedChunkImport finishing (" + diag + ")");
			}
			// Also check that a pre-existing DSC2 saved-chunks.bin with LIVE on a still-transparent edge chunk heals on reopen.
			if (upgradeTarget == null) {
				failures.add("Edge chunk test found no second transparent edge chunk for DSC2 upgrade check");
				return;
			}
			int[] c2 = upgradeTarget;
			// Stop SavedChunkImport before force-loading c2's neighbours so the first session cannot heal c2 early.
			context.runOnClient(mc -> Settings.get().mapSavedChunks = false);
			context.waitFor(mc -> MapSession.get().savedChunks() == null && importer.finished(), 600);
			forceloadAndSave(context, world, c2);
			// Re-open with a DSC2 progress file that has c2 marked Progress.LIVE (-1) and its neighbours already stamped.
			Path importFolder = context.computeOnClient(mc -> MapSession.get().map().importFolder());
			Path regionFolder = world.getServer().computeOnServer(s -> net.minecraft.world.level.dimension.DimensionType
				.getStorageFolder(net.minecraft.world.level.Level.OVERWORLD, s.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT))
				.resolve("region"));
			TestWorldSave save = world.getWorldSave();
			// Wait for session close after leaving World 3 below, then verify c2 is still absent on disk, patch saved-chunks.bin and reopen.
			upgradeState[0] = save;
			upgradeState[1] = importFolder;
			upgradeState[2] = c2;
			upgradeState[3] = regionFolder;
			upgradeState[4] = importer;
		}
		if (upgradeState[0] != null) {
			SavedChunkImport prevImporter = (SavedChunkImport) upgradeState[4];
			context.waitFor(mc -> MapSession.get() == null && prevImporter.finished(), 600);
			TestWorldSave save = (TestWorldSave) upgradeState[0];
			Path importFolder = (Path) upgradeState[1];
			Path progressFile = importFolder.resolve("saved-chunks.bin");
			int[] c2 = (int[]) upgradeState[2];
			Path regionFolder = (Path) upgradeState[3];
			int c2BeforeUpgrade = readPixelOnDisk(importFolder, tileAt(c2[2], c2[3], c2[4]), pixelAt(c2[2], c2[3], c2[4]));
			if ((c2BeforeUpgrade >>> 24) != 0) {
				failures.add("DSC2 upgrade target chunk " + c2[0] + "," + c2[1] + " was already drawn on disk before migration (rgb="
					+ Integer.toHexString(c2BeforeUpgrade) + ")");
				return;
			}
			writeLegacyDsc2WithLive(progressFile, regionFolder, c2[0], c2[1]);
			context.runOnClient(mc -> Settings.get().mapSavedChunks = true);
			try (TestSingleplayerContext reopened = save.open()) {
				context.waitFor(mc -> MapSession.get() != null && MapSession.get().savedChunks() != null, 2400);
				SavedChunkImport importer = context.computeOnClient(mc -> MapSession.get().savedChunks());
				context.setScreen(MapScreen::new);
				int listingsBefore = importer.listings();
				context.runOnClient(mc -> importer.rescanSoon());
				context.waitFor(mc -> importer.listings() > listingsBefore && importer.idle(), 3600);
				boolean healed = context.computeOnClient(mc -> {
					TileStore store = MapSession.get().map().savedMap();
					TileKey tk = tileAt(c2[2], c2[3], c2[4]);
					int[] pixels = store.read(tk);
					return pixels != null && (pixels[pixelAt(c2[2], c2[3], c2[4])] >>> 24) != 0;
				});
				context.setScreen(() -> null);
				int magicAfter = readMagic(progressFile);
				Diorama.LOGGER.info("SurfaceSave 3 DSC2 upgrade: chunk={},{} healed={} magicAfter={}",
					c2[0], c2[1], healed, Integer.toHexString(magicAfter));
				if (!healed) {
					failures.add("Legacy DSC2 LIVE edge chunk " + c2[0] + "," + c2[1] + " did not heal on reopen");
				}
				if (magicAfter != 0x44534333) {
					failures.add("saved-chunks.bin did not upgrade to DSC3 (magic=" + Integer.toHexString(magicAfter) + ")");
				}
			}
		}
	}

	private static void makeGround(ClientGameTestContext context, TestSingleplayerContext world, int x, int z) {
		world.getServer().runCommand("forceload add " + x + " " + z + " " + (x + 255) + " " + (z + 255));
		for (int i = 0; !world.getServer().computeOnServer(server -> {
			for (int dx = 0; dx < 16; dx++) {
				for (int dz = 0; dz < 16; dz++) {
					if (server.overworld().getChunkSource().getChunkNow((x >> 4) + dx, (z >> 4) + dz) == null) {
						return false;
					}
				}
			}
			return true;
		}); i++) {
			if (i > 6000) {
				throw new AssertionError("The forced chunks never loaded");
			}
			context.waitTick();
		}
		world.getServer().runCommand("forceload remove all");
	}

	private static void forceloadAndSave(ClientGameTestContext context, TestSingleplayerContext world, int[] c) {
		int top = Math.max(200, context.computeOnClient(mc -> MapSession.get() != null ? MapSession.get().map().topY() + 16 : 200));
		int south = Math.max(6, (int) Math.ceil((top - c[3]) * Projection.cos() / Projection.sin() / 16.0) + 1);
		int x0 = (c[0] - 2) * 16;
		int z0 = (c[1] - 2) * 16;
		int x1 = (c[0] + 2) * 16 + 15;
		int z1 = (c[1] + south) * 16 + 15;
		world.getServer().runCommand("forceload add " + x0 + " " + z0 + " " + x1 + " " + z1);
		for (int i = 0; !world.getServer().computeOnServer(server -> {
			for (int cx = c[0] - 2; cx <= c[0] + 2; cx++) {
				for (int cz = c[1] - 2; cz <= c[1] + south; cz++) {
					if (server.overworld().getChunkSource().getChunkNow(cx, cz) == null) {
						return false;
					}
				}
			}
			return true;
		}); i++) {
			if (i > 2400) {
				throw new AssertionError("Forced chunks around " + c[0] + "," + c[1] + " never loaded");
			}
			context.waitTick();
		}
		world.getServer().runCommand("forceload remove all");
		for (int i = 0; world.getServer().computeOnServer(server -> server.overworld().getChunkSource().getChunkNow(c[0], c[1] + 2) != null); i++) {
			if (i > 2400) {
				break;
			}
			context.waitTick();
		}
		world.getServer().runOnServer(s -> s.saveEverything(true, true, true));
		context.waitTicks(40);
	}

	private static boolean isInterior(Map<Long, double[]> seen, int cx, int cz) {
		for (int dx = -3; dx <= 3; dx++) {
			for (int dz = -3; dz <= 3; dz++) {
				if (!seen.containsKey(ChunkSnapshot.key(cx + dx, cz + dz))) {
					return false;
				}
			}
		}
		return true;
	}

	private static boolean pixelMissing(TileStore store, Map<TileKey, int[]> cache, double[] uv) {
		TileKey tk = new TileKey(TileKey.SURFACE, (int) Math.floor(uv[0] / Projection.TILE_UNITS), (int) Math.floor(uv[1] / Projection.TILE_UNITS));
		int[] pixels = cache.computeIfAbsent(tk, k -> {
			int[] read = store.read(k);
			return read == null ? new int[0] : read;
		});
		int px = Math.max(0, Math.min(Projection.TILE_PIXELS - 1, (int) ((uv[0] - tk.minU()) * Projection.PIXELS_PER_UNIT)));
		int py = Math.max(0, Math.min(Projection.TILE_PIXELS - 1, (int) ((uv[1] - tk.minV()) * Projection.PIXELS_PER_UNIT)));
		return pixels.length == 0 || (pixels[py * Projection.TILE_PIXELS + px] >>> 24) == 0;
	}

	private static int[] checkSavedOnDisk(Path folder, Map<Long, double[]> seen, Map<Long, double[]> unsavedSamples) {
		TileStore store = new TileStore(folder);
		try {
			int inside = 0;
			int insideMissing = 0;
			int totalMissing = 0;
			Map<TileKey, int[]> cache = new HashMap<>();
			for (Map.Entry<Long, double[]> e : seen.entrySet()) {
				int cx = (int) (e.getKey() >> 32);
				int cz = (int) (long) e.getKey();
				boolean miss = pixelMissing(store, cache, e.getValue());
				if (miss) {
					totalMissing++;
				}
				if (isInterior(seen, cx, cz)) {
					inside++;
					if (miss) {
						insideMissing++;
					}
				}
			}
			int unsavedMissing = 0;
			for (double[] uv : unsavedSamples.values()) {
				if (pixelMissing(store, cache, uv)) {
					unsavedMissing++;
				}
			}
			return new int[] {insideMissing, inside, totalMissing, seen.size(), unsavedMissing, unsavedSamples.size()};
		} finally {
			store.close();
		}
	}

	private static int readPixelOnDisk(Path folder, TileKey key, int pixel) {
		TileStore store = new TileStore(folder);
		try {
			int[] pixels = store.read(key);
			return pixels == null ? 0 : pixels[pixel];
		} finally {
			store.close();
		}
	}

	private static void writeLegacyDsc2WithLive(Path progressFile, Path regionFolder, int liveCx, int liveCz) {
		Map<Long, int[]> regions = new HashMap<>();
		java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
		try (java.nio.file.DirectoryStream<Path> files = java.nio.file.Files.newDirectoryStream(regionFolder, "r.*.mca")) {
			for (Path file : files) {
				java.util.regex.Matcher m = pattern.matcher(file.getFileName().toString());
				if (!m.matches()) {
					continue;
				}
				byte[] header = new byte[8192];
				try (java.io.InputStream in = java.nio.file.Files.newInputStream(file)) {
					int read = 0;
					while (read < header.length) {
						int n = in.read(header, read, header.length - read);
						if (n < 0) {
							break;
						}
						read += n;
					}
					if (read < header.length) {
						continue;
					}
				}
				java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(header);
				int[] times = new int[1024];
				for (int i = 0; i < 1024; i++) {
					int location = buf.getInt(i * 4);
					int time = buf.getInt(4096 + i * 4);
					times[i] = location == 0 ? 0 : Math.max(1, time);
				}
				int rx = Integer.parseInt(m.group(1));
				int rz = Integer.parseInt(m.group(2));
				regions.put(((long) rx << 32) | (rz & 0xFFFFFFFFL), times);
			}
			long liveRegion = ((long) (liveCx >> 5) << 32) | ((liveCz >> 5) & 0xFFFFFFFFL);
			int[] liveTimes = regions.computeIfAbsent(liveRegion, k -> new int[1024]);
			liveTimes[((liveCz & 31) << 5) | (liveCx & 31)] = -1;
			java.nio.file.Files.createDirectories(progressFile.getParent());
			try (java.io.DataOutputStream out = new java.io.DataOutputStream(java.nio.file.Files.newOutputStream(progressFile))) {
				out.writeInt(0x44534332);
				java.util.zip.DeflaterOutputStream deflated = new java.util.zip.DeflaterOutputStream(out);
				java.io.DataOutputStream data = new java.io.DataOutputStream(deflated);
				data.writeInt(regions.size());
				for (Map.Entry<Long, int[]> e : regions.entrySet()) {
					data.writeInt((int) (e.getKey() >> 32));
					data.writeInt((int) (long) e.getKey());
					for (int time : e.getValue()) {
						data.writeInt(time);
					}
				}
				data.flush();
				deflated.finish();
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static int readMagic(Path file) {
		try (java.io.DataInputStream in = new java.io.DataInputStream(java.nio.file.Files.newInputStream(file))) {
			return in.readInt();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static List<?> mapKeys(Object owner, Class<?> type, String field) {
		try {
			Field f = type.getDeclaredField(field);
			f.setAccessible(true);
			return new ArrayList<>(((Map<?, ?>) f.get(owner)).keySet());
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static void noteSeen(net.minecraft.client.Minecraft mc, Map<Long, double[]> seen) {
		for (long key : MapSession.get().map().chunksNow().keySet()) {
			int cx = (int) (key >> 32);
			int cz = (int) key;
			if (!seen.containsKey(key) && mc.level.getChunkSource().hasChunk(cx, cz)) {
				int x = cx * 16 + 8;
				int z = cz * 16 + 8;
				int top = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
				seen.put(key, new double[] {x + 0.5, Projection.v(top, z + 0.5) + 0.01});
			}
		}
	}

	/** Every chunk the client has loaded in a box, with a point on its surface in map space. */
	private static void noteLoaded(net.minecraft.client.Minecraft mc, Map<Long, double[]> loaded, int x0, int z0, int x1, int z1) {
		for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
			for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
				if (mc.level.getChunkSource().hasChunk(cx, cz)) {
					int x = cx * 16 + 8;
					int z = cz * 16 + 8;
					int top = mc.level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
					loaded.put(ChunkSnapshot.key(cx, cz), new double[] {x + 0.5, Projection.v(top, z + 0.5) + 0.01});
				}
			}
		}
	}

	private static void openLan(TestSingleplayerContext world) {
		int port;
		try (java.net.ServerSocket free = new java.net.ServerSocket(0)) {
			port = free.getLocalPort();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		world.getServer().runOnServer(s -> s.setUsesAuthentication(false));
		world.getServer().runCommand("publish true " + port);
		world.getServer().runCommand("publish true creative " + port);
		if (!world.getServer().computeOnServer(s -> s.isPublished())) {
			throw new AssertionError("/publish didn't open the world to LAN on port " + port);
		}
	}

	private static TileKey tileAt(int x, int y, int z) {
		double u = Projection.u(x + 0.5, z + 0.5);
		double v = Projection.v(x + 0.5, y, z + 0.5);
		return new TileKey(TileKey.SURFACE, (int) Math.floor(u / Projection.TILE_UNITS), (int) Math.floor(v / Projection.TILE_UNITS));
	}

	private static int pixelAt(int x, int y, int z) {
		double u = Projection.u(x + 0.5, z + 0.5);
		double v = Projection.v(x + 0.5, y, z + 0.5);
		TileKey tk = tileAt(x, y, z);
		int px = Math.max(0, Math.min(Projection.TILE_PIXELS - 1, (int) ((u - tk.minU()) * Projection.PIXELS_PER_UNIT)));
		int py = Math.max(0, Math.min(Projection.TILE_PIXELS - 1, (int) ((v - tk.minV()) * Projection.PIXELS_PER_UNIT)));
		return py * Projection.TILE_PIXELS + px;
	}

	private static boolean isMarkedLive(SavedChunkImport importer, int cx, int cz) {
		return progressTime(importer, cx, cz) == -1;
	}

	private static int progressTime(SavedChunkImport importer, int cx, int cz) {
		try {
			Field pf = SavedChunkImport.class.getDeclaredField("progress");
			pf.setAccessible(true);
			Object progress = pf.get(importer);
			if (progress == null) {
				return 0;
			}
			java.lang.reflect.Method time = progress.getClass().getDeclaredMethod("time", int.class, int.class, int.class);
			time.setAccessible(true);
			int index = ((cz & 31) << 5) | (cx & 31);
			return (Integer) time.invoke(progress, cx >> 5, cz >> 5, index);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	@SuppressWarnings("unchecked")
	private static int regionTime(SavedChunkImport importer, int cx, int cz) {
		try {
			Field rf = SavedChunkImport.class.getDeclaredField("regions");
			rf.setAccessible(true);
			Map<Long, int[]> regions = (Map<Long, int[]>) rf.get(importer);
			long rk = ((long) (cx >> 5) << 32) | ((cz >> 5) & 0xFFFFFFFFL);
			int[] times = regions.get(rk);
			return times == null ? -999 : times[((cz & 31) << 5) | (cx & 31)];
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static int mapSize(Object owner, Class<?> type, String field) {
		try {
			Field f = type.getDeclaredField(field);
			f.setAccessible(true);
			return ((Map<?, ?>) f.get(owner)).size();
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static boolean setContains(Object owner, Class<?> type, String field, Object key) {
		try {
			Field f = type.getDeclaredField(field);
			f.setAccessible(true);
			return ((java.util.Set<?>) f.get(owner)).contains(key);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static void removeFromMap(Object owner, Class<?> type, String field, Object key) {
		try {
			Field f = type.getDeclaredField(field);
			f.setAccessible(true);
			Object removed = ((Map<?, ?>) f.get(owner)).remove(key);
			if (removed instanceof MapTile tile) {
				java.lang.reflect.Method close = MapTile.class.getDeclaredMethod("close");
				close.setAccessible(true);
				close.invoke(tile);
			}
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}
}
