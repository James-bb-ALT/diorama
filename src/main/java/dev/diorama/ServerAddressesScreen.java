package dev.diorama;

import com.mojang.blaze3d.platform.InputConstants;
import dev.diorama.waypoint.ScreenArt;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
//? if >=1.21.9 {
import net.minecraft.client.input.MouseButtonEvent;
//?}
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.jspecify.annotations.Nullable;

/**
 * Which address's map the server the player is on shows ({@link ServerAddresses}), laid out like
 * the Maps screen it opens from: the address the player joined at first, then every other server
 * address with a map saved, newest first. Clicking a row selects it and shows Use its map; the row
 * in use says so. Double-clicking a row uses it.
 */
public final class ServerAddressesScreen extends Screen {
	private static final int LIST_WIDTH = 340;
	private static final int ROW = 24;
	private static final int PITCH = 26;
	private static final int HINT_Y = 22;
	private static final int LIST_TOP = 48;
	private static final int TEXT_LEFT = 6;
	private static final long DOUBLE_CLICK_MS = 250;
	private static final int DETAIL = 0xFF909090;
	private static final int HINT = 0xFFA0A0A0;
	private static final int ERROR = 0xFFFF5555;

	/** A row: an address, the name it's shown by, and the server list's name or when it was last saved. */
	private record Row(String address, String name, String detail) {
	}

	private final @Nullable Screen parent;
	private final List<Row> rows = new ArrayList<>();
	private @Nullable String joined;
	private @Nullable String inUse;
	private @Nullable String selected;
	private @Nullable Button use;
	private boolean failed;
	private int scroll;
	private int listBottom;
	private int visibleRows;
	private long lastClick;
	private @Nullable String lastClicked;

	public ServerAddressesScreen(@Nullable Screen parent) {
		super(Component.translatable("diorama.addresses.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		this.rows.clear();
		this.joined = ServerAddresses.joined();
		String joined = this.joined;
		this.inUse = joined == null ? null : ServerAddresses.mapOf(joined);
		if (joined != null) {
			this.rows.add(new Row(joined, ServerAddresses.readable(joined), Component.translatable("diorama.addresses.joined").getString()));
			boolean inUseListed = joined.equals(this.inUse);
			for (ServerAddresses.Saved saved : ServerAddresses.saved(joined)) {
				inUseListed |= saved.address().equals(this.inUse);
				this.rows.add(this.row(saved.address(), saved.entry(), saved.lastSaved()));
			}
			if (!inUseListed && this.inUse != null) {
				// Its folders are gone, but it's still where this address's map is made.
				this.rows.add(1, this.row(this.inUse, null, 0));
			}
		}
		if (this.selected != null && this.rows.stream().noneMatch(row -> row.address().equals(this.selected))) {
			this.selected = null;
		}
		int cx = this.width / 2;
		int footer = this.height - 28;
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> this.onClose()).bounds(cx - 100, footer, 200, 20).build());
		this.listBottom = footer - 10;
		Component label = Component.translatable("diorama.addresses.use");
		this.use = this.addRenderableWidget(Button.builder(label, b -> this.use(this.selected)).size(Math.max(32, this.font.width(label) + 10), 20).build());
		this.visibleRows = Math.max(1, (this.listBottom - LIST_TOP - 2) / PITCH);
		this.scrollTo(this.scroll);
	}

	/** A row for an address: by the server list's name where it has one, with the address under it. */
	private Row row(String address, @Nullable String entry, long lastSaved) {
		String readable = ServerAddresses.readable(address);
		List<String> parts = new ArrayList<>();
		if (entry != null && !entry.isBlank()) {
			parts.add(readable);
		}
		if (lastSaved > 0) {
			parts.add(Component.translatable("diorama.addresses.saved", date(lastSaved)).getString());
		}
		return new Row(address, entry != null && !entry.isBlank() ? entry : readable, String.join("  ·  ", parts));
	}

	private void use(@Nullable String address) {
		String joined = this.joined;
		// The row in use is already the map: a double-click there mustn't skip the address it goes through.
		if (address == null || joined == null || address.equals(this.inUse)) {
			return;
		}
		this.failed = !ServerAddresses.link(joined, address);
		this.rebuildWidgets();
	}

	private void placeUse() {
		Button use = this.use;
		if (use == null) {
			return;
		}
		String selected = this.selected;
		int index = -1;
		for (int i = 0; i < this.rows.size(); i++) {
			if (this.rows.get(i).address().equals(selected)) {
				index = i - this.scroll;
			}
		}
		// The row in use has nothing to do.
		boolean shown = selected != null && index >= 0 && index < this.visibleRows && !selected.equals(this.inUse);
		use.setVisible(shown);
		use.active = shown;
		use.setPosition(this.width / 2 + LIST_WIDTH / 2 - 2 - use.getWidth(), shown ? this.rowY(index) + 2 : 0);
	}

