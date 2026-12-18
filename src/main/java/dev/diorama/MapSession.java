package dev.diorama;

import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.Overlays;
import dev.diorama.bake.TileKey;
import dev.diorama.compat.SubLevels;
import dev.diorama.craft.Crafts;
import dev.diorama.data.SeenBiomes;
import dev.diorama.data.ChunkSnapshot;
import dev.diorama.data.Copycats;
import dev.diorama.light.Lights;
import dev.diorama.render.MapLevel;
import dev.diorama.render.SavedChunkImport;
import dev.diorama.share.ShareClient;
import dev.diorama.waypoint.Portals;
import dev.diorama.waypoint.WaypointStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jspecify.annotations.Nullable;

/**
 * The map state for the world the client is in: which dimension's {@link MapLevel} is live,
 * which chunks are waiting to be snapshotted, and whether the player is underground.
 */
public final class MapSession {
	/** Chunk light usually lands a moment after the blocks, so new chunks wait this long. */
	private static final long LOAD_DELAY_MS = 750;
	private static final long CHANGE_DELAY_MS = 250;
	private static final int SNAPSHOTS_PER_TICK = 4;
	private static final long MAX_SNAPSHOT_NANOS_PER_TICK = 500_000L;
	/** How many blocks of rock above the player count as underground. A house roof is thinner. */
	private static final int MIN_CAVE_DEPTH = 8;
	/** How far up to look for open sky. */
	private static final int MAX_SKY_DEPTH = 32;

	private static @Nullable MapSession current;
	private static int started;
	private static final boolean DEBUG_CHANGES = Diorama.DEBUG;
	private static final Map<String, Integer> CHANGE_TALLY = new java.util.TreeMap<>();
	private static long lastTallyLog;

	private final ClientLevel level;
	private final MapLevel map;
	/**
	 * Whether this is the dimension's main map. A map the player made starts blank and stays theirs
	 * to fill, so only the main one fills in from the save.
	 */
	private final boolean mainMap;
	/** Fills the main map in from the world's save, in singleplayer; null elsewhere and when turned off. */
	private @Nullable SavedChunkImport savedChunks;
	/** Surface biomes of the land seen, for the map's tooltip on a server; null in singleplayer, where the world's save has them. */
	private final @Nullable SeenBiomes seenBiomes;
	private final Crafts crafts;
	/** Portals found in the save, waiting for the client thread to pin them. */
	private final Queue<Portals.Spot> savedPortals = new ConcurrentLinkedQueue<>();
	private final Lights lights;
	private final Map<Long, Pending> pending = new LinkedHashMap<>();
	/** Last known viewer chunk, kept for flushing {@link #pending} after the client leaves the level. */
	private int lastPlayerChunkX;
	private int lastPlayerChunkZ;
	private boolean underground;
	/** The slice {@link #autoLayer} shows underground, or {@link TileKey#SURFACE} before one is picked. */
	private int caveLayer = TileKey.SURFACE;
	private MapStyle style = MapStyle.get();

	private MapSession(ClientLevel level, @Nullable String key) {
		this.level = level;
		// The Nether's roof: its sky view looks down from just under it.
		int roof = level.dimensionType().hasCeiling() ? level.getMinY() + level.dimensionType().logicalHeight() : MapLevel.NO_ROOF;
		// Before the map opens: the folder it saves in goes by which way it faces.
		Projection.setFacing(key == null ? Facing.NORTH : Maps.of(key).facing());
		Path folder = mapFolder(level, key);
		this.map = new MapLevel(level.getMinY(), level.getMaxY() + 1, roof, folder);
		this.mainMap = key != null && Maps.of(key).active(level.dimension().identifier().toString()).isEmpty();
		this.seenBiomes = folder == null || Minecraft.getInstance().getSingleplayerServer() != null ? null : new SeenBiomes(folder.resolve("biomes"));
		this.crafts = new Crafts(level, this.map, folder, this::lookAgain);
		this.lights = new Lights(level, this.map);
	}

	/** Snapshots the chunks under a world box again, as its blocks may have changed unseen. */
	private void lookAgain(int[] box) {
		int[] change = {box[0] - 1, box[1] - 1, box[2] - 1, box[3] + 1, box[4] + 1, box[5] + 1, MapLevel.CHANGED_SURFACE};
		for (int cx = change[0] >> 4; cx <= change[3] >> 4; cx++) {
			for (int cz = change[2] >> 4; cz <= change[5] >> 4; cz++) {
				this.schedule(cx, cz, CHANGE_DELAY_MS, change);
			}
		}
	}

