package dev.diorama;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.data.AtomicFiles;
import dev.diorama.waypoint.ScreenArt;
import dev.diorama.waypoint.Waypoints;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
//? if >=1.21.9 {
import net.minecraft.client.input.MouseButtonEvent;
//?}
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * The backups in {@code .minecraft/diorama-backups}, newest first, in the waypoint list's style:
 * each with when it was made, its size, its dimensions and how many waypoints. A file dropped on
 * the window is copied into the folder. Selecting a backup shows its actions on its row: add its
 * maps beside this world's, or replace the maps in use with them, which asks for a second click in
 * place. Importing is for the world the player is in.
 */
public final class BackupImportScreen extends Screen {
	private static final int LIST_WIDTH = 340;
	private static final int ROW = 24;
	private static final int PITCH = 26;
	private static final int TOP_Y = 22;
	private static final int LIST_TOP = 48;
	private static final int ACTION_GAP = 2;
	private static final int DETAIL = 0xFF909090;
	private static final int HINT = 0xFFA0A0A0;
	private static final int DONE = 0xFFA0E0A0;
	private static final int RED = 0xFFFF5555;

	private final MapsScreen parent;
	private List<MapBackup.Found> rows = List.of();
	private boolean loading = true;
	private @Nullable Path selected;
	private boolean armed;
	/** This screen started an import that hasn't finished. Another screen's shows as busy too ({@link MapBackup#importing}). */
	private boolean busy;
	private @Nullable Component result;
	private boolean failed;
	private final List<Button> actions = new ArrayList<>();
	private @Nullable Button asNew;
	private @Nullable Button replace;
	private @Nullable Button confirm;
	private int scroll;
	private int listBottom;
	private int visibleRows;

	public BackupImportScreen(MapsScreen parent) {
		super(Component.translatable("diorama.backup.import_title"));
		this.parent = parent;
		this.reload();
	}

	/** Reads the folder again, off the client thread. */
	private void reload() {
		this.loading = true;
		CompletableFuture.supplyAsync(MapBackup::list).thenAccept(found -> Minecraft.getInstance().execute(() -> {
			this.rows = found;
			this.loading = false;
			if (this.minecraft != null && this.minecraft.gui.screen() == this) {
				this.rebuildWidgets();
			}
		}));
	}

