// ============================================================================
// SP-DLSS frame generation (DLSS-G through NVIDIA Streamline, D3D12).
//
// Minecraft renders with OpenGL, but DLSS-G only works on a D3D12/Vulkan swap chain. While frame generation is on:
//  * a child window covers the game window's client area; a Streamline-proxied D3D12 flip-model swap chain presents
//    into it (the GL window itself stops swapping, the child window passes all mouse input to its parent);
//  * four shared D3D12 textures are imported into GL (GL_EXT_memory_object_win32): final color (with HUD), HUD-less
//    color, depth and motion vectors. GL copies into them (vertically flipped, D3D is top-down);
//  * one shared D3D12 fence is imported as a GL semaphore (GL_EXT_semaphore_win32) and orders GL writes against the
//    D3D12 queue in both directions;
//  * per frame: Reflex sleep + PCL markers, common constants, resource tags, copy final color into the back buffer,
//    Present. Streamline's DLSS-G plugin inserts the generated frames.
//  * RTX 30 (Ampere): DLSS-G is NVIDIA-locked to RTX 40+. If odg_spdlss.dll (opendlssgenabler, GPL-3.0, built from
//    source, https://github.com/rodjunger/opendlssgenabler) is present it is initialised before Streamline; it
//    patches NVIDIA's own runtime in memory so it runs on Ampere.
// ============================================================================

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <d3d12.h>
#include <dxgi1_6.h>
#include <gl/GL.h>
#include <jni.h>
#include <stdio.h>
#include <string>

#include "sl/sl.h"
#include "sl/sl_consts.h"
#include "sl/sl_dlss_g.h"
#include "sl/sl_reflex.h"
#include "sl/sl_pcl.h"

#pragma comment(lib, "user32.lib")

bool SpdlssSignedByNvidia(const wchar_t* path);   // spdlss.cpp

// ---------------------------------------------------------------- GL_EXT_memory_object / semaphore
typedef unsigned long long GLuint64x;
#define GL_DEDICATED_MEMORY_OBJECT_EXT   0x9581
#define GL_HANDLE_TYPE_D3D12_RESOURCE_EXT 0x958A
#define GL_HANDLE_TYPE_D3D12_FENCE_EXT   0x9594
#define GL_D3D12_FENCE_VALUE_EXT         0x9595
#define GL_LAYOUT_GENERAL_EXT            0x958D
#define GL_RGBA8_ 0x8058
#define GL_R32F_  0x822E
#define GL_RG16F_ 0x822F
#define GL_R8_    0x8229
#define FG_TEX    5

typedef void (APIENTRY *PFN_glCreateMemoryObjectsEXT)(GLsizei, GLuint*);
typedef void (APIENTRY *PFN_glDeleteMemoryObjectsEXT)(GLsizei, const GLuint*);
typedef void (APIENTRY *PFN_glMemoryObjectParameterivEXT)(GLuint, GLenum, const GLint*);
typedef void (APIENTRY *PFN_glImportMemoryWin32HandleEXT)(GLuint, GLuint64x, GLenum, void*);
typedef void (APIENTRY *PFN_glTexStorageMem2DEXT)(GLenum, GLsizei, GLenum, GLsizei, GLsizei, GLuint, GLuint64x);
typedef void (APIENTRY *PFN_glGenSemaphoresEXT)(GLsizei, GLuint*);
typedef void (APIENTRY *PFN_glDeleteSemaphoresEXT)(GLsizei, const GLuint*);
typedef void (APIENTRY *PFN_glImportSemaphoreWin32HandleEXT)(GLuint, GLenum, void*);
typedef void (APIENTRY *PFN_glSemaphoreParameterui64vEXT)(GLuint, GLenum, const GLuint64x*);
typedef void (APIENTRY *PFN_glSignalSemaphoreEXT)(GLuint, GLuint, const GLuint*, GLuint, const GLuint*, const GLenum*);
typedef void (APIENTRY *PFN_glWaitSemaphoreEXT)(GLuint, GLuint, const GLuint*, GLuint, const GLuint*, const GLenum*);

static PFN_glCreateMemoryObjectsEXT        glCreateMemoryObjectsEXT_;
static PFN_glDeleteMemoryObjectsEXT        glDeleteMemoryObjectsEXT_;
static PFN_glMemoryObjectParameterivEXT    glMemoryObjectParameterivEXT_;
static PFN_glImportMemoryWin32HandleEXT    glImportMemoryWin32HandleEXT_;
static PFN_glTexStorageMem2DEXT            glTexStorageMem2DEXT_;
static PFN_glGenSemaphoresEXT              glGenSemaphoresEXT_;
static PFN_glDeleteSemaphoresEXT           glDeleteSemaphoresEXT_;
static PFN_glImportSemaphoreWin32HandleEXT glImportSemaphoreWin32HandleEXT_;
static PFN_glSemaphoreParameterui64vEXT    glSemaphoreParameterui64vEXT_;
static PFN_glSignalSemaphoreEXT            glSignalSemaphoreEXT_;
static PFN_glWaitSemaphoreEXT              glWaitSemaphoreEXT_;

static bool LoadGlInterop() {
    if (glWaitSemaphoreEXT_) return true;
#define GLP(n) n##_ = (PFN_##n)wglGetProcAddress(#n)
    GLP(glCreateMemoryObjectsEXT); GLP(glDeleteMemoryObjectsEXT); GLP(glMemoryObjectParameterivEXT);
    GLP(glImportMemoryWin32HandleEXT); GLP(glTexStorageMem2DEXT); GLP(glGenSemaphoresEXT); GLP(glDeleteSemaphoresEXT);
    GLP(glImportSemaphoreWin32HandleEXT); GLP(glSemaphoreParameterui64vEXT); GLP(glSignalSemaphoreEXT); GLP(glWaitSemaphoreEXT);
#undef GLP
    return glCreateMemoryObjectsEXT_ && glDeleteMemoryObjectsEXT_ && glMemoryObjectParameterivEXT_ && glImportMemoryWin32HandleEXT_ &&
           glTexStorageMem2DEXT_ && glGenSemaphoresEXT_ && glDeleteSemaphoresEXT_ && glImportSemaphoreWin32HandleEXT_ &&
           glSemaphoreParameterui64vEXT_ && glSignalSemaphoreEXT_ && glWaitSemaphoreEXT_;
}

