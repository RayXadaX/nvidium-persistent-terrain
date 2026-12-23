# Nvidium Terrain Cache

**Persistent terrain meshes for Minecraft Java 26.4.1, Fabric, and Nvidium.**

Explore a world, leave, and come back to terrain you have already seen. The addon saves terrain meshes during play and progressively restores them when you rejoin a local world or switch dimensions. Sodium's live terrain replaces each cached section as it finishes building.

[Previous release for 26.3](https://github.com/RayXadaX/nvidium-persistent-terrain/releases/tag/v1.0.0-beta.1)

![View over a forest in Minecraft 26.3 from the Nvidium Terrain Cache test world](docs/images/terrain-cache.png)

## Installation

Put the addon JAR and the following dependencies in your instance's `mods` folder:

| Requirement | Version |
| --- | --- |
| Minecraft Java Edition | 26.4.1 |
| Java | 25 |
| Fabric Loader | 0.20.1 or newer |
| Fabric API | 0.170.1+26.4.1 |
| Sodium | `0.9.4+mc26.4` |
| Nvidium | `0.4.5-beta1-26.4` |
| Graphics hardware | An NVIDIA GPU supported by Nvidium |

Install the official Sodium and Nvidium JARs alongside this client addon. Select OpenGL as the graphics backend and restart Minecraft. Nvidium initializes on the OpenGL device. Expect a fresh terrain cache after upgrading because the cache identity includes Minecraft and dependency versions.

## Using the cache

1. Enter a local world with Nvidium active and explore normally.
2. Save and quit, then rejoin. Nearby terrain and sections in your view are prioritized while the world loads.
3. To restore previously explored terrain beyond Minecraft's render distance, raise **Region Keep Distance** in Nvidium's video settings. The addon uses that range subject to its own distance and memory limits.

Beta 1.0 supports **local worlds**. It caches opaque, cutout and translucent geometry, including water and stained glass. Existing regions remain readable. Revisit old areas within normal render distance once to capture missing transparency. Translucent quads are sorted per section when read. A worker reorders nearby translucent surfaces as you move, with a bounded working set (up to 2,048 sections and 8 MiB of tracked geometry). Only the changed translucent vertex ranges are uploaded. Overlapping surfaces can differ from live Sodium sorting as you move. Cached terrain can briefly reflect an earlier visit until the live mesh replaces it.

## Features

- Captures meshes already in CPU memory while you explore. The cache avoids GPU readback at world exit.
- Prefetches spatial regions on two read workers and writes on a separate worker. New data is appended for changed sections, and obsolete data is compacted in the background.
- Uses checksummed section payloads and alternating index snapshots so an interrupted write can fall back to the previous committed index.
- Restores across the full height of the dimension. Four-chunk rings prioritize nearby terrain among available sections. Within each ring, the camera, protected bases and travel direction influence the order. Missing data and asynchronous disk reads can still leave gaps.
- Moving keeps overlapping requests, pending reads and prepared sections. New requests cover newly exposed edges. A session indexes its cache directory once and tracks new regions as you explore.
- Identical pending or confirmed memory-resident meshes skip compression and disk writes. The cache reduces its GPU budget under live terrain pressure, keeping 128 MiB of headroom within Nvidium's geometry budget.
- Groups contiguous GPU copies and reserves part of its RAM budget for terrain near recent dimension exits.

## Video settings

Open **Persistent Terrain** in Sodium's video settings. New installations start on Balanced. Existing settings use Custom to preserve manual limits. Automatic selects a profile from the Java heap and CPU count. Select Custom for manual distance, speed, memory and frame pacing in **Advanced terrain settings**. Impact labels are estimates.

Enable persistence independently for the Overworld, Nether, End and other dimensions. These switches apply across local worlds. Disabling a dimension stops capture and restoration there. Normal Nvidium rendering continues. Unprotected files remain eligible for cleanup.

### Protecting a base

In a local world, choose **Bases and storage → Add base here**. Enter a name and a radius (1–128 chunks), then set the center. Each dimension has its own paged list. Select an entry to edit its name and radius, move it to your position or remove protection. Changes apply immediately. Existing single bases inherit the previous radius on migration. The radius slider now sets the default for new bases.

Each entry shows disk space for whole intersecting regions, including overlapping regions and protected files from previous cache identities. Base sizes can overlap. The world total counts each file once. Settings are stored in `<world>/nvidium-terrain-cache/bases.json`. Compatible configurations keep the same mesh identity. If the identity changes, previous protected regions remain on disk but are only rendered under their matching identity.

The cache prioritizes saved sections inside the circle when in range. It does not force chunks to load or keep distant meshes on the GPU. Live terrain still updates the saved meshes. Disk cleanup keeps whole regions overlapping each base, even if those files alone exceed the budget. The confirmation button clears unprotected disk files across the current world. Active terrain may be saved again.

| Limit | Default |
| --- | ---: |
| Maximum restore distance | 64 chunks, subject to Nvidium's retention setting |
| Cache RAM | 144 MiB |
| Provisional mesh VRAM | 384 MiB, capped at one-quarter of Nvidium's geometry budget |
| Disk cache per world | 1 GiB |
| Cache upload per frame | Up to 1 MiB. A larger section can upload on its own |

**Faster saves (LZ4)** trades disk space for faster compression and decompression. DEFLATE is the default. Changing the option affects new writes, and both codecs can coexist in the same region.

Settings are stored in `config/nvidium-terrain-cache.json`. Each local world stores its cache under `<world>/nvidium-terrain-cache/`. Regions from the 0.1 and 0.2 builds can be read and are upgraded individually when rewritten. Older builds recreate the regions already converted to the new format.

## Validation and development

In the original 26.3 test on an RTX 4070 Laptop GPU, a test run on a copy of the development world restored **7,827 sections**, including **5,420 beyond the vanilla render distance**. The first distant mesh was uploaded **484 ms after the cache session opened**. This is a single-run measurement of cache restoration.

| Task | Windows | Linux or macOS |
| --- | --- | --- |
| Build and run the checks | `gradlew.bat build` | `./gradlew build` |
| Launch the Fabric development client | `gradlew.bat runClient` | `./gradlew runClient` |
| Compare compression codecs | `gradlew.bat compressionBenchmark` | `./gradlew compressionBenchmark` |

The build writes the addon JAR to `build/libs/`. The compression benchmark reads a sample of legacy regions from the path configured by the `benchmarkCacheDir` Gradle property. On a running client, enable **Performance statistics (F3)** to see restoration timing, provisional VRAM use, and p95/p99 frame times.

## Credits and license

[NviCache by KimberliteX](https://github.com/kimberlitex/nvicache) inspired the persistent geometry cache. This implementation targets the [Nvidium 26.4.1 renderer](https://github.com/MCRcortex/nvidium/tree/d593635) and Sodium's Fabric configuration API. The project is distributed under the [GNU LGPL 3.0](LICENSE.txt).
