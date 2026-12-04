// ============================================================================
// SP-DLSS native bridge (v2): NVIDIA NGX DLSS Super Resolution on a private D3D11 device,
// shared with Minecraft's OpenGL context through WGL_NV_DX_interop2.
//
//  * DLSS runtime: only NVIDIA-signed nvngx_dlss.dll is used (Authenticode + signer name check).
//    Candidates: user override file, NVIDIA driver OTA store (ProgramData\NVIDIA\NGX), driver store.
//    The newest signed version wins (an override file always wins when it is valid).
//  * NGX log is captured so the Java side can show which render preset DLSS really selected.
//  * High-resolution waitable timer for the low-latency frame pacer.
// ============================================================================

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <softpub.h>
#include <wintrust.h>
#include <wincrypt.h>
#include <gl/GL.h>
#include <d3d11.h>
#include <d3d12.h>
#include <dxgi.h>
#include <dxgi1_4.h>
#include <jni.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <wchar.h>
#include <string>
#include <vector>

#pragma comment(lib, "opengl32.lib")
#pragma comment(lib, "d3d11.lib")
#pragma comment(lib, "d3d12.lib")
#pragma comment(lib, "dxgi.lib")
#pragma comment(lib, "advapi32.lib")
#pragma comment(lib, "version.lib")
#pragma comment(lib, "wintrust.lib")
#pragma comment(lib, "crypt32.lib")

// ---------------------------------------------------------------- WGL_NV_DX_interop2
#define WGL_ACCESS_READ_WRITE_NV 0x00000001
typedef HANDLE (WINAPI *PFN_wglDXOpenDeviceNV)(void*);
typedef BOOL   (WINAPI *PFN_wglDXCloseDeviceNV)(HANDLE);
typedef HANDLE (WINAPI *PFN_wglDXRegisterObjectNV)(HANDLE, void*, GLuint, GLenum, GLenum);
typedef BOOL   (WINAPI *PFN_wglDXUnregisterObjectNV)(HANDLE, HANDLE);
typedef BOOL   (WINAPI *PFN_wglDXLockObjectsNV)(HANDLE, GLint, HANDLE*);
typedef BOOL   (WINAPI *PFN_wglDXUnlockObjectsNV)(HANDLE, GLint, HANDLE*);

static PFN_wglDXOpenDeviceNV       pDXOpen;
static PFN_wglDXCloseDeviceNV      pDXClose;
static PFN_wglDXRegisterObjectNV   pDXRegister;
static PFN_wglDXUnregisterObjectNV pDXUnregister;
static PFN_wglDXLockObjectsNV      pDXLock;
static PFN_wglDXUnlockObjectsNV    pDXUnlock;

// ---------------------------------------------------------------- NGX ABI (subset, matches nvsdk_ngx_defs.h)
typedef uint32_t NGXResult;
static inline bool NgxOk(NGXResult r) { return (r & 0xFFF00000u) != 0xBAD00000u && (r & 1u); }

enum { NGX_ENGINE_CUSTOM = 0 };
enum { NGX_FEATURE_SUPERSAMPLING = 1 };
enum { NGX_API_VERSION = 0x15 };
enum { NGX_LOG_OFF = 0, NGX_LOG_ON = 1, NGX_LOG_VERBOSE = 2 };

typedef void (__cdecl *NgxLogCallback)(const char* message, int level, int sourceComponent);

struct NgxPathList   { const wchar_t* const* Path; unsigned int Length; };
struct NgxLogInfo    { NgxLogCallback LoggingCallback; int MinimumLoggingLevel; bool DisableOtherLoggingSinks; };
struct NgxCommonInfo { NgxPathList PathListInfo; void* InternalData; NgxLogInfo LoggingInfo; };
struct NgxHandle     { unsigned int Id; };
struct ID3D12Resource;

struct NgxParameter {
    virtual void Set(const char*, unsigned long long) = 0;
    virtual void Set(const char*, float) = 0;
    virtual void Set(const char*, double) = 0;
    virtual void Set(const char*, unsigned int) = 0;
    virtual void Set(const char*, int) = 0;
    virtual void Set(const char*, ID3D11Resource*) = 0;
    virtual void Set(const char*, ID3D12Resource*) = 0;
    virtual void Set(const char*, void*) = 0;
    virtual NGXResult Get(const char*, unsigned long long*) const = 0;
    virtual NGXResult Get(const char*, float*) const = 0;
    virtual NGXResult Get(const char*, double*) const = 0;
    virtual NGXResult Get(const char*, unsigned int*) const = 0;
    virtual NGXResult Get(const char*, int*) const = 0;
    virtual NGXResult Get(const char*, ID3D11Resource**) const = 0;
    virtual NGXResult Get(const char*, ID3D12Resource**) const = 0;
    virtual NGXResult Get(const char*, void**) const = 0;
    virtual void Reset() = 0;
};

typedef NGXResult (*PFN_Init)(const char*, int, const char*, const wchar_t*, ID3D11Device*, int, const NgxCommonInfo*);
typedef NGXResult (*PFN_GetCaps)(NgxParameter**);
typedef NGXResult (*PFN_AllocParams)(NgxParameter**);
typedef NGXResult (*PFN_DestroyParams)(NgxParameter*);
typedef NGXResult (*PFN_Create)(ID3D11DeviceContext*, int, NgxParameter*, NgxHandle**);
typedef NGXResult (*PFN_Eval)(ID3D11DeviceContext*, const NgxHandle*, const NgxParameter*, void*);
typedef NGXResult (*PFN_Release)(NgxHandle*);
typedef NGXResult (*PFN_Shutdown1)(ID3D11Device*);

static PFN_Init          ngxInit;
static PFN_GetCaps       ngxGetCaps;
static PFN_AllocParams   ngxAlloc;
static PFN_DestroyParams ngxDestroy;
static PFN_Create        ngxCreate;
static PFN_Eval          ngxEval;
static PFN_Release       ngxRelease;
static PFN_Shutdown1     ngxShutdown1;

// ---------------------------------------------------------------- state
static bool                 g_init, g_ngxOk;
static HMODULE              g_ngxCore;
static ID3D11Device*        g_dev;
static ID3D11DeviceContext* g_ctx;
static NgxParameter*        g_params;
static NgxParameter*        g_caps;
static NgxHandle*           g_feature;

static HANDLE           g_interop;
enum { SLOTS = 5 };
static ID3D11Texture2D* g_d3d[SLOTS];  // color, depth, motion, output, bias-current-color mask
static bool             g_useBias;      // pass the bias mask (reflection/translucency experiment)
static HANDLE           g_obj[SLOTS];
static GLuint           g_gl[SLOTS];
static bool             g_lockedGL;
static UINT             g_rw, g_rh, g_ow, g_oh;

static char    g_gpu[256]      = "unknown GPU";
static char    g_dlssVer[64]   = "-";
static char    g_dlssSrc[64]   = "none";
static char    g_diag[1024]    = "not initialised";
static wchar_t g_cache[MAX_PATH];
static wchar_t g_ngxCoreDir[MAX_PATH];
static LARGE_INTEGER g_qpf;

static CRITICAL_SECTION g_logLock;
static std::string      g_log;          // NGX log lines since the last drain (bounded)
static HANDLE           g_timer;

static void LogCb(const char* msg, int, int) {
    if (!msg) return;
    EnterCriticalSection(&g_logLock);
    if (g_log.size() < 64 * 1024) { g_log += msg; if (g_log.empty() || g_log.back() != '\n') g_log += '\n'; }
    LeaveCriticalSection(&g_logLock);
}

// ---------------------------------------------------------------- file helpers
static uint64_t FileVersion(const wchar_t* path) {
    DWORD h = 0, sz = GetFileVersionInfoSizeW(path, &h);
    if (!sz) return 0;
    std::vector<char> buf(sz);
    if (!GetFileVersionInfoW(path, 0, sz, buf.data())) return 0;
    VS_FIXEDFILEINFO* fi = nullptr; UINT len = 0;
    if (!VerQueryValueW(buf.data(), L"\\", (LPVOID*)&fi, &len) || !fi) return 0;
    return ((uint64_t)fi->dwFileVersionMS << 32) | fi->dwFileVersionLS;
}

static void VersionString(uint64_t v, char* out, size_t n) {
    snprintf(out, n, "%u.%u.%u.%u", (unsigned)(v >> 48), (unsigned)((v >> 32) & 0xFFFF),
             (unsigned)((v >> 16) & 0xFFFF), (unsigned)(v & 0xFFFF));
}

/** Authenticode-valid AND signed by "NVIDIA Corporation". */
static bool SignedByNvidia(const wchar_t* path) {
    WINTRUST_FILE_INFO fi = {};
    fi.cbStruct = sizeof(fi);
    fi.pcwszFilePath = path;
    GUID action = WINTRUST_ACTION_GENERIC_VERIFY_V2;
    WINTRUST_DATA wd = {};
    wd.cbStruct = sizeof(wd);
    wd.dwUIChoice = WTD_UI_NONE;
    wd.fdwRevocationChecks = WTD_REVOKE_NONE;
    wd.dwUnionChoice = WTD_CHOICE_FILE;
    wd.pFile = &fi;
    wd.dwStateAction = WTD_STATEACTION_VERIFY;
    wd.dwProvFlags = WTD_CACHE_ONLY_URL_RETRIEVAL;
    LONG st = WinVerifyTrust((HWND)INVALID_HANDLE_VALUE, &action, &wd);
    bool ok = false;
    if (st == ERROR_SUCCESS) {
        CRYPT_PROVIDER_DATA* pd = WTHelperProvDataFromStateData(wd.hWVTStateData);
        CRYPT_PROVIDER_SGNR* sg = pd ? WTHelperGetProvSignerFromChain(pd, 0, FALSE, 0) : nullptr;
        if (sg && sg->csCertChain > 0 && sg->pasCertChain[0].pCert) {
            wchar_t name[256] = {};
            CertGetNameStringW(sg->pasCertChain[0].pCert, CERT_NAME_SIMPLE_DISPLAY_TYPE, 0, nullptr, name, 256);
            ok = wcscmp(name, L"NVIDIA Corporation") == 0;
        }
    }
    wd.dwStateAction = WTD_STATEACTION_CLOSE;
    WinVerifyTrust((HWND)INVALID_HANDLE_VALUE, &action, &wd);
    return ok;
}

