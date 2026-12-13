package dev.diorama;

import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointStore;
import dev.diorama.waypoint.Waypoints;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * What goes in a backup ({@link MapBackup}): on the left a map for each dimension, the one the
 * Maps screen's row was for and each other dimension's map in use; on the right the waypoint
 * folders those maps have waypoints in, and their drawings. Export writes it in the background,
 * and chat links to the file when it's done, as for screenshots.
 */
public final class BackupExportScreen extends Screen {
	private static final int WIDTH = 340;
	private static final int COLUMN = 200;
	private static final int TOP = 34;
	private static final int PITCH = 22;
	private static final int LABEL = 0xFFA0A0A0;

	private final MapsScreen parent;
	/** Each dimension that has something to back up, with its map: the row's for its dimension. */
	private final Map<String, String> maps = new LinkedHashMap<>();
	private final Set<String> mapsOn = new HashSet<>();
	/** Waypoint folders the chosen maps have waypoints in, by folder key, with how many. */
	private final Map<String, Integer> folders = new LinkedHashMap<>();
	private final Set<String> foldersOff = new HashSet<>();
	private boolean drawings = true;
	private int drawingCount;
	private final Map<Path, CompletableFuture<Long>> sizes = new HashMap<>();
	private @Nullable Button export;
	private boolean exporting;
	/** The checkboxes with where each sits unscrolled: a world with many folders scrolls them. */
	private final List<Checkbox> boxes = new ArrayList<>();
	private final List<Integer> boxYs = new ArrayList<>();
	private int scroll;
	private int rows;
	private int contentBottom;

	public BackupExportScreen(MapsScreen parent, String dimension, String map) {
		super(Component.translatable("diorama.backup.export_title"));
		this.parent = parent;
		Maps all = Maps.get();
		Minecraft mc = Minecraft.getInstance();
		String here = mc.level == null ? null : mc.level.dimension().identifier().toString();
		LinkedHashSet<String> dimensions = new LinkedHashSet<>(List.of(dimension, "minecraft:overworld", "minecraft:the_nether", "minecraft:the_end"));
		if (here != null) {
			dimensions.add(here);
		}
		if (all != null) {
			dimensions.addAll(all.dimensions());
			// A dimension with a map but no list entry, a modded one the player only used Main in, by the server's names.
			if (here != null && mc.getConnection() != null) {
				dimensions.addAll(all.saved(here, mc.getConnection().levels().stream().map(level -> level.identifier().toString()).toList()));
			}
		}
		WaypointStore store = WaypointStore.get();
		for (String each : dimensions) {
			String id = each.equals(dimension) ? map : all == null ? Maps.MAIN : all.active(each);
			Path folder = all == null ? null : all.tileFolder(each, id);
			boolean hasTiles = folder != null && java.nio.file.Files.isDirectory(folder);
			boolean hasWaypoints = store != null && !store.onMap(each, id).isEmpty();
			if (each.equals(dimension) || hasTiles || hasWaypoints) {
				this.maps.put(each, id);
				// The row's map is what the player asked to export; the other dimensions can be added.
				if (each.equals(dimension)) {
					this.mapsOn.add(each);
				}
				if (folder != null) {
					this.sizes.put(folder, CompletableFuture.supplyAsync(() -> Maps.size(folder)));
				}
			}
		}
	}

	private int left() {
		return this.width / 2 - WIDTH / 2;
	}

	/** The waypoint folders and drawings of the maps ticked, so unticking a map takes its waypoints out of the list. */
	private void collectMarkers() {
		this.folders.clear();
		this.drawingCount = 0;
		WaypointStore store = WaypointStore.get();
		dev.diorama.drawing.DrawingStore drawingStore = dev.diorama.drawing.DrawingStore.get();
		for (Map.Entry<String, String> entry : this.maps.entrySet()) {
			if (!this.mapsOn.contains(entry.getKey())) {
				continue;
			}
			if (store != null) {
				for (Waypoint waypoint : store.onMap(entry.getKey(), entry.getValue())) {
					this.folders.merge(store.folderKey(waypoint), 1, Integer::sum);
				}
			}
			if (drawingStore != null) {
				this.drawingCount += drawingStore.onMap(entry.getKey(), entry.getValue()).size();
			}
		}
	}

