package dev.diorama.bake;

import dev.diorama.Projection;
import dev.diorama.data.ChunkSnapshot;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

/**
 * How tall the sky view takes a chunk it has no data for to be, along one block column: as tall as
 * the land beside it that its rays meet next, the edge of the first chunk north of it that the map
 * has. Rays only move north as they come down and never change column, so that's the ground they
 * reach after it.
 *
 * <p>Rays start above the tallest block around a tile, and the map tilts, so the higher that is
 * the further south they start. Before, a chunk without data was taken to be that tall, so a
 * single tall build a few chunks south of the player started the rays of the ground under them in
 * chunks the server never sent, and that ground stayed under the clouds while the player stood on
 * it (#509). A build in the chunk beside a missing one doesn't count unless it stands on the edge
 * they share. A chunk that arrives later re-bakes everything its blocks can hide, and where the
 * saved tile remembers a ray landing in a missing chunk, that wins over this guess
 * ({@link TileSpots#landedWhenSaved}).
 *
 * <p>One per bake or pick, on its thread.
 */
final class MissingChunks {
	private static final int NOT_LOOKED = Integer.MIN_VALUE;

	private final ChunkSource source;
	/** How many chunks north a ray can travel through the whole height of the world. */
	private final int reach;
	/** By block column and chunk row. */
	private final Long2IntOpenHashMap tops = new Long2IntOpenHashMap();

	MissingChunks(ChunkSource source) {
		this.source = source;
		this.reach = (int) Math.ceil(Math.max(0, source.maxY() - source.minY()) * Projection.cos() / Projection.sin() / 16) + 1;
		this.tops.defaultReturnValue(NOT_LOOKED);
	}

	/** Whether a ray in block {@code (x, y, z)} of a chunk the map has no data for goes on through it. */
	boolean passes(int x, int y, int z) {
		int chunkZ = z >> 4;
		long key = ((long) x << 32) | (chunkZ & 0xFFFFFFFFL);
		int top = this.tops.get(key);
		if (top == NOT_LOOKED) {
			top = this.landNorth(x, chunkZ);
			this.tops.put(key, top);
		}
		return y >= top;
	}

	/**
	 * One above the top of column {@code x} on the south edge of the first chunk north of this one
	 * the map has; none passes if there's none in reach.
	 */
	private int landNorth(int x, int chunkZ) {
		for (int step = 1; step <= this.reach; step++) {
			ChunkSnapshot chunk = this.source.chunk(x >> 4, chunkZ - step);
			if (chunk != null) {
				return chunk.maxY == Integer.MIN_VALUE ? this.source.minY() : chunk.surface(x, 15) + 1;
			}
		}
		return Integer.MAX_VALUE;
	}
}
