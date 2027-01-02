#include <winsock2.h>
#include <windows.h>
#include <objidl.h>
#include <gdiplus.h>
#include <openvr_driver.h>
#include <string>
#include <atomic>
#include <cstring>
#include <mutex>
#include <thread>
using namespace vr;

// cabeça (w,x,y,z) + por mão: x,y,z, botões, stickX, stickY, visível
static float dados[28] = {1,0,0,0, -.2f,-.3f,-.35f,1,0,0,0,0,0,0,0,0, .2f,-.3f,-.35f,1,0,0,0,0,0,0,0,0};
static std::mutex trava;
static std::atomic<bool> rodando{false};

static void copiar(float *d) { std::lock_guard<std::mutex> g(trava); memcpy(d, dados, sizeof dados); }

static bool pronto(SOCKET s) {
    fd_set f; FD_ZERO(&f); FD_SET(s, &f);
    timeval t = {0, 200000};
    return select(0, &f, NULL, NULL, &t) > 0;
}

static SOCKET abrirPorta(int tipo, u_short porta) {
    SOCKET s = socket(AF_INET, tipo, 0);
    sockaddr_in a = {}; a.sin_family = AF_INET; a.sin_port = htons(porta);
    if (bind(s, (sockaddr *)&a, sizeof a)) { closesocket(s); return INVALID_SOCKET; }
    return s;
}

// responde a busca do app
static void descoberta() {
    SOCKET s = INVALID_SOCKET;
    while (rodando && (s = abrirPorta(SOCK_DGRAM, 9944)) == INVALID_SOCKET) {
        VRDriverLog()->Log("virtualvr: porta 9944 ocupada (feche o servidor.exe antigo)\n");
        Sleep(2000);
    }
    if (s == INVALID_SOCKET) return;
    VRDriverLog()->Log("virtualvr: busca pela rede ativa\n");
    char nome[128] = "PC"; DWORD n = sizeof nome; GetComputerNameA(nome, &n);
    std::string resp = std::string("VVR:") + nome;
    while (rodando) {
        if (!pronto(s)) continue;
        char buf[64]; sockaddr_in c; int len = sizeof c;
        if (recvfrom(s, buf, sizeof buf, 0, (sockaddr *)&c, &len) == 4 && memcmp(buf, "VVR?", 4) == 0)
            sendto(s, resp.data(), (int)resp.size(), 0, (sockaddr *)&c, len);
    }
    closesocket(s);
}

// celular desconectou: solta botões e analógicos
static void soltar() {
    std::lock_guard<std::mutex> g(trava);
    for (int b = 4; b < 28; b += 12)
        for (int k = 7; k < 12; k++) dados[b + k] = 0;
}

// cabeça e mãos vindas do celular
static void atualizarTudo();

static void entrada(SOCKET c, std::atomic<bool> *vivo) {
    u_long q[28]; int n = 0;
    while (rodando && *vivo) {
        if (!pronto(c)) continue;
        int r = recv(c, (char *)q + n, (int)sizeof q - n, 0);
        if (r <= 0) break;
        if ((n += r) < (int)sizeof q) continue;
        n = 0;
        for (auto &v : q) v = ntohl(v);
        { std::lock_guard<std::mutex> g(trava); memcpy(dados, q, sizeof q); }
        atualizarTudo();
    }
    *vivo = false;
}

static bool enviar(SOCKET s, const char *p, int n) {
    while (n > 0) { int r = send(s, p, n, 0); if (r <= 0) return false; p += r; n -= r; }
    return true;
}

