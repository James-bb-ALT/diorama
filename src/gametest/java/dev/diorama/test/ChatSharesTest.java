package dev.diorama.test;

import dev.diorama.Settings;
import dev.diorama.SettingsScreen;
import dev.diorama.SharePrefixScreen;
import dev.diorama.waypoint.Waypoint;
import dev.diorama.waypoint.WaypointShare;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.multiplayer.chat.GuiMessage;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import org.jspecify.annotations.Nullable;

/**
 * Waypoints shared in chat (opt-in: {@code chat-shares}, #554). A line with Xaero's code in it
 * reads as the waypoint, the rest of the line as it came; and Share in chat writes Xaero's line or
 * JourneyMap's, with the chat prefix the player set, and Diorama reads its own lines back. With
 * Xaero's Minimap installed, Xaero's makes its own line from the code, as before.
 */
final class ChatSharesTest {
	/** The Waypoints tab in the settings. */
	private static final int WAYPOINTS_TAB = 3;

	private ChatSharesTest() {
	}

	static void run(ClientGameTestContext context, TestSingleplayerContext world) {
		if (xaeroInstalled()) {
			withXaero(context, world);
			return;
		}
		String player = context.computeOnClient(mc -> mc.player.getName().getString());

		// The line from #554: a server's channel and name in colour, then Diorama's Share location
		// in Russian. It reads as the place, the channel and name keep their colours, and the name
		// and [Add] both add it.
		world.getServer().runCommand("tellraw @a [{\"text\":\"[Рядом] \",\"color\":\"yellow\"},{\"text\":\"AllF1RE\",\"color\":\"aqua\"},"
			+ "{\"text\":\" > xaero-waypoint:Место, которым поделились:MK:-7115:99:-259:12:false:0:Internal-overworld-waypoints\"}]");
		GuiMessage line = waitForLine(context, "Место, которым поделились (");
		String text = line.content().getString();
		expect(text, "[Рядом] AllF1RE > Место, которым поделились (-7115, 99, -259, Overworld) [Add]");
		expectColour(line.content(), "[Рядом]", ChatFormatting.YELLOW);
		expectColour(line.content(), "AllF1RE", ChatFormatting.AQUA);
		String link = DioramaClientTest.linkIn(line.content());
		if (link == null || !link.startsWith("/diorama waypoint add -7115 99 -259 ") || !link.endsWith(" \"minecraft:overworld\" \"MK\" Место, которым поделились")) {
			throw new AssertionError("The [Add] link of " + text + " runs " + link);
		}
		String nameLink = linkAt(line.content(), "которым");
		String addLink = linkAt(line.content(), "[Add]");
		if (!link.equals(nameLink) || !link.equals(addLink)) {
			throw new AssertionError("In " + text + " the name runs " + nameLink + " and [Add] runs " + addLink + ", not both " + link);
		}
		if (linkAt(line.content(), "AllF1RE") != null) {
			throw new AssertionError("The sender's name in " + text + " got the waypoint's link");
		}

		// A server plugin's line in old formatting codes, one piece of text: gold before the code
		// stays gold on the waypoint and after it.
		world.getServer().runCommand("tellraw @a \"\u00A76[Global] Alice: xaero-waypoint:Mill:M:3:64:4:6:false:0:Internal-overworld-waypoints meet me there\"");
		GuiMessage gold = waitForLine(context, "Mill (");
		expect(gold.content().getString(), "\u00A76[Global] Alice: Mill (3, 64, 4, Overworld)\u00A76 meet me there [Add]");
		expectColour(gold.content(), "Mill (", ChatFormatting.GOLD);

		// A player's own line, with words after the code: from the Nether, with no height, which
		// Xaero's writes as ~. The words stay after it.
		context.runOnClient(mc -> mc.player.connection.sendChat("xaero-waypoint:Fort:F:-56:~:212:4:false:0:Internal-the-nether-waypoints meet me there"));
		GuiMessage said = waitForLine(context, "Fort (");
		expect(said.content().getString(), "<" + player + "> Fort (-56, 212, Nether) meet me there [Add]");

		// As /say passes it on, in a modded dimension.
		world.getServer().runCommand("say xaero-waypoint:Tower:T:7:80:9:2:false:0:Internal-dim%twilightforest$twilight_forest-waypoints");
		expect(waitForLine(context, "Tower (").content().getString(), "[Server] Tower (7, 80, 9, Twilight forest) [Add]");

		DioramaClientTest.openChat(context);
		context.takeScreenshot("chat-shares-01-incoming");
		context.setScreen(() -> null);
		DioramaClientTest.addFromChat(context, "Место, которым поделились (-7115", List.of("Место, которым поделились", "MK", "-7115", "99", "-259"), null,
			"minecraft:overworld", "chat-shares-02-add-cyrillic");

		// The chat prefix as the player types it, cleaned the way it's sent.
		List<String> wrong = new ArrayList<>();
		String[][] prefixes = {
			{"", ""}, {"!", "!"}, {"  ! ", "! "}, {"/g", "/g "}, {" / g   chat ", "/g chat "}, {"/", ""}, {"a§cb", "acb"},
			{"/" + "x".repeat(40), "/" + "x".repeat(30) + " "}
		};
		for (String[] prefix : prefixes) {
			String cleaned = Settings.cleanPrefix(prefix[0]);
			if (!cleaned.equals(prefix[1])) {
				wrong.add("prefix \"" + prefix[0] + "\" became \"" + cleaned + "\", not \"" + prefix[1] + "\"");
			}
		}

		// JourneyMap's line: a name's commas, colons and brackets as look-alikes, so no reader needs
		// quotes, and the colour as hex; Diorama reads it all back. A long name with a prefix is cut
		// until the line fits chat.
		Waypoint mine = new Waypoint("Mine: east, [2]", 5, -30, 6, "minecraft:the_nether", 0xFF3DA5FF);
		String journeyMap = WaypointShare.message(mine, Settings.ShareFormat.JOURNEYMAP, "").orElseThrow();
		expect(journeyMap, "[name:Mine\uFE55 east\uFE50 \u27E62\u27E7, x:5, y:-30, z:6, dim:minecraft:the_nether, color:#3da5ff]");
		WaypointShare.Shared back = WaypointShare.parse(journeyMap).orElseThrow(() -> new AssertionError("Couldn't read back " + journeyMap));
		if (!back.equals(new WaypointShare.Shared("Mine: east, [2]", "", 5, -30, 6, 0x3DA5FF, "minecraft:the_nether"))) {
			wrong.add(journeyMap + " was read back as " + back);
		}
		// Double quotes in a name would read as a quoted name in JourneyMap: they go as single ones.
		for (String quoted : new String[] {"\"Base", "\"Base\"", "Mine: \"east\""}) {
			String sent = WaypointShare.message(new Waypoint(quoted, 1, 64, 2, "minecraft:overworld", 0xFF3DA5FF), Settings.ShareFormat.JOURNEYMAP, "").orElseThrow();
			String read = WaypointShare.parse(sent).map(WaypointShare.Shared::name).orElse(null);
			if (!quoted.replace('"', '\'').equals(read)) {
				wrong.add(sent + " was read back as " + read);
			}
		}
		expect(WaypointShare.message(new Waypoint("Base", 120, 64, -340, "minecraft:overworld", 0xFFFFC53D), Settings.ShareFormat.JOURNEYMAP, "!").orElseThrow(),
			"![name:Base, x:120, y:64, z:-340, dim:minecraft:overworld, color:#ffc53d]");
		Waypoint far = new Waypoint("Far", 1, 2, 3, "averylongmodname:" + "d".repeat(120), 0xFF3DA5FF);
		far.name = "n".repeat(200);
		for (Settings.ShareFormat format : Settings.ShareFormat.values()) {
			Optional<String> cut = WaypointShare.message(far, format, "/" + "p".repeat(30) + " ");
			if (cut.isEmpty() || cut.get().length() > 256 || WaypointShare.parse(cut.get()).isEmpty()) {
				wrong.add(format + " with a long prefix gave " + cut);
			}
		}
		// A name cut to nothing (half an emoji) isn't sent: the player is told it doesn't fit.
		Waypoint tight = new Waypoint("\uD83D\uDE00", -29_999_000, 64, 29_999_000, "a:" + "b".repeat(178), 0xFF000000);
		Optional<String> nameless = WaypointShare.message(tight, Settings.ShareFormat.XAERO, "!");
		if (nameless.isPresent()) {
			wrong.add("a share with no name left was sent: " + nameless.get());
		}
		if (!wrong.isEmpty()) {
			throw new AssertionError("Sharing in chat: " + String.join("; ", wrong));
		}

		// Share in chat, in each format and with a prefix: what the player says comes back with its
		// [Add] link, which opens the waypoint as it was shared.
		Waypoint base = new Waypoint("Base, north", 120, 64, -340, "minecraft:overworld", 0xFFFFC53D);
		share(context, base, Settings.ShareFormat.JOURNEYMAP, "");
		GuiMessage jm = waitForLine(context, "[name:Base\uFE50 north,");
		expect(jm.content().getString(), "<" + player + "> [name:Base\uFE50 north, x:120, y:64, z:-340, dim:minecraft:overworld, color:#ffc53d] [Add]");
		DioramaClientTest.addFromChat(context, "[name:Base\uFE50 north,", List.of("Base, north", "120", "64", "-340"), "#FFC53D", "minecraft:overworld", "chat-shares-03-add-journeymap");

		share(context, new Waypoint("Camp", 30, 70, 40, "minecraft:overworld", 0xFF3DA5FF), Settings.ShareFormat.XAERO, "!");
		expect(waitForLine(context, "!Camp (").content().getString(), "<" + player + "> !Camp (30, 70, 40, Overworld) [Add]");

		// A prefix that's a command: /say passes the line on.
		share(context, new Waypoint("Dock", -8, 63, 9, "minecraft:overworld", 0xFF3DA5FF), Settings.ShareFormat.JOURNEYMAP, "/say");
		expect(waitForLine(context, "[name:Dock,").content().getString(), "[" + player + "] [name:Dock, x:-8, y:63, z:9, dim:minecraft:overworld, color:#3da5ff] [Add]");
		DioramaClientTest.openChat(context);
		context.takeScreenshot("chat-shares-04-own-shares");
		context.setScreen(() -> null);

		settingsScreens(context);
		context.runOnClient(mc -> {
			Settings.get().shareFormat = Settings.ShareFormat.XAERO;
			Settings.get().sharePrefix = "";
			Settings.get().save();
		});
	}