	/**
	 * Stops filling in from the save, then saves and closes the map. With {@code traceNanos} (Save
	 * &amp; Quit, shutdown, a change of dimension) it snapshots the queued chunks and traces the
	 * surface tiles not saved yet for up to that long ({@link MapLevel#close(long)}); map switches
	 * and disabling the map close without them.
	 */
	private void end(long traceNanos) {
		long start = System.nanoTime();
		if (this.savedChunks != null) {
			this.savedChunks.stop();
		}
		this.lights.close();
		this.crafts.close(this.ticks);
		if (traceNanos > 0) {
			this.flushPending();
		} else {
			this.pending.clear();
		}
		// After the queued chunks, whose biomes go in with them.
		if (this.seenBiomes != null) {
			this.seenBiomes.close();
		}
		this.map.close(traceNanos);
		long ms = (System.nanoTime() - start) / 1_000_000;
		if (ms >= 250) {
			Diorama.LOGGER.info("Saving the map of {} took {} ms", this.level.dimension().identifier(), ms);
		}
	}

	/**
	 * How long a change of dimension traces the land the map hasn't saved yet. In singleplayer, with
	 * the map filled in from the save, the save draws it later, so none. Elsewhere, as on a server,
	 * it's only drawn again once the player goes back there.
	 */
	private long switchTraceNanos() {
		boolean fromSave = mc().getSingleplayerServer() != null && Settings.get().mapSavedChunks && this.mainMap && this.map.importFolder() != null;
		return fromSave ? 0 : MapLevel.switchBakeNanos();
	}

	/**
	 * Snapshots chunks still waiting in {@link #pending} before the map closes, so land loaded
	 * shortly before leaving reaches the saved map. Chunks the client already unloaded are skipped.
	 */
	private void flushPending() {
		if (this.pending.isEmpty() || this.map.savedMap() == null || BlockLooks.get() == null) {
			this.pending.clear();
			return;
		}
		Entity viewer = viewer();
		// After a change of dimension the viewer is in the next one already.
		boolean here = viewer != null && viewer.level() == this.level;
		int playerChunkX = here ? viewer.blockPosition().getX() >> 4 : this.lastPlayerChunkX;
		int playerChunkZ = here ? viewer.blockPosition().getZ() >> 4 : this.lastPlayerChunkZ;
		for (Map.Entry<Long, Pending> entry : this.pending.entrySet()) {
			long key = entry.getKey();
			int cx = (int) (key >> 32);
			int cz = (int) key;
			Object loaded = this.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
			if (loaded instanceof LevelChunk chunk) {
				boolean known = this.map.worldChunk(cx, cz) != null;
				ChunkSnapshot snapshot = ChunkSnapshot.take(chunk, this.level);
				this.map.put(snapshot, known ? entry.getValue().box : null, playerChunkX, playerChunkZ);
				if (this.seenBiomes != null) {
					this.seenBiomes.record(chunk);
				}
			}
		}
		this.pending.clear();
	}

	/** The folder of the dimension's map in use ({@link Maps}), or null outside a world. */
	private static @Nullable Path mapFolder(ClientLevel level, @Nullable String key) {
		if (key == null) {
			return null;
		}
		Maps maps = Maps.of(key);
		String dimension = level.dimension().identifier().toString();
		return maps.tileFolder(dimension, maps.active(dimension));
	}

	/**
	 * The player switched a dimension to another of its maps. If it's this one, the map is saved and
	 * closed as on a dimension change, and the next tick starts one on the other map; its sweep for
	 * loaded chunks maps what's around the player again.
	 */
	public static void mapChanged(String dimension) {
		if (current != null && current.level.dimension().identifier().toString().equals(dimension)) {
			current.end(0);
			current = null;
		}
	}

	/** The player turned the map: this world's other dimensions pick it up as they open. */
	public static void facingChanged() {
		if (current != null) {
			current.map.colorsChanged();
		}
	}

	/** Turns this world's map by quarter turns, outside the map screen. False if there is no map here or the facing couldn't be saved. */
	public static boolean turn(int steps) {
		Maps maps = Maps.get();
		if (maps == null || current == null) {
			return false;
		}
		Facing now = Projection.facing().next(steps);
		if (!maps.facing(now)) {
			return false;
		}
		Projection.setFacing(now);
		facingChanged();
		return true;
	}

	public static @Nullable MapSession get() {
		return current;
	}

	/** Whether this is the session of that level: not yet, just after a respawn or a change of dimension, until the next tick. */
	public boolean isFor(@Nullable ClientLevel level) {
		return this.level == level;
	}

