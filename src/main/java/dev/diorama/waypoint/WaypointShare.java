package dev.diorama.waypoint;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
//? if fabric {
import net.fabricmc.loader.api.FabricLoader;
//?} else if neoforge {
/*import net.neoforged.fml.ModList;
*///?} else {
/*import net.minecraftforge.fml.ModList;
*///?}
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import com.mojang.brigadier.CommandDispatcher;
import dev.diorama.Settings;
import org.jspecify.annotations.Nullable;

/**
 * Sharing waypoints through chat, in the format Xaero's Minimap uses, so players of either mod
 * can pick up each other's waypoints: {@code xaero-waypoint:Name:N:x:y:z:colour:false:0:Internal-overworld-waypoints}.
 * A chat line carrying one gets an "[Add]" link on the end that opens the waypoint editor filled
 * in. Lines other maps mods share get the link too:
 *
 * <ul>
 * <li>JourneyMap's {@code [name:"Base", x:120, y:64, z:-340, dim:minecraft:the_nether]}, where
 * everything but x and z can be left out;
 * <li>VoxelMap's, the same with the name not in quotes and more after it:
 * {@code [name:Base, x:120, y:64, z:-340, dim:minecraft:the_nether, world:, icon:skull]};
 * <li>Charted's {@code Base: 120 64 -340 (nether, #d24c4c)}, where the name, the height, and one
 * of the dimension and colour can be left out.
 * </ul>
 *
 * <p>Each mod's coordinates are the dimension's own, as Diorama's are. A bracketed line that names
 * no dimension, like the one VoxelMap's Share coordinates sends, is in the dimension the player is
 * in, as VoxelMap and the Go to coordinates box read it; Charted leaves out only the Overworld.
 * Chat can carry anything, so everything read from it is checked.
 */
public final class WaypointShare {
	private static final Pattern SHARED = Pattern.compile(
		"xaero-waypoint:([^:]{1,160}):([^:]{0,20}):(-?\\d{1,9}):(~|-?\\d{1,5}):(-?\\d{1,9}):(\\d{1,2}):(?:true|false):-?\\d{1,5}:(Internal-[^\\s]{1,200}-waypoints)"
	);
	/** The most a bracketed line is read for: longer than any a client can send. */
	private static final int MAX_BRACKETED = 400;
	/** One key in a bracketed line, with its colon. */
	private static final Pattern KEY = Pattern.compile("\\s*([A-Za-z]{1,20})\\s*:\\s*");
	private static final Pattern INTEGER = Pattern.compile("-?\\d{1,9}");
	private static final Pattern HEX_COLOUR = Pattern.compile("(?:#|0x)([0-9a-f]{6})", Pattern.CASE_INSENSITIVE);
	/**
	 * Charted's line: a name and ": " if there is one, x, y if there is one, z, and in brackets the
	 * dimension (nothing for the Overworld), the colour, and an icon, at least one of them. Its x is
	 * no number's second half, and no number comes just before it with only spaces and commas
	 * between, so a longer run of numbers isn't read from the middle.
	 */
	private static final Pattern CHARTED = Pattern.compile(
		"(?:([^:<>\\[\\]()\\n]{1,40}?):\\s+)?(?<![\\w.-])(?<!\\d[\\s,]{1,32})(-?\\d{1,9})\\s+(?:(-?\\d{1,5})\\s+)?(-?\\d{1,9})\\s+"
			+ "\\(((?!icon:)(?:overworld|nether|end|[a-z0-9_.-]+:[a-z0-9_./-]+))?(?:,\\s*)?(?:#([0-9a-f]{6}))?((?:,\\s*)?icon:[a-z0-9_.:/-]{1,128})?\\)",
		Pattern.CASE_INSENSITIVE
	);
	/** Further out than the world border, or outside any world's height, isn't a real place. */
	private static final int MAX_HORIZONTAL = 30_000_000;
	private static final int MAX_VERTICAL = 4096;
	/** The longest chat message a client may send. */
	private static final int MAX_CHAT = 256;
	/** The waypoint editor's limits. */
	private static final int MAX_NAME = 32;
	private static final Pattern DIMENSION_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
	/** How the "Add" link's command starts. */
	private static final String ADD_COMMAND = "/diorama waypoint add ";

