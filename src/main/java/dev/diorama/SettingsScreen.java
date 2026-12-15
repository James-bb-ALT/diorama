package dev.diorama;

import dev.diorama.addon.Addons;
import dev.diorama.addon.HudHides;
import dev.diorama.render.Pins;
import dev.diorama.render.TextSize;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntSupplier;
import dev.diorama.waypoint.ScreenArt;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.tabs.GridLayoutTab;
//? if >=26.2 {
import net.minecraft.client.gui.components.tabs.MenuTabBar;
//?}
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.components.tabs.TabNavigationBar;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.Screen;
//? if >=1.21.9 {
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
//?}
//? if >=1.21.6 {
import net.minecraft.client.gui.GuiPipeline;
//?}
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * The settings in vanilla tabs, one group at a time: a checkbox for each on/off setting, two to a
 * row, then a button for each choice and a slider for each number. The minimap stays sharp on the
 * right as a live preview, so a change shows on it straight away. A tab taller than the window
 * scrolls, as vanilla's options lists and Xaero's settings do, with the wheel or a scrollbar.
 */
public final class SettingsScreen extends Screen {
	/** Right edge of the settings side on a wide screen. */
	private static final int SIDE = 340;
	/** What the preview needs on the right at the default size: a 128 minimap, its frame and margin. */
	private static final int PREVIEW_ROOM = 140;
	/** The settings' width; two checkbox columns with a gap between them. */
	private static final int CONTENT = 280;
	private static final int COLUMN_GAP = 8;
	/** A heading's line, and the room over it that sets it apart from the row above. */
	private static final int HEADING = 11;
	private static final int HEADING_GAP = 4;
	/** Over the first checkbox, and under the last row once the row's own gap is added. */
	private static final int TOP = 10;
	private static final int BOTTOM = 6;
	/** A row of checkboxes, the room between them and the buttons, and a row of buttons or sliders. */
	private static final int CHECK_ROW = 22;
	private static final int AFTER_CHECKS = 8;
	private static final int ROW = 24;
	/** Kept free on the right for the scrollbar, and its gap to the settings. */
	private static final int GUTTER = 4 + ScreenArt.SCROLLBAR_WIDTH;
	/** How far a notch of the mouse wheel moves a tab. */
	private static final int WHEEL_STEP = 20;
	/** A checkbox column wide enough for any window: as narrow as it gets beside a scrollbar. */
	private static final int CHECK_COLUMN = (CONTENT - GUTTER - COLUMN_GAP) / 2;
	private static final int TAB_BAR_HEIGHT = 24;
	private static final Identifier LIST_BACKGROUND = Identifier.withDefaultNamespace("textures/gui/inworld_menu_list_background.png");

	private final @Nullable Screen parent;
	/**
	 * The shown tab's widgets. They're the screen's children for input and focus, but drawn by hand,
	 * cut off at the tab's area, so a scrolled tab never draws over its tab bar or Done.
	 */
	private final List<AbstractWidget> tabWidgets = new ArrayList<>();
	private final TabManager tabManager = new TabManager(this::addTabWidget, this::removeTabWidget);
	/** Where the tabs lay out: between the tab bar and the line over Done. */
	private @Nullable ScreenRectangle tabArea;
	private boolean draggingScrollbar;
	private final MinimapHud preview = new MinimapHud();
	private @Nullable TabNavigationBar tabBar;
	private List<Tab> tabs = List.of();
	/** Right edge of the settings side: left of the preview where there's room, else the whole screen. */
	private int side = SIDE;
	/** GPU baking's button, which says so if the check turns it off while the screen is open. */
	private @Nullable Button gpuBaking;
	private boolean gpuFailedShown;
	/** What addons hid, or whether one ran, when the Addons tab and the minimap's note last said so. */
	private int addonChanges;
	/** The mods the Addons tab has a row for, by mod ID. */
	private List<String> addonIds = List.of();
	private @Nullable SettingsTab minimapTab;
	private @Nullable AddonsTab addonsTab;
	/** The Addons tab's page, kept when the screen is made again. */
	private int addonPage;

	public SettingsScreen(@Nullable Screen parent) {
		super(Component.translatable("diorama.settings.title"));
		this.parent = parent;
	}

