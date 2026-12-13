package dev.diorama.share;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import dev.diorama.Diorama;
import dev.diorama.data.AtomicFiles;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

/**
 * Drawings players share on a server's map: the lines, areas and notes each player with Diorama
 * chose to share, which every player with Diorama there sees on their map and minimap, as friends
 * drawing their countries' borders need. A player's own drawings stay theirs, on their disk, until
 * they share one.
 *
 * <p>The server keeps them, in {@code diorama-drawings.json} in the world folder, and sends them
 * all as a player's Diorama says it listens, then each change as it's made. Whoever drew a drawing
 * can erase it, and so can operators; no one else can. {@code share-drawings} in
 * {@code config/diorama-server.properties} says who can share: everyone (the default), operators
 * only, or no one. Each player can share {@link #PER_PLAYER} drawings, the server keeps
 * {@link #MOST} with {@link #MOST_POINTS} points between them, and shares come at most
 * {@link #RATE} a second, a burst of {@link #BURST}. A drawing counts as shared once it's in the
 * file: only then does the server send it to anyone, its owner included, whose Diorama then lets
 * its own copy go.
 *
 * <p>Only dedicated servers share drawings, as only they share the map. Loads on a dedicated
 * server, so nothing here may name a client class; the client's half is
 * {@code dev.diorama.drawing.ServerDrawings}.
 *
 * <p>Every message is {@link ShareProtocol#DRAWINGS}, then an empty string where the shared map's
 * messages name a dimension, so a Diorama from before drawings were shared drops it, then one of:
 * <ul>
 *   <li>{@link #HELLO}, server to client, as the player joins: {@link #VERSION} as a short, whether
 *   the player can share drawings, and whether they can erase anyone's.</li>
 *   <li>{@link #ADD}, server to client: whether these are the ones sent as the player joins, a
 *   count, then that many drawings ({@link #write} with the owner); every one as the player joins,
 *   then each one shared or changed, once it's saved. Client to server: one
 *   drawing without its owner, then whether an owner follows, and if so their UUID and name: a
 *   drawing erased and put back with undo keeps whoever drew it.</li>
 *   <li>{@link #REMOVE}, both ways: a drawing's UUID.</li>
 *   <li>{@link #REFUSED}, server to client: a drawing's UUID and why it wasn't shared, one of
 *   {@link #NOT_ALLOWED} and the rest.</li>
 * </ul>
 */
public final class SharedDrawings {
	/** Who can share drawings on the server. */
	public enum Who {
		EVERYONE, OPS, OFF;

		String key() {
			return this.name().toLowerCase(Locale.ROOT);
		}
	}

	/** Changes when a message changes shape; a client and server on different versions share none. */
	public static final int VERSION = 1;
	public static final int HELLO = 0;
	public static final int ADD = 1;
	public static final int REMOVE = 2;
	public static final int REFUSED = 3;

	/** Why a drawing wasn't shared. */
	public static final int NOT_ALLOWED = 0;
	public static final int YOUR_LIMIT = 1;
	public static final int FULL = 2;
	public static final int NOT_YOURS = 3;
	public static final int BAD = 4;
	public static final int BUSY = 5;

	/** The most drawings one player can share; operators aren't held to it. */
	public static final int PER_PLAYER = 500;
	/** The most the server keeps. */
	public static final int MOST = 5000;
	/**
	 * The most points between them: about 8 MB as a player joins, and what the map draws each frame
	 * stays small, however detailed the borders.
	 */
	public static final int MOST_POINTS = 500_000;
	/**
	 * The most points a shared drawing has: at 16 bytes a point it fits in a message to the server,
	 * whose limit is 32 KB. The client thins a longer pen stroke to fit.
	 */
	public static final int MAX_POINTS = 1500;
	/** As long as a note can be typed. */
	public static final int NOTE_LENGTH = 60;
	/** Shares a player can make each second, once a burst is spent; erasing their own costs nothing. */
	private static final double RATE = 4;
	private static final double BURST = 60;
	/** Drawings in one message to a client, well under the game's 1 MB. */
	private static final int BATCH_BYTES = 256 * 1024;
	/** The farthest a point can be from the middle of the map, past any world border. */
	private static final double FARTHEST = 1e8;