static void transmitir(SOCKET c, std::atomic<bool> &vivo) {
    const CLSID jpeg = {0x557cf401, 0x1a04, 0x11d3, {0x9a,0x73,0x00,0x00,0xf8,0x1e,0xf3,0x2e}};
    ULONG q = 75;
    Gdiplus::EncoderParameters ep;
    ep.Count = 1;
    ep.Parameter[0] = {Gdiplus::EncoderQuality, 1, Gdiplus::EncoderParameterValueTypeLong, &q};
    HDC tela = GetDC(NULL);
    while (rodando && vivo) {
        HWND j = FindWindowA(NULL, "Headset Window");
        if (!j) j = FindWindowA(NULL, "VR View");
        RECT r = {};
        if (!j || IsIconic(j) || !GetClientRect(j, &r) || r.right < 2 || r.bottom < 2) {
            u_long zero = 0;
            if (!enviar(c, (char *)&zero, 4)) break;
            Sleep(500);
            continue;
        }
        int lado = r.right < r.bottom ? r.right : r.bottom, w = lado > 800 ? 800 : lado, h = w;
        POINT p = {(r.right - lado) / 2, (r.bottom - lado) / 2}; ClientToScreen(j, &p);
        SetWindowPos(j, HWND_TOPMOST, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_ASYNCWINDOWPOS);
        HDC mem = CreateCompatibleDC(tela);
        HBITMAP bmp = CreateCompatibleBitmap(tela, w, h);
        HGDIOBJ antes = SelectObject(mem, bmp);
        SetStretchBltMode(mem, HALFTONE);
        StretchBlt(mem, 0, 0, w, h, tela, p.x, p.y, lado, lado, SRCCOPY);
        SelectObject(mem, antes);
        IStream *st = NULL;
        CreateStreamOnHGlobal(NULL, TRUE, &st);
        {
            Gdiplus::Bitmap img(bmp, NULL);
            img.Save(st, &jpeg, &ep);
        }
        STATSTG info; st->Stat(&info, STATFLAG_NONAME);
        HGLOBAL g; GetHGlobalFromStream(st, &g);
        int n = (int)info.cbSize.QuadPart;
        u_long rede = htonl(n);
        bool ok = enviar(c, (char *)&rede, 4) && enviar(c, (char *)GlobalLock(g), n);
        GlobalUnlock(g);
        st->Release();
        DeleteObject(bmp); DeleteDC(mem);
        if (!ok) break;
        Sleep(10);
    }
    ReleaseDC(NULL, tela);
}

// envia a imagem para um celular por vez
static void video() {
    SetThreadDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    Gdiplus::GdiplusStartupInput in; ULONG_PTR tok;
    Gdiplus::GdiplusStartup(&tok, &in, NULL);
    SOCKET s = abrirPorta(SOCK_STREAM, 9945);
    if (s != INVALID_SOCKET) {
        listen(s, 1);
        while (rodando) {
            if (!pronto(s)) continue;
            SOCKET c = accept(s, NULL, NULL);
            if (c == INVALID_SOCKET) continue;
            VRDriverLog()->Log("virtualvr: celular conectado\n");
            int um = 1, fila = 65536; DWORD limite = 3000;
            setsockopt(c, IPPROTO_TCP, TCP_NODELAY, (char *)&um, sizeof um);
            setsockopt(c, SOL_SOCKET, SO_SNDBUF, (char *)&fila, sizeof fila);
            setsockopt(c, SOL_SOCKET, SO_SNDTIMEO, (char *)&limite, sizeof limite);
            std::atomic<bool> vivo{true};
            std::thread m(entrada, c, &vivo);
            transmitir(c, vivo);
            vivo = false;
            m.join();
            closesocket(c);
            soltar();
        }
        closesocket(s);
    }
    Gdiplus::GdiplusShutdown(tok);
}

static DriverPose_t pose(const float *q, const float *r) {
    DriverPose_t p = {};
    p.qWorldFromDriverRotation.w = 1;
    p.qDriverFromHeadRotation.w = 1;
    p.qRotation = {q[0], q[1], q[2], q[3]};
    float w = q[0], x = q[1], y = q[2], z = q[3];
    float t[3] = {2*(y*r[2]-z*r[1]), 2*(z*r[0]-x*r[2]), 2*(x*r[1]-y*r[0])};
    p.vecPosition[0] = r[0] + w*t[0] + y*t[2] - z*t[1];
    p.vecPosition[1] = 1.6 + r[1] + w*t[1] + z*t[0] - x*t[2];
    p.vecPosition[2] = r[2] + w*t[2] + x*t[1] - y*t[0];
    p.poseIsValid = true;
    p.deviceIsConnected = true;
    p.result = TrackingResult_Running_OK;
    return p;
}

static DriverPose_t poseMao(const float *m) {
    const float zero[3] = {0, 0, 0};
    DriverPose_t p = pose(m + 3, zero);
    p.vecPosition[0] = m[0]; p.vecPosition[1] = 1.6 + m[1]; p.vecPosition[2] = m[2];
    return p;
}

