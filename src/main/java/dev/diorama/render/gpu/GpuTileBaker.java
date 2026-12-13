package dev.diorama.render.gpu;

import dev.diorama.Diorama;
import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.bake.GpuMesher;
import dev.diorama.bake.TileBaker;
import dev.diorama.render.SavedChunkImport;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Draws map tiles on the GPU from {@link GpuMesher} meshes instead of tracing them;
 * {@link GpuBakeCheck} says when.
 *
 * <p>A bake is a few passes on the render thread:
 * <ol>
 *   <li>sky occlusion at every face corner, into a texture: the tracer's rays against the solid
 *   blocks around the tile, which the mesher packs;</li>
 *   <li>a shadow map from the sun;</li>
 *   <li>the solid faces into a colour and depth target twice the tile's size, so each pixel gets
 *   four samples like the tracer's, with a second target for overlay bits and what the
 *   composite needs to know about each sample's surface;</li>
 *   <li>plants and glass added up near to far into their own target;</li>
 *   <li>the water's surface into its own target;</li>
 *   <li>a composite that tints by the plants and glass, mixes water by depth, averages the
 *   samples, draws outlines and grades the colour into the tile's pixels.</li>
 * </ol>
 * Those are copied back to the CPU, which takes a frame or two, and handed to the caller as the
 * same ABGR ints a traced bake makes, with the overlay bits when asked for. This class holds what
 * every Minecraft version shares: the queue, the frame budget and the packing; a
 * {@link BakeBackend} does the drawing.
 */
public final class GpuTileBaker {
	/**
	 * The share of frame time bakes may take, on the render thread and on the GPU each. Bakes are
	 * paid for out of a budget that grows by this share of every frame's length, at what bakes
	 * have been measured to cost, so a backlog spreads over frames instead of landing on a few.
	 */
	private static final double SHARE = Math.max(0.01, Math.min(1, Double.parseDouble(System.getProperty("diorama.gpuBakeShare", "0.1"))));
	/**
	 * The same for background tiles, which nobody is waiting for: they only draw with no other tile
	 * queued, out of a smaller budget of their own, so a long fill doesn't weigh on the game. With
	 * the game paused or the map open they get {@link #SHARE}.
	 */
	private static final double BACKGROUND_SHARE = Math.max(0.001, Math.min(1, Double.parseDouble(System.getProperty("diorama.gpuBackgroundShare", "0.03"))));
	/** About what the tracer takes over a tile. */
	private static final double TRACE_NANOS = 1e9;
	/** The tile plus a pixel all round, which outlines compare against, at two samples each way. */
	static final int SCENE = (Projection.TILE_PIXELS + 2) * 2;
	static final int SHADOW_SIZE = 2048;
	/** The sky texture holds a slot per unique block corner; see {@code bake.vsh}. */
	static final int SKY_WIDTH = 2048;
	static final int SKY_HEIGHT = 512;
	/** The voxel texture holds the mesher's packed solid bits, a word per texel. */
	static final int VOXEL_WIDTH = 4096;
	static final int VOXEL_HEIGHT = 512;
	/** A face: cell and face (4 shorts), colour, occlusion, light (4 bytes each), sky corners (2 uints), box + sky high bits (2 ints), packed RGB888 haze (3 uints). */
	static final int FACE_BYTES = 48;
	/** A shadow caster: cell and face (4 shorts), box (2 ints). */
	static final int CASTER_BYTES = 16;
	/** A deduplicated sky corner: local x, y, z and pad (4 shorts). */
	static final int SKY_CORNER_BYTES = 8;
	/** The uniform block, {@code include/bake.glsl}: eleven vec4s, four jitters, the mode, two ivec4s, 13 sky rays, two vec4s for under a roof. */
	static final int UBO_SIZE = (11 + 4 + 1 + 2 + 13 + 2) * 16;

	/**
	 * A drawn tile whose pixels haven't come back after this long and this many frames isn't
	 * coming: the driver has stopped answering. Frames too, as pixels arrive between frames and a
	 * game busy loading a world doesn't draw any.
	 */
	private static final long STUCK_NANOS = 20_000_000_000L;
	private static final int STUCK_FRAMES = 240;

	/** Set when GPU baking is first wanted: until then frames don't touch the GPU code at all. */
	private static volatile boolean used;
	/** The GPU code failed outside any one tile: frames leave it alone from then on. */
	private static volatile boolean dead;
	private static volatile @Nullable String device;