	@Override
	protected void init() {
		Settings s = Settings.get();
		// Resizing the window runs this again: stay on the same tab.
		Tab current = this.tabManager.getCurrentTab();
		int selected = current == null ? 0 : Math.max(0, this.tabs.indexOf(current));
		// And as far down it, as far as the new size lets it go.
		int keptScroll = current instanceof SettingsTab settings ? settings.scroll : 0;
		this.tabWidgets.clear();
		this.draggingScrollbar = false;
		this.side = Math.max(Math.min(SIDE, this.width - PREVIEW_ROOM), Math.min(this.width, CONTENT + 10));

		SettingsTab minimap = new SettingsTab("diorama.settings.minimap");
		minimap.toggle("minimap_shown", () -> s.minimap, v -> s.minimap = v);
		minimap.toggle("compass", () -> s.compass, v -> s.compass = v);
		minimap.toggle("coordinates", () -> s.coordinates, v -> s.coordinates = v);
		minimap.toggle("biome", () -> s.biome, v -> s.biome = v);
		minimap.toggle("auto_caves", () -> s.autoCaves, v -> s.autoCaves = v, ServerRules.caveMapsAllowed() ? null : false);
		minimap.toggle("prefer_surface", () -> s.preferSurface, v -> s.preferSurface = v);
		minimap.toggle("legible_caves", () -> s.legibleCaves, v -> s.legibleCaves = v);
		minimap.toggle("enlarge_toggle", () -> s.minimapEnlargeToggle, v -> s.minimapEnlargeToggle = v);
		minimap.open("position", MinimapPositionScreen.placeName(), () -> this.minecraft.gui.setScreen(new MinimapPositionScreen(this)));
		minimap.choice("game_time", Settings.GameTime.values(), () -> s.gameTime, v -> s.gameTime = v);
		// Beside Position, so the tab doesn't grow.
		minimap.lastTwoSideBySide();
		int sizes = (Settings.MAX_SIZE - Settings.MIN_SIZE) / Settings.SIZE_STEP + 1;
		minimap.slider("size", (s.minimapSize - Settings.MIN_SIZE) / Settings.SIZE_STEP, sizes,
			i -> s.minimapSize = Settings.MIN_SIZE + i * Settings.SIZE_STEP, i -> Component.literal(Integer.toString(Settings.MIN_SIZE + i * Settings.SIZE_STEP)));
		int enlargedSizes = (Settings.MAX_ENLARGED - Settings.MIN_ENLARGED) / Settings.ENLARGED_STEP + 1;
		minimap.slider("enlarged", (s.minimapEnlarged - Settings.MIN_ENLARGED) / Settings.ENLARGED_STEP, enlargedSizes,
			i -> s.minimapEnlarged = Settings.MIN_ENLARGED + i * Settings.ENLARGED_STEP,
			i -> Component.literal(java.math.BigDecimal.valueOf(Settings.MIN_ENLARGED + i * Settings.ENLARGED_STEP, 2).stripTrailingZeros().toPlainString() + "×"));
		minimap.slider("zoom", s.zoomStep(), Settings.ZOOMS.length, s::zoomStep, i -> Component.literal(Settings.ZOOMS[i] + "×"));
		// Three to a row, so the tab doesn't grow: it has no room for another row on a small screen.
		minimap.lastThreeSideBySide();
		int opacities = (Settings.MAX_OPACITY - Settings.MIN_OPACITY) / Settings.OPACITY_STEP + 1;
		minimap.slider("opacity", (Settings.snapOpacity(s.minimapOpacity) - Settings.MIN_OPACITY) / Settings.OPACITY_STEP, opacities,
			i -> s.minimapOpacity = Settings.MIN_OPACITY + i * Settings.OPACITY_STEP, i -> Component.literal((Settings.MIN_OPACITY + i * Settings.OPACITY_STEP) + "%"));
		int[] textSizes = TextSize.sizes();
		minimap.slider("text_size", nearestIndex(textSizes, s.minimapTextSize), textSizes.length, i -> s.minimapTextSize = textSizes[i], i -> Component.literal(textSizes[i] + "%"));
		minimap.slider("compass_size", nearestIndex(textSizes, s.minimapCompassSize), textSizes.length, i -> s.minimapCompassSize = textSizes[i], i -> Component.literal(textSizes[i] + "%"));
		minimap.lastThreeSideBySide();
		// Side by side, so the tab stays short enough for a small screen.
		minimap.choice("shape", Settings.Shape.values(), () -> s.minimapShape, v -> s.minimapShape = v);
		minimap.choice("frame", Settings.Frame.values(), () -> s.minimapFrame, v -> s.minimapFrame = v);
		// A button beside them and not a ninth checkbox: a fifth row of those doesn't fit a small screen.
		minimap.cycle("lock_north", () -> s.minimapLockNorth ? 1 : 0, 2, i -> s.minimapLockNorth = i == 1,
			i -> i == 1 ? net.minecraft.network.chat.CommonComponents.OPTION_ON : net.minecraft.network.chat.CommonComponents.OPTION_OFF);
		minimap.lastThreeSideBySide();
		this.addonChanges = HudHides.changes();
		List<Addons.Listed> addons = Addons.listed();
		this.addonIds = addons.stream().map(Addons.Listed::modId).toList();
		minimap.addonNote(addons);
		this.minimapTab = minimap;

		SettingsTab radar = new SettingsTab("diorama.settings.radar");
		Boolean radarSet = ServerRules.radarAllowed() ? null : false;
		radar.toggle("radar_minimap", () -> s.radarOnMinimap, v -> s.radarOnMinimap = v, radarSet);
		radar.toggle("radar_map", () -> s.radarOnMap, v -> s.radarOnMap = v, radarSet);
		radar.toggle("players", () -> s.radarPlayers, v -> s.radarPlayers = v);
		radar.toggle("hostile", () -> s.radarHostile, v -> s.radarHostile = v);
		radar.toggle("neutral", () -> s.radarNeutral, v -> s.radarNeutral = v);
		radar.toggle("passive", () -> s.radarPassive, v -> s.radarPassive = v);
		radar.toggle("items", () -> s.radarItems, v -> s.radarItems = v);
		// In the cell nine checkboxes left free: the tab is no taller for it.
		radar.toggle("item_pictures", () -> s.radarItemPictures, v -> s.radarItemPictures = v);
		radar.toggle("type_outline", () -> s.radarTypeOutline, v -> s.radarTypeOutline = v);
		radar.toggle("height_arrows", () -> s.radarHeightArrows, v -> s.radarHeightArrows = v);
		radar.choice("radar_style", Settings.RadarStyle.values(), () -> s.radarStyle, v -> s.radarStyle = v);
		int scales = (Settings.MAX_SCALE - Settings.MIN_SCALE) / Settings.SCALE_STEP + 1;
		radar.slider("icon_size", (s.radarIconScale - Settings.MIN_SCALE) / Settings.SCALE_STEP, scales,
			i -> s.radarIconScale = Settings.MIN_SCALE + i * Settings.SCALE_STEP, i -> Component.literal((Settings.MIN_SCALE + i * Settings.SCALE_STEP) + "%"));
		// Side by side, so the tab stays short enough for a small screen.
		radar.lastTwoSideBySide();
		radar.choice("player_names", Settings.NameTags.values(), () -> s.playerNames, v -> s.playerNames = v);
		int[] ranges = Settings.RANGES;
		radar.slider("range", indexOf(ranges, s.radarRange), ranges.length, i -> s.radarRange = ranges[i], i -> Component.literal(ranges[i] + " m"));
		radar.open("radar_categories", RadarCategoriesScreen.summary(), () -> this.minecraft.gui.setScreen(new RadarCategoriesScreen(this)));
		// Beside the range, so the tab doesn't grow.
		radar.lastTwoSideBySide();

		SettingsTab overlays = new SettingsTab("diorama.settings.overlays");
		overlays.toggle("chunk_grid", () -> s.chunkGrid, v -> s.chunkGrid = v);
		overlays.toggle("slime_chunks", () -> s.slimeChunks, v -> s.slimeChunks = v);
		// The map's own buttons, together.
		overlays.toggle("map_maps_button", () -> s.mapMapsButton, v -> s.mapMapsButton = v);
		overlays.toggle("map_dimension_button", () -> s.mapDimensionButton, v -> s.mapDimensionButton = v);
		overlays.toggle("map_waypoints_button", () -> s.mapWaypointsButton, v -> s.mapWaypointsButton = v);
		overlays.toggle("map_settings_button", () -> s.mapSettingsButton, v -> s.mapSettingsButton = v);
		overlays.toggle("map_coordinates", () -> s.mapCoordinates, v -> s.mapCoordinates = v);
		Settings.SpawnSpots[] spots = Settings.SpawnSpots.values();
		overlays.cycle("spawn_spots", () -> s.spawnSpots.ordinal(), spots.length, i -> s.spawnSpots = spots[i],
			i -> Component.translatable("diorama.settings.spawn_spots." + spots[i].name().toLowerCase(Locale.ROOT)));
		if (Claims.supported()) {
			overlays.choice("claims", Settings.ClaimsShown.values(), () -> s.claims, v -> s.claims = v);
		}
		overlays.choice("drawings", Settings.DrawingsShown.values(), () -> s.drawings, v -> s.drawings = v);
		// The map in a browser; beside Drawings, so the tab doesn't grow.
		overlays.choice("web_map", Settings.WebMap.values(), () -> s.webMap, v -> s.webMap = v);
		overlays.lastTwoSideBySide();
		overlays.choice("world_border", Settings.WorldBorderShown.values(), () -> s.worldBorder, v -> s.worldBorder = v);

		SettingsTab waypoints = new SettingsTab("diorama.settings.waypoints");
		waypoints.toggle("waypoints_map", () -> s.waypointsOnMap, v -> s.waypointsOnMap = v);
		waypoints.toggle("waypoints_world", () -> s.waypointsInWorld, v -> s.waypointsInWorld = v);
		waypoints.toggle("deaths", () -> s.deathMarkers, v -> s.deathMarkers = v);
		waypoints.toggle("deaths_reached", () -> s.removeReachedDeaths, v -> s.removeReachedDeaths = v);
		waypoints.toggle("beds", () -> s.bedMarkers, v -> s.bedMarkers = v);
		waypoints.toggle("portals", () -> s.portalMarkers, v -> s.portalMarkers = v);
		waypoints.toggle("map_add_waypoints", () -> s.mapAddWaypoints, v -> s.mapAddWaypoints = v);
		waypoints.toggle("portals_world", () -> s.portalMarkersInWorld, v -> s.portalMarkersInWorld = v);
		waypoints.toggle("teleportation", () -> s.allowTeleport, v -> s.allowTeleport = v, ServerRules.teleportAllowed() ? null : false);
		// Where new waypoints show, three boxes on a screen of their own, first under the checkboxes
		// that say where waypoints show.
		waypoints.open("new_waypoints", () -> this.minecraft.gui.setScreen(new NewWaypointsScreen(this)));
		// What the world's labels say, the whole row so every choice shows in full; then how big they
		// are and how see-through the pins are, which together set how they look in the world.
		waypoints.choice("waypoint_labels", Settings.WaypointLabels.values(), () -> s.waypointLabels, v -> s.waypointLabels = v);
		int[] labelSizes = TextSize.sizes();
		waypoints.slider("waypoint_text_size", nearestIndex(labelSizes, s.waypointWorldTextSize), labelSizes.length, i -> s.waypointWorldTextSize = labelSizes[i], i -> Component.literal(labelSizes[i] + "%"));
		int worldOpacities = (Settings.MAX_OPACITY - Settings.MIN_OPACITY) / Settings.OPACITY_STEP + 1;
		waypoints.slider("waypoint_opacity", (Settings.snapOpacity(s.waypointWorldOpacity) - Settings.MIN_OPACITY) / Settings.OPACITY_STEP, worldOpacities,
			i -> s.waypointWorldOpacity = Settings.MIN_OPACITY + i * Settings.OPACITY_STEP, i -> Component.literal((Settings.MIN_OPACITY + i * Settings.OPACITY_STEP) + "%"));
		waypoints.lastTwoSideBySide();
		int[] distances = Settings.WAYPOINT_DISTANCES;
		waypoints.slider("waypoint_distance", indexOf(distances, s.waypointDistance), distances.length, i -> s.waypointDistance = distances[i],
			i -> distances[i] == 0 ? Component.translatable("diorama.settings.waypoint_distance.any") : Component.literal(distances[i] + " m"));
		// Beside the distance, which decides how far off a beam shows too.
		waypoints.choice("waypoint_beams", Settings.Beams.values(), () -> s.waypointBeams, v -> s.waypointBeams = v);
		waypoints.lastTwoSideBySide();
		int[] pinSizes = Pins.sizes();
		waypoints.heading("waypoint_size");
		waypoints.slider("waypoint_size_minimap", nearestIndex(pinSizes, s.waypointMinimapSize), pinSizes.length, i -> s.waypointMinimapSize = pinSizes[i], i -> Component.literal(pinSizes[i] + "%"));
		waypoints.slider("waypoint_size_map", nearestIndex(pinSizes, s.waypointMapSize), pinSizes.length, i -> s.waypointMapSize = pinSizes[i], i -> Component.literal(pinSizes[i] + "%"));
		waypoints.slider("waypoint_size_world", nearestIndex(pinSizes, s.waypointWorldSize), pinSizes.length, i -> s.waypointWorldSize = pinSizes[i], i -> Component.literal(pinSizes[i] + "%"));
		waypoints.lastThreeSideBySide();
		// The whole row, so a long command shows in full.
		waypoints.open("teleport_command", Component.literal("/" + s.teleportCommand), () -> this.minecraft.gui.setScreen(new TeleportCommandScreen(this)));
		// How Share in chat writes a waypoint, and what goes before it, side by side.
		waypoints.choice("share_format", Settings.ShareFormat.values(), () -> s.shareFormat, v -> s.shareFormat = v);
		waypoints.open("share_prefix", SharePrefixScreen.shown(s.sharePrefix), () -> this.minecraft.gui.setScreen(new SharePrefixScreen(this)));
		waypoints.lastTwoSideBySide();

		SettingsTab look = new SettingsTab("diorama.settings.look");
		look.toggle("outlines", () -> s.outlines, v -> s.outlines = v);
		look.choice("day_night", Settings.DayNight.values(), () -> s.dayNight, v -> {
			s.dayNight = v;
			// The map's day and night switch goes back to what the player picks here, not to what it was before.
			dev.diorama.render.NightLook.forgetFlip();
		});
		look.toggle("rounded_fog", () -> s.roundedFog, v -> s.roundedFog = v);
		look.toggle("fog_of_war", () -> s.alwaysFogOfWar, v -> s.alwaysFogOfWar = v, ServerRules.fogOfWarForced() ? true : null);
		look.toggle("saved_chunks", () -> s.mapSavedChunks, v -> s.mapSavedChunks = v);
		look.open("map_off", DimensionsScreen.summary(), () -> this.minecraft.gui.setScreen(new DimensionsScreen(this)));
		Settings.Quality[] qualities = Settings.Quality.values();
		look.cycle("quality", () -> s.quality.ordinal(), qualities.length, i -> s.quality = qualities[i],
			i -> Component.translatable("diorama.settings.quality." + qualities[i].name().toLowerCase(Locale.ROOT)));
		// On, but turned itself off on this graphics card: say why. Turning it back on tries again.
		this.gpuBaking = look.cycle("gpu_baking", () -> s.gpuBaking ? 1 : 0, 2, i -> {
			s.gpuBaking = i == 1;
			if (s.gpuBaking) {
				dev.diorama.render.gpu.GpuBakeCheck.retry();
				this.gpuFailedShown = dev.diorama.render.gpu.GpuBakeCheck.failed();
			}
		}, SettingsScreen::gpuBakingValue);
		this.gpuFailedShown = dev.diorama.render.gpu.GpuBakeCheck.failed();
		look.cycle("arrow_color", () -> s.arrowColor, Settings.ARROW_COLORS.length, i -> s.arrowColor = i,
			//? if >=1.21 {
			i -> Component.translatable("diorama.settings.arrow_color." + Settings.ARROW_COLOR_NAMES[i]).withColor(Settings.ARROW_COLORS[i]));
			//?} else {
			/*i -> Component.translatable("diorama.settings.arrow_color." + Settings.ARROW_COLOR_NAMES[i]).withStyle(style -> style.withColor(Settings.ARROW_COLORS[i])));
			*///?}
		int arrowSizes = (Settings.MAX_ARROW_SIZE - Settings.MIN_ARROW_SIZE) / Settings.ARROW_SIZE_STEP + 1;
		look.slider("arrow_size", (Settings.snapArrowSize(s.arrowSize) - Settings.MIN_ARROW_SIZE) / Settings.ARROW_SIZE_STEP, arrowSizes,
			i -> s.arrowSize = Settings.MIN_ARROW_SIZE + i * Settings.ARROW_SIZE_STEP, i -> Component.literal((Settings.MIN_ARROW_SIZE + i * Settings.ARROW_SIZE_STEP) + "%"));
		// Beside its colour, so the tab doesn't grow.
		look.lastTwoSideBySide();

		// Only with an addon installed, so the screen is as it was without one.
		List<Tab> tabs = new ArrayList<>(List.of(minimap, radar, overlays, waypoints, look));
		this.addonsTab = addons.isEmpty() ? null : new AddonsTab(addons);
		if (this.addonsTab != null) {
			tabs.add(this.addonsTab);
		}
		Tab[] all = tabs.toArray(new Tab[0]);

		// Vanilla's tab bar, over the settings side instead of the whole screen. It's drawn by hand
		// (extractRenderState), clipped to the side: its separator line runs on past the last tab.
		//? if >=26.4 {
		// From 26.4 the bar holds each tab's title, not the tab.
		MenuTabBar.Builder builder = MenuTabBar.builder(this.tabManager, this.side);
		for (Tab tab : all) {
			builder.addTab(tab instanceof SettingsTab settingsTab ? settingsTab.title : ((AddonsTab) tab).title, tab);
		}
		MenuTabBar bar = builder.build();
		bar.arrangeElements(this.side);
		//?} else if >=26.2 {
		/*MenuTabBar bar = MenuTabBar.builder(this.tabManager, this.side).addTabs(all).build();
		bar.arrangeElements(this.side);
		*///?} else if >=26.1 {
		/*TabNavigationBar bar = TabNavigationBar.builder(this.tabManager, this.side).addTabs(all).build();
		bar.updateWidth(this.side);
		*///?} else {
		/*TabNavigationBar bar = TabNavigationBar.builder(this.tabManager, this.side).addTabs(all).build();
		bar.setWidth(this.side);
		bar.arrangeElements();
		*///?}
		this.tabs = List.copyOf(tabs);
		this.tabBar = this.addWidget(bar);
		this.addRenderableWidget(Button.builder(Component.translatable("gui.done"), b -> this.onClose())
			.bounds(this.side / 2 - 100, this.height - 26, 200, 20).build());
		this.tabArea = new ScreenRectangle(0, TAB_BAR_HEIGHT, this.side, this.listBottom() - TAB_BAR_HEIGHT);
		this.tabManager.setTabArea(this.tabArea);
		if (selected < tabs.size() && tabs.get(selected) instanceof SettingsTab shown) {
			shown.scroll = keptScroll;
		}
		bar.selectTab(selected, false);
	}