	static final String FILE = "diorama-drawings.json";
	private static final String KEY = "share-drawings";
	private static final ServerProperties.Entry SETTING = new ServerProperties.Entry(KEY, """
		# Players with Diorama can share drawings on the map (lines, areas and notes) with everyone
		# here who has Diorama. Whoever drew one can erase it, and so can operators.
		#   everyone - every player can share drawings (default)
		#   ops      - only operators can
		#   off      - no drawings are shared
		""", Who.EVERYONE.key());
	private static final Gson GSON = new GsonBuilder().create();
	private static volatile @Nullable SharedDrawings running;

	/** A shared drawing, as the server keeps and sends it. {@code kind} is the client's {@code Drawing.Kind} ordinal. */
	public record Entry(UUID id, UUID owner, String ownerName, int kind, String dimension, int color, int turns, String text, double[] points) {
	}

	/**
	 * One player's Diorama, listening, and their allowance for shares. By their connection: the game
	 * makes a new player object when they respawn, on the same connection.
	 */
	private static final class Listener {
		final Object connection;
		ServerPlayer player;
		double allowance = BURST;
		long refilledAt = System.nanoTime();

		Listener(ServerPlayer player) {
			this.connection = player.connection;
			this.player = player;
		}

		/** The player as they are now, if still on this connection; null once they've left. */
		@Nullable ServerPlayer current(MinecraftServer server) {
			ServerPlayer now = server.getPlayerList().getPlayer(this.player.getUUID());
			if (now == null || now.connection != this.connection) {
				return null;
			}
			this.player = now;
			return now;
		}

		boolean spend() {
			long now = System.nanoTime();
			this.allowance = Math.min(BURST, this.allowance + (now - this.refilledAt) / 1e9 * RATE);
			this.refilledAt = now;
			if (this.allowance < 1) {
				return false;
			}
			this.allowance--;
			return true;
		}
	}

	private final MinecraftServer server;
	private final Who who;
	private final Path file;
	/** In the order they were shared, which is the order they draw in. Server thread. */
	private final LinkedHashMap<UUID, Entry> drawings = new LinkedHashMap<>();
	/** What is on disk and sent to joining players. Server thread. */
	private final LinkedHashMap<UUID, Entry> committed = new LinkedHashMap<>();
	private final Map<UUID, Listener> listeners = new HashMap<>();
	/** Writes the file off the server thread, one write at a time. */
	private final ExecutorService saver = Executors.newSingleThreadExecutor(r -> {
		Thread thread = new Thread(r, "diorama-drawings-save");
		thread.setDaemon(true);
		return thread;
	});
	/** What to do once the next write finishes; server thread only. */
	private final List<Saved> queued = new ArrayList<>();
	/** The batch currently writing on {@link #saver}; server thread only. */
	private List<Saved> inFlight = List.of();
	/** Whether the current {@link #inFlight} write failed before its server-thread callback ran. */
	private volatile boolean inFlightFailed;
	/** Whether a write is running or waiting to report back on the server thread. */
	private boolean saving;

	private record Saved(Runnable written, Runnable failed) {
	}

	private SharedDrawings(MinecraftServer server, Who who, Path file) {
		this.server = server;
		this.who = who;
		this.file = file;
	}

	/** A dedicated server started: reads the setting, adding it to the file if it isn't there, and the drawings. */
	static void started(MinecraftServer server, Path configFolder) {
		Who who = load(configFolder);
		if (who == Who.OFF) {
			Diorama.LOGGER.info("Diorama on the server: players don't share drawings ({}=off)", KEY);
			return;
		}
		SharedDrawings shared = new SharedDrawings(server, who, server.getWorldPath(LevelResource.ROOT).resolve(FILE));
		shared.read();
		running = shared;
		Diorama.LOGGER.info("Diorama on the server: {} can share drawings on the map ({} shared)", who == Who.OPS ? "operators" : "players", shared.drawings.size());
	}

