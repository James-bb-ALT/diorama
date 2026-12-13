package dev.diorama.render;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.NativeImage;
import dev.diorama.Diorama;
import dev.diorama.render.gpu.MapTexture;
import dev.diorama.render.gpu.Sampling;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
//? if >=1.21.2 {
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
//?}
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import org.jspecify.annotations.Nullable;

/**
 * Mob faces for the radar, cut from each mob's own texture, so variants and resource packs show.
 * Vanilla mobs whose face is one clean rectangle of their texture are listed here; every other
 * mob, modded ones included, gets the face {@link ModelFaces} reads off its model, or stays a dot.
 * Rectangles are read from the 26.3 models: a head box at texOffs(u, v) with size w x h x d has
 * its front face at (u + d, v + d), w x h.
 */
public final class MobFaces {
	/**
	 * A face {@code w} x {@code h} pixels, drawn as rectangles of a texture of the given size, in
	 * order, each at {@code (dx, dy)} in face pixels.
	 */
	record Face(int texW, int texH, int w, int h, List<Piece> pieces, boolean whole) {
		/** {@code whole} for a mob with no head to read, pictured whole (see {@link ModelFaces}). */
		Face(int texW, int texH, int w, int h, List<Piece> pieces) {
			this(texW, texH, w, h, pieces, false);
		}

		Face(int texW, int texH, int u, int v, int w, int h) {
			this(texW, texH, u, v, w, h, null, null);
		}

		/**
		 * A face that's one rectangle at (u, v), with a {@code feature} that sticks out of it (a nose
		 * or snout) and over both a {@code hat}, an outer layer (zombie and skeleton hats, villager hoods).
		 */
		Face(int texW, int texH, int u, int v, int w, int h, @Nullable Piece hat, @Nullable Piece feature) {
			this(texW, texH, w, h, layers(new Piece(u, v, w, h, 0, 0), feature, hat));
		}

		private static List<Piece> layers(Piece face, @Nullable Piece feature, @Nullable Piece hat) {
			List<Piece> pieces = new java.util.ArrayList<>(List.of(face));
			if (feature != null) {
				pieces.add(feature);
			}
			if (hat != null) {
				pieces.add(hat);
			}
			return List.copyOf(pieces);
		}
	}

	/** {@code mirrored} for a rectangle drawn flipped left to right: the far side of a fish's fin. */
	record Piece(int u, int v, int w, int h, int dx, int dy, boolean mirrored) {
		Piece(int u, int v, int w, int h, int dx, int dy) {
			this(u, v, w, h, dx, dy, false);
		}
	}

	/** An adult face, and a baby's when babies have their own texture layout (or null for a dot). */
	private record Faces(Face adult, @Nullable Face baby) {
	}

	private static final Map<EntityType<?>, Faces> FACES = new HashMap<>();
	/**
	 * The texture each entity was last drawn with, its age then, and whether it was a baby.
	 * Working it out builds a render state, so it's redone every two seconds of the entity's own
	 * life, often enough for a wolf turning angry, and straight away when a baby grows up, since
	 * the face layout changes with it. Keyed by the entity object itself (entities compare equal
	 * by id, which another world can reuse), and dropped once the entity is gone.
	 */
	private static final Map<Entity, Looked> TEXTURES = new com.google.common.collect.MapMaker().weakKeys().makeMap();
	private static final int REFRESH_TICKS = 40;

	/**
	 * {@code modelFace} is the face {@link ModelFaces} read off the model the entity is drawn with.
	 * {@code fallback} is the mob's texture read from a resource pack below any CEM model pack
	 * (such as Fresh Animations) that replaces the mob's model and moves its eyes off the vanilla UV.
	 */
	private record Looked(@Nullable Identifier texture, @Nullable FallbackTexture fallback, MobFaces.@Nullable Face modelFace, boolean vanillaUvs, int age, boolean baby) {
	}

	private record FallbackKey(Identifier texture, String packId) {
	}

	/** A pre-CEM entity texture uploaded into a square {@link MapTexture}, occupying {@code width} x {@code height} at (0, 0). */
	private record FallbackTexture(MapTexture texture, String packId, int width, int height, int edge) {
		void close() {
			this.texture.close();
		}
	}

	/**
	 * One active CEM model override for a model key: the pack order of the winning {@code .jem}
	 * (any texture pack stacked at or above it is authored for that CEM model) and every pack in
	 * the stack that itself supplies a geometry-replacing {@code .jem} for that key.
	 */
	private record CemRule(int winningOrder, Set<String> cemPacks) {
		boolean taints(int order, String packId) {
			return order >= this.winningOrder || this.cemPacks.contains(packId);
		}
	}

	private static final int MAX_FALLBACK_EDGE = 2048;
	private static final long MAX_FALLBACK_BYTES = 32L * 1024 * 1024;
	/** Portion of {@link #MAX_FALLBACK_BYTES} reserved for vanilla fallbacks so HD packs can't crowd them out. */
	private static final long VANILLA_RESERVE_BYTES = 4L * 1024 * 1024;
	private static boolean cemIndexed;
	/** Resource pack load order from bottom (vanilla = 0) to top. */
	private static Map<String, Integer> packOrder = Map.of();
	/** Active geometry-replacing CEM rules per normalized model key ({@code "<namespace>:<name>"}). */
	private static Map<String, CemRule> cemRules = Map.of();
	private static final Map<FallbackKey, Optional<FallbackTexture>> FALLBACK_TEXTURES = new HashMap<>();
	private static long fallbackBytes;