	private static Component gpuBakingValue(int on) {
		dev.diorama.render.gpu.GpuBakeCheck.Off off = dev.diorama.render.gpu.GpuBakeCheck.off();
		return Component.translatable(on == 0 ? "options.off" : off == null ? "options.on" : switch (off) {
			case NO_MATCH -> "diorama.settings.gpu_baking.no_match";
			case TOO_SLOW -> "diorama.settings.gpu_baking.too_slow";
			case CRASHED -> "diorama.settings.gpu_baking.crashed";
		});
	}

	@Override
	public void tick() {
		super.tick();
		// An addon hid or showed something, failed, or the player switched one: the Addons tab's
		// lines and the minimap's note say so, changed where they are, so the widget the player is
		// on keeps the focus.
		if (HudHides.changes() != this.addonChanges) {
			List<Addons.Listed> addons = Addons.listed();
			if (addons.stream().map(Addons.Listed::modId).toList().equals(this.addonIds)) {
				this.addonChanges = HudHides.changes();
				if (this.minimapTab != null) {
					this.minimapTab.showAddonNote(addons);
					this.layOutIfShown(this.minimapTab);
				}
				if (this.addonsTab != null) {
					this.addonsTab.update(addons);
					this.layOutIfShown(this.addonsTab);
				}
			} else if (!this.isDragging()) {
				// Other rows: only when the addons started after the screen was made, which is the
				// first tick at the title screen.
				this.rebuildWidgets();
			}
		}
		boolean failed = dev.diorama.render.gpu.GpuBakeCheck.failed();
		if (this.gpuBaking != null && failed != this.gpuFailedShown) {
			this.gpuFailedShown = failed;
			this.gpuBaking.setMessage(label(Component.translatable("diorama.settings.gpu_baking"), gpuBakingValue(Settings.get().gpuBaking ? 1 : 0)));
		}
	}