	/** Made on the first frame after a tile is queued, so a session without GPU baking never sets one up. */
	private static final class Backend {
		//? if >=26.4 {
		// From 26.4 Minecraft's copy of the OpenGL state belongs to its device, out of reach, so
		// there's no raw OpenGL bake (build.unobfuscated.gradle.kts leaves it out).
		static final BakeBackend INSTANCE = new BlazeBakeBackend();
		//?} else if >=26.2 {
		/*// Raw OpenGL can be picked here too, on the OpenGL backend, to try it where the game is quick to run.
		static final BakeBackend INSTANCE = "gl".equals(System.getProperty("diorama.gpuBakeBackend", System.getenv("DIORAMA_GPU_BAKE_BACKEND")))
			? new GlBakeBackend()
			: new BlazeBakeBackend();
		*///?} else {
		/*static final BakeBackend INSTANCE = new GlBakeBackend();
		*///?}
	}

	private static final ConcurrentLinkedQueue<Job> QUEUE = new ConcurrentLinkedQueue<>();
	private static final ConcurrentLinkedQueue<Job> BACKGROUND = new ConcurrentLinkedQueue<>();
	/** Jobs drawn and waiting for their pixels to come back. */
	private static final java.util.Set<Job> PENDING = java.util.concurrent.ConcurrentHashMap.newKeySet();
	// The bake budget, in nanoseconds of frame time, and the measured cost of a bake.
	private static long lastFrame;
	private static double budget;
	private static double backgroundBudget;
	private static long frames;
	private static volatile double renderCost = 1e6;
	private static volatile double gpuCost = 1e6;

	private GpuTileBaker() {
	}

	/** What a bake cost, for the experiment's numbers. Times are nanoseconds, -1 where not known. */
	public record Timing(long meshNanos, long packNanos, long recordNanos, long gpuNanos, long latencyNanos, int faces, int casters, int bytes) {
		/** How long the bake held up a frame, at the dearer of the render thread and the GPU. */
		public long frameNanos() {
			return Math.max(this.recordNanos, this.gpuNanos);
		}
	}

	/**
	 * {@code info} holds the {@code Overlays} bits per pixel when the mesh asked for them, and
	 * {@code blockLight} the {@code BlockLight} of a sky view tile. Null pixels mean the GPU didn't draw it: it couldn't, or, when {@code declined}, it never tried,
	 * because the world was closing or the tile has more faces than its textures hold.
	 */
	public record Result(int @Nullable [] pixels, byte @Nullable [] info, byte @Nullable [] blockLight, Timing timing, boolean declined, MapStyle look) {
	}

	/**
	 * Packs a mesh for the GPU and queues it; any thread. {@code done} gets the pixels on the
	 * render thread, or null pixels if the GPU couldn't draw it.
	 */
	public static void submit(GpuMesher.Mesh mesh, Consumer<Result> done) {
		Job job = new Job(mesh, done);
		if (dead) {
			job.fail();
			return;
		}
		QUEUE.add(job);
		used = true;
		// Frames may have stopped while it went in, and they won't see it now.
		if (dead && QUEUE.remove(job)) {
			job.fail();
		}
	}

	/** Every other byte of {@code both}, from {@code first}: one channel of a two-channel readback. */
	static byte[] channel(byte[] both, int first) {
		byte[] out = new byte[both.length / 2];
		for (int i = 0; i < out.length; i++) {
			out[i] = both[2 * i + first];
		}
		return out;
	}

	/** Lets frames start on the GPU code, for {@link GpuBakeCheck#open}. */
	static void use() {
		used = true;
	}

	/** After a failure, for {@link GpuBakeCheck#retry}. */
	static void retry() {
		dead = false;
	}

	/**
	 * The same for a tile nobody is waiting for; see {@link #BACKGROUND_SHARE}. The returned task
	 * takes it back if it hasn't been drawn yet, handing the caller a null result.
	 */
	public static Runnable submitBackground(GpuMesher.Mesh mesh, Consumer<Result> done) {
		Job job = new Job(mesh, done);
		if (dead) {
			job.fail();
			return () -> {
			};
		}
		BACKGROUND.add(job);
		used = true;
		// Frames may have stopped while it went in, and they won't see it now.
		if (dead && BACKGROUND.remove(job)) {
			job.fail();
		}
		return () -> {
			if (BACKGROUND.remove(job)) {
				job.cancel();
			}
		};
	}

	/**
	 * Whether this GPU's background budget gets through a tile about as soon as the tracer would.
	 * On a slow GPU it doesn't: a tile that costs the frames too much takes its budget many seconds
	 * to save up.
	 */
	public static boolean keepsUpInBackground() {
		return cost() / BACKGROUND_SHARE < TRACE_NANOS;
	}

	/**
	 * Fails every job not finished yet, queued or drawn, so their callers fall back at once. For
	 * waits on the render thread, which the GPU's results need to arrive. A result that still
	 * arrives later is dropped.
	 */
	public static void cancelAll() {
		Job job;
		while ((job = QUEUE.poll()) != null) {
			job.cancel();
		}
		while ((job = BACKGROUND.poll()) != null) {
			job.cancel();
		}
		for (Job pending : PENDING) {
			pending.cancel();
		}
	}