	private static final Piece HUMANOID_HAT = new Piece(40, 8, 8, 8, 0, 0);
	private static final Piece BABY_ZOMBIE_HAT = new Piece(41, 9, 6, 6, 0, 0);
	private static final Piece VILLAGER_HAT = new Piece(40, 8, 8, 10, 0, 0);
	/** Villager-style noses stick out from the lower middle of a 10-pixel-tall face. */
	private static final Piece VILLAGER_NOSE = new Piece(26, 2, 2, 3, 3, 7);
	//? if >=1.21.5 {
	private static final Face COW = new Face(64, 64, 6, 6, 8, 8, null, new Piece(2, 34, 6, 3, 1, 5));
	//?} else {
	/*// The cow model before 1.21.5: head box at texOffs(0, 0), 8 x 8 x 6, no muzzle, in a 64 x 32 texture.
	private static final Face COW = new Face(64, 32, 6, 6, 8, 8);
	*///?}
	/** Cold cows keep their muzzle elsewhere in the texture: their model moves its texture origin. */
	private static final Face COLD_COW = new Face(64, 64, 6, 6, 8, 8, null, new Piece(10, 34, 6, 3, 1, 5));

	static {
		Face zombie = new Face(64, 64, 8, 8, 8, 8, HUMANOID_HAT, null);
		Face babyZombie = new Face(64, 64, 9, 9, 6, 6, BABY_ZOMBIE_HAT, null);
		for (EntityType<?> type : new EntityType<?>[] {EntityTypes.ZOMBIE, EntityTypes.HUSK, EntityTypes.DROWNED}) {
			FACES.put(type, new Faces(zombie, babyZombie));
		}
		FACES.put(EntityTypes.ZOMBIE_VILLAGER, new Faces(
			new Face(64, 64, 8, 8, 8, 10, VILLAGER_HAT, VILLAGER_NOSE),
			new Face(64, 64, 7, 7, 8, 8, new Piece(7, 38, 8, 8, 0, 0), null)));
		Face skeleton = new Face(64, 32, 8, 8, 8, 8, HUMANOID_HAT, null);
		//? if >=1.21 {
		for (EntityType<?> type : new EntityType<?>[] {EntityTypes.SKELETON, EntityTypes.STRAY, EntityTypes.WITHER_SKELETON, EntityTypes.BOGGED}) {
		//?} else {
		/*// The bogged came in 1.21.
		for (EntityType<?> type : new EntityType<?>[] {EntityTypes.SKELETON, EntityTypes.STRAY, EntityTypes.WITHER_SKELETON}) {
		*///?}
			FACES.put(type, new Faces(skeleton, null));
		}
		FACES.put(EntityTypes.CREEPER, new Faces(new Face(64, 32, 8, 8, 8, 8), null));
		Face spider = new Face(64, 32, 40, 12, 8, 8);
		FACES.put(EntityTypes.SPIDER, new Faces(spider, null));
		FACES.put(EntityTypes.CAVE_SPIDER, new Faces(spider, null));
		FACES.put(EntityTypes.ENDERMAN, new Faces(new Face(64, 32, 8, 8, 8, 8), null));
		FACES.put(EntityTypes.WITCH, new Faces(new Face(64, 128, 8, 8, 8, 10, null, VILLAGER_NOSE), null));
		FACES.put(EntityTypes.BLAZE, new Faces(new Face(64, 32, 8, 8, 8, 8), null));
		// Piglin snouts: a 4x4 box from the face's middle, rows 4 to 8 of 8.
		Face piglin = new Face(64, 64, 8, 8, 10, 8, null, new Piece(32, 2, 4, 4, 3, 4));
		Face babyPiglin = new Face(64, 64, 7, 7, 9, 6, null, new Piece(22, 31, 3, 3, 3, 3));
		FACES.put(EntityTypes.PIGLIN, new Faces(piglin, babyPiglin));
		FACES.put(EntityTypes.PIGLIN_BRUTE, new Faces(piglin, null));
		FACES.put(EntityTypes.ZOMBIFIED_PIGLIN, new Faces(piglin, babyPiglin));
		Face illager = new Face(64, 64, 8, 8, 8, 10, null, VILLAGER_NOSE);
		for (EntityType<?> type : new EntityType<?>[] {EntityTypes.PILLAGER, EntityTypes.VINDICATOR, EntityTypes.EVOKER}) {
			FACES.put(type, new Faces(illager, null));
		}
		// The warden's head without the tendrils either side of it: with them the picture is 48 wide,
		// too big for ModelFaces to take as a face, and the head a third of it.
		FACES.put(EntityTypes.WARDEN, new Faces(new Face(128, 128, 10, 42, 16, 16), null));
		FACES.put(EntityTypes.RAVAGER, new Faces(new Face(128, 128, 16, 16, 16, 20), null));
		FACES.put(EntityTypes.VILLAGER, new Faces(
			new Face(64, 64, 8, 8, 8, 10, VILLAGER_HAT, VILLAGER_NOSE),
			new Face(64, 64, 7, 7, 8, 8, new Piece(7, 37, 8, 8, 0, 0), null)));
		FACES.put(EntityTypes.WANDERING_TRADER, new Faces(new Face(64, 64, 8, 8, 8, 10, VILLAGER_HAT, VILLAGER_NOSE), null));
		FACES.put(EntityTypes.IRON_GOLEM, new Faces(new Face(128, 128, 8, 8, 8, 10, null, VILLAGER_NOSE), null));
		// Cow muzzles sit under the eyes, rows 5 to 8 of 8; a calf's at rows 3 to 6 of 6.
		Faces cow = new Faces(COW, new Face(64, 64, 5, 23, 6, 6, null, new Piece(13, 30, 4, 3, 1, 3)));
		FACES.put(EntityTypes.COW, cow);
		FACES.put(EntityTypes.MOOSHROOM, cow);
		// The pig's snout covers the middle of its face, rows 4 to 7 of 8.
		//? if >=1.21.5 {
		FACES.put(EntityTypes.PIG, new Faces(new Face(64, 64, 8, 8, 8, 8, null, new Piece(17, 17, 4, 3, 2, 4)), new Face(32, 32, 6, 21, 7, 6)));
		//?} else {
		/*// The pig model before 1.21.5: the same head and snout boxes in a 64 x 32 texture.
		FACES.put(EntityTypes.PIG, new Faces(new Face(64, 32, 8, 8, 8, 8, null, new Piece(17, 17, 4, 3, 2, 4)), null));
		*///?}
		FACES.put(EntityTypes.SHEEP, new Faces(new Face(64, 32, 8, 8, 6, 6), new Face(64, 32, 5, 5, 5, 5)));
		// The chicken's beak is across rows 2 to 4 of its 6-pixel-tall face.
		FACES.put(EntityTypes.CHICKEN, new Faces(new Face(64, 32, 3, 3, 4, 6, null, new Piece(16, 2, 4, 2, 0, 2)), new Face(16, 16, 4, 4, 4, 4)));
		FACES.put(EntityTypes.WOLF, new Faces(new Face(64, 32, 4, 4, 6, 6), new Face(32, 32, 5, 17, 6, 5)));
		FACES.put(EntityTypes.CAT, new Faces(new Face(64, 32, 5, 5, 5, 4), new Face(32, 32, 4, 4, 5, 4)));
		FACES.put(EntityTypes.FOX, new Faces(new Face(48, 32, 7, 11, 8, 6, null, new Piece(9, 21, 4, 2, 2, 4)), new Face(32, 32, 5, 5, 6, 5)));
		//? if >=26.1 {
		FACES.put(EntityTypes.RABBIT, new Faces(new Face(64, 64, 5, 21, 5, 5), new Face(32, 32, 4, 4, 5, 4)));
		//?} else {
		/*// The rabbit model before 26.1: head box at texOffs(32, 0), 5 x 4 x 5, in a 64 x 32 texture.
		FACES.put(EntityType.RABBIT, new Faces(new Face(64, 32, 37, 5, 5, 4), null));
		*///?}
		FACES.put(EntityTypes.POLAR_BEAR, new Faces(new Face(128, 64, 7, 7, 7, 7), new Face(64, 64, 4, 4, 6, 5)));
		FACES.put(EntityTypes.PANDA, new Faces(new Face(64, 64, 9, 15, 13, 10, null, new Piece(47, 18, 7, 5, 3, 5)), new Face(64, 64, 5, 5, 7, 6)));
		FACES.put(EntityTypes.ALLAY, new Faces(new Face(32, 32, 5, 5, 5, 5), null));
		// The breeze came in 1.21.
		//? if >=1.21 {
		FACES.put(EntityTypes.BREEZE, new Faces(new Face(32, 32, 8, 8, 8, 8), null));
		//?}
		//? if >=1.21.2 {
		FACES.put(EntityTypes.CREAKING, new Faces(new Face(64, 64, 6, 6, 6, 10), null));
		//?}
		FACES.put(EntityTypes.DOLPHIN, new Faces(new Face(64, 64, 6, 6, 8, 7), new Face(64, 64, 4, 4, 6, 5)));
		FACES.put(EntityTypes.BEE, new Faces(new Face(64, 64, 10, 10, 7, 7), new Face(32, 32, 5, 5, 4, 4)));
		FACES.put(EntityTypes.AXOLOTL, new Faces(new Face(64, 64, 5, 6, 8, 5), new Face(32, 32, 4, 12, 6, 3)));
		FACES.put(EntityTypes.STRIDER, new Faces(new Face(64, 128, 16, 16, 16, 14), new Face(32, 32, 8, 8, 7, 7)));
	}

