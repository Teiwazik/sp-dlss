// SP-DLSS embedding of opendlssg (GPL-3.0, https://github.com/rodjunger/opendlssgenabler).
// Same engine as the proxy DLLs, but without the export-forwarding proxy: SP-DLSS loads this
// DLL by full path and calls OdgInitialize() synchronously, before Streamline initialises, so
// the NVAPI architecture hook is in place when Streamline reads the GPU architecture.
#include "app/runtime.h"

#include <windows.h>

static HMODULE g_self = nullptr;

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID) {
    if (reason != DLL_PROCESS_ATTACH) return TRUE;
    g_self = instance;
    DisableThreadLibraryCalls(instance);
    HMODULE pinned = nullptr;
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
                       reinterpret_cast<LPCWSTR>(&DllMain), &pinned);
    return TRUE;
}

// Not under the loader lock: installs the hooks and starts the engine's worker thread.
extern "C" __declspec(dllexport) int OdgInitialize() {
    odg::app::Initialize(g_self);
    return 1;
}