// ---------------------------------------------------------------- Streamline entry points (loaded dynamically)
static HMODULE g_sl, g_odg;
static PFun_slInit*              p_slInit;
static PFun_slShutdown*          p_slShutdown;
static PFun_slIsFeatureSupported* p_slIsFeatureSupported;
static PFun_slSetTagForFrame*    p_slSetTagForFrame;
static PFun_slSetConstants*      p_slSetConstants;
static PFun_slGetFeatureFunction* p_slGetFeatureFunction;
static PFun_slGetNewFrameToken*  p_slGetNewFrameToken;
static PFun_slSetD3DDevice*      p_slSetD3DDevice;
static PFun_slGetNativeInterface* p_slGetNativeInterface;
static PFun_slFreeResources*     p_slFreeResources;
static PFun_slDLSSGSetOptions*   p_dlssgSet;
static PFun_slDLSSGGetState*     p_dlssgGet;
static PFun_slReflexSetOptions*  p_reflexSet;
static PFun_slReflexSleep*       p_reflexSleep;
static PFun_slPCLSetMarker*      p_marker;
typedef HRESULT (WINAPI *PFN_CreateDXGIFactory2_)(UINT, REFIID, void**);
static PFN_D3D12_CREATE_DEVICE   p_D3D12CreateDevice;
static PFN_CreateDXGIFactory2_   p_CreateDXGIFactory2;

// ---------------------------------------------------------------- state
static bool                 g_fgInit, g_fgOk, g_odgActive;
static char                 g_fgDiag[1024] = "frame generation not initialised";
static char                 g_slLog[8192];
static CRITICAL_SECTION     g_fgLock;
static ID3D12Device*        g_dev;
static ID3D12CommandQueue*  g_queue;
static ID3D12CommandAllocator* g_alloc[3];
static UINT64               g_allocFence[3];
static ID3D12GraphicsCommandList* g_cl;
static ID3D12Fence*         g_fence;
static HANDLE               g_fenceShared, g_fenceEvent;
static UINT64               g_fenceVal;
static IDXGIFactory2*       g_factory;

// presenter
static HWND                 g_child, g_parent;
static IDXGISwapChain3*     g_sc;
static ID3D12Resource*      g_bb[3];
static UINT                 g_bbCount;
static UINT                 g_w, g_h, g_rw, g_rh;
static ID3D12Resource*      g_res[5];      // final, hudless, depth, mvec, UI alpha
static HANDLE               g_resShared[5];
static GLuint               g_mem[5], g_tex[5], g_sem;
static bool                 g_tearing;
static sl::FrameToken*      g_token;
static uint32_t             g_frameIndex;
static bool                 g_haveToken;
static sl::DLSSGOptions     g_opts;
static int                  g_lastMode = -1, g_lastFrames = -1;
static uint32_t             g_presented, g_status, g_maxGen;
static uint64_t             g_sumPresented, g_sumFrames, g_focusFrames;
static int                  g_reflexMode = -1;

static const sl::ViewportHandle kViewport{0};

static void SlLog(sl::LogType type, const char* msg) {
    if (!msg) return;
    if (type == sl::LogType::eInfo && !strstr(msg, "DLSS-G disabled") && !strstr(msg, "focus") &&
        !strstr(msg, "turned off")) return;
    EnterCriticalSection(&g_fgLock);
    size_t len = strlen(g_slLog), add = strlen(msg);
    if (len + add + 2 < sizeof(g_slLog)) { memcpy(g_slLog + len, msg, add); g_slLog[len + add] = 0; }
    LeaveCriticalSection(&g_fgLock);
}

template <class T> static void SafeRelease(T*& p) { if (p) { p->Release(); p = nullptr; } }

// ---------------------------------------------------------------- focus
// DLSS-G turns itself off ("window not focused") unless the swap chain's window is the foreground window. Ours is a
// child of the game window, which is the one Windows reports as foreground. Streamline's modules get a
// GetForegroundWindow that answers with the child while the game window has focus (import table patch, only in
// the Streamline DLLs this mod loaded).
static HWND WINAPI FgGetForegroundWindow() {
    HWND f = GetForegroundWindow();
    return (f && f == g_parent && g_child) ? g_child : f;
}

static void PatchImport(HMODULE mod, const char* dll, const char* fn, void* repl) {
    if (!mod) return;
    auto base = (BYTE*)mod;
    auto dos = (IMAGE_DOS_HEADER*)base;
    auto nt = (IMAGE_NT_HEADERS*)(base + dos->e_lfanew);
    auto& dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    if (!dir.VirtualAddress) return;
    for (auto imp = (IMAGE_IMPORT_DESCRIPTOR*)(base + dir.VirtualAddress); imp->Name; imp++) {
        if (_stricmp((const char*)(base + imp->Name), dll) != 0 || !imp->OriginalFirstThunk) continue;
        auto names = (IMAGE_THUNK_DATA*)(base + imp->OriginalFirstThunk);
        auto addrs = (IMAGE_THUNK_DATA*)(base + imp->FirstThunk);
        for (; names->u1.AddressOfData; names++, addrs++) {
            if (IMAGE_SNAP_BY_ORDINAL(names->u1.Ordinal)) continue;
            auto ibn = (IMAGE_IMPORT_BY_NAME*)(base + names->u1.AddressOfData);
            if (strcmp((const char*)ibn->Name, fn) != 0) continue;
            DWORD old;
            if (VirtualProtect(&addrs->u1.Function, sizeof(void*), PAGE_READWRITE, &old)) {
                addrs->u1.Function = (ULONG_PTR)repl;
                VirtualProtect(&addrs->u1.Function, sizeof(void*), old, &old);
            }
        }
    }
}