	@Override
	protected void init() {
		this.collectMarkers();
		this.boxes.clear();
		this.boxYs.clear();
		int left = this.left();
		int right = left + COLUMN + 8;
		int y = TOP + 14;
		Maps all = Maps.get();
		for (Map.Entry<String, String> entry : this.maps.entrySet()) {
			String dimension = entry.getKey();
			String name = all == null ? "" : all.name(dimension, entry.getValue());
			Path folder = all == null ? null : all.tileFolder(dimension, entry.getValue());
			CompletableFuture<Long> size = folder == null ? null : this.sizes.get(folder);
			String bytes = size != null && size.isDone() && !size.isCompletedExceptionally() ? Maps.readableSize(size.join()) : CommonComponents.ELLIPSIS.getString();
			Component label = Component.translatable("diorama.backup.map_choice", Waypoints.dimensionName(dimension), name, bytes);
			this.box(this.checkbox(label, this.mapsOn.contains(dimension), COLUMN, left, y, on -> {
				if (on) {
					this.mapsOn.add(dimension);
				} else {
					this.mapsOn.remove(dimension);
				}
				this.rebuildWidgets();
			}));
			y += PITCH;
		}
		int ry = TOP + 14;
		int rightWidth = WIDTH - COLUMN - 8;
		WaypointStore store = WaypointStore.get();
		for (Map.Entry<String, Integer> folder : this.folders.entrySet()) {
			String key = folder.getKey();
			Component label = Component.translatable("diorama.backup.count", this.folderName(key), folder.getValue());
			this.box(this.checkbox(label, !this.foldersOff.contains(key), rightWidth, right, ry, on -> {
				if (on) {
					this.foldersOff.remove(key);
				} else {
					this.foldersOff.add(key);
				}
			}));
			ry += PITCH;
		}
		if (this.drawingCount > 0) {
			Component label = Component.translatable("diorama.backup.count", Component.translatable("diorama.backup.drawings"), this.drawingCount);
			this.box(this.checkbox(label, this.drawings, rightWidth, right, ry, on -> this.drawings = on));
		}
		int half = (WIDTH - 4) / 2;
		int footer = this.height - 28;
		this.export = this.addRenderableWidget(Button.builder(Component.translatable(this.exporting ? "diorama.backup.exporting" : "diorama.backup.export"), b -> this.export())
			.bounds(left, footer, half, 20).build());
		this.export.active = !this.exporting && !this.mapsOn.isEmpty();
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> this.onClose()).bounds(left + WIDTH - half, footer, half, 20).build());
		// The hint sits above the footer; the checkboxes scroll in what's left above it.
		this.contentBottom = this.hintTop() - 6;
		this.rows = Math.max(this.maps.size(), this.folders.size() + (this.drawingCount > 0 ? 1 : 0));
		this.scrollTo(this.scroll);
	}

	private void box(Checkbox box) {
		this.boxes.add(this.addRenderableWidget(box));
		this.boxYs.add(box.getY());
	}

	private int hintTop() {
		return this.height - 28 - 8 - this.font.split(Component.translatable("diorama.backup.export_hint"), WIDTH).size() * 11;
	}

	private int visibleRows() {
		return Math.max(1, (this.contentBottom - (TOP + 14) + PITCH - 20) / PITCH);
	}

	private void scrollTo(int scroll) {
		this.scroll = Math.max(0, Math.min(scroll, this.rows - this.visibleRows()));
		for (int i = 0; i < this.boxes.size(); i++) {
			Checkbox box = this.boxes.get(i);
			int y = this.boxYs.get(i) - this.scroll * PITCH;
			box.setY(y);
			box.setVisible(y >= TOP + 14 && y + 20 <= this.contentBottom);
			box.active = box.isVisible();
		}
	}

	// The mouse wheel had only the one axis on 1.20.1.
	@Override
	//? if >=1.21 {
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
	//?} else {
	/*public boolean mouseScrolled(double x, double y, double scrollY) {
	*///?}
		this.scrollTo(this.scroll - (int) Math.signum(scrollY));
		return true;
	}

	private Component folderName(String key) {
		if (key.startsWith("dim:")) {
			return Waypoints.dimensionName(key.substring(4));
		}
		if (key.startsWith("folder:")) {
			return Component.literal(key.substring(7));
		}
		return Component.literal(key);
	}

	private Checkbox checkbox(Component full, boolean selected, int maxWidth, int x, int y, Consumer<Boolean> changed) {
		// One line within the column on every version: 1.20.1's checkbox draws its whole label.
		String text = full.getString();
		Component label = full;
		if (24 + this.font.width(text) > maxWidth) {
			String ellipsis = CommonComponents.ELLIPSIS.getString();
			label = Component.literal(this.font.plainSubstrByWidth(text, Math.max(0, maxWidth - 24 - this.font.width(ellipsis))) + ellipsis);
		}
		//? if >=1.21 {
		Checkbox box = Checkbox.builder(label, this.font).selected(selected).maxWidth(maxWidth).onValueChange((b, value) -> changed.accept(value)).build();
		//?} else {
		/*// 1.20.1's checkbox has no builder and tells no one it changed.
		Checkbox box = new Checkbox(0, 0, Math.min(24 + this.font.width(label), maxWidth), 20, label, selected) {
			@Override
			public void onPress() {
				super.onPress();
				changed.accept(this.selected());
			}
		};
		*///?}
		box.setPosition(x, y);
		return box;
	}

	@Override
	public void tick() {
		// The sizes come in after the screen opens; the labels show them once they all have.
		if (!this.sizesShown && this.sizes.values().stream().allMatch(CompletableFuture::isDone)) {
			this.sizesShown = true;
			this.rebuildWidgets();
		}
	}

	private boolean sizesShown;

	private void export() {
		Maps all = Maps.get();
		if (all == null || this.exporting || this.mapsOn.isEmpty()) {
			return;
		}
		List<MapBackup.Choice> chosen = new ArrayList<>();
		for (Map.Entry<String, String> entry : this.maps.entrySet()) {
			if (this.mapsOn.contains(entry.getKey())) {
				chosen.add(new MapBackup.Choice(entry.getKey(), entry.getValue()));
			}
		}
		Set<String> keys = new HashSet<>(this.folders.keySet());
		keys.removeAll(this.foldersOff);
		MapBackup.Snapshot snapshot = MapBackup.gather(all, chosen, keys, this.drawings);
		this.exporting = true;
		this.rebuildWidgets();
		Minecraft mc = Minecraft.getInstance();
		Thread thread = new Thread(() -> {
			Component message;
			try {
				Path file = MapBackup.write(snapshot).toAbsolutePath();
				Component link = Component.literal(file.getFileName().toString())
					.withStyle(ChatFormatting.UNDERLINE)
					.withStyle(style -> style.withClickEvent(new ClickEvent.OpenFile(file.toString())));
				message = Component.translatable("diorama.backup.done", link);
				lastExported = file;
			} catch (Exception e) {
				Diorama.LOGGER.error("Couldn't write the backup", e);
				message = Component.translatable("diorama.backup.failed", String.valueOf(e.getMessage()));
			}
			Component shown = message;
			mc.execute(() -> {
				//? if >=26.1 {
				mc.gui.hud.getChat().addClientSystemMessage(shown);
				//?} else {
				/*mc.gui.getChat().addMessage(shown);
				*///?}
				if (mc.gui.screen() == this) {
					this.onClose();
				}
			});
		}, "diorama-backup");
		thread.setDaemon(true);
		thread.start();
	}

	/** The last backup written, for tests. */
	public static volatile @Nullable Path lastExported;

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		//? if <1.21 {
		/*this.renderBackground(graphics);
		*///?}
		super.extractRenderState(graphics);
		int left = this.left();
		graphics.centeredText(this.font, this.title, this.width / 2, 8, 0xFFFFFFFF);
		graphics.text(this.font, Component.translatable("diorama.backup.maps"), left, TOP, LABEL, true);
		graphics.text(this.font, Component.translatable("diorama.backup.waypoints"), left + COLUMN + 8, TOP, LABEL, true);
		if (this.folders.isEmpty() && this.drawingCount == 0) {
			graphics.text(this.font, Component.translatable("diorama.backup.no_waypoints"), left + COLUMN + 8, TOP + 20, LABEL, true);
		}
		if (this.rows > this.visibleRows()) {
			int track = this.contentBottom - (TOP + 14);
			int handle = Math.max(dev.diorama.waypoint.ScreenArt.SCROLLER_MIN, track * this.visibleRows() / this.rows);
			int top = (track - handle) * this.scroll / Math.max(1, this.rows - this.visibleRows());
			dev.diorama.waypoint.ScreenArt.scrollbar(graphics, left + WIDTH + 6, TOP + 14, this.contentBottom, handle, top);
		}
		int y = this.hintTop();
		for (var line : this.font.split(Component.translatable("diorama.backup.export_hint"), WIDTH)) {
			graphics.text(this.font, line, left, y, LABEL, true);
			y += 11;
		}
	}

	@Override
	public void onClose() {
		this.minecraft.gui.setScreen(this.parent);
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
