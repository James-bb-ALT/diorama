package dev.diorama.bake;

import dev.diorama.Projection;
import dev.diorama.data.ChunkSnapshot;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

/**
 * How tall the sky view takes a chunk it has no data for to be: as tall as the land its rays meet
 * next, the first chunk north of it that the map has. Rays only move north as they come down, so
 * that's the ground they reach after it.
 *
 * <p>Rays start above the tallest block around a tile, and the map tilts, so the higher that is
 * the further south they start. Before, a chunk without data was taken to be that tall, so a
 * single tall build a few chunks south of the player started the rays of the ground under them in
 * chunks the server never sent, and that ground stayed under the clouds while the player stood on
 * it (#509). A chunk that arrives later re-bakes everything its blocks can hide, so a tall build
 * found in one puts its shadow on the map then.
 *
 * <p>One per bake or pick, on its thread.
 */
final class MissingChunks {
	private static final int NOT_LOOKED = Integer.MIN_VALUE;

	private final ChunkSource source;
	/** How many chunks north a ray can travel through the whole height of the world. */
	private final int reach;
	private final Long2IntOpenHashMap tops = new Long2IntOpenHashMap();

	MissingChunks(ChunkSource source) {
		this.source = source;
		this.reach = (int) Math.ceil(Math.max(0, source.maxY() - source.minY()) * Projection.cos() / Projection.sin() / 16) + 1;
		this.tops.defaultReturnValue(NOT_LOOKED);
	}

	/** Whether a ray in block {@code (x, y, z)} of a chunk the map has no data for goes on through it. */
	boolean passes(int x, int y, int z) {
		int chunkX = x >> 4;
		int chunkZ = z >> 4;
		long key = ChunkSnapshot.key(chunkX, chunkZ);
		int top = this.tops.get(key);
		if (top == NOT_LOOKED) {
			top = this.landNorth(chunkX, chunkZ);
			this.tops.put(key, top);
		}
		return y >= top;
	}

	/** One above the tallest block of the first chunk north of this one the map has; none passes if there's none in reach. */
	private int landNorth(int chunkX, int chunkZ) {
		for (int step = 1; step <= this.reach; step++) {
			ChunkSnapshot chunk = this.source.chunk(chunkX, chunkZ - step);
			if (chunk != null) {
				return chunk.maxY == Integer.MIN_VALUE ? this.source.minY() : chunk.maxY + 1;
			}
		}
		return Integer.MAX_VALUE;
	}
}
