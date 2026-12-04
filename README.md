# SP-DLSS 2.2.0 — DLSS + Frame Generation for Minecraft 1.21.11 and 26.1.2 / 26.2 / 26.3 + Iris shaders

A Fabric mod built on top of **RenderScale**. RenderScale renders the world (including Iris/Complementary shaders) at a reduced resolution. SP-DLSS replaces its upscaler with **NVIDIA DLSS Super Resolution**, adds **DLSS Frame Generation** (also on RTX 20/30 through opendlssg) and a low-latency mode in the spirit of NVIDIA Reflex.

PureScale is not needed and is incompatible (`breaks` in `fabric.mod.json`): the mod has its own native bridge, its own DLSS runtime search and its own UI.

## Supported Minecraft versions

| Minecraft | Jar | Java | RenderScale | Also needs |
|---|---|---|---|---|
| 1.21.11 | `spdlss-2.2.0.jar` | 21+ | 1.4.0-alpha.4+ | Fabric API |
| 26.1.2 | `spdlss-2.2.0+26.1.2.jar` | 25 | 1.4.0-alpha.4+26.1 | Fabric API, Cloth Config 26.1 |
| 26.2 | `spdlss-2.2.0+26.2.jar` | 25 | 1.4.0-alpha.4+26.2 | Fabric API, Cloth Config 26.2 |
| 26.3 | `spdlss-2.2.0+26.3.jar` | 25 | 2.0.0-beta.1+26.3 | Fabric API, Cloth Config 26.3 |

All versions have the same features and UI. On 26.2 and 26.3 the game must run on the **OpenGL** backend (Iris selects it). On Vulkan, SP-DLSS stays inactive. Tested with Fabric Loader 0.20.1, Sodium 0.9.2 and Iris 1.11.4 (26.1.2, 26.2) / 1.11.7 (26.3).

## Source and binaries

Every release jar is built by [GitHub Actions](.github/workflows/build.yml) from this repository: `spdlss.dll` and
opendlssg are compiled from source in the workflow, and the NVIDIA Streamline files are checked byte for byte against
NVIDIA's official release. Origins, versions and hashes: [THIRD_PARTY_BINARIES.md](THIRD_PARTY_BINARIES.md).

## What's new in 2.2.0

