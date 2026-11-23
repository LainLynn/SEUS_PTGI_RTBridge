# RTBridge

RTBridge is a Fabric mod for Minecraft 26.3 that brings hardware ray tracing and NVIDIA DLSS (Super Resolution, Ray Reconstruction, Frame
Generation and Reflex) to Iris on Minecraft's Vulkan backend. It comes with an installer that adapts
**SEUS PTGI HRR Test 2.1** (with GeForceLegend's **GFME 1.22** patch) to work with it.

> RTBridge does not include SEUS. You need your own copy from Sonic Ether's Patreon. The installer changes that copy on
> your computer only.

## Requirements

- An NVIDIA RTX graphics card with a current driver
- Linux or Windows, 64-bit (x86-64)
- Minecraft **26.3** with **Fabric Loader 0.20+** and **Java 25** (any launcher; Prism Launcher is used in the
  examples below)
- **Sodium** and an **Iris build with Vulkan support** for 26.3 (acquired from the unstable-releases channel in the Iris Project discord server https://discord.gg/the-iris-project-774352792659820594; the Distant Horizons build that works with this setup can also be found there), both installed in the same instance.
- **Java 17 or newer** to run the installer. The Java your launcher uses for Minecraft works.
- **SEUS PTGI HRR Test 2.1**, downloaded from [Sonic Ether's Patreon](https://www.patreon.com/sonicether) as
  `SEUS PTGI HRR Test 2.1.zip`. Keep the original zip as downloaded: the installer checks it and rejects modified
  or re-zipped copies.

Optional: Distant Horizons (3.3.5+) and Physics Mod (tested on version 3.2.5 and it does have issues with some of its functionality when used with Sodium versions above 0.9.3-beta.1) are supported when they are installed.

## Installation

1. Close Minecraft.
2. Download `rtbridge-seus-installer.jar` from the releases page.
3. Put `SEUS PTGI HRR Test 2.1.zip` in the same folder as the installer, or in your `Downloads` folder.
4. Find your instance's game folder (the one with `mods/` and `shaderpacks/` in it), then run the installer as
   shown below for your system.

### Linux

Game folder:

| Launcher | Folder |
|---|---|
| Prism Launcher | `~/.local/share/PrismLauncher/instances/<instance name>/minecraft` |
| Prism Launcher (Flatpak) | `~/.var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher/instances/<instance name>/minecraft` |
| Official launcher | `~/.minecraft` |

In Prism you can also right-click the instance → **Folder** to open it.

Open a terminal in the folder where you downloaded the installer and run:

```sh
java -jar rtbridge-seus-installer.jar --minecraft "$HOME/.local/share/PrismLauncher/instances/<instance name>/minecraft"
```

### Windows

> The Windows build is new and not yet tested on many systems. Please report any problems.

Game folder:

| Launcher | Folder |
|---|---|
| Prism Launcher | `%APPDATA%\PrismLauncher\instances\<instance name>\minecraft` |
| Official launcher | `%APPDATA%\.minecraft` |

In Prism you can also right-click the instance → **Folder** to open it. Click the address bar of that Explorer window
to copy the full path.

Open the folder where you downloaded the installer. Then either use **Command Prompt** (type `cmd` in the Explorer
address bar and press Enter) or **PowerShell** (right-click inside the folder → *Open in Terminal*). The commands are
slightly different.

Command Prompt:

```bat
java -jar rtbridge-seus-installer.jar --minecraft "%APPDATA%\PrismLauncher\instances\<instance name>\minecraft"
```

PowerShell:

```powershell
java -jar rtbridge-seus-installer.jar --minecraft "$env:APPDATA\PrismLauncher\instances\<instance name>\minecraft"
```

If Windows says `java` is not recognized, you don't have Java on your PATH. Use the full path to a Java 17+
`java.exe` instead. If you use Prism, it already has one. Use `java.exe`, not `javaw.exe`: `javaw.exe` shows no output
and can't ask the license question.

Command Prompt:

```bat
"%APPDATA%\PrismLauncher\java\java-runtime-epsilon\bin\java.exe" -jar rtbridge-seus-installer.jar --minecraft "%APPDATA%\PrismLauncher\instances\<instance name>\minecraft"
```

PowerShell (note the `&` at the start):

```powershell
& "$env:APPDATA\PrismLauncher\java\java-runtime-epsilon\bin\java.exe" -jar rtbridge-seus-installer.jar --minecraft "$env:APPDATA\PrismLauncher\instances\<instance name>\minecraft"
```

If that folder doesn't exist, Prism's **Settings → Java** shows the path of the Java it uses.

### What the installer does

1. Checks that `SEUS PTGI HRR Test 2.1.zip` is the original Patreon download.
2. Runs GeForceLegend's GFME 1.22 patch on it. The patch is bundled unedited.
3. Applies the RTBridge changes and saves `SEUS PTGI HRR Test 2.1 GFME 1.22 RC1 + RTBridge.zip` in `shaderpacks/`.
4. Installs the mod into `mods/` and its native library into `rtbridge/`. Older RTBridge jars are removed.
5. Asks whether to download the NVIDIA DLSS runtime libraries directly from
   [NVIDIA's DLSS repository](https://github.com/NVIDIA/DLSS) into `rtbridge/ngx/`. These are licensed by NVIDIA
   under the NVIDIA RTX SDKs License, which you accept by answering **y**. Without them, DLSS stays off.

The installer always works on a copy: your SEUS zip is not changed. You can run it again at any time, for example
after updating RTBridge.

Options:

| Option | Meaning |
|---|---|
| `--minecraft <folder>` | Game folder to install into (required) |
| `--seus <file>` | Path to `SEUS PTGI HRR Test 2.1.zip`, if it is somewhere else |
| `--accept-nvidia-license` | Download the NVIDIA libraries without asking (accepts NVIDIA's license) |
| `--skip-nvidia` | Do not download the NVIDIA libraries |
| `--out <folder>` | Only build the shader pack, into this folder (no mod install) |

## First start

1. Start Minecraft and set **Options → Video Settings → Graphics API** to **Prefer Vulkan (Experimental)**, then
   restart the game. RTBridge only works on Vulkan. On Windows the *Default* setting uses OpenGL, which renders no
   terrain with this pack.
   On laptops with two GPUs, also make sure the game runs on the NVIDIA card. In Windows, add the `javaw.exe` your
   launcher uses under **Settings → System → Display → Graphics** and set it to *High performance*. The game log
   should say `Using graphics backend Vulkan` and name your RTX card.
2. Open **Options → Video Settings → Shader Packs** and select **SEUS PTGI HRR Test 2.1 GFME 1.22 RC1 + RTBridge**.
3. That's it: DLSS, Ray Reconstruction, hardware ray tracing, Frame Generation and Reflex are on by default. The
   pack's own options are under **Shader Pack Settings**.
4. The mod's own settings (quality presets, ray tracing, Frame Generation, Reflex, HDR and so on) are on the
   **RTBridge** page in Sodium's video settings. HDR turns on by itself when Windows / your desktop has HDR
   enabled for the display; otherwise the game stays SDR.

The settings are stored in `rtbridge/config.properties` in the game folder. If DLSS doesn't turn on, check the game
log for lines starting with `[RTBridge]` and the NGX log in `rtbridge/data/`.

## Uninstalling

Delete these from the game folder:

- `mods/rtbridge-*.jar`
- the `rtbridge/` folder
- `shaderpacks/SEUS PTGI HRR Test 2.1 GFME 1.22 RC1 + RTBridge.zip`

## AI usage

RTBridge was written with extensive help from an AI coding assistant (Anthropic's Claude, through Claude Code). Most of
the mod's code, the shader pack changes, the installer and this README were produced by the AI under the author's
direction; the author chose the features, tested every build in game and decided what was kept. Expect the bugs that
come with that: please report anything that looks wrong.

## Credits and licenses

- **SEUS PTGI HRR Test 2.1**: © Cody Darr (Sonic Ether), under the SEUS License. Not included. Get it from
  [Sonic Ether's Patreon](https://www.patreon.com/sonicether).
- **GFME 1.22 patch**: by [GeForceLegend](https://github.com/GeForceLegend/SEUS_PTGI_GFME). Included unedited under
  the GFME license, which allows that with clear credit.
- **NVIDIA DLSS**: © NVIDIA Corporation, under the NVIDIA RTX SDKs License. NVIDIA, RTX and DLSS are trademarks of
  NVIDIA Corporation. RTBridge is not sponsored or endorsed by NVIDIA.
- **AMD FidelityFX SDK 1.1.4** (FSR 3.1 frame generation): © Advanced Micro Devices, Inc., MIT license.

The installer copies the full third-party notices and NVIDIA's license into `rtbridge/licenses/`.

## Building from source

Linux, with CMake, a C++17 compiler, Vulkan headers and a Prism Launcher instance of Minecraft 26.3 that has Iris,
Sodium, Physics Mod and Distant Horizons (needed to compile against them):

```sh
tools/fetch_sdks.sh      # NVIDIA DLSS SDK + AMD FidelityFX SDK (accepts NVIDIA's license)
./build.sh               # native library + mod jar in build/
```

The Windows native library is built by the GitHub Actions workflow in `.github/workflows/native.yml`. To build the
installer you also need the local shader pack sources and the GFME files, which are not part of this repository
(see `patcher/build.sh`).