	/** Lays the tab out again where it is, if it's the one showing; the others are laid out when picked. */
	private void layOutIfShown(GridLayoutTab tab) {
		ScreenRectangle area = tab instanceof SettingsTab settings ? settings.area : tab instanceof AddonsTab addons ? addons.area : null;
		if (this.tabManager.getCurrentTab() == tab && area != null) {
			tab.doLayout(area);
		}
	}

	private int listBottom() {
		return this.height - 33;
	}

	/** Shows the tab with this index, as clicking it does. For tests. */
	public void selectTab(int index) {
		if (this.tabBar != null) {
			this.tabBar.selectTab(index, false);
		}
	}

	/** How far down the shown tab is scrolled, and how far it can go. For tests. */
	public int scroll() {
		return this.tabManager.getCurrentTab() instanceof SettingsTab tab ? tab.scroll : 0;
	}

	public int maxScroll() {
		return this.tabManager.getCurrentTab() instanceof SettingsTab tab ? tab.maxScroll() : 0;
	}

	/** The shown tab's widgets, in the order they're laid out. For tests. */
	public List<AbstractWidget> tabWidgets() {
		return List.copyOf(this.tabWidgets);
	}

	/** The part of the screen the tabs show in, which they're cut off at. */
	public @Nullable ScreenRectangle tabArea() {
		return this.tabArea;
	}

	/**
	 * Scrolls the shown tab just far enough for the whole widget to show, as vanilla's lists do for
	 * the one the keyboard moves to. Tests click through this too, as a player scrolls to a setting.
	 */
	public void reveal(AbstractWidget widget) {
		if (!(this.tabManager.getCurrentTab() instanceof SettingsTab tab) || tab.area == null || !this.tabWidgets.contains(widget)) {
			return;
		}
		int top = tab.area.top() + 4;
		int bottom = tab.area.bottom() - 4;
		if (widget.getY() < top) {
			tab.scrollTo(tab.scroll - (top - widget.getY()));
		} else if (widget.getBottom() > bottom) {
			tab.scrollTo(tab.scroll + Math.min(widget.getBottom() - bottom, widget.getY() - top));
		}
	}

	private void addTabWidget(AbstractWidget widget) {
		this.tabWidgets.add(widget);
		this.addWidget(widget);
	}

	/** A tab's widget leaving with it: the tab starts at the top again when it's next picked. */
	private void removeTabWidget(AbstractWidget widget) {
		this.tabWidgets.remove(widget);
		this.removeWidget(widget);
		if (this.tabManager.getCurrentTab() instanceof SettingsTab tab) {
			tab.scroll = 0;
		}
	}

	private static boolean inside(@Nullable ScreenRectangle area, double x, double y) {
		return area != null && x >= area.left() && x < area.right() && y >= area.top() && y < area.bottom();
	}

	/**
	 * A mouse event, with the tab's widgets kept out of it where they're cut off: a click above or
	 * below the tab's area never reaches a widget scrolled under the tab bar or Done.
	 */
	private boolean clipped(double x, double y, BooleanSupplier event) {
		if (inside(this.tabArea, x, y)) {
			return event.getAsBoolean();
		}
		List<AbstractWidget> hidden = new ArrayList<>();
		for (AbstractWidget widget : this.tabWidgets) {
			if (widget.isVisible() && x >= widget.getX() && x < widget.getRight() && y >= widget.getY() && y < widget.getBottom()) {
				widget.setVisible(false);
				hidden.add(widget);
			}
		}
		try {
			return event.getAsBoolean();
		} finally {
			hidden.forEach(widget -> widget.setVisible(true));
		}
	}

	/** A left click on the scrollbar takes hold of it, and moves the tab to where it was clicked. */
	private boolean grabScrollbar(double x, double y) {
		if (this.tabManager.getCurrentTab() instanceof SettingsTab tab && tab.barX >= 0 && tab.area != null
			&& x >= tab.barX && x < tab.barX + ScreenArt.SCROLLBAR_WIDTH && y >= tab.area.top() && y < tab.area.bottom()) {
			this.draggingScrollbar = true;
			this.dragScrollbar(y);
			return true;
		}
		return false;
	}