	/**
	 * A waypoint someone shared. {@code y} is null when the sender didn't know the height,
	 * {@code color} (RGB) when the line had none, and {@code dimension} when it named none.
	 */
	public record Shared(String name, String initials, int x, @Nullable Integer y, int z, @Nullable Integer color, @Nullable String dimension) {
	}

	/** A shared waypoint in a chat line, where it starts and ends in the line, and whether it's in Xaero's format. */
	private record Found(Shared shared, int start, int end, boolean xaero) {
	}

	private WaypointShare() {
	}

	/**
	 * The chat text for a waypoint in Xaero's format, or empty if it can't fit in chat's 256
	 * characters. Names are escaped the way Xaero's Minimap does, since colons separate the fields,
	 * and anything chat refuses (formatting codes, control characters) is dropped.
	 */
	public static Optional<String> format(Waypoint waypoint) {
		return xaeroLine(waypoint, MAX_CHAT);
	}

	/**
	 * What Share in chat sends for a waypoint: the chat prefix, then the waypoint in the format the
	 * player picked, the name cut until it all fits in a chat line. Empty if even that can't fit.
	 * A prefix that starts with a slash makes it a command.
	 */
	public static Optional<String> message(Waypoint waypoint, Settings.ShareFormat format, String prefix) {
		int room = MAX_CHAT - prefix.length();
		Optional<String> line = format == Settings.ShareFormat.JOURNEYMAP ? bracketedLine(waypoint, room) : xaeroLine(waypoint, room);
		return line.map(text -> prefix + text);
	}

	private static Optional<String> xaeroLine(Waypoint waypoint, int room) {
		String initials = encode(chatSafe(waypoint.label()));
		String tail = ":" + initials + ":" + waypoint.x + ":" + waypoint.y + ":" + waypoint.z + ":"
			+ colorIndex(waypoint.color) + ":false:0:Internal-" + xaeroDimension(waypoint.dimension) + "-waypoints";
		String name = sharedName(waypoint);
		// Cut the name, not an escape, until the line fits.
		String encoded = encode(name);
		while ("xaero-waypoint:".length() + encoded.length() + tail.length() > room && name.length() > 1) {
			name = cut(name, name.length() - 1);
			encoded = encode(name);
		}
		String line = "xaero-waypoint:" + encoded + tail;
		// Cut to nothing (half an emoji left), it's no waypoint any reader takes.
		return name.isEmpty() || line.length() > room ? Optional.empty() : Optional.of(line);
	}

	/**
	 * The waypoint as JourneyMap writes one, which VoxelMap reads too and anyone can read:
	 * {@code [name:Base, x:120, y:64, z:-340, dim:minecraft:overworld, color:#ffc53d]}. Its name's
	 * commas and brackets are VoxelMap's look-alikes, which VoxelMap and Diorama read back, and its
	 * colons the small colon beside VoxelMap's small comma, which Diorama reads back: JourneyMap reads a
	 * real colon only in quotes, which VoxelMap would keep in the name. Its double quotes become single
	 * ones, which JourneyMap doesn't take for a quoted name. JourneyMap passes the colour over.
	 */
	private static Optional<String> bracketedLine(Waypoint waypoint, int room) {
		String tail = ", x:" + waypoint.x + ", y:" + waypoint.y + ", z:" + waypoint.z + ", dim:" + waypoint.dimension
			+ ", color:#" + String.format(Locale.ROOT, "%06x", waypoint.color & 0xFFFFFF) + "]";
		String name = sharedName(waypoint).replace('"', '\'').replace(',', '\uFE50').replace(':', '\uFE55').replace('[', '\u27E6').replace(']', '\u27E7');
		while ("[name:".length() + name.length() + tail.length() > room && name.length() > 1) {
			name = cut(name, name.length() - 1).trim();
		}
		String line = "[name:" + name + tail;
		return name.isEmpty() || line.length() > room ? Optional.empty() : Optional.of(line);
	}

