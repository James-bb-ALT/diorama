<img src="assets/icon.png" width="64" height="64" alt="">

# Diorama

A minimap and world map for Minecraft that draws your world at an angle, like a little model of it on a table. Towers stand up, cliffs have faces and trees cast shadows.

**Download:** [Modrinth](https://modrinth.com/mod/diorama-map) · [CurseForge](https://www.curseforge.com/minecraft/mc-mods/diorama) · [GitHub releases](https://github.com/SunkenInTime/diorama/releases)

![A castle beside a village on Diorama's fullscreen map](docs/images/map.jpg)

## What you get

- **A minimap** in the corner of your choice, square or round, with a compass, your coordinates, the biome and, if you turn it on, the game time.
- **A fullscreen map** you can drag and zoom, from single blocks out to about 10,000 blocks across.
- **A map that remembers.** Everywhere you've been is saved, per world and dimension, so it's still there next time. Places you haven't seen yet sit under drifting fog.
- **Caves and the Nether.** Underground, the map shows the cave you're in. In the Nether it looks in under the bedrock roof.
- **Every dimension from anywhere.** A button on the map shows the Nether, the End or a modded dimension you've mapped, without going there, and you can add waypoints or teleport from it.
- **A radar** that shows players and mobs as their own faces, outlined red, yellow or green for hostile, neutral or passive, and dropped items as small aqua dots. Each kind has its own on/off and icon size, players and mobs can show their names (hold Tab, the player list key, to see them on the minimap), and you can make categories from any mobs you pick: with Cobblemon or Pixelmon there is already one for Pokémon.
- **Waypoints** on the map and floating in the world, with an icon or up to four letters on each pin, a marker where you died, a pin on the bed you last slept in, folders to sort them, a distance limit for when there are too many, and an [Add] link when someone shares one in chat.
- **A right-click menu** on the map to add a waypoint, drop a temporary one, copy the coordinates, share the spot in chat, or teleport there if you're allowed to use `/tp`.
- **Drawing on the map.** The pencil beside the zoom buttons lets you draw freehand, click out lines, mark areas, leave notes and measure how far apart two places are, in the waypoint colours. Drawings stay put at every zoom and show on the minimap too. On a server that has Diorama, turn on Shared in the drawing tools, or right-click a drawing and pick Share drawing, and everyone there with Diorama sees it. Only you and the server's operators can erase what you share, and the server owner can limit sharing to operators or turn it off with `share-drawings` in `config/diorama-server.properties`.

| | |
| --- | --- |
| ![The minimap in the corner while playing](docs/images/in-game.jpg) | ![A cave on the map](docs/images/cave.jpg) |
| ![Waypoints floating in the world](docs/images/waypoints-in-world.jpg) | ![The Nether from above](docs/images/nether.jpg) |

## Install

1. Install [Fabric](https://fabricmc.net/use/) with [Fabric API](https://modrinth.com/mod/fabric-api), [NeoForge](https://neoforged.net/), or [Forge](https://files.minecraftforge.net/) for 1.20.1.
2. Download the Diorama file for your Minecraft version and loader, and put it in your `mods` folder.

Diorama runs on Fabric for Minecraft 1.20.1, 1.21 to 1.21.11 and 26.1 to 26.4, and on NeoForge for every version NeoForge has a stable release for: 1.21, 1.21.1, 1.21.3, 1.21.4, 1.21.5, 1.21.8, 1.21.10, 1.21.11, 26.1.2, 26.2 and 26.3. On Forge it runs on 1.20.1, with Forge 47.1 or later.

Players don't need it on the server. A server can have it too, to draw a map of its world anyone can open in a browser: see [The web map](docs/web-map.md). A Spigot, Paper or Folia server can't run Diorama, but its plugins can still add overlays, markers and radar rules to players' maps: see [Driving Diorama from a server plugin](docs/server-api.md).

Your own map can show in a browser too, on a second monitor, a tablet or a phone, in singleplayer as well: see [Your map on a second screen](docs/second-screen.md).

## Keys

| Key | What it does |
| --- | --- |
| `M` | Open the fullscreen map |
| `B` | Add a waypoint where you're standing |
| `U` | List your waypoints |
| `=` / `-` | Zoom the minimap in and out |

You can change these in Minecraft's **Controls** screen, under Diorama. Map settings, hiding the minimap, hiding the waypoints in the world, switching the map's dimension and turning the map have keys too, unbound until you set one.

On the fullscreen map, drag to move around, scroll to zoom, click a waypoint to edit it and right-click anywhere else for the menu. `C` switches between the surface and the cave view, `L` switches the map between day and night, `PgUp` and `PgDn` move the cave view up and down, and `Space` brings the map back to you. While drawing, right-drag moves the map, `Ctrl+Z` undoes and `Esc` stops drawing.

The fullscreen map can also show the chunk grid, slime chunks (singleplayer only) and the spots where monsters can spawn. Turn them on in the settings.

## Settings

Open them with the **Settings** button on the fullscreen map, or from the mod list (Mod Menu on Fabric). They cover the minimap's size, opacity, shape, corner and frame, which mobs the radar shows and how, how waypoints look in the world, and more.

- **Slower computer?** Set **Quality** to Fast. The map fills in about four times sooner and the fog is cheaper to draw.
- **GPU baking** draws the map on your graphics card instead of the processor, so it fills in faster and the game uses less CPU. It's on by default. If your graphics card draws the map differently from the processor, is too slow or crashes, Diorama goes back to the processor by itself and remembers that for this card. You can turn it off in the settings.
- **Fill in from world save.** In singleplayer the map fills in from the world's own save, a little at a time in the background, nearest to you first. Every finished chunk shows up, including areas made by tools like Chunky, without walking there. Caves stay hidden until you've been there, and only the main map fills in, so a new map you make starts blank. Turn it off if you'd rather uncover the map yourself; what's already drawn stays.
- **Minimap gone?** Another mod may be hiding it: mods made for Diorama can hide the minimap or the waypoints in the world while they show their own view. The Minimap tab says which mod is doing it, and the **Addons** tab, there when you have such a mod, lists them and lets you untick any one to stop it.
- **Sharing your settings.** They're saved in `.minecraft/diorama/config.json`. Copy that file into a friend's `.minecraft/diorama/` folder to give them the same setup.

Your maps and waypoints are saved next to it, in `.minecraft/diorama/`, one folder per world.

## On servers

Each world on a server gets its own map and waypoints. Diorama tells worlds behind one address apart by their seed, so a network's lobby and survival worlds, or a map reset, get separate maps. Worlds that share a seed share a map, unless the server sends a level ID for each world, as servers set up for Xaero's mods do. Realms get their own too.

Servers can limit Diorama with the same chat codes Xaero's Minimap uses. "Fair play" turns off the radar and only shows caves you've actually seen. "No minimap" turns the map off.

When the server has Diorama too, its operators can place waypoints for everyone with `/diorama-server waypoint add <name>`. They show in a Server folder of your waypoint list: you can hide them, or the whole folder, but not change them. The server's [web map](docs/web-map.md) shows them as well.

## Works with

- **Xaero's Minimap.** The waypoint list can import your Xaero waypoints, and export Diorama's as Xaero's files: copy the world's folder from the export into `.minecraft/xaero/minimap` while you're out of that world, because Xaero's can save the waypoints it has in memory over the copied files. Copying over a world Xaero's already has waypoints for replaces Xaero's waypoints there. In singleplayer that folder holds the map in use in each dimension, and every other map has a folder of its own in `Other maps` with a world folder inside: copy that world folder in instead. On a server each map is a sub-world you pick in Xaero's waypoint list. When you join a world where Xaero's has waypoints Diorama doesn't, a line in chat links to it. Shared Xaero waypoints get an [Add] link, and on servers with Xaero's player tracking you can see far-away players on the map.
- **Radar icon packs** made for Xaero's Minimap work in Diorama too. You can also make your own: see [Custom radar icons](docs/radar-icons.md).
- **Resource packs** can redraw the waypoint icons or add new ones: an 11x11 picture in `assets/<namespace>/textures/waypoint_icons/`, with a dark outline, like the ones Diorama ships in `assets/diorama/textures/waypoint_icons/`.
- **Custom minimap frames.** A resource pack can replace the frame around the minimap, square or round, with one picture and no code. See [Custom minimap frames](docs/minimap-frames.md), with an example pack to start from.
- **Waystones.** Waystones you've found show on the map in a folder of their own.
- **FTB Chunks.** Claimed land shows on the map and minimap in its team's colour, with a stronger edge where the owner changes. Hover over it to see who owns it. Where the claims show is a setting under Overlays.
- **Create copycats** (and Copycats+) show on the map as the block they copy.
- **Create and Create Aeronautics.** Trains, contraptions and Aeronautics ships show on the map and minimap as their own blocks, where they are now, moving and turning as they do.

## Help and contributing

Found a bug or want something added? [Open an issue](https://github.com/SunkenInTime/diorama/issues).

Want to build Diorama yourself? [Building and testing](docs/development.md) has the details. Sending a pull request? Read [Contributing](CONTRIBUTING.md) first: it asks for screenshots from the running game, one change per pull request, and the AI model's name if one wrote it.

Diorama is under the [MIT license](LICENSE).