	private MobFaces() {
	}

	/** Whether this entity has a face icon; if not the radar draws a dot. */
	public static boolean has(Entity entity) {
		return face(entity) != null;
	}

	/** Whether this entity's face can be drawn now: it has one, and its renderer gives a texture. For tests. */
	public static boolean canDraw(Entity entity) {
		return face(entity) != null && looked(entity).texture() != null;
	}

	/**
	 * The face this entity is drawn with, as {@code "<texture width>x<texture height> <w>x<h>"} and
	 * then {@code " | u,v wxh at x,y"} for each rectangle, or null if it has none. For tests.
	 */
	public static @Nullable String describe(Entity entity) {
		return describe(face(entity));
	}

	/** The face {@link ModelFaces} reads off this entity's model, described as {@link #describe(Entity)} does. For tests. */
	public static @Nullable String describeFromModel(Entity entity) {
		return describe(looked(entity).modelFace());
	}

	private static @Nullable String describe(@Nullable Face face) {
		if (face == null) {
			return null;
		}
		StringBuilder out = new StringBuilder().append(face.texW()).append('x').append(face.texH()).append(' ').append(face.w()).append('x').append(face.h());
		for (Piece p : face.pieces()) {
			out.append(" | ").append(p.u()).append(',').append(p.v()).append(' ').append(p.w()).append('x').append(p.h())
				.append(" at ").append(p.dx()).append(',').append(p.dy()).append(p.mirrored() ? " mirrored" : "");
		}
		return out.toString();
	}

	/** Draws every mob with the face read off its model, the listed ones too, to compare them. For tests. */
	public static volatile boolean modelOnly;
	/** Off, mobs that aren't listed are dots, as before faces were read off models. For tests. */
	public static volatile boolean fromModels = true;

	private static @Nullable Face face(Entity entity) {
		Faces faces = FACES.get(entity.getType());
		if (faces == null || modelOnly || !looked(entity).vanillaUvs()) {
			return fromModels ? looked(entity).modelFace() : null;
		}
		//? if >=26.1 {
		Face face = entity instanceof LivingEntity living && living.isBaby() ? faces.baby() : faces.adult();
		//?} else {
		/*// Before 26.1 a baby is its adult model scaled down, drawn with the adult texture, so it
		// has the adult's face.
		Face face = faces.adult();
		*///?}
		return face == COW && coldCow(entity) ? COLD_COW : face;
	}

