# Native files in the SP-DLSS jars and where they come from

Every release jar is built by GitHub Actions from this repository ([`.github/workflows/build.yml`](.github/workflows/build.yml)).
The workflow log shows each step and ends with `SHA256SUMS.txt` of every jar and native file. The jars uploaded
to Modrinth are that workflow's artifacts.

| File in the jar | Origin | How the build gets it |
|---|---|---|
| `natives/spdlss.dll` | **This repository**, [`native/`](native) (`spdlss.cpp`, `fg.cpp`, MIT) | Compiled in CI with MSVC (`native/build.bat`) |
| `natives/fg/odg_spdlss.dll` | [rodjunger/opendlssgenabler](https://github.com/rodjunger/opendlssgenabler) commit `fc35813ae507f58a0a685110cc553a64cad7a79d` (GPL-3.0) + [`third_party/opendlssg`](third_party/opendlssg) | Cloned at that commit and compiled in CI (`third_party/opendlssg/build.bat`) |
| `natives/fg/sl.interposer.dll`, `sl.common.dll`, `sl.dlss_g.dll`, `sl.reflex.dll`, `sl.pcl.dll` | [NVIDIA Streamline SDK **v2.14.16**](https://github.com/NVIDIA-RTX/Streamline/releases/tag/v2.14.16), `streamline-sdk-v2.14.16.zip`, `bin/x64/` (MIT, NVIDIA-signed) | Committed unchanged; CI downloads NVIDIA's release and fails if any SHA-256 differs |
| `natives/fg/nvngx_dlssg.dll` (DLSS Frame Generation 310.9.16) | Same Streamline SDK v2.14.16 release, `bin/x64/` (NVIDIA RTX SDK license, NVIDIA-signed) | Same check as above |

SHA-256 of the committed NVIDIA files:

```
8d59d49b36410dd6b62fef2503a5871d347415bd85d943fa0848563a95dd50c7  nvngx_dlssg.dll
38eea3b4209afc455636ea372b5933d65fcc13becec6c84d101dcfc4d8648f75  sl.common.dll
3ed9538df724993bea8a050195a6a78b9c8c8a566d5b05ade477aab3c390e90f  sl.dlss_g.dll
b1d7395aebd7b9722841d64dcf7433680020b6a8e421f851c16d5ba0c2182edf  sl.interposer.dll
5698c38e722318681f215c9fe68e45b9bedd51378acc699d8eee26e961e57770  sl.pcl.dll
443577e869352436ff7ec8f4d9c90418d3e95368436ce219261e0f4f07a38122  sl.reflex.dll
```

## Not shipped

- **DLSS Super Resolution** (`nvngx_dlss.dll`) is not in the jar. The mod loads the copy the NVIDIA driver keeps in
  `C:\ProgramData\NVIDIA\NGX\models\dlss` (or the driver store) and only after checking its NVIDIA digital signature.
- **DLSS 5** (`nvngx_dlssnr.dll`) is not in the jar and is never downloaded by the mod. A user who wants the
  experimental DLSS 5 option places their own copy into `.minecraft/spdlss/`; without it the option does nothing.
