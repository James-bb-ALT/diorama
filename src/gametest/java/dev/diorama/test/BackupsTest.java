package dev.diorama.test;

import dev.diorama.BackupExportScreen;
import dev.diorama.BackupImportScreen;
import dev.diorama.MapBackup;
import dev.diorama.MapScreen;
import dev.diorama.MapSession;
import dev.diorama.Maps;
import dev.diorama.MapsScreen;
import dev.diorama.Projection;
import dev.diorama.WorldKey;
import dev.diorama.bake.TileKey;
import dev.diorama.drawing.Drawing;
import dev.diorama.drawing.DrawingStore;
import dev.diorama.render.MapTile;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.worldselection.WorldCreationUiState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

/**
 * Map backups (#157), in a world of its own. Main is exported from its row on the Maps screen with
 * one waypoint folder left out: the zip holds its tiles, the waypoint kept (also in
 * the readable waypoints.txt) and the drawing, not the one left out. Imported as a new map, it lists
 * beside Main with copies of those, and Main stays in use. Replacing the map in use with it, through
 * the second click, gives that map the backup's tiles and markers in place of its own, and the map
 * open shows the land only the backup had. A zip with a file that climbs out of its folder is refused and writes nothing; a
 * dropped file joins the list, and a zip that isn't a backup is listed as one that can't be used.
 * In Russian, a map's row still has room for its name beside its buttons.
 */
final class BackupsTest {
	private static final String OVERWORLD = "minecraft:overworld";

	private BackupsTest() {
	}