	/**
	 * The resource pack ID whose texture pixels this entity's face is drawn from, or null if it has
	 * no texture. For tests.
	 */
	public static @Nullable String textureSource(Entity entity) {
		Looked looked = looked(entity);
		if (looked.fallback() != null) {
			return looked.fallback().packId();
		}
		Identifier texture = looked.texture();
		if (texture == null) {
			return null;
		}
		return Minecraft.getInstance().getResourceManager().getResource(texture).map(Resource::sourcePackId).orElse(null);
	}

	/** Clears cached textures and re-indexes CEM model packs; runs on the render thread on resource reload. */
	static void reload(ResourceManager manager) {
		TEXTURES.clear();
		ModelFaces.clear();
		for (Optional<FallbackTexture> fallback : FALLBACK_TEXTURES.values()) {
			fallback.ifPresent(FallbackTexture::close);
		}
		FALLBACK_TEXTURES.clear();
		fallbackBytes = 0;
		indexCem(manager);
	}

	private record JemEntry(Identifier id, Resource resource, int order, boolean emfDir) {
	}

	private static void indexCem(ResourceManager manager) {
		Map<String, Integer> order = new HashMap<>();
		int[] idx = {0};
		manager.listPacks().forEach(pack -> order.putIfAbsent(pack.packId(), idx[0]++));
		// Group optifine/cem and emf/cem stacks by logical CEM path (<ns>:<rel>) so EMF's directory
		// precedence (emf/cem over optifine/cem) decides the single winning .jem per model file.
		Map<String, List<JemEntry>> byFile = new HashMap<>();
		for (int d = 0; d < 2; d++) {
			String dir = d == 0 ? "optifine/cem" : "emf/cem";
			boolean emfDir = d == 1;
			for (Map.Entry<Identifier, List<Resource>> entry : manager.listResourceStacks(dir, id -> id.getPath().endsWith(".jem")).entrySet()) {
				String path = entry.getKey().getPath();
				String rel = path.substring(dir.length() + 1, path.length() - ".jem".length());
				if (rel.isEmpty()) {
					continue;
				}
				String fileKey = entry.getKey().getNamespace() + ":" + rel;
				List<JemEntry> list = byFile.computeIfAbsent(fileKey, k -> new ArrayList<>());
				for (Resource resource : entry.getValue()) {
					int packIdx = orderOf(order, resource.sourcePackId());
					if (packIdx != Integer.MAX_VALUE) {
						list.add(new JemEntry(entry.getKey(), resource, packIdx, emfDir));
					}
				}
			}
		}
		Map<String, CemRule> cem = new HashMap<>();
		for (Map.Entry<String, List<JemEntry>> entry : byFile.entrySet()) {
			List<JemEntry> entries = entry.getValue();
			if (entries.isEmpty()) {
				continue;
			}
			// EMF checks emf/cem before optifine/cem; within the winning directory, the highest pack wins.
			JemEntry winning = null;
			for (JemEntry candidate : entries) {
				if (winning == null
					|| candidate.emfDir() && !winning.emfDir()
					|| candidate.emfDir() == winning.emfDir() && candidate.order() >= winning.order()) {
					winning = candidate;
				}
			}
			// Only an active winning .jem that replaces model geometry (not empty, animation-only,
			// additive attach:true, or neutralized by a higher pack / emf/cem) invalidates vanilla head UVs.
			if (winning == null || !replacesGeometry(manager, winning.id(), winning.resource())) {
				continue;
			}
			Set<String> packs = new HashSet<>();
			packs.add(winning.resource().sourcePackId());
			for (JemEntry other : entries) {
				if (other != winning && replacesGeometry(manager, other.id(), other.resource())) {
					packs.add(other.resource().sourcePackId());
				}
			}
			String fileKey = entry.getKey();
			int colon = fileKey.indexOf(':');
			String ns = fileKey.substring(0, colon);
			String rel = fileKey.substring(colon + 1);
			int slash = rel.indexOf('/');
			if (slash < 0) {
				recordCem(cem, ns + ":" + rel, winning.order(), packs);
				String base = stripTrailingDigits(rel);
				if (base != null) {
					recordCem(cem, ns + ":" + base, winning.order(), packs);
				}
			} else {
				String first = rel.substring(0, slash);
				String last = rel.substring(rel.lastIndexOf('/') + 1);
				// Covers both optifine/cem/<mob>/<mob>2.jem and optifine/cem/<modid>/<mob>.jem.
				if (!first.isEmpty()) {
					recordCem(cem, ns + ":" + first, winning.order(), packs);
				}
				if (!first.isEmpty() && !last.isEmpty()) {
					recordCem(cem, first + ":" + last, winning.order(), packs);
					String base = stripTrailingDigits(last);
					if (base != null) {
						recordCem(cem, first + ":" + base, winning.order(), packs);
					}
				}
			}
		}
		packOrder = Map.copyOf(order);
		cemRules = Map.copyOf(cem);
		cemIndexed = true;
	}

	/**
	 * Whether a CEM {@code .jem} file replaces vanilla model geometry rather than only adding
	 * animations or {@code "attach": true} parts on top of the vanilla boxes.
	 */
	private static boolean replacesGeometry(ResourceManager manager, Identifier jemId, Resource resource) {
		try (Reader reader = resource.openAsReader()) {
			JsonElement root = JsonParser.parseReader(reader);
			if (!root.isJsonObject()) {
				return false;
			}
			JsonElement models = root.getAsJsonObject().get("models");
			if (models == null || !models.isJsonArray()) {
				return false;
			}
			for (JsonElement element : models.getAsJsonArray()) {
				if (!element.isJsonObject()) {
					continue;
				}
				JsonObject part = element.getAsJsonObject();
				JsonElement attach = part.get("attach");
				if (attach != null && attach.isJsonPrimitive() && attach.getAsBoolean()) {
					continue;
				}
				if (hasPartGeometry(part)) {
					return true;
				}
				JsonElement modelRef = part.get("model");
				if (modelRef != null && modelRef.isJsonPrimitive() && jpmHasGeometry(manager, jemId, modelRef.getAsString())) {
					return true;
				}
			}
		} catch (IOException | RuntimeException e) {
			return false;
		}
		return false;
	}