	/** The scrollbar's handle follows the mouse, its middle on it, while it's held. */
	private boolean dragScrollbar(double y) {
		if (!this.draggingScrollbar || !(this.tabManager.getCurrentTab() instanceof SettingsTab tab) || tab.area == null) {
			return false;
		}
		int handle = tab.handle();
		int track = tab.area.height() - handle;
		double along = track <= 0 ? 0 : (y - tab.area.top() - handle / 2.0) / track;
		tab.scrollTo((int) Math.round(along * tab.maxScroll()));
		return true;
	}

	/** The wheel over the settings side scrolls the shown tab, wherever the pointer is on it. */
	private boolean wheel(double x, double y, double amount) {
		if (x < this.side && inside(this.tabArea, x, y) && this.tabManager.getCurrentTab() instanceof SettingsTab tab && tab.maxScroll() > 0) {
			tab.scrollTo(tab.scroll - (int) Math.round(amount * WHEEL_STEP));
			return true;
		}
		return false;
	}

	@Override
	public void setFocused(@Nullable GuiEventListener focused) {
		super.setFocused(focused);
		// Moved to with Tab or the arrow keys: scrolled to, as vanilla's lists do.
		if (focused instanceof AbstractWidget widget && this.minecraft != null && this.minecraft.getLastInputType().isKeyboard()) {
			this.reveal(widget);
		}
	}

	/**
	 * The settings in one tab: checkboxes two to a row, then buttons and sliders the full width, or
	 * two or three to a row. Scrolls when it's taller than its area.
	 */
	private final class SettingsTab extends GridLayoutTab {
		private final List<AbstractWidget> checkboxes = new ArrayList<>();
		private final List<AbstractWidget> wide = new ArrayList<>();
		/** Wide widgets that share a row with the one after them. */
		private final java.util.Set<AbstractWidget> pairedWithNext = new java.util.HashSet<>();
		private final java.util.Set<AbstractWidget> tripled = new java.util.HashSet<>();
		private final java.util.Set<AbstractWidget> headings = new java.util.HashSet<>();
		/** Whether the tab says which of its settings the server sets. */
		private boolean serverNoted;
		/** The line saying which addon hides the minimap: there with an addon installed, shown while one does. */
		private @Nullable StringWidget addonNote;
		private @Nullable ScreenRectangle area;
		/** How far down the tab is scrolled, and how tall it is, its margins included. */
		private int scroll;
		private int contentHeight;
		/** The scrollbar's left edge, or -1 while the whole tab fits. */
		private int barX = -1;
		private final Component title;

		SettingsTab(String key) {
			//? if <26.4 {
			/*super(Component.translatable(key));
			*///?}
			this.title = Component.translatable(key);
		}

		void toggle(String key, BooleanSupplier get, Consumer<Boolean> set) {
			this.toggle(key, get, set, null);
		}

		/**
		 * A checkbox; with {@code serverSet}, the value the server decides, greyed out at that value.
		 * The player's own setting stays as saved, for when they leave.
		 */
		void toggle(String key, BooleanSupplier get, Consumer<Boolean> set, @Nullable Boolean serverSet) {
			boolean shown = serverSet != null ? serverSet : get.getAsBoolean();
			Checkbox checkbox = checkbox(Component.translatable("diorama.settings." + key), SettingsScreen.this.font, shown, CHECK_COLUMN, set);
			// Not through the builder: from 26.2 it keeps a tooltip only for a label too long to show.
			checkbox.setTooltip(serverSet == null ? tooltip(key) : Tooltip.create(Component.empty().append(serverSetLine(false)).append("\n\n")
				.append(Component.translatable("diorama.settings." + key + ".tooltip"))));
			if (serverSet != null) {
				checkbox.active = false;
				checkbox.setAlpha(0.5F);
				if (!this.serverNoted) {
					this.serverNoted = true;
					// First of the wide ones, so it's the line under the checkboxes.
					StringWidget note = new StringWidget(serverSetLine(true), SettingsScreen.this.font);
					this.headings.add(note);
					this.wide.add(0, note);
				}
			}
			this.checkboxes.add(checkbox);
		}

		Button cycle(String key, IntSupplier get, int count, IntConsumer set, IntFunction<Component> name) {
			Component label = Component.translatable("diorama.settings." + key);
			Button button = Button.builder(label(label, name.apply(get.getAsInt())), b -> {
				int next = (get.getAsInt() + 1) % count;
				set.accept(next);
				Settings.get().save();
				b.setMessage(label(label, name.apply(next)));
			}).size(CONTENT, 20).tooltip(tooltip(key)).build();
			this.wide.add(button);
			return button;
		}

		/** A button that steps through an enum's values, named diorama.settings.<key>.<value>. */
		<E extends Enum<E>> Button choice(String key, E[] values, java.util.function.Supplier<E> get, Consumer<E> set) {
			return this.cycle(key, () -> get.get().ordinal(), values.length, i -> set.accept(values[i]),
				i -> Component.translatable("diorama.settings." + key + "." + values[i].name().toLowerCase(Locale.ROOT)));
		}

		/** A button showing the setting's value that opens a screen to change it. */
		void open(String key, Component value, Runnable press) {
			Component label = Component.translatable("diorama.settings." + key);
			this.wide.add(Button.builder(label(label, value), b -> press.run()).size(CONTENT, 20).tooltip(tooltip(key)).build());
		}

		/** A button that opens a screen of settings, named for them ("New waypoints..."), as vanilla's Controls... is. */
		void open(String key, Runnable press) {
			this.wide.add(Button.builder(Component.translatable("diorama.settings." + key), b -> press.run()).size(CONTENT, 20).tooltip(tooltip(key)).build());
		}

		void slider(String key, int index, int count, IntConsumer set, IntFunction<Component> name) {
			StepSlider slider = new StepSlider(Component.translatable("diorama.settings." + key), index, count, set, name);
			slider.setTooltip(tooltip(key));
			this.wide.add(slider);
		}

		void lastTwoSideBySide() {
			this.pairedWithNext.add(this.wide.get(this.wide.size() - 2));
		}

		void lastThreeSideBySide() {
			this.tripled.add(this.wide.get(this.wide.size() - 3));
		}

		/** A line of text over the next widgets, naming them together. */
		void heading(String key) {
			StringWidget heading = new StringWidget(Component.translatable("diorama.settings." + key), SettingsScreen.this.font);
			this.headings.add(heading);
			this.wide.add(heading);
		}

		/**
		 * While an addon hides the minimap, the line under the checkboxes says which, and where to
		 * switch it off, as the server's note does for what a server sets. It takes the server's
		 * slot, and the server's note wins it: a tab has room for one line there, the greyed-out
		 * checkbox has nothing else saying why, and the Addons tab says which addon hides what.
		 */
		void addonNote(List<Addons.Listed> addons) {
			if (addons.isEmpty() || this.serverNoted) {
				return;
			}
			this.addonNote = new StringWidget(Component.empty(), SettingsScreen.this.font);
			this.headings.add(this.addonNote);
			// First of the wide ones, so it's the line under the checkboxes.
			this.wide.add(0, this.addonNote);
			this.showAddonNote(addons);
		}