	/** A waypoint's name as chat may carry it, never empty. */
	private static String sharedName(Waypoint waypoint) {
		String name = chatSafe(waypoint.shownName()).trim();
		return name.isEmpty() ? "Waypoint" : name;
	}

	/**
	 * Posts a waypoint in chat for others to add, in the format and with the prefix the player
	 * picked. False if it can't fit in a chat line, which chat is told about instead.
	 */
	public static boolean send(Waypoint waypoint) {
		Minecraft mc = Minecraft.getInstance();
		Settings settings = Settings.get();
		Optional<String> text = message(waypoint, settings.shareFormat, settings.sharePrefix);
		if (text.isEmpty()) {
			//? if >=26.1 {
			mc.gui.hud.getChat().addClientSystemMessage(Component.translatable("diorama.share.too_long"));
			//?} else {
			/*mc.gui.getChat().addMessage(Component.translatable("diorama.share.too_long"));
			*///?}
			return false;
		}
		if (mc.player != null) {
			if (text.get().startsWith("/")) {
				mc.player.connection.sendCommand(text.get().substring(1));
			} else {
				mc.player.connection.sendChat(text.get());
			}
		}
		return true;
	}

	/** Xaero's escapes for characters that mean something in the share line. */
	static String encode(String text) {
		return text.replace("-", "^min^").replace("_", "-").replace(":", "^col^").replace("*", "^ast^");
	}

	static String decode(String text) {
		return text.replace("^ast^", "*").replace("^col^", ":").replace("-", "_").replace("^min^", "-");
	}

	static String chatSafe(String text) {
		StringBuilder out = new StringBuilder();
		text.codePoints().filter(c -> c >= ' ' && c != '§' && c != 127).forEach(out::appendCodePoint);
		return out.toString();
	}

	/** The first shared waypoint in a chat message, in any of the formats read, if there's a well-formed one. */
	public static Optional<Shared> parse(String text) {
		return Optional.ofNullable(find(text)).map(Found::shared);
	}

	/**
	 * The shared waypoint in pasted text, if there's one and no other after it: of two, which one
	 * was meant can't be told.
	 */
	public static Optional<Shared> parseOnly(String text) {
		Found found = find(text);
		return found == null || find(text.substring(found.end())) != null ? Optional.empty() : Optional.of(found.shared());
	}

	/** The shared waypoint that starts first in a chat message. */
	private static @Nullable Found find(String text) {
		Found first = null;
		for (Found found : new Found[] {xaero(text), bracketed(text), charted(text)}) {
			if (found != null && (first == null || found.start() < first.start())) {
				first = found;
			}
		}
		return first;
	}

	private static @Nullable Found xaero(String text) {
		Matcher m = SHARED.matcher(text);
		if (!m.find()) {
			return null;
		}
		String name = cut(chatSafe(decode(m.group(1))).trim(), MAX_NAME).trim();
		StringBuilder initials = new StringBuilder();
		decode(m.group(2)).codePoints().filter(Character::isLetterOrDigit).limit(Waypoint.MAX_INITIALS).forEach(initials::appendCodePoint);
		int x = Integer.parseInt(m.group(3));
		int z = Integer.parseInt(m.group(5));
		Integer y = "~".equals(m.group(4)) ? null : Integer.parseInt(m.group(4));
		int color = Integer.parseInt(m.group(6));
		String xaero = m.group(7).substring("Internal-".length(), m.group(7).length() - "-waypoints".length());
		String dimension = ourDimension(xaero);
		if (name.isEmpty() || !inWorld(x, y, z) || color > 15 || dimension == null) {
			return null;
		}
		// The palette colour the chat colour's nearest, as Diorama's own shares have always come back.
		return new Found(new Shared(name, initials.toString(), x, y, z, paletteColor(color) & 0xFFFFFF, dimension), m.start(), m.end(), true);
	}

