# opendlssg for SP-DLSS (GPL-3.0)

`src/main/resources/natives/fg/odg_spdlss.dll` is [opendlssg / opendlssgenabler](https://github.com/rodjunger/opendlssgenabler)
by rodjunger, licensed under the GNU GPL v3 (`LICENSE` in this folder). It lets NVIDIA's DLSS Frame Generation run on
RTX 20/30 GPUs. SP-DLSS loads it only when frame generation is on and `fgUnlock=true`.

This folder is the complete corresponding source of that binary, together with the upstream checkout:

| File | What it is |
|---|---|
| upstream commit | `fc35813ae507f58a0a685110cc553a64cad7a79d` of https://github.com/rodjunger/opendlssgenabler (with its submodules) |
| `msvc.patch` | the only change to upstream: `_ReturnAddress()` instead of `__builtin_return_address` under MSVC |
| `embed.cpp` | entry point: `DllMain` pins the module, exported `OdgInitialize()` starts the engine (no proxy exports) |
| `build.bat` | MSVC build of the engine, libhat, MinHook and LZ4 into `odg_spdlss.dll` |

The `opendlssg.ini` shipped next to it is upstream's configuration with `MultiFrame=1`.

Because `odg_spdlss.dll` is GPL-3.0 and is loaded into the same process, release jars that contain it are distributed
under the GPL-3.0 as a whole. The SP-DLSS source code itself stays MIT (which is GPL-compatible).