	/** For tests: how many sessions have started, one each time the player's level changes. */
	public static int started() {
		return started;
	}

	/** For tests: ticks until fog-of-war progress is next saved, short of leaving. */
	public int ticksToNextSeenSave() {
		return 600 - this.ticks % 600;
	}

	/**
	 * The world seed, which places slime chunks. Only known in singleplayer, and slime chunks
	 * only exist in the overworld.
	 */
	public @Nullable Long slimeSeed() {
		IntegratedServer server = Minecraft.getInstance().getSingleplayerServer();
		if (server == null || this.level.dimension() != Level.OVERWORLD) {
			return null;
		}
		return server.overworld().getSeed();
	}

	/**
	 * Saves and ends the session (draining unsaved surface tiles for game shutdown). Leaving a
	 * world is noticed by {@link #tick}.
	 */
	public static void close() {
		close(true);
	}

	/**
	 * Saves and ends the session. {@code saveUnsaved} drains queued snapshots and unsaved tiles;
	 * routine switches such as {@link ServerAddresses} pass {@code false}.
	 */
	public static void close(boolean saveUnsaved) {
		if (current != null) {
			current.end(saveUnsaved ? MapLevel.CLOSE_BAKE_NANOS : 0);
			current = null;
		}
	}

	/**
	 * Takes a finished tile, unless the frame already drew a GPU bake ({@code baked}). Call every
	 * frame, on the render thread.
	 */
	public static void frame(boolean baked) {
		MapSession session = current;
		if (session != null && !baked && session.level == mc().level) {
			session.map.takeFinished(1);
		}
	}

	/** Keeps the session in step with the client's level. Call every client tick. */
	public static void tick(Minecraft mc) {
		MapSession session = forLevel(mc.level);
		if (session == null) {
			return;
		}
		if (BlockLooks.get() == null) {
			BlockLooks.build();
		} else if (session.style != MapStyle.get()) {
			// Only a change the tiles show re-bakes them; the fog edge is drawn over them.
			boolean rebake = !MapStyle.get().looksLike(session.style);
			session.style = MapStyle.get();
			if (rebake) {
				session.map.colorsChanged();
			}
		} else if (BlockLooks.isStale() && mc.gui.overlay() == null) {
			// Not while the reload is still going: the models change a step before Fabric hands its
			// fluid handlers the new sprites, and the old ones' images are freed by then.
			BlockLooks.build();
			session.map.colorsChanged();
			// Snapshots hold biome tints from the old colormaps. Retake every loaded chunk;
			// chunks no longer loaded keep their old tints until you come back.
			session.resnapshotLoaded();
		}
		session.tickSession(mc);
	}

	/**
	 * The session for this level, starting a new one if the client moved to it. None while the
	 * server may still name the world: its chunks are mapped once the folder is known.
	 */
	private static @Nullable MapSession forLevel(@Nullable ClientLevel level) {
		if (current != null && current.level != level) {
			current.end(level == null ? MapLevel.CLOSE_BAKE_NANOS : current.switchTraceNanos());
			current = null;
		}
		if (level != null && ServerRules.mapOff(level.dimension().identifier().toString())) {
			// The map is off in this dimension: nothing is mapped or saved there, and what was
			// mapped before stays as it is on disk.
			if (current != null) {
				current.end(0);
				current = null;
			}
			return null;
		}
		if (level != null && current == null) {
			String key = WorldKey.current(level);
			if (key == null && WorldKey.waiting(level)) {
				return null;
			}
			current = new MapSession(level, key);
			started++;
		}
		return current;
	}

	/**
	 * Who the map follows: whoever the camera is on. Watching through another player or a mob, the
	 * server moves the camera, and itself, while this client's own player stays where it started,
	 * so everything about where the view is goes by this. Only what's about the player's self, like
	 * their deaths, their bed and what they're allowed to see, stays on {@code mc.player}.
	 */
	public static @Nullable Entity viewer() {
		Minecraft mc = mc();
		Entity camera = mc.getCameraEntity();
		return camera != null ? camera : mc.player;
	}

