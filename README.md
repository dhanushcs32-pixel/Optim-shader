<p align="center">
  <img src="https://raw.githubusercontent.com/dhanushcs32-pixel/Optim-shader/main/docs/images/banner-hero.jpg" alt="Optim Shaders" width="100%" />
</p>

<p align="center">
  <a href="YOUR_CURSEFORGE_URL"><img src="https://img.shields.io/curseforge/v/1876203?style=flat&label=version&color=6d4c8f&labelColor=14162b" alt="Version" /></a>
  <img src="https://img.shields.io/curseforge/game-versions/1876203?style=flat&label=minecraft&color=6d4c8f&labelColor=14162b" alt="Minecraft Versions" />
  <img src="https://img.shields.io/badge/loader-fabric-6d4c8f?style=flat&labelColor=14162b" alt="Fabric" />
  <img src="https://img.shields.io/badge/license-MPL-2b2f4c?style=flat&labelColor=14162b" alt="License" />
</p>

<p align="center">
  A standalone, client-side Fabric shader mod for Minecraft 1.21.1 built for smooth performance on integrated graphics.
</p>

---

## Overview

Optim Shaders hooks directly into Minecraft's renderer using Fabric mixins and custom OpenGL 3.3 Core passes. On first launch, it detects your GPU tier and writes balanced defaults to `config/optimshader.json` without overwriting later manual changes.

* **Mod ID:** `optimshader`
* **Target:** Minecraft 1.21.1 (Fabric, client-side only)

<p align="center">
  <img src="https://raw.githubusercontent.com/dhanushcs32-pixel/Optim-shader/main/docs/images/banner-features.jpg" alt="Volumetric Clouds, Reflective Water, Dynamic Lighting, Custom Dimensions" width="100%" />
</p>

## How It Works

* **Sky & Clouds** (`SkyRenderer`, `HeroCloudVolume`, `common/atmosphere.glsl`) — Raymarched 3D cloud volumes driven by weather, along with 2D sky spectrum gradients, sunbeams, valley mist, lightning, and moon reflections.
* **Water** (`optim_water.fsh`) — Supports screen-space reflections (`SSR`), `Fast`, and `Vanilla` modes. Uses layered waves, dual-lobe GGX specular highlights for sun and moon glints, refraction, caustics, foam, and wakes.
* **Lighting & Post** (`OptimPostPass`, `radiance_composite.fsh`) — Directional sun and moon shadows, cloud shadows, contact ambient occlusion, and screen-space global illumination (SSGI). Dynamic handheld and placed lights use throttled chunk-section scans to keep CPU cost low.
* **Rain & Surface Masking** (`WorldSurfaceMap`) — Rolling heightmaps (`uWorldHeightmap`, `uWaterHeightmap`) update incrementally as you move, caching biome rain checks and capping chunk retries per frame to avoid stutter while flying. Soft edge filtering keeps roofs, caves, and dry biomes dry while tapering puddles under trees.
* **Dimensions** — Custom fog, heat haze, and embers in the Nether; a starfield, Milky Way band, 3D nebula, and crystal glow in the End.
* **GL State Safety** (`FrameContext`, `GlUnpackGuard`, Mixins) — Saves and restores FBOs, VAOs, the active shader program, pixel-unpack alignment, and `RenderSystem` states around custom passes so vanilla rendering stays intact.

## Requirements

<p align="center">
  <img src="https://raw.githubusercontent.com/dhanushcs32-pixel/Optim-shader/main/docs/images/system-requirements.jpg" alt="System Requirements" width="100%" />
</p>

* **Minecraft:** 1.21.1
* **Fabric Loader:** `>=0.16.0` (tested on `0.16.5`)
* **Fabric API:** Required (tested on `0.105.0+1.21.1`)
* **Java:** 21 or newer
* **Graphics:** OpenGL 3.3 Core with up-to-date drivers

## Installation

1. Install Fabric Loader and Fabric API for Minecraft 1.21.1.
2. Download the latest release `.jar` from Releases or CurseForge.
3. Place it in `.minecraft/mods/` (not `shaderpacks/`). Extract it first if downloaded as a `.zip`.

<p align="center">
  <img src="https://raw.githubusercontent.com/dhanushcs32-pixel/Optim-shader/main/docs/images/banner-slogan.jpg" alt="Smooth, Pretty, Wondrous" width="100%" />
</p>

## Controls & Configuration

Press <kbd>K</kbd> in-game (rebindable) to open the settings menu. Changes are saved to `config/optimshader.json`.

* **Settings:** Cloud resolution (`50%`, `75%`, `100%`), water mode (`W:SSR`, `W:Fst`, `W:Van`), shadows/AO, SSGI, and sunbeams.
* **Creative Mode:** Unlocks the sky spectrum picker, lighting presets, day-night pause, cloud selection, and weather controls.
* **Graphics Mode:** Custom water switches *Fabulous!* graphics to *Fancy* so depth and reflections resolve properly. Select `W:Van` to keep *Fabulous!*.

## Building from Source

Requires **JDK 21**. Uses the included Gradle `8.10.2` wrapper and Fabric Loom `1.7.4`.

```sh
git clone [https://github.com/dhanushcs32-pixel/Optim-shader.git](https://github.com/dhanushcs32-pixel/Optim-shader.git)
cd Optim-shader
```

Build the release JAR (written to `build/libs/optim-shader-1.1.0.jar`):

```sh
# Windows
.\gradlew.bat clean build

# Linux / macOS
./gradlew clean build
```

Run the dev client without keeping a background Gradle daemon open (useful on systems with shared GPU memory):

```powershell
.\gradlew.bat runClient --no-daemon -x downloadAssets
```

## Debugging

* **Startup timing:** World load logs `[OPTIM_INIT_PROFILE]` with shader compile and texture upload times.
* **GPU profiling:** Enable `GpuPassProfiler.enabled` during development to measure per-pass frame times.
* **Driver crashes:** On integrated GPUs, clearing the driver shader cache and closing heavy background apps usually prevents `GL_OUT_OF_MEMORY` or driver timeouts.

## License

Mozilla Public License — see `LICENSE` for details.

Created by **creeperman1347**.