	/** The graphics card and driver the bakes run on, for the log. */
	public static String device() {
		String name = device;
		return name == null ? "a GPU not set up yet" : name;
	}

	/**
	 * Draws queued tiles. Call on the render thread at the start of a frame, outside any pass.
	 * Returns whether it drew one, which is most of a frame's share of map work.
	 */
	public static boolean frame() {
		if (!used || dead) {
			return false;
		}
		try {
			if (!GpuBakeCheck.opened()) {
				device = Backend.INSTANCE.device();
				GpuBakeCheck.open(device);
				if (GpuBakeCheck.failed()) {
					cancelAll();
					return false;
				}
			}
			Backend.INSTANCE.poll();
			long now = System.nanoTime();
			frames++;
			for (Job job : PENDING) {
				if (now - job.drawn > STUCK_NANOS && frames - job.drawnFrame > STUCK_FRAMES) {
					throw new IllegalStateException("the pixels of " + job.mesh.key + " never came back");
				}
			}
			return drawQueued(now);
		} catch (Throwable t) {
			// Nothing here may reach the frame: it would take the game down with it.
			Diorama.LOGGER.error("GPU baking stopped", t);
			dead = true;
			GpuBakeCheck.broken(String.valueOf(t));
			failAll();
			return false;
		}
	}

	/** Gives every job back to be traced. */
	private static void failAll() {
		Job job;
		while ((job = QUEUE.poll()) != null) {
			job.fail();
		}
		while ((job = BACKGROUND.poll()) != null) {
			job.fail();
		}
		for (Job pending : PENDING) {
			pending.fail();
		}
	}

	private static boolean drawQueued(long now) {
		if (lastFrame != 0) {
			// Never more than a few bakes' worth saved up, so a long pause doesn't buy a burst.
			budget = Math.min(budget + SHARE * (now - lastFrame), 3 * cost());
			double backgroundShare = SavedChunkImport.playing() ? BACKGROUND_SHARE : SHARE;
			backgroundBudget = Math.min(backgroundBudget + backgroundShare * (now - lastFrame), cost());
		}
		lastFrame = now;
		boolean drew = false;
		while (budget >= cost()) {
			Job job = QUEUE.poll();
			if (job == null) {
				break;
			}
			if (draw(job)) {
				// Only a drawn bake spends the budget, so tiles this GPU can't draw reach the tracer at once.
				budget -= cost();
				drew = true;
			}
		}
		if (!QUEUE.isEmpty()) {
			return drew;
		}
		while (backgroundBudget >= cost()) {
			Job job = BACKGROUND.poll();
			if (job == null) {
				return drew;
			}
			if (draw(job)) {
				backgroundBudget -= cost();
				drew = true;
			}
		}
		return drew;
	}

	/** Draws a job, or hands it back for tracing; returns whether the GPU drew anything. */
	private static boolean draw(Job job) {
		try {
			if (job.mesh.empty) {
				// Rays start below the view's limit: the tracer leaves every pixel unknown.
				job.done(new int[Projection.TILE_PIXELS * Projection.TILE_PIXELS], job.mesh.overlays == null ? null : new byte[Projection.TILE_PIXELS * Projection.TILE_PIXELS],
					job.mesh.lit ? null : new byte[Projection.TILE_PIXELS * Projection.TILE_PIXELS], 0, 0);
				job.free();
			} else if (GpuBakeCheck.failed() || job.mesh.traceInstead
				|| job.voxels != null && (job.voxelRows > VOXEL_HEIGHT || job.skyCornerCount >= SKY_WIDTH * SKY_HEIGHT)) {
				// Something the GPU doesn't draw as the tracer does, or more than the textures that
				// hold its sky occlusion take: trace it. Not the GPU's fault.
				job.cancel();
			} else if (Backend.INSTANCE.draw(job)) {
				return true;
			} else {
				// This GPU can't draw it: trace it.
				job.fail();
			}
		} catch (Throwable t) {
			Diorama.LOGGER.error("GPU bake of {} failed", job.mesh.key, t);
			job.fail();
		}
		return false;
	}

	/** What the next bake is expected to cost, in the dearer of render-thread and GPU time. */
	private static double cost() {
		return Math.max(renderCost, gpuCost);
	}

	/** A backend's word on how long recording a bake took on the render thread. */
	static void recorded(long nanos) {
		renderCost = renderCost * 0.9 + nanos * 0.1;
	}

	private static final AtomicLong STAT_COUNT = new AtomicLong();
	private static final AtomicLong STAT_MESH = new AtomicLong();
	private static final AtomicLong STAT_PACK = new AtomicLong();
	private static final AtomicLong STAT_RECORD = new AtomicLong();
	private static final AtomicLong STAT_GPU = new AtomicLong();
	private static final AtomicLong STAT_LATENCY = new AtomicLong();

