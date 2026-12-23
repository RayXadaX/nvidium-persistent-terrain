# Nvidium Terrain Cache

A Fabric client addon for **Minecraft Java 26.4.1** that remembers explored terrain in **singleplayer worlds**. When you return, it restores distant scenery, including water and stained glass, while Sodium rebuilds nearby chunks.

![A lake and forest return from the terrain cache after restarting Minecraft at a render distance of 5 chunks](docs/images/terrain-cache.gif)

*After a full restart, the cache restored 17,372 sections beyond the 5-chunk render distance in this world.*
## Installation

Use Java 25, Fabric Loader 0.20.1 or newer, and an NVIDIA GPU supported by Nvidium. Put the addon JAR and these Fabric mods in your `mods` folder.

| Mod | Tested version |
| --- | --- |
| [Fabric API](https://modrinth.com/mod/fabric-api) | `0.170.1+26.4.1` |
| [Sodium](https://modrinth.com/mod/sodium/version/Q5eO2uNw) | `0.9.4+mc26.4` |
| [Nvidium](https://modrinth.com/mod/nvidium/version/76ySPRdF) | `0.4.5-beta1-26.4` |

Select **OpenGL** and restart Minecraft. To see cached terrain beyond your render distance, increase **Region Keep Distance** in Nvidium. Explore, save and quit, then reopen the world.

## Settings

Open **Persistent Terrain** in Sodium’s video settings.

- **Performance profile** — Start with Balanced. Choose Custom to adjust distance, memory and restoration speed.
- **Dimensions** — Toggle caching for the Overworld, Nether, End and other dimensions. Nvidium continues rendering normally everywhere.
- **Bases and storage → Add base here** — Name each base and choose a radius of 1–128 chunks. Protected regions survive disk cleanup and may exceed your storage limit. Protection never forces chunks to load.

Terrain returns in four-chunk rings, favoring nearby areas, protected bases and your direction of travel. Limited graphics memory can leave gaps. If an older cache lacks water or glass, revisit the area within normal render distance once.

## Build

Run `gradlew.bat build` on Windows or `./gradlew build` on Linux or macOS. The JAR appears in `build/libs/`.

Inspired by [NviCache](https://github.com/kimberlitex/nvicache). Licensed under [LGPL-3.0](LICENSE.txt).