	private int rowY(int index) {
		return LIST_TOP + 2 + index * PITCH;
	}

	private int maxScroll() {
		return Math.max(0, this.rows.size() - this.visibleRows);
	}

	private void scrollTo(int scroll) {
		this.scroll = Math.max(0, Math.min(scroll, this.maxScroll()));
		this.placeUse();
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
		// Drawn with the background, so the button goes on top of it, as in the Maps screen.
		//? if >=1.21.6 {
		graphics.nextStratum();
		//?}
		int cx = this.width / 2;
		int left = cx - LIST_WIDTH / 2;
		int right = left + LIST_WIDTH;
		graphics.centeredText(this.font, this.title, cx, 8, 0xFFFFFFFF);
		String joined = this.joined;
		Component hint = this.failed ? Component.translatable("diorama.addresses.not_saved")
			: Component.translatable("diorama.addresses.hint", joined == null ? "" : ServerAddresses.readable(joined));
		List<FormattedCharSequence> lines = this.font.split(hint, LIST_WIDTH);
		for (int i = 0; i < Math.min(2, lines.size()); i++) {
			graphics.centeredText(this.font, lines.get(i), cx, HINT_Y + i * 11, this.failed ? ERROR : HINT);
		}
		ScreenArt.list(graphics, 0, LIST_TOP, this.width, this.listBottom);
		if (this.rows.size() <= 1) {
			graphics.centeredText(this.font, Component.translatable("diorama.addresses.none"), cx, LIST_TOP + 2 + PITCH + 8, HINT);
		}
		for (int i = 0; i < this.visibleRows && this.scroll + i < this.rows.size(); i++) {
			Row row = this.rows.get(this.scroll + i);
			int y = this.rowY(i);
			boolean selected = row.address().equals(this.selected);
			if (selected) {
				ScreenArt.selection(graphics, left, y, right, y + ROW);
			}
			Button use = this.use;
			int room = right - (selected && use != null && use.isVisible() ? use.getWidth() + 6 : 6) - (left + TEXT_LEFT);
			String detail = row.detail();
			if (row.address().equals(this.inUse)) {
				String inUse = Component.translatable("diorama.maps.in_use").getString();
				detail = detail.isEmpty() ? inUse : inUse + "  ·  " + detail;
			}
			graphics.text(this.font, this.fit(row.name(), room), left + TEXT_LEFT, y + 4, 0xFFFFFFFF, true);
			graphics.text(this.font, this.fit(detail, room), left + TEXT_LEFT, y + 14, DETAIL, true);
		}
		if (this.maxScroll() > 0) {
			int track = this.listBottom - LIST_TOP;
			int handle = Math.max(ScreenArt.SCROLLER_MIN, Math.min(track - 8, track * this.visibleRows / Math.max(1, this.rows.size())));
			int top = (track - handle) * this.scroll / this.maxScroll();
			ScreenArt.scrollbar(graphics, right + 4, LIST_TOP, this.listBottom, handle, top);
		}
	}

	private static String date(long millis) {
		LocalDate day = Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate();
		return day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM));
	}

	private String fit(String text, int width) {
		if (this.font.width(text) <= width) {
			return text;
		}
		String ellipsis = CommonComponents.ELLIPSIS.getString();
		return this.font.plainSubstrByWidth(text, Math.max(0, width - this.font.width(ellipsis))) + ellipsis;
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

	// Mouse events came as separate numbers before 1.21.9.
	//? if >=1.21.9 {
	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		return super.mouseClicked(event, doubleClick) || this.clicked(event.x(), event.y(), event.button());
	}
	//?} else {
	/*@Override
	public boolean mouseClicked(double x, double y, int button) {
		return super.mouseClicked(x, y, button) || this.clicked(x, y, button);
	}
	*///?}

	/** A click no widget took: a row is selected, a second click uses it. */
	private boolean clicked(double x, double y, int button) {
		if (button != InputConstants.MOUSE_BUTTON_LEFT) {
			return false;
		}
		int row = this.rowAt(x, y);
		if (row < 0) {
			return false;
		}
		String address = this.rows.get(row).address();
		long now = System.currentTimeMillis();
		if (address.equals(this.lastClicked) && now - this.lastClick < DOUBLE_CLICK_MS) {
			this.use(address);
		} else {
			this.selected = address;
			this.placeUse();
		}
		this.lastClick = now;
		this.lastClicked = address;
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