	private static void log(Timing timing) {
		long n = STAT_COUNT.incrementAndGet();
		STAT_MESH.addAndGet(timing.meshNanos());
		STAT_PACK.addAndGet(timing.packNanos());
		STAT_RECORD.addAndGet(timing.recordNanos());
		STAT_GPU.addAndGet(Math.max(0, timing.gpuNanos()));
		STAT_LATENCY.addAndGet(timing.latencyNanos());
		if (n % 25 == 0) {
			Diorama.LOGGER.info(
				"GPU baked {} tiles; average ms: mesh {}, pack {}, render thread {}, GPU {}, submit to pixels {}",
				n, ms(STAT_MESH, n), ms(STAT_PACK, n), ms(STAT_RECORD, n), ms(STAT_GPU, n), ms(STAT_LATENCY, n)
			);
		}
	}

	private static String ms(AtomicLong total, long n) {
		return String.format(java.util.Locale.ROOT, "%.2f", total.get() / (double) n / 1e6);
	}

	/**
	 * Reusable per-worker hash table that deduplicates 3D block corners for {@code SKY_PASS}.
	 * Adjacent faces share corners, so deduplicating cuts sky-occlusion ray marches by ~2.6x.
	 */
	private static final class SkyCornerTable {
		// Interleaved table: [slot * 2] = 48-bit (px,py,pz) key, [slot * 2 + 1] = (gen << 32) | id.
		// Keeping key, generation stamp and id in one cache line avoids separate array misses.
		private long[] table = new long[131072 * 2];
		private short[] coords = new short[65536 * 4];
		private int[] facePacked = new int[65536 * 3];
		private int gen;
		int cornerCount;

		void reset(int faceCapacity) {
			if (++this.gen == 0) {
				java.util.Arrays.fill(this.table, 0L);
				this.gen = 1;
			}
			this.cornerCount = 0;
			int need = faceCapacity * 3;
			if (this.facePacked.length < need) {
				this.facePacked = new int[Math.max(need, this.facePacked.length * 2)];
			}
		}

		int intern(int px, int py, int pz) {
			long key = (((long) px & 0xFFFFL) << 32) | (((long) py & 0xFFFFL) << 16) | ((long) pz & 0xFFFFL);
			int cap = this.table.length >>> 1;
			if (this.cornerCount * 2 >= cap) {
				this.grow();
				cap = this.table.length >>> 1;
			}
			int mask = cap - 1;
			long genBits = ((long) this.gen) << 32;
			long h = key * 0x9E3779B97F4A7C15L;
			int slot = (int) (h ^ (h >>> 32)) & mask;
			long[] tab = this.table;
			while (true) {
				int idx = slot << 1;
				long meta = tab[idx + 1];
				if ((meta & 0xFFFFFFFF00000000L) != genBits) {
					int id = this.cornerCount++;
					tab[idx] = key;
					tab[idx + 1] = genBits | (id & 0xFFFFFFFFL);
					int base = id * 4;
					if (base + 4 > this.coords.length) {
						this.coords = java.util.Arrays.copyOf(this.coords, this.coords.length * 2);
					}
					this.coords[base] = (short) px;
					this.coords[base + 1] = (short) py;
					this.coords[base + 2] = (short) pz;
					this.coords[base + 3] = 0;
					return id;
				}
				if (tab[idx] == key) {
					return (int) meta;
				}
				slot = (slot + 1) & mask;
			}
		}

		private void grow() {
			long[] oldTab = this.table;
			int oldCap = oldTab.length >>> 1;
			int newCap = oldCap * 2;
			long[] newTab = new long[newCap * 2];
			int mask = newCap - 1;
			long genBits = ((long) this.gen) << 32;
			for (int i = 0; i < oldTab.length; i += 2) {
				long meta = oldTab[i + 1];
				if ((meta & 0xFFFFFFFF00000000L) == genBits) {
					long key = oldTab[i];
					long h = key * 0x9E3779B97F4A7C15L;
					int slot = (int) (h ^ (h >>> 32)) & mask;
					while ((newTab[(slot << 1) + 1] & 0xFFFFFFFF00000000L) == genBits) {
						slot = (slot + 1) & mask;
					}
					int idx = slot << 1;
					newTab[idx] = key;
					newTab[idx + 1] = meta;
				}
			}
			this.table = newTab;
		}