	/**
	 * The two settings in the Waypoints tab, beside each other at its end: Share as steps to
	 * JourneyMap when clicked, and Chat prefix opens its screen, which shows what a share sends.
	 */
	private static void settingsScreens(ClientGameTestContext context) {
		context.runOnClient(mc -> {
			Settings.get().shareFormat = Settings.ShareFormat.XAERO;
			Settings.get().sharePrefix = "";
		});
		context.setScreen(() -> new SettingsScreen(null));
		context.waitTicks(5);
		context.runOnClient(mc -> ((SettingsScreen) mc.gui.screen()).selectTab(WAYPOINTS_TAB));
		context.waitTicks(3);
		context.runOnClient(mc -> ((SettingsScreen) mc.gui.screen()).reveal(widget(mc, "Chat prefix: None")));
		context.getInput().setCursorPos(0, 0);
		context.waitTicks(3);
		context.takeScreenshot("chat-shares-05-settings");
		double[] at = context.computeOnClient(mc -> {
			AbstractWidget button = widget(mc, "Share as: Xaero's");
			return new double[] {button.getX() + button.getWidth() / 2.0, button.getY() + button.getHeight() / 2.0};
		});
		DioramaClientTest.clickAtGui(context, at[0], at[1]);
		context.waitTicks(3);
		if (context.computeOnClient(mc -> Settings.get().shareFormat) != Settings.ShareFormat.JOURNEYMAP) {
			throw new AssertionError("Clicking Share as left it at " + context.computeOnClient(mc -> Settings.get().shareFormat));
		}
		context.takeScreenshot("chat-shares-06-settings-journeymap");
		double[] prefix = context.computeOnClient(mc -> {
			AbstractWidget button = widget(mc, "Chat prefix: None");
			return new double[] {button.getX() + button.getWidth() / 2.0, button.getY() + button.getHeight() / 2.0};
		});
		DioramaClientTest.clickAtGui(context, prefix[0], prefix[1]);
		context.waitFor(mc -> mc.gui.screen() instanceof SharePrefixScreen, 40);
		context.runOnClient(mc -> {
			for (var child : mc.gui.screen().children()) {
				if (child instanceof EditBox box) {
					box.setValue("/g");
				}
			}
		});
		context.waitTicks(2);
		context.takeScreenshot("chat-shares-07-prefix-screen");
		//? if >=1.21.9 {
		context.runOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), "Save").onPress(null));
		//?} else {
		/*context.runOnClient(mc -> DioramaClientTest.buttonLabelled(mc.gui.screen(), "Save").onPress());
		*///?}
		context.waitTicks(3);
		String saved = context.computeOnClient(mc -> Settings.get().sharePrefix);
		if (!saved.equals("/g ")) {
			throw new AssertionError("The prefix screen saved \"" + saved + "\" for /g");
		}
		context.waitFor(mc -> mc.gui.screen() instanceof SettingsScreen, 40);
		context.runOnClient(mc -> ((SettingsScreen) mc.gui.screen()).reveal(widget(mc, "Chat prefix: /g")));
		context.waitTicks(3);
		context.takeScreenshot("chat-shares-08-settings-prefix");
		context.setScreen(() -> null);
	}

	/**
	 * With Xaero's Minimap installed it makes its own line from Xaero's code, with its own [Add],
	 * as it did before: Diorama leaves the code for it, and puts nothing on Xaero's line.
	 */
	private static void withXaero(ClientGameTestContext context, TestSingleplayerContext world) {
		world.getServer().runCommand("tellraw @a \"xaero-waypoint:Old Mine:oM:120:40:-80:6:false:0:Internal-overworld-waypoints\"");
		GuiMessage line = waitForLine(context, "Old Mine");
		String text = line.content().getString();
		String link = DioramaClientTest.linkIn(line.content());
		DioramaClientTest.openChat(context);
		context.takeScreenshot("chat-shares-xaero-01-xaero-line");
		context.setScreen(() -> null);
		if (text.contains("Old Mine (") || (link != null && link.startsWith("/diorama ")) || !text.contains("shared a waypoint called")) {
			throw new AssertionError("With Xaero's Minimap installed the line reads " + text + " and links " + link);
		}
	}

	private static boolean xaeroInstalled() {
		try {
			Class.forName("xaero.hud.minimap.BuiltInHudModules");
			return true;
		} catch (ClassNotFoundException e) {
			return false;
		}
	}

	private static void share(ClientGameTestContext context, Waypoint waypoint, Settings.ShareFormat format, String prefix) {
		context.runOnClient(mc -> {
			Settings.get().shareFormat = format;
			Settings.get().sharePrefix = Settings.cleanPrefix(prefix);
			if (!WaypointShare.send(waypoint)) {
				throw new AssertionError("Share in chat refused " + waypoint.name);
			}
		});
	}

	private static GuiMessage waitForLine(ClientGameTestContext context, String part) {
		try {
			context.waitFor(mc -> find(mc, part) != null, 200);
		} catch (AssertionError e) {
			String all = context.computeOnClient(mc -> {
				List<String> lines = new ArrayList<>();
				for (GuiMessage message : DioramaClientTest.chatMessages(mc)) {
					lines.add(message.content().getString());
				}
				return String.join(" | ", lines);
			});
			throw new AssertionError("No chat line with " + part + "; chat has: " + all);
		}
		context.waitTicks(2);
		return context.computeOnClient(mc -> find(mc, part));
	}

	private static @Nullable GuiMessage find(Minecraft mc, String part) {
		for (GuiMessage message : DioramaClientTest.chatMessages(mc)) {
			if (message.content().getString().contains(part)) {
				return message;
			}
		}
		return null;
	}

	private static void expect(String actual, String expected) {
		if (!actual.equals(expected)) {
			throw new AssertionError("Expected \"" + expected + "\" but got \"" + actual + "\"");
		}
	}

	/** The style of the part of a line where {@code word} starts. */
	private static Style styleAt(Component line, String word) {
		int index = line.getString().indexOf(word);
		int[] at = {0};
		Style[] found = {null};
		line.visitUnbounded((style, text) -> {
			if (found[0] == null && index >= at[0] && index < at[0] + text.length()) {
				found[0] = style;
			}
			at[0] += text.length();
			return Optional.empty();
		}, Style.EMPTY);
		if (index < 0 || found[0] == null) {
			throw new AssertionError("No " + word + " in " + line.getString());
		}
		return found[0];
	}

	private static void expectColour(Component line, String word, ChatFormatting colour) {
		TextColor shown = styleAt(line, word).getColor();
		if (!TextColor.fromLegacyFormat(colour).equals(shown)) {
			throw new AssertionError(word + " in " + line.getString() + " is " + shown + ", not " + colour);
		}
	}

	private static @Nullable String linkAt(Component line, String word) {
		return DioramaClientTest.linkIn(Component.literal("x").withStyle(styleAt(line, word)));
	}

	private static AbstractWidget widget(Minecraft mc, String label) {
		for (AbstractWidget widget : ((SettingsScreen) mc.gui.screen()).tabWidgets()) {
			if (widget.getMessage().getString().equals(label)) {
				return widget;
			}
		}
		throw new AssertionError("No " + label + " in the settings tab");
	}
}