	static void stopped(MinecraftServer server) {
		SharedDrawings shared = running;
		if (shared != null && shared.server == server) {
			running = null;
			shared.saver.shutdown();
			boolean drained = false;
			try {
				// The last write, if one is still going.
				drained = shared.saver.awaitTermination(10, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			if (drained) {
				if (shared.saving && shared.inFlightFailed) {
					for (int i = shared.inFlight.size() - 1; i >= 0; i--) {
						shared.inFlight.get(i).failed().run();
					}
				}
				shared.saving = false;
				shared.inFlight = List.of();
				if (!shared.queued.isEmpty()) {
					shared.queued.clear();
					shared.writeFile(new ArrayList<>(shared.drawings.values()));
				}
			}
		}
	}

	/** A player's Diorama listens. Server thread. Tells them what they can do, then sends every drawing. */
	static void listening(ServerPlayer player) {
		SharedDrawings shared = running;
		if (shared == null || player.level().getServer() != shared.server) {
			return;
		}
		// Players who left go as others join, so a server where no one draws doesn't keep them.
		shared.listeners.values().removeIf(l -> l.current(shared.server) == null);
		shared.listeners.put(player.getUUID(), new Listener(player));
		boolean op = op(player);
		ShareProtocol.send(player, message(HELLO, out -> {
			out.writeShort(VERSION);
			out.writeBoolean(shared.who == Who.EVERYONE || op);
			out.writeBoolean(op);
		}));
		shared.sendAll(player);
	}

	/** Whether a player is an operator, as the game's own commands that change the world ask. */
	private static boolean op(ServerPlayer player) {
		//? if >=1.21.11 {
		return net.minecraft.commands.Commands.hasPermission(net.minecraft.commands.CommandPermissionLevels.LEVEL_GAMEMASTERS).test(player.createCommandSourceStack());
		//?} else {
		/*return player.createCommandSourceStack().hasPermission(2);
		*///?}
	}

	/** A drawings message from a player's Diorama. Server thread. */
	static void receive(ServerPlayer player, byte[] data) {
		SharedDrawings shared = running;
		if (shared == null || player.level().getServer() != shared.server) {
			return;
		}
		Listener listener = shared.listeners.get(player.getUUID());
		if (listener == null || listener.connection != player.connection) {
			return;
		}
		listener.player = player;
		try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(data))) {
			in.readUnsignedByte();
			in.readUTF();
			int kind = in.readUnsignedByte();
			if (kind == ADD) {
				Entry asked = read(in, false);
				UUID owner = null;
				String ownerName = null;
				if (in.readBoolean()) {
					owner = new UUID(in.readLong(), in.readLong());
					ownerName = in.readUTF();
				}
				shared.add(listener, asked, owner, ownerName);
			} else if (kind == REMOVE) {
				shared.remove(listener, new UUID(in.readLong(), in.readLong()));
			}
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.debug("A malformed drawings message from {}", player.getName().getString(), e);
		}
	}

	private void add(Listener listener, Entry asked, @Nullable UUID owner, @Nullable String ownerName) {
		ServerPlayer player = listener.player;
		boolean op = op(player);
		int why = -1;
		Entry existing = this.drawings.get(asked.id());
		if (!listener.spend()) {
			why = BUSY;
		} else if (this.who != Who.EVERYONE && !op) {
			why = NOT_ALLOWED;
		} else if (!valid(asked)) {
			why = BAD;
		} else if (!op && !player.getUUID().equals(existing != null ? existing.owner() : owner != null ? owner : player.getUUID())) {
			// Changing someone else's drawing, or putting one back as someone else's.
			why = NOT_YOURS;
		} else if (existing == null && !op && this.drawings.values().stream().filter(d -> d.owner().equals(player.getUUID())).count() >= PER_PLAYER) {
			why = YOUR_LIMIT;
		} else if (existing == null && this.drawings.size() >= MOST) {
			why = FULL;
		} else if (this.drawings.values().stream().mapToInt(d -> d.points().length / 2).sum()
			- (existing != null ? existing.points().length / 2 : 0) + asked.points().length / 2 > MOST_POINTS) {
			why = FULL;
		}
		if (why >= 0) {
			refuse(player, asked.id(), why);
			return;
		}
		UUID keptOwner = existing != null ? existing.owner() : owner != null ? owner : player.getUUID();
		// A name only an operator's undo names: everyone else's drawings carry their own.
		String keptName = existing != null ? existing.ownerName()
			: !keptOwner.equals(player.getUUID()) && ownerName != null ? ownerName : player.getName().getString();
		Entry entry = new Entry(asked.id(), keptOwner, keptName, asked.kind(), asked.dimension(), 0xFF000000 | asked.color(), Math.floorMod(asked.turns(), 4),
			asked.text().strip(), asked.points());
		this.drawings.put(entry.id(), entry);
		this.save(() -> this.broadcast(adds(List.of(entry), false)), () -> {
			// Not in the file: no one has it, and its owner's Diorama keeps its own copy.
			if (this.drawings.get(entry.id()) == entry) {
				Entry kept = this.committed.get(entry.id());
				if (kept != null) {
					this.drawings.put(entry.id(), kept);
				} else {
					this.drawings.remove(entry.id());
				}
			}
			ServerPlayer now = listener.current(this.server);
			if (now != null) {
				refuse(now, entry.id(), BAD);
			}
		});
	}