		void collect(GpuMesher.Quads quads, int originX, int originZ, int dstFaceStart, boolean water) {
			for (int q = 0; q < quads.count; q++) {
				int i = q * GpuMesher.STRIDE;
				int face = quads.get(i + 3);
				int flags = quads.get(i + 7);
				int out = (dstFaceStart + q) * 3;
				if (face > 1 || (flags & GpuMesher.UNKNOWN) != 0) {
					this.facePacked[out] = -1;
					this.facePacked[out + 1] = 0;
					this.facePacked[out + 2] = 0;
					continue;
				}
				int x = quads.get(i) - originX;
				int y = quads.get(i + 1);
				int z = quads.get(i + 2) - originZ;
				int c0, c1, c2, c3;
				if (face == 0) {
					c0 = this.intern(x, y + 1, z);
					c1 = this.intern(x + 1, y + 1, z);
					c2 = this.intern(x, y + 1, z + 1);
					c3 = this.intern(x + 1, y + 1, z + 1);
				} else if (water) {
					c0 = this.intern(x, y + 1, z + 1);
					c1 = this.intern(x + 1, y + 1, z + 1);
					c2 = c0;
					c3 = c1;
				} else {
					c0 = this.intern(x, y + 1, z + 1);
					c1 = this.intern(x + 1, y + 1, z + 1);
					c2 = this.intern(x, y, z + 1);
					c3 = this.intern(x + 1, y, z + 1);
				}
				// Four 20-bit corner indices: c0 and low 12 bits of c2 in word 0, c1 and low 12
				// bits of c3 in word 1, high 8 bits of c2/c3 stashed in Box.x/Box.y top bytes.
				this.facePacked[out] = c0 | ((c2 & 0xFFF) << 20);
				this.facePacked[out + 1] = c1 | ((c3 & 0xFFF) << 20);
				this.facePacked[out + 2] = ((c2 >>> 12) & 0xFF) | (((c3 >>> 12) & 0xFF) << 8);
			}
		}
	}

	private static final ThreadLocal<SkyCornerTable> SKY_TABLE = ThreadLocal.withInitial(SkyCornerTable::new);

	/** One tile on its way: its packed faces and uniforms, made on the thread that submitted it. */
	static final class Job {
		final GpuMesher.Mesh mesh;
		final Consumer<Result> callback;
		/** The look the uniforms were built with, so a check can tell if it changed under it. */
		MapStyle look;
		final long submitted = System.nanoTime();
		long drawn;
		long drawnFrame;
		/** Set by the first of done or fail; the other is then ignored. */
		final java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean();
		final long packNanos;
		final int opaqueCount;
		final int tintedCount;
		final int waterCount;
		final int casterCount;
		final int skyCornerCount;
		/** Rows of the voxel texture this bake fills. */
		final int voxelRows;
		/** Combined pre-mapped GPU buffer packed directly on the worker thread, or null if CPU fallback buffers were used. */
		BakeBackend.@Nullable MappedBuffer mapped;
		final long faceOffset;
		final long casterOffset;
		final long skyCornerOffset;
		final long totalMappedBytes;
		@Nullable ByteBuffer faces;
		@Nullable ByteBuffer casters;
		@Nullable ByteBuffer skyCorners;
		@Nullable ByteBuffer uniforms;
		/** Whole rows of the voxel texture, or null in views without sky occlusion. */
		@Nullable ByteBuffer voxels;