- **DLSS 5 (neural rendering), experimental** ("DLSS 5 β" page in the F6 menu).
  - The runtime file `nvngx_dlssnr.dll` is **not included and never downloaded**. If you have it, put it into `.minecraft/spdlss/`. It is picked up without a restart.
  - The original file runs on RTX 50 only; RTX 20–40 need a patched build.
  - The runtime only works under Direct3D 12. The mod runs it on its own D3D12 device and shares frames with OpenGL without CPU copies.
  - **Stage**: before DLSS (render resolution, cheaper) or after DLSS (output resolution, NVIDIA's order).
  - **Passes** (1–3), **style** (default / natural / cinematic), **network** (auto / large / small).
  - **Intensity**, **tone** and **structure** sliders.
  - The HUD never goes through the network. Frame generation gets the processed frame.
  - The menu shows DLSS 5's real GPU time, the frame time and whether VRAM is over budget.
  - DLSS-G stops generating frames once a real frame takes over 100 ms. The menu then says so, and **Fast mode** switches to: before DLSS + small network + 1 pass.
  - It is heavy. On an RTX 3060 Ti at 720p it costs about 27 ms (small network) to 45 ms (large).
- **Reflection motion vectors, experimental** (`reflectionMotion`): water and glass reflections get motion from the mirrored geometry. DLSS is told to trust its history less there.
- **Fixes after a resolution change** (hi-res screenshot mods, window resize):
  - The liquid-glass UI no longer draws into a deleted texture.
  - Particle motion vectors survive a session rebuild.
  - Frame generation keeps its presenter through short off-screen renders.
  - Frame generation rebuilds the presenter after a failed Present instead of switching itself off.

## What's new in 2.1.2

- **Liquid-glass menu and overlay.** Every panel, card and control is now refracting glass, drawn by a shader pass right before the GUI. Curved rims bend and magnify the world behind them with a slight chromatic split. The panel is frosted, a specular highlight runs along the edges, and soft shadows sit under each piece. Layers refract each other (world → panel → cards → controls → droplets). Behind the menu the world is darkened, and bright backdrops are dimmed more so text stays readable. Set `glassRefraction=false` for the flat look.
- **Liquid controls.** Selected options are green glass droplets that flow between slots. Switch and slider knobs are white droplets that stretch and turn into a clear magnifying lens while held.
- **Spring animations** for opening and closing the menu, switches, segmented pills, selectors, sliders, buttons, the latency number and the overlay size.
- **Russian and English UI** with a RU/EN switch in the menu header (`language`: AUTO follows the game language).
- **Inter font** for the menu and overlay (`uiFont`), text aligned to the physical pixel grid, and a new mod icon.

## What's new in 2.1.1

- **First-person hand with Iris shader packs.** Iris draws the hand into the world depth (compressed below 0.5625) instead of into the hand-only buffer the mod read before, so with shader packs the hand was missing from the frame-generation UI mask and got bogus motion vectors (a world point 10 cm from the camera), which smeared it while walking. The mod now finds the hand by that depth: it is masked for DLSS-G and has zero motion.
- **New look for the F6 menu and the overlay:** dark tinted glass with a bright rim and soft sheen, NVIDIA-green lit controls (segmented pills, switches, sliders, buttons), anti-aliased rounded corners drawn in physical pixels from cached corner textures.

## What's new in 2.1

- **DLSS Frame Generation (DLSS-G), 2x / 3x / 4x** ("Frame Gen" in the F6 menu, `frameGen`, `fgFrames`).
  - Minecraft draws with OpenGL, DLSS-G only works on a D3D12/Vulkan swap chain. While frame generation is on, a child window covers the game window and a D3D12 swap chain (through NVIDIA Streamline) presents into it; the GL window stops swapping.
  - Frames, depth and motion vectors are shared between GL and D3D12 without CPU copies (`GL_EXT_memory_object_win32`, `GL_EXT_semaphore_win32`); NVIDIA Reflex (the real one, from Streamline) paces the frames.
  - **RTX 40/50**: works natively. **RTX 20/30**: through [opendlssg](https://github.com/rodjunger/opendlssgenabler) (GPL-3.0, built from source, see `third_party/opendlssg`), `fgUnlock=true`. Tested on an RTX 3060 Ti at 2x–4x.
  - DLSS-G pauses itself in menus and while the game window is not in front.
  - The HUD and the first-person hand are passed as a UI mask (`fgStableHud`): they are taken from the newest real frame instead of being warped.
- **Particles get their own motion vectors** (`particleMotion`): every billboard particle reports where it was drawn; a small instanced pass writes its real motion over the camera motion. Less ghosting with DLSS and frame generation.
- **Glass and water**: motion vectors come from the depth before translucent terrain (`opaqueDepthMotion`), so what is seen through glass moves with its own depth.
- **FPS readouts with frame generation**: the overlay and the F3 screen show the frames that reach the screen, the rendered rate and the measured multiplier (`104 fps (DLSS-G 4.0x, rendered 26)`).

## What's new in 2.0

- **Fully independent of PureScale.**
  - DLSS runtime: the mod looks for the newest `nvngx_dlss.dll` in the NVIDIA driver itself (`C:\ProgramData\NVIDIA\NGX\models\dlss`, kept up to date by the driver) and in the driver's DriverStore.
  - Only files with a valid NVIDIA Corporation digital signature are loaded (WinVerifyTrust + signer-name check).
  - You can point to your own file with `dlssDll=` in the config; it is also signature-checked.
- **Model and preset selection:**
  - CNN (DLSS 3): presets E, F.
  - Transformer (DLSS 4): J, K.
  - Transformer 2 (DLSS 4.5): L, M.
  - "Auto": DLSS picks the preset itself.
  - The preset DLSS actually uses is read from the NGX log and shown in the menu. You'll see it if the driver or NVIDIA App overrides the preset.
- **Reflex-style low latency.** The official Reflex SDK only works with D3D11/D3D12/Vulkan, while Minecraft draws through OpenGL. So the same mechanism is implemented here with GPU fences and timestamps:
  - "On": the game starts the next frame "just in time", right before the GPU frees up. The render queue stays empty and FPS is unchanged.
  - "Ultra": waits for the previous frame to finish completely. Latency is minimal, at some FPS cost.
  - Latency (input polled → frame fully rendered on the GPU) is measured every frame and shown in the menu and the overlay.
- **Custom settings screen (F6, or via Mod Menu).** It applies settings instantly, and the world behind it stays visible without blur.
- **On-screen overlay:** off, mini or full, in any corner.

## Controls

| Key | Action |
|---|---|
| **F6** | SP-DLSS menu |
| **F7** | DLSS on/off |
| **F8** | Mode: DLAA → Quality → Balanced → Performance → Ultra Performance |

## Settings (menu or `config/spdlss.properties`)

| Setting | Values | Default |
|---|---|---|
| DLSS | on / off | on |
| Mode (`quality`) | DLAA 100%, Ultra Quality 77%, Quality 67%, Balanced 58%, Performance 50%, Ultra Performance 33%, Custom (`customScale` 0.33–1) | Quality |
| Model (`model`) | AUTO, CNN, TRANSFORMER, TRANSFORMER2 | CNN |
| Preset (`preset`) | 0 = model default; 5=E 6=F 10=J 11=K 12=L 13=M | 0 |
| Sharpness | 0–100% (AMD RCAS after DLSS) | 20% |
| Reflex (`reflex`) | OFF, ON, ULTRA | ON |
| Overlay (`hud`, `hudCorner`) | OFF / COMPACT / FULL, in any corner | OFF |
| Without DLSS (`whenOff`) | NATIVE (full resolution) / FSR (RenderScale upscaler) | NATIVE |
| Jitter, Motion vectors | on / off | on |
| Shaders (`shaderTweaks`) | auto-adapt the shader pack to DLSS | on |
| `mipBias`, `mipBiasOffset` | on / off; extra offset | on; 0 |
| `dlssDll` | path to an NVIDIA-signed nvngx_dlss.dll | (empty = from the driver) |
| Frame Gen (`frameGen`, `fgFrames`) | off / 2x / 3x / 4x (`fgFrames` = generated frames per rendered frame, 1–5) | off |
| `fgUnlock` | load opendlssg so DLSS-G runs on RTX 20/30 | on |
| `fgStableHud` | HUD and hand are not warped by frame generation | on |
| `particleMotion` | motion vectors for particles | on |
| `opaqueDepthMotion` | motion vectors from depth without glass/water | on |
| `glassRefraction` | liquid-glass menu and overlay (refraction, frost, highlights) | on |
| `language` | AUTO, RU, EN | AUTO |
| `uiFont` | Inter font in the menu and overlay | on |

## How it works

1. `GameRenderer.renderWorld`: a sub-pixel jitter (Halton 2,3) is chosen and folded into the world projection, so Iris receives it automatically.
2. `WorldRenderer.render`: the camera matrices and position are captured.
3. Right before vanilla clears depth for the hand, depth (R32F) and camera motion vectors (RG16F) are reconstructed from the low-res depth.
4. `RenderScale.blitAndBlendToTexture`:
   - the color is copied into shared textures and the hand is patched in;
   - DLSS runs on a private D3D11 device via NGX;
   - data passes between GL and D3D through WGL_NV_DX_interop2 with no extra copies;
   - the result goes into the frame through RCAS.
5. Texture mip bias: while upscaling, every GL sampler gets LOD bias log2(render/output), e.g. −0.58 at 67%. Without it, distant leaves and grass are sampled from mip levels too blurry for the output resolution.
6. `RenderSystem.flipFrame`:
   - a GPU timestamp and a fence are placed before `SwapBuffers`;
   - after the swap and right before input is read, the low-latency pacer sleeps for exactly as long as needed, with a high-precision Windows timer.

## Limitations

- Motion vectors are camera-only, plus particles. Mobs, players and item entities have no vectors of their own, so DLSS handles them with its own rejection; with frame generation they can show small trails.
- Frame generation: the hand and HUD move at the rendered rate (they are not interpolated). Rain/snow, item pickup and elder guardian particles keep camera motion. Expect higher latency than without it, as with DLSS-G anywhere; Reflex is enabled automatically.
- Frame generation needs hardware-accelerated GPU scheduling (Windows setting) and a window mode the game draws into (windowed / borderless).
- Shader-pack effects that run before DLSS (TAA/FXAA, motion blur, sharpening, grain, aberration, the pack's own upscaler) blur the image. While DLSS is on, the mod switches them off itself ("Shaders" toggle, `shaderTweaks`). Iris gets the overrides in memory only, so the pack's option file stays as is; when DLSS is turned off, the pack reloads with your own settings. Tested on Complementary, Iteration T and Noble. On this GPU, ReVespera VXPT fails to compile even without the mod ("too many instructions").
- The Reflex mode is not NVIDIA Reflex: the Reflex Analyzer and the latency marker in NVIDIA App won't see it. It is the same algorithm, in OpenGL.
- NVIDIA RTX and Windows only.

## Building

1. Native DLL: `native\build.bat` (VS Build Tools + Windows SDK, `JAVA_HOME` = JDK 21). It copies `spdlss.dll` into `src/main/resources/natives/`. A prebuilt DLL is already committed.
   - Frame generation runtime (`src/main/resources/natives/fg/`): the six Streamline production DLLs come unmodified from the [Streamline SDK](https://github.com/NVIDIA-RTX/Streamline/releases) `bin/x64`; `odg_spdlss.dll` is built with `third_party/opendlssg/build.bat`.
2. Put the compile-only jars in `libs/` (see `libs/README.md`).
3. `gradle build` (Gradle 9, JDK 21). The jar ends up in `build/libs/`.

Minecraft 26.x builds live in `versions/<mc>/` (Java sources, `fabric.mod.json`, mixin configs). Assets, fonts and natives are shared with the main tree. Build each one with JDK 25: put the compile-only jars in `versions/<mc>/libs/` (see the README there), then run `gradle build` in that folder.

`tools/spbench` is the benchmark mod used for the measurements (FPS, latency, frame captures, PSNR/SSIM analyzer). It is a separate Gradle project.

## Requirements

Minecraft 1.21.11 or 26.1.2 / 26.2 / 26.3 (see the table above), Fabric Loader 0.16+ (0.20+ on 26.x), Fabric API, RenderScale, an NVIDIA RTX GPU with a recent driver, Windows x64. Iris is optional.

## Credits and disclosure

- The GL↔D3D11 interop approach comes from BST DLSS (MIT, `LICENSE-bst-dlss.txt`). The 2.0 native code was written from scratch.
- Most of the code and documentation in this project was generated with an AI assistant (Claude, Anthropic), then reviewed and tested in game.
- Frame generation uses [NVIDIA Streamline](https://github.com/NVIDIA-RTX/Streamline) (MIT). Its production binaries (`sl.*.dll`, `nvngx_dlssg.dll`) are redistributed unmodified, as the Streamline SDK intends, and are checked for NVIDIA's signature before loading. DLSS Super Resolution itself is still taken from the installed NVIDIA driver.
- [opendlssg](https://github.com/rodjunger/opendlssgenabler) by rodjunger (GPL-3.0) enables DLSS-G on RTX 20/30; its source, patch and build script are in `third_party/opendlssg`. Enabling frame generation on GPUs NVIDIA does not support is unofficial: use it at your own risk.
- The menu font is [Inter](https://rsms.me/inter/) by Rasmus Andersson (SIL Open Font License 1.1, `assets/spdlss/font/OFL.txt`).
- NVIDIA, DLSS, Reflex and Streamline are trademarks of NVIDIA Corporation. The project is not affiliated with NVIDIA.

License: the SP-DLSS source code is MIT (`LICENSE`). Release jars also contain `odg_spdlss.dll` (GPL-3.0), so a release jar as a whole is distributed under the GPL-3.0; see `src/main/resources/natives/fg/NOTICE.txt`.