class Hmd : public ITrackedDeviceServerDriver, public IVRDisplayComponent {
public:
    uint32_t id = k_unTrackedDeviceIndexInvalid;
    EVRInitError Activate(uint32_t i) override {
        id = i;
        auto p = VRProperties()->TrackedDeviceToPropertyContainer(i);
        VRProperties()->SetStringProperty(p, Prop_ModelNumber_String, "Virtual VR");
        VRProperties()->SetFloatProperty(p, Prop_UserIpdMeters_Float, 0.063f);
        VRProperties()->SetFloatProperty(p, Prop_DisplayFrequency_Float, 60.f);
        VRProperties()->SetFloatProperty(p, Prop_SecondsFromVsyncToPhotons_Float, 0.011f);
        VRProperties()->SetUint64Property(p, Prop_CurrentUniverseId_Uint64, 2);
        VRProperties()->SetBoolProperty(p, Prop_IsOnDesktop_Bool, false);
        return VRInitError_None;
    }
    void Deactivate() override { id = k_unTrackedDeviceIndexInvalid; }
    void EnterStandby() override {}
    void *GetComponent(const char *n) override {
        return strcmp(n, IVRDisplayComponent_Version) == 0 ? static_cast<IVRDisplayComponent *>(this) : nullptr;
    }
    void DebugRequest(const char *, char *out, uint32_t size) override { if (size) out[0] = 0; }
    DriverPose_t GetPose() override {
        float d[28], zero[3] = {0, 0, 0}; copiar(d);
        return pose(d, zero);
    }
    // uma imagem só na janela: o olho direito fica fora dela
    void GetWindowBounds(int32_t *x, int32_t *y, uint32_t *w, uint32_t *h) override { *x = 0; *y = 0; *w = 720; *h = 720; }
    bool IsDisplayOnDesktop() override { return true; }
    bool IsDisplayRealDisplay() override { return false; }
    void GetRecommendedRenderTargetSize(uint32_t *w, uint32_t *h) override { *w = 960; *h = 960; }
    void GetEyeOutputViewport(EVREye e, uint32_t *x, uint32_t *y, uint32_t *w, uint32_t *h) override {
        *x = e == Eye_Left ? 0 : 720; *y = 0; *w = 720; *h = 720;
    }
    void GetProjectionRaw(EVREye, float *l, float *r, float *t, float *b) override { *l = -1; *r = 1; *t = -1; *b = 1; }
    DistortionCoordinates_t ComputeDistortion(EVREye, float u, float v) override {
        DistortionCoordinates_t d = {{u, v}, {u, v}, {u, v}};
        return d;
    }
    virtual bool ComputeInverseDistortion(HmdVector2_t *, EVREye, uint32_t, float, float) { return false; }
};

