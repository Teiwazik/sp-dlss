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
#include <dxgi.h>
#include <jni.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <wchar.h>
#include <string>
#include <vector>

#pragma comment(lib, "opengl32.lib")
#pragma comment(lib, "d3d11.lib")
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
static ID3D11Texture2D* g_d3d[4];      // color, depth, motion, output
static HANDLE           g_obj[4];
static GLuint           g_gl[4];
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
static void ReleaseSession() {
    bool gl = wglGetCurrentContext() != nullptr;
    if (gl) glFlush();
    if (g_interop && g_lockedGL && gl) { pDXUnlock(g_interop, 4, g_obj); g_lockedGL = false; }
    for (int i = 0; i < 4; i++) {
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
    for (int i = 0; i < 4; i++) if (!g_d3d[i]) { strcpy_s(g_diag, "D3D11 texture allocation failed"); ReleaseSession(); return nullptr; }

    if (!CreateFeature(g_rw, g_rh, g_ow, g_oh, quality, preset, flags)) { ReleaseSession(); return nullptr; }
    int q = (quality < 0 || quality > 5) ? 2 : quality;
    unsigned int p = (preset > 0 && preset < 32) ? (unsigned)preset : 0u;

    glGenTextures(4, g_gl);
    for (int i = 0; i < 4; i++) {
        g_obj[i] = pDXRegister(g_interop, g_d3d[i], g_gl[i], GL_TEXTURE_2D, WGL_ACCESS_READ_WRITE_NV);
        if (!g_obj[i]) { snprintf(g_diag, sizeof(g_diag), "wglDXRegisterObjectNV failed (slot %d)", i); ReleaseSession(); return nullptr; }
    }
    if (pDXLock(g_interop, 4, g_obj)) {
        g_lockedGL = true;
        for (int i = 0; i < 4; i++) {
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
    jint ids[4] = { (jint)g_gl[0], (jint)g_gl[1], (jint)g_gl[2], (jint)g_gl[3] };
    jintArray arr = env->NewIntArray(4);
    env->SetIntArrayRegion(arr, 0, 4, ids);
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
        if (!pDXUnlock(g_interop, 4, g_obj)) return -2;
        g_lockedGL = false;
    }
    g_params->Set("Color", (ID3D11Resource*)g_d3d[0]);
    g_params->Set("Depth", (ID3D11Resource*)g_d3d[1]);
    g_params->Set("MotionVectors", (ID3D11Resource*)g_d3d[2]);
    g_params->Set("Output", (ID3D11Resource*)g_d3d[3]);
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
    if (pDXLock(g_interop, 4, g_obj)) g_lockedGL = true;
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
    if (g_interop && pDXClose) { pDXClose(g_interop); g_interop = nullptr; }
    if (g_params && ngxDestroy) { ngxDestroy(g_params); g_params = nullptr; }
    if (ngxShutdown1 && g_dev) ngxShutdown1(g_dev);
    if (g_ctx) { g_ctx->Release(); g_ctx = nullptr; }
    if (g_dev) { g_dev->Release(); g_dev = nullptr; }
    g_ngxOk = false;
}

} // extern "C"
