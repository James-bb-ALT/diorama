package dev.diorama;

import dev.diorama.bake.BlockLooks;
import dev.diorama.data.SeenBlocks;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Marks the blocks the player can see. Spreads from their eyes through open space within
 * {@link #RADIUS}, but only into blocks a straight line from the eyes reaches without passing
 * through a solid block. Solid blocks on that line count as seen; the spread stops there. So
 * neither a cave behind a wall nor a room around a bend gets revealed.
 *
 * <p>Every block this touches lies in the cube {@link #RADIUS} around the eye block, and a single
 * spread asks about each one many times (once per line through it). So each block is read from
 * the world once, the first time it's needed, and kept in a flat array for the rest of the spread.
 *
 * <p>In open space a spread checks a line to tens of thousands of blocks, a few milliseconds of
 * work, and a player flying through caves or the Nether starts one every tick. So a spread runs
 * for at most {@link #BUDGET_NS} a tick and carries on from where it stopped the next tick. It
 * stops early if a chunk under it unloads or is replaced, as after a teleport: the game reads an
 * unloaded block as air, so carrying on would see through walls that were there. It also stops
 * if a block it read as open turns solid: every line it finds clear then runs only through
 * blocks open as it finds it, so a door closing on one side of a room while a wall opens on the
 * other can't show the room through both. Blocks turning open need nothing: one it read as solid
 * keeps hiding what's behind it until the next spread.
 */
final class CaveSight {
	static final int RADIUS = 24;
	static final int MAX_BLOCKS = 60_000;
	/** How long one tick spends on a spread; one that needs longer carries on the next tick. */
	static final long BUDGET_NS = 500_000;
	private static final int SIZE = 2 * RADIUS + 1;
	/** Sections along one side of the cube: its 49 blocks start anywhere in a section, so up to 4. */
	private static final int SECTIONS = 4;
	private static final Direction[] DIRECTIONS = Direction.values();
	/** A section looked up in {@link SeenBlocks} with none of its blocks seen yet. */
	private static final long[] NONE_SEEN = new long[0];

	/** A cell's low two bits: not read yet, open, or solid. */
	private static final byte UNKNOWN = 0;
	private static final byte OPEN = 1;
	private static final byte SOLID = 2;
	private static final byte KIND = 3;
	private static final byte VISITED = 4;

	private final ClientLevel level;
	private final byte[] cells = new byte[SIZE * SIZE * SIZE];
	/** Each block joins the queue at most once, and the spread stops a few joins past the cap. */
	private final int[] queue = new int[MAX_BLOCKS + DIRECTIONS.length];
	/** The seen bits of the sections the cube covers, as far as they've been looked up. */
	private final long[][] seenBits = new long[SECTIONS * SECTIONS * SECTIONS][];
	/** The chunks under the cube when the spread started, null where none was loaded. */
	private final @Nullable Object[] chunks = new Object[SECTIONS * SECTIONS];
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private @Nullable BlockLooks looks;
	private @Nullable SeenBlocks seen;
	/** The block state read last and whether it's solid: most reads are the same air or stone again. */
	private @Nullable BlockState lastState;
	private byte lastKind;
	private double eyesX;
	private double eyesY;
	private double eyesZ;
	private int eyeX;
	private int eyeY;
	private int eyeZ;
	/** The section holding the cube's lowest corner. */
	private int sectionX;
	private int sectionY;
	private int sectionZ;
	private int minY;
	private int maxY;
	private int head;
	private int tail;
	private int visited;
	private boolean running;
	private boolean interrupted;
	/** A block the spread read as open has turned solid, or a chunk under it was sent again. */
	private boolean changed;
	private final int[] box = new int[6];

	CaveSight(ClientLevel level) {
		this.level = level;
	}

	/** How many blocks the last spread looked at. */
	int visited() {
		return this.visited;
	}

	/** Whether a spread has started and not finished. */
	boolean running() {
		return this.running;
	}

	/** Whether the last spread stopped before it was done; {@link #box} has what it saw by then. */
	boolean interrupted() {
		return this.interrupted;
	}

	/** Drops the spread under way, if any. What it saw so far stays seen, and in {@link #box}. */
	void stop() {
		this.running = false;
		this.looks = null;
		this.seen = null;
		this.lastState = null;
	}

	/**
	 * Starts marking what's visible from {@code eyes} in {@code seen}, dropping a spread still under
	 * way. {@link #run} does the work.
	 */
	void start(BlockLooks looks, Vec3 eyes, SeenBlocks seen) {
		this.looks = looks;
		this.seen = seen;
		this.lastState = null;
		this.eyesX = eyes.x;
		this.eyesY = eyes.y;
		this.eyesZ = eyes.z;
		this.eyeX = Mth.floor(eyes.x);
		this.eyeY = Mth.floor(eyes.y);
		this.eyeZ = Mth.floor(eyes.z);
		this.sectionX = this.eyeX - RADIUS >> 4;
		this.sectionY = this.eyeY - RADIUS >> 4;
		this.sectionZ = this.eyeZ - RADIUS >> 4;
		this.minY = this.level.getMinY();
		this.maxY = this.level.getMaxY();
		Arrays.fill(this.cells, (byte) 0);
		Arrays.fill(this.seenBits, null);
		this.box[0] = this.box[1] = this.box[2] = Integer.MAX_VALUE;
		this.box[3] = this.box[4] = this.box[5] = Integer.MIN_VALUE;
		this.head = 0;
		this.tail = 0;
		int start = index(0, 0, 0);
		this.queue[this.tail++] = start;
		this.cells[start] |= VISITED;
		this.visited = 1;
		for (int i = 0; i < this.chunks.length; i++) {
			this.chunks[i] = this.chunk(i);
		}
		this.running = true;
		this.interrupted = false;
		this.changed = false;
	}

	/** A block changed in the world. Client thread. */
	void blockChanged(BlockPos at, BlockState state) {
		if (!this.running) {
			return;
		}
		int dx = at.getX() - this.eyeX;
		int dy = at.getY() - this.eyeY;
		int dz = at.getZ() - this.eyeZ;
		if (Math.abs(dx) > RADIUS || Math.abs(dy) > RADIUS || Math.abs(dz) > RADIUS) {
			return;
		}
		if ((this.cells[index(dx, dy, dz)] & KIND) == OPEN && this.kind(state) == SOLID) {
			this.changed = true;
		}
	}

	/**
	 * The server sent {@code chunk}. One the spread already had got new blocks in place, any of which
	 * may have closed. One where there was none is let be, as {@link #stillValid} says, and from now
	 * on counts as one it had.
	 */
	void chunkLoaded(int chunkX, int chunkZ, Object chunk) {
		int dx = chunkX - this.sectionX;
		int dz = chunkZ - this.sectionZ;
		if (!this.running || dx < 0 || dx >= SECTIONS || dz < 0 || dz >= SECTIONS) {
			return;
		}
		int i = dz * SECTIONS + dx;
		if (this.chunks[i] == null) {
			this.chunks[i] = chunk;
		} else {
			this.changed = true;
		}
	}

	/** The chunk now at the cube's column {@code i}, null if none is loaded. */
	private @Nullable Object chunk(int i) {
		return this.level.getChunkSource().getChunk(this.sectionX + i % SECTIONS, this.sectionZ + i / SECTIONS, ChunkStatus.FULL, false);
	}

	/** Whether nothing the spread read has closed or gone since it started, and block looks weren't reloaded. */
	private boolean stillValid() {
		if (this.changed || BlockLooks.get() != this.looks) {
			return false;
		}
		// A chunk that loads where there was none is let be: until then its blocks read as air, as a
		// spread done at once before it loaded would have read them.
		for (int i = 0; i < this.chunks.length; i++) {
			if (this.chunks[i] != null && this.chunk(i) != this.chunks[i]) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Carries the spread on until it's done or {@code deadline} ({@link System#nanoTime}) has
	 * passed. True once it's done: {@link #box} then holds what it newly saw.
	 */
	boolean run(long deadline) {
		if (!this.running) {
			return true;
		}
		if (!this.stillValid()) {
			this.stop();
			this.interrupted = true;
			return true;
		}
		SeenBlocks seen = this.seen;
		int r2 = RADIUS * RADIUS;
		int steps = 0;
		while (this.head < this.tail && this.visited < MAX_BLOCKS) {
			if ((++steps & 15) == 0 && System.nanoTime() - deadline > 0) {
				return false;
			}
			int cell = this.queue[this.head++];
			int x = this.eyeX + cell % SIZE - RADIUS;
			int z = this.eyeZ + cell / SIZE % SIZE - RADIUS;
			int y = this.eyeY + cell / (SIZE * SIZE) - RADIUS;
			this.reveal(seen, x, y, z);
			for (Direction d : DIRECTIONS) {
				int nx = x + d.getStepX();
				int ny = y + d.getStepY();
				int nz = z + d.getStepZ();
				int dx = nx - this.eyeX;
				int dy = ny - this.eyeY;
				int dz = nz - this.eyeZ;
				if (dx * dx + dy * dy + dz * dz > r2 || ny < this.minY || ny > this.maxY) {
					continue;
				}
				int next = index(dx, dy, dz);
				if ((this.cells[next] & VISITED) != 0) {
					continue;
				}
				this.cells[next] |= VISITED;
				this.visited++;
				boolean solid = this.solid(next, nx, ny, nz);
				// A solid block only counts as seen, so one seen before needs no line to it.
				if (solid && this.alreadySeen(nx, ny, nz)) {
					continue;
				}
				if (!this.inSight(nx, ny, nz)) {
					continue;
				}
				if (solid) {
					this.reveal(seen, nx, ny, nz);
				} else {
					this.queue[this.tail++] = next;
				}
			}
		}
		this.stop();
		return true;
	}

	/**
	 * The box around the blocks the last spread has seen that weren't seen before, so far if it's
	 * still under way, as {x0, y0, z0, x1, y1, z1}; x0 is {@code Integer.MAX_VALUE} if none.
	 */
	int[] box() {
		return this.box;
	}

	private static int index(int dx, int dy, int dz) {
		return ((dy + RADIUS) * SIZE + dz + RADIUS) * SIZE + dx + RADIUS;
	}

	/**
	 * True if the line from the eyes to the block's centre passes only through open blocks.
	 *
	 * <p>The walk steps one block at a time and only ever towards the target along each axis, so it
	 * reaches the target in exactly as many steps along each axis as the target is away. A step
	 * past that on any axis means the line has gone by the target and never comes back to it, and
	 * until then every block it passes lies between the eye and the target: inside the cube.
	 */
	private boolean inSight(int tx, int ty, int tz) {
		double dx = tx + 0.5 - this.eyesX;
		double dy = ty + 0.5 - this.eyesY;
		double dz = tz + 0.5 - this.eyesZ;
		int x = this.eyeX;
		int y = this.eyeY;
		int z = this.eyeZ;
		int leftX = Math.abs(tx - x);
		int leftY = Math.abs(ty - y);
		int leftZ = Math.abs(tz - z);
		int stepX = dx > 0 ? 1 : -1;
		int stepY = dy > 0 ? 1 : -1;
		int stepZ = dz > 0 ? 1 : -1;
		double deltaX = dx == 0 ? Double.MAX_VALUE : Math.abs(1 / dx);
		double deltaY = dy == 0 ? Double.MAX_VALUE : Math.abs(1 / dy);
		double deltaZ = dz == 0 ? Double.MAX_VALUE : Math.abs(1 / dz);
		double maxX = dx == 0 ? Double.MAX_VALUE : (dx > 0 ? x + 1 - this.eyesX : this.eyesX - x) * deltaX;
		double maxY = dy == 0 ? Double.MAX_VALUE : (dy > 0 ? y + 1 - this.eyesY : this.eyesY - y) * deltaY;
		double maxZ = dz == 0 ? Double.MAX_VALUE : (dz > 0 ? z + 1 - this.eyesZ : this.eyesZ - z) * deltaZ;
		// The array cell under (x, y, z), moved along with it.
		int cell = index(0, 0, 0);
		int target = index(tx - x, ty - y, tz - z);
		int strideY = stepY * SIZE * SIZE;
		int strideZ = stepZ * SIZE;
		while (true) {
			if (maxX < maxY && maxX < maxZ) {
				if (leftX-- == 0) {
					return false;
				}
				x += stepX;
				cell += stepX;
				maxX += deltaX;
			} else if (maxY < maxZ) {
				if (leftY-- == 0) {
					return false;
				}
				y += stepY;
				cell += strideY;
				maxY += deltaY;
			} else {
				if (leftZ-- == 0) {
					return false;
				}
				z += stepZ;
				cell += strideZ;
				maxZ += deltaZ;
			}
			if (cell == target) {
				return true;
			}
			if (this.solid(cell, x, y, z)) {
				return false;
			}
		}
	}

	/** Whether the block in {@code cell} at x, y, z is solid, reading it from the world the first time. */
	private boolean solid(int cell, int x, int y, int z) {
		int kind = this.cells[cell] & KIND;
		if (kind == UNKNOWN) {
			kind = this.read(x, y, z);
			this.cells[cell] |= (byte) kind;
		}
		return kind == SOLID;
	}

	private byte read(int x, int y, int z) {
		return this.kind(this.level.getBlockState(this.pos.set(x, y, z)));
	}

	private byte kind(BlockState state) {
		if (state == this.lastState) {
			return this.lastKind;
		}
		BlockLooks looks = this.looks;
		int id = looks.lookId(state);
		byte kind = id < looks.kind.length && looks.kind[id] == BlockLooks.SOLID ? SOLID : OPEN;
		this.lastState = state;
		this.lastKind = kind;
		return kind;
	}

	/** The seen bits of the section holding x, y, z, or {@link #NONE_SEEN}; made if {@code make}. */
	private long[] seenBits(int x, int y, int z, boolean make) {
		int sx = x >> 4;
		int sy = y >> 4;
		int sz = z >> 4;
		int i = ((sy - this.sectionY) * SECTIONS + sz - this.sectionZ) * SECTIONS + sx - this.sectionX;
		long[] bits = this.seenBits[i];
		if (bits == null || make && bits == NONE_SEEN) {
			long key = SectionPos.asLong(sx, sy, sz);
			bits = make ? this.seen.sectionToMark(key) : this.seen.section(key);
			if (bits == null) {
				bits = NONE_SEEN;
			}
			this.seenBits[i] = bits;
		}
		return bits;
	}

	private boolean alreadySeen(int x, int y, int z) {
		long[] bits = this.seenBits(x, y, z, false);
		return bits != NONE_SEEN && SeenBlocks.isSeen(bits, x, y, z);
	}

	private void reveal(SeenBlocks seen, int x, int y, int z) {
		if (seen.markSeen(this.seenBits(x, y, z, true), x, y, z)) {
			int[] box = this.box;
			box[0] = Math.min(box[0], x);
			box[1] = Math.min(box[1], y);
			box[2] = Math.min(box[2], z);
			box[3] = Math.max(box[3], x);
			box[4] = Math.max(box[4], y);
			box[5] = Math.max(box[5], z);
		}
	}
}