		Job(GpuMesher.Mesh mesh, Consumer<Result> callback) {
			this.mesh = mesh;
			this.callback = callback;
			long start = System.nanoTime();
			this.opaqueCount = mesh.opaque.count;
			this.tintedCount = mesh.tinted.count;
			this.waterCount = mesh.water.count;
			this.casterCount = mesh.casters.count;
			int originX = mesh.originX;
			int originZ = mesh.originZ;
			boolean sky = mesh.voxels != null;
			SkyCornerTable table = null;
			int uniqueSky = 0;
			if (sky && (this.opaqueCount + this.waterCount) > 0) {
				table = SKY_TABLE.get();
				table.reset(this.opaqueCount + this.waterCount);
				table.collect(mesh.opaque, originX, originZ, 0, false);
				table.collect(mesh.water, originX, originZ, this.opaqueCount, true);
				uniqueSky = table.cornerCount;
			}
			this.skyCornerCount = uniqueSky;
			int align = Math.max(16, Backend.INSTANCE.uniformAlignment());
			long faceBytes = (long) this.faceCount() * FACE_BYTES;
			long casterBytes = (long) this.casterCount * CASTER_BYTES;
			long skyBytes = (long) this.skyCornerCount * SKY_CORNER_BYTES;
			this.faceOffset = alignUp(UBO_SIZE, align);
			this.casterOffset = alignUp(this.faceOffset + faceBytes, 16);
			this.skyCornerOffset = alignUp(this.casterOffset + casterBytes, 16);
			this.totalMappedBytes = this.skyCornerOffset + skyBytes;
			try {
				BakeBackend.MappedBuffer mapped = Backend.INSTANCE.acquireMapped(this.totalMappedBytes);
				this.mapped = mapped;
				ByteBuffer uboOut;
				ByteBuffer facesOut;
				ByteBuffer castersOut;
				ByteBuffer skyOut;
				if (mapped != null) {
					long base = mapped.address();
					uboOut = MemoryUtil.memByteBuffer(base, UBO_SIZE).order(ByteOrder.LITTLE_ENDIAN);
					facesOut = faceBytes > 0 ? MemoryUtil.memByteBuffer(base + this.faceOffset, (int) faceBytes).order(ByteOrder.LITTLE_ENDIAN) : null;
					castersOut = casterBytes > 0 ? MemoryUtil.memByteBuffer(base + this.casterOffset, (int) casterBytes).order(ByteOrder.LITTLE_ENDIAN) : null;
					skyOut = skyBytes > 0 ? MemoryUtil.memByteBuffer(base + this.skyCornerOffset, (int) skyBytes).order(ByteOrder.LITTLE_ENDIAN) : null;
				} else {
					uboOut = MemoryUtil.memAlloc(UBO_SIZE).order(ByteOrder.LITTLE_ENDIAN);
					this.uniforms = uboOut;
					facesOut = MemoryUtil.memAlloc(Math.max(1, (int) faceBytes)).order(ByteOrder.LITTLE_ENDIAN);
					this.faces = facesOut;
					castersOut = MemoryUtil.memAlloc(Math.max(1, (int) casterBytes)).order(ByteOrder.LITTLE_ENDIAN);
					this.casters = castersOut;
					skyOut = skyBytes > 0 ? MemoryUtil.memAlloc((int) skyBytes).order(ByteOrder.LITTLE_ENDIAN) : null;
					this.skyCorners = skyOut;
				}
				boolean hasUnknown = false;
				if (facesOut != null) {
					int[] packedSky = table != null ? table.facePacked : null;
					hasUnknown = putFaces(facesOut, mesh.opaque, originX, originZ, packedSky, 0);
					putFaces(facesOut, mesh.tinted, originX, originZ, null, 0);
					putFaces(facesOut, mesh.water, originX, originZ, packedSky, this.opaqueCount);
					facesOut.flip();
				}
				if (castersOut != null && this.casterCount > 0) {
					GpuMesher.Quads d = mesh.casters;
					for (int q = 0; q < this.casterCount; q++) {
						int i = q * GpuMesher.STRIDE;
						int xy = ((d.get(i) - originX) & 0xFFFF) | ((d.get(i + 1) & 0xFFFF) << 16);
						int zf = ((d.get(i + 2) - originZ) & 0xFFFF) | ((d.get(i + 3) & 0xFFFF) << 16);
						castersOut.putInt(xy).putInt(zf).putInt(d.get(i + 8)).putInt(d.get(i + 9));
					}
					castersOut.flip();
				} else if (castersOut != null) {
					castersOut.flip();
				}
				if (skyOut != null && table != null && this.skyCornerCount > 0) {
					skyOut.asShortBuffer().put(table.coords, 0, this.skyCornerCount * 4);
					skyOut.limit(this.skyCornerCount * SKY_CORNER_BYTES);
				}
				this.look = MapStyle.get();
				writeUniforms(uboOut, mesh, originX, originZ, this.look, hasUnknown);
				if (sky) {
					// Whole rows, as the texture upload takes them.
					this.voxelRows = (mesh.voxelCount + VOXEL_WIDTH - 1) / VOXEL_WIDTH;
					ByteBuffer voxels = MemoryUtil.memCalloc(Math.max(1, this.voxelRows) * VOXEL_WIDTH * 4).order(ByteOrder.LITTLE_ENDIAN);
					this.voxels = voxels;
					voxels.asIntBuffer().put(mesh.voxels, 0, mesh.voxelCount);
				} else {
					this.voxelRows = 0;
				}
			} catch (Throwable t) {
				// Nothing else holds these: the caller never gets the job.
				this.free();
				mesh.freeFaces();
				throw t;
			}
			// Packed: the mesh's face lists aren't needed any more.
			mesh.freeFaces();
			this.packNanos = System.nanoTime() - start;
		}

		private static long alignUp(long value, long alignment) {
			return (value + alignment - 1L) & ~(alignment - 1L);
		}

		int faceCount() {
			return this.opaqueCount + this.tintedCount + this.waterCount;
		}