bool SpdlssSignedByNvidia(const wchar_t* path) { return SignedByNvidia(path); }   // used by fg.cpp

static bool IsPE(const wchar_t* path) {
    HANDLE f = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (f == INVALID_HANDLE_VALUE) return false;
    char mz[2] = {}; DWORD rd = 0;
    ReadFile(f, mz, 2, &rd, nullptr);
    CloseHandle(f);
    return rd == 2 && mz[0] == 'M' && mz[1] == 'Z';
}

struct Candidate { std::wstring path; uint64_t ver; const char* src; };

static void AddCandidate(std::vector<Candidate>& out, const std::wstring& p, const char* src) {
    if (GetFileAttributesW(p.c_str()) == INVALID_FILE_ATTRIBUTES || !IsPE(p.c_str())) return;
    uint64_t v = FileVersion(p.c_str());
    if (v) out.push_back({p, v, src});
}

/** Pick the DLSS runtime and stage it as <cache>\nvngx_dlss.dll. */
static bool StageDlss(const wchar_t* overridePath) {
    std::vector<Candidate> c;
    if (overridePath && overridePath[0]) AddCandidate(c, overridePath, "override");
    // NVIDIA driver OTA store (kept up to date by the driver / NVIDIA app)
    const wchar_t* ota = L"C:\\ProgramData\\NVIDIA\\NGX\\models\\dlss\\versions";
    WIN32_FIND_DATAW fv;
    HANDLE hv = FindFirstFileW((std::wstring(ota) + L"\\*").c_str(), &fv);
    if (hv != INVALID_HANDLE_VALUE) {
        do {
            if (!(fv.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) || fv.cFileName[0] == L'.') continue;
            std::wstring dir = std::wstring(ota) + L"\\" + fv.cFileName + L"\\files";
            WIN32_FIND_DATAW fb;
            HANDLE hb = FindFirstFileW((dir + L"\\*.bin").c_str(), &fb);
            if (hb == INVALID_HANDLE_VALUE) continue;
            do {
                if (fb.nFileSizeHigh == 0 && fb.nFileSizeLow < 8u * 1024 * 1024) continue; // models, not the runtime
                AddCandidate(c, dir + L"\\" + fb.cFileName, "NVIDIA driver (OTA)");
            } while (FindNextFileW(hb, &fb));
            FindClose(hb);
        } while (FindNextFileW(hv, &fv));
        FindClose(hv);
    }
    if (g_ngxCoreDir[0]) AddCandidate(c, std::wstring(g_ngxCoreDir) + L"\\nvngx_dlss.dll", "NVIDIA driver");
    std::wstring staged = std::wstring(g_cache) + L"\\nvngx_dlss.dll";

    const Candidate* best = nullptr;
    for (auto& k : c) {
        if (best && strcmp(best->src, "override") == 0) break;     // a valid override always wins
        if (!SignedByNvidia(k.path.c_str())) continue;
        if (!best || strcmp(k.src, "override") == 0 || k.ver > best->ver) best = &k;
    }
    if (!best) {
        // keep a previously staged runtime if it is still a valid NVIDIA binary
        if (GetFileAttributesW(staged.c_str()) != INVALID_FILE_ATTRIBUTES && SignedByNvidia(staged.c_str())) {
            VersionString(FileVersion(staged.c_str()), g_dlssVer, sizeof(g_dlssVer));
            strcpy_s(g_dlssSrc, "cache");
            return true;
        }
        return false;
    }
    if (FileVersion(staged.c_str()) != best->ver || !SignedByNvidia(staged.c_str())) {
        std::wstring tmp = staged + L".tmp";
        if (!CopyFileW(best->path.c_str(), tmp.c_str(), FALSE)) return false;
        MoveFileExW(tmp.c_str(), staged.c_str(), MOVEFILE_REPLACE_EXISTING);
    }
    VersionString(best->ver, g_dlssVer, sizeof(g_dlssVer));
    strcpy_s(g_dlssSrc, best->src);
    return true;
}

// ---------------------------------------------------------------- session
static void NrReleaseFeatures();
static void NrUnload();
static void ReleaseSession() {
    NrReleaseFeatures();
    bool gl = wglGetCurrentContext() != nullptr;
    if (gl) glFlush();
    if (g_interop && g_lockedGL && gl) { pDXUnlock(g_interop, SLOTS, g_obj); g_lockedGL = false; }
    for (int i = 0; i < SLOTS; i++) {
        if (g_interop && g_obj[i] && gl) pDXUnregister(g_interop, g_obj[i]);
        g_obj[i] = nullptr;
        if (g_gl[i] && gl) glDeleteTextures(1, &g_gl[i]);
        g_gl[i] = 0;
        if (g_d3d[i]) { g_d3d[i]->Release(); g_d3d[i] = nullptr; }
    }
    if (g_feature) { if (g_ctx) g_ctx->Flush(); ngxRelease(g_feature); g_feature = nullptr; }
}

static ID3D11Texture2D* MakeTex(UINT w, UINT h, DXGI_FORMAT f, UINT bind) {
    D3D11_TEXTURE2D_DESC d = {};
    d.Width = w; d.Height = h; d.MipLevels = 1; d.ArraySize = 1; d.Format = f;
    d.SampleDesc.Count = 1; d.Usage = D3D11_USAGE_DEFAULT; d.BindFlags = bind;
    ID3D11Texture2D* t = nullptr;
    g_dev->CreateTexture2D(&d, nullptr, &t);
    return t;
}

static std::wstring JStr(JNIEnv* env, jstring s) {
    if (!s) return L"";
    const jchar* c = env->GetStringChars(s, nullptr);
    std::wstring w((const wchar_t*)c, env->GetStringLength(s));
    env->ReleaseStringChars(s, c);
    return w;
}

extern "C" {

// ---------------------------------------------------------------- init
static int InitCore(const std::wstring& cache, const std::wstring& over);

JNIEXPORT jint JNICALL Java_dev_spdlss_NativeDlss_nativeInit(JNIEnv* env, jclass, jstring jCache, jstring jOverride) {
    if (g_init) return g_ngxOk ? 1 : 0;
    return InitCore(JStr(env, jCache), JStr(env, jOverride));
}

} // extern "C"

