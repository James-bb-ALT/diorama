package dev.diorama.test;

import dev.diorama.Diorama;
import dev.diorama.MapSession;
import dev.diorama.data.ChunkSave;
import dev.diorama.data.SavedChunks;
import dev.diorama.render.MapLevel;
import dev.diorama.render.SavedChunkImport;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.fabricmc.fabric.api.client.gametest.v1.world.TestWorldSave;
import net.minecraft.server.MinecraftServer;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;

/**
 * Leaving a world while the map is filling in from its save ({@code leave-during-fill}): the world
 * closes with the fill's work unfinished, opens again at once, and the old fill's threads end
 * while the new one starts, round after round. Each round the server makes ground the fill hasn't
 * drawn, out of the player's sight as a pre-generation tool would, the player goes somewhere new,
 * and once the fill has drawn a tile since, the world is left from the pause menu, as Save &amp; Quit
 * is, while the fill draws another: paused, it draws at full speed, so its reads are still waiting
 * on the server as the server stops. None of them may say it couldn't read a chunk: with C2ME,
 * whose storage cancels them, each used to (#546). Whether a read is waiting at that moment is a
 * race, so a last round leaves while reading the save without a pause, as a fill drawing on the GPU
 * does.
 */
final class LeaveDuringFillTest {
	private static final int ROUNDS = 6;
	/** Chunks a side of the ground made each round: as many as one forceload takes, many tiles' worth, so the fill has work left when the world is left. */
	private static final int CHUNKS = 16;

	private LeaveDuringFillTest() {
	}

	static void run(ClientGameTestContext context) {
		AtomicInteger failedReads = new AtomicInteger();
		// On the root's config, beside the log file: one of Diorama's own would take its lines out of the file.
		// The constructor old log4j has too: 1.20.1 Forge's lacks the newer ones.
		LoggerConfig root = ((LoggerContext) LogManager.getContext(false)).getConfiguration().getRootLogger();
		AbstractAppender counter = new AbstractAppender("diorama-leave-during-fill", null, null, true) {
			@Override
			public void append(LogEvent event) {
				String message = event.getMessage().getFormattedMessage();
				if (event.getLoggerName().equals(Diorama.MOD_ID) && event.getLevel().isMoreSpecificThan(Level.WARN) && (message.startsWith("Couldn't read saved chunk")
					|| message.startsWith("Couldn't scan saved chunk") || message.startsWith("Drawing saved chunks failed"))) {
					failedReads.incrementAndGet();
				}
			}
		};
		counter.start();
		root.addAppender(counter, null, null);
		try {
			run(context, failedReads);
		} finally {
			root.removeAppender(counter.getName());
			counter.stop();
		}
	}

	private static void run(ClientGameTestContext context, AtomicInteger failedReads) {
		TestWorldSave save = null;
		SavedChunkImport left = null;
		int withWorkLeft = 0;
		for (int round = 0; round < ROUNDS; round++) {
			SavedChunkImport job;
			long leaving;
			try (TestSingleplayerContext world = save == null
				? context.worldBuilder().adjustSettings(s -> {
					s.setName("Diorama Leave Fill");
					s.setSeed("leave-during-fill");
					// No fall from the teleports' height to die of.
					s.setGameMode(net.minecraft.client.gui.screens.worldselection.WorldCreationUiState.SelectedGameMode.CREATIVE);
				}).create()
				: save.open()) {
				save = world.getWorldSave();
				context.waitFor(mc -> MapSession.get() != null && MapSession.get().savedChunks() != null, 2400);
				if (left != null) {
					// Opened again straight away: the fill from before ends while this one starts.
					SavedChunkImport previous = left;
					context.waitFor(mc -> previous.finished(), 1200);
				}
				int x = 4000 + round * 1500;
				int z = 4000;
				// Somewhere new, as the 0.8.0 smoke test did before leaving, so the map has new ground to
				// draw live too.
				world.getServer().runCommand("tp @a " + x + " 200 " + z);
				DioramaClientTest.waitUntilGenerated(context, world);
				// On a chunk's corner. The fill only learns of it at its next listing, below.
				makeUnseenGround(context, world, (x + 320) & ~15, z);
				// All generated before leaving, which Minecraft 1.21.1 needs.
				DioramaClientTest.waitUntilGenerated(context, world);
				// The fill lists the save, and the world is left on its first tile since, or once it
				// has nothing to do, if its listing every minute came first and drew it all. Left from
				// the pause menu while a tile is being drawn: in play, the fill rests between tiles.
				SavedChunkImport filling = context.computeOnClient(mc -> MapSession.get().savedChunks());
				Set<?> baking = savedTilesBaking(context.computeOnClient(mc -> MapSession.get().map()));
				int before = filling.drawnCount();
				context.runOnClient(mc -> filling.rescanSoon());
				context.waitFor(mc -> filling.drawnCount() > before || filling.idle(), 6000);
				context.setScreen(() -> new net.minecraft.client.gui.screens.PauseScreen(true));
				context.waitFor(mc -> !baking.isEmpty() || filling.idle(), 1200);
				job = filling;
				leaving = System.nanoTime();
			}
			long closeMs = (System.nanoTime() - leaving) / 1_000_000;
			int chunksLeft = job.chunksLeft();
			Diorama.LOGGER.info("Leave during fill, round {}: left in {} ms with {} chunks left to draw", round, closeMs, chunksLeft);
			withWorkLeft += chunksLeft > 0 ? 1 : 0;
			left = job;
		}
		if (withWorkLeft < ROUNDS / 2) {
			throw new AssertionError("Only " + withWorkLeft + " of " + ROUNDS + " rounds left the world with the fill's work unfinished");
		}
		// Leaving is noticed on the next tick, which stops the fill; its tile in progress may finish.
		SavedChunkImport last = left;
		context.waitFor(mc -> last.finished(), 1200);
		leaveWhileReading(context, save);
		if (failedReads.get() > 0) {
			throw new AssertionError(failedReads.get() + " reads from the save failed as the world was left");
		}
	}