static void PatchFocus() {
    const wchar_t* mods[] = { L"sl.interposer.dll", L"sl.common.dll", L"sl.dlss_g.dll", L"sl.reflex.dll", L"sl.pcl.dll" };
    for (auto m : mods) PatchImport(GetModuleHandleW(m), "user32.dll", "GetForegroundWindow", (void*)FgGetForegroundWindow);
}

static std::wstring JStrW(JNIEnv* env, jstring s) {
    if (!s) return L"";
    const jchar* c = env->GetStringChars(s, nullptr);
    std::wstring w((const wchar_t*)c, env->GetStringLength(s));
    env->ReleaseStringChars(s, c);
    return w;
}

static void WaitFence(UINT64 v) {
    if (!g_fence || g_fence->GetCompletedValue() >= v) return;
    g_fence->SetEventOnCompletion(v, g_fenceEvent);
    WaitForSingleObject(g_fenceEvent, 2000);
}

// ---------------------------------------------------------------- init
static int FgInitCore(const std::wstring& binDir, const std::wstring& odgPath) {
    g_fgInit = true;
    InitializeCriticalSection(&g_fgLock);

    // 1. opendlssg (RTX 30 only; it leaves other GPUs alone). Must hook NVAPI before Streamline reads the GPU arch.
    if (!odgPath.empty() && GetFileAttributesW(odgPath.c_str()) != INVALID_FILE_ATTRIBUTES) {
        g_odg = LoadLibraryExW(odgPath.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
        auto init = g_odg ? (int (*)())GetProcAddress(g_odg, "OdgInitialize") : nullptr;
        if (init) { init(); g_odgActive = true; }
    }

    // 2. Streamline interposer: NVIDIA-signed only
    std::wstring interposer = binDir + L"\\sl.interposer.dll";
    if (!SpdlssSignedByNvidia(interposer.c_str())) { snprintf(g_fgDiag, sizeof(g_fgDiag), "sl.interposer.dll missing or not NVIDIA-signed"); return -1; }
    SetDllDirectoryW(binDir.c_str());
    g_sl = LoadLibraryExW(interposer.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    SetDllDirectoryW(nullptr);
    if (!g_sl) { snprintf(g_fgDiag, sizeof(g_fgDiag), "cannot load sl.interposer.dll (%lu)", GetLastError()); return -2; }
#define SLP(n) p_##n = (PFun_##n*)GetProcAddress(g_sl, #n)
    SLP(slInit); SLP(slShutdown); SLP(slIsFeatureSupported); SLP(slSetTagForFrame); SLP(slSetConstants);
    SLP(slGetFeatureFunction); SLP(slGetNewFrameToken); SLP(slSetD3DDevice); SLP(slGetNativeInterface); SLP(slFreeResources);
#undef SLP
    p_D3D12CreateDevice = (PFN_D3D12_CREATE_DEVICE)GetProcAddress(g_sl, "D3D12CreateDevice");
    p_CreateDXGIFactory2 = (PFN_CreateDXGIFactory2_)GetProcAddress(g_sl, "CreateDXGIFactory2");
    if (!p_slInit || !p_slSetTagForFrame || !p_slSetConstants || !p_slGetFeatureFunction || !p_slGetNewFrameToken ||
        !p_slSetD3DDevice || !p_D3D12CreateDevice || !p_CreateDXGIFactory2) {
        snprintf(g_fgDiag, sizeof(g_fgDiag), "Streamline entry points missing"); return -3;
    }

    static std::wstring s_bin; s_bin = binDir;
    static const wchar_t* paths[1]; paths[0] = s_bin.c_str();
    static sl::Feature features[] = { sl::kFeatureDLSS_G, sl::kFeatureReflex, sl::kFeaturePCL };
    sl::Preferences pref{};
    pref.showConsole = false;
    pref.logLevel = sl::LogLevel::eDefault;
    pref.pathsToPlugins = paths;
    pref.numPathsToPlugins = 1;
    pref.pathToLogsAndData = nullptr;
    pref.logMessageCallback = SlLog;
    // no OTA downloads at runtime; DXGI proxies keep Streamline away from the D3D11 (DLSS-SR) device's DXGI objects
    pref.flags = sl::PreferenceFlags::eDisableCLStateTracking | sl::PreferenceFlags::eUseDXGIFactoryProxy |
                 sl::PreferenceFlags::eUseFrameBasedResourceTagging;
    pref.featuresToLoad = features;
    pref.numFeaturesToLoad = 3;
    pref.engine = sl::EngineType::eCustom;
    pref.engineVersion = "minecraft-1.21.11";
    pref.projectId = "9c3f6e2a-41d7-4b8e-a5f0-7d2c1b6e8a43";
    pref.renderAPI = sl::RenderAPI::eD3D12;
    sl::Result r = p_slInit(pref, sl::kSDKVersion);
    if (r != sl::Result::eOk) { snprintf(g_fgDiag, sizeof(g_fgDiag), "slInit failed (%d) %s", (int)r, g_slLog); return -4; }

    // 3. D3D12 device on the NVIDIA adapter, through the interposer
    if (FAILED(p_CreateDXGIFactory2(0, __uuidof(IDXGIFactory2), (void**)&g_factory))) { strcpy_s(g_fgDiag, "CreateDXGIFactory2 failed"); return -5; }
    IDXGIAdapter1* nv = nullptr; IDXGIAdapter1* a = nullptr;
    DXGI_ADAPTER_DESC1 nd{};
    for (UINT i = 0; g_factory->EnumAdapters1(i, &a) != DXGI_ERROR_NOT_FOUND; i++) {
        DXGI_ADAPTER_DESC1 d; a->GetDesc1(&d);
        if (d.VendorId == 0x10DE && !nv) { nv = a; nd = d; } else a->Release();
    }
    if (!nv) { strcpy_s(g_fgDiag, "no NVIDIA adapter"); return -6; }
    sl::AdapterInfo ai{};
    ai.deviceLUID = (uint8_t*)&nd.AdapterLuid;
    ai.deviceLUIDSizeInBytes = sizeof(LUID);
    r = p_slIsFeatureSupported(sl::kFeatureDLSS_G, ai);
    if (r != sl::Result::eOk) {
        nv->Release();
        snprintf(g_fgDiag, sizeof(g_fgDiag), "DLSS-G not supported (%d)%s%s", (int)r,
                 g_odgActive ? "" : " - RTX 30 needs odg_spdlss.dll", g_slLog[0] ? " | " : "");
        strncat_s(g_fgDiag, g_slLog, _TRUNCATE);
        return 0;
    }
    HRESULT hr = p_D3D12CreateDevice(nv, D3D_FEATURE_LEVEL_12_0, __uuidof(ID3D12Device), (void**)&g_dev);
    nv->Release();
    if (FAILED(hr)) { snprintf(g_fgDiag, sizeof(g_fgDiag), "D3D12CreateDevice failed 0x%08X", (unsigned)hr); return -7; }
    p_slSetD3DDevice(g_dev);

    D3D12_COMMAND_QUEUE_DESC qd{}; qd.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    if (FAILED(g_dev->CreateCommandQueue(&qd, __uuidof(ID3D12CommandQueue), (void**)&g_queue))) { strcpy_s(g_fgDiag, "CreateCommandQueue failed"); return -8; }
    for (int i = 0; i < 3; i++)
        if (FAILED(g_dev->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, __uuidof(ID3D12CommandAllocator), (void**)&g_alloc[i]))) { strcpy_s(g_fgDiag, "CreateCommandAllocator failed"); return -8; }
    if (FAILED(g_dev->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, g_alloc[0], nullptr, __uuidof(ID3D12GraphicsCommandList), (void**)&g_cl))) { strcpy_s(g_fgDiag, "CreateCommandList failed"); return -8; }
    g_cl->Close();
    if (FAILED(g_dev->CreateFence(0, D3D12_FENCE_FLAG_SHARED, __uuidof(ID3D12Fence), (void**)&g_fence)) ||
        FAILED(g_dev->CreateSharedHandle(g_fence, nullptr, GENERIC_ALL, nullptr, &g_fenceShared))) { strcpy_s(g_fgDiag, "shared fence failed"); return -9; }
    g_fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);

    p_slGetFeatureFunction(sl::kFeatureDLSS_G, "slDLSSGSetOptions", (void*&)p_dlssgSet);
    p_slGetFeatureFunction(sl::kFeatureDLSS_G, "slDLSSGGetState", (void*&)p_dlssgGet);
    p_slGetFeatureFunction(sl::kFeatureReflex, "slReflexSetOptions", (void*&)p_reflexSet);
    p_slGetFeatureFunction(sl::kFeatureReflex, "slReflexSleep", (void*&)p_reflexSleep);
    p_slGetFeatureFunction(sl::kFeaturePCL, "slPCLSetMarker", (void*&)p_marker);
    if (!p_dlssgSet || !p_dlssgGet || !p_reflexSet || !p_reflexSleep || !p_marker) { strcpy_s(g_fgDiag, "DLSS-G/Reflex functions missing"); return -10; }

    BOOL tear = FALSE;
    IDXGIFactory5* f5 = nullptr;
    if (SUCCEEDED(g_factory->QueryInterface(__uuidof(IDXGIFactory5), (void**)&f5))) {
        f5->CheckFeatureSupport(DXGI_FEATURE_PRESENT_ALLOW_TEARING, &tear, sizeof(tear));
        f5->Release();
    }
    g_tearing = tear != FALSE;

    char gpu[256] = {};
    WideCharToMultiByte(CP_UTF8, 0, nd.Description, -1, gpu, sizeof(gpu) - 1, nullptr, nullptr);
    snprintf(g_fgDiag, sizeof(g_fgDiag), "DLSS-G ready on %s%s", gpu, g_odgActive ? " (opendlssg)" : "");
    g_fgOk = true;
    return 1;
}