	@Override
	protected void init() {
		int cx = this.width / 2;
		int left = cx - LIST_WIDTH / 2;
		int right = left + LIST_WIDTH;
		int footer = this.height - 28;
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose()).bounds(cx - 100, footer, 200, 20).build());
		this.listBottom = footer - (this.result != null || MapBackup.importing() ? 22 : 10);
		Component open = Component.translatable("diorama.backup.open_folder");
		int openWidth = this.font.width(open) + 16;
		this.addRenderableWidget(Button.builder(open, b -> this.openFolder()).bounds(right - openWidth, TOP_Y, openWidth, 20).build());
		if (this.selected != null && this.rows.stream().noneMatch(f -> f.file().equals(this.selected))) {
			this.selected = null;
		}
		this.armed = false;
		this.actions.clear();
		MapBackup.Found found = this.selectedFound();
		int maps = found == null || found.manifest() == null ? 1 : found.manifest().maps.size();
		this.asNew = this.action(Component.translatable(maps == 1 ? "diorama.backup.as_new" : "diorama.backup.as_new_many"), () -> this.run(false));
		this.actions.add(this.asNew);
		this.replace = this.action(Component.translatable("diorama.backup.replace").withStyle(ChatFormatting.RED), () -> {
			this.armed = true;
			this.placeRowButtons();
		});
		this.actions.add(this.replace);
		this.confirm = this.addRenderableWidget(Button.builder(this.replaceWarning(found), b -> {
			if (this.armed) {
				this.run(true);
			}
		}).size(20, 20).build());
		this.visibleRows = Math.max(1, (this.listBottom - LIST_TOP - 2) / PITCH);
		this.scrollTo(this.scroll);
	}

	/** Click again to replace, naming the map that goes when there's one. */
	private Component replaceWarning(MapBackup.@Nullable Found found) {
		Maps maps = Maps.get();
		if (found != null && found.manifest() != null && found.manifest().maps.size() == 1 && maps != null) {
			String dimension = found.manifest().maps.get(0).dimension;
			return Component.translatable("diorama.backup.replace_confirm", maps.name(dimension, maps.active(dimension))).withStyle(ChatFormatting.RED);
		}
		int count = found == null || found.manifest() == null ? 0 : found.manifest().maps.size();
		return Component.translatable("diorama.backup.replace_confirm_many", count).withStyle(ChatFormatting.RED);
	}

	private Button action(Component label, Runnable onPress) {
		return this.addRenderableWidget(Button.builder(label, b -> onPress.run()).size(Math.max(32, this.font.width(label) + 10), 20).build());
	}

	private MapBackup.@Nullable Found selectedFound() {
		for (MapBackup.Found found : this.rows) {
			if (found.file().equals(this.selected)) {
				return found;
			}
		}
		return null;
	}

	/**
	 * Unpacks the selected backup off the client thread, then adds its maps or replaces the maps
	 * in use with them, back on it.
	 */
	private void run(boolean replacing) {
		MapBackup.Found found = this.selectedFound();
		Maps maps = Maps.get();
		if (found == null || found.problem() != null || maps == null || !MapBackup.startImport()) {
			return;
		}
		// The maps Replace was confirmed for: one switched while the backup unpacks is left alone.
		java.util.Map<String, String> confirmed = new java.util.HashMap<>();
		for (MapBackup.MapEntry entry : found.manifest().maps) {
			confirmed.put(entry.dimension, maps.active(entry.dimension));
		}
		this.busy = true;
		this.armed = false;
		this.result = null;
		this.rebuildWidgets();
		Path worldFolder = WorldKey.folder(maps.worldKey());
		String worldKey = maps.worldKey();
		CompletableFuture.supplyAsync(() -> {
			try {
				return MapBackup.unpack(found.file(), worldFolder);
			} catch (IOException e) {
				throw new java.io.UncheckedIOException(e);
			}
		}).whenComplete((unpacked, error) -> Minecraft.getInstance().execute(() -> {
			this.busy = false;
			MapBackup.importDone();
			Maps now = Maps.get();
			if (error != null || unpacked == null) {
				Diorama.LOGGER.error("Couldn't import the backup {}", found.file(), error);
				this.failed = true;
				this.result = Component.translatable("diorama.backup.import_failed");
			} else if (now == null || !now.worldKey().equals(worldKey)) {
				// The player left the world while it was unpacking.
				MapBackup.discard(unpacked);
				this.failed = true;
				this.result = Component.translatable("diorama.backup.import_failed");
			} else {
				int done = replacing ? MapBackup.replace(unpacked, now, confirmed) : MapBackup.addAsNew(unpacked, now);
				int all = unpacked.manifest().maps.size();
				this.failed = done < all;
				this.result = done == all
					? Component.translatable(replacing ? "diorama.backup.replaced" : "diorama.backup.added")
					: Component.translatable(replacing ? "diorama.backup.replaced_some" : "diorama.backup.added_some", done, all);
			}
			if (this.minecraft != null && this.minecraft.gui.screen() == this) {
				this.rebuildWidgets();
			}
		}));
	}

	private void openFolder() {
		Path folder = MapBackup.folder();
		try {
			Files.createDirectories(folder);
		} catch (IOException e) {
			Diorama.LOGGER.warn("Couldn't make {}", folder, e);
		}
		//? if >=26.3 {
		com.mojang.blaze3d.Blaze3D.openPath(folder);
		//?} else if >=1.21.11 {
		/*net.minecraft.util.Util.getPlatform().openPath(folder);
		*///?} else if >=1.21 {
		/*net.minecraft.Util.getPlatform().openPath(folder);
		*///?} else {
		/*net.minecraft.Util.getPlatform().openFile(folder.toFile());
		*///?}
	}

	/**
	 * Backups dropped on the window are copied into the folder, beside any of the same name, in
	 * the background: a big one from a slow drive takes a while. The last one is selected.
	 */
	@Override
	public void onFilesDrop(List<Path> files) {
		Path folder = MapBackup.folder();
		this.loading = true;
		CompletableFuture.supplyAsync(() -> {
			Path last = null;
			try {
				Files.createDirectories(folder);
				for (Path file : files) {
					String name = file.getFileName().toString();
					if (!name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip") || file.getParent() != null && file.getParent().equals(folder)) {
						continue;
					}
					Path target = folder.resolve(name);
					String base = name.substring(0, name.length() - 4);
					for (int i = 2; Files.exists(target); i++) {
						target = folder.resolve(base + " (" + i + ").zip");
					}
					Path part = target.resolveSibling(target.getFileName() + ".part");
					try {
						Files.copy(file, part, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
						AtomicFiles.moveNew(part, target);
						last = target;
					} catch (IOException e) {
						try {
							Files.deleteIfExists(part);
						} catch (IOException cleanup) {
							e.addSuppressed(cleanup);
						}
						throw e;
					}
				}
			} catch (IOException e) {
				Diorama.LOGGER.warn("Couldn't copy a dropped backup into {}", folder, e);
			}
			return last;
		}).thenAccept(last -> Minecraft.getInstance().execute(() -> {
			if (last != null) {
				this.selected = last;
			}
			this.reload();
		}));
	}

	private List<Button> rowActions() {
		MapBackup.Found found = this.selectedFound();
		return found == null || found.problem() != null ? List.of() : this.actions;
	}

	private int actionsWidth() {
		int span = -ACTION_GAP;
		for (Button button : this.rowActions()) {
			span += button.getWidth() + ACTION_GAP;
		}
		Button confirm = this.confirm;
		if (this.armed && confirm != null && span > 0) {
			// Click again to replace, with the map's name, may be wider than the buttons it stands in for.
			span = Math.max(span, Math.min(LIST_WIDTH - 80, this.font.width(confirm.getMessage()) + 10));
		}
		return Math.max(0, span);
	}

	private void placeRowButtons() {
		MapBackup.Found found = this.selectedFound();
		int index = found == null ? -1 : this.rows.indexOf(found) - this.scroll;
		boolean shown = index >= 0 && index < this.visibleRows && !MapBackup.importing();
		List<Button> buttons = this.rowActions();
		int span = this.actionsWidth();
		int right = this.width / 2 + LIST_WIDTH / 2 - 2;
		int y = shown ? this.rowY(index) + 2 : 0;
		int x = right - span;
		for (Button button : this.actions) {
			boolean has = buttons.contains(button);
			show(button, shown && !this.armed && has);
			button.setPosition(x, y);
			if (has) {
				x += button.getWidth() + ACTION_GAP;
			}
		}
		Button confirm = this.confirm;
		if (confirm != null) {
			show(confirm, shown && this.armed && !buttons.isEmpty());
			//? if >=1.21 {
			confirm.setRectangle(span, 20, right - span, y);
			//?} else {
			/*confirm.setWidth(span);
			confirm.setPosition(right - span, y);
			*///?}
		}
	}

	private static void show(Button button, boolean shown) {
		button.setVisible(shown);
		button.active = shown;
	}

	private int rowY(int index) {
		return LIST_TOP + 2 + index * PITCH;
	}

	private int maxScroll() {
		return Math.max(0, this.rows.size() - this.visibleRows);
	}

	private void scrollTo(int scroll) {
		this.scroll = Math.max(0, Math.min(scroll, this.maxScroll()));
		this.placeRowButtons();
	}

	private int rowAt(double x, double y) {
		int left = this.width / 2 - LIST_WIDTH / 2;
		if (x < left || x >= left + LIST_WIDTH || y < LIST_TOP || y >= this.listBottom) {
			return -1;
		}
		int index = (int) ((y - LIST_TOP - 2) / PITCH);
		if (index < 0 || index >= this.visibleRows || this.scroll + index >= this.rows.size() || y >= this.rowY(index) + ROW) {
			return -1;
		}
		return this.scroll + index;
	}

	//? if >=1.21 {
	@Override
	public void extractBackground(GuiGraphicsExtractor graphics) {
		super.extractBackground(graphics);
	//?} else {
	/*@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float a) {
		this.drawBackground(graphics);
		super.render(graphics, mouseX, mouseY, a);
	}

	private void drawBackground(GuiGraphics graphics) {
		this.renderBackground(graphics);
	*///?}
		//? if >=1.21.6 {
		graphics.nextStratum();
		//?}
		int cx = this.width / 2;
		int left = cx - LIST_WIDTH / 2;
		int right = left + LIST_WIDTH;
		graphics.centeredText(this.font, this.title, cx, 8, 0xFFFFFFFF);
		graphics.text(this.font, Component.translatable("diorama.backup.drop_hint"), left, TOP_Y + 6, HINT, true);
		ScreenArt.list(graphics, 0, LIST_TOP, this.width, this.listBottom);
		if (this.loading) {
			graphics.centeredText(this.font, CommonComponents.ELLIPSIS, cx, LIST_TOP + 20, HINT);
		} else if (this.rows.isEmpty()) {
			graphics.centeredText(this.font, Component.translatable("diorama.backup.none"), cx, LIST_TOP + 20, HINT);
		}
		for (int i = 0; i < this.visibleRows && this.scroll + i < this.rows.size(); i++) {
			MapBackup.Found found = this.rows.get(this.scroll + i);
			int y = this.rowY(i);
			boolean selected = found.file().equals(this.selected);
			if (selected) {
				ScreenArt.selection(graphics, left, y, right, y + ROW);
			}
			int room = right - (selected ? this.actionsWidth() + 4 : 6) - (left + 6);
			graphics.text(this.font, this.fit(found.file().getFileName().toString(), room), left + 6, y + 4, 0xFFFFFFFF, true);
			graphics.text(this.font, this.fit(detail(found), room), left + 6, y + 14, found.problem() != null ? RED : DETAIL, true);
		}
		if (MapBackup.importing()) {
			graphics.centeredText(this.font, Component.translatable("diorama.backup.importing"), cx, this.listBottom + 6, HINT);
		} else if (this.result != null) {
			graphics.centeredText(this.font, this.result, cx, this.listBottom + 6, this.failed ? RED : DONE);
		}
		if (this.maxScroll() > 0) {
			int track = this.listBottom - LIST_TOP;
			int handle = Math.max(ScreenArt.SCROLLER_MIN, Math.min(track - 8, track * this.visibleRows / Math.max(1, this.rows.size())));
			ScreenArt.scrollbar(graphics, right + 4, LIST_TOP, this.listBottom, handle, (track - handle) * this.scroll / this.maxScroll());
		}
	}

	/** When it was made, its size, its dimensions and how many waypoints; or why it can't be used. */
	private static String detail(MapBackup.Found found) {
		if (found.problem() != null) {
			return Component.translatable("diorama.backup.problem." + found.problem()).getString();
		}
		MapBackup.Manifest manifest = found.manifest();
		List<String> dimensions = new ArrayList<>();
		for (MapBackup.MapEntry entry : manifest.maps) {
			dimensions.add(Waypoints.dimensionName(entry.dimension).getString());
		}
		String made = Instant.ofEpochMilli(manifest.made).atZone(ZoneId.systemDefault()).toLocalDate().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM));
		return String.join("  ·  ", List.of(
			Component.translatable("diorama.backup.made", made).getString(),
			Maps.readableSize(found.size()),
			String.join(", ", dimensions),
			Component.translatable(manifest.waypoints == 1 ? "diorama.maps.waypoint" : "diorama.maps.waypoints", manifest.waypoints).getString()));
	}

	private String fit(String text, int width) {
		if (this.font.width(text) <= width) {
			return text;
		}
		String ellipsis = CommonComponents.ELLIPSIS.getString();
		return this.font.plainSubstrByWidth(text, Math.max(0, width - this.font.width(ellipsis))) + ellipsis;
	}

	@Override
	//? if >=1.21 {
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
	//?} else {
	/*public boolean mouseScrolled(double x, double y, double scrollY) {
	*///?}
		this.scrollTo(this.scroll - (int) Math.signum(scrollY));
		return true;
	}

	//? if >=1.21.9 {
	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		this.disarmUnless(event.x(), event.y());
		return super.mouseClicked(event, doubleClick) || this.clicked(event.x(), event.y(), event.button());
	}
	//?} else {
	/*@Override
	public boolean mouseClicked(double x, double y, int button) {
		this.disarmUnless(x, y);
		return super.mouseClicked(x, y, button) || this.clicked(x, y, button);
	}
	*///?}

	private void disarmUnless(double x, double y) {
		Button button = this.confirm;
		if (this.armed && (button == null || !button.isMouseOver(x, y))) {
			this.armed = false;
			if (this.getFocused() == button || this.actions.contains(this.getFocused())) {
				this.setFocused(null);
			}
			this.placeRowButtons();
		}
	}

	private boolean clicked(double x, double y, int button) {
		if (button != InputConstants.MOUSE_BUTTON_LEFT || MapBackup.importing()) {
			return false;
		}
		int row = this.rowAt(x, y);
		if (row < 0) {
			return false;
		}
		this.selected = this.rows.get(row).file();
		// The buttons' labels depend on the backup: one map or several, and which map Replace replaces.
		this.rebuildWidgets();
		return true;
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