static int InitCore(const std::wstring& cache, const std::wstring& over) {
    g_init = true;
    InitializeCriticalSection(&g_logLock);
    QueryPerformanceFrequency(&g_qpf);
    wcsncpy_s(g_cache, cache.c_str(), _TRUNCATE);
    CreateDirectoryW(g_cache, nullptr);

    // NVIDIA adapter
    IDXGIFactory1* fac = nullptr;
    if (FAILED(CreateDXGIFactory1(__uuidof(IDXGIFactory1), (void**)&fac))) { strcpy_s(g_diag, "DXGI unavailable"); return -1; }
    IDXGIAdapter1* nv = nullptr; IDXGIAdapter1* a = nullptr;
    for (UINT i = 0; fac->EnumAdapters1(i, &a) != DXGI_ERROR_NOT_FOUND; i++) {
        DXGI_ADAPTER_DESC1 d; a->GetDesc1(&d);
        if (d.VendorId == 0x10DE && !nv) {
            nv = a;
            WideCharToMultiByte(CP_UTF8, 0, d.Description, -1, g_gpu, sizeof(g_gpu) - 1, nullptr, nullptr);
        } else a->Release();
    }
    fac->Release();
    if (!nv) { strcpy_s(g_diag, "No NVIDIA GPU found"); return -2; }

    D3D_FEATURE_LEVEL fl[] = { D3D_FEATURE_LEVEL_11_1, D3D_FEATURE_LEVEL_11_0 };
    HRESULT hr = D3D11CreateDevice(nv, D3D_DRIVER_TYPE_UNKNOWN, nullptr, 0, fl, 2, D3D11_SDK_VERSION, &g_dev, nullptr, &g_ctx);
    nv->Release();
    if (FAILED(hr)) { snprintf(g_diag, sizeof(g_diag), "D3D11CreateDevice failed 0x%08X", (unsigned)hr); return -3; }

    // NGX core from the installed driver
    DWORD cb = sizeof(g_ngxCoreDir);
    if (RegGetValueW(HKEY_LOCAL_MACHINE, L"SOFTWARE\\NVIDIA Corporation\\Global\\NGXCore", L"FullPath",
                     RRF_RT_REG_SZ, nullptr, g_ngxCoreDir, &cb) != ERROR_SUCCESS) {
        cb = sizeof(g_ngxCoreDir);
        RegGetValueW(HKEY_LOCAL_MACHINE, L"SYSTEM\\CurrentControlSet\\Services\\nvlddmkm\\NGXCore", L"NGXPath",
                     RRF_RT_REG_SZ, nullptr, g_ngxCoreDir, &cb);
    }
    if (!g_ngxCoreDir[0]) { strcpy_s(g_diag, "NGX core not registered (NVIDIA driver too old?)"); return -4; }

    bool staged = StageDlss(over.c_str());

    std::wstring core = std::wstring(g_ngxCoreDir) + L"\\_nvngx.dll";
    if (!SignedByNvidia(core.c_str())) { snprintf(g_diag, sizeof(g_diag), "_nvngx.dll missing or not NVIDIA-signed"); return -5; }
    g_ngxCore = LoadLibraryExW(core.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    if (!g_ngxCore) { snprintf(g_diag, sizeof(g_diag), "cannot load _nvngx.dll (%lu)", GetLastError()); return -6; }

    ngxInit      = (PFN_Init)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_Init_ProjectID");
    ngxGetCaps   = (PFN_GetCaps)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_GetCapabilityParameters");
    ngxAlloc     = (PFN_AllocParams)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_AllocateParameters");
    ngxDestroy   = (PFN_DestroyParams)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_DestroyParameters");
    ngxCreate    = (PFN_Create)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_CreateFeature");
    ngxEval      = (PFN_Eval)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_EvaluateFeature");
    ngxRelease   = (PFN_Release)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_ReleaseFeature");
    ngxShutdown1 = (PFN_Shutdown1)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D11_Shutdown1");
    if (!ngxInit || !ngxAlloc || !ngxCreate || !ngxEval || !ngxRelease) { strcpy_s(g_diag, "NGX entry points missing"); return -7; }

    const wchar_t* paths[2] = { g_cache, g_ngxCoreDir };
    NgxCommonInfo ci = {};
    ci.PathListInfo.Path = paths;
    ci.PathListInfo.Length = 2;
    ci.LoggingInfo.LoggingCallback = LogCb;
    ci.LoggingInfo.MinimumLoggingLevel = NGX_LOG_ON;
    ci.LoggingInfo.DisableOtherLoggingSinks = true;
    NGXResult r = ngxInit("9c3f6e2a-41d7-4b8e-a5f0-7d2c1b6e8a43", NGX_ENGINE_CUSTOM, "2.0.0", g_cache, g_dev, NGX_API_VERSION, &ci);
    if (!NgxOk(r)) { snprintf(g_diag, sizeof(g_diag), "NGX init failed 0x%08X", r); return -8; }

    int ssAvail = 0, needDriver = 0;
    if (ngxGetCaps && NgxOk(ngxGetCaps(&g_caps)) && g_caps) {
        g_caps->Get("SuperSampling.Available", &ssAvail);
        g_caps->Get("SuperSampling.NeedsUpdatedDriver", &needDriver);
    }
    if (!NgxOk(ngxAlloc(&g_params)) || !g_params) { strcpy_s(g_diag, "NGX parameter alloc failed"); return -9; }
    if (!ssAvail) {
        snprintf(g_diag, sizeof(g_diag), "DLSS not available on %s%s", g_gpu, needDriver ? " (driver update required)" : "");
        return 0;
    }
    g_ngxOk = true;
    snprintf(g_diag, sizeof(g_diag), "%s | DLSS %s (%s)%s", g_gpu, g_dlssVer, g_dlssSrc, staged ? "" : " | runtime not staged");
    return 1;
}

static bool CreateFeature(UINT rw, UINT rh, UINT ow, UINT oh, int quality, int preset, int flags) {
    int q = quality;
    if (q < 0 || q > 5) q = 2;
    // never leave resources of a released session in the shared parameter block
    const char* res[] = { "Color", "Depth", "MotionVectors", "Output" };
    for (const char* n : res) g_params->Set(n, (ID3D11Resource*)nullptr);
    g_params->Set("CreationNodeMask", 1u);
    g_params->Set("VisibilityNodeMask", 1u);
    g_params->Set("Width", rw);
    g_params->Set("Height", rh);
    g_params->Set("OutWidth", ow);
    g_params->Set("OutHeight", oh);
    g_params->Set("PerfQualityValue", q);
    g_params->Set("DLSS.Feature.Create.Flags", flags);
    unsigned int p = (preset > 0 && preset < 32) ? (unsigned)preset : 0u;
    const char* slots[] = { "DLSS.Hint.Render.Preset.DLAA", "DLSS.Hint.Render.Preset.Quality",
                            "DLSS.Hint.Render.Preset.Balanced", "DLSS.Hint.Render.Preset.Performance",
                            "DLSS.Hint.Render.Preset.UltraPerformance", "DLSS.Hint.Render.Preset.UltraQuality" };
    for (const char* s : slots) g_params->Set(s, p);
    NGXResult r = ngxCreate(g_ctx, NGX_FEATURE_SUPERSAMPLING, g_params, &g_feature);
    if (!NgxOk(r) || !g_feature) {
        snprintf(g_diag, sizeof(g_diag), "DLSS CreateFeature failed 0x%08X (%ux%u -> %ux%u, q=%d, preset=%u)", r, rw, rh, ow, oh, q, p);
        g_feature = nullptr;
        return false;
    }
    return true;
}

extern "C" {

JNIEXPORT jobjectArray JNICALL Java_dev_spdlss_NativeDlss_nativeGetInfo(JNIEnv* env, jclass) {
    const char* v[4] = { g_gpu, g_dlssVer, g_dlssSrc, g_diag };
    jobjectArray arr = env->NewObjectArray(4, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0; i < 4; i++) env->SetObjectArrayElement(arr, i, env->NewStringUTF(v[i]));
    return arr;
}

JNIEXPORT jstring JNICALL Java_dev_spdlss_NativeDlss_nativeDrainLog(JNIEnv* env, jclass) {
    if (!g_init) return env->NewStringUTF("");
    EnterCriticalSection(&g_logLock);
    std::string s;
    s.swap(g_log);
    LeaveCriticalSection(&g_logLock);
    return env->NewStringUTF(s.c_str());
}

// ---------------------------------------------------------------- session
JNIEXPORT jintArray JNICALL Java_dev_spdlss_NativeDlss_nativeCreateSession(JNIEnv* env, jclass,
        jint rw, jint rh, jint ow, jint oh, jint quality, jint preset, jint flags) {
    if (!g_ngxOk) return nullptr;
    if (!pDXOpen) {
        pDXOpen       = (PFN_wglDXOpenDeviceNV)wglGetProcAddress("wglDXOpenDeviceNV");
        pDXClose      = (PFN_wglDXCloseDeviceNV)wglGetProcAddress("wglDXCloseDeviceNV");
        pDXRegister   = (PFN_wglDXRegisterObjectNV)wglGetProcAddress("wglDXRegisterObjectNV");
        pDXUnregister = (PFN_wglDXUnregisterObjectNV)wglGetProcAddress("wglDXUnregisterObjectNV");
        pDXLock       = (PFN_wglDXLockObjectsNV)wglGetProcAddress("wglDXLockObjectsNV");
        pDXUnlock     = (PFN_wglDXUnlockObjectsNV)wglGetProcAddress("wglDXUnlockObjectsNV");
    }
    if (!pDXOpen || !pDXRegister || !pDXLock || !pDXUnlock || !pDXUnregister) {
        strcpy_s(g_diag, "WGL_NV_DX_interop2 unavailable");
        return nullptr;
    }
    if (!g_interop && !(g_interop = pDXOpen(g_dev))) {
        snprintf(g_diag, sizeof(g_diag), "wglDXOpenDeviceNV failed (%lu)", GetLastError());
        return nullptr;
    }
    ReleaseSession();
    g_rw = rw; g_rh = rh; g_ow = ow; g_oh = oh;

    const UINT srt = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
    g_d3d[0] = MakeTex(g_rw, g_rh, DXGI_FORMAT_R8G8B8A8_UNORM, srt);
    g_d3d[1] = MakeTex(g_rw, g_rh, DXGI_FORMAT_R32_FLOAT, srt);
    g_d3d[2] = MakeTex(g_rw, g_rh, DXGI_FORMAT_R16G16_FLOAT, srt);
    g_d3d[3] = MakeTex(g_ow, g_oh, DXGI_FORMAT_R8G8B8A8_UNORM, srt | D3D11_BIND_UNORDERED_ACCESS);
    g_d3d[4] = MakeTex(g_rw, g_rh, DXGI_FORMAT_R8_UNORM, srt);    for (int i = 0; i < SLOTS; i++) if (!g_d3d[i]) { strcpy_s(g_diag, "D3D11 texture allocation failed"); ReleaseSession(); return nullptr; }

    if (!CreateFeature(g_rw, g_rh, g_ow, g_oh, quality, preset, flags)) { ReleaseSession(); return nullptr; }
    int q = (quality < 0 || quality > 5) ? 2 : quality;
    unsigned int p = (preset > 0 && preset < 32) ? (unsigned)preset : 0u;

    glGenTextures(SLOTS, g_gl);
    for (int i = 0; i < SLOTS; i++) {
        g_obj[i] = pDXRegister(g_interop, g_d3d[i], g_gl[i], GL_TEXTURE_2D, WGL_ACCESS_READ_WRITE_NV);
        if (!g_obj[i]) { snprintf(g_diag, sizeof(g_diag), "wglDXRegisterObjectNV failed (slot %d)", i); ReleaseSession(); return nullptr; }
    }
    if (pDXLock(g_interop, SLOTS, g_obj)) {
        g_lockedGL = true;
        for (int i = 0; i < SLOTS; i++) {
            glBindTexture(GL_TEXTURE_2D, g_gl[i]);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, 0x812F);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, 0x812F);
        }
        glBindTexture(GL_TEXTURE_2D, 0);
    }
    snprintf(g_diag, sizeof(g_diag), "DLSS %s: %ux%u -> %ux%u, quality %d, preset hint %u, flags 0x%X",
             g_dlssVer, g_rw, g_rh, g_ow, g_oh, q, p, (unsigned)flags);
    jint ids[SLOTS];
    for (int i = 0; i < SLOTS; i++) ids[i] = (jint)g_gl[i];
    jintArray arr = env->NewIntArray(SLOTS);
    env->SetIntArrayRegion(arr, 0, SLOTS, ids);
    return arr;
}

JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeReleaseSession(JNIEnv*, jclass) {
    ReleaseSession();
}

JNIEXPORT jlong JNICALL Java_dev_spdlss_NativeDlss_nativeEvaluate(JNIEnv*, jclass,
        jfloat jx, jfloat jy, jfloat mvx, jfloat mvy, jboolean reset, jfloat dtMs) {
    if (!g_feature || !g_interop) return -1;
    LARGE_INTEGER t0, t1;
    QueryPerformanceCounter(&t0);
    glFlush();
    if (g_lockedGL) {
        if (!pDXUnlock(g_interop, SLOTS, g_obj)) return -2;
        g_lockedGL = false;
    }
    g_params->Set("Color", (ID3D11Resource*)g_d3d[0]);
    g_params->Set("Depth", (ID3D11Resource*)g_d3d[1]);
    g_params->Set("MotionVectors", (ID3D11Resource*)g_d3d[2]);
    g_params->Set("Output", (ID3D11Resource*)g_d3d[3]);
    // per-pixel lerp(history, current, mask): pixels whose motion vectors are uncertain (water with reflections)
    g_params->Set("DLSS.Input.Bias.Current.Color.Mask", g_useBias ? (ID3D11Resource*)g_d3d[4] : (ID3D11Resource*)nullptr);
    g_params->Set("Jitter.Offset.X", (float)jx);
    g_params->Set("Jitter.Offset.Y", (float)jy);
    g_params->Set("MV.Scale.X", (float)mvx);
    g_params->Set("MV.Scale.Y", (float)mvy);
    g_params->Set("Reset", reset ? 1 : 0);
    g_params->Set("PreExposure", 1.0f);
    g_params->Set("FrameTimeDeltaInMsec", (float)(dtMs > 0 ? dtMs : 16.6f));
    g_params->Set("DLSS.Render.Subrect.Dimensions.Width", g_rw);
    g_params->Set("DLSS.Render.Subrect.Dimensions.Height", g_rh);
    NGXResult r = ngxEval(g_ctx, g_feature, g_params, nullptr);
    g_ctx->Flush();
    if (pDXLock(g_interop, SLOTS, g_obj)) g_lockedGL = true;
    if (!NgxOk(r)) { snprintf(g_diag, sizeof(g_diag), "DLSS evaluate failed 0x%08X", r); return -3; }
    QueryPerformanceCounter(&t1);
    return (jlong)((t1.QuadPart - t0.QuadPart) * 1000000LL / g_qpf.QuadPart);
}

// ---------------------------------------------------------------- precise sleep (frame pacer)
JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativePreciseSleep(JNIEnv*, jclass, jlong nanos) {
    if (nanos <= 0) return;
    if (!g_qpf.QuadPart) QueryPerformanceFrequency(&g_qpf);
    LARGE_INTEGER start, now;
    QueryPerformanceCounter(&start);
    const long long target = start.QuadPart + nanos * g_qpf.QuadPart / 1000000000LL;
    if (!g_timer) g_timer = CreateWaitableTimerExW(nullptr, nullptr, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS);
    // coarse wait with the high-resolution timer, leaving ~200 us to spin
    long long coarse = nanos - 200000;
    if (g_timer && coarse > 0) {
        LARGE_INTEGER due; due.QuadPart = -(coarse / 100);
        if (SetWaitableTimerEx(g_timer, &due, 0, nullptr, nullptr, nullptr, 0)) WaitForSingleObject(g_timer, 100);
    }
    do { YieldProcessor(); QueryPerformanceCounter(&now); } while (now.QuadPart < target);
}

JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeShutdown(JNIEnv*, jclass) {
    ReleaseSession();
    NrUnload();
    if (g_interop && pDXClose) { pDXClose(g_interop); g_interop = nullptr; }
    if (g_params && ngxDestroy) { ngxDestroy(g_params); g_params = nullptr; }
    if (ngxShutdown1 && g_dev) ngxShutdown1(g_dev);
    if (g_ctx) { g_ctx->Release(); g_ctx = nullptr; }
    if (g_dev) { g_dev->Release(); g_dev = nullptr; }
    g_ngxOk = false;
}

} // extern "C"

extern "C" JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeSetBiasMask(JNIEnv*, jclass, jboolean on) {
    g_useBias = on != 0;
}


// ============================================================================
// DLSS 5 (DLSS Neural Rendering), experimental, user-supplied runtime.
//
// SP-DLSS does not ship nvngx_dlssnr.dll: the user puts it in <game>\spdlss\. It is loaded directly (not through
// the NGX core feature route, which only takes NVIDIA's signed file on RTX 50), the way OpenNR / RenoDX do it
// (github.com/clshortfuse/openNR, MIT): the runtime's own NVSDK_NGX_D3D12_* exports, NGX feature 18, parameter
// blocks from the driver's NGX core, and its GetModuleFileNameW import answered with "nvngx.dll" for our module.
//
// The runtime only works on Direct3D 12 (its D3D11 entry points answer FeatureNotSupported), so it gets a private
// D3D12 device. Three work textures (color, depth, motion) are D3D12 resources shared with GL
// (GL_EXT_memory_object_win32), and one shared fence imported as a GL semaphore orders GL and the D3D12 queue.
// The Java side copies the frame in upside down (D3D is top-down), calls nativeNrEvaluate, and copies it back.
//
// Pipeline: stage 1 runs it on the render-resolution frame before DLSS SR (cheaper), stage 2 on the DLSS output
// (NVIDIA's order). Either way the HUD is drawn afterwards and frame generation gets the processed image.
// Every pass has its own feature (its own temporal history); pass N reads the output of pass N-1.
// ============================================================================
typedef NGXResult (*PFN_NrInitExt12)(unsigned long long, const wchar_t*, ID3D12Device*, int, const NgxParameter*);
typedef NGXResult (*PFN_CoreInit12)(unsigned long long, const wchar_t*, ID3D12Device*, int);
typedef NGXResult (*PFN_Create12)(ID3D12GraphicsCommandList*, int, NgxParameter*, NgxHandle**);
typedef NGXResult (*PFN_Eval12)(ID3D12GraphicsCommandList*, const NgxHandle*, const NgxParameter*, void*);
typedef NGXResult (*PFN_Shutdown12)(ID3D12Device*);
typedef DWORD (WINAPI *PFN_GetModuleFileNameW)(HMODULE, LPWSTR, DWORD);
enum { NR_FEATURE = 18, NR_MAX_PASSES = 3, NR_SLOTS = 3, NR_ALLOCS = 3 };

// GL_EXT_memory_object_win32 / GL_EXT_semaphore_win32
typedef unsigned long long NrGLuint64;
#define NR_GL_DEDICATED_MEMORY_OBJECT_EXT    0x9581
#define NR_GL_HANDLE_TYPE_D3D12_RESOURCE_EXT 0x958A
#define NR_GL_HANDLE_TYPE_D3D12_FENCE_EXT    0x9594
#define NR_GL_D3D12_FENCE_VALUE_EXT          0x9595
#define NR_GL_LAYOUT_GENERAL_EXT             0x958D
typedef void (APIENTRY *PFN_nrCreateMemoryObjects)(GLsizei, GLuint*);
typedef void (APIENTRY *PFN_nrDeleteMemoryObjects)(GLsizei, const GLuint*);
typedef void (APIENTRY *PFN_nrMemoryObjectParameteriv)(GLuint, GLenum, const GLint*);
typedef void (APIENTRY *PFN_nrImportMemoryWin32Handle)(GLuint, NrGLuint64, GLenum, void*);
typedef void (APIENTRY *PFN_nrTexStorageMem2D)(GLenum, GLsizei, GLenum, GLsizei, GLsizei, GLuint, NrGLuint64);
typedef void (APIENTRY *PFN_nrGenSemaphores)(GLsizei, GLuint*);
typedef void (APIENTRY *PFN_nrDeleteSemaphores)(GLsizei, const GLuint*);
typedef void (APIENTRY *PFN_nrImportSemaphoreWin32Handle)(GLuint, GLenum, void*);
typedef void (APIENTRY *PFN_nrSemaphoreParameterui64v)(GLuint, GLenum, const NrGLuint64*);
typedef void (APIENTRY *PFN_nrSignalSemaphore)(GLuint, GLuint, const GLuint*, GLuint, const GLuint*, const GLenum*);
typedef void (APIENTRY *PFN_nrWaitSemaphore)(GLuint, GLuint, const GLuint*, GLuint, const GLuint*, const GLenum*);
static PFN_nrCreateMemoryObjects       nrCreateMemoryObjects;
static PFN_nrDeleteMemoryObjects       nrDeleteMemoryObjects;
static PFN_nrMemoryObjectParameteriv   nrMemoryObjectParameteriv;
static PFN_nrImportMemoryWin32Handle   nrImportMemoryWin32Handle;
static PFN_nrTexStorageMem2D           nrTexStorageMem2D;
static PFN_nrGenSemaphores             nrGenSemaphores;
static PFN_nrDeleteSemaphores          nrDeleteSemaphores;
static PFN_nrImportSemaphoreWin32Handle nrImportSemaphoreWin32Handle;
static PFN_nrSemaphoreParameterui64v   nrSemaphoreParameterui64v;
static PFN_nrSignalSemaphore           nrSignalSemaphore;
static PFN_nrWaitSemaphore             nrWaitSemaphore;