// ---------------------------------------------------------------- presenter
static LRESULT CALLBACK ChildProc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (m == WM_NCHITTEST) return HTTRANSPARENT;   // all mouse input goes to the game window
    if (m == WM_ERASEBKGND) return 1;
    return DefWindowProcW(h, m, w, l);
}

// The child window lives on a thread of its own that does nothing but pump messages. A child window of another
// thread's window shares that thread's input queue; if the render thread owned it, any synchronous message from the
// game window's thread (SetFocus on a click, DestroyWindow on exit) would deadlock with mods that run GLFW on a
// separate thread (Ixeris) while the render thread waits for that thread.
#define WM_FG_CREATE  (WM_APP + 1)
#define WM_FG_DESTROY (WM_APP + 2)
struct ChildReq { HWND parent; int w, h; HWND result; };
static DWORD  g_winTid;
static HANDLE g_winThread, g_winEvent;

static DWORD WINAPI WindowThread(LPVOID) {
    MSG m;
    PeekMessageW(&m, nullptr, WM_USER, WM_USER, PM_NOREMOVE);   // create the queue
    SetEvent(g_winEvent);
    while (GetMessageW(&m, nullptr, 0, 0) > 0) {
        if (!m.hwnd && m.message == WM_FG_CREATE) {
            auto* r = (ChildReq*)m.lParam;
            r->result = CreateWindowExW(WS_EX_NOPARENTNOTIFY, L"SPDLSS_FG", L"", WS_CHILD | WS_VISIBLE | WS_DISABLED | WS_CLIPSIBLINGS,
                                        0, 0, r->w, r->h, r->parent, nullptr, GetModuleHandleW(nullptr), nullptr);
            SetEvent(g_winEvent);
            continue;
        }
        if (!m.hwnd && m.message == WM_FG_DESTROY) {
            if (m.lParam) DestroyWindow((HWND)m.lParam);
            SetEvent(g_winEvent);
            continue;
        }
        TranslateMessage(&m);
        DispatchMessageW(&m);
    }
    return 0;
}