class Controle : public ITrackedDeviceServerDriver {
    int mao;
    VRInputComponentHandle_t b[5] = {}, e[4] = {};
    std::mutex meu;
    LARGE_INTEGER antes = {};
    float ult[3] = {};
    double vel[3] = {};
public:
    uint32_t id = k_unTrackedDeviceIndexInvalid;
    Controle(int m) : mao(m) {}
    EVRInitError Activate(uint32_t i) override {
        id = i;
        auto pr = VRProperties();
        auto p = pr->TrackedDeviceToPropertyContainer(i);
        pr->SetStringProperty(p, Prop_ControllerType_String, "oculus_touch");
        pr->SetStringProperty(p, Prop_InputProfilePath_String, "{oculus}/input/touch_profile.json");
        pr->SetStringProperty(p, Prop_ManufacturerName_String, "Oculus");
        pr->SetStringProperty(p, Prop_ModelNumber_String, mao ? "Miramar (Right Controller)" : "Miramar (Left Controller)");
        pr->SetStringProperty(p, Prop_RenderModelName_String, mao ? "{oculus}/rendermodels/oculus_quest2_controller_right" : "{oculus}/rendermodels/oculus_quest2_controller_left");
        pr->SetInt32Property(p, Prop_ControllerRoleHint_Int32, mao ? TrackedControllerRole_RightHand : TrackedControllerRole_LeftHand);
        const char *nb[5] = {"/input/trigger/click", "/input/grip/click", mao ? "/input/a/click" : "/input/x/click",
            mao ? "/input/b/click" : "/input/y/click", mao ? "/input/system/click" : "/input/application_menu/click"};
        for (int k = 0; k < 5; k++) VRDriverInput()->CreateBooleanComponent(p, nb[k], &b[k]);
        const char *ne[4] = {"/input/trigger/value", "/input/grip/value", "/input/joystick/x", "/input/joystick/y"};
        for (int k = 0; k < 4; k++)
            VRDriverInput()->CreateScalarComponent(p, ne[k], &e[k], VRScalarType_Absolute,
                k < 2 ? VRScalarUnits_NormalizedOneSided : VRScalarUnits_NormalizedTwoSided);
        return VRInitError_None;
    }
    void Deactivate() override { id = k_unTrackedDeviceIndexInvalid; }
    void EnterStandby() override {}
    void *GetComponent(const char *) override { return nullptr; }
    void DebugRequest(const char *, char *out, uint32_t size) override { if (size) out[0] = 0; }
    DriverPose_t GetPose() override { float d[28]; copiar(d); return poseMao(d + 4 + 12 * mao); }
    void atualizar() {
        if (id == k_unTrackedDeviceIndexInvalid) return;
        float d[28]; copiar(d);
        const float *m = d + 4 + 12 * mao;
        std::lock_guard<std::mutex> g(meu);
        LARGE_INTEGER agora, freq; QueryPerformanceCounter(&agora); QueryPerformanceFrequency(&freq);
        double dt = double(agora.QuadPart - antes.QuadPart) / freq.QuadPart;
        if (dt > 0.02) {
            for (int k = 0; k < 3; k++) { vel[k] = dt < 0.2 ? (m[k] - ult[k]) / dt : 0; ult[k] = m[k]; }
            antes = agora;
        }
        DriverPose_t pm = poseMao(m);
        for (int k = 0; k < 3; k++) pm.vecVelocity[k] = vel[k];
        VRServerDriverHost()->TrackedDevicePoseUpdated(id, pm, sizeof(DriverPose_t));
        int bits = (int)m[7];
        for (int k = 0; k < 5; k++) VRDriverInput()->UpdateBooleanComponent(b[k], (bits >> k) & 1, 0);
        float v[4] = {m[10], m[11], m[8], m[9]};
        for (int k = 0; k < 4; k++) VRDriverInput()->UpdateScalarComponent(e[k], v[k], 0);
    }
};

class Provider : public IServerTrackedDeviceProvider {
    Hmd hmd;
    Controle esq{0}, dir{1};
    std::thread rede, busca;
public:
    EVRInitError Init(IVRDriverContext *ctx) override {
        VR_INIT_SERVER_DRIVER_CONTEXT(ctx);
        VRDriverLog()->Log("virtualvr v6: driver carregado\n");
        WSADATA w; WSAStartup(MAKEWORD(2, 2), &w);
        rodando = true; busca = std::thread(descoberta); rede = std::thread(video);
        VRServerDriverHost()->TrackedDeviceAdded("VVR-001", TrackedDeviceClass_HMD, &hmd);
        VRServerDriverHost()->TrackedDeviceAdded("VVR-E", TrackedDeviceClass_Controller, &esq);
        VRServerDriverHost()->TrackedDeviceAdded("VVR-D", TrackedDeviceClass_Controller, &dir);
        return VRInitError_None;
    }
    void Cleanup() override { rodando = false; if (busca.joinable()) busca.join(); if (rede.joinable()) rede.join(); WSACleanup(); VR_CLEANUP_SERVER_DRIVER_CONTEXT(); }
    const char *const *GetInterfaceVersions() override { return k_InterfaceVersions; }
    void RunFrame() override {
        if (hmd.id != k_unTrackedDeviceIndexInvalid)
            VRServerDriverHost()->TrackedDevicePoseUpdated(hmd.id, hmd.GetPose(), sizeof(DriverPose_t));
        esq.atualizar();
        dir.atualizar();
    }
    bool ShouldBlockStandbyMode() override { return false; }
    void EnterStandby() override {}
    void LeaveStandby() override {}
} provider;

static void atualizarTudo() { provider.RunFrame(); }

extern "C" __declspec(dllexport) void *HmdDriverFactory(const char *name, int *code) {
    if (strcmp(name, IServerTrackedDeviceProvider_Version) == 0) return &provider;
    if (code) *code = VRInitError_Init_InterfaceNotFound;
    return nullptr;
}