	static void run(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder()
			.setUseConsistentSettings(false)
			.adjustSettings(s -> {
				s.setName("Diorama Backups");
				s.setSeed("diorama");
				s.setGameMode(WorldCreationUiState.SelectedGameMode.CREATIVE);
			})
			.create()) {
			world.getServer().runCommand("time set noon");
			world.getServer().runCommand("weather clear");
			context.waitFor(mc -> MapSession.get() != null && MapSession.get().map().chunkCount() > 400, 2400);
			// Main maps a second place, 600 blocks east, that the map it replaces later never sees.
			world.getServer().runCommand("tp @a 600 120 0");
			context.waitFor(mc -> mc.player.getX() > 500 && MapSession.get() != null && MapSession.get().map().chunk(600 >> 4, 0) != null, 2400);
			DioramaClientTest.settle(context, 100);
			world.getServer().runCommand("tp @a 0 120 0");
			context.waitFor(mc -> mc.player.getX() < 100, 600);
			DioramaClientTest.settle(context, 100);
			Path backups = context.computeOnClient(mc -> {
				BlockPos at = mc.player.blockPosition();
				WaypointStore store = WaypointStore.get();
				store.add(new Waypoint("Shared Spot", at.getX(), at.getY(), at.getZ(), OVERWORLD, Waypoint.PALETTE[3]));
				store.addFolder("Private");
				Waypoint secret = new Waypoint("Secret Base", at.getX() + 20, at.getY(), at.getZ(), OVERWORLD, Waypoint.PALETTE[0]);
				secret.folder = "Private";
				store.add(secret);
				DrawingStore.get().add(new Drawing(Drawing.Kind.NOTE, OVERWORLD, 0xFFFFFFFF,
					new double[] {at.getX(), Projection.v(at.getY(), at.getZ())}, "Backed up note"));
				return MapBackup.folder();
			});
			Path worldFolder = context.computeOnClient(mc -> WorldKey.folder(Maps.get().worldKey()));
			Path mainFolder = context.computeOnClient(mc -> Maps.get().tileFolder(OVERWORLD, Maps.MAIN));
			context.waitFor(mc -> tileFiles(mainFolder) > 20 && DioramaClientTest.hasTileAt(mainFolder, 600), 600);
			long mainTiles = tileFiles(mainFolder);
			long before = zips(backups);

			// Export Main from its row, leaving the Private folder out.
			openImportOrMaps(context, false);
			DioramaClientTest.clickMapsRow(context, 0);
			DioramaClientTest.clickButton(context, "diorama.backup.export");
			context.waitFor(mc -> mc.gui.screen() instanceof BackupExportScreen, 40);
			context.waitTicks(40);
			DioramaClientTest.click(context, "Private (1)");
			context.takeScreenshot("backups-01-export");
			DioramaClientTest.clickButton(context, "diorama.backup.export");
			context.waitFor(mc -> zips(backups) > before && mc.gui.screen() instanceof MapsScreen, 1200);
			Path zip = context.computeOnClient(mc -> BackupExportScreen.lastExported);
			if (zip == null || !Files.isRegularFile(zip)) {
				throw new AssertionError("Export made no backup file: " + zip);
			}
			MapBackup.Found found = MapBackup.read(zip);
			if (found.problem() != null || found.manifest().maps.size() != 1 || !found.manifest().maps.get(0).dimension.equals(OVERWORLD)) {
				throw new AssertionError("The backup should hold the Overworld's Main only: " + found);
			}
			int backupTiles = found.manifest().maps.get(0).tiles;
			if (backupTiles < mainTiles || found.manifest().waypoints != 1 || found.manifest().drawings != 1) {
				throw new AssertionError("The backup should hold Main's " + mainTiles + " tiles or more, one waypoint and the note: tiles "
					+ backupTiles + ", waypoints " + found.manifest().waypoints + ", drawings " + found.manifest().drawings);
			}
			String waypointsJson = zipText(zip, "waypoints.json");
			if (!waypointsJson.contains("Shared Spot") || waypointsJson.contains("Secret Base")) {
				throw new AssertionError("The backup's waypoints should be Shared Spot only: " + waypointsJson);
			}
			String readable = zipText(zip, "waypoints.txt");
			if (!readable.contains("OVERWORLD - Main") || !readable.contains("Shared Spot: ") || readable.contains("Secret Base")) {
				throw new AssertionError("waypoints.txt should list Shared Spot under the Overworld's Main:\n" + readable);
			}

			// Import it beside Main.
			openImportOrMaps(context, true);
			DioramaClientTest.clickMapsRow(context, 0);
			context.takeScreenshot("backups-02-import");
			DioramaClientTest.clickButton(context, "diorama.backup.as_new");
			context.waitFor(mc -> Maps.get().list(OVERWORLD).size() == 2, 1200);
			context.waitTicks(10);
			context.takeScreenshot("backups-03-imported");
			String importedId = context.computeOnClient(mc -> Maps.get().list(OVERWORLD).get(1).id());
			Path importedFolder = context.computeOnClient(mc -> Maps.get().tileFolder(OVERWORLD, importedId));
			if (tileFiles(importedFolder) != backupTiles) {
				throw new AssertionError("The imported map has " + tileFiles(importedFolder) + " tiles, the backup " + backupTiles);
			}
			context.runOnClient(mc -> {
				List<Waypoint> onIt = WaypointStore.get().onMap(OVERWORLD, importedId);
				if (onIt.size() != 1 || !onIt.get(0).name.equals("Shared Spot")) {
					throw new AssertionError("The imported map should have Shared Spot only: " + onIt.stream().map(w -> w.name).toList());
				}
				if (DrawingStore.get().onMap(OVERWORLD, importedId).size() != 1) {
					throw new AssertionError("The imported map should have the note");
				}
				if (!Maps.get().active(OVERWORLD).equals(Maps.MAIN)) {
					throw new AssertionError("Importing as a new map switched to it");
				}
			});

			// Replace a fresh map in use with it, through the second click.
			String wipeId = context.computeOnClient(mc -> {
				String id = Maps.get().create(OVERWORLD, "Wipe");
				BlockPos at = mc.player.blockPosition();
				WaypointStore.get().add(new Waypoint("Wipe Pin", at.getX(), at.getY(), at.getZ(), OVERWORLD, Waypoint.PALETTE[2]));
				return id;
			});
			Path wipeFolder = context.computeOnClient(mc -> Maps.get().tileFolder(OVERWORLD, wipeId));
			context.waitFor(mc -> MapSession.get() != null && tileFiles(wipeFolder) > 0, 600);
			openImportOrMaps(context, true);
			DioramaClientTest.clickMapsRow(context, 0);
			DioramaClientTest.clickButton(context, "diorama.backup.replace");
			context.takeScreenshot("backups-04-replace-armed");
			String confirm = Component.translatable("diorama.backup.replace_confirm", "Wipe").getString();
			DioramaClientTest.clickAt(context, context.computeOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), confirm)));
			context.waitFor(mc -> MapSession.get() != null && WaypointStore.get().all().stream().anyMatch(w -> w.name.equals("Shared Spot")), 1200);
			if (!DioramaClientTest.hasTileAt(wipeFolder, 600) || tileFiles(wipeFolder) < backupTiles) {
				throw new AssertionError("The replaced map should have the backup's tiles, 600 blocks east among them: " + tileFiles(wipeFolder) + " of " + backupTiles);
			}
			context.runOnClient(mc -> {
				if (!Maps.get().active(OVERWORLD).equals(wipeId)) {
					throw new AssertionError("Replacing switched away from the map in use");
				}
				List<String> shown = WaypointStore.get().all().stream().map(w -> w.name).toList();
				if (shown.contains("Wipe Pin")) {
					throw new AssertionError("After replacing, the map in use still shows its own waypoint: " + shown);
				}
				if (DrawingStore.get().in(OVERWORLD).stream().noneMatch(d -> d.text.equals("Backed up note"))) {
					throw new AssertionError("After replacing, the map in use should show the backup's note");
				}
			});
			context.waitFor(mc -> leftovers(worldFolder) == 0, 400);
			context.setScreen(() -> null);
			// The map shows the land 600 blocks east, which only the backup had.
			context.setScreen(MapScreen::new);
			context.runOnClient(mc -> ((MapScreen) mc.gui.screen()).lookAt(600, Projection.v(70, 0), 1.0, TileKey.SURFACE));
			DioramaClientTest.settle(context, 60);
			context.takeScreenshot("backups-05-replaced-map-east");
			context.runOnClient(mc -> {
				int u = Math.floorDiv(600, Projection.TILE_UNITS);
				int v = (int) Math.floor(Projection.v(70, 0) / Projection.TILE_UNITS);
				boolean shown = false;
				for (int dv = -2; dv <= 2 && !shown; dv++) {
					MapTile tile = MapSession.get().map().peek(new TileKey(TileKey.SURFACE, u, v + dv));
					shown = tile != null && tile.hasCoverage();
				}
				if (!shown) {
					throw new AssertionError("The replaced map doesn't show the backup's land 600 blocks east");
				}
			});
			context.setScreen(() -> null);

			// A backup whose file climbs out of its map's folder is refused, and writes nothing.
			Path evil = backups.resolve("climbs-out.zip");
			Path escaped = worldFolder.getParent().getParent().resolve("diorama-escaped.txt");
			try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(evil))) {
				writeEntry(out, "backup.json", "{\"format\":1,\"made\":1,\"world\":\"x\",\"maps\":[{\"dimension\":\"minecraft:overworld\",\"name\":\"x\"}]}");
				writeEntry(out, "maps/0/../../../diorama-escaped.txt", "escaped");
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			try {
				MapBackup.unpack(evil, worldFolder);
				throw new AssertionError("A backup with a path out of its folder was unpacked");
			} catch (IOException expected) {
				// Refused.
			}
			if (Files.exists(escaped) || leftovers(worldFolder) != 0) {
				throw new AssertionError("The refused backup left files: escaped " + Files.exists(escaped) + ", unpacked folders " + leftovers(worldFolder));
			}

			// A dropped file joins the list; a zip that isn't a backup is listed as unusable.
			Path outside = backups.getParent().resolve("dropped-backup.zip");
			Path junk = backups.resolve("not-a-backup.zip");
			try {
				Files.deleteIfExists(backups.resolve("dropped-backup.zip"));
				Files.copy(zip, outside, StandardCopyOption.REPLACE_EXISTING);
				try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(junk))) {
					writeEntry(out, "hello.txt", "hello");
				}
			} catch (IOException e) {
				throw new AssertionError(e);
			}
			openImportOrMaps(context, true);
			context.runOnClient(mc -> mc.gui.screen().onFilesDrop(List.of(outside)));
			context.waitFor(mc -> Files.exists(backups.resolve("dropped-backup.zip")), 200);
			context.waitTicks(40);
			context.takeScreenshot("backups-06-dropped-and-junk");
			if (!"not_backup".equals(MapBackup.read(junk).problem())) {
				throw new AssertionError("A zip without a manifest should read as not a backup");
			}

			// In Russian, a map that isn't in use shows all four buttons and keeps room for its name.
			DioramaClientTest.switchLanguage(context, "ru_ru");
			try {
				openImportOrMaps(context, false);
				DioramaClientTest.clickMapsRow(context, 0);
				context.takeScreenshot("backups-07-row-ru_ru");
				context.runOnClient(mc -> {
					int left = mc.gui.screen().width / 2 - 170;
					int first = Integer.MAX_VALUE;
					int shown = 0;
					for (var child : mc.gui.screen().children()) {
						if (child instanceof Button button && button.isVisible() && button.getY() > 48 && button.getY() < 48 + 26) {
							first = Math.min(first, button.getX());
							shown++;
						}
					}
					if (shown != 4 || first - left < 60) {
						throw new AssertionError("The Russian row should show 4 buttons and keep 60 px for the name: " + shown + " buttons from " + (first - left));
					}
				});
			} finally {
				DioramaClientTest.switchLanguage(context, "en_us");
			}
			context.setScreen(() -> null);
		}
	}

	/** Opens the Maps screen, and its Import screen through the button if asked. */
	private static void openImportOrMaps(ClientGameTestContext context, boolean importing) {
		context.setScreen(() -> new MapsScreen(null));
		context.waitTicks(10);
		if (importing) {
			DioramaClientTest.clickButton(context, "diorama.backup.import");
			context.waitFor(mc -> mc.gui.screen() instanceof BackupImportScreen, 40);
			context.waitTicks(40);
		}
	}

	private static void writeEntry(ZipOutputStream out, String name, String text) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(text.getBytes(StandardCharsets.UTF_8));
		out.closeEntry();
	}

	private static long zips(Path folder) {
		return count(folder, 1, f -> f.toString().endsWith(".zip"));
	}

	/** How many tile files a map folder holds, at every level. */
	private static long tileFiles(Path folder) {
		return count(folder, Integer.MAX_VALUE, f -> f.toString().endsWith(".omt"));
	}

	/** Folders an import unpacked into, or moved a replaced map to, still beside the world's maps. */
	private static long leftovers(Path worldFolder) {
		return count(worldFolder, 1, f -> f.getFileName().toString().startsWith("importing-"));
	}

	private static long count(Path folder, int depth, java.util.function.Predicate<Path> which) {
		if (!Files.isDirectory(folder)) {
			return 0;
		}
		try (Stream<Path> files = Files.walk(folder, depth)) {
			return files.filter(f -> !f.equals(folder)).filter(which).count();
		} catch (IOException | java.io.UncheckedIOException e) {
			return 0;
		}
	}

	/** An entry's text, or empty when the zip has no such entry. */
	private static String zipText(Path zip, String name) {
		try (ZipFile file = new ZipFile(zip.toFile())) {
			ZipEntry entry = file.getEntry(name);
			return entry == null ? "" : new String(file.getInputStream(entry).readAllBytes(), StandardCharsets.ISO_8859_1);
		} catch (IOException e) {
			throw new AssertionError(e);
		}
	}
}
