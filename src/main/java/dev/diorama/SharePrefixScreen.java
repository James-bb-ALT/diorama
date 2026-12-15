package dev.diorama;

import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointShare;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/**
 * Changes what Share in chat puts before a waypoint, for servers with more than one chat: a
 * character such as {@code !} for global chat, or a command such as {@code /g}. Shows what a share
 * sends with it.
 */
public final class SharePrefixScreen extends Screen {
	private static final int WIDTH = 260;
	private static final int LABEL = 0xFFA0A0A0;

	private final Screen parent;
	private @Nullable EditBox prefix;

	public SharePrefixScreen(Screen parent) {
		super(Component.translatable("diorama.settings.share_prefix"));
		this.parent = parent;
	}

	/** The prefix as the settings button shows it: None when there's none. */
	public static Component shown(String prefix) {
		return prefix.isBlank() ? Component.translatable("diorama.settings.share_prefix.none") : Component.literal(prefix.strip());
	}

	private int left() {
		return this.width / 2 - WIDTH / 2;
	}

	private int top() {
		return this.height / 2 - 40;
	}

	@Override
	protected void init() {
		int left = this.left();
		int top = this.top();
		String typed = this.prefix != null ? this.prefix.getValue() : Settings.get().sharePrefix;
		EditBox box = new EditBox(this.font, left, top + 16, WIDTH, 20, Component.translatable("diorama.settings.share_prefix"));
		box.setMaxLength(Settings.MAX_SHARE_PREFIX);
		box.setValue(typed);
		box.setHint(Component.translatable("diorama.share_prefix.empty"));
		this.prefix = this.addRenderableWidget(box);
		int third = (WIDTH - 8) / 3;
		this.addRenderableWidget(Button.builder(Component.translatable("diorama.waypoint.save"), b -> this.save())
			.bounds(left, top + 76, third, 20).build());
		this.addRenderableWidget(Button.builder(Component.translatable("diorama.share_prefix.clear"), b -> box.setValue(""))
			.bounds(left + third + 4, top + 76, third, 20).build());
		this.addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> this.onClose())
			.bounds(left + WIDTH - third, top + 76, third, 20).build());
		this.setInitialFocus(box);
	}

	private void save() {
		if (this.prefix != null) {
			Settings settings = Settings.get();
			settings.sharePrefix = Settings.cleanPrefix(this.prefix.getValue());
			settings.save();
		}
		this.onClose();
	}

	/** What sharing a waypoint called Base sends with the typed prefix, as much as fits. */
	private String example() {
		String prefix = Settings.cleanPrefix(this.prefix != null ? this.prefix.getValue() : Settings.get().sharePrefix);
		Waypoint base = new Waypoint("Base", 120, 64, -340, "minecraft:overworld", Waypoint.PALETTE[3]);
		String sent = WaypointShare.message(base, Settings.get().shareFormat, prefix).orElse("");
		String fits = this.font.plainSubstrByWidth(sent, WIDTH);
		return fits.length() < sent.length() ? this.font.plainSubstrByWidth(sent, WIDTH - this.font.width("...")) + "..." : sent;
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		// A 1.20.1 screen draws its own background.
		//? if <1.21 {
		/*this.renderBackground(graphics);
		*///?}
		super.extractRenderState(graphics);
		int left = this.left();
		int top = this.top();
		graphics.centeredText(this.font, this.title, this.width / 2, top - 12, 0xFFFFFFFF);
		graphics.text(this.font, Component.translatable("diorama.share_prefix.label"), left, top + 5, LABEL, true);
		graphics.text(this.font, Component.translatable("diorama.share_prefix.hint"), left, top + 42, LABEL, true);
		graphics.text(this.font, Component.literal(this.example()), left, top + 56, 0xFFFFFFFF, true);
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
