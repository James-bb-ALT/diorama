package dev.diorama.craft;

import dev.diorama.Diorama;
import dev.diorama.Facing;
import dev.diorama.MapStyle;
import dev.diorama.Projection;
import dev.diorama.bake.BlockLooks;
import dev.diorama.bake.CraftBaker;
import dev.diorama.bake.CraftBlocks;
import dev.diorama.bake.ChunkSource;
import dev.diorama.bake.CraftShadow;
import dev.diorama.bake.Mipmaps;
import dev.diorama.bake.TileBaker;
import dev.diorama.bake.TileKey;
import dev.diorama.bake.SurfaceArea;
import dev.diorama.data.ChunkSnapshot;
import dev.diorama.render.Circle;
import dev.diorama.render.MapLevel;
import dev.diorama.render.MapViewport;
import dev.diorama.render.gpu.MapCanvas;
import dev.diorama.render.gpu.MapTexture;
import dev.diorama.render.gpu.Sampling;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import org.jspecify.annotations.Nullable;

/**
 * Draws the crafts over a view of the map: their shadows on the ground first, then the crafts.
 * Craft images and shadows are made on the baker thread; until a new one is ready the last
 * stands in, moved along with the craft.
 *
 * <p>Layering is per pixel. Each craft image keeps its pixels' depths, and each surface tile can
 * say where the camera meets the ground at each of its pixels ({@link MapLevel#surface}). A craft
 * pixel the ground is nearer than (a train under a building's overhang, a windmill behind a
 * cliff) is cut out, and where two crafts overlap the bigger is
 * drawn first and the smaller cut out where the bigger is nearer.
 *
 * <p>All are drawn each frame from the craft's live pose, so whatever its parts are built from,
 * they stay together as the game moves them.
 */
final class CraftPainter {
	/** How far (map units) the image may miss the craft's corners before it bakes again: half a pixel, as its shadow does. */
	private static final double REBAKE_MISS = 0.5 / Projection.PIXELS_PER_UNIT;
	/** Looser turn tolerance while a craft is moving fast, so turbulence on a plane doesn't thrash bakes. */
	private static final double FAST_REBAKE_MISS = 1.5 / Projection.PIXELS_PER_UNIT;
	/** Blocks per tick past which a craft counts as flying or cruising fast (10 blocks/s). */
	private static final double FAST_SPEED = 0.5;
	/** Blocks a craft climbs or sinks before it bakes again, for the style's shading with height. */
	private static final double REBAKE_CLIMB = 4;
	/** Fewest nanoseconds between re-baking a turning craft's image, and longer while moving fast. */
	private static final long IMAGE_GAP = 100_000_000;
	private static final long FAST_IMAGE_GAP = 150_000_000;
	/** Blocks a craft moves before its shadow is made again: half a pixel. */
	private static final double SHADOW_STEP = 0.5 / Projection.PIXELS_PER_UNIT;
	/** Fewest nanoseconds between remaking a shadow: a craft only moves on the server's ticks. */
	private static final long SHADOW_GAP = 50_000_000;
	/** Fewest nanoseconds between remaking a fast-moving craft's shadow: it slides smoothly in between. */
	private static final long FAST_SHADOW_GAP = 300_000_000;
	/** Max nanoseconds to wait on an incomplete tile surface before falling back to casting with what's ready. */
	private static final long SHADOW_WAIT_MAX = 100_000_000;
	/** Blocks a shadow may slide before scheduling a replacement, and the hard cap before hiding it. */
	private static final double SHADOW_REBAKE_SLIDE = 12;
	private static final double MAX_SHADOW_SLIDE = 40;
	/** Max map pixels (or blocks of camera depth) a sun mask may be reused after the craft moves. */
	private static final int MAX_SUN_SHIFT = 8 * Projection.PIXELS_PER_UNIT;
	private static final double MAX_SUN_DEPTH = 8;
	/** Time a craft's image or shadow waits for each unit of time the last one took: at most a fifth of the baker thread each. */
	private static final long IDLE_PER_WORK = 4;
	/** Nanoseconds a craft keeps the area its shadow may cover before looking at the ground again. */
	private static final long AREA_KEPT = 1_000_000_000;
	/** Blocks a craft's middle moves before that area is found again: within the area's margin. */
	private static final double AREA_MOVE = 1;
	/** Nanoseconds a frame may spend on new textures; what doesn't fit waits for the next frame. */
	private static final long UPLOAD_NANOS = 1_500_000;
	/** Fewest nanoseconds between re-checking an unoccluded cut (20 Hz) or an active cut (60 Hz). */
	private static final long CUT_GAP = 50_000_000;
	private static final long CUT_ACTIVE_GAP = 16_000_000;
	/** Nanoseconds a cut of the same image may go out of date when a frame has no time for it. */
	private static final long CUT_KEPT = 250_000_000;
	/** How much nearer (blocks) one craft's pixel must be to hide another's: less than a block's depth. */
	private static final float HIDES = 0.25F;
	/** How much nearer (blocks) the ground must be to hide a craft's pixel, so a train isn't hidden by the rails it stands in. */
	private static final float GROUND_HIDES = 0.3F;