	private static void refuse(ServerPlayer player, UUID id, int why) {
		ShareProtocol.send(player, message(REFUSED, out -> {
			out.writeLong(id.getMostSignificantBits());
			out.writeLong(id.getLeastSignificantBits());
			out.writeByte(why);
		}));
	}

	private static byte[] removal(UUID id) {
		return message(REMOVE, out -> {
			out.writeLong(id.getMostSignificantBits());
			out.writeLong(id.getLeastSignificantBits());
		});
	}

	private void remove(Listener listener, UUID id) {
		Entry existing = this.drawings.get(id);
		if (existing == null) {
			// Gone already: erased by someone else, or the client takes back a share the server refused.
			return;
		}
		ServerPlayer player = listener.player;
		if (!existing.owner().equals(player.getUUID()) && !op(player)) {
			// Their Diorama took it off their map: it goes back, while they ask within their allowance.
			if (listener.spend()) {
				ShareProtocol.send(player, adds(List.of(existing), false));
			}
			return;
		}
		this.drawings.remove(id);
		byte[] removed = removal(id);
		this.save(() -> this.broadcast(removed), () -> {
			Entry kept = this.committed.get(id);
			if (kept != null) {
				if (!this.drawings.containsKey(id)) {
					this.drawings.put(id, kept);
				}
				// Their Diorama took it off their map; put back what's still in the file.
				ServerPlayer now = listener.current(this.server);
				if (now != null) {
					ShareProtocol.send(now, adds(List.of(kept), false));
				}
			}
		});
	}

	/** Whether a drawing has what its kind needs, and nothing a client couldn't have drawn. */
	static boolean valid(Entry entry) {
		double[] points = entry.points();
		if (entry.kind() < 0 || entry.kind() > 2 || entry.dimension().isEmpty() || entry.dimension().length() > 256
			|| points.length % 2 != 0 || points.length > MAX_POINTS * 2 || entry.text().length() > NOTE_LENGTH) {
			return false;
		}
		for (double value : points) {
			if (!Double.isFinite(value) || Math.abs(value) > FARTHEST) {
				return false;
			}
		}
		int count = points.length / 2;
		return switch (entry.kind()) {
			case 0 -> count >= 2 && entry.text().isEmpty();
			case 1 -> count >= 3 && entry.text().isEmpty();
			default -> count == 1 && !entry.text().isBlank();
		};
	}

	/** Sends every committed drawing to a player who just joined, in messages of a few hundred KB. */
	private void sendAll(ServerPlayer player) {
		List<Entry> batch = new ArrayList<>();
		int bytes = 0;
		for (Entry entry : this.committed.values()) {
			batch.add(entry);
			bytes += 64 + entry.points().length * 8 + entry.text().length() * 3 + entry.dimension().length() + entry.ownerName().length();
			if (bytes >= BATCH_BYTES) {
				ShareProtocol.send(player, adds(batch, true));
				batch.clear();
				bytes = 0;
			}
		}
		if (!batch.isEmpty()) {
			ShareProtocol.send(player, adds(batch, true));
		}
	}