	/** The first of JourneyMap's or VoxelMap's lines, which are lists of keys and values in square brackets. */
	private static @Nullable Found bracketed(String text) {
		for (int open = text.indexOf('['); open >= 0; open = text.indexOf('[', open + 1)) {
			Found found = bracketedAt(text, open);
			if (found != null) {
				return found;
			}
		}
		return null;
	}

	/**
	 * The line that opens with the bracket at {@code open}: {@code key:value} pairs split by commas,
	 * then the closing bracket. x and z, and any of y, the name, the dimension and the colour. A name
	 * in double quotes (JourneyMap's) can hold anything but the quote; one out of quotes
	 * (VoxelMap's, which may start with a quote that closes inside it) runs to the next comma, and has VoxelMap's look-alikes for its commas and brackets
	 * put back. Keys only VoxelMap reads (its world, icon, and others) are passed over; a key twice,
	 * or anything that isn't a pair, isn't a waypoint.
	 */
	private static @Nullable Found bracketedAt(String text, int open) {
		int end = Math.min(text.length(), open + 1 + MAX_BRACKETED);
		java.util.Map<String, String> values = new java.util.HashMap<>();
		Matcher key = KEY.matcher(text);
		int at = open + 1;
		while (true) {
			key.region(at, end);
			if (!key.lookingAt()) {
				return null;
			}
			String name = key.group(1).toLowerCase(Locale.ROOT);
			at = key.end();
			String value;
			int close = name.equals("name") && at < end && text.charAt(at) == '"' ? quoteEnd(text, at, end) : -1;
			if (close == UNCLOSED) {
				return null;
			}
			if (close >= 0) {
				value = text.substring(at + 1, close).replace('\uFE50', ',').replace('\uFE55', ':').replace('\u27E6', '[').replace('\u27E7', ']');
				at = close + 1;
			} else {
				int stop = at;
				while (stop < end && text.charAt(stop) != ',' && text.charAt(stop) != ']' && text.charAt(stop) != '[') {
					stop++;
				}
				value = text.substring(at, stop).trim();
				if (name.equals("name")) {
					value = value.replace('\uFE50', ',').replace('\uFE55', ':').replace('\u27E6', '[').replace('\u27E7', ']');
				}
				at = stop;
			}
			while (at < end && Character.isWhitespace(text.charAt(at))) {
				at++;
			}
			if (values.putIfAbsent(name, value) != null || at >= end) {
				return null;
			}
			char next = text.charAt(at++);
			if (next == ']') {
				break;
			}
			if (next != ',') {
				return null;
			}
		}
		String x = values.get("x");
		String y = values.get("y");
		String z = values.get("z");
		if (x == null || z == null || !INTEGER.matcher(x).matches() || !INTEGER.matcher(z).matches() || (y != null && !INTEGER.matcher(y).matches())) {
			return null;
		}
		// VoxelMap lists every dimension a waypoint shows in, split by '#'; the first is where it is.
		String dimensions = values.get("dimensions");
		String named = values.getOrDefault("dim", values.getOrDefault("dimension", dimensions == null ? null : dimensions.split("#", 2)[0]));
		String dimension = named == null || named.isBlank() ? null : dimensionId(named);
		if (named != null && !named.isBlank() && dimension == null) {
			return null;
		}
		Matcher colour = HEX_COLOUR.matcher(values.getOrDefault("color", ""));
		Integer color = colour.matches() ? Integer.valueOf(Integer.parseInt(colour.group(1), 16)) : null;
		Shared shared = sharedAt(values.get("name"), Integer.parseInt(x), y == null ? null : Integer.parseInt(y), Integer.parseInt(z), color, dimension);
		return shared == null ? null : new Found(shared, open, at, false);
	}

	/** {@link #quoteEnd}'s answer for a quote that never closes, which no mod sends. */
	private static final int UNCLOSED = -2;