static bool StartWindowThread() {
    if (g_winThread) return true;
    g_winEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    g_winThread = CreateThread(nullptr, 0, WindowThread, nullptr, 0, &g_winTid);
    if (!g_winThread) return false;
    WaitForSingleObject(g_winEvent, 2000);
    return true;
}

static HWND CreateChildWindow(HWND parent, int w, int h) {
    if (!StartWindowThread()) return nullptr;
    ChildReq r{ parent, w, h, nullptr };
    if (!PostThreadMessageW(g_winTid, WM_FG_CREATE, 0, (LPARAM)&r)) return nullptr;
    WaitForSingleObject(g_winEvent, 5000);
    return r.result;
}

static void DestroyChildWindow(HWND h) {
    if (!h || !g_winThread) return;
    if (PostThreadMessageW(g_winTid, WM_FG_DESTROY, 0, (LPARAM)h)) WaitForSingleObject(g_winEvent, 5000);
}

static void ReleasePresenter() {
    bool gl = wglGetCurrentContext() != nullptr;
    if (g_queue && g_fence) { g_fenceVal++; g_queue->Signal(g_fence, g_fenceVal); WaitFence(g_fenceVal); }
    if (g_sc && p_dlssgSet) { sl::DLSSGOptions o{}; o.mode = sl::DLSSGMode::eOff; p_dlssgSet(kViewport, o); }
    if (p_slSetTagForFrame && g_haveToken) {
        sl::ResourceTag tags[] = {
            sl::ResourceTag(nullptr, sl::kBufferTypeDepth, sl::ResourceLifecycle::eValidUntilPresent),
            sl::ResourceTag(nullptr, sl::kBufferTypeMotionVectors, sl::ResourceLifecycle::eValidUntilPresent),
            sl::ResourceTag(nullptr, sl::kBufferTypeHUDLessColor, sl::ResourceLifecycle::eValidUntilPresent) };
        p_slSetTagForFrame(*g_token, kViewport, tags, 3, nullptr);
    }
    if (gl) {
        if (g_tex[0]) glDeleteTextures(FG_TEX, g_tex);
        if (g_mem[0] && glDeleteMemoryObjectsEXT_) glDeleteMemoryObjectsEXT_(FG_TEX, g_mem);
        if (g_sem && glDeleteSemaphoresEXT_) glDeleteSemaphoresEXT_(1, &g_sem);
    }
    memset(g_tex, 0, sizeof(g_tex)); memset(g_mem, 0, sizeof(g_mem)); g_sem = 0;
    for (int i = 0; i < FG_TEX; i++) {
        SafeRelease(g_res[i]);
        if (g_resShared[i]) { CloseHandle(g_resShared[i]); g_resShared[i] = nullptr; }
    }
    for (int i = 0; i < 3; i++) SafeRelease(g_bb[i]);
    SafeRelease(g_sc);
    if (g_child) { HWND c = g_child; g_child = nullptr; DestroyChildWindow(c); }
    if (p_slFreeResources && g_dev) p_slFreeResources(sl::kFeatureDLSS_G, kViewport);
    g_lastMode = -1; g_lastFrames = -1;
    g_w = g_h = 0;
}

static ID3D12Resource* SharedTex(UINT w, UINT h, DXGI_FORMAT f, HANDLE* shared, UINT64* size) {
    D3D12_HEAP_PROPERTIES hp{}; hp.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC d{};
    d.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    d.Width = w; d.Height = h; d.DepthOrArraySize = 1; d.MipLevels = 1; d.Format = f;
    d.SampleDesc.Count = 1; d.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN;
    d.Flags = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET | D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS;
    ID3D12Resource* r = nullptr;
    if (FAILED(g_dev->CreateCommittedResource(&hp, D3D12_HEAP_FLAG_SHARED, &d, D3D12_RESOURCE_STATE_COMMON, nullptr,
                                              __uuidof(ID3D12Resource), (void**)&r))) return nullptr;
    if (FAILED(g_dev->CreateSharedHandle(r, nullptr, GENERIC_ALL, nullptr, shared))) { r->Release(); return nullptr; }
    *size = g_dev->GetResourceAllocationInfo(0, 1, &d).SizeInBytes;
    return r;
}