	/** Sends a message to every player whose Diorama listens and is still on. */
	private void broadcast(byte[] data) {
		Iterator<Listener> it = this.listeners.values().iterator();
		while (it.hasNext()) {
			ServerPlayer player = it.next().current(this.server);
			if (player == null) {
				it.remove();
				continue;
			}
			ShareProtocol.send(player, data);
		}
	}

	private static byte[] adds(List<Entry> entries, boolean joining) {
		return message(ADD, out -> {
			out.writeBoolean(joining);
			out.writeInt(entries.size());
			for (Entry entry : entries) {
				write(out, entry, true);
			}
		});
	}

	private interface Body {
		void write(DataOutputStream out) throws IOException;
	}

	/** A drawings message of a kind: {@link ShareProtocol#DRAWINGS}, the empty dimension, the kind, the body. */
	public static byte[] message(int kind, Body body) {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(bytes)) {
			out.writeByte(ShareProtocol.DRAWINGS);
			out.writeUTF("");
			out.writeByte(kind);
			body.write(out);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return bytes.toByteArray();
	}

	/** The client's ADD: one drawing without its owner, then the owner it keeps if it's put back, or none. */
	public static byte[] ask(Entry entry, @Nullable UUID owner, @Nullable String ownerName) {
		return message(ADD, out -> {
			write(out, entry, false);
			out.writeBoolean(owner != null);
			if (owner != null) {
				out.writeLong(owner.getMostSignificantBits());
				out.writeLong(owner.getLeastSignificantBits());
				out.writeUTF(ownerName == null ? "" : ownerName);
			}
		});
	}

	/** The client's REMOVE. */
	public static byte[] askRemove(UUID id) {
		return message(REMOVE, out -> {
			out.writeLong(id.getMostSignificantBits());
			out.writeLong(id.getLeastSignificantBits());
		});
	}

	/** One drawing as it travels; the server's copies name their owner. */
	public static void write(DataOutputStream out, Entry entry, boolean withOwner) throws IOException {
		out.writeLong(entry.id().getMostSignificantBits());
		out.writeLong(entry.id().getLeastSignificantBits());
		if (withOwner) {
			out.writeLong(entry.owner().getMostSignificantBits());
			out.writeLong(entry.owner().getLeastSignificantBits());
			out.writeUTF(entry.ownerName());
		}
		out.writeByte(entry.kind());
		out.writeUTF(entry.dimension());
		out.writeInt(entry.color());
		out.writeByte(entry.turns());
		out.writeUTF(entry.text());
		int count = entry.points().length / 2;
		out.writeShort(count);
		for (double value : entry.points()) {
			out.writeDouble(value);
		}
	}

	/** One drawing as {@link #write} wrote it; with no owner, it's nobody's ({@code new UUID(0, 0)}). */
	public static Entry read(DataInputStream in, boolean withOwner) throws IOException {
		UUID id = new UUID(in.readLong(), in.readLong());
		UUID owner = new UUID(0, 0);
		String ownerName = "";
		if (withOwner) {
			owner = new UUID(in.readLong(), in.readLong());
			ownerName = in.readUTF();
		}
		int kind = in.readUnsignedByte();
		String dimension = in.readUTF();
		int color = in.readInt();
		int turns = in.readUnsignedByte();
		String text = in.readUTF();
		int count = in.readUnsignedShort();
		// Never more than the message holds, whatever it says.
		if (count * 16 > in.available()) {
			throw new IOException("a drawing of " + count + " points in " + in.available() + " bytes");
		}
		double[] points = new double[count * 2];
		for (int i = 0; i < points.length; i++) {
			points[i] = in.readDouble();
		}
		return new Entry(id, owner, ownerName, kind, dimension, color, turns, text, points);
	}