		/** Packs {@code quads}; returns whether any face has {@link GpuMesher#UNKNOWN}. */
		private static boolean putFaces(ByteBuffer out, GpuMesher.Quads quads, int originX, int originZ, int @Nullable [] skyPacked, int skyOffset) {
			GpuMesher.Quads d = quads;
			boolean hasUnknown = false;
			for (int q = 0; q < quads.count; q++) {
				int i = q * GpuMesher.STRIDE;
				int flags = d.get(i + 7);
				if ((flags & GpuMesher.UNKNOWN) != 0) {
					hasUnknown = true;
				}
				int xy = ((d.get(i) - originX) & 0xFFFF) | ((d.get(i + 1) & 0xFFFF) << 16);
				int zf = ((d.get(i + 2) - originZ) & 0xFFFF) | (((d.get(i + 3) | (flags << 4)) & 0xFFFF) << 16);
				int color = d.get(i + 4);
				int rgba = ((color >> 16) & 0xFF) | (color & 0xFF00) | ((color & 0xFF) << 16) | (color & 0xFF000000);
				out.putInt(xy).putInt(zf).putInt(rgba).putInt(Integer.reverseBytes(d.get(i + 5))).putInt(Integer.reverseBytes(d.get(i + 6)));
				int skyHi = 0;
				if (skyPacked != null) {
					int s = (skyOffset + q) * 3;
					out.putInt(skyPacked[s]).putInt(skyPacked[s + 1]);
					skyHi = skyPacked[s + 2];
				} else {
					out.putInt(-1).putInt(0);
				}
				out.putInt(d.get(i + 8) | ((skyHi & 0xFF) << 24)).putInt(d.get(i + 9) | ((skyHi >>> 8) << 24));
				int h0 = d.get(i + 10) & 0xFFFFFF;
				int h1 = d.get(i + 11) & 0xFFFFFF;
				int h2 = d.get(i + 12) & 0xFFFFFF;
				int h3 = d.get(i + 13) & 0xFFFFFF;
				out.putInt(h0 | ((h1 & 0xFF) << 24))
					.putInt((h1 >>> 8) | ((h2 & 0xFFFF) << 16))
					.putInt((h2 >>> 16) | (h3 << 8));
			}
			return hasUnknown;
		}

		/** The bake's uniform block: see {@code include/bake.glsl}. Every member is a 16-byte slot in std140. */
		private static void writeUniforms(ByteBuffer out, GpuMesher.Mesh mesh, int originX, int originZ, MapStyle style, boolean hasUnknown) {
			double sin = mesh.sin;
			double cos = mesh.cos;
			double minV = mesh.key.minV();
			double maxV = minV + Projection.TILE_UNITS;
			int minY = mesh.minY;
			// Camera depth t = -(y + v cos) / sin: smallest at the top of the tile's south edge.
			double tNear = -(mesh.topY + 2 + maxV * cos) / sin;
			double tFar = -(minY - 2 + minV * cos) / sin;

			double elevation = Math.toRadians(style.sunElevation());
			double lx = Math.cos(elevation) * TileBaker.SUN_AZIMUTH_X;
			double ly = Math.sin(elevation);
			double lz = Math.cos(elevation) * TileBaker.SUN_AZIMUTH_Z;
			double ll = Math.sqrt(lx * lx + ly * ly + lz * lz);
			lx /= ll;
			ly /= ll;
			lz /= ll;
			// Axes across the sun: one level, one up its face.
			double ux = -lz;
			double uz = lx;
			double ul = Math.sqrt(ux * ux + uz * uz);
			ux /= ul;
			uz /= ul;
			// v = u x l, up the sun's face.
			double vx = -uz * ly;
			double vy = uz * lx - ux * lz;
			double vz = ux * ly;
			double[] uRange = {Double.MAX_VALUE, -Double.MAX_VALUE};
			double[] vRange = {Double.MAX_VALUE, -Double.MAX_VALUE};
			double[] dRange = {Double.MAX_VALUE, -Double.MAX_VALUE};
			int x0 = mesh.casterX0 - originX;
			int x1 = mesh.casterX1 - originX;
			int z0 = mesh.casterZ0 - originZ;
			int z1 = mesh.casterZ1 - originZ;
			int y0 = mesh.casterY0 - 1;
			int y1 = Math.max(mesh.casterY1, mesh.topY) + 1;
			for (int c = 0; c < 8; c++) {
				double px = (c & 1) == 0 ? x0 : x1;
				double py = (c & 2) == 0 ? y0 : y1;
				double pz = (c & 4) == 0 ? z0 : z1;
				extend(uRange, px * ux + pz * uz);
				extend(vRange, px * vx + py * vy + pz * vz);
				extend(dRange, px * lx + py * ly + pz * lz);
			}
			double uExtent = uRange[1] - uRange[0];
			double vExtent = vRange[1] - vRange[0];
			double texel = Math.max(uExtent, vExtent) / SHADOW_SIZE;

			vec4(out, sin, cos, originZ * sin - minV, -cos * originZ - tNear);
			vec4(out, 0, tFar - tNear, mesh.tinted.count > 0 ? 1 : 0, mesh.water.count > 0 ? 1 : 0);
			vec4(out, lx, ly, lz, TileBaker.SHADOW_DISTANCE);
			vec4(out, ux, 0, uz, -uRange[0]);
			vec4(out, vx, vy, vz, -vRange[0]);
			vec4(out, 2 / uExtent, 2 / vExtent, dRange[0] - 1, dRange[1] + 1);
			if (mesh.lifted) {
				// Under a roof the light from above is TileBaker's own, not the style's day.
				vec4(out, TileBaker.LID_AMBIENT, TileBaker.LID_KEY, style.skyOcclusion(), 0);
				vec4(out, TileBaker.LID_KEY_TINT[0], TileBaker.LID_KEY_TINT[1], TileBaker.LID_KEY_TINT[2], 0);
				vec4(out, TileBaker.LID_FILL_TINT[0], TileBaker.LID_FILL_TINT[1], TileBaker.LID_FILL_TINT[2], 0);
			} else {
				vec4(out, style.ambient(), style.sunStrength(), style.skyOcclusion(), style.heightShade());
				vec4(out, style.sunTint()[0], style.sunTint()[1], style.sunTint()[2], 0);
				vec4(out, style.shadowTint()[0], style.shadowTint()[1], style.shadowTint()[2], 0);
			}
			vec4(out, style.saturation(), style.exposure(), style.outline(), style.clearWater() ? 1 : 0);
			vec4(out, 1.5 * texel + 0.02, style.cornerOcclusion(), TileBaker.outlineDepth(mesh.depthLook), mesh.depthLook ? 1 : 0);
			for (double[] j : TileBaker.SUN_JITTER) {
				vec4(out, j[0], j[1], j[2], 0);
			}
			vec4(out, mesh.lit ? 1 : 0, mesh.cave ? 1 : 0, mesh.topY, mesh.lifted ? 1 : 0);
			out.putInt(mesh.voxelOrigin[0]).putInt(mesh.voxelOrigin[1]).putInt(mesh.voxelOrigin[2]).putInt(mesh.rayTop);
			out.putInt(mesh.voxelSize[0]).putInt(mesh.voxelSize[1]).putInt(mesh.voxelSize[2]).putInt(0);
			for (int r = 0; r < TileBaker.SKY_RAYS.length; r++) {
				double[] d = TileBaker.SKY_RAYS[r];
				vec4(out, d[0], d[1], d[2], TileBaker.SKY_WEIGHTS[r]);
			}
			vec4(out, mesh.roof - TileBaker.HAZE_START, TileBaker.HAZE_DEPTH, TileBaker.HAZE_MAX, TileBaker.LID_GLOW);
			vec4(out, TileBaker.HAZE_LIGHT, TileBaker.HAZE_MAX_LUMINANCE, mesh.casters.count > 0 ? 1 : 0, hasUnknown ? 1 : 0);
			out.flip();
		}