	private static boolean hasPartGeometry(JsonObject part) {
		return nonEmptyArray(part.get("boxes"))
			|| nonEmptyArray(part.get("submodels"))
			|| part.get("submodel") instanceof JsonObject;
	}

	private static boolean jpmHasGeometry(ResourceManager manager, Identifier jemId, String ref) {
		if (ref.isEmpty()) {
			return false;
		}
		String file = ref.endsWith(".jpm") ? ref : ref + ".jpm";
		String jemPath = jemId.getPath();
		int slash = jemPath.lastIndexOf('/');
		String resolved = slash >= 0 ? jemPath.substring(0, slash + 1) + file : file;
		Identifier jpmId = Identifier.tryBuild(jemId.getNamespace(), resolved);
		if (jpmId == null) {
			return false;
		}
		Optional<Resource> jpm = manager.getResource(jpmId);
		if (jpm.isEmpty()) {
			return false;
		}
		try (Reader reader = jpm.get().openAsReader()) {
			JsonElement root = JsonParser.parseReader(reader);
			return root.isJsonObject() && hasPartGeometry(root.getAsJsonObject());
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private static boolean nonEmptyArray(@Nullable JsonElement element) {
		return element instanceof JsonArray array && !array.isEmpty();
	}

	private static void recordCem(Map<String, CemRule> cem, String key, int winningOrder, Set<String> packs) {
		CemRule previous = cem.get(key);
		if (previous == null) {
			cem.put(key, new CemRule(winningOrder, Set.copyOf(packs)));
		} else {
			Set<String> merged = new HashSet<>(previous.cemPacks());
			merged.addAll(packs);
			cem.put(key, new CemRule(Math.min(previous.winningOrder(), winningOrder), Set.copyOf(merged)));
		}
	}

	private static @Nullable String stripTrailingDigits(String name) {
		int end = name.length();
		while (end > 0 && Character.isDigit(name.charAt(end - 1))) {
			end--;
		}
		return end > 0 && end < name.length() ? name.substring(0, end) : null;
	}

	private static int orderOf(Map<String, Integer> order, String packId) {
		Integer direct = order.get(packId);
		if (direct != null) {
			return direct;
		}
		// Fabric groups bundled mod packs under "fabric" and Forge under "mod_resources", while
		// individual resources can report the mod's own ID.
		Integer grouped = order.get("fabric");
		if (grouped == null) {
			grouped = order.get("mod_resources");
		}
		return grouped != null && !packId.startsWith("file/") ? grouped : Integer.MAX_VALUE;
	}

	/**
	 * Draws an entity's face centred on (x, y), fitted in a square {@code size} across, keeping
	 * the face's proportions. Returns false if it has no face icon.
	 */
	public static boolean draw(IconBatch icons, Entity entity, float x, float y, float size, int color) {
		Face face = face(entity);
		Looked looked = face == null ? null : looked(entity);
		if (face == null || looked == null || looked.texture() == null) {
			return false;
		}
		float scale = size / Math.max(face.w(), face.h());
		float w = face.w() * scale;
		float h = face.h() * scale;
		GuiGraphicsExtractor graphics = icons.graphics();
		graphics.pose().pushMatrix();
		graphics.pose().translate(x - w / 2, y - h / 2);
		graphics.pose().scale(scale);
		blitFace(icons, looked.texture(), looked.fallback(), face, tinted(entity, color));
		graphics.pose().popMatrix();
		return true;
	}

	/**
	 * Draws an entity's face as pixel art centred on (x, y), about {@code size} GUI pixels across:
	 * each texel a whole number of screen pixels, with a one-texel outline and a drop shadow.
	 * Returns false if it has no face icon.
	 */
	public static boolean drawPixel(IconBatch icons, Entity entity, float x, float y, float size, int color, int outline, int alpha) {
		Face face = face(entity);
		Looked looked = face == null ? null : looked(entity);
		if (face == null || looked == null || looked.texture() == null) {
			return false;
		}
		float texel = Radar.texel(size, Math.max(face.w(), face.h()));
		Radar.pixelFrame(icons, x, y, face.w(), face.h(), texel, outline, alpha);
		blitFace(icons, looked.texture(), looked.fallback(), face, tinted(entity, color));
		GuiGraphicsExtractor graphics = icons.graphics();
		graphics.pose().popMatrix();
		return true;
	}

	private static void blitFace(IconBatch icons, Identifier texture, @Nullable FallbackTexture fallback, Face face, int color) {
		if (fallback == null) {
			for (Piece p : face.pieces()) {
				icons.blit(texture, p.dx(), p.dy(), p.u(), p.v(), p.w(), p.h(), face.texW(), face.texH(), color, p.mirrored());
			}
			return;
		}
		float scaleU = (float) fallback.width() / fallback.edge();
		float scaleV = (float) fallback.height() / fallback.edge();
		for (Piece p : face.pieces()) {
			float u0 = (float) (p.mirrored() ? p.u() + p.w() : p.u()) / face.texW() * scaleU;
			float u1 = (float) (p.mirrored() ? p.u() : p.u() + p.w()) / face.texW() * scaleU;
			float v0 = (float) p.v() / face.texH() * scaleV;
			float v1 = (float) (p.v() + p.h()) / face.texH() * scaleV;
			icons.rect(fallback.texture(), Sampling.CLAMP_CRISP, p.dx(), p.dy(), p.dx() + p.w(), p.dy() + p.h(), u0, v0, u1, v1, color);
		}
	}

	/**
	 * The colour to draw a face in: a tropical fish's texture is white, and the game colours it with
	 * the fish's own base colour. Its pattern, a layer of its own, isn't drawn.
	 */
	private static int tinted(Entity entity, int color) {
		if (!(entity instanceof net.minecraft.world.entity.animal.fish.TropicalFish fish)) {
			return color;
		}
		//? if >=26.4 {
		int tint = net.minecraft.util.CommonColors.TEXTURE_TINT_COLORS.pick(fish.getBaseColor());
		//?} else if >=1.21 {
		/*int tint = fish.getBaseColor().getTextureDiffuseColor();
		*///?} else {
		/*float[] rgb = fish.getBaseColor().getTextureDiffuseColors();
		int tint = Math.round(rgb[0] * 255) << 16 | Math.round(rgb[1] * 255) << 8 | Math.round(rgb[2] * 255);
		*///?}
		int r = (color >> 16 & 0xFF) * (tint >> 16 & 0xFF) / 255;
		int g = (color >> 8 & 0xFF) * (tint >> 8 & 0xFF) / 255;
		int b = (color & 0xFF) * (tint & 0xFF) / 255;
		return color & 0xFF000000 | r << 16 | g << 8 | b;
	}

	/** Cold cows use a different model, with the muzzle elsewhere in the texture. */
	private static boolean coldCow(Entity entity) {
		//? if >=1.21.5 {
		return entity instanceof net.minecraft.world.entity.animal.cow.Cow cow
			&& cow.getVariant().value().modelAndTexture().model() == net.minecraft.world.entity.animal.cow.CowVariant.ModelType.COLD;
		//?} else {
		/*// Cow variants came in 1.21.5.
		return false;
		*///?}
	}

	/**
	 * The texture the game draws this entity with, from its renderer. Also what Xaero's icon files
	 * name a mob's variants by ({@link XaeroRadarIcons}).
	 */
	static @Nullable Identifier texture(Entity entity) {
		return looked(entity).texture();
	}

	/** The texture the game draws this entity with, and the face read off its model. */
	private static Looked looked(Entity entity) {
		Looked looked = TEXTURES.get(entity);
		int age = entity.tickCount;
		boolean baby = entity instanceof LivingEntity living && living.isBaby();
		if (looked == null || age - looked.age() >= REFRESH_TICKS || age < looked.age() || baby != looked.baby()) {
			looked = lookUp(entity, age, baby);
			TEXTURES.put(entity, looked);
		}
		return looked;
	}

	//? if >=1.21.2 {
	/** AgeableMobRenderer's adult and baby models, or null if they can't be read. */
	private static java.lang.reflect.@Nullable Field @Nullable [] ageableModels;
	private static boolean ageableModelsLooked;

	/**
	 * The model an ageable mob's renderer draws it with. Renderers that keep an adult's and a
	 * baby's model only switch between them as they draw, so their current model is whichever
	 * they drew last.
	 */
	@SuppressWarnings("rawtypes")
	private static @Nullable Model ageableModel(LivingEntityRenderer renderer, boolean baby) {
		if (!ageableModelsLooked) {
			ageableModelsLooked = true;
			// Its two model fields, adult then baby as declared; their names depend on the mappings, their order doesn't.
			List<java.lang.reflect.Field> fields = new java.util.ArrayList<>();
			for (java.lang.reflect.Field field : net.minecraft.client.renderer.entity.AgeableMobRenderer.class.getDeclaredFields()) {
				if (!java.lang.reflect.Modifier.isStatic(field.getModifiers()) && Model.class.isAssignableFrom(field.getType())) {
					fields.add(field);
				}
			}
			try {
				for (java.lang.reflect.Field field : fields) {
					field.setAccessible(true);
				}
				ageableModels = fields.size() == 2 ? fields.toArray(new java.lang.reflect.Field[0]) : null;
			} catch (RuntimeException e) {
				ageableModels = null;
			}
		}
		if (ageableModels == null) {
			// A face off the wrong age's model would be cut from the wrong places: a dot instead.
			return null;
		}
		try {
			return (Model) ageableModels[baby ? 1 : 0].get(renderer);
		} catch (ReflectiveOperationException e) {
			return null;
		}
	}
	//?}

	/** Each renderer class's own model fields, beyond the one every living-entity renderer has. */
	private static final Map<Class<?>, List<java.lang.reflect.Field>> MODEL_FIELDS = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * The face read off the model a renderer draws a mob with. A renderer can keep other models it
	 * switches to as it draws (a sulfur cube's small one, a mod's baby model), and which one is this
	 * mob's isn't known until then. Those named for babies (baby, small, child) count for babies,
	 * the rest for adults, and the face is only used if all of this mob's age's models agree.
	 */
	@SuppressWarnings("rawtypes")
	private static @Nullable Face modelFace(LivingEntityRenderer renderer, Entity entity, boolean baby, @Nullable Object state, boolean useEmfVanilla) {
		Model fish = fishModel(renderer, entity);
		if (fish != null) {
			return ModelFaces.of(fish, state, useEmfVanilla);
		}
		//? if >=1.21.2 {
		if (renderer instanceof net.minecraft.client.renderer.entity.AgeableMobRenderer) {
			Model model = ageableModel(renderer, baby);
			return model == null ? null : ModelFaces.of(model, state, useEmfVanilla);
		}
		//?}
		Model current = renderer.getModel();
		List<Model> models = new java.util.ArrayList<>(List.of(current));
		List<Boolean> forBabies = new java.util.ArrayList<>(List.of(babyName(current.getClass().getSimpleName())));
		for (java.lang.reflect.Field field : MODEL_FIELDS.computeIfAbsent(renderer.getClass(), MobFaces::modelFields)) {
			Object other;
			try {
				other = field.get(renderer);
			} catch (ReflectiveOperationException | RuntimeException e) {
				return null;
			}
			if (!(other instanceof Model model)) {
				continue;
			}
			boolean babyField = babyName(field.getName()) || babyName(model.getClass().getSimpleName());
			int at = models.indexOf(model);
			if (at >= 0) {
				forBabies.set(at, forBabies.get(at) || babyField);
			} else {
				models.add(model);
				forBabies.add(babyField);
			}
		}
		boolean sorted = forBabies.contains(baby);
		// A head read off one model beats a whole mob read off another, which has no head to read.
		Face head = null;
		Face whole = null;
		boolean headsDiffer = false;
		boolean wholesDiffer = false;
		for (int i = 0; i < models.size(); i++) {
			if (sorted && forBabies.get(i) != baby) {
				continue;
			}
			Face read = ModelFaces.of(models.get(i), state, useEmfVanilla);
			if (read == null) {
				continue;
			}
			if (read.whole()) {
				wholesDiffer |= whole != null && !whole.equals(read);
				whole = read;
			} else {
				headsDiffer |= head != null && !head.equals(read);
				head = read;
			}
		}
		if (head != null) {
			return headsDiffer ? null : head;
		}
		return wholesDiffer ? null : whole;
	}

	/**
	 * The model a pufferfish or tropical fish is drawn with. Their renderers keep one model per puff
	 * size or body shape, with different faces, and switch to this fish's as they draw it, so the
	 * one they hold is the last fish's. Null for other renderers.
	 */
	@SuppressWarnings("rawtypes")
	private static @Nullable Model fishModel(LivingEntityRenderer renderer, Entity entity) {
		if (renderer instanceof dev.diorama.mixin.PufferfishRendererAccessor puffer && entity instanceof net.minecraft.world.entity.animal.fish.Pufferfish fish) {
			return switch (fish.getPuffState()) {
				case 0 -> puffer.diorama$small();
				case 1 -> puffer.diorama$mid();
				default -> puffer.diorama$big();
			};
		}
		if (renderer instanceof dev.diorama.mixin.TropicalFishRendererAccessor tropical && entity instanceof net.minecraft.world.entity.animal.fish.TropicalFish fish) {
			//? if >=1.21.5 {
			net.minecraft.world.entity.animal.fish.TropicalFish.Base shape = fish.getPattern().base();
			//?} else {
			/*net.minecraft.world.entity.animal.fish.TropicalFish.Base shape = fish.getVariant().base();
			*///?}
			return shape == net.minecraft.world.entity.animal.fish.TropicalFish.Base.SMALL ? tropical.diorama$small() : tropical.diorama$large();
		}
		return null;
	}

	private static boolean babyName(String name) {
		String lower = name.toLowerCase(java.util.Locale.ROOT);
		return lower.contains("baby") || lower.contains("small") || lower.contains("child");
	}

	private static List<java.lang.reflect.Field> modelFields(Class<?> type) {
		List<java.lang.reflect.Field> fields = new java.util.ArrayList<>();
		for (Class<?> c = type; c != null && c != LivingEntityRenderer.class; c = c.getSuperclass()) {
			for (java.lang.reflect.Field field : c.getDeclaredFields()) {
				if (!java.lang.reflect.Modifier.isStatic(field.getModifiers()) && Model.class.isAssignableFrom(field.getType())) {
					try {
						field.setAccessible(true);
						fields.add(field);
					} catch (RuntimeException e) {
						// Unreadable: left out.
					}
				}
			}
		}
		return List.copyOf(fields);
	}

	/**
	 * Result of checking an entity's active texture against active CEM rules: {@code fallback} is
	 * the pre-CEM texture to draw when the active texture is tainted, and {@code vanillaUvs} is
	 * true when the drawn texture (active or fallback) matches vanilla UVs rather than a CEM-only
	 * texture with no pre-CEM counterpart.
	 */
	private record TextureFallback(@Nullable FallbackTexture fallback, boolean vanillaUvs) {
		static final TextureFallback UNTAINTED = new TextureFallback(null, true);
		static final TextureFallback TAINTED_NO_FALLBACK = new TextureFallback(null, false);
	}

	/**
	 * If a CEM model pack (like Fresh Animations) overrides this entity's model and the active
	 * texture comes from that pack or a compatibility pack stacked above it, loads the highest
	 * texture strictly below the CEM pack so the vanilla/base texture pack's eyes still show.
	 */
	private static TextureFallback resolveFallback(Entity entity, @Nullable Identifier texture, boolean baby) {
		if (texture == null) {
			return TextureFallback.UNTAINTED;
		}
		ResourceManager manager = Minecraft.getInstance().getResourceManager();
		if (!cemIndexed) {
			indexCem(manager);
		}
		if (cemRules.isEmpty()) {
			return TextureFallback.UNTAINTED;
		}
		List<CemRule> rules = matchingCemRules(entity, texture, baby);
		if (rules.isEmpty()) {
			return TextureFallback.UNTAINTED;
		}
		List<Resource> stack = manager.getResourceStack(texture);
		if (stack.isEmpty()) {
			return TextureFallback.UNTAINTED;
		}
		Resource top = stack.get(stack.size() - 1);
		if (!tainted(rules, top.sourcePackId())) {
			return TextureFallback.UNTAINTED;
		}
		for (int i = stack.size() - 2; i >= 0; i--) {
			Resource candidate = stack.get(i);
			if (!tainted(rules, candidate.sourcePackId())) {
				FallbackTexture loaded = loadFallback(texture, candidate);
				if (loaded != null) {
					return new TextureFallback(loaded, true);
				}
			}
		}
		return TextureFallback.TAINTED_NO_FALLBACK;
	}

	private static boolean tainted(List<CemRule> rules, String packId) {
		int order = orderOf(packOrder, packId);
		for (CemRule rule : rules) {
			if (rule.taints(order, packId)) {
				return true;
			}
		}
		return false;
	}

	private static List<CemRule> matchingCemRules(Entity entity, Identifier texture, boolean baby) {
		Identifier mob = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
		String ns = mob.getNamespace();
		String path = mob.getPath();
		List<CemRule> out = new ArrayList<>(4);
		addRule(out, ns + ":" + path);
		if (baby) {
			addRule(out, ns + ":" + path + "_baby");
		}
		String texPath = texture.getPath();
		if (texPath.contains("cold")) {
			addRule(out, ns + ":cold_" + path);
			if (baby) {
				addRule(out, ns + ":cold_" + path + "_baby");
			}
		} else if (texPath.contains("warm")) {
			addRule(out, ns + ":warm_" + path);
			if (baby) {
				addRule(out, ns + ":warm_" + path + "_baby");
			}
		} else {
			addRule(out, ns + ":temperate_" + path);
			if (baby) {
				addRule(out, ns + ":temperate_" + path + "_baby");
			}
		}
		if (ns.equals("minecraft")) {
			if (entity instanceof net.minecraft.world.entity.animal.fish.Pufferfish fish) {
				addRule(out, switch (fish.getPuffState()) {
					case 0 -> "minecraft:puffer_fish_small";
					case 1 -> "minecraft:puffer_fish_medium";
					default -> "minecraft:puffer_fish_big";
				});
			} else if (entity instanceof net.minecraft.world.entity.animal.fish.TropicalFish fish) {
				//? if >=1.21.5 {
				net.minecraft.world.entity.animal.fish.TropicalFish.Base shape = fish.getPattern().base();
				//?} else {
				/*net.minecraft.world.entity.animal.fish.TropicalFish.Base shape = fish.getVariant().base();
				*///?}
				addRule(out, shape == net.minecraft.world.entity.animal.fish.TropicalFish.Base.SMALL
					? "minecraft:tropical_fish_a"
					: "minecraft:tropical_fish_b");
			}
		}
		return out;
	}

	private static void addRule(List<CemRule> out, String key) {
		CemRule rule = cemRules.get(key);
		if (rule != null) {
			out.add(rule);
		}
	}

	private static @Nullable FallbackTexture loadFallback(Identifier location, Resource resource) {
		FallbackKey key = new FallbackKey(location, resource.sourcePackId());
		Optional<FallbackTexture> cached = FALLBACK_TEXTURES.get(key);
		if (cached != null) {
			return cached.orElse(null);
		}
		FallbackTexture loaded = null;
		long budget = "vanilla".equals(resource.sourcePackId()) ? MAX_FALLBACK_BYTES : MAX_FALLBACK_BYTES - VANILLA_RESERVE_BYTES;
		try (InputStream in = resource.open(); NativeImage image = NativeImage.read(in)) {
			int width = image.getWidth();
			int height = image.getHeight();
			int edge = Math.max(width, height);
			long bytes = (long) edge * edge * 4L;
			if (width > 0 && height > 0 && edge <= MAX_FALLBACK_EDGE && fallbackBytes + bytes <= budget) {
				int[] abgr = new int[edge * edge];
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						//? if >=1.21.2 {
						int argb = image.getPixel(x, y);
						abgr[y * edge + x] = (argb & 0xFF00FF00) | (argb >> 16 & 0xFF) | (argb & 0xFF) << 16;
						//?} else {
						/*abgr[y * edge + x] = image.getPixelRGBA(x, y);
						*///?}
					}
				}
				MapTexture mapTexture = MapTexture.create("diorama mob face " + location, edge, 1);
				try {
					mapTexture.write(0, 0, 0, edge, abgr);
				} catch (RuntimeException e) {
					mapTexture.close();
					throw e;
				}
				fallbackBytes += bytes;
				loaded = new FallbackTexture(mapTexture, resource.sourcePackId(), width, height, edge);
			}
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.warn("Couldn't read mob face texture {} from {}", location, resource.sourcePackId(), e);
		}
		FALLBACK_TEXTURES.put(key, Optional.ofNullable(loaded));
		return loaded;
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static Looked lookUp(Entity entity, int age, boolean baby) {
		//? if >=1.21.2 {
		// Only living-entity renderers say which texture they use; others, such as GeckoLib's, don't.
		EntityRenderer<?, ?> renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(entity);
		if (!(renderer instanceof LivingEntityRenderer living)) {
			return new Looked(null, null, null, true, age, baby);
		}
		try {
			LivingEntityRenderState state = (LivingEntityRenderState) ((LivingEntityRenderer) living).createRenderState((LivingEntity) entity, 1.0F);
			Identifier texture = ((LivingEntityRenderer) living).getTextureLocation(state);
			TextureFallback fallback = resolveFallback(entity, texture, baby);
			return new Looked(texture, fallback.fallback(), modelFace(living, entity, baby, state, fallback.vanillaUvs()), fallback.vanillaUvs(), age, baby);
		} catch (RuntimeException e) {
			return new Looked(null, null, null, true, age, baby);
		}
		//?} else {
		/*// Renderers had no render state yet, and every one, GeckoLib's too, said which texture it
		// draws an entity with. Only living-entity renderers have a model to read a face off.
		EntityRenderer<?> renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(entity);
		try {
			Identifier texture = ((EntityRenderer) renderer).getTextureLocation(entity);
			TextureFallback fallback = resolveFallback(entity, texture, baby);
			Face face = renderer instanceof LivingEntityRenderer living ? modelFace(living, entity, baby, null, fallback.vanillaUvs()) : null;
			return new Looked(texture, fallback.fallback(), face, fallback.vanillaUvs(), age, baby);
		} catch (RuntimeException e) {
			return new Looked(null, null, null, true, age, baby);
		}
		*///?}
	}
}