		/** Shows the addon line while an addon hides the minimap, naming it, and hides it otherwise. */
		void showAddonNote(List<Addons.Listed> addons) {
			if (this.addonNote == null) {
				return;
			}
			List<String> hiding = addons.stream().filter(one -> one.running() && one.allowed() && one.minimap()).map(Addons.Listed::name).toList();
			Component note = Component.translatable("diorama.settings.addons.minimap_hidden", hiding.isEmpty() ? "" : hiding.get(0));
			if (hiding.size() != 1 || SettingsScreen.this.font.width(note) > CONTENT) {
				note = Component.translatable("diorama.settings.addons.minimap_hidden_any");
			}
			this.addonNote.setMessage(note.copy().withStyle(net.minecraft.ChatFormatting.GRAY));
			this.addonNote.setVisible(HudHides.minimapHidden());
		}

		@Override
		public void visitChildren(Consumer<AbstractWidget> consumer) {
			this.checkboxes.forEach(consumer);
			this.wide.forEach(consumer);
		}

		@Override
		public void doLayout(ScreenRectangle area) {
			this.area = area;
			// Centred while it all fits; scrolling, a little narrower, with the scrollbar beside it.
			int content = Math.min(CONTENT, area.width() - 10);
			this.contentHeight = this.place(area.left() + (area.width() - content) / 2, content, area.top());
			if (this.contentHeight <= area.height()) {
				this.scroll = 0;
				this.barX = -1;
				return;
			}
			content = Math.min(CONTENT, area.width() - 10 - GUTTER);
			int left = area.left() + (area.width() - GUTTER - content) / 2;
			this.scroll = Math.max(0, Math.min(this.scroll, this.maxScroll()));
			this.place(left, content, area.top() - this.scroll);
			this.barX = left + content + 4;
		}

		int maxScroll() {
			return this.area == null ? 0 : Math.max(0, this.contentHeight - this.area.height());
		}

		void scrollTo(int scroll) {
			int to = Math.max(0, Math.min(scroll, this.maxScroll()));
			if (to != this.scroll && this.area != null) {
				this.scroll = to;
				this.doLayout(this.area);
			}
		}

		/** The scrollbar handle's height: the share of the tab that shows, as vanilla's lists draw it. */
		int handle() {
			int track = this.area == null ? 0 : this.area.height();
			return Math.max(ScreenArt.SCROLLER_MIN, Math.min(track - 8, track * track / Math.max(1, this.contentHeight)));
		}

		/** Places every widget from {@code top}, {@code content} wide from {@code left}; returns how tall the tab is. */
		private int place(int left, int content, int top) {
			int column = (content - COLUMN_GAP) / 2;
			int y = top + TOP;
			for (int i = 0; i < this.checkboxes.size(); i++) {
				this.checkboxes.get(i).setPosition(left + (i % 2) * (column + COLUMN_GAP), y + (i / 2) * CHECK_ROW);
			}
			if (!this.checkboxes.isEmpty()) {
				y += (this.checkboxes.size() + 1) / 2 * CHECK_ROW + AFTER_CHECKS;
			}
			for (int i = 0; i < this.wide.size(); i++) {
				AbstractWidget widget = this.wide.get(i);
				if (this.headings.contains(widget)) {
					// The addon line takes no room while it isn't shown.
					if (!widget.isVisible()) {
						continue;
					}
					y += HEADING_GAP;
					widget.setPosition(left, y);
					widget.setWidth(content);
					y += HEADING;
					continue;
				}
				if (this.tripled.contains(widget)) {
					int third = (content - 8) / 3;
					for (int j = 0; j < 3; j++) {
						AbstractWidget part = this.wide.get(i + j);
						part.setPosition(left + j * (content - third) / 2, y);
						part.setWidth(third);
					}
					i += 2;
				} else if (this.pairedWithNext.contains(widget) && i + 1 < this.wide.size()) {
					AbstractWidget next = this.wide.get(++i);
					int half = (content - 4) / 2;
					widget.setPosition(left, y);
					widget.setWidth(half);
					next.setPosition(left + content - half, y);
					next.setWidth(half);
				} else {
					widget.setPosition(left, y);
					widget.setWidth(content);
				}
				y += ROW;
			}
			return y + BOTTOM - top;
		}
	}

	/**
	 * The mods using Diorama's API, one to a row: a tick by the mod's name for whether it may hide
	 * parts of Diorama, and what it's doing on the line under it, as vanilla's pack list puts a
	 * description under each name. Only there with one installed. A page at a time when there are
	 * more than fit. The lines change in place as addons do things ({@link #update}), so the row
	 * the player is on keeps the focus.
	 */
	private final class AddonsTab extends GridLayoutTab {
		/** Between the checkbox and the line under it, and under that line. */
		private static final int GAP = 2;
		private final MultiLineTextWidget about;
		private final List<Checkbox> ticks = new ArrayList<>();
		private final List<StringWidget> states = new ArrayList<>();
		private final Button back;
		private final Button next;
		private @Nullable ScreenRectangle area;
		private final Component title = Component.translatable("diorama.settings.addons");

		AddonsTab(List<Addons.Listed> addons) {
			//? if <26.4 {
			/*super(Component.translatable("diorama.settings.addons"));
			*///?}
			net.minecraft.client.gui.Font font = SettingsScreen.this.font;
			this.about = new MultiLineTextWidget(Component.translatable("diorama.settings.addons.about").withStyle(net.minecraft.ChatFormatting.GRAY), font);
			this.about.setMaxWidth(CONTENT);
			for (Addons.Listed addon : addons) {
				StringWidget line = new StringWidget(Component.translatable(state(addon)).withStyle(net.minecraft.ChatFormatting.GRAY), font);
				// Cut short only past the row's width, which few names reach.
				Checkbox tick = checkbox(Component.literal(fit(font, addon.name(), CONTENT - 24)), font, addon.allowed(), CONTENT, allowed -> {
					java.util.Set<String> off = Settings.get().addonHidesOff;
					if (allowed) {
						off.remove(addon.modId());
					} else {
						off.add(addon.modId());
					}
				});
				tick.setTooltip(Tooltip.create(Component.translatable("diorama.settings.addons.tooltip", addon.name(), addon.modId())));
				this.ticks.add(tick);
				this.states.add(line);
			}
			this.back = Button.builder(Component.literal("<"), b -> this.turn(-1)).size(20, 20).build();
			this.next = Button.builder(Component.literal(">"), b -> this.turn(1)).size(20, 20).build();
		}

		/** The same mods as the rows, in the same order, as they are now: each row's line says what its mod does now. */
		void update(List<Addons.Listed> addons) {
			for (int i = 0; i < this.states.size(); i++) {
				this.states.get(i).setMessage(Component.translatable(state(addons.get(i))).withStyle(net.minecraft.ChatFormatting.GRAY));
			}
		}

		/** What the addon is doing, in a few words: stopped, hiding something (or kept from it), or just running. */
		private static String state(Addons.Listed addon) {
			if (!addon.running()) {
				return "diorama.settings.addons.stopped";
			}
			String parts = addon.minimap() && addon.worldWaypoints() ? "both" : addon.minimap() ? "minimap" : addon.worldWaypoints() ? "world_waypoints" : null;
			if (parts == null) {
				return "diorama.settings.addons.running";
			}
			return "diorama.settings.addons." + (addon.allowed() ? "hiding." : "wants.") + parts;
		}

