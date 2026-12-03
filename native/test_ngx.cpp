// Standalone NGX stress test (no GL): create -> evaluate -> release textures -> next preset.
#include "spdlss.cpp"
int wmain(int argc, wchar_t** argv) {
    wchar_t tmp[MAX_PATH]; GetTempPathW(MAX_PATH, tmp); wcscat_s(tmp, L"spdlss_ngx_test");
    int r = InitCore(tmp, argc > 1 ? argv[1] : L"");
    printf("init=%d diag=%s\n", r, g_diag);
    if (r != 1) return 1;
    int presets[] = {5, 6, 10, 11, 12, 13, 0, 11, 5, 13, 11, 6, 12, 10};
    for (int i = 0; i < (int)(sizeof(presets) / sizeof(int)); i++) {
        UINT rw = 1707, rh = 961, ow = 2560, oh = 1441;
        const UINT srt = D3D11_BIND_SHADER_RESOURCE | D3D11_BIND_RENDER_TARGET;
        g_d3d[0] = MakeTex(rw, rh, DXGI_FORMAT_R8G8B8A8_UNORM, srt);
        g_d3d[1] = MakeTex(rw, rh, DXGI_FORMAT_R32_FLOAT, srt);
        g_d3d[2] = MakeTex(rw, rh, DXGI_FORMAT_R16G16_FLOAT, srt);
        g_d3d[3] = MakeTex(ow, oh, DXGI_FORMAT_R8G8B8A8_UNORM, srt | D3D11_BIND_UNORDERED_ACCESS);
        bool ok = CreateFeature(rw, rh, ow, oh, 2, presets[i], 2);
        long long evalUs = -1;
        if (ok) {
            g_rw = rw; g_rh = rh;
            for (int k = 0; k < 30; k++) {
                LARGE_INTEGER t0, t1; QueryPerformanceCounter(&t0);
                g_params->Set("Color", (ID3D11Resource*)g_d3d[0]);
                g_params->Set("Depth", (ID3D11Resource*)g_d3d[1]);
                g_params->Set("MotionVectors", (ID3D11Resource*)g_d3d[2]);
                g_params->Set("Output", (ID3D11Resource*)g_d3d[3]);
                g_params->Set("Jitter.Offset.X", 0.1f); g_params->Set("Jitter.Offset.Y", -0.2f);
                g_params->Set("MV.Scale.X", (float)rw); g_params->Set("MV.Scale.Y", (float)rh);
                g_params->Set("Reset", k == 0 ? 1 : 0);
                g_params->Set("PreExposure", 1.0f);
                g_params->Set("FrameTimeDeltaInMsec", 11.0f);
                g_params->Set("DLSS.Render.Subrect.Dimensions.Width", rw);
                g_params->Set("DLSS.Render.Subrect.Dimensions.Height", rh);
                NGXResult er = ngxEval(g_ctx, g_feature, g_params, nullptr);
                g_ctx->Flush();
                QueryPerformanceCounter(&t1);
                if (!NgxOk(er)) { printf("  eval fail 0x%08X\n", er); break; }
                evalUs = (t1.QuadPart - t0.QuadPart) * 1000000LL / g_qpf.QuadPart;
            }
        }
        printf("preset %2d -> %s eval=%lldus %s\n", presets[i], ok ? "ok" : "FAIL", evalUs, ok ? "" : g_diag);
        fflush(stdout);
        if (ok) { g_ctx->Flush(); ngxRelease(g_feature); g_feature = nullptr; }
        for (int k = 0; k < 4; k++) { g_d3d[k]->Release(); g_d3d[k] = nullptr; }
    }
    printf("done\n");
    return 0;
}