	public static void chunkLoaded(ClientLevel level, LevelChunk chunk) {
		// Immersive Portals keeps the levels seen through its portals loaded too, and their chunks
		// arrive while the client is briefly switched to them. The map follows the player's level.
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null || player.level() != level) {
			return;
		}
		// Chunks can arrive before the first client tick of a new level, so this may start the session.
		MapSession session = forLevel(level);
		if (session == null) {
			return;
		}
		int cx = chunk.getPos().x();
		int cz = chunk.getPos().z();
		if (session.sight != null) {
			session.sight.chunkLoaded(cx, cz, chunk);
		}
		if (SubLevels.holds(level, cx, cz)) {
			SubLevels.edited(cx, cz);
			return;
		}
		session.schedule(cx, cz, LOAD_DELAY_MS, null);
		// A neighbour snapshotted before this chunk loaded blended its tints along this edge against
		// the game's fallback biome. Snapshot it again and re-bake that strip, as the game itself
		// recolours its blocks there.
		int reach = ChunkSnapshot.BIOME_REACH;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				ChunkSnapshot around = session.map.worldChunk(cx + dx, cz + dz);
				if ((dx == 0 && dz == 0) || around == null || around.hasBiomesAround(-dx, -dz)) {
					continue;
				}
				int x0 = around.chunkX << 4;
				int z0 = around.chunkZ << 4;
				int[] strip = {
					dx < 0 ? x0 + 16 - reach : x0, level.getMinY(), dz < 0 ? z0 + 16 - reach : z0,
					dx > 0 ? x0 + reach - 1 : x0 + 15, level.getMaxY(), dz > 0 ? z0 + reach - 1 : z0 + 15,
					MapLevel.CHANGED_SURFACE
				};
				session.schedule(around.chunkX, around.chunkZ, CHANGE_DELAY_MS, strip);
			}
		}
	}

	private static boolean sameFromEverySide(BlockLooks looks, BlockState oldState, BlockState newState) {
		for (Facing facing : Facing.values()) {
			int oldId = Block.BLOCK_STATE_REGISTRY.getId(facing.turned(oldState));
			int newId = Block.BLOCK_STATE_REGISTRY.getId(facing.turned(newState));
			if (oldId < 0 || newId < 0 || !looks.sameLook(oldId, newId)) {
				return false;
			}
		}
		return true;
	}

	public static void blockChanged(ClientLevel level, BlockPos pos, BlockState oldState, BlockState newState) {
		if (current == null || current.level != level) {
			return;
		}
		BlockLooks looks = BlockLooks.get();
		// Only a change no side shows: the snapshot is kept for every facing the map can turn to.
		if (looks != null && sameFromEverySide(looks, oldState, newState)) {
			return;
		}
		if (current.sight != null) {
			current.sight.blockChanged(pos, newState);
		}
		if (DEBUG_CHANGES) {
			CHANGE_TALLY.merge(oldState.getBlock() + " -> " + newState.getBlock(), 1, Integer::sum);
			long now = System.currentTimeMillis();
			if (now - lastTallyLog > 10_000) {
				lastTallyLog = now;
				Diorama.LOGGER.info("Visible block changes so far: {}", CHANGE_TALLY);
			}
		}
		int cx = pos.getX() >> 4;
		int cz = pos.getZ() >> 4;
		if (SubLevels.holds(level, cx, cz)) {
			SubLevels.edited(cx, cz);
			return;
		}
		int surface = current.visibleFromSky(pos) ? MapLevel.CHANGED_SURFACE : 0;
		int[] box = {pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ(), surface};
		current.schedule(cx, cz, CHANGE_DELAY_MS, box);
		// A light source changing relights every neighbouring chunk, diagonals included. Other
		// edits only reach a neighbour through shading that reads across the border.
		boolean light = oldState.getLightEmission() != newState.getLightEmission();

		int lx = pos.getX() & 15;
		int lz = pos.getZ() & 15;
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				boolean touches = (dx == 0 || dx == -1 && lx == 0 || dx == 1 && lx == 15)
					&& (dz == 0 || dz == -1 && lz == 0 || dz == 1 && lz == 15);
				if ((dx != 0 || dz != 0) && (light || touches)) {
					current.schedule(cx + dx, cz + dz, CHANGE_DELAY_MS, box);
				}
			}
		}
	}

	/**
	 * A block entity got new data from the server. Filling or emptying a copycat changes only its
	 * block entity, not its block, so it comes this way: re-bake there if the copycat's material
	 * isn't what the map last saw. A chunk the map hasn't seen yet gets it in its first snapshot.
	 */
	public static void blockEntityChanged(ClientLevel level, BlockPos pos) {
		if (!Copycats.INSTALLED || current == null || current.level != level) {
			return;
		}
		if (SubLevels.holds(level, pos.getX() >> 4, pos.getZ() >> 4)) {
			// Only a copycat's data changes what the map draws of a ship; kinetic blocks and gauges
			// send block-entity packets continuously and mustn't re-read the whole ship.
			if (Copycats.isCopycat(level.getBlockEntity(pos))) {
				SubLevels.edited(pos.getX() >> 4, pos.getZ() >> 4);
			}
			return;
		}
		ChunkSnapshot snapshot = current.map.worldChunk(pos.getX() >> 4, pos.getZ() >> 4);
		if (snapshot == null || Copycats.material(level.getBlockEntity(pos)) == snapshot.copycatMaterial(pos.getX(), pos.getY(), pos.getZ())) {
			return;
		}
		int surface = current.visibleFromSky(pos) ? MapLevel.CHANGED_SURFACE : 0;
		current.schedule(pos.getX() >> 4, pos.getZ() >> 4, CHANGE_DELAY_MS, new int[] {pos.getX(), pos.getY(), pos.getZ(), pos.getX(), pos.getY(), pos.getZ(), surface});
	}

	/**
	 * The client's light engine changed a section's light, whether from a server packet or its
	 * own work (a torch placed, a wall opened, a roof closed). Cave slices draw light, and so do
	 * spawn spots, so the surface re-bakes too while they're on.
	 */
	public static void lightSectionChanged(ClientChunkCache source, SectionPos section, boolean blockLight) {
		if (current != null && current.level.getChunkSource() == source) {
			int x0 = section.minBlockX();
			int y0 = section.minBlockY();
			int z0 = section.minBlockZ();
			int surface = current.map.spawnSpots() || current.map.roofless() ? MapLevel.CHANGED_SURFACE_LIGHT : 0;
			if (blockLight && current.keepsBlockLight() && current.reachesSurface(section.x(), section.z(), y0 + 15)) {
				surface |= MapLevel.CHANGED_BLOCK_LIGHT;
			}
			current.schedule(section.x(), section.z(), CHANGE_DELAY_MS, new int[] {x0, y0, z0, x0 + 15, y0 + 15, z0 + 15, surface});
		}
	}

	/**
	 * Server light for a chunk was applied; {@code blockLight} has a bit for each light section
	 * (from one below the world's lowest) whose block light it sent.
	 */
	public static void lightUpdated(ClientLevel level, int chunkX, int chunkZ, java.util.BitSet blockLight) {
		if (current != null && current.level == level) {
			int x0 = chunkX << 4;
			int z0 = chunkZ << 4;
			int surface = current.map.spawnSpots() || current.map.roofless() ? MapLevel.CHANGED_SURFACE_LIGHT : 0;
			int highest = blockLight.length() - 1;
			if (highest >= 0 && current.keepsBlockLight()
				&& current.reachesSurface(chunkX, chunkZ, ((level.getMinSectionY() - 1 + highest) << 4) + 15)) {
				surface |= MapLevel.CHANGED_BLOCK_LIGHT;
			}
			current.schedule(chunkX, chunkZ, CHANGE_DELAY_MS, new int[] {x0, level.getMinY(), z0, x0 + 15, level.getMaxY(), z0 + 15, surface});
		}
	}

	/**
	 * Whether a block light change reaching up to {@code top} in this chunk can show in the sky view:
	 * up to its lowest visible surface or higher. A torch placed deep in a mine can't.
	 */
	private boolean reachesSurface(int chunkX, int chunkZ, int top) {
		dev.diorama.data.ChunkSnapshot chunk = this.map.worldChunk(chunkX, chunkZ);
		return chunk == null || top >= chunk.floorY;
	}

	/** Whether this dimension's sky view keeps its block light, for the night: it isn't under a roof, and its time moves. */
	private boolean keepsBlockLight() {
		return !this.map.roofless() && !this.level.dimensionType().hasFixedTime();
	}

	/**
	 * Whether a changed block can affect the sky view. A camera ray only reaches a block through
	 * open air connected to the sky, and vanilla sky light already tracks exactly that space, so
	 * a block counts if it or any neighbour has sky light. This is deliberately loose: a few
	 * changes the camera can't see still count, but buried ones (water and lava settling in
	 * sealed caves) don't. It misses only blocks more than 15 blocks under an overhang.
	 */
	private boolean visibleFromSky(BlockPos pos) {
		if (!this.level.dimensionType().hasSkyLight()) {
			return true;
		}
		BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
		if (this.level.getBrightness(LightLayer.SKY, pos) > 0) {
			return true;
		}
		for (Direction d : DIRECTIONS) {
			if (this.level.getBrightness(LightLayer.SKY, p.setWithOffset(pos, d)) > 0) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Queues a chunk for a fresh snapshot. {@code box} is the changed blocks as
	 * {x0, y0, z0, x1, y1, z1, visibleFromSky}; null means the whole chunk is new.
	 */
	private void schedule(int chunkX, int chunkZ, long delayMs, int @Nullable [] box) {
		// The chunks a Create Aeronautics ship keeps its blocks in aren't land: the ship is drawn where it flies.
		if (SubLevels.holds(this.level, chunkX, chunkZ)) {
			// A chunk of a ship arriving: the ship is read again with it.
			if (box == null) {
				SubLevels.edited(chunkX, chunkZ);
			}
			return;
		}
		long key = ChunkSnapshot.key(chunkX, chunkZ);
		long due = System.currentTimeMillis() + delayMs;
		Pending p = this.pending.get(key);
		if (p == null) {
			this.pending.put(key, new Pending(due, box == null ? null : box.clone()));
			return;
		}
		p.due = Math.min(p.due, due);
		if (p.box == null || box == null) {
			p.box = null;
		} else {
			for (int i = 0; i < 3; i++) {
				p.box[i] = Math.min(p.box[i], box[i]);
				p.box[i + 3] = Math.max(p.box[i + 3], box[i + 3]);
			}
			p.box[6] |= box[6];
		}
	}

	private static final class Pending {
		long due;
		int @Nullable [] box;

		Pending(long due, int @Nullable [] box) {
			this.due = due;
			this.box = box;
		}
	}

	private int ticks;

	/** Queues any loaded chunk the map hasn't seen, in case its load event was missed. */
	private void sweepLoadedChunks(Entity viewer) {
		int radius = mc().options.renderDistance().get() + 2;
		int pcx = viewer.blockPosition().getX() >> 4;
		int pcz = viewer.blockPosition().getZ() >> 4;
		for (int cx = pcx - radius; cx <= pcx + radius; cx++) {
			for (int cz = pcz - radius; cz <= pcz + radius; cz++) {
				if (this.map.worldChunk(cx, cz) == null && !this.pending.containsKey(ChunkSnapshot.key(cx, cz))
					&& this.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null) {
					this.schedule(cx, cz, 0, null);
				}
			}
		}
	}

	private void resnapshotLoaded() {
		Entity viewer = viewer();
		if (viewer == null) {
			return;
		}
		int radius = mc().options.renderDistance().get() + 2;
		int pcx = viewer.blockPosition().getX() >> 4;
		int pcz = viewer.blockPosition().getZ() >> 4;
		for (int cx = pcx - radius; cx <= pcx + radius; cx++) {
			for (int cz = pcz - radius; cz <= pcz + radius; cz++) {
				if (this.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null) {
					this.schedule(cx, cz, 0, null);
				}
			}
		}
	}

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	/**
	 * Starts or stops drawing from the save: filling the map in, with the setting, and redrawing what
	 * a map remembers, which every map needs, but only as far as it remembers without the setting.
	 */
	private void updateSavedChunks(Minecraft mc) {
		boolean fill = Settings.get().mapSavedChunks && this.mainMap;
		boolean singleplayer = mc.getSingleplayerServer() != null;
		if (this.relight == null) {
			this.relight = singleplayer && SavedChunkImport.needsRelight(this.map, this.level);
		}
		// Only for the relighting: done once it has gone through the save.
		if (this.relight && !fill && this.map.memory() == null && this.savedChunks != null && this.savedChunks.idle()) {
			this.relight = false;
		}
		// On a server with Diorama, the land it shares, which only fills in.
		boolean on = singleplayer ? fill || this.map.memory() != null || this.relight : fill && ShareClient.sharing();
		if (on && this.savedChunks == null) {
			this.savedChunks = singleplayer
				? SavedChunkImport.start(this.map, this.level, this.savedPortals::addAll)
				: SavedChunkImport.startShared(this.map, this.level, this.savedPortals::addAll);
			if (this.savedChunks == null) {
				return;
			}
		} else if (!on && this.savedChunks != null) {
			this.savedChunks.stop();
			this.savedChunks = null;
		}
		if (this.savedChunks != null) {
			this.savedChunks.onlyRemembered(!fill);
		}
	}

	/** Whether ground drawn before tiles kept their block light is waiting to be drawn again from the save; null before it's checked. */
	private @Nullable Boolean relight;

	/** What's filling the map in from the save, or null if nothing is. */
	public @Nullable SavedChunkImport savedChunks() {
		return this.savedChunks;
	}

	private void tickSession(Minecraft mc) {
		this.updateSavedChunks(mc);
		Entity viewer = viewer();
		if (viewer != null && this.ticks++ % 40 == 0) {
			this.sweepLoadedChunks(viewer);
			// One further than the sweep looks, so a chunk at the edge isn't packed and taken again.
			this.map.packFar(viewer.blockPosition().getX() >> 4, viewer.blockPosition().getZ() >> 4, mc.options.renderDistance().get() + 3);
		}
		if (this.ticks % 600 == 0) {
			this.map.saveSeen();
			if (this.seenBiomes != null) {
				this.seenBiomes.save();
			}
		}
		if (viewer != null) {
			this.lastPlayerChunkX = viewer.blockPosition().getX() >> 4;
			this.lastPlayerChunkZ = viewer.blockPosition().getZ() >> 4;
		}
		int playerChunkX = this.lastPlayerChunkX;
		int playerChunkZ = this.lastPlayerChunkZ;
		long now = System.currentTimeMillis();
		boolean fog = ServerRules.fogOfWar(this.level.dimension() == Level.NETHER, this.map.roofless());
		String dimension = this.level.dimension().identifier().toString();
		// Under fog of war only what the player has seen shows, and these aren't that.
		WaypointStore pins = fog ? null : WaypointStore.get();
		List<Portals.Spot> saved = new ArrayList<>();
		for (Portals.Spot spot; (spot = this.savedPortals.poll()) != null; ) {
			saved.add(spot);
		}
		if (pins != null) {
			Portals.add(saved, dimension, pins, this.map.roof());
			if (viewer != null && this.ticks % 20 == 0) {
				BlockPos at = viewer.blockPosition();
				Portals.playerAt(at.getX(), at.getY(), at.getZ(), dimension, pins, this.map.world());
			}
		}
		int budget = SNAPSHOTS_PER_TICK;
		long snapshotDeadline = System.nanoTime() + MAX_SNAPSHOT_NANOS_PER_TICK;
		Iterator<Map.Entry<Long, Pending>> it = this.pending.entrySet().iterator();
		while (it.hasNext() && budget > 0 && System.nanoTime() < snapshotDeadline) {
			Map.Entry<Long, Pending> entry = it.next();
			Pending p = entry.getValue();
			if (p.due > now) {
				continue;
			}
			it.remove();
			long key = entry.getKey();
			int cx = (int) (key >> 32);
			int cz = (int) key;
			// Through Object: where getChunk already returns a LevelChunk, Java 17 (the 1.20.1 jar's)
			// refuses an instanceof pattern that can't fail.
			Object loaded = this.level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
			if (loaded instanceof LevelChunk chunk) {
				boolean known = this.map.worldChunk(cx, cz) != null;
				ChunkSnapshot snapshot = ChunkSnapshot.take(chunk, this.level);
				this.map.put(snapshot, known ? p.box : null, playerChunkX, playerChunkZ);
				if (this.seenBiomes != null) {
					this.seenBiomes.record(chunk);
				}
				if (pins != null) {
					Portals.chunkSeen(snapshot, dimension, pins, this.map.world());
				}
				budget--;
			}
		}
		if (Diorama.DEBUG && fog != this.map.fogOfWar()) {
			Diorama.LOGGER.info("Fog of war {}; underground={}", fog, this.underground);
		}
		this.map.setFogOfWar(fog);
		Settings settings = Settings.get();
		this.map.setDepthCaves(settings.legibleCaves);
		boolean spawnSpots = settings.spawnSpots != Settings.SpawnSpots.OFF;
		boolean overlays = settings.chunkGrid || settings.slimeChunks || spawnSpots;
		this.map.setOverlays(overlays ? new Overlays(this.slimeSeed(), spawnSpots) : null);
		this.map.update();
		this.crafts.tick(viewer, this.ticks);
		if (viewer != null) {
			this.updateUnderground(viewer);
			if (!this.underground) {
				this.caveLayer = TileKey.SURFACE;
				this.dropSight();
			} else {
				this.updateCaveLayer(viewer);
				this.updateSight(viewer);
			}
		}
	}

	private @Nullable BlockPos lastSightOrigin;
	private int sightCooldown;
	private @Nullable CaveSight sight;

	/**
	 * Marks the blocks the player can see (see {@link CaveSight}) when their eyes move to a new block.
	 * A spread that takes longer than its time a tick carries on the next tick, and a new one waits
	 * for it.
	 */
	private void updateSight(Entity viewer) {
		long deadline = System.nanoTime() + CaveSight.BUDGET_NS;
		CaveSight sight = this.sight;
		if (sight != null && sight.running()) {
			this.continueSight(sight, deadline);
			return;
		}
		BlockLooks looks = BlockLooks.get();
		BlockPos eye = BlockPos.containing(viewer.getEyePosition());
		if (looks == null || eye.equals(this.lastSightOrigin) && this.sightCooldown-- > 0) {
			return;
		}
		this.lastSightOrigin = eye;
		this.sightCooldown = 40;
		if (sight == null) {
			sight = this.sight = new CaveSight(this.level);
		}
		sight.start(looks, viewer.getEyePosition(), this.map.seen());
		this.continueSight(sight, deadline);
	}

	private void continueSight(CaveSight sight, long deadline) {
		if (!sight.run(deadline)) {
			return;
		}
		if (sight.interrupted()) {
			// Its chunks went, a block it read as open closed, or block looks were reloaded: look again
			// from where the player is now.
			this.lastSightOrigin = null;
		}
		this.revealed(sight);
	}

	/** Stops a spread under way: back underground, sight starts again from where the player is then. */
	private void dropSight() {
		CaveSight sight = this.sight;
		if (sight != null && sight.running()) {
			sight.stop();
			this.lastSightOrigin = null;
			this.revealed(sight);
		}
	}

	/** Has the cave slices redrawn around what the spread newly saw. */
	private void revealed(CaveSight sight) {
		int[] box = sight.box();
		if (Diorama.DEBUG) {
			Diorama.LOGGER.info("Sight from {}: visited {}, newly seen box {}", this.lastSightOrigin, sight.visited(), java.util.Arrays.toString(box));
		}
		if (box[0] != Integer.MAX_VALUE) {
			this.map.revealed(box[0], box[1], box[2], box[3], box[4], box[5]);
		}
	}

	private static final Direction[] DIRECTIONS = Direction.values();

	private void updateUnderground(Entity viewer) {
		if (this.level.dimensionType().hasCeiling()) {
			this.underground = true;
			return;
		}
		BlockPos eye = BlockPos.containing(viewer.getEyePosition());
		int sky = this.level.getBrightness(LightLayer.SKY, eye);
		boolean covered = !this.level.canSeeSky(eye);
		// Separate thresholds so walking along a cave mouth doesn't flip the map back and forth.
		if (this.underground) {
			this.underground = covered && sky < 10;
		} else {
			this.underground = covered && sky < 5;
		}
	}

	/** Surface biomes of the land seen on a server; null in singleplayer. */
	public @Nullable SeenBiomes seenBiomes() {
		return this.seenBiomes;
	}

	public MapLevel map() {
		return this.map;
	}

	public Crafts crafts() {
		return this.crafts;
	}

	public Lights lights() {
		return this.lights;
	}

	public boolean isUnderground() {
		return this.underground;
	}

	/** The cave slice for a player standing at {@code feetY}: 2 to 5 blocks above their head, so ground a step or two up still shows. */
	public static int caveLayerFor(double feetY) {
		return Math.floorDiv(Mth.floor(feetY) + 7, 4) * 4;
	}

	/** The layer the minimap should show right now. */
	public int autoLayer(Entity viewer) {
		if (!this.underground) {
			return TileKey.SURFACE;
		}
		// A roof overhead isn't the same as being in a cave. Unless the player asks for caves
		// anyway, keep the surface view until there's real rock above them.
		if (Settings.get().preferSurface && this.depthToSky(BlockPos.containing(viewer.getEyePosition())) < MIN_CAVE_DEPTH) {
			return TileKey.SURFACE;
		}
		return this.caveLayer(viewer);
	}

	/** The cave slice for where the viewer is, as the minimap shows it underground. */
	public int caveLayer(Entity viewer) {
		return this.caveLayer == TileKey.SURFACE ? caveLayerFor(viewer.getY()) : this.caveLayer;
	}

	/** Follows the player down at once, but up only once the cut comes within a block of their head, so a jump doesn't swap the slice. */
	private void updateCaveLayer(Entity viewer) {
		int wanted = caveLayerFor(viewer.getY());
		if (this.caveLayer == TileKey.SURFACE || wanted < this.caveLayer || this.caveLayer <= Mth.floor(viewer.getY()) + 2) {
			this.caveLayer = wanted;
		}
	}

	/** Blocks between the eye and the first place open to the sky, or more than {@link #MAX_SKY_DEPTH}. */
	private int depthToSky(BlockPos eye) {
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int top = Math.min(this.level.getMaxY(), eye.getY() + MAX_SKY_DEPTH);
		for (int y = eye.getY(); y <= top; y++) {
			if (this.level.getBrightness(LightLayer.SKY, pos.set(eye.getX(), y, eye.getZ())) >= 15) {
				return y - eye.getY();
			}
		}
		return MAX_SKY_DEPTH + 1;
	}
}
