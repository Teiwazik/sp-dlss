# SP-DLSS 2.0 — DLSS for Minecraft 1.21.11 + Iris shaders

A Fabric mod built on top of **RenderScale**. RenderScale renders the world (including Iris/Complementary shaders) at a reduced resolution. SP-DLSS replaces its upscaler with **NVIDIA DLSS Super Resolution** and adds a low-latency mode in the spirit of NVIDIA Reflex.

PureScale is not needed and is incompatible (`breaks` in `fabric.mod.json`): the mod has its own native bridge, its own DLSS runtime search and its own UI.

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

- Motion vectors are camera-only. Mobs and particles have no vectors of their own, so DLSS handles them with its own rejection.
- Shader-pack effects that run before DLSS (TAA/FXAA, motion blur, sharpening, grain, aberration, the pack's own upscaler) blur the image. While DLSS is on, the mod switches them off itself ("Shaders" toggle, `shaderTweaks`). Iris gets the overrides in memory only, so the pack's option file stays as is; when DLSS is turned off, the pack reloads with your own settings. Tested on Complementary, Iteration T and Noble. On this GPU, ReVespera VXPT fails to compile even without the mod ("too many instructions").
- The Reflex mode is not NVIDIA Reflex: the Reflex Analyzer and the latency marker in NVIDIA App won't see it. It is the same algorithm, in OpenGL.
- NVIDIA RTX and Windows only.

## Building

1. Native DLL: `native\build.bat` (VS Build Tools + Windows SDK, `JAVA_HOME` = JDK 21). It copies `spdlss.dll` into `src/main/resources/natives/`. A prebuilt DLL is already committed.
2. Put the compile-only jars in `libs/` (see `libs/README.md`).
3. `gradle build` (Gradle 9, JDK 21). The jar ends up in `build/libs/`.

`tools/spbench` is the benchmark mod used for the measurements (FPS, latency, frame captures, PSNR/SSIM analyzer). It is a separate Gradle project.

## Requirements

Minecraft 1.21.11, Fabric Loader 0.16+, Fabric API, RenderScale 1.4.0-alpha.4+, an NVIDIA RTX GPU with a recent driver, Windows x64. Iris is optional.

## Credits and disclosure

- The GL↔D3D11 interop approach comes from BST DLSS (MIT, `LICENSE-bst-dlss.txt`). The 2.0 native code was written from scratch.
- Most of the code and documentation in this project was generated with an AI assistant (Claude, Anthropic), then reviewed and tested in game.
- NVIDIA, DLSS and Reflex are trademarks of NVIDIA Corporation. The project is not affiliated with NVIDIA and does not redistribute NVIDIA software.

License: MIT (`LICENSE`).