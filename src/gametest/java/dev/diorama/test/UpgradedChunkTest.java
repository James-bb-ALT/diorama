//? if >=26.4 {
package dev.diorama.test;

import dev.diorama.data.ChunkTags;
import dev.diorama.data.SavedChunk;
import dev.diorama.mixin.ChunkMapInvoker;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.Holder;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.PalettedContainerRO;

// A chunk a world saved before 26.4, read from the save as the map reads one (upgraded-chunk).
// 26.4's upgrade leaves every such chunk at the noise_biomes step, with the step it had reached in
// its retrogen and its biomes as 4-block cells, until the game next loads it. The map still draws
// it, with its biomes.
final class UpgradedChunkTest {
	// 26.3's data version.
	private static final int DATA_VERSION_26_3 = 5023;

	private UpgradedChunkTest() {
	}

	static void run(TestSingleplayerContext world) {
		String problem = world.getServer().computeOnServer(server -> {
			ServerLevel level = server.overworld();
			int section = 4;
			CompoundTag saved = new CompoundTag();
			saved.putInt("DataVersion", DATA_VERSION_26_3);
			saved.putString("Status", "minecraft:full");
			saved.putInt("xPos", 500);
			saved.putInt("zPos", 500);
			saved.putInt("yPos", level.getMinSectionY());
			CompoundTag stone = new CompoundTag();
			stone.putString("Name", "minecraft:stone");
			ListTag statePalette = new ListTag();
			statePalette.add(stone);
			CompoundTag states = new CompoundTag();
			states.put("palette", statePalette);
			ListTag biomePalette = new ListTag();
			biomePalette.add(StringTag.valueOf("minecraft:desert"));
			CompoundTag biomes = new CompoundTag();
			biomes.put("palette", biomePalette);
			CompoundTag sectionTag = new CompoundTag();
			sectionTag.putByte("Y", (byte) section);
			sectionTag.put("block_states", states);
			sectionTag.put("biomes", biomes);
			ListTag sections = new ListTag();
			sections.add(sectionTag);
			saved.put("sections", sections);
			// Height maps of the right size: 256 columns of as many bits as the world's height needs.
			int bits = net.minecraft.util.Mth.ceillog2(level.getHeight() + 1);
			int perLong = 64 / bits;
			CompoundTag heightmaps = new CompoundTag();
			heightmaps.put("WORLD_SURFACE", new LongArrayTag(new long[(256 + perLong - 1) / perLong]));
			heightmaps.put("MOTION_BLOCKING", new LongArrayTag(new long[(256 + perLong - 1) / perLong]));
			saved.put("Heightmaps", heightmaps);

			CompoundTag upgraded = ((ChunkMapInvoker) level.getChunkSource().chunkMap).diorama$upgrade(saved);
			String status = upgraded.getStringOr("status", "");
			if (!status.equals("minecraft:noise_biomes")) {
				return "26.4's upgrade left the chunk at " + status + ", not noise_biomes: this doesn't test what it's for";
			}
			if (!ChunkTags.finished(upgraded)) {
				return "A finished chunk saved before 26.4 reads as unfinished once upgraded";
			}
			if (!ChunkTags.hasBiomes(upgraded)) {
				return "A chunk saved before 26.4 reads as having no biomes of its own once upgraded";
			}
			ChunkTags tags = new ChunkTags(level, false);
			SavedChunk chunk = tags.read(500, 500, upgraded);
			if (!chunk.finished()) {
				return "The upgraded chunk reads as unfinished";
			}
			PalettedContainerRO<Holder<Biome>> cells = tags.biomes(upgraded)[section - level.getMinSectionY()];
			if (cells == null) {
				return "The upgraded chunk's section has no biomes";
			}
			for (int[] at : new int[][] {{0, 0, 0}, {7, 9, 13}, {15, 15, 15}}) {
				String name = cells.get(at[0], at[1], at[2]).unwrapKey().map(key -> key.identifier().toString()).orElse("none");
				if (!name.equals("minecraft:desert")) {
					return "Block " + java.util.Arrays.toString(at) + " of the upgraded section is " + name + ", not the desert it was saved with";
				}
			}
			return null;
		});
		if (problem != null) {
			throw new AssertionError(problem);
		}
	}
}
//?}