static bool NrLoadGl() {
    if (nrWaitSemaphore) return true;
#define NRGL(v, n) v = (decltype(v))wglGetProcAddress(n)
    NRGL(nrCreateMemoryObjects, "glCreateMemoryObjectsEXT");
    NRGL(nrDeleteMemoryObjects, "glDeleteMemoryObjectsEXT");
    NRGL(nrMemoryObjectParameteriv, "glMemoryObjectParameterivEXT");
    NRGL(nrImportMemoryWin32Handle, "glImportMemoryWin32HandleEXT");
    NRGL(nrTexStorageMem2D, "glTexStorageMem2DEXT");
    NRGL(nrGenSemaphores, "glGenSemaphoresEXT");
    NRGL(nrDeleteSemaphores, "glDeleteSemaphoresEXT");
    NRGL(nrImportSemaphoreWin32Handle, "glImportSemaphoreWin32HandleEXT");
    NRGL(nrSemaphoreParameterui64v, "glSemaphoreParameterui64vEXT");
    NRGL(nrSignalSemaphore, "glSignalSemaphoreEXT");
    NRGL(nrWaitSemaphore, "glWaitSemaphoreEXT");
#undef NRGL
    return nrCreateMemoryObjects && nrDeleteMemoryObjects && nrMemoryObjectParameteriv && nrImportMemoryWin32Handle &&
           nrTexStorageMem2D && nrGenSemaphores && nrDeleteSemaphores && nrImportSemaphoreWin32Handle &&
           nrSemaphoreParameterui64v && nrSignalSemaphore && nrWaitSemaphore;
}

// runtime
static HMODULE         g_nrMod;
static PFN_NrInitExt12 nrInit;
static PFN_Create12    nrCreate;
static PFN_Eval12      nrEval;
static PFN_Release     nrRelease;
static PFN_Shutdown12  nrShutdown;
static PFN_AllocParams nrAlloc;      // from the NGX core, D3D12 flavour
static PFN_DestroyParams nrDestroy;
static PFN_Shutdown12  nrCoreShutdown;
static bool            g_nrReady, g_nrTried, g_nrCoreInit;
static char            g_nrDiag[512] = "DLSS 5 not loaded";
static char            g_nrVer[64]   = "-";
static HMODULE         g_selfMod;
static void**          g_gmfnIat;
static void*           g_gmfnOrig;

// settings
static int             g_nrStage, g_nrPasses = 1, g_nrStyle, g_nrPreset;
static float           g_nrIntensity = 1.f, g_nrTone = 1.f, g_nrStructure = 1.f;

// D3D12
static ID3D12Device*              g_nrDev;
static ID3D12CommandQueue*        g_nrQueue;
static ID3D12CommandAllocator*    g_nrAlloc[NR_ALLOCS];
static UINT64                     g_nrAllocFence[NR_ALLOCS];
static UINT                       g_nrAllocIdx;
static ID3D12GraphicsCommandList* g_nrCl;
static ID3D12Fence*               g_nrFence;
static HANDLE                     g_nrFenceShared, g_nrFenceEvent;
static UINT64                     g_nrFenceVal;

// features
static NgxHandle*     g_nrFeat[NR_MAX_PASSES];
static NgxParameter*  g_nrPar[NR_MAX_PASSES];
static bool           g_nrFresh[NR_MAX_PASSES];
static UINT           g_nrW, g_nrH;
static int            g_nrFeatPreset = -1;
static int            g_nrFails;
static double         g_nrMs;
// GPU time of the DLSS 5 work (timestamps around the command list, read back one frame later) and VRAM use
static ID3D12QueryHeap* g_nrQh;
static ID3D12Resource*  g_nrRb;
static UINT64           g_nrTsFreq;
static bool             g_nrTsPending[NR_ALLOCS];
static double           g_nrGpuMs;
static IDXGIAdapter3*   g_nrAdapter;

// shared work textures: color (in place), depth, motion; plus the private copy the runtime reads
static ID3D12Resource* g_nrRes[NR_SLOTS];
static HANDLE          g_nrResShared[NR_SLOTS];
static GLuint          g_nrMem[NR_SLOTS], g_nrGl[NR_SLOTS], g_nrSem;
static ID3D12Resource* g_nrIn;
static UINT            g_nrSlotW, g_nrSlotH;

static DWORD WINAPI NrGetModuleFileNameW(HMODULE m, LPWSTR out, DWORD n) {
    if (m == g_selfMod && out && n) {
        static const wchar_t id[] = L"nvngx.dll";
        const DWORD len = (DWORD)(sizeof(id) / sizeof(wchar_t) - 1);
        if (len >= n) { out[0] = 0; SetLastError(ERROR_INSUFFICIENT_BUFFER); return n; }
        memcpy(out, id, sizeof(id));
        return len;
    }
    return ((PFN_GetModuleFileNameW)g_gmfnOrig)(m, out, n);
}

static void** FindImport(HMODULE mod, const char* name) {
    BYTE* img = (BYTE*)mod;
    auto* dos = (IMAGE_DOS_HEADER*)img;
    if (dos->e_magic != IMAGE_DOS_SIGNATURE) return nullptr;
    auto* nt = (IMAGE_NT_HEADERS*)(img + dos->e_lfanew);
    if (nt->Signature != IMAGE_NT_SIGNATURE) return nullptr;
    const DWORD size = nt->OptionalHeader.SizeOfImage;
    auto& dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    if (!dir.VirtualAddress || dir.VirtualAddress >= size) return nullptr;
    for (auto* d = (IMAGE_IMPORT_DESCRIPTOR*)(img + dir.VirtualAddress); d->Name; ++d) {
        if (!d->OriginalFirstThunk || d->OriginalFirstThunk >= size || !d->FirstThunk || d->FirstThunk >= size) continue;
        auto* names = (IMAGE_THUNK_DATA*)(img + d->OriginalFirstThunk);
        auto* addrs = (IMAGE_THUNK_DATA*)(img + d->FirstThunk);
        for (; names->u1.AddressOfData; ++names, ++addrs) {
            if (IMAGE_SNAP_BY_ORDINAL(names->u1.Ordinal) || names->u1.AddressOfData >= size) continue;
            auto* ibn = (IMAGE_IMPORT_BY_NAME*)(img + names->u1.AddressOfData);
            if (strcmp((const char*)ibn->Name, name) == 0) return (void**)&addrs->u1.Function;
        }
    }
    return nullptr;
}

static bool PatchIat(void** slot, void* value) {
    DWORD old = 0;
    if (!VirtualProtect(slot, sizeof(void*), PAGE_READWRITE, &old)) return false;
    *slot = value;
    VirtualProtect(slot, sizeof(void*), old, &old);
    FlushInstructionCache(GetCurrentProcess(), slot, sizeof(void*));
    return true;
}

static NGXResult NrScalingRatio(NgxParameter* p) {
    if (p) p->Set("DLSSNR.ScalingRatio", 1.f);
    return 1u;
}

template <class T> static void NrSafeRelease(T*& p) { if (p) { p->Release(); p = nullptr; } }

static void NrWaitIdle() {
    if (!g_nrQueue || !g_nrFence) return;
    g_nrFenceVal++;
    g_nrQueue->Signal(g_nrFence, g_nrFenceVal);
    if (g_nrFence->GetCompletedValue() < g_nrFenceVal) {
        g_nrFence->SetEventOnCompletion(g_nrFenceVal, g_nrFenceEvent);
        WaitForSingleObject(g_nrFenceEvent, 5000);
    }
}

static void NrReleaseFeatures() {
    if (!g_nrDev) return;
    NrWaitIdle();
    for (int i = 0; i < NR_MAX_PASSES; i++) {
        if (g_nrFeat[i] && nrRelease) nrRelease(g_nrFeat[i]);
        g_nrFeat[i] = nullptr;
        if (g_nrPar[i] && nrDestroy) nrDestroy(g_nrPar[i]);
        g_nrPar[i] = nullptr;
    }
    g_nrW = g_nrH = 0;
}

static void NrReleaseSlots() {
    NrWaitIdle();
    bool gl = wglGetCurrentContext() != nullptr;
    if (gl) {
        if (g_nrGl[0]) glDeleteTextures(NR_SLOTS, g_nrGl);
        if (g_nrMem[0] && nrDeleteMemoryObjects) nrDeleteMemoryObjects(NR_SLOTS, g_nrMem);
    }
    for (int i = 0; i < NR_SLOTS; i++) {
        g_nrGl[i] = 0; g_nrMem[i] = 0;
        if (g_nrResShared[i]) { CloseHandle(g_nrResShared[i]); g_nrResShared[i] = nullptr; }
        NrSafeRelease(g_nrRes[i]);
    }
    NrSafeRelease(g_nrIn);
    g_nrSlotW = g_nrSlotH = 0;
}

static void NrUnload() {
    NrReleaseFeatures();
    NrReleaseSlots();
    if (g_nrSem && nrDeleteSemaphores && wglGetCurrentContext()) nrDeleteSemaphores(1, &g_nrSem);
    g_nrSem = 0;
    if (g_nrMod && nrShutdown && g_nrDev) nrShutdown(g_nrDev);
    if (g_nrCoreInit && nrCoreShutdown && g_nrDev) nrCoreShutdown(g_nrDev);
    g_nrCoreInit = false;
    if (g_gmfnIat) { PatchIat(g_gmfnIat, g_gmfnOrig); g_gmfnIat = nullptr; }
    NrSafeRelease(g_nrCl);
    NrSafeRelease(g_nrQh); NrSafeRelease(g_nrRb); NrSafeRelease(g_nrAdapter);
    for (auto& p : g_nrTsPending) p = false;
    for (auto& a : g_nrAlloc) NrSafeRelease(a);
    NrSafeRelease(g_nrQueue);
    NrSafeRelease(g_nrFence);
    if (g_nrFenceShared) { CloseHandle(g_nrFenceShared); g_nrFenceShared = nullptr; }
    if (g_nrFenceEvent) { CloseHandle(g_nrFenceEvent); g_nrFenceEvent = nullptr; }
    NrSafeRelease(g_nrDev);
    // the runtime is not unloaded: CUDA state inside it does not survive FreeLibrary reliably
    g_nrReady = false;
}