	/**
	 * Opens the world again and leaves it while a thread reads its save chunk after chunk, through the
	 * rounds' ground and past it. A read has to say the server's gone by itself, before the map would
	 * close the save on its next tick.
	 */
	private static void leaveWhileReading(ClientGameTestContext context, TestWorldSave save) {
		java.util.concurrent.atomic.AtomicReference<SavedChunks> chunks = new java.util.concurrent.atomic.AtomicReference<>();
		java.util.concurrent.atomic.AtomicReference<Object> ended = new java.util.concurrent.atomic.AtomicReference<>();
		AtomicInteger reads = new AtomicInteger();
		Thread reader;
		try (TestSingleplayerContext world = save.open()) {
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().savedChunks() != null, 2400);
			chunks.set(context.computeOnClient(mc -> SavedChunks.open(mc.level, false)));
			reader = new Thread(() -> {
				try {
					for (int cz = 230; cz < 290; cz++) {
						for (int cx = 230; cx < 790; cx++) {
							chunks.get().read(cx, cz);
							reads.incrementAndGet();
						}
					}
					ended.set("read every chunk");
				} catch (ChunkSave.Late e) {
					// The server stopped: the read gave up without a word.
					ended.set(e);
				} catch (Throwable t) {
					ended.set(t);
				}
			}, "diorama-test-save-reader");
			reader.setDaemon(true);
			reader.start();
			context.waitFor(mc -> reads.get() > 200, 1200);
		}
		try {
			reader.join(30_000);
		} catch (InterruptedException e) {
			throw new AssertionError(e);
		} finally {
			// What the fill does on the next tick.
			chunks.get().close();
		}
		Diorama.LOGGER.info("Leave during fill: {} chunks read before the world was left", reads.get());
		if (reader.isAlive()) {
			throw new AssertionError("Reading the save didn't stop once the world was left");
		}
		if (!(ended.get() instanceof ChunkSave.Late)) {
			throw new AssertionError("Reading the save ended with " + ended.get() + " rather than the server being gone",
				ended.get() instanceof Throwable t ? t : null);
		}
	}

	/** The tiles from the save being drawn right now. */
	private static Set<?> savedTilesBaking(MapLevel map) {
		try {
			java.lang.reflect.Field field = MapLevel.class.getDeclaredField("savedTilesBaking");
			field.setAccessible(true);
			return (Set<?>) field.get(map);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	/** Has the server make and save a square of chunks the client never loads, then lets them go. */
	private static void makeUnseenGround(ClientGameTestContext context, TestSingleplayerContext world, int x, int z) {
		int last = CHUNKS * 16 - 1;
		world.getServer().runCommand("forceload add " + x + " " + z + " " + (x + last) + " " + (z + last));
		for (int i = 0; !world.getServer().computeOnServer(server -> loaded(server, x, z)); i++) {
			if (i > 2400) {
				throw new AssertionError("The forced chunks never loaded");
			}
			context.waitTick();
		}
		world.getServer().runCommand("forceload remove all");
		for (int i = 0; world.getServer().computeOnServer(server -> server.overworld().getChunkSource().getChunkNow(x >> 4, z >> 4) != null); i++) {
			if (i > 2400) {
				throw new AssertionError("The forced chunks never unloaded");
			}
			context.waitTick();
		}
		world.getServer().runOnServer(server -> server.saveEverything(true, true, true));
	}

	private static boolean loaded(MinecraftServer server, int x, int z) {
		for (int dx = 0; dx < CHUNKS; dx++) {
			for (int dz = 0; dz < CHUNKS; dz++) {
				if (server.overworld().getChunkSource().getChunkNow((x >> 4) + dx, (z >> 4) + dz) == null) {
					return false;
				}
			}
		}
		return true;
	}
}