	/**
	 * Where the quote that opens at {@code open} closes, if it closes before {@code end} with only
	 * spaces between it and the next comma or the closing bracket; -1 if it closes elsewhere, as in
	 * a VoxelMap name like {@code "The" Mine}; {@link #UNCLOSED} if it never closes.
	 */
	private static int quoteEnd(String text, int open, int end) {
		int close = text.indexOf('"', open + 1);
		if (close < 0 || close >= end) {
			return UNCLOSED;
		}
		int after = close + 1;
		while (after < end && Character.isWhitespace(text.charAt(after))) {
			after++;
		}
		return after < end && (text.charAt(after) == ',' || text.charAt(after) == ']') ? close : -1;
	}

	/** The first of Charted's lines. */
	private static @Nullable Found charted(String text) {
		Matcher m = CHARTED.matcher(text);
		while (m.find()) {
			if (m.group(5) == null && m.group(6) == null && m.group(7) == null) {
				continue;
			}
			String word = m.group(5) == null ? null : m.group(5).toLowerCase(Locale.ROOT);
			String dimension = dimensionId(word == null ? "overworld" : switch (word) {
				case "nether" -> "the_nether";
				case "end" -> "the_end";
				default -> word;
			});
			Integer color = m.group(6) == null ? null : Integer.valueOf(Integer.parseInt(m.group(6), 16));
			Shared shared = dimension == null ? null : sharedAt(m.group(1), Integer.parseInt(m.group(2)), m.group(3) == null ? null : Integer.parseInt(m.group(3)),
				Integer.parseInt(m.group(4)), color, dimension);
			if (shared != null) {
				return new Found(shared, m.start(), m.end(), false);
			}
		}
		return null;
	}

	/**
	 * A waypoint from JourneyMap's, VoxelMap's or Charted's line, which may have no name, or null if
	 * it's somewhere no world has. A waypoint with no name is called what Diorama calls a shared
	 * location.
	 */
	private static @Nullable Shared sharedAt(@Nullable String name, int x, @Nullable Integer y, int z, @Nullable Integer color, @Nullable String dimension) {
		if (!inWorld(x, y, z)) {
			return null;
		}
		String cleaned = name == null ? "" : cut(chatSafe(name).trim(), MAX_NAME).trim();
		if (cleaned.isEmpty()) {
			cleaned = Component.translatable("diorama.menu.shared_location").getString();
		}
		return new Shared(cleaned, "", x, y, z, color, dimension);
	}

	/** A dimension id from a line, or null if it isn't one. One without a namespace is the game's own, as the game reads it. */
	private static @Nullable String dimensionId(String named) {
		String id = named.trim().toLowerCase(Locale.ROOT);
		id = id.indexOf(':') >= 0 ? id : "minecraft:" + id;
		return DIMENSION_ID.matcher(id).matches() ? id : null;
	}

	private static boolean inWorld(long x, @Nullable Integer y, long z) {
		return Math.abs(x) <= MAX_HORIZONTAL && Math.abs(z) <= MAX_HORIZONTAL && (y == null || Math.abs(y) <= MAX_VERTICAL);
	}

	/** At most {@code max} characters of {@code text}, never splitting a character in two. */
	static String cut(String text, int max) {
		if (text.length() <= max) {
			return text;
		}
		int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
		return text.substring(0, end);
	}

	/**
	 * The chat line, with an "[Add]" link on the end if it carries a shared waypoint. Xaero's code
	 * in it reads as the waypoint's name, where it is and its dimension, which adds it too when
	 * clicked; the rest of the line, its sender, channel and their styles, stays as it came. Called
	 * for every line as it arrives and again as chat adds it, so a line that has its link is left
	 * alone.
	 */
	public static Component withAddLink(Component message) {
		return withAddLink(message, false);
	}