static bool NrCreateDevice() {
    IDXGIFactory1* fac = nullptr;
    if (FAILED(CreateDXGIFactory1(__uuidof(IDXGIFactory1), (void**)&fac))) return false;
    IDXGIAdapter1* a = nullptr; IDXGIAdapter1* nv = nullptr;
    for (UINT i = 0; fac->EnumAdapters1(i, &a) != DXGI_ERROR_NOT_FOUND; i++) {
        DXGI_ADAPTER_DESC1 d; a->GetDesc1(&d);
        if (d.VendorId == 0x10DE && !nv) nv = a; else a->Release();
    }
    fac->Release();
    if (!nv) { strcpy_s(g_nrDiag, "DLSS 5: no NVIDIA adapter"); return false; }
    HRESULT hr = D3D12CreateDevice(nv, D3D_FEATURE_LEVEL_12_0, __uuidof(ID3D12Device), (void**)&g_nrDev);
    nv->QueryInterface(__uuidof(IDXGIAdapter3), (void**)&g_nrAdapter);
    nv->Release();
    if (FAILED(hr)) { snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: D3D12CreateDevice failed 0x%08X", (unsigned)hr); return false; }
    D3D12_COMMAND_QUEUE_DESC qd = {}; qd.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
    if (FAILED(g_nrDev->CreateCommandQueue(&qd, __uuidof(ID3D12CommandQueue), (void**)&g_nrQueue))) { strcpy_s(g_nrDiag, "DLSS 5: command queue failed"); return false; }
    for (auto& al : g_nrAlloc)
        if (FAILED(g_nrDev->CreateCommandAllocator(D3D12_COMMAND_LIST_TYPE_DIRECT, __uuidof(ID3D12CommandAllocator), (void**)&al))) { strcpy_s(g_nrDiag, "DLSS 5: allocator failed"); return false; }
    if (FAILED(g_nrDev->CreateCommandList(0, D3D12_COMMAND_LIST_TYPE_DIRECT, g_nrAlloc[0], nullptr, __uuidof(ID3D12GraphicsCommandList), (void**)&g_nrCl))) { strcpy_s(g_nrDiag, "DLSS 5: command list failed"); return false; }
    g_nrCl->Close();
    if (FAILED(g_nrDev->CreateFence(0, D3D12_FENCE_FLAG_SHARED, __uuidof(ID3D12Fence), (void**)&g_nrFence)) ||
        FAILED(g_nrDev->CreateSharedHandle(g_nrFence, nullptr, GENERIC_ALL, nullptr, &g_nrFenceShared))) { strcpy_s(g_nrDiag, "DLSS 5: shared fence failed"); return false; }
    g_nrFenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    // timestamps are optional: without them the UI shows no GPU time
    D3D12_QUERY_HEAP_DESC qh = {}; qh.Type = D3D12_QUERY_HEAP_TYPE_TIMESTAMP; qh.Count = 2 * NR_ALLOCS;
    D3D12_HEAP_PROPERTIES rp = {}; rp.Type = D3D12_HEAP_TYPE_READBACK;
    D3D12_RESOURCE_DESC rd = {};
    rd.Dimension = D3D12_RESOURCE_DIMENSION_BUFFER; rd.Width = 2 * NR_ALLOCS * sizeof(UINT64);
    rd.Height = 1; rd.DepthOrArraySize = 1; rd.MipLevels = 1; rd.SampleDesc.Count = 1; rd.Layout = D3D12_TEXTURE_LAYOUT_ROW_MAJOR;
    if (FAILED(g_nrQueue->GetTimestampFrequency(&g_nrTsFreq)) ||
        FAILED(g_nrDev->CreateQueryHeap(&qh, __uuidof(ID3D12QueryHeap), (void**)&g_nrQh)) ||
        FAILED(g_nrDev->CreateCommittedResource(&rp, D3D12_HEAP_FLAG_NONE, &rd, D3D12_RESOURCE_STATE_COPY_DEST, nullptr,
                                                __uuidof(ID3D12Resource), (void**)&g_nrRb))) {
        NrSafeRelease(g_nrQh); NrSafeRelease(g_nrRb); g_nrTsFreq = 0;
    }
    return true;
}

static bool NrLoad(const std::wstring& path) {
    if (g_nrReady) return true;
    if (g_nrTried) return false;           // one attempt per game start (a failed load can leave CUDA state behind)
    g_nrTried = true;
    if (!g_ngxOk || !g_ngxCore) { strcpy_s(g_nrDiag, "DLSS 5: DLSS itself is not initialised"); return false; }
    if (GetFileAttributesW(path.c_str()) == INVALID_FILE_ATTRIBUTES) { strcpy_s(g_nrDiag, "DLSS 5: nvngx_dlssnr.dll not found"); return false; }
    if (!wglGetCurrentContext() || !NrLoadGl()) { strcpy_s(g_nrDiag, "DLSS 5: GL_EXT_memory_object_win32 / semaphore_win32 unavailable"); return false; }
    VersionString(FileVersion(path.c_str()), g_nrVer, sizeof(g_nrVer));

    // NGX core: D3D12 parameter blocks
    PFN_CoreInit12 coreInit = (PFN_CoreInit12)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D12_Init");
    nrAlloc        = (PFN_AllocParams)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D12_AllocateParameters");
    nrDestroy      = (PFN_DestroyParams)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D12_DestroyParameters");
    nrCoreShutdown = (PFN_Shutdown12)GetProcAddress(g_ngxCore, "NVSDK_NGX_D3D12_Shutdown1");
    if (!coreInit || !nrAlloc || !nrDestroy) { strcpy_s(g_nrDiag, "DLSS 5: NGX core has no D3D12 entry points"); return false; }

    if (!NrCreateDevice()) { NrUnload(); return false; }
    NGXResult r = coreInit(0x876232cULL, g_cache, g_nrDev, NGX_API_VERSION);
    if (!NgxOk(r)) { snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: NGX core D3D12 init failed 0x%08X", r); NrUnload(); return false; }
    g_nrCoreInit = true;

    g_nrMod = LoadLibraryExW(path.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    if (!g_nrMod) { snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: cannot load nvngx_dlssnr.dll (error %lu)", GetLastError()); NrUnload(); return false; }
    nrInit     = (PFN_NrInitExt12)GetProcAddress(g_nrMod, "NVSDK_NGX_D3D12_Init_Ext");
    nrCreate   = (PFN_Create12)GetProcAddress(g_nrMod, "NVSDK_NGX_D3D12_CreateFeature");
    nrEval     = (PFN_Eval12)GetProcAddress(g_nrMod, "NVSDK_NGX_D3D12_EvaluateFeature");
    nrRelease  = (PFN_Release)GetProcAddress(g_nrMod, "NVSDK_NGX_D3D12_ReleaseFeature");
    nrShutdown = (PFN_Shutdown12)GetProcAddress(g_nrMod, "NVSDK_NGX_D3D12_Shutdown1");
    if (!nrInit || !nrCreate || !nrEval || !nrRelease) { strcpy_s(g_nrDiag, "DLSS 5: the file has no D3D12 entry points (not a DLSS 5 runtime?)"); NrUnload(); return false; }
    // the runtime checks that it is called from nvngx.dll
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                       (LPCWSTR)&NrGetModuleFileNameW, &g_selfMod);
    g_gmfnIat = FindImport(g_nrMod, "GetModuleFileNameW");
    if (g_gmfnIat) { g_gmfnOrig = *g_gmfnIat; if (!PatchIat(g_gmfnIat, (void*)&NrGetModuleFileNameW)) g_gmfnIat = nullptr; }
    std::wstring dir = path.substr(0, path.find_last_of(L"\\/"));
    r = nrInit(0x876232cULL, dir.c_str(), g_nrDev, NGX_API_VERSION, nullptr);
    if (!NgxOk(r)) {
        snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: init failed 0x%08X%s", r,
                 r == 0xBAD00001u ? " (not supported: wrong build for this GPU?)" : "");
        NrUnload();
        return false;
    }
    g_nrReady = true;
    snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5 %s loaded (D3D12)%s", g_nrVer, g_gmfnIat ? "" : ", no caller hook");
    return true;
}

static ID3D12Resource* NrTex(UINT w, UINT h, DXGI_FORMAT f, D3D12_RESOURCE_FLAGS flags, D3D12_HEAP_FLAGS heap, D3D12_RESOURCE_STATES st, UINT64* size) {
    D3D12_HEAP_PROPERTIES hp = {}; hp.Type = D3D12_HEAP_TYPE_DEFAULT;
    D3D12_RESOURCE_DESC d = {};
    d.Dimension = D3D12_RESOURCE_DIMENSION_TEXTURE2D;
    d.Width = w; d.Height = h; d.DepthOrArraySize = 1; d.MipLevels = 1; d.Format = f;
    d.SampleDesc.Count = 1; d.Layout = D3D12_TEXTURE_LAYOUT_UNKNOWN; d.Flags = flags;
    ID3D12Resource* r = nullptr;
    if (FAILED(g_nrDev->CreateCommittedResource(&hp, heap, &d, st, nullptr, __uuidof(ID3D12Resource), (void**)&r))) return nullptr;
    if (size) *size = g_nrDev->GetResourceAllocationInfo(0, 1, &d).SizeInBytes;
    return r;
}

static bool NrSlots(UINT w, UINT h) {
    if (g_nrRes[0] && g_nrSlotW == w && g_nrSlotH == h) return true;
    NrReleaseSlots();
    const DXGI_FORMAT fmt[NR_SLOTS] = { DXGI_FORMAT_R8G8B8A8_UNORM, DXGI_FORMAT_R32_FLOAT, DXGI_FORMAT_R16G16_FLOAT };
    const GLenum glFmt[NR_SLOTS] = { 0x8058 /*GL_RGBA8*/, 0x822E /*GL_R32F*/, 0x822F /*GL_RG16F*/ };
    const D3D12_RESOURCE_FLAGS base = D3D12_RESOURCE_FLAG_ALLOW_RENDER_TARGET | D3D12_RESOURCE_FLAG_ALLOW_SIMULTANEOUS_ACCESS;
    while (glGetError() != GL_NO_ERROR) {}
    nrCreateMemoryObjects(NR_SLOTS, g_nrMem);
    glGenTextures(NR_SLOTS, g_nrGl);
    for (int i = 0; i < NR_SLOTS; i++) {
        UINT64 size = 0;
        D3D12_RESOURCE_FLAGS fl = i == 0 ? (base | D3D12_RESOURCE_FLAG_ALLOW_UNORDERED_ACCESS) : base;
        g_nrRes[i] = NrTex(w, h, fmt[i], fl, D3D12_HEAP_FLAG_SHARED, D3D12_RESOURCE_STATE_COMMON, &size);
        if (!g_nrRes[i] || FAILED(g_nrDev->CreateSharedHandle(g_nrRes[i], nullptr, GENERIC_ALL, nullptr, &g_nrResShared[i]))) {
            snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: shared texture %d failed", i); NrReleaseSlots(); return false;
        }
        GLint dedicated = GL_TRUE;
        nrMemoryObjectParameteriv(g_nrMem[i], NR_GL_DEDICATED_MEMORY_OBJECT_EXT, &dedicated);
        nrImportMemoryWin32Handle(g_nrMem[i], size, NR_GL_HANDLE_TYPE_D3D12_RESOURCE_EXT, g_nrResShared[i]);
        glBindTexture(GL_TEXTURE_2D, g_nrGl[i]);
        nrTexStorageMem2D(GL_TEXTURE_2D, 1, glFmt[i], (GLsizei)w, (GLsizei)h, g_nrMem[i], 0);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    }
    glBindTexture(GL_TEXTURE_2D, 0);
    g_nrIn = NrTex(w, h, DXGI_FORMAT_R8G8B8A8_UNORM, D3D12_RESOURCE_FLAG_NONE, D3D12_HEAP_FLAG_NONE, D3D12_RESOURCE_STATE_COPY_DEST, nullptr);
    if (!g_nrIn) { strcpy_s(g_nrDiag, "DLSS 5: texture allocation failed"); NrReleaseSlots(); return false; }
    if (!g_nrSem) {
        nrGenSemaphores(1, &g_nrSem);
        nrImportSemaphoreWin32Handle(g_nrSem, NR_GL_HANDLE_TYPE_D3D12_FENCE_EXT, g_nrFenceShared);
    }
    GLenum err = glGetError();
    if (err != GL_NO_ERROR) { snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: GL interop import failed (GL error 0x%X)", err); NrReleaseSlots(); return false; }
    g_nrSlotW = w; g_nrSlotH = h;
    return true;
}

/** Records into g_nrCl (open). Creates missing features for the current size / passes / network. */
static bool NrEnsureFeatures(UINT w, UINT h) {
    if (g_nrW != w || g_nrH != h || g_nrFeatPreset != g_nrPreset) NrReleaseFeatures();
    g_nrW = w; g_nrH = h; g_nrFeatPreset = g_nrPreset;
    for (int i = 0; i < g_nrPasses; i++) {
        if (g_nrFeat[i]) continue;
        if (!g_nrPar[i] && (!NgxOk(nrAlloc(&g_nrPar[i])) || !g_nrPar[i])) { strcpy_s(g_nrDiag, "DLSS 5: parameter alloc failed"); return false; }
        NgxParameter* p = g_nrPar[i];
        p->Set("CreationNodeMask", 1u);
        p->Set("VisibilityNodeMask", 1u);
        p->Set("Width", w);  p->Set("Height", h);
        p->Set("OutWidth", w); p->Set("OutHeight", h);
        p->Set("DLSSNR.Width", w);        p->Set("DLSSNR.Height", h);
        p->Set("DLSSNR.InputWidth", w);   p->Set("DLSSNR.InputHeight", h);
        p->Set("DLSSNR.OutputWidth", w);  p->Set("DLSSNR.OutputHeight", h);
        p->Set("DLSSNR.Output.Width", w); p->Set("DLSSNR.Output.Height", h);
        p->Set("DLSSNR.Hint.Render.Preset", (unsigned)g_nrPreset);
        p->Set("PerfQualityValue", 2);
        p->Set("DLSSNRComputeScalingRatioCallback", (void*)&NrScalingRatio);
        p->Set("DLSSNR.ScalingRatio", 1.f);
        p->Set("DLSSNR.Scale", 1.f);
        p->Set("DLSSNR.Upscaling", 0);
        NGXResult r = nrCreate(g_nrCl, NR_FEATURE, p, &g_nrFeat[i]);
        if (!NgxOk(r) || !g_nrFeat[i]) {
            g_nrFeat[i] = nullptr;
            snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: CreateFeature failed 0x%08X (%ux%u, pass %d)", r, w, h, i + 1);
            g_nrFails++;
            return false;
        }
        g_nrFresh[i] = true;
    }
    return true;
}

static void NrSubrect(NgxParameter* p, const char* name, UINT w, UINT h) {
    char k[64];
    snprintf(k, sizeof(k), "DLSSNR.%sSubrectBaseX", name);  p->Set(k, 0u);
    snprintf(k, sizeof(k), "DLSSNR.%sSubrectBaseY", name);  p->Set(k, 0u);
    snprintf(k, sizeof(k), "DLSSNR.%sSubrectWidth", name);  p->Set(k, w);
    snprintf(k, sizeof(k), "DLSSNR.%sSubrectHeight", name); p->Set(k, h);
}

static void NrBarrier(ID3D12Resource* r, D3D12_RESOURCE_STATES from, D3D12_RESOURCE_STATES to) {
    if (from == to) return;
    D3D12_RESOURCE_BARRIER b = {};
    b.Type = D3D12_RESOURCE_BARRIER_TYPE_TRANSITION;
    b.Transition.pResource = r;
    b.Transition.Subresource = D3D12_RESOURCE_BARRIER_ALL_SUBRESOURCES;
    b.Transition.StateBefore = from;
    b.Transition.StateAfter = to;
    g_nrCl->ResourceBarrier(1, &b);
}

/** Records every pass on the open command list; color is read and written in place. */
static bool NrRecord(UINT w, UINT h, float jx, float jy, float mvx, float mvy, bool reset) {
    ID3D12Resource* color = g_nrRes[0];
    const D3D12_RESOURCE_STATES SRV = D3D12_RESOURCE_STATE_NON_PIXEL_SHADER_RESOURCE | D3D12_RESOURCE_STATE_PIXEL_SHADER_RESOURCE;
    NrBarrier(g_nrRes[1], D3D12_RESOURCE_STATE_COMMON, SRV);
    NrBarrier(g_nrRes[2], D3D12_RESOURCE_STATE_COMMON, SRV);
    D3D12_RESOURCE_STATES colorState = D3D12_RESOURCE_STATE_COMMON;
    bool ok = true;
    for (int i = 0; i < g_nrPasses && ok; i++) {
        NrBarrier(color, colorState, D3D12_RESOURCE_STATE_COPY_SOURCE);
        g_nrCl->CopyResource(g_nrIn, color);
        NrBarrier(color, D3D12_RESOURCE_STATE_COPY_SOURCE, D3D12_RESOURCE_STATE_UNORDERED_ACCESS);
        colorState = D3D12_RESOURCE_STATE_UNORDERED_ACCESS;
        NrBarrier(g_nrIn, D3D12_RESOURCE_STATE_COPY_DEST, SRV);
        NgxParameter* p = g_nrPar[i];
        p->Set("DLSSNR.Color", (ID3D12Resource*)g_nrIn);
        p->Set("DLSSNR.Output", (ID3D12Resource*)color);
        p->Set("DLSSNR.MVec", (ID3D12Resource*)g_nrRes[2]);
        p->Set("DLSSNR.Depth", (ID3D12Resource*)g_nrRes[1]);
        p->Set("DLSSNR.UI", (ID3D12Resource*)nullptr);
        p->Set("DLSSNR.UIAlpha", (ID3D12Resource*)nullptr);
        NrSubrect(p, "Color", w, h); NrSubrect(p, "Output", w, h);
        NrSubrect(p, "MVec", w, h);  NrSubrect(p, "Depth", w, h);
        p->Set("Jitter.Offset.X", jx);        p->Set("Jitter.Offset.Y", jy);
        p->Set("DLSSNR.JitterOffsetX", jx);   p->Set("DLSSNR.JitterOffsetY", jy);
        p->Set("DLSSNR.MVecScaleX", mvx);     p->Set("DLSSNR.MVecScaleY", mvy);
        p->Set("DLSSNR.DepthInverted", 0);
        p->Set("DLSSNR.Enabled", 1);
        p->Set("DLSSNR.Reset", (reset || g_nrFresh[i]) ? 1 : 0);
        p->Set("DLSSNR.Intensity", g_nrIntensity);
        p->Set("DLSSNR.LocalToneStrength", g_nrTone);
        p->Set("DLSSNR.GlobalToneStrength", g_nrTone);
        p->Set("DLSSNR.LocalStructureStrength", g_nrStructure);
        p->Set("DLSSNR.SkinStructureStrength", -1.f);   // follow structure
        p->Set("DLSSNR.UseAutoMask", 0);
        p->Set("DLSSNR.Style", (unsigned)g_nrStyle);
        p->Set("DLSSNR.UICorrection", 0);               // the HUD is drawn after this pass
        p->Set("DLSS.Indicator.Invert.X.Axis", 0);
        p->Set("DLSS.Indicator.Invert.Y.Axis", 0);
        NGXResult r = nrEval(g_nrCl, g_nrFeat[i], p, nullptr);
        g_nrFresh[i] = false;
        if (!NgxOk(r)) {
            snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5: evaluate failed 0x%08X (pass %d)", r, i + 1);
            g_nrFails++;
            ok = false;
        }
        NrBarrier(g_nrIn, SRV, D3D12_RESOURCE_STATE_COPY_DEST);
        if (i + 1 < g_nrPasses) {
            D3D12_RESOURCE_BARRIER u = {}; u.Type = D3D12_RESOURCE_BARRIER_TYPE_UAV; u.UAV.pResource = color;
            g_nrCl->ResourceBarrier(1, &u);
        }
    }
    NrBarrier(color, colorState, D3D12_RESOURCE_STATE_COMMON);
    NrBarrier(g_nrRes[1], SRV, D3D12_RESOURCE_STATE_COMMON);
    NrBarrier(g_nrRes[2], SRV, D3D12_RESOURCE_STATE_COMMON);
    return ok;
}

extern "C" {

/** @return 1 = loaded, 0 = failed (see nativeNrInfo). Needs the GL context current. */
JNIEXPORT jint JNICALL Java_dev_spdlss_NativeDlss_nativeNrLoad(JNIEnv* env, jclass, jstring jPath) {
    return NrLoad(JStr(env, jPath)) ? 1 : 0;
}

/** stage: 0 off, 1 before DLSS SR (render resolution), 2 after DLSS SR (output resolution). */
JNIEXPORT void JNICALL Java_dev_spdlss_NativeDlss_nativeNrConfigure(JNIEnv*, jclass, jint stage, jint passes,
        jint style, jint preset, jfloat intensity, jfloat tone, jfloat structure) {
    g_nrStage = (stage >= 0 && stage <= 2) ? stage : 0;
    int np = passes < 1 ? 1 : passes > NR_MAX_PASSES ? NR_MAX_PASSES : passes;
    if (np < g_nrPasses && g_nrDev) {   // drop the features of passes no longer used
        NrWaitIdle();
        for (int i = np; i < NR_MAX_PASSES; i++) if (g_nrFeat[i]) { nrRelease(g_nrFeat[i]); g_nrFeat[i] = nullptr; }
    }
    g_nrPasses = np;
    g_nrStyle = style < 0 ? 0 : style;
    g_nrPreset = preset < 0 ? 0 : preset;
    g_nrIntensity = intensity; g_nrTone = tone; g_nrStructure = structure;
    if (g_nrStage == 0) g_nrFails = 0;
}

/** GL ids of the work textures (color RGBA8, depth R32F, motion RG16F) sized w x h, or null. */
JNIEXPORT jintArray JNICALL Java_dev_spdlss_NativeDlss_nativeNrSlots(JNIEnv* env, jclass, jint w, jint h) {
    if (!g_nrReady || w <= 0 || h <= 0 || !NrSlots((UINT)w, (UINT)h)) return nullptr;
    jint ids[NR_SLOTS] = { (jint)g_nrGl[0], (jint)g_nrGl[1], (jint)g_nrGl[2] };
    jintArray arr = env->NewIntArray(NR_SLOTS);
    env->SetIntArrayRegion(arr, 0, NR_SLOTS, ids);
    return arr;
}

/**
 * Runs DLSS 5 in place on the work textures. GL must have finished writing them (the semaphore orders that);
 * when this returns, GL commands issued afterwards see the result. @return CPU microseconds, negative on failure.
 */
JNIEXPORT jlong JNICALL Java_dev_spdlss_NativeDlss_nativeNrEvaluate(JNIEnv*, jclass,
        jfloat jx, jfloat jy, jfloat mvx, jfloat mvy, jboolean reset) {
    if (!g_nrReady || !g_nrRes[0] || g_nrStage == 0) return -1;
    if (g_nrFails >= 30) return -4;
    LARGE_INTEGER t0, t1;
    QueryPerformanceCounter(&t0);
    GLenum layouts[NR_SLOTS] = { NR_GL_LAYOUT_GENERAL_EXT, NR_GL_LAYOUT_GENERAL_EXT, NR_GL_LAYOUT_GENERAL_EXT };

    // GL -> D3D12
    g_nrFenceVal++;
    nrSemaphoreParameterui64v(g_nrSem, NR_GL_D3D12_FENCE_VALUE_EXT, (const NrGLuint64*)&g_nrFenceVal);
    nrSignalSemaphore(g_nrSem, 0, nullptr, NR_SLOTS, g_nrGl, layouts);
    glFlush();
    g_nrQueue->Wait(g_nrFence, g_nrFenceVal);

    // a free allocator (normally long done: three frames in flight at most)
    UINT slot = g_nrAllocIdx++ % NR_ALLOCS;
    if (g_nrFence->GetCompletedValue() < g_nrAllocFence[slot]) {
        g_nrFence->SetEventOnCompletion(g_nrAllocFence[slot], g_nrFenceEvent);
        WaitForSingleObject(g_nrFenceEvent, 2000);
    }
    if (g_nrTsPending[slot] && g_nrRb && g_nrTsFreq) {
        D3D12_RANGE r = { slot * 2 * sizeof(UINT64), (slot * 2 + 2) * sizeof(UINT64) };
        UINT64* ts = nullptr;
        if (SUCCEEDED(g_nrRb->Map(0, &r, (void**)&ts)) && ts) {
            UINT64 a = ts[slot * 2], b = ts[slot * 2 + 1];
            if (b > a) {
                double ms = (double)(b - a) * 1000.0 / (double)g_nrTsFreq;
                g_nrGpuMs = g_nrGpuMs == 0 ? ms : g_nrGpuMs + (ms - g_nrGpuMs) * 0.1;
            }
            D3D12_RANGE none = { 0, 0 };
            g_nrRb->Unmap(0, &none);
        }
        g_nrTsPending[slot] = false;
    }
    g_nrAlloc[slot]->Reset();
    g_nrCl->Reset(g_nrAlloc[slot], nullptr);
    if (g_nrQh) g_nrCl->EndQuery(g_nrQh, D3D12_QUERY_TYPE_TIMESTAMP, slot * 2);
    bool ok = NrEnsureFeatures(g_nrSlotW, g_nrSlotH) &&
              NrRecord(g_nrSlotW, g_nrSlotH, jx, jy, mvx, mvy, reset != 0);
    if (g_nrQh) {
        g_nrCl->EndQuery(g_nrQh, D3D12_QUERY_TYPE_TIMESTAMP, slot * 2 + 1);
        g_nrCl->ResolveQueryData(g_nrQh, D3D12_QUERY_TYPE_TIMESTAMP, slot * 2, 2, g_nrRb, slot * 2 * sizeof(UINT64));
        g_nrTsPending[slot] = ok;
    }
    g_nrCl->Close();
    ID3D12CommandList* lists[] = { g_nrCl };
    g_nrQueue->ExecuteCommandLists(1, lists);

    // D3D12 -> GL
    g_nrFenceVal++;
    g_nrQueue->Signal(g_nrFence, g_nrFenceVal);
    g_nrAllocFence[slot] = g_nrFenceVal;
    nrSemaphoreParameterui64v(g_nrSem, NR_GL_D3D12_FENCE_VALUE_EXT, (const NrGLuint64*)&g_nrFenceVal);
    nrWaitSemaphore(g_nrSem, 0, nullptr, NR_SLOTS, g_nrGl, layouts);

    if (!ok) return -3;
    QueryPerformanceCounter(&t1);
    g_nrMs = (t1.QuadPart - t0.QuadPart) * 1000.0 / g_qpf.QuadPart;
    g_nrFails = 0;
    snprintf(g_nrDiag, sizeof(g_nrDiag), "DLSS 5 %s: %ux%u, %s upscaling, %d pass(es)", g_nrVer, g_nrSlotW, g_nrSlotH,
             g_nrStage == 1 ? "before" : "after", g_nrPasses);
    return (jlong)((t1.QuadPart - t0.QuadPart) * 1000000LL / g_qpf.QuadPart);
}

/** [0] status text, [1] runtime version, [2] CPU submit time in ms, [3] GPU time in ms, [4] VRAM "used/budget" in MB. */
JNIEXPORT jobjectArray JNICALL Java_dev_spdlss_NativeDlss_nativeNrInfo(JNIEnv* env, jclass) {
    char ms[32]; snprintf(ms, sizeof(ms), "%.2f", g_nrMs);
    char gpu[32]; snprintf(gpu, sizeof(gpu), "%.2f", g_nrGpuMs);
    char vram[48] = "";
    DXGI_QUERY_VIDEO_MEMORY_INFO mi = {};
    if (g_nrAdapter && SUCCEEDED(g_nrAdapter->QueryVideoMemoryInfo(0, DXGI_MEMORY_SEGMENT_GROUP_LOCAL, &mi)))
        snprintf(vram, sizeof(vram), "%llu/%llu", mi.CurrentUsage >> 20, mi.Budget >> 20);
    const char* v[5] = { g_nrDiag, g_nrVer, ms, gpu, vram };
    jobjectArray arr = env->NewObjectArray(5, env->FindClass("java/lang/String"), nullptr);
    for (int i = 0; i < 5; i++) env->SetObjectArrayElement(arr, i, env->NewStringUTF(v[i]));
    return arr;
}

} // extern "C"