		/** The name, cut to fit {@code width} with an ellipsis. */
		private static String fit(net.minecraft.client.gui.Font font, String name, int width) {
			if (font.width(name) <= width) {
				return name;
			}
			return font.plainSubstrByWidth(name, Math.max(0, width - font.width("..."))) + "...";
		}

		private void turn(int pages) {
			SettingsScreen.this.addonPage += pages;
			if (this.area != null) {
				this.doLayout(this.area);
			}
		}

		@Override
		public void visitChildren(Consumer<AbstractWidget> consumer) {
			consumer.accept(this.about);
			for (int i = 0; i < this.ticks.size(); i++) {
				consumer.accept(this.ticks.get(i));
				consumer.accept(this.states.get(i));
			}
			consumer.accept(this.back);
			consumer.accept(this.next);
		}

		@Override
		public void doLayout(ScreenRectangle area) {
			this.area = area;
			int content = Math.min(CONTENT, area.width() - 10);
			int left = area.left() + (area.width() - content) / 2;
			int y = area.top() + 6;
			this.about.setMaxWidth(content);
			this.about.setPosition(left, y);
			y += this.about.getHeight() + 6;
			// The checkbox, its state under its label, and a gap: 30 where a checkbox is 17 high, 33 on 1.20.1.
			int tickHeight = this.ticks.isEmpty() ? 20 : this.ticks.get(0).getHeight();
			int row = tickHeight + GAP + SettingsScreen.this.font.lineHeight + GAP;
			int perPage = Math.max(1, (area.bottom() - y) / row);
			int pages = (this.ticks.size() + perPage - 1) / perPage;
			if (pages > 1) {
				// Room for the page buttons under the rows.
				perPage = Math.max(1, (area.bottom() - y - 22) / row);
				pages = (this.ticks.size() + perPage - 1) / perPage;
			}
			int page = Math.max(0, Math.min(pages - 1, SettingsScreen.this.addonPage));
			SettingsScreen.this.addonPage = page;
			for (int i = 0; i < this.ticks.size(); i++) {
				int slot = i - page * perPage;
				boolean shown = slot >= 0 && slot < perPage;
				Checkbox tick = this.ticks.get(i);
				StringWidget state = this.states.get(i);
				tick.setVisible(shown);
				state.setVisible(shown);
				int rowY = y + Math.max(0, Math.min(perPage - 1, slot)) * row;
				tick.setPosition(left, rowY);
				// Under the name, where the checkbox's label starts: 4 past the box, which is as high as the checkbox.
				state.setPosition(left + tickHeight + 4, rowY + tickHeight + GAP);
				state.setWidth(Math.min(content - tickHeight - 4, SettingsScreen.this.font.width(state.getMessage())));
			}
			this.back.setVisible(pages > 1);
			this.next.setVisible(pages > 1);
			this.back.active = page > 0;
			this.next.active = page < pages - 1;
			this.back.setPosition(left, y + perPage * row);
			this.next.setPosition(left + content - 20, y + perPage * row);
		}
	}

	/**
	 * A slider over a list of values, one equal stretch of the track each, the way vanilla's
	 * option sliders pick a whole number. Saves when the value it points at changes.
	 */
	static final class StepSlider extends AbstractSliderButton {
		private final Component name;
		private final int count;
		private final IntConsumer set;
		private final IntFunction<Component> valueName;
		private int index;

		StepSlider(Component name, int index, int count, IntConsumer set, IntFunction<Component> valueName) {
			super(0, 0, CONTENT, 20, Component.empty(), index <= 0 ? 0 : index >= count - 1 ? 1 : (index + 0.5) / count);
			this.name = name;
			this.count = count;
			this.set = set;
			this.valueName = valueName;
			this.index = Math.max(0, Math.min(count - 1, index));
			this.updateMessage();
		}

		@Override
		protected void updateMessage() {
			this.setMessage(label(this.name, this.valueName.apply(this.index)));
		}

		@Override
		protected void applyValue() {
			int picked = Math.min(this.count - 1, (int) Math.floor(this.value * this.count));
			if (picked != this.index) {
				this.index = picked;
				this.set.accept(picked);
				Settings.get().save();
			}
		}
	}

	/**
	 * A checkbox no wider than {@code maxWidth}, label and all, that saves the settings after telling
	 * {@code set} its new value. A label too long for that goes onto a second line.
	 */
	static Checkbox checkbox(Component label, net.minecraft.client.gui.Font font, boolean selected, int maxWidth, Consumer<Boolean> set) {
		//? if >=1.21 {
		// Vanilla wraps the label at the checkbox's whole width but draws it right of the box, so a
		// long one ran that far past maxWidth: it wraps at what's left beside the box instead.
		int beside = Checkbox.getBoxSize(font) + 4;
		Checkbox checkbox = Checkbox.builder(label, font)
			.selected(selected)
			.maxWidth(Math.max(1, maxWidth - beside))
			.onValueChange((box, value) -> {
				set.accept(value);
				Settings.get().save();
			})
			.build();
		// Clicked anywhere on the label, as wide as it's drawn.
		checkbox.setWidth(Math.min(beside + font.width(label), maxWidth));
		return checkbox;
		//?} else {
		/*// 1.20.1's checkbox has no builder and tells no one it changed. It's a 20 pixel box with
		// the label 4 pixels right of it, as wide as both, and no wider than the column. It draws
		// its label on one line whatever its width, so a long one is drawn here, wrapped.
		java.util.List<net.minecraft.util.FormattedCharSequence> lines = font.split(label, Math.max(1, maxWidth - 24));
		return new Checkbox(0, 0, Math.min(24 + font.width(label), maxWidth), 20, label, selected, false) {
			@Override
			public void onPress() {
				super.onPress();
				set.accept(this.selected());
				Settings.get().save();
			}

			@Override
			public void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float a) {
				super.renderWidget(graphics, mouseX, mouseY, a);
				int color = 0xE0E0E0 | net.minecraft.util.Mth.ceil(this.alpha * 255.0F) << 24;
				int y = this.getY() + (this.height - lines.size() * font.lineHeight) / 2 + 1;
				for (net.minecraft.util.FormattedCharSequence line : lines) {
					graphics.drawString(font, line, this.getX() + 24, y, color);
					y += font.lineHeight;
				}
			}
		};
		*///?}
	}

	/**
	 * Says who set a greyed-out setting: the server the player is on, or in singleplayer the file a
	 * modpack ships, which the player can change. As the tab's {@code note} or a tooltip's first line.
	 */
	static Component serverSetLine(boolean note) {
		boolean file = net.minecraft.client.Minecraft.getInstance().hasSingleplayerServer();
		return Component.translatable("diorama.settings." + (note ? "server_note" : "server_set") + (file ? "_file" : ""))
			.withStyle(net.minecraft.ChatFormatting.GRAY);
	}

	private static Tooltip tooltip(String key) {
		return Tooltip.create(Component.translatable("diorama.settings." + key + ".tooltip"));
	}

	static Component label(Component name, Component value) {
		return Component.empty().append(name).append(": ").append(value);
	}

	/** Where in {@code values}, ascending, the one nearest {@code value} is; halfway rounds up, as {@code Pins.scale} and {@code TextSize.scale} do. */
	private static int nearestIndex(int[] values, int value) {
		int nearest = 0;
		for (int i = 1; i < values.length; i++) {
			if (Math.abs(values[i] - value) <= Math.abs(values[nearest] - value)) {
				nearest = i;
			}
		}
		return nearest;
	}