		private static void vec4(ByteBuffer out, double x, double y, double z, double w) {
			out.putFloat((float) x).putFloat((float) y).putFloat((float) z).putFloat((float) w);
		}

		private static void extend(double[] range, double value) {
			range[0] = Math.min(range[0], value);
			range[1] = Math.max(range[1], value);
		}

		/** Drawn: waiting for the pixels. */
		void pending() {
			this.drawn = System.nanoTime();
			this.drawnFrame = frames;
			PENDING.add(this);
		}

		void done(int[] pixels, byte @Nullable [] info, byte @Nullable [] blockLight, long recordNanos, long gpuNanos) {
			PENDING.remove(this);
			if (!this.completed.compareAndSet(false, true)) {
				return;
			}
			if (gpuNanos > 0) {
				gpuCost = gpuCost * 0.9 + gpuNanos * 0.1;
			}
			Timing timing = new Timing(
				this.mesh.buildNanos, this.packNanos, recordNanos, gpuNanos, System.nanoTime() - this.submitted,
				this.faceCount(), this.casterCount, this.faceCount() * FACE_BYTES + this.casterCount * CASTER_BYTES
			);
			log(timing);
			this.callback.accept(new Result(pixels, info, blockLight, timing, false, this.look));
		}

		void fail() {
			this.giveBack(false);
		}

		/** Hands the job back undrawn because the world is closing or it's too big, not because the GPU failed. */
		void cancel() {
			this.giveBack(true);
		}

		private void giveBack(boolean declined) {
			PENDING.remove(this);
			if (!this.completed.compareAndSet(false, true)) {
				return;
			}
			this.free();
			this.callback.accept(new Result(null, null, null, new Timing(this.mesh.buildNanos, this.packNanos, -1, -1, -1, this.faceCount(), this.casterCount, 0), declined, this.look));
		}

		void free() {
			BakeBackend.MappedBuffer m = this.mapped;
			if (m != null) {
				this.mapped = null;
				m.returnUnused();
			}
			if (this.faces != null) {
				MemoryUtil.memFree(this.faces);
				this.faces = null;
			}
			if (this.casters != null) {
				MemoryUtil.memFree(this.casters);
				this.casters = null;
			}
			if (this.skyCorners != null) {
				MemoryUtil.memFree(this.skyCorners);
				this.skyCorners = null;
			}
			if (this.uniforms != null) {
				MemoryUtil.memFree(this.uniforms);
				this.uniforms = null;
			}
			if (this.voxels != null) {
				MemoryUtil.memFree(this.voxels);
				this.voxels = null;
			}
		}
	}
}