static bool CreatePresenter(HWND parent, UINT w, UINT h, UINT rw, UINT rh) {
    ReleasePresenter();
    if (!LoadGlInterop()) { strcpy_s(g_fgDiag, "GL_EXT_memory_object_win32 / GL_EXT_semaphore_win32 unavailable"); return false; }

    static bool registered;
    HINSTANCE inst = GetModuleHandleW(nullptr);
    if (!registered) {
        WNDCLASSW wc{}; wc.lpfnWndProc = ChildProc; wc.hInstance = inst; wc.lpszClassName = L"SPDLSS_FG";
        wc.hCursor = nullptr;
        RegisterClassW(&wc);
        registered = true;
    }
    g_parent = parent;
    g_child = CreateChildWindow(parent, (int)w, (int)h);
    if (!g_child) { snprintf(g_fgDiag, sizeof(g_fgDiag), "child window failed (%lu)", GetLastError()); return false; }

    DXGI_SWAP_CHAIN_DESC1 sd{};
    sd.Width = w; sd.Height = h; sd.Format = DXGI_FORMAT_R8G8B8A8_UNORM; sd.SampleDesc.Count = 1;
    sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT; sd.BufferCount = 3;
    sd.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD; sd.Scaling = DXGI_SCALING_NONE; sd.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
    sd.Flags = g_tearing ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0;
    IDXGISwapChain1* sc1 = nullptr;
    HRESULT hr = g_factory->CreateSwapChainForHwnd(g_queue, g_child, &sd, nullptr, nullptr, &sc1);
    if (FAILED(hr)) { snprintf(g_fgDiag, sizeof(g_fgDiag), "CreateSwapChainForHwnd failed 0x%08X", (unsigned)hr); ReleasePresenter(); return false; }
    g_factory->MakeWindowAssociation(g_child, DXGI_MWA_NO_ALT_ENTER | DXGI_MWA_NO_WINDOW_CHANGES);
    PatchFocus();
    hr = sc1->QueryInterface(__uuidof(IDXGISwapChain3), (void**)&g_sc);
    sc1->Release();
    if (FAILED(hr)) { strcpy_s(g_fgDiag, "IDXGISwapChain3 unavailable"); ReleasePresenter(); return false; }
    g_bbCount = 3;
    for (UINT i = 0; i < g_bbCount; i++) g_sc->GetBuffer(i, __uuidof(ID3D12Resource), (void**)&g_bb[i]);

    const DXGI_FORMAT fmt[FG_TEX] = { DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_FORMAT_R32_FLOAT, DXGI_FORMAT_R16G16_FLOAT, DXGI_FORMAT_R8_UNORM };
    const GLenum glFmt[FG_TEX] = { GL_RGBA8_, GL_RGBA8_, GL_R32F_, GL_RG16F_, GL_R8_ };
    const UINT tw[FG_TEX] = { w, w, rw, rw, w }, th[FG_TEX] = { h, h, rh, rh, h };
    glCreateMemoryObjectsEXT_(FG_TEX, g_mem);
    glGenTextures(FG_TEX, g_tex);
    for (int i = 0; i < FG_TEX; i++) {
        UINT64 size = 0;
        g_res[i] = SharedTex(tw[i], th[i], fmt[i], &g_resShared[i], &size);
        if (!g_res[i]) { snprintf(g_fgDiag, sizeof(g_fgDiag), "shared texture %d failed", i); ReleasePresenter(); return false; }
        GLint dedicated = GL_TRUE;
        glMemoryObjectParameterivEXT_(g_mem[i], GL_DEDICATED_MEMORY_OBJECT_EXT, &dedicated);
        glImportMemoryWin32HandleEXT_(g_mem[i], size, GL_HANDLE_TYPE_D3D12_RESOURCE_EXT, g_resShared[i]);
        glBindTexture(GL_TEXTURE_2D, g_tex[i]);
        glTexStorageMem2DEXT_(GL_TEXTURE_2D, 1, glFmt[i], (GLsizei)tw[i], (GLsizei)th[i], g_mem[i], 0);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    glGenSemaphoresEXT_(1, &g_sem);
    glImportSemaphoreWin32HandleEXT_(g_sem, GL_HANDLE_TYPE_D3D12_FENCE_EXT, g_fenceShared);
    GLenum err = glGetError();
    if (err != GL_NO_ERROR) { snprintf(g_fgDiag, sizeof(g_fgDiag), "GL interop import failed (GL error 0x%X)", err); ReleasePresenter(); return false; }

    g_w = w; g_h = h; g_rw = rw; g_rh = rh;
    snprintf(g_fgDiag, sizeof(g_fgDiag), "DLSS-G presenter %ux%u (depth/mvec %ux%u)%s", w, h, rw, rh, g_odgActive ? ", opendlssg" : "");
    return true;
}

extern "C" {

JNIEXPORT jint JNICALL Java_dev_spdlss_NativeDlss_nativeFgInit(JNIEnv* env, jclass, jstring jBin, jstring jOdg) {
    if (g_fgInit) return g_fgOk ? 1 : 0;
    return FgInitCore(JStrW(env, jBin), JStrW(env, jOdg));
}

JNIEXPORT jstring JNICALL Java_dev_spdlss_NativeDlss_nativeFgInfo(JNIEnv* env, jclass) {
    return env->NewStringUTF(g_fgDiag);
}

/** @return GL textures {final RGBA8, hudless RGBA8, depth R32F, mvec RG16F, UI alpha R8} or null. */
JNIEXPORT jintArray JNICALL Java_dev_spdlss_NativeDlss_nativeFgCreate(JNIEnv* env, jclass, jlong hwnd, jint w, jint h, jint rw, jint rh) {
    if (!g_fgOk) return nullptr;
    if (!CreatePresenter((HWND)hwnd, (UINT)w, (UINT)h, (UINT)rw, (UINT)rh)) return nullptr;
    jint ids[FG_TEX] = { (jint)g_tex[0], (jint)g_tex[1], (jint)g_tex[2], (jint)g_tex[3], (jint)g_tex[4] };
    jintArray arr = env->NewIntArray(FG_TEX);
    env->SetIntArrayRegion(arr, 0, FG_TEX, ids);
    return arr;
}

JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeFgDestroy(JNIEnv*, jclass) {
    if (g_fgOk) ReleasePresenter();
}

/** Start of a frame (before input is read): new frame token, Reflex sleep, simulation-start marker. */
JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeFgFrameStart(JNIEnv*, jclass, jint reflexMode) {
    if (!g_fgOk || !g_sc) return;
    if (reflexMode != g_reflexMode) {
        sl::ReflexOptions ro{};
        ro.mode = reflexMode >= 2 ? sl::ReflexMode::eLowLatencyWithBoost : sl::ReflexMode::eLowLatency;
        ro.useMarkersToOptimize = true;
        p_reflexSet(ro);
        g_reflexMode = reflexMode;
    }
    g_frameIndex++;
    if (p_slGetNewFrameToken(g_token, &g_frameIndex) != sl::Result::eOk || !g_token) { g_haveToken = false; return; }
    g_haveToken = true;
    p_reflexSleep(*g_token);
    p_marker(sl::PCLMarker::eSimulationStart, *g_token);
}

JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeFgMarker(JNIEnv*, jclass, jint marker) {
    if (g_fgOk && g_sc && g_haveToken) p_marker((sl::PCLMarker)marker, *g_token);
}

static void SetMat(sl::float4x4& m, const float* f) { memcpy(&m, f, sizeof(float) * 16); }

/**
 * Presents the frame. GL has already copied final/hudless/depth/mvec into the shared textures.
 * c: viewToClip[16] clipToView[16] clipToPrevClip[16] prevClipToClip[16] jitter[2] mvecScale[2]
 *    camPos[3] camUp[3] camRight[3] camFwd[3] near far fov aspect
 * flags: bit0 reset, bit1 vsync, bit2 UI alpha mask valid. mode: 0 off, 1 on. frames: generated frames per rendered frame (1 = 2x).
 * @return 0 ok, negative on failure
 */
JNIEXPORT jint JNICALL Java_dev_spdlss_NativeDlss_nativeFgPresent(JNIEnv* env, jclass, jfloatArray jc, jint flags, jint mode, jint frames) {
    if (!g_fgOk || !g_sc || !g_haveToken) return -1;
    float c[90] = {};
    jsize n = env->GetArrayLength(jc);
    env->GetFloatArrayRegion(jc, 0, n < 90 ? n : 90, c);

    // GL -> D3D12: everything GL wrote to the shared textures is visible to the queue after this wait
    GLenum layouts[FG_TEX] = { GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT, GL_LAYOUT_GENERAL_EXT };
    g_fenceVal++;
    glSemaphoreParameterui64vEXT_(g_sem, GL_D3D12_FENCE_VALUE_EXT, (const GLuint64x*)&g_fenceVal);
    glSignalSemaphoreEXT_(g_sem, 0, nullptr, FG_TEX, g_tex, layouts);
    glFlush();
    g_queue->Wait(g_fence, g_fenceVal);

    // options (only when changed)
    if (mode != g_lastMode || frames != g_lastFrames) {
        sl::DLSSGOptions o{};
        o.mode = mode ? sl::DLSSGMode::eOn : sl::DLSSGMode::eOff;
        o.numFramesToGenerate = frames < 1 ? 1 : (uint32_t)frames;
        o.flags = sl::DLSSGFlags::eRetainResourcesWhenOff;
        o.numBackBuffers = g_bbCount;
        o.colorWidth = g_w; o.colorHeight = g_h;
        o.mvecDepthWidth = g_rw; o.mvecDepthHeight = g_rh;
        o.colorBufferFormat = DXGI_FORMAT_R8G8B8A8_UNORM;
        o.hudLessBufferFormat = DXGI_FORMAT_R8G8B8A8_UNORM;
        o.uiBufferFormat = DXGI_FORMAT_R8_UNORM;
        o.mvecBufferFormat = DXGI_FORMAT_R16G16_FLOAT;
        o.depthBufferFormat = DXGI_FORMAT_R32_FLOAT;
        if (p_dlssgSet(kViewport, o) == sl::Result::eOk) { g_lastMode = mode; g_lastFrames = frames; g_opts = o; }
    }

    // common constants
    sl::Constants k{};
    SetMat(k.cameraViewToClip, c + 0);
    SetMat(k.clipToCameraView, c + 16);
    sl::float4x4 ident{};
    float id16[16] = { 1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1 };
    SetMat(ident, id16);
    k.clipToLensClip = ident;
    SetMat(k.clipToPrevClip, c + 32);
    SetMat(k.prevClipToClip, c + 48);
    k.jitterOffset = { c[64], c[65] };
    k.mvecScale = { c[66], c[67] };
    k.cameraPinholeOffset = { 0.f, 0.f };
    k.cameraPos = { c[68], c[69], c[70] };
    k.cameraUp = { c[71], c[72], c[73] };
    k.cameraRight = { c[74], c[75], c[76] };
    k.cameraFwd = { c[77], c[78], c[79] };
    k.cameraNear = c[80]; k.cameraFar = c[81]; k.cameraFOV = c[82]; k.cameraAspectRatio = c[83];
    k.depthInverted = sl::Boolean::eFalse;
    k.cameraMotionIncluded = sl::Boolean::eTrue;
    k.motionVectors3D = sl::Boolean::eFalse;
    k.reset = (flags & 1) ? sl::Boolean::eTrue : sl::Boolean::eFalse;
    k.orthographicProjection = sl::Boolean::eFalse;
    k.motionVectorsDilated = sl::Boolean::eFalse;
    k.motionVectorsJittered = sl::Boolean::eFalse;
    p_slSetConstants(k, *g_token, kViewport);

    // command list: tag inputs, copy final color into the back buffer
    UINT idx = g_sc->GetCurrentBackBufferIndex();
    UINT slot = g_frameIndex % 3;
    WaitFence(g_allocFence[slot]);
    g_alloc[slot]->Reset();
    g_cl->Reset(g_alloc[slot], nullptr);

    sl::Resource depth(sl::ResourceType::eTex2d, g_res[2], nullptr, nullptr, (uint32_t)D3D12_RESOURCE_STATE_COMMON);
    sl::Resource mvec(sl::ResourceType::eTex2d, g_res[3], nullptr, nullptr, (uint32_t)D3D12_RESOURCE_STATE_COMMON);
    sl::Resource hudless(sl::ResourceType::eTex2d, g_res[1], nullptr, nullptr, (uint32_t)D3D12_RESOURCE_STATE_COMMON);
    sl::Extent lo{ 0, 0, g_rw, g_rh }, full{ 0, 0, g_w, g_h };
    sl::ResourceTag tags[] = {
        sl::ResourceTag(&depth, sl::kBufferTypeDepth, sl::ResourceLifecycle::eValidUntilPresent, &lo),
        sl::ResourceTag(&mvec, sl::kBufferTypeMotionVectors, sl::ResourceLifecycle::eValidUntilPresent, &lo),
        sl::ResourceTag(&hudless, sl::kBufferTypeHUDLessColor, sl::ResourceLifecycle::eValidUntilPresent, &full),
        sl::ResourceTag(nullptr, sl::kBufferTypeUIAlpha, sl::ResourceLifecycle::eValidUntilPresent, &full) };
    // bit2: UI alpha mask (HUD + first-person hand): those pixels are taken from the newest real frame, not warped
    sl::Resource uiAlpha(sl::ResourceType::eTex2d, g_res[4], nullptr, nullptr, (uint32_t)D3D12_RESOURCE_STATE_COMMON);
    if (flags & 4) tags[3].resource = &uiAlpha;
    p_slSetTagForFrame(*g_token, kViewport, tags, 4, g_cl);

    D3D12_RESOURCE_BARRIER b{};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = g_bb[idx];
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_PRESENT;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_COPY_DEST;
    g_cl->ResourceBarrier(1, &b);
    g_cl->CopyResource(g_bb[idx], g_res[0]);
    b.Transition.StateBefore = D3D12_RESOURCE_STATE_COPY_DEST;
    b.Transition.StateAfter = D3D12_RESOURCE_STATE_PRESENT;
    g_cl->ResourceBarrier(1, &b);
    g_cl->Close();
    ID3D12CommandList* lists[] = { g_cl };
    g_queue->ExecuteCommandLists(1, lists);

    p_marker(sl::PCLMarker::eRenderSubmitEnd, *g_token);
    p_marker(sl::PCLMarker::ePresentStart, *g_token);
    bool vsync = (flags & 2) != 0;
    HRESULT hr = g_sc->Present(vsync ? 1 : 0, (!vsync && g_tearing) ? DXGI_PRESENT_ALLOW_TEARING : 0);
    p_marker(sl::PCLMarker::ePresentEnd, *g_token);

    // D3D12 -> GL: GL must not overwrite the shared textures before DLSS-G consumed them
    g_fenceVal++;
    g_queue->Signal(g_fence, g_fenceVal);
    g_allocFence[slot] = g_fenceVal;
    glSemaphoreParameterui64vEXT_(g_sem, GL_D3D12_FENCE_VALUE_EXT, (const GLuint64x*)&g_fenceVal);
    glWaitSemaphoreEXT_(g_sem, 0, nullptr, FG_TEX, g_tex, layouts);

    sl::DLSSGState st{};
    if (p_dlssgGet(kViewport, st, nullptr) == sl::Result::eOk) {
        g_presented = st.numFramesActuallyPresented;
        g_sumPresented += st.numFramesActuallyPresented; g_sumFrames++;
        if (GetForegroundWindow() == g_parent) g_focusFrames++;
        g_status = (uint32_t)st.status;
        g_maxGen = st.numFramesToGenerateMax;
    }
    if (FAILED(hr)) { snprintf(g_fgDiag, sizeof(g_fgDiag), "Present failed 0x%08X", (unsigned)hr); return -2; }
    return 0;
}

/** {frames presented per rendered frame, DLSS-G status flags, max generated frames} */
JNIEXPORT jintArray JNICALL Java_dev_spdlss_NativeDlss_nativeFgStats(JNIEnv* env, jclass) {
    // [3]: average frames presented x100 since the last call, [4]: % of those frames with the game window in front
    jint avg = g_sumFrames ? (jint)(g_sumPresented * 100 / g_sumFrames) : 0;
    jint foc = g_sumFrames ? (jint)(g_focusFrames * 100 / g_sumFrames) : 0;
    g_sumPresented = g_sumFrames = g_focusFrames = 0;
    jint v[5] = { (jint)g_presented, (jint)g_status, (jint)g_maxGen, avg, foc };
    jintArray arr = env->NewIntArray(5);
    env->SetIntArrayRegion(arr, 0, 5, v);
    return arr;
}

/** Streamline warnings/errors since the last call. */
JNIEXPORT jstring JNICALL Java_dev_spdlss_NativeDlss_nativeFgDrainLog(JNIEnv* env, jclass) {
    if (!g_fgInit) return env->NewStringUTF("");
    EnterCriticalSection(&g_fgLock);
    jstring s = env->NewStringUTF(g_slLog);
    g_slLog[0] = 0;
    LeaveCriticalSection(&g_fgLock);
    return s;
}

/** Releases the presenter (Streamline itself stays loaded until the process exits). */
JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeFgShutdown(JNIEnv*, jclass) {
    if (g_fgOk) ReleasePresenter();
}

} // extern "C"