	/**
	 * The line as it arrives from the server or a player, before chat or a chat mod has it, with its
	 * "[Add]" link. A line in Xaero's format is left as it is beside Xaero's Minimap, which reads the
	 * same line, takes it out of chat and posts one of its own with its own link: a link added first
	 * would end up in the waypoint it reads.
	 */
	public static Component withAddLinkOnArrival(Component message) {
		return withAddLink(message, true);
	}

	private static Component withAddLink(Component message, boolean arriving) {
		if (hasAddLink(message)) {
			return message;
		}
		Found found = find(message.getString());
		if (found == null || (arriving && found.xaero() && XaeroInstalled.YES)) {
			return message;
		}
		Shared shared = found.shared();
		if (shared.dimension() == null) {
			String here = Waypoints.dimension();
			shared = new Shared(shared.name(), shared.initials(), shared.x(), shared.y(), shared.z(), shared.color(), here != null ? here : "minecraft:overworld");
		}
		Minecraft mc = Minecraft.getInstance();
		int y = shared.y() != null ? shared.y() : mc.player != null ? mc.player.getBlockY() : 64;
		Component link = addLink(shared, y);
		if (found.xaero()) {
			// The name, where and dimension, which is what the code says: Xaero's Minimap shows the same.
			String where = shared.x() + ", " + (shared.y() != null ? shared.y() + ", " : "") + shared.z();
			Component shown = Component.translatable("diorama.share.shown", shared.name(), where, Waypoints.dimensionName(shared.dimension()))
				.withStyle(style -> style.withClickEvent(link.getStyle().getClickEvent()).withHoverEvent(link.getStyle().getHoverEvent()));
			return replaced(message, found.start(), found.end(), shown).append(" ").append(link);
		}
		return message.copy().append(" ").append(link);
	}

	/**
	 * The line with the text from {@code start} to {@code end} (as {@link Component#getString}
	 * counts) swapped for {@code with}, which takes on the style where it starts. Each part keeps its
	 * own style, clicks and hovers included, though the line comes back as plain parts. A server's
	 * old formatting codes ({@code §6}) in a part carry on past the cut, as they did before it.
	 */
	private static MutableComponent replaced(Component message, int start, int end, Component with) {
		MutableComponent out = Component.empty();
		int[] at = {0};
		message.visitUnbounded((style, text) -> {
			int from = at[0];
			int to = from + text.length();
			at[0] = to;
			if (text.isEmpty()) {
				return Optional.empty();
			}
			if (to <= start || from >= end) {
				out.append(Component.literal(text).setStyle(style));
				return Optional.empty();
			}
			if (from < start) {
				out.append(Component.literal(text.substring(0, start - from)).setStyle(style));
			}
			if (from <= start) {
				Style here = style;
				for (char code : legacyCodes(text, start - from).toCharArray()) {
					ChatFormatting format = ChatFormatting.getByCode(code);
					if (format != null) {
						here = format == ChatFormatting.RESET ? style : here.applyLegacyFormat(format);
					}
				}
				out.append(Component.empty().setStyle(here).append(with));
			}
			if (to > end) {
				String codes = legacyCodes(text, end - from);
				StringBuilder carried = new StringBuilder();
				for (char code : codes.toCharArray()) {
					carried.append('\u00A7').append(code);
				}
				out.append(Component.literal(carried + text.substring(end - from)).setStyle(style));
			}
			return Optional.empty();
		}, Style.EMPTY);
		return out;
	}

	/** The old formatting codes in force at {@code index} of {@code text}: those since its last reset. */
	private static String legacyCodes(String text, int index) {
		StringBuilder codes = new StringBuilder();
		for (int i = 0; i + 1 < index; i++) {
			if (text.charAt(i) == '\u00A7') {
				char code = Character.toLowerCase(text.charAt(++i));
				ChatFormatting format = ChatFormatting.getByCode(code);
				if (format == ChatFormatting.RESET) {
					codes.setLength(0);
				} else if (format != null) {
					// A colour ends the formats before it, as Minecraft draws them.
					if (TextColor.fromLegacyFormat(format) != null) {
						codes.setLength(0);
					}
					codes.append(code);
				}
			}
		}
		return codes.toString();
	}