	static final ExecutorService BAKER = Executors.newSingleThreadExecutor(task -> {
		Thread thread = new Thread(task, "diorama-craft-baker");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY + 1);
		return thread;
	});

	private final MapLevel map;
	private long uploadsUntil;

	CraftPainter(MapLevel map) {
		this.map = map;
	}

	/** A craft to draw, at a place on the map's pixels. */
	private record Drawn(Craft craft, CraftBaker.Image image, int pu0, int pv0, double depth, double[] place) {
		int pu1() {
			return this.pu0 + this.image.width();
		}

		int pv1() {
			return this.pv0 + this.image.height();
		}

		long area() {
			return (long) this.image.width() * this.image.height();
		}

		boolean overlaps(Drawn other) {
			return this.pu0 < other.pu1() && other.pu0 < this.pu1() && this.pv0 < other.pv1() && other.pv0 < this.pv1();
		}
	}

	/** A shadow to draw, shifted from where it was made to where the craft is now. */
	private record Shade(Craft craft, double u0, double v0) {
	}

	void draw(GuiGraphicsExtractor graphics, MapViewport.View view, Collection<Craft> crafts, float partialTick, float opacity) {
		BlockLooks looks = BlockLooks.get();
		if (looks == null || crafts.isEmpty()) {
			return;
		}
		this.uploadsUntil = System.nanoTime() + UPLOAD_NANOS;
		MapStyle style = MapStyle.get();
		double sin = Projection.sin();
		double cos = Projection.cos();
		int ppu = Projection.PIXELS_PER_UNIT;
		boolean surface = view.layer() == TileKey.SURFACE;
		// Under fog of war a craft mustn't give away tunnels not seen yet.
		if ((!surface || this.map.roof() != ChunkSource.NO_ROOF) && this.map.fogOfWar()) {
			return;
		}
		List<Drawn> drawn = new ArrayList<>();
		List<Shade> shades = new ArrayList<>();
		for (Craft craft : crafts) {
			Body.Blocks blocks = craft.blocks;
			if (blocks == null || !craft.posed) {
				continue;
			}
			double[] pose = craft.framePose;
			if (craft.body == null || !craft.body.pose(blocks.min(), partialTick, pose)) {
				System.arraycopy(craft.pose, 0, pose, 0, 12);
			}
			// The map and its tiles are in turned space (see Facing), so the craft turns with the world.
			turn(pose, Projection.facing());
			CraftBlocks b = blocks.blocks();
			double[] box = b.box(pose);
			if (!surface && !(box[1] <= view.layer() && box[4] >= view.layer() - TileBaker.CAVE_DEPTH)) {
				continue;
			}
			Craft.Inputs inputs = new Craft.Inputs(b, style, looks, TileBaker.fast());
			if (surface) {
				Shade shade = this.shadow(craft, inputs, pose, view);
				if (shade != null) {
					shades.add(shade);
				}
			}
			// The box's corners bound where the craft can show on the map.
			if (!inView(view, box[0], box[2] * sin - box[4] * cos, box[3], box[5] * sin - box[1] * cos)) {
				continue;
			}
			double[] c = craft.center(pose);
			double cu = c[0];
			double cv = Projection.v(c[1], c[2]);
			this.bake(craft, inputs, pose);
			CraftBaker.Image image = craft.image;
			if (image != null && craft.texture != null) {
				// On the map's pixel grid, as the tiles and shadows are.
				int pu0 = (int) Math.round((cu + image.offsetU()) * ppu);
				int pv0 = (int) Math.round((cv + image.offsetV()) * ppu);
				double[] place = {(double) pu0 / ppu, (double) pv0 / ppu, 1.0 / ppu, 0, 0, 1.0 / ppu};
				drawn.add(new Drawn(craft, image, pu0, pv0, -(sin * c[1] + cos * c[2]), place));
			}
		}
		if (!drawn.isEmpty() || !shades.isEmpty()) {
			this.paint(graphics, view, drawn, shades, surface, opacity);
		}
	}

	/** Turns a world pose into the map's turned space: its corner as a point, its steps as directions. */
	static void turn(double[] pose, Facing facing) {
		for (int i = 0; i < 12; i += 3) {
			double x = pose[i];
			double z = pose[i + 2];
			pose[i] = facing.x(x, z);
			pose[i + 2] = facing.z(x, z);
		}
	}

	/** Whether the map area from (u0, v0) to (u1, v1) shows in the view. */
	private static boolean inView(MapViewport.View view, double u0, double v0, double u1, double v1) {
		return u1 > view.minU() && u0 < view.minU() + view.width() / view.zoom() && v1 > view.minV() && v0 < view.minV() + view.height() / view.zoom();
	}

	private void paint(GuiGraphicsExtractor graphics, MapViewport.View view, List<Drawn> drawn, List<Shade> shades, boolean surface, float opacity) {
		int layer = view.layer();
		graphics.enableScissor(view.x(), view.y(), view.x() + view.width(), view.y() + view.height());
		MapCanvas canvas = view.canvas(graphics);
		Circle circle = view.round() ? Circle.in(view) : null;
		int alpha = Math.round(Math.max(0, Math.min(1, opacity)) * 255);
		// Dimmed at night with the ground under them.
		dev.diorama.MapSession session = dev.diorama.MapSession.get();
		float night = session == null ? 0 : dev.diorama.render.NightLook.forView(session.map(), layer);
		int tint = dev.diorama.render.NightLook.dim(night, alpha);
		// Sampled as the tiles are, so the crafts match the ground.
		Sampling sampling = MapViewport.sampling(view);
		// Every shadow under every craft: a craft flying over another's shadow covers it.
		for (Shade s : shades) {
			CraftShadow.Image shadow = s.craft().shadow;
			double[] place = {s.u0(), s.v0(), 1.0 / Projection.PIXELS_PER_UNIT, 0, 0, 1.0 / Projection.PIXELS_PER_UNIT};
			quad(canvas, circle, view, s.craft().shadowTexture, sampling, place, shadow.width(), shadow.height(), shadow.edge(), tint);
		}
		// Biggest first, then each smaller one cut out where a bigger one in its way is nearer.
		drawn.sort((a, b) -> a.area() != b.area() ? Long.compare(b.area(), a.area()) : Double.compare(b.depth(), a.depth()));
		for (int i = 0; i < drawn.size(); i++) {
			Drawn d = drawn.get(i);
			List<Drawn> under = new ArrayList<>();
			for (int j = 0; j < i; j++) {
				if (drawn.get(j).overlaps(d)) {
					under.add(drawn.get(j));
				}
			}
			boolean ground = !surface || this.mayBeCovered(d);
			SunMask sun = surface ? this.sunMask(d) : null;
			MapTexture texture;
			if (under.isEmpty() && !ground && sun == null) {
				d.craft().cutFor = null;
				texture = d.craft().texture;
			} else {
				texture = this.cut(d, under, ground, sun, layer);
			}
			quad(canvas, circle, view, texture, sampling, d.place(), d.image().width(), d.image().height(), d.image().edge(), tint);
		}
		graphics.disableScissor();
	}

	/**
	 * An image's {@code width} by {@code height} pixels from the corner of its {@code edge}-square
	 * texture, placed on the map by {u0, v0, du/dx, du/dy, dv/dx, dv/dy} in map units.
	 */
	private static void quad(
		MapCanvas canvas, @Nullable Circle circle, MapViewport.View view, MapTexture texture, Sampling sampling,
		double[] place, int width, int height, int edge, int tint
	) {
		float[] corners = new float[8];
		float[] uvs = new float[8];
		int[][] at = {{0, 0}, {0, height}, {width, height}, {width, 0}};
		for (int i = 0; i < 4; i++) {
			corners[i * 2] = view.screenX(place[0] + place[2] * at[i][0] + place[3] * at[i][1]);
			corners[i * 2 + 1] = view.screenY(place[1] + place[4] * at[i][0] + place[5] * at[i][1]);
			uvs[i * 2] = (float) at[i][0] / edge;
			uvs[i * 2 + 1] = (float) at[i][1] / edge;
		}
		if (circle == null) {
			canvas.quad(texture, sampling, corners, uvs, tint);
			return;
		}
		float[] inside = circle.clip(corners, 4);
		if (inside == null) {
			return;
		}
		// Carries the texture coordinates over to the clipped corners, from the quad's two edges.
		float ax = corners[6] - corners[0];
		float ay = corners[7] - corners[1];
		float bx = corners[2] - corners[0];
		float by = corners[3] - corners[1];
		float det = ax * by - ay * bx;
		if (det == 0) {
			return;
		}
		float[] clippedUvs = new float[inside.length];
		for (int i = 0; i < inside.length; i += 2) {
			float dx = inside[i] - corners[0];
			float dy = inside[i + 1] - corners[1];
			clippedUvs[i] = (dx * by - dy * bx) / det * width / edge;
			clippedUvs[i + 1] = (ax * dy - ay * dx) / det * height / edge;
		}
		canvas.quad(texture, sampling, inside, clippedUvs, tint);
	}

	/**
	 * The craft's image with every pixel cut out that something nearer the camera covers: a
	 * bigger craft drawn before it, or the ground. Made again only when the images, where they
	 * sit, or the ground under them change. The craft's own texture when nothing covers it.
	 */
	private MapTexture cut(Drawn d, List<Drawn> under, boolean ground, @Nullable SunMask sun, int layer) {
		Craft craft = d.craft();
		long now = System.nanoTime();
		// Keep a fresh cut of the same image, layer, ground state, and occluder set before asking
		// the map for ground surfaces: 20 Hz while unoccluded, 60 Hz while actively cut, and bypass
		// immediately if ground occlusion toggles or any overlapping craft enters, leaves, or changes.
		boolean sameImage = craft.cutLayer == layer && craft.cutGround == ground && craft.cutUnder == under.size()
			&& craft.cutFor instanceof List<?> old && old.get(0) == d.image() && java.util.Objects.equals(old.get(1), sun)
			&& sameOccluders(old, under);
		long cutGap = craft.cut == null && under.isEmpty() ? CUT_GAP : CUT_ACTIVE_GAP;
		if (sameImage && (now - craft.cutAt < cutGap
			|| now >= this.uploadsUntil && now - craft.cutAt < CUT_KEPT && sameCutOffsets((List<?>) craft.cutFor, d, under, ground && craft.cut != null))) {
			return craft.cut != null ? craft.cut : craft.texture;
		}
		List<Object> key = new ArrayList<>();
		key.add(d.image());
		key.add(sun);
		for (Drawn u : under) {
			key.add(u.image());
			key.add(d.pu0() - u.pu0());
			key.add(d.pv0() - u.pv0());
			key.add(Math.round((u.depth() - d.depth()) * 16));
		}
		SurfaceArea surfaces = null;
		if (ground) {
			surfaces = this.map.surfaces(layer, d.pu0(), d.pv0(), d.pu1(), d.pv1());
			key.add(layer);
			key.add(d.pu0());
			key.add(d.pv0());
			key.add(Math.round(d.depth() * 16));
			key.add(Arrays.asList(surfaces.tiles()));
		}
		if (key.equals(craft.cutFor)) {
			craft.cutAt = now;
			craft.cutUnder = under.size();
			craft.cutGround = ground;
			return craft.cut != null ? craft.cut : craft.texture;
		}
		craft.cutAt = now;
		craft.cutLayer = layer;
		craft.cutUnder = under.size();
		craft.cutGround = ground;
		craft.cutFor = key;
		CraftBaker.Image image = d.image();
		int edge = image.edge();
		int width = image.width();
		int[] source = image.mips()[0];
		// Clone lazily on the first changed pixel, so a craft near a cliff that isn't actually
		// covered allocates nothing.
		int[] pixels = null;
		if (sun != null) {
			for (int i = sun.shaded().nextSetBit(0); i >= 0; i = sun.shaded().nextSetBit(i + 1)) {
				int at = i / width * edge + i % width;
				int pixel = pixels == null ? source[at] : pixels[at];
				if (pixel != 0) {
					if (pixels == null) {
						pixels = source.clone();
					}
					pixels[at] = pixel & 0xFF000000 | image.sunless()[i] & 0xFFFFFF;
				}
			}
		}
		if (layer != TileKey.SURFACE) {
			pixels = underground(d, source, pixels, layer);
		}
		for (Drawn u : under) {
			CraftBaker.Image other = u.image();
			int dx = d.pu0() - u.pu0();
			int dy = d.pv0() - u.pv0();
			float shift = (float) (u.depth() - d.depth());
			for (int y = Math.max(0, -dy); y < Math.min(image.height(), other.height() - dy); y++) {
				for (int x = Math.max(0, -dx); x < Math.min(width, other.width() - dx); x++) {
					int i = y * edge + x;
					int pixel = pixels == null ? source[i] : pixels[i];
					float there = other.depth()[(y + dy) * other.width() + x + dx];
					if (pixel == 0 || Float.isNaN(there)) {
						continue;
					}
					float here = image.depth()[y * width + x];
					// A pixel with no solid hit (only glass or plants) is behind anything solid.
					if (Float.isNaN(here) || there + shift < here - HIDES) {
						if (pixels == null) {
							pixels = source.clone();
						}
						pixels[i] = 0;
					}
				}
			}
		}
		if (surfaces != null) {
			pixels = hideBehindGround(d, source, pixels, surfaces);
		}
		if (pixels == null) {
			if (craft.cut != null) {
				craft.cut.close();
				craft.cut = null;
			}
			return craft.texture;
		}
		craft.cut = Craft.put(craft.cut, craft.cutEdge == edge, "diorama craft cut " + craft.id, edge, Mipmaps.build(pixels, edge));
		craft.cutEdge = edge;
		return craft.cut;
	}

	/** On a cave slice: takes the sun out of the craft and cuts away what stands above the slice. */
	private static int @Nullable [] underground(Drawn d, int[] source, int @Nullable [] pixels, int layer) {
		CraftBaker.Image image = d.image();
		double sin = Projection.sin();
		double cos = Projection.cos();
		for (int y = 0; y < image.height(); y++) {
			double v = (d.pv0() + y + 0.5) / Projection.PIXELS_PER_UNIT;
			for (int x = 0; x < image.width(); x++) {
				int i = y * image.edge() + x;
				int at = y * image.width() + x;
				int pixel = pixels == null ? source[i] : pixels[i];
				float depth = image.depth()[at];
				if (pixel == 0 || Float.isNaN(depth)) {
					continue;
				}
				if (pixels == null) {
					pixels = source.clone();
				}
				double worldY = -v * cos - (d.depth() + depth) * sin;
				pixels[i] = worldY > layer ? 0 : pixel & 0xFF000000 | image.sunless()[at] & 0xFFFFFF;
			}
		}
		return pixels;
	}

	/** Which pixels of an image, width first, the world's blocks shade from the sun. */
	private static boolean sameOccluders(List<?> oldKey, List<Drawn> under) {
		for (int i = 0; i < under.size(); i++) {
			int idx = 2 + i * 4;
			if (idx + 3 >= oldKey.size() || oldKey.get(idx) != under.get(i).image()) {
				return false;
			}
		}
		return true;
	}

	private static boolean sameCutOffsets(List<?> oldKey, Drawn d, List<Drawn> under, boolean checkGroundPos) {
		for (int i = 0; i < under.size(); i++) {
			int idx = 2 + i * 4;
			Drawn u = under.get(i);
			if (!(oldKey.get(idx + 1) instanceof Integer oldDu) || !(oldKey.get(idx + 2) instanceof Integer oldDv)
				|| !(oldKey.get(idx + 3) instanceof Long oldDepth)) {
				return false;
			}
			if (Math.abs((d.pu0() - u.pu0()) - oldDu) > 2
				|| Math.abs((d.pv0() - u.pv0()) - oldDv) > 2
				|| Math.abs(Math.round((u.depth() - d.depth()) * 16) - oldDepth) > 8) {
				return false;
			}
		}
		if (checkGroundPos) {
			int base = 2 + under.size() * 4;
			if (base + 3 >= oldKey.size()
				|| !(oldKey.get(base + 1) instanceof Integer oldPu)
				|| !(oldKey.get(base + 2) instanceof Integer oldPv)
				|| !(oldKey.get(base + 3) instanceof Long oldDepth)) {
				return false;
			}
			if (Math.abs(d.pu0() - oldPu) > 2
				|| Math.abs(d.pv0() - oldPv) > 2
				|| Math.abs(Math.round(d.depth() * 16) - oldDepth) > 8) {
				return false;
			}
		}
		return true;
	}

	record SunMask(CraftBaker.Image image, int pu0, int pv0, double depth, java.util.BitSet shaded) {
	}

	/**
	 * What the world shades of a craft where it is now, or null where nothing. Worked out on the
	 * baker thread when the craft has moved a pixel, as its picture doesn't know where it is.
	 */
	private @Nullable SunMask sunMask(Drawn d) {
		Craft craft = d.craft();
		if (craft.sunPending != null && craft.sunPending.isDone()) {
			craft.sunMask = craft.sunPending.getNow(null);
			craft.sunPending = null;
		}
		CraftBaker.Image image = d.image();
		double[] bounds = drawnBox(d);
		int minX = (int) Math.floor(bounds[0]);
		int minY = (int) Math.floor(bounds[1]);
		int minZ = (int) Math.floor(bounds[2]);
		int maxX = (int) Math.floor(bounds[3]);
		int maxZ = (int) Math.floor(bounds[5]);
		// The sun is above the horizon, so nothing below the craft's lowest block can shade it.
		if (minY >= this.map.topY()) {
			craft.sunMask = null;
			craft.sunFor = null;
			return null;
		}
		SunMask current = craft.sunMask;
		boolean usable = current != null && current.image() == image
			&& Math.abs(d.pu0() - current.pu0()) + Math.abs(d.pv0() - current.pv0()) <= MAX_SUN_SHIFT
			&& Math.abs(d.depth() - current.depth()) <= MAX_SUN_DEPTH;
		long nanos = System.nanoTime();
		// Drop shade promptly while shaded or after a large jump; throttle chunk scans in clear sky.
		long sunGap = current == null && craft.speed >= FAST_SPEED ? FAST_SHADOW_GAP : SHADOW_GAP;
		BlockLooks looks = BlockLooks.get();
		if (craft.sunPending == null && looks != null && (craft.sunFor == null || nanos - craft.sunAt >= Math.max(sunGap, craft.sunCost * IDLE_PER_WORK))) {
			boolean anyAbove = false;
			int cx0 = minX - TileBaker.SHADOW_REACH_X >> 4;
			int cx1 = maxX + TileBaker.SHADOW_REACH_X >> 4;
			int cz0 = minZ - TileBaker.SHADOW_REACH_Z >> 4;
			int cz1 = maxZ + TileBaker.SHADOW_REACH_Z >> 4;
			for (int cx = cx0; cx <= cx1 && !anyAbove; cx++) {
				for (int cz = cz0; cz <= cz1; cz++) {
					ChunkSnapshot chunk = this.map.chunk(cx, cz);
					if (chunk != null && chunk.maxY >= minY) {
						anyAbove = true;
						break;
					}
				}
			}
			if (!anyAbove) {
				craft.sunMask = null;
				craft.sunFor = List.of();
				craft.sunAt = nanos;
				return null;
			}
			// The chunks whose blocks can shade it, as a snapshot is replaced when its blocks change.
			List<Object> key = new ArrayList<>(List.of(image, d.pu0(), d.pv0(), Math.round(d.depth() * 16)));
			for (int cx = cx0; cx <= cx1; cx++) {
				for (int cz = cz0; cz <= cz1; cz++) {
					key.add(System.identityHashCode(this.map.chunk(cx, cz)));
				}
			}
			craft.sunAt = nanos;
			if (!key.equals(craft.sunFor)) {
				craft.sunFor = key;
				int pu0 = d.pu0();
				int pv0 = d.pv0();
				double depth0 = d.depth();
				craft.sunPending = later(() -> {
					long start = System.nanoTime();
					TileBaker baker = TileBaker.forSunChecks(this.map, looks, pu0, pv0, pu0 + image.width(), pv0 + image.height());
					int ppu = Projection.PIXELS_PER_UNIT;
					double sin = Projection.sin();
					double cos = Projection.cos();
					java.util.BitSet shaded = new java.util.BitSet();
					for (int y = 0; y < image.height(); y++) {
						double v = (pv0 + y + 0.5) / ppu;
						for (int x = 0; x < image.width(); x++) {
							int i = y * image.width() + x;
							float depth = image.depth()[i];
							if (Float.isNaN(depth)) {
								continue;
							}
							double world = depth0 + depth;
							if (baker.sunBlocked((pu0 + x + 0.5) / ppu, -v * cos - world * sin, v * sin - world * cos)) {
								shaded.set(i);
							}
						}
					}
					craft.sunCost = System.nanoTime() - start;
					return shaded.isEmpty() ? null : new SunMask(image, pu0, pv0, depth0, shaded);
				}, "work out what shades a craft");
			}
		}
		return usable ? current : null;
	}

	/** Union of the craft's current box and the drawn sprite's box (when baked from earlier blocks or bank angle). */
	private static double[] drawnBox(Drawn d) {
		Craft craft = d.craft();
		CraftBlocks currentBlocks = craft.blocks.blocks();
		double[] box = currentBlocks.box(craft.framePose);
		double[] imgLinear = d.image().linear();
		CraftBlocks bakedBlocks = craft.imageBlocks != null ? craft.imageBlocks : currentBlocks;
		if (bakedBlocks != currentBlocks || !Arrays.equals(imgLinear, 0, 9, craft.framePose, 3, 12)) {
			double[] center = craft.center(craft.framePose);
			double[] bakedPose = new double[12];
			System.arraycopy(imgLinear, 0, bakedPose, 3, 9);
			double[] bakedCenter = Craft.center(bakedPose, bakedBlocks);
			bakedPose[0] = center[0] - bakedCenter[0];
			bakedPose[1] = center[1] - bakedCenter[1];
			bakedPose[2] = center[2] - bakedCenter[2];
			double[] bakedBox = bakedBlocks.box(bakedPose);
			for (int i = 0; i < 3; i++) {
				box[i] = Math.min(box[i], bakedBox[i]);
				box[i + 3] = Math.max(box[i + 3], bakedBox[i + 3]);
			}
		}
		return box;
	}

	/**
	 * Whether any ground could stand between the camera and the craft: false when all of it is
	 * above the ground there, as a tall windmill's sails are, and no pixel needs looking at. The
	 * camera looks north and down, so what covers a craft stands south of it and rises with the
	 * camera's slope.
	 */
	private boolean mayBeCovered(Drawn d) {
		double[] box = drawnBox(d);
		// Pad for pixel-center sampling and sprite placement rounding.
		double floorY = box[1] - 2;
		if (floorY >= this.map.topY()) {
			return false;
		}
		int ppu = Projection.PIXELS_PER_UNIT;
		double sin = Projection.sin();
		double cos = Projection.cos();
		double maxV = (double) (d.pv1() + 1) / ppu;
		int cx0 = (int) Math.floor(Math.min(box[0], (double) d.pu0() / ppu) - 1) >> 4;
		int cx1 = (int) Math.floor(Math.max(box[3], (double) d.pu1() / ppu) + 1) >> 4;
		int cz0 = (int) Math.floor(box[2] - 1) >> 4;
		int cz1 = (int) Math.floor((maxV + this.map.topY() * cos) / sin + 1) >> 4;
		for (int cx = cx0; cx <= cx1; cx++) {
			for (int cz = cz0; cz <= cz1; cz++) {
				ChunkSnapshot chunk = this.map.chunk(cx, cz);
				if (chunk == null) {
					continue;
				}
				double rayY = ((cz << 4) * sin - maxV) / cos - 1;
				if (chunk.maxY + 1 > Math.max(floorY, rayY)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Cuts out the craft's pixels the ground the tiles show is nearer the camera than. Ground a
	 * tile doesn't know yet hides nothing.
	 */
	private static int @Nullable [] hideBehindGround(Drawn d, int[] source, int @Nullable [] pixels, SurfaceArea ground) {
		CraftBaker.Image image = d.image();
		for (int y = 0; y < image.height(); y++) {
			for (int x = 0; x < image.width(); x++) {
				int i = y * image.edge() + x;
				int pixel = pixels == null ? source[i] : pixels[i];
				float depth = image.depth()[y * image.width() + x];
				float near = ground.near(d.pu0() + x, d.pv0() + y);
				if (pixel == 0 || Float.isNaN(depth) || Float.isNaN(near)) {
					continue;
				}
				if (near < d.depth() + depth - GROUND_HIDES) {
					if (pixels == null) {
						pixels = source.clone();
					}
					pixels[i] = 0;
				}
			}
		}
		return pixels;
	}

	/** Runs a job on the baker thread; null where it fails. */
	private static <T> CompletableFuture<@Nullable T> later(Supplier<@Nullable T> job, String what) {
		return CompletableFuture.supplyAsync(job, BAKER).exceptionally(e -> {
			Diorama.LOGGER.warn("Couldn't {} for the map", what, e);
			return null;
		});
	}

	/** Takes a finished bake, and starts another if the craft has turned or changed since. */
	private void bake(Craft craft, Craft.Inputs inputs, double[] pose) {
		if (craft.pending != null && craft.pending.isDone() && System.nanoTime() < this.uploadsUntil) {
			CraftBaker.Image image = craft.pending.getNow(null);
			craft.pending = null;
			if (image != null) {
				craft.texture = Craft.put(craft.texture, craft.image != null && craft.image.edge() == image.edge(), "diorama craft " + craft.id, image.edge(), image.mips());
				craft.image = image;
				craft.imageBlocks = craft.pendingBlocks;
			}
			craft.pendingBlocks = null;
		}
		if (craft.pending != null) {
			return;
		}
		CraftBaker.Image image = craft.image;
		CraftBlocks b = inputs.blocks();
		double[] linear = Arrays.copyOfRange(pose, 3, 12);
		double y = pose[1];
		boolean fast = craft.speed >= FAST_SPEED;
		double miss = fast ? FAST_REBAKE_MISS : REBAKE_MISS;
		long gap = fast ? FAST_IMAGE_GAP : IMAGE_GAP;
		// Height shading changes too little over a few blocks to see.
		boolean turned = image != null
			? image.pitchSin() != Projection.sin() || Math.abs(craft.imageY - y) > REBAKE_CLIMB || stretched(image.linear(), linear, b, miss)
			// Too big to bake at the last angle: it may fit at another.
			: craft.triedLinear != null && stretched(craft.triedLinear, linear, b, miss);
		if (inputs.equals(craft.imageFrom) && (!turned || System.nanoTime() - craft.imageAt < Math.max(gap, craft.imageCost * IDLE_PER_WORK))) {
			return;
		}
		craft.imageAt = System.nanoTime();
		craft.imageFrom = inputs;
		craft.imageY = y;
		craft.triedLinear = linear;
		craft.pendingBlocks = b;
		craft.pending = later(() -> {
			long start = System.nanoTime();
			CraftBaker.Image baked = CraftBaker.bake(b, linear, y, inputs.looks(), inputs.style(), inputs.fast());
			craft.imageCost = System.nanoTime() - start;
			return baked;
		}, "draw a craft");
	}

	/** Whether turning from {@code from} to {@code to} moves any of the craft's corners past {@code miss} map units. */
	private static boolean stretched(double[] from, double[] to, CraftBlocks b, double miss) {
		double[] w = new double[4];
		double missed = CraftBaker.warp(from, to, b.sizeX, b.sizeY, b.sizeZ, w);
		double radius = 0.5 * Math.sqrt(b.sizeX * b.sizeX + b.sizeY * b.sizeY + b.sizeZ * b.sizeZ);
		return missed + radius * (Math.abs(w[0] - 1) + Math.abs(w[1]) + Math.abs(w[2]) + Math.abs(w[3] - 1)) > miss;
	}

	/**
	 * Takes a finished shadow, and starts another once the craft has moved or turned, or the
	 * ground under it is better known. Null while there's none to draw, or it's out of the view.
	 */
	private @Nullable Shade shadow(Craft craft, Craft.Inputs inputs, double[] pose, MapViewport.View view) {
		if (craft.shadowPending != null && craft.shadowPending.isDone() && System.nanoTime() < this.uploadsUntil) {
			CraftShadow.Image made = craft.shadowPending.getNow(null);
			craft.shadowPending = null;
			if (made != null) {
				if (made.mips() != null) {
					craft.shadowTexture = Craft.put(craft.shadowTexture, craft.shadowTextureEdge == made.edge(),
						"diorama craft shadow " + craft.id, made.edge(), made.mips());
					craft.shadowTextureEdge = made.edge();
				}
				craft.shadow = made;
			}
		}
		long nanos = System.nanoTime();
		int ppu = Projection.PIXELS_PER_UNIT;
		double tan = Math.tan(Math.toRadians(inputs.style().sunElevation()));
		CraftShadow.Image existing = craft.shadow;
		double[] nowCenter = null;
		double slideDx = 0;
		double slideDz = 0;
		double slideDist = 0;
		if (existing != null && existing.mips() != null && craft.shadowTexture != null) {
			nowCenter = craft.center(pose);
			double[] thenCenter = craft.center(existing.pose());
			double run = (nowCenter[1] - thenCenter[1]) / tan;
			slideDx = nowCenter[0] - thenCenter[0] - TileBaker.SUN_AZIMUTH_X * run;
			slideDz = nowCenter[2] - thenCenter[2] - TileBaker.SUN_AZIMUTH_Z * run;
			slideDist = Math.hypot(slideDx, slideDz);
		}
		boolean hasUsable = existing != null && existing.mips() != null && craft.shadowTexture != null
			&& craft.shadowVisible && slideDist <= SHADOW_REBAKE_SLIDE;
		long shadowGap = !craft.shadowWaiting && hasUsable && craft.speed >= FAST_SPEED ? FAST_SHADOW_GAP : SHADOW_GAP;
		// Surface-availability retries poll at SHADOW_GAP without multiplying by the previous cast cost.
		long waitGap = craft.shadowWaiting ? SHADOW_GAP : Math.max(shadowGap, craft.shadowCost * IDLE_PER_WORK);
		boolean canBake = craft.shadowPending == null
			&& (craft.shadowAreaMiddle == null || nanos - craft.shadowAt >= waitGap);
		if (canBake) {
			// By its middle, as a spinning rotor's corners move every frame while it stays put.
			Facing facing = Projection.facing();
			double[] middle = nowCenter != null ? nowCenter : Craft.center(pose, inputs.blocks());
			double[] was = craft.shadowAreaMiddle;
			if (nanos - craft.shadowAreaAt > AREA_KEPT || was == null || craft.shadowAreaFacing != facing
				|| Math.abs(was[0] - middle[0]) + Math.abs(was[1] - middle[1]) + Math.abs(was[2] - middle[2]) > AREA_MOVE) {
				craft.shadowArea = this.shadowArea(inputs.blocks(), pose, inputs.style());
				craft.shadowAreaMiddle = middle;
				craft.shadowAreaFacing = facing;
				craft.shadowAreaAt = nanos;
			}
			int[] area = craft.shadowArea;
			if (area == null) {
				craft.shadow = null;
				craft.shadowVisible = false;
				craft.shadowWaiting = false;
				craft.shadowAt = nanos;
				return null;
			}
			if (!inView(view, (double) area[0] / ppu, (double) area[1] / ppu, (double) area[2] / ppu, (double) area[3] / ppu)) {
				craft.shadowVisible = false;
				craft.shadowWaiting = false;
				craft.shadowAt = nanos;
				return null;
			}
			craft.shadowVisible = true;
			int padU = 0;
			int padV = 0;
			if (craft.speed >= FAST_SPEED) {
				double stepRun = craft.vy / tan;
				double su = facing.x(craft.vx, craft.vz) - TileBaker.SUN_AZIMUTH_X * stepRun;
				double sz = facing.z(craft.vx, craft.vz) - TileBaker.SUN_AZIMUTH_Z * stepRun;
				padU = Math.max(-128, Math.min(128, (int) Math.round(su * 4 * ppu)));
				padV = Math.max(-128, Math.min(128, (int) Math.round(sz * Projection.sin() * 4 * ppu)));
			}
			SurfaceArea ground = this.map.surfaces(TileKey.SURFACE, area[0], area[1], area[2], area[3], padU, padV);
			CraftShadow.Image shadow = craft.shadow;
			CraftBlocks b = inputs.blocks();
			double[] linear = Arrays.copyOfRange(pose, 3, 12);
			boolean turned = shadow == null || !inputs.equals(craft.shadowFrom) || shadow.pitchSin() != Projection.sin()
				|| shadow.silhouette() == null || CraftShadow.stale(shadow.silhouette(), linear, b);
			// Keep waiting briefly for incoming surfaces while a valid sliding shadow is already on screen,
			// but cast at once with the chunk heightmap fallback when no usable shadow is shown or it turned.
			boolean deferForSurface = ground.incomplete() && hasUsable && !turned;
			if (deferForSurface) {
				if (!craft.shadowWaiting) {
					craft.shadowWaiting = true;
					craft.shadowWaitSince = nanos;
				} else if (nanos - craft.shadowWaitSince >= SHADOW_WAIT_MAX) {
					// Never starve a fast craft forever if a surface worker lags: cast with what's ready,
					// and clear shadowWaiting so subsequent casts still respect IDLE_PER_WORK.
					craft.shadowWaiting = false;
					deferForSurface = false;
				}
			} else {
				craft.shadowWaiting = false;
			}
			craft.shadowAt = nanos;
			if (!deferForSurface) {
				boolean moved = turned || !shadow.ground().same(ground)
					|| Math.abs(shadow.pose()[0] - pose[0]) + Math.abs(shadow.pose()[1] - pose[1]) + Math.abs(shadow.pose()[2] - pose[2]) > SHADOW_STEP;
				if (moved) {
					// The craft as the sun sees it only changes when it turns.
					CraftShadow.Silhouette kept = turned ? null : shadow.silhouette();
					double[] at = pose.clone();
					CraftShadow.Fallback fallback = null;
					if (!this.map.roofless() && !ground.covers(area[0], area[1], area[2], area[3])) {
						int hintY = this.surface((int) Math.floor(middle[0]), (int) Math.floor(middle[2]));
						if (hintY == Integer.MIN_VALUE) {
							hintY = (int) Math.floor(pose[1]);
						}
						fallback = new CraftShadow.Fallback(new HeightFallback(this.map, facing), hintY, CraftShadow.openSun(inputs.style()));
					}
					CraftShadow.Fallback shadowFallback = fallback;
					craft.shadowFrom = inputs;
					craft.shadowPending = later(() -> {
						long start = System.nanoTime();
						CraftShadow.Silhouette silhouette = kept != null ? kept : CraftShadow.silhouette(b, linear, inputs.looks(), inputs.style());
						CraftShadow.Image cast = CraftShadow.cast(silhouette, at, area[0], area[1], area[2] - area[0], area[3] - area[1], ground, shadowFallback);
						craft.shadowCost = System.nanoTime() - start;
						return cast;
					}, "make a craft's shadow");
				}
			}
		}
		CraftShadow.Image shadow = craft.shadow;
		if (!craft.shadowVisible || shadow == null || shadow.mips() == null || craft.shadowTexture == null) {
			return null;
		}
		// Moved since it was made: it slides across the ground with the craft, and away from the
		// sun as it climbs, until the next one is ready.
		if (slideDist > MAX_SHADOW_SLIDE) {
			return null;
		}
		double u0 = (double) shadow.pu0() / ppu + slideDx;
		double v0 = (double) shadow.pv0() / ppu + slideDz * Projection.sin();
		return inView(view, u0, v0, u0 + (double) shadow.width() / ppu, v0 + (double) shadow.height() / ppu)
			? new Shade(craft, u0, v0) : null;
	}

	/**
	 * The map pixels a craft's shadow may cover, as {pu0, pv0, pu1, pv1}, or null where the map
	 * knows no ground, or the craft is under all of it. How far the shadow reaches depends on how
	 * low the ground is, so that's found from the chunks first, around where the shadow would fall.
	 */
	private int @Nullable [] shadowArea(CraftBlocks blocks, double[] pose, MapStyle style) {
		double[] c = Craft.center(pose, blocks);
		int middle = this.surface((int) Math.floor(c[0]), (int) Math.floor(c[2]));
		if (middle == Integer.MIN_VALUE) {
			return null;
		}
		int topCeil = (int) Math.ceil(blocks.box(pose)[4]);
		int[] broad = CraftShadow.reach(blocks, pose, middle, topCeil, style);
		int maxGround = this.maxChunkTop(broad, middle);
		int highest = Math.min(topCeil, maxGround);
		int[] reach = CraftShadow.reach(blocks, pose, middle, highest, style);
		if (reach == null) {
			return null;
		}
		int lowest = middle;
		for (int z = reach[1]; z <= reach[3]; z += 2) {
			for (int x = reach[0]; x <= reach[2]; x += 2) {
				int s = this.surface(x, z);
				if (s != Integer.MIN_VALUE) {
					lowest = Math.min(lowest, s);
				}
			}
		}
		if (lowest < middle) {
			reach = CraftShadow.reach(blocks, pose, lowest, highest, style);
			int expandedMax = this.maxChunkTop(reach, maxGround);
			if (expandedMax > maxGround) {
				highest = Math.min(topCeil, expandedMax);
				reach = CraftShadow.reach(blocks, pose, lowest, highest, style);
			}
		}
		int ppu = Projection.PIXELS_PER_UNIT;
		double sin = Projection.sin();
		double cos = Projection.cos();
		int[] area = {
			reach[0] * ppu,
			(int) Math.floor((reach[1] * sin - highest * cos) * ppu),
			(reach[2] + 1) * ppu,
			(int) Math.ceil(((reach[3] + 1) * sin - lowest * cos) * ppu),
		};
		// The area runs from the craft's shadowed ground down to its lowest point. A craft far
		// enough under the ground the map shows (a mine lift, a drill in a cave) has its top below
		// that, and the area comes out upside down: there's no ground there for its shadow.
		if (area[3] <= area[1]) {
			return null;
		}
		return area[2] - area[0] > CraftBaker.MAX_PIXELS || area[3] - area[1] > CraftBaker.MAX_PIXELS ? null : area;
	}

	/** Highest top-of-block Y among chunks overlapping {@code reach} ({x0, z0, x1, z1}), or at least {@code fallback}. */
	private int maxChunkTop(int[] reach, int fallback) {
		int best = fallback;
		for (int cx = reach[0] >> 4; cx <= reach[2] >> 4; cx++) {
			for (int cz = reach[1] >> 4; cz <= reach[3] >> 4; cz++) {
				ChunkSnapshot chunk = this.map.chunk(cx, cz);
				if (chunk != null && chunk.maxY != Integer.MIN_VALUE) {
					best = Math.max(best, chunk.maxY + 1);
				}
			}
		}
		return best;
	}

	private int surface(int x, int z) {
		ChunkSnapshot chunk = this.map.chunk(x >> 4, z >> 4);
		return chunk == null ? Integer.MIN_VALUE : chunk.surface(x, z);
	}

	/** Single-cast chunk-surface height lookup in one {@link Facing}, caching the last chunk for sequential pixels. */
	private static final class HeightFallback implements java.util.function.IntBinaryOperator {
		private final MapLevel level;
		private final Facing facing;
		private final int minY;
		private int lastCx = Integer.MIN_VALUE;
		private int lastCz = Integer.MIN_VALUE;
		private @Nullable ChunkSnapshot last;

		HeightFallback(MapLevel level, Facing facing) {
			this.level = level;
			this.facing = facing;
			this.minY = level.minY();
		}

		@Override
		public int applyAsInt(int x, int z) {
			int cx = x >> 4;
			int cz = z >> 4;
			ChunkSnapshot chunk = this.last;
			if (cx != this.lastCx || cz != this.lastCz) {
				ChunkSnapshot raw = this.level.worldChunk(this.facing.worldBlockX(cx, cz), this.facing.worldBlockZ(cx, cz));
				chunk = raw == null || raw.maxY == Integer.MIN_VALUE ? null : raw.turned(this.facing);
				this.lastCx = cx;
				this.lastCz = cz;
				this.last = chunk;
			}
			if (chunk == null) {
				return Integer.MIN_VALUE;
			}
			int y = chunk.surface(x, z);
			return y <= this.minY ? Integer.MIN_VALUE : y;
		}
	}
}
