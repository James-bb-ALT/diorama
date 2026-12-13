package dev.diorama;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import dev.diorama.data.AtomicFiles;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import org.jspecify.annotations.Nullable;

/**
 * Server addresses whose map is another address's (#489). A server's map is kept by the address
 * the player joined at ({@link WorldKey}), so a server that moved, or one with an address per
 * region, starts a blank map at each. The player can point an address at the map another one
 * saved, from the Maps screen; its worlds then open that address's folders, waypoints and all.
 * What the address had saved of its own stays where it was, and comes back if it's pointed at
 * itself again.
 *
 * <p>Kept in {@code .minecraft/diorama/server-addresses.json}, by the address part of the world
 * folders' names ({@code server-<address>-<hash>}): the address it was joined at, to the one the
 * player picked. If that one was pointed elsewhere in turn, the map is where it points, so pointing
 * it back at itself brings the others back with it. A choice that would go round in a circle means
 * the address's own map.
 *
 * <p>Xaero's maps have one switch for this, Differentiate by server address, which puts every
 * server under one folder when off and leaves telling them apart to the level ID or the player.
 * Diorama keys a server's worlds by its address, so turning that off would hide every map the
 * player has; pointing one address at another keeps them.
 */
public final class ServerAddresses {
	private static final String FILE = "server-addresses.json";
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	/**
	 * A server world's folder: the address part, then the world by its level ID or seed, or from
	 * 26.4, which sends no seed, by neither (see WorldKey.seedKey).
	 */
	private static final Pattern WORLD_FOLDER = Pattern.compile("(server-.+-[0-9a-f]{8})-(?:id-[0-9a-f]{8}|world-[0-9a-f]{16}|world)");
	/** The address part's readable name and hash, for showing it. */
	private static final Pattern ADDRESS = Pattern.compile("server-(.+)-[0-9a-f]{8}");

	/** Address to the address whose map it uses; read once, replaced whole on each change. */
	private static volatile @Nullable Map<String, String> links;

	private ServerAddresses() {
	}

	/** An address another one saved a map for, as the address screen lists it. */
	public record Saved(String address, String name, @Nullable String entry, long lastSaved) {
	}

	/** The address whose map an address uses: its own, unless it was pointed at another. */
	public static String mapOf(String address) {
		return follow(links(), address);
	}

	/** Where an address's links end; its own if they go round in a circle. */
	private static String follow(Map<String, String> links, String address) {
		String at = address;
		for (int hops = 0; hops <= links.size(); hops++) {
			String next = links.get(at);
			if (next == null) {
				return at;
			}
			at = next;
		}
		return address;
	}

	/**
	 * The address of the server the player is on, as its world folders begin, or null where an
	 * address doesn't name the map: singleplayer, a realm, outside a world.
	 */
	public static @Nullable String joined() {
		Minecraft mc = Minecraft.getInstance();
		ServerData data = mc.getCurrentServer();
		if (mc.getSingleplayerServer() != null || data == null || WorldKey.isRealm(data)) {
			return null;
		}
		return WorldKey.key("server", data.ip);
	}

	/**
	 * Points an address at another one's map, or back at its own with itself. False if the file
	 * couldn't be saved, and then nothing changed. The world the player is in reopens on the map.
	 */
	public static boolean link(String address, String target) {
		Map<String, String> now = links();
		Map<String, String> next = new TreeMap<>(now);
		// Itself, or an address whose map is this one's, means this address's own map.
		next.remove(address);
		if (!follow(next, target).equals(address)) {
			next.put(address, target);
		}
		if (next.equals(now)) {
			return true;
		}
		if (!save(next)) {
			return false;
		}
		links = Map.copyOf(next);
		Diorama.LOGGER.info("Server address {} now uses the map of {}", address, next.containsKey(address) ? mapOf(address) : "itself");
		WorldKey.linksChanged();
		// The map in use is saved and closed, as on a switch of maps; the next tick opens the
		// world's map under its new folder. The waypoints and drawings follow the folder.
		MapSession.close(false);
		return true;
	}