	static int indexOf(int[] values, int value) {
		for (int i = 0; i < values.length; i++) {
			if (values[i] == value) {
				return i;
			}
		}
		return 1;
	}

	//? if >=1.21 {
	@Override
	public void extractBackground(GuiGraphicsExtractor graphics) {
		super.extractBackground(graphics);
	//?} else {
	/*// A 1.20.1 screen draws its own background, from its render method below.
	private void drawBackground(GuiGraphics graphics) {
		this.renderBackground(graphics);
	*///?}
		// After the blur, so the preview stays sharp. A big minimap would reach under the settings:
		// it's cut off at their edge, which also keeps its depth (before 1.21.6) clear of them.
		graphics.enableScissor(this.side, 0, this.width, this.height);
		//? if >=1.21.2 {
		this.preview.preview(graphics, this.minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(true));
		//?} else if >=1.21 {
		/*this.preview.preview(graphics, this.minecraft.getTimer().getGameTimeDeltaPartialTick(true));
		*///?} else {
		/*// The partial tick the frame is drawn with, the paused one while the game is paused.
		this.preview.preview(graphics, this.minecraft.getFrameTime());
		*///?}
		graphics.disableScissor();
		// The settings side, as vanilla draws a list in a world.
		//? if >=1.21.6 {
		graphics.nextStratum();
		graphics.blit(GuiPipeline.TEXTURED, LIST_BACKGROUND, 0, TAB_BAR_HEIGHT, 0, 0, this.side, this.listBottom() - TAB_BAR_HEIGHT, 32, 32);
		graphics.blit(GuiPipeline.TEXTURED, ScreenArt.INWORLD_FOOTER_SEPARATOR, 0, this.listBottom(), 0, 0, this.side, 2, 32, 2);
		//?} else if >=1.21.2 {
		/*graphics.blit(net.minecraft.client.renderer.RenderType::guiTextured, LIST_BACKGROUND, 0, TAB_BAR_HEIGHT, 0, 0, this.side, this.listBottom() - TAB_BAR_HEIGHT, 32, 32);
		graphics.blit(net.minecraft.client.renderer.RenderType::guiTextured, ScreenArt.INWORLD_FOOTER_SEPARATOR, 0, this.listBottom(), 0, 0, this.side, 2, 32, 2);
		*///?} else if >=1.21 {
		/*com.mojang.blaze3d.systems.RenderSystem.enableBlend();
		graphics.blit(LIST_BACKGROUND, 0, TAB_BAR_HEIGHT, 0, 0, this.side, this.listBottom() - TAB_BAR_HEIGHT, 32, 32);
		graphics.blit(ScreenArt.INWORLD_FOOTER_SEPARATOR, 0, this.listBottom(), 0, 0, this.side, 2, 32, 2);
		com.mojang.blaze3d.systems.RenderSystem.disableBlend();
		*///?} else {
		/*// 1.20.1 has neither texture. Each is a flat colour per row, the same as ScreenArt fills.
		graphics.fill(0, TAB_BAR_HEIGHT, this.side, this.listBottom(), 0x70000000);
		graphics.fill(0, this.listBottom(), this.side, this.listBottom() + 1, 0xBF000000);
		graphics.fill(0, this.listBottom() + 1, this.side, this.listBottom() + 2, 0x33FFFFFF);
		*///?}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		// Before 1.21.6 this draws the background too, so the tab bar goes after it.
		//? if <1.21 {
		/*this.drawBackground(graphics);
		*///?}
		super.extractRenderState(graphics);
		ScreenRectangle area = this.tabArea;
		if (area != null) {
			// The tab, cut off at its area. Away from the area the pointer is over none of it, so a
			// widget scrolled out of sight shows no highlight or tooltip.
			boolean over = inside(area, graphics.mouseX(), graphics.mouseY());
			graphics.enableScissor(area.left(), area.top(), area.right(), area.bottom());
			//? if >=26.4 {
			Runnable widgets = () -> this.tabWidgets.forEach(widget -> widget.extractRenderState(graphics));
			if (over) {
				widgets.run();
			} else {
				graphics.extractWithoutMouse(widgets);
			}
			//?} else {
			/*int x = over ? mouseX : -1;
			int y = over ? mouseY : -1;
			for (AbstractWidget widget : this.tabWidgets) {
				widget.extractRenderState(graphics, x, y, a);
			}
			*///?}
			graphics.disableScissor();
			if (this.tabManager.getCurrentTab() instanceof SettingsTab tab && tab.barX >= 0) {
				int handle = tab.handle();
				int max = tab.maxScroll();
				ScreenArt.scrollbar(graphics, tab.barX, area.top(), area.bottom(), handle, max == 0 ? 0 : (area.height() - handle) * tab.scroll / max);
			}
		}
		if (this.tabBar != null) {
			graphics.enableScissor(0, 0, this.side, TAB_BAR_HEIGHT);
			this.tabBar.extractRenderState(graphics);
			graphics.disableScissor();
		}
	}

	// The mouse wheel had only the one axis on 1.20.1.
	@Override
	//? if >=1.21 {
	public boolean mouseScrolled(double x, double y, double scrollX, double scrollY) {
		return this.wheel(x, y, scrollY) || super.mouseScrolled(x, y, scrollX, scrollY);
	}
	//?} else {
	/*public boolean mouseScrolled(double x, double y, double scrollY) {
		return this.wheel(x, y, scrollY) || super.mouseScrolled(x, y, scrollY);
	}
	*///?}

	// Mouse events came as separate numbers before 1.21.9.
	//? if >=1.21.9 {
	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
		if (event.button() == 0 && this.grabScrollbar(event.x(), event.y())) {
			return true;
		}
		return this.clipped(event.x(), event.y(), () -> super.mouseClicked(event, doubleClick));
	}

	@Override
	public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
		return this.dragScrollbar(event.y()) || super.mouseDragged(event, dx, dy);
	}

	@Override
	public boolean mouseReleased(MouseButtonEvent event) {
		this.draggingScrollbar = false;
		return super.mouseReleased(event);
	}
	//?} else {
	/*@Override
	public boolean mouseClicked(double x, double y, int button) {
		if (button == 0 && this.grabScrollbar(x, y)) {
			return true;
		}
		return this.clipped(x, y, () -> super.mouseClicked(x, y, button));
	}

	@Override
	public boolean mouseDragged(double x, double y, int button, double dx, double dy) {
		return this.dragScrollbar(y) || super.mouseDragged(x, y, button, dx, dy);
	}

	@Override
	public boolean mouseReleased(double x, double y, int button) {
		this.draggingScrollbar = false;
		return super.mouseReleased(x, y, button);
	}
	*///?}

	// Ctrl+Tab and Ctrl+1 to 5 switch tabs, as in vanilla's tabbed screens, whatever has focus.
	//? if >=1.21.9 {
	@Override
	public boolean keyPressed(KeyEvent event) {
		return this.tabBar != null && this.tabBar.keyPressed(event) || super.keyPressed(event);
	}
	//?} else {
	/*@Override
	public boolean keyPressed(int key, int scanCode, int modifiers) {
		return this.tabBar != null && this.tabBar.keyPressed(key) || super.keyPressed(key, scanCode, modifiers);
	}
	*///?}

	@Override
	public void removed() {
		this.preview.close();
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