	/**
	 * Looked up at the first chat line, when the loader knows its mods: Xaero's Minimap, its
	 * Fair-Play edition, and Better PVP in both editions, which has the minimap in it.
	 */
	private static final class XaeroInstalled {
		static final boolean YES = modLoaded("xaerominimap") || modLoaded("xaerominimapfair") || modLoaded("xaerobetterpvp") || modLoaded("xaerobetterpvpfair");

		private static boolean modLoaded(String mod) {
			//? if fabric {
			return FabricLoader.getInstance().isModLoaded(mod);
			//?} else {
			/*return ModList.get().isLoaded(mod);
			*///?}
		}
	}

	/** Whether part of the line runs the "Add" link's command when clicked. */
	private static boolean hasAddLink(Component message) {
		return message.visitUnbounded((style, text) -> {
			//? if >=1.21.5 {
			String command = style.getClickEvent() instanceof ClickEvent.RunCommand run ? run.command() : null;
			//?} else {
			/*ClickEvent click = style.getClickEvent();
			String command = click != null && click.getAction() == ClickEvent.Action.RUN_COMMAND ? click.getValue() : null;
			*///?}
			return command != null && command.startsWith(ADD_COMMAND) ? Optional.of(true) : Optional.empty();
		}, Style.EMPTY).isPresent();
	}

	/** The command the "Add" link runs for a shared waypoint: its colour as RGB, or -1 for a fresh one. */
	public static String addCommand(Shared shared, int y) {
		return ADD_COMMAND + shared.x() + " " + y + " " + shared.z() + " " + (shared.color() == null ? -1 : shared.color() & 0xFFFFFF)
			+ " \"" + shared.dimension() + "\" \"" + shared.initials() + "\" " + shared.name();
	}

	private static Component addLink(Shared shared, int y) {
		String command = addCommand(shared, y);
		return Component.translatable("diorama.share.add").withStyle(style -> style
			.withColor(ChatFormatting.GREEN)
			.withClickEvent(new ClickEvent.RunCommand(command))
			.withHoverEvent(new HoverEvent.ShowText(Component.translatable("diorama.share.add_hover", shared.name(), shared.x(), y, shared.z()))));
	}

	/**
	 * {@code /diorama waypoint add <x> <y> <z> <colour> "<dimension>" "<initials>" <name>}, which the
	 * "Add" link runs, with the colour as RGB or -1 for one a new waypoint would get, and {@code /diorama waypoint list}, which the Xaero's import line's link runs.
	 * Built with Brigadier alone, so they go in either loader's client commands.
	 */
	public static <S> void register(CommandDispatcher<S> dispatcher) {
		dispatcher.register(LiteralArgumentBuilder.<S>literal("diorama")
			.then(LiteralArgumentBuilder.<S>literal("waypoint")
				.then(LiteralArgumentBuilder.<S>literal("list")
					.executes(WaypointShare::list))
				.then(LiteralArgumentBuilder.<S>literal("add")
					.then(RequiredArgumentBuilder.<S, Integer>argument("x", IntegerArgumentType.integer())
						.then(RequiredArgumentBuilder.<S, Integer>argument("y", IntegerArgumentType.integer())
							.then(RequiredArgumentBuilder.<S, Integer>argument("z", IntegerArgumentType.integer())
								.then(RequiredArgumentBuilder.<S, Integer>argument("colour", IntegerArgumentType.integer(-1, 0xFFFFFF))
									.then(RequiredArgumentBuilder.<S, String>argument("dimension", StringArgumentType.string())
										.then(RequiredArgumentBuilder.<S, String>argument("initials", StringArgumentType.string())
											.then(RequiredArgumentBuilder.<S, String>argument("name", StringArgumentType.greedyString())
												.executes(WaypointShare::add)))))))))));
	}