	/**
	 * The addresses with a saved world, other than {@code except}, newest first, leaving out any
	 * pointed at another: their folders are what they had before, not the map they show. Reads the
	 * folders, a few files each.
	 */
	public static List<Saved> saved(String except) {
		Map<String, String> pointed = links();
		Map<String, Long> newest = new LinkedHashMap<>();
		try (Stream<Path> worlds = Files.list(WorldKey.folder("."))) {
			for (Path world : (Iterable<Path>) worlds::iterator) {
				Matcher m = WORLD_FOLDER.matcher(world.getFileName().toString());
				if (m.matches() && !m.group(1).equals(except) && !pointed.containsKey(m.group(1)) && hasSomething(world)) {
					newest.merge(m.group(1), lastSaved(world), Math::max);
				}
			}
		} catch (IOException e) {
			return List.of();
		}
		Map<String, String> entries = serverListNames();
		List<Saved> out = new ArrayList<>();
		for (Map.Entry<String, Long> address : newest.entrySet()) {
			out.add(new Saved(address.getKey(), readable(address.getKey()), entries.get(address.getKey()), address.getValue()));
		}
		out.sort(Comparator.comparingLong(Saved::lastSaved).reversed());
		return out;
	}

	/**
	 * An address as players typed it, near enough: folder names are lower case with anything but
	 * letters, digits, dots and dashes made {@code _}, so a port's colon comes back from that.
	 */
	public static String readable(String address) {
		Matcher m = ADDRESS.matcher(address);
		return m.matches() ? m.group(1).replaceFirst("_(\\d{1,5})$", ":$1") : address;
	}

	/** The server list's names, by the address they join at. */
	private static Map<String, String> serverListNames() {
		Map<String, String> out = new LinkedHashMap<>();
		try {
			ServerList list = new ServerList(Minecraft.getInstance());
			list.load();
			for (int i = 0; i < list.size(); i++) {
				ServerData data = list.get(i);
				out.putIfAbsent(WorldKey.key("server", data.ip), data.name);
			}
		} catch (RuntimeException e) {
			Diorama.LOGGER.debug("Couldn't read the server list for names", e);
		}
		return out;
	}

	/** A level ID's folder is made as the ID arrives, before anything is saved in it. */
	private static boolean hasSomething(Path world) {
		if (!Files.isDirectory(world)) {
			return false;
		}
		try (Stream<Path> files = Files.list(world)) {
			return files.findAny().isPresent();
		} catch (IOException e) {
			return false;
		}
	}

	/** When a world folder or what's directly in it last changed: tiles land in its map folders. */
	private static long lastSaved(Path world) {
		long newest = modified(world);
		try (Stream<Path> files = Files.list(world)) {
			for (Path file : (Iterable<Path>) files::iterator) {
				newest = Math.max(newest, modified(file));
			}
		} catch (IOException e) {
			// The folder's own time will do.
		}
		return newest;
	}

	private static long modified(Path path) {
		try {
			FileTime time = Files.getLastModifiedTime(path);
			return time.toMillis();
		} catch (IOException e) {
			return 0;
		}
	}

	private static Map<String, String> links() {
		Map<String, String> known = links;
		if (known == null) {
			known = load();
			links = known;
		}
		return known;
	}

	/** For tests: reads the file again, as a game start does. */
	public static void reloadForTests() {
		links = null;
		WorldKey.linksChanged();
	}

	private static Path file() {
		return WorldKey.folder(".").resolve(FILE).normalize();
	}

	/** What the file holds; a link that doesn't read as an address is dropped. */
	private static Map<String, String> load() {
		Path file = file();
		if (!Files.isRegularFile(file)) {
			return Map.of();
		}
		Map<String, String> out = new TreeMap<>();
		try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
			JsonElement root = JsonParser.parseReader(reader);
			if (root.isJsonObject()) {
				for (Map.Entry<String, JsonElement> link : root.getAsJsonObject().entrySet()) {
					JsonElement to = link.getValue();
					if (ADDRESS.matcher(link.getKey()).matches() && to.isJsonPrimitive() && ADDRESS.matcher(to.getAsString()).matches()
						&& !to.getAsString().equals(link.getKey())) {
						out.put(link.getKey(), to.getAsString());
					}
				}
			}
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.error("Couldn't read which server addresses share a map from {}; each uses its own", file, e);
			return Map.of();
		}
		return Map.copyOf(out);
	}

	private static boolean save(Map<String, String> next) {
		Path file = file();
		try {
			Files.createDirectories(file.getParent());
			if (next.isEmpty()) {
				Files.deleteIfExists(file);
				return true;
			}
			AtomicFiles.write(file, writer -> GSON.toJson(next, writer));
			return true;
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.error("Couldn't save which server addresses share a map to {}", file, e);
			return false;
		}
	}
}