	static Who load(Path configFolder) {
		Path file = ServerProperties.path(configFolder);
		Properties properties = ServerProperties.load(
			configFolder,
			List.of(SETTING),
			true,
			// The owner may have set it to off in there: without knowing, nothing is shared.
			e -> Diorama.LOGGER.warn("Couldn't read {} in {}; no drawings are shared until it can be read", KEY, file, e),
			e -> Diorama.LOGGER.warn("Couldn't add {} to {}", KEY, file, e)
		);
		if (properties == null) {
			return Who.OFF;
		}
		String text = properties.getProperty(KEY, Who.EVERYONE.key()).trim().toLowerCase(Locale.ROOT);
		for (Who who : Who.values()) {
			if (who.key().equals(text)) {
				return who;
			}
		}
		Diorama.LOGGER.warn("{} in {} is {}, which is none of everyone, ops and off; no drawings are shared", KEY, file, text);
		return Who.OFF;
	}

	/**
	 * Reads the file one entry at a time, so a single bad entry costs only itself. If anything
	 * couldn't be read, the file is copied aside first, as the next save rewrites it.
	 */
	private void read() {
		if (!Files.isRegularFile(this.file)) {
			return;
		}
		boolean damaged = false;
		try (Reader reader = Files.newBufferedReader(this.file, StandardCharsets.UTF_8)) {
			JsonElement root = JsonParser.parseReader(reader);
			if (!root.isJsonArray()) {
				damaged = true;
			} else {
				for (JsonElement element : root.getAsJsonArray()) {
					try {
						Entry entry = GSON.fromJson(element, Entry.class);
						if (entry != null && entry.id() != null && entry.owner() != null && entry.ownerName() != null && entry.dimension() != null
							&& entry.text() != null && entry.points() != null && valid(entry)) {
							this.drawings.put(entry.id(), entry);
						} else {
							damaged = true;
						}
					} catch (RuntimeException e) {
						damaged = true;
					}
				}
			}
		} catch (Exception e) {
			damaged = true;
			Diorama.LOGGER.error("Couldn't read the shared drawings in {}", this.file, e);
		}
		this.committed.putAll(this.drawings);
		if (damaged) {
			Path backup = this.file.resolveSibling(FILE + ".unreadable-" + System.currentTimeMillis());
			try {
				Files.copy(this.file, backup);
				Diorama.LOGGER.warn("Kept a copy of the unreadable shared drawings at {}", backup);
			} catch (IOException e) {
				Diorama.LOGGER.error("Couldn't back up {}", this.file, e);
			}
		}
	}

	/**
	 * Queues a write of the drawings off the server thread, one write in flight at a time, then
	 * runs {@code written} or {@code failed} back on the server thread before snapshotting any
	 * changes queued meanwhile. That way a failed write's rollback takes effect before the next
	 * write snapshots {@link #drawings}.
	 */
	private void save(Runnable written, Runnable failed) {
		this.queued.add(new Saved(written, failed));
		if (!this.saving) {
			this.writeNext();
		}
	}

	private void writeNext() {
		if (this.queued.isEmpty()) {
			return;
		}
		this.saving = true;
		List<Saved> batch = new ArrayList<>(this.queued);
		this.queued.clear();
		this.inFlight = batch;
		this.inFlightFailed = false;
		LinkedHashMap<UUID, Entry> snapshot = new LinkedHashMap<>(this.drawings);
		List<Entry> entries = new ArrayList<>(snapshot.values());
		try {
			this.saver.execute(() -> {
				boolean ok = this.writeFile(entries);
				if (!ok) {
					this.inFlightFailed = true;
				}
				this.server.execute(() -> {
					this.saving = false;
					this.inFlight = List.of();
					if (ok) {
						this.committed.clear();
						this.committed.putAll(snapshot);
						batch.forEach(s -> s.written().run());
					} else {
						for (int i = batch.size() - 1; i >= 0; i--) {
							batch.get(i).failed().run();
						}
					}
					this.writeNext();
				});
			});
		} catch (java.util.concurrent.RejectedExecutionException e) {
			// The server is stopping.
			this.saving = false;
			this.inFlight = List.of();
		}
	}

	private boolean writeFile(List<Entry> entries) {
		try {
			AtomicFiles.write(this.file, writer -> GSON.toJson(entries, writer));
			return true;
		} catch (IOException | RuntimeException e) {
			Diorama.LOGGER.error("Couldn't save the shared drawings to {}", this.file, e);
			return false;
		}
	}
}