	private static <S> int list(CommandContext<S> context) {
		Minecraft mc = Minecraft.getInstance();
		// Queued for later: a chat click puts the chat screen back right after running this.
		mc.schedule(() -> mc.gui.setScreen(new WaypointListScreen(null)));
		return 1;
	}

	private static <S> int add(CommandContext<S> context) {
		String name = StringArgumentType.getString(context, "name");
		int colour = IntegerArgumentType.getInteger(context, "colour");
		Waypoint waypoint = new Waypoint(
			cut(name, MAX_NAME),
			IntegerArgumentType.getInteger(context, "x"),
			IntegerArgumentType.getInteger(context, "y"),
			IntegerArgumentType.getInteger(context, "z"),
			StringArgumentType.getString(context, "dimension"),
			colour < 0 ? Waypoints.freshColor() : 0xFF000000 | colour
		);
		String initials = StringArgumentType.getString(context, "initials");
		if (!initials.isEmpty()) {
			waypoint.initials = cut(initials, Waypoint.MAX_INITIALS);
		}
		Minecraft mc = Minecraft.getInstance();
		// Queued for later: a chat click puts the chat screen back right after running this.
		mc.schedule(() -> mc.gui.setScreen(new WaypointEditScreen(null, waypoint, true)));
		return 1;
	}
	/** Xaero's colours are the 16 chat colours, the first 16 {@link ChatFormatting} values; the nearest one to a waypoint colour. */
	static int colorIndex(int argb) {
		int best = 15;
		long bestDistance = Long.MAX_VALUE;
		for (int i = 0; i < 16; i++) {
			int chat = TextColor.fromLegacyFormat(ChatFormatting.values()[i]).getValue();
			long dr = ((argb >> 16) & 0xFF) - ((chat >> 16) & 0xFF);
			long dg = ((argb >> 8) & 0xFF) - ((chat >> 8) & 0xFF);
			long db = (argb & 0xFF) - (chat & 0xFF);
			long distance = dr * dr + dg * dg + db * db;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = i;
			}
		}
		return best;
	}

	/** The palette colour nearest a chat colour. */
	static int paletteColor(int index) {
		return nearestPaletteColor(chatColor(index));
	}

	/** The RGB of one of the 16 chat colours. */
	static int chatColor(int index) {
		return TextColor.fromLegacyFormat(ChatFormatting.values()[Math.max(0, Math.min(15, index))]).getValue();
	}

	/** The palette colour nearest an RGB colour. */
	static int nearestPaletteColor(int rgb) {
		int best = Waypoint.PALETTE[0];
		long bestDistance = Long.MAX_VALUE;
		for (int color : Waypoint.PALETTE) {
			long dr = ((color >> 16) & 0xFF) - ((rgb >> 16) & 0xFF);
			long dg = ((color >> 8) & 0xFF) - ((rgb >> 8) & 0xFF);
			long db = (color & 0xFF) - (rgb & 0xFF);
			long distance = dr * dr + dg * dg + db * db;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = color;
			}
		}
		return best;
	}

	/** Xaero's name for a dimension: {@code overworld}, {@code the-nether}, {@code the-end}, or {@code dim%namespace$path}. */
	static String xaeroDimension(String id) {
		return switch (id) {
			case "minecraft:overworld" -> "overworld";
			case "minecraft:the_nether" -> "the-nether";
			case "minecraft:the_end" -> "the-end";
			default -> "dim%" + id.replace(':', '$').replace('/', '%');
		};
	}

	/** Our dimension id for Xaero's name, or null if it isn't one we can read. */
	static @Nullable String ourDimension(String xaero) {
		String id = switch (xaero.toLowerCase(Locale.ROOT)) {
			case "overworld" -> "minecraft:overworld";
			case "the-nether" -> "minecraft:the_nether";
			case "the-end" -> "minecraft:the_end";
			default -> xaero.startsWith("dim%") ? xaero.substring(4).replace('$', ':').replace('%', '/') : null;
		};
		return id != null && DIMENSION_ID.matcher(id).matches() ? id : null;
	}
}
