// fluid_gate.cpp — headless Aurora Drift fluid-engine reference rig, v1.
//
// Sibling of ~/rig-work/glsl_gate.cpp: same EGL device-platform bring-up,
// WAV parser, Android-faithful FFT/beat audio path, stats TSV shape and
// RESULT line, so score_reactivity.py works unchanged. What is new here is
// the multipass GLSL ES 3.0 host (FBO ping-pong pools, the design §2.2 pass
// graph, the format-rung ladder) and the C++ port of the FluidConductor.
//
// Licensing/provenance: all shader passes and this host are written
// clean-room from the published math — Stam "Stable Fluids" (SIGGRAPH 1999),
// Harris GPU Gems ch. 38, Fedkiw/Stam/Jensen vorticity confinement,
// Rastergrid linear-sampling Gaussian blur, the standard soft-knee bloom
// curve. The unlicensed third-party demo page referenced by the design doc
// was studied for architecture only; no code was transcribed from it.
//
// Build:
//   python3 tools/gen_params.py   (emits fluid_params.h next to this file)
//   g++ -O2 -o fluid_gate fluid_gate.cpp -lEGL -lGLESv2 -lm
//
// Usage:
//   ./fluid_gate [--frames N] [--fps N] [--wav f.wav] [--stats f.tsv|-]
//                [--dump dir] [--dump-every N] [--device cudaN] [--v1]
//                [--legacy-beat]
//                [--width W] [--height H] [--tier rig] [--fmt auto|f16|half|rgba8]
//                [--seed N] [--shaders dir] [--silence-tail N]
//                [--material id] [--materials dir]
//
// Materials: a material = a param overlay + (usually) a display variant,
// additive to the canonical Aurora layout (materials/<id>/). Build a
// material binary against its merged header:
//   python3 tools/gen_params.py --material ink
//   g++ -O2 -I. -DFLUID_PARAMS_HEADER='"materials/ink/fluid_params.h"' \
//       -o fluid_gate_ink harness/fluid_gate.cpp -lEGL -lGLESv2 -lm
// (run from the gen5-fluid root: this .cpp lives in harness/, so
// `#include FLUID_PARAMS_HEADER` would otherwise resolve relative to
// harness/ first and miss materials/<id>/. The -I. is what makes the
// material path resolve; a flat-dir rig that keeps the .cpp at the root
// does not need it.)
// then run with --material ink. The flag and the header's FLUID_MATERIAL
// must agree (stale-build guard). If materials/<id>/display_<id>.frag
// exists it replaces the display pass; every other pass stays canonical.
// Default (no --material, default header) is byte-identical Aurora.
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <cmath>
#include <string>
#include <vector>

#include <GLES3/gl3.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>

#ifndef FLUID_PARAMS_HEADER
#define FLUID_PARAMS_HEADER "fluid_params.h"
#endif
#include FLUID_PARAMS_HEADER

#ifndef FLUID_MATERIAL
#define FLUID_MATERIAL "" // pre-material headers: canonical Aurora
#endif
#include "fluid_conductor.h"

#ifndef EGL_CUDA_DEVICE_NV
#define EGL_CUDA_DEVICE_NV 0x323A
#endif

// clampf/mixf + the Conductor now live in fluid_conductor.h (shared with
// tools/gen_vectors.cpp, the golden-vector generator).

// ---------------------------------------------------------------------------
// EGL init — same device-platform logic as glsl_gate, ES3 API.
// ---------------------------------------------------------------------------
static EGLDisplay init_egl_display(int want_cuda_device)
{
    PFNEGLQUERYDEVICESEXTPROC eglQueryDevicesEXT =
        (PFNEGLQUERYDEVICESEXTPROC)eglGetProcAddress("eglQueryDevicesEXT");
    PFNEGLGETPLATFORMDISPLAYEXTPROC eglGetPlatformDisplayEXT =
        (PFNEGLGETPLATFORMDISPLAYEXTPROC)eglGetProcAddress("eglGetPlatformDisplayEXT");
    PFNEGLQUERYDEVICEATTRIBEXTPROC eglQueryDeviceAttribEXT =
        (PFNEGLQUERYDEVICEATTRIBEXTPROC)eglGetProcAddress("eglQueryDeviceAttribEXT");

    if (eglQueryDevicesEXT && eglGetPlatformDisplayEXT) {
        EGLDeviceEXT devices[16];
        EGLint n = 0;
        if (eglQueryDevicesEXT(16, devices, &n) && n > 0) {
            for (int pass = (want_cuda_device >= 0 ? 0 : 1); pass < 2; ++pass) {
                for (EGLint i = 0; i < n; ++i) {
                    EGLAttrib cuda = -1;
                    bool has_cuda = eglQueryDeviceAttribEXT &&
                        eglQueryDeviceAttribEXT(devices[i], EGL_CUDA_DEVICE_NV, &cuda);
                    if (pass == 0 && !(has_cuda && cuda == (EGLAttrib)want_cuda_device))
                        continue;
                    EGLDisplay d = eglGetPlatformDisplayEXT(EGL_PLATFORM_DEVICE_EXT, devices[i], nullptr);
                    if (d == EGL_NO_DISPLAY) continue;
                    EGLint maj, min;
                    if (eglInitialize(d, &maj, &min)) {
                        fprintf(stderr, "[fluidgate] EGL device %d (cuda=%ld) initialized (EGL %d.%d)\n",
                                i, (long)cuda, maj, min);
                        return d;
                    }
                }
            }
        }
    }
    EGLDisplay d = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (d != EGL_NO_DISPLAY) {
        EGLint maj, min;
        if (eglInitialize(d, &maj, &min)) return d;
    }
    return EGL_NO_DISPLAY;
}

// ---------------------------------------------------------------------------
// WAV loader — verbatim from glsl_gate (PCM16 / float32 -> stereo).
// ---------------------------------------------------------------------------
static bool load_wav(const char* path, std::vector<float>& stereo, int& sample_rate)
{
    FILE* fp = fopen(path, "rb");
    if (!fp) { fprintf(stderr, "[fluidgate] cannot open wav %s\n", path); return false; }
    unsigned char hdr[12];
    if (fread(hdr, 1, 12, fp) != 12 || memcmp(hdr, "RIFF", 4) || memcmp(hdr + 8, "WAVE", 4)) {
        fprintf(stderr, "[fluidgate] %s: not a RIFF WAVE\n", path); fclose(fp); return false;
    }
    int fmt = 0, channels = 0, bits = 0;
    sample_rate = 0;
    std::vector<unsigned char> data;
    unsigned char ck[8];
    while (fread(ck, 1, 8, fp) == 8) {
        unsigned int sz = ck[4] | (ck[5] << 8) | (ck[6] << 16) | ((unsigned)ck[7] << 24);
        if (!memcmp(ck, "fmt ", 4)) {
            std::vector<unsigned char> f(sz);
            if (fread(f.data(), 1, sz, fp) != sz) break;
            fmt = f[0] | (f[1] << 8);
            channels = f[2] | (f[3] << 8);
            sample_rate = f[4] | (f[5] << 8) | (f[6] << 16) | (f[7] << 24);
            bits = f[14] | (f[15] << 8);
        } else if (!memcmp(ck, "data", 4)) {
            data.resize(sz);
            if (fread(data.data(), 1, sz, fp) != sz) { fclose(fp); return false; }
        } else {
            fseek(fp, (long)((sz + 1) & ~1u), SEEK_CUR);
            continue;
        }
        if (sz & 1) fseek(fp, 1, SEEK_CUR);
    }
    fclose(fp);
    if (data.empty() || channels < 1 || sample_rate <= 0) return false;
    size_t nsamp = 0;
    std::vector<float> raw;
    if (fmt == 1 && bits == 16) {
        nsamp = data.size() / 2 / channels;
        raw.resize(nsamp * channels);
        const short* s = (const short*)data.data();
        for (size_t i = 0; i < nsamp * channels; ++i) raw[i] = s[i] / 32768.0f;
    } else if (fmt == 3 && bits == 32) {
        nsamp = data.size() / 4 / channels;
        raw.assign((const float*)data.data(), (const float*)data.data() + nsamp * channels);
    } else {
        fprintf(stderr, "[fluidgate] %s: unsupported wav fmt=%d bits=%d\n", path, fmt, bits);
        return false;
    }
    stereo.resize(nsamp * 2);
    for (size_t i = 0; i < nsamp; ++i) {
        float l = raw[i * channels];
        float r = channels >= 2 ? raw[i * channels + 1] : l;
        stereo[2 * i] = l;
        stereo[2 * i + 1] = r;
    }
    fprintf(stderr, "[fluidgate] wav %s: %zu samples @ %d Hz, %d ch -> stereo\n",
            path, nsamp, sample_rate, channels);
    return true;
}

static void dump_ppm(const char* dump_dir, const char* base_name, int frame_or_neg,
                     const std::vector<unsigned char>& px, int width, int height)
{
    char suffix[32] = "";
    if (frame_or_neg >= 0) snprintf(suffix, sizeof suffix, "_f%05d", frame_or_neg);
    std::string out = std::string(dump_dir) + "/" + base_name + suffix + ".ppm";
    FILE* fp = fopen(out.c_str(), "wb");
    if (!fp) return;
    fprintf(fp, "P6\n%d %d\n255\n", width, height);
    for (int row = height - 1; row >= 0; --row)
        for (int col = 0; col < width; ++col)
            fwrite(&px[(row * width + col) * 4], 1, 3, fp);
    fclose(fp);
    fprintf(stderr, "[fluidgate] dumped %s\n", out.c_str());
}

// ---------------------------------------------------------------------------
// Audio feature simulator — bit-faithful port of the app analysis chain
// (identical to glsl_gate), extended with the two design §3.1 derived
// features computed at ANALYSIS rate: spectral centroid + spectral flux.
// ---------------------------------------------------------------------------
struct AudioSim {
    static const int FFT_SIZE = 1024;
    static const int HALF_FFT = 512;
    static constexpr float EMA_ALPHA = 0.3f;
    static constexpr float MAG_SCALE = 512.0f;

    float ring[FFT_SIZE] = {0};
    int writePos = 0;
    int accumulated = 0;
    float hann[FFT_SIZE];
    int bitrev[FFT_SIZE];
    float re[FFT_SIZE], im[FFT_SIZE];

    float smoothBass = 0, smoothMid = 0, smoothTreble = 0, smoothEnergy = 0;
    float mags[HALF_FFT] = {0};
    float prevMags[HALF_FFT] = {0};

    float energyHistory[64] = {0};
    int histPos = 0, histFilled = 0;
    double lastBeatTime = -1e9;
    float beatValue = 0;

    float slowEnergy = 0, phrase = 0;

    // derived (analysis rate)
    float centEma = 0.3f;
    float fluxEma = 0, fluxMean = 0;

    int sampleRate;

    explicit AudioSim(int rate = 48000) : sampleRate(rate)
    {
        for (int i = 0; i < FFT_SIZE; ++i)
            hann[i] = 0.5f * (1.0f - cosf(2.0f * (float)M_PI * i / (FFT_SIZE - 1)));
        int bits = 10;
        for (int i = 0; i < FFT_SIZE; ++i) {
            int rev = 0, v = i;
            for (int j = 0; j < bits; ++j) { rev = (rev << 1) | (v & 1); v >>= 1; }
            bitrev[i] = rev;
        }
    }

    void feed(const float* mono, int n)
    {
        for (int i = 0; i < n; ++i) {
            ring[writePos] = mono[i];
            writePos = (writePos + 1) % FFT_SIZE;
            if (++accumulated >= FFT_SIZE) {
                accumulated = 0;
                analyze();
            }
        }
    }

    // Time-based beat decay (BeatDetector.kt / ShaderAudioLogic.swift):
    // factor 0.85^(dt / (1/30 s)) → half-life 142.2 ms at any fps. legacy restores
    // the old per-call *0.85 decay (30 fps: 142 ms, 60 fps: 71 ms).
    float beatProcess(double simTime, double dt, bool legacy)
    {
        float bass = smoothBass;
        energyHistory[histPos] = bass;
        histPos = (histPos + 1) % 64;
        if (histFilled < 64) ++histFilled;
        float sum = 0;
        for (int i = 0; i < histFilled; ++i) sum += energyHistory[i];
        float avg = sum / histFilled;
        if (bass > 1.4f * avg && avg > 0.01f && simTime - lastBeatTime > 0.2) {
            lastBeatTime = simTime;
            beatValue = 1.0f;
        } else {
            float factor = 0.85f;
            if (!legacy) {
                double d = dt < 0 ? 0 : (dt > 0.25 ? 0.25 : dt);
                if (fabs(d - 1.0 / 30.0) >= 1e-9) factor = (float)pow(0.85, d * 30.0);
            }
            beatValue *= factor;
            if (beatValue < 0.01f) beatValue = 0.0f;
        }
        return beatValue;
    }

    float nFlux() const { return fluxMean > 1e-9f ? fluxEma / fluxMean : 0.0f; }

private:
    void analyze()
    {
        int wp = writePos;
        for (int i = 0; i < FFT_SIZE; ++i) {
            float s = ring[(wp + i) % FFT_SIZE];
            re[i] = s * hann[i];
            im[i] = 0.0f;
        }
        fft();
        float totalEnergy = 0;
        for (int i = 0; i < HALF_FFT; ++i) {
            float m = sqrtf(re[i] * re[i] + im[i] * im[i]) / MAG_SCALE;
            mags[i] = m < 0 ? 0 : (m > 1 ? 1 : m);
            totalEnergy += m;
        }
        float binHz = (float)sampleRate / FFT_SIZE;
        int bassEnd = (int)(250.0f / binHz); if (bassEnd < 1) bassEnd = 1; if (bassEnd > HALF_FFT) bassEnd = HALF_FFT;
        int midEnd = (int)(4000.0f / binHz); if (midEnd < bassEnd) midEnd = bassEnd; if (midEnd > HALF_FFT) midEnd = HALF_FFT;
        int trebEnd = (int)(16000.0f / binHz); if (trebEnd < midEnd) trebEnd = midEnd; if (trebEnd > HALF_FFT) trebEnd = HALF_FFT;

        float rawBass = bandMean(0, bassEnd);
        float rawMid = bandMean(bassEnd, midEnd);
        float rawTreble = bandMean(midEnd, trebEnd);
        float rawEnergy = totalEnergy / HALF_FFT;

        smoothBass += EMA_ALPHA * (rawBass - smoothBass);
        smoothMid += EMA_ALPHA * (rawMid - smoothMid);
        smoothTreble += EMA_ALPHA * (rawTreble - smoothTreble);
        smoothEnergy += EMA_ALPHA * (rawEnergy - smoothEnergy);

        slowEnergy += 0.015f * (smoothEnergy - slowEnergy);
        float phraseTarget = 0.6f * smoothEnergy + 0.4f * smoothBass;
        if (phraseTarget > 1) phraseTarget = 1;
        phrase += 0.002f * (phraseTarget - phrase);

        // --- derived features (design §3.1): centroid + flux --------------
        int nb = FP::spectrum_bins;
        if (nb > HALF_FFT - 1) nb = HALF_FFT - 1;
        double num = 0, den = 0, fluxNow = 0;
        for (int i = 1; i <= nb; ++i) {
            float m = mags[i];
            num += (double)i * m * m;
            den += (double)m * m;
            float d = m - prevMags[i];
            if (d > 0) fluxNow += d;
        }
        memcpy(prevMags, mags, sizeof mags);
        if (den > 1e-12) {
            float f = (float)(num / den) * binHz;
            if (f < 1.0f) f = 1.0f;
            float c = clampf(logf(f / FP::centroid_f_lo) /
                             logf(FP::centroid_f_hi / FP::centroid_f_lo), 0.0f, 1.0f);
            centEma += FP::centroid_ema * (c - centEma);
        }
        fluxEma += FP::flux_ema * ((float)fluxNow - fluxEma);
        fluxMean += FP::flux_mean_alpha * (fluxEma - fluxMean);
    }

    float bandMean(int from, int to)
    {
        if (from >= to) return 0;
        float s = 0;
        for (int i = from; i < to; ++i) s += mags[i];
        return s / (to - from);
    }

    void fft()
    {
        for (int i = 0; i < FFT_SIZE; ++i) {
            int j = bitrev[i];
            if (i < j) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= FFT_SIZE; len <<= 1) {
            int half = len / 2;
            float ang = -2.0f * (float)M_PI / len;
            float wR = cosf(ang), wI = sinf(ang);
            for (int i = 0; i < FFT_SIZE; i += len) {
                float cR = 1, cI = 0;
                for (int j = 0; j < half; ++j) {
                    int u = i + j, v = u + half;
                    float tR = cR * re[v] - cI * im[v];
                    float tI = cR * im[v] + cI * re[v];
                    re[v] = re[u] - tR; im[v] = im[u] - tI;
                    re[u] += tR; im[u] += tI;
                    float nR = cR * wR - cI * wI;
                    cI = cR * wI + cI * wR;
                    cR = nR;
                }
            }
        }
    }
};


// ---------------------------------------------------------------------------
// GL plumbing: programs with the exact host prepend, FBO ping-pong pools.
// ---------------------------------------------------------------------------
static std::string read_file(const std::string& path)
{
    FILE* fp = fopen(path.c_str(), "rb");
    if (!fp) return "";
    std::string s;
    char buf[8192];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, fp)) > 0) s.append(buf, n);
    fclose(fp);
    return s;
}

static GLuint compile_shader(GLenum type, const std::string& src, std::string& err)
{
    GLuint sh = glCreateShader(type);
    const char* p = src.c_str();
    glShaderSource(sh, 1, &p, nullptr);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[4096] = {0};
        glGetShaderInfoLog(sh, sizeof log - 1, nullptr, log);
        err = log;
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}

struct Prog {
    GLuint id = 0;
    GLint loc(const char* n) const { return glGetUniformLocation(id, n); }
    void use() const { glUseProgram(id); }
    void f1(const char* n, float v) const { GLint l = loc(n); if (l >= 0) glUniform1f(l, v); }
    void f2(const char* n, float a, float b) const { GLint l = loc(n); if (l >= 0) glUniform2f(l, a, b); }
    void f3(const char* n, float a, float b, float c) const { GLint l = loc(n); if (l >= 0) glUniform3f(l, a, b, c); }
    void i1(const char* n, int v) const { GLint l = loc(n); if (l >= 0) glUniform1i(l, v); }
};

struct Fbo {
    GLuint tex = 0, fbo = 0;
    int w = 0, h = 0;
};

struct DoubleFbo {
    Fbo a, b;
    Fbo& read() { return a; }
    Fbo& write() { return b; }
    void swap() { Fbo t = a; a = b; b = t; }
    int w() const { return a.w; }
    int h() const { return a.h; }
};

static bool make_fbo(Fbo* f, int w, int h, GLenum ifmt, GLenum fmt, GLenum type, GLenum filter)
{
    f->w = w; f->h = h;
    glGenTextures(1, &f->tex);
    glBindTexture(GL_TEXTURE_2D, f->tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, ifmt, w, h, 0, fmt, type, nullptr);
    glGenFramebuffers(1, &f->fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, f->fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, f->tex, 0);
    bool ok = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    if (ok) {
        glViewport(0, 0, w, h);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
    }
    return ok;
}

static void del_fbo(Fbo* f)
{
    if (f->tex) glDeleteTextures(1, &f->tex);
    if (f->fbo) glDeleteFramebuffers(1, &f->fbo);
    f->tex = f->fbo = 0;
}

// 4x4 FBO-completeness probe — never trust the extension string (design §2.3).
static bool probe_renderable(GLenum ifmt, GLenum fmt, GLenum type)
{
    Fbo f;
    while (glGetError() != GL_NO_ERROR) {}
    bool ok = make_fbo(&f, 4, 4, ifmt, fmt, type, GL_NEAREST);
    if (glGetError() != GL_NO_ERROR) ok = false;
    del_fbo(&f);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    return ok;
}

static void get_res(int n, int dw, int dh, int* w, int* h)
{
    float aspect = (float)dw / (float)dh;
    if (aspect < 1.0f) aspect = 1.0f / aspect;
    int mn = n, mx = (int)roundf((float)n * aspect);
    if (dw > dh) { *w = mx; *h = mn; } else { *w = mn; *h = mx; }
}

static void bind_target(const Fbo* f, int defW, int defH)
{
    if (f) {
        glBindFramebuffer(GL_FRAMEBUFFER, f->fbo);
        glViewport(0, 0, f->w, f->h);
    } else {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glViewport(0, 0, defW, defH);
    }
}

static void bind_tex(int unit, GLuint tex)
{
    glActiveTexture(GL_TEXTURE0 + unit);
    glBindTexture(GL_TEXTURE_2D, tex);
}

int main(int argc, char** argv)
{
    int width = 640, height = 360, frames = 90, fps = 30;
    int dump_every = 0, device = -1, silence_tail = 0;
    unsigned seed = 1;
    bool v1_mode = false;
    bool legacy_beat = false;
    const char* dump_dir = nullptr;
    const char* wav_path = nullptr;
    const char* stats_path = nullptr;
    const char* tier_name = "rig";
    const char* fmt_arg = "auto";
    const char* material = nullptr;
    std::string shader_dir = "shaders";
    std::string materials_dir = "materials";

    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--frames") && i + 1 < argc) { frames = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--fps") && i + 1 < argc) { fps = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--dump") && i + 1 < argc) { dump_dir = argv[++i]; continue; }
        if (!strcmp(argv[i], "--dump-every") && i + 1 < argc) { dump_every = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--wav") && i + 1 < argc) { wav_path = argv[++i]; continue; }
        if (!strcmp(argv[i], "--stats") && i + 1 < argc) { stats_path = argv[++i]; continue; }
        if (!strcmp(argv[i], "--device") && i + 1 < argc) { device = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--width") && i + 1 < argc) { width = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--height") && i + 1 < argc) { height = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--tier") && i + 1 < argc) { tier_name = argv[++i]; continue; }
        if (!strcmp(argv[i], "--fmt") && i + 1 < argc) { fmt_arg = argv[++i]; continue; }
        if (!strcmp(argv[i], "--seed") && i + 1 < argc) { seed = (unsigned)atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--shaders") && i + 1 < argc) { shader_dir = argv[++i]; continue; }
        if (!strcmp(argv[i], "--silence-tail") && i + 1 < argc) { silence_tail = atoi(argv[++i]); continue; }
        if (!strcmp(argv[i], "--material") && i + 1 < argc) { material = argv[++i]; continue; }
        if (!strcmp(argv[i], "--materials") && i + 1 < argc) { materials_dir = argv[++i]; continue; }
        if (!strcmp(argv[i], "--v1")) { v1_mode = true; continue; }
        if (!strcmp(argv[i], "--legacy-beat")) { legacy_beat = true; continue; }
        fprintf(stderr, "usage: %s [--frames N] [--fps N] [--wav f.wav] [--stats f.tsv|-]\n"
                        "          [--dump dir] [--dump-every N] [--device cudaN] [--v1]\n"
                        "          [--legacy-beat] [--width W] [--height H] [--tier NAME]\n"
                        "          [--fmt auto|f16|half|rgba8] [--seed N] [--shaders dir]\n"
                        "          [--silence-tail N] [--material id] [--materials dir]\n", argv[0]);
        return 2;
    }
    if (fps <= 0) return 2;

    // Stale-build guard: the compiled-in param table must be the one the
    // requested material generated (and the canonical one when no material).
    if (strcmp(material ? material : "", FLUID_MATERIAL)) {
        fprintf(stderr, "[fluidgate] FATAL: binary params are material '%s' but run asked "
                        "for '%s' — rerun gen_params.py and rebuild\n",
                FLUID_MATERIAL, material ? material : "");
        return 2;
    }

    const FluidTier* tier = nullptr;
    for (int i = 0; i < FP::tier_count; ++i)
        if (!strcmp(FP::tiers[i].name, tier_name)) tier = &FP::tiers[i];
    if (!tier) { fprintf(stderr, "[fluidgate] unknown tier %s\n", tier_name); return 2; }

    std::vector<float> wav;
    int wav_rate = 48000;
    if (wav_path && !load_wav(wav_path, wav, wav_rate)) return 2;

    FILE* stats = nullptr;
    if (stats_path) {
        stats = strcmp(stats_path, "-") ? fopen(stats_path, "w") : stdout;
        if (!stats) return 2;
    }

    EGLDisplay dpy = init_egl_display(device);
    if (dpy == EGL_NO_DISPLAY) { fprintf(stderr, "[fluidgate] FATAL: no EGL display\n"); return 3; }
    eglBindAPI(EGL_OPENGL_ES_API);
    const EGLint cfg_attribs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE };
    EGLConfig cfg = nullptr; EGLint ncfg = 0;
    EGLSurface surf = EGL_NO_SURFACE;
    if (eglChooseConfig(dpy, cfg_attribs, &cfg, 1, &ncfg) && ncfg > 0) {
        const EGLint pb[] = { EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE };
        surf = eglCreatePbufferSurface(dpy, cfg, pb);
    }
    if (surf == EGL_NO_SURFACE) { fprintf(stderr, "[fluidgate] FATAL: no ES3 pbuffer\n"); return 3; }
    const EGLint ctx_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctx_attribs);
    if (ctx == EGL_NO_CONTEXT || !eglMakeCurrent(dpy, surf, surf, ctx)) {
        fprintf(stderr, "[fluidgate] FATAL: ES3 context failed 0x%x\n", eglGetError());
        return 3;
    }
    fprintf(stderr, "[fluidgate] GL_RENDERER=%s GL_VERSION=%s\n",
            (const char*)glGetString(GL_RENDERER), (const char*)glGetString(GL_VERSION));

    // ---- format ladder (design §2.3) -------------------------------------
    struct FmtSet {
        const char* name;
        GLenum vel_i, vel_f, scl_i, scl_f, dye_i, dye_f, type;
        bool packed;
    };
    FmtSet rung1 = { "f16",   GL_RG16F, GL_RG, GL_R16F, GL_RED, GL_RGBA16F, GL_RGBA, GL_HALF_FLOAT, false };
    FmtSet rung2 = { "half",  GL_RGBA16F, GL_RGBA, GL_RGBA16F, GL_RGBA, GL_RGBA16F, GL_RGBA, GL_HALF_FLOAT, false };
    FmtSet rung3 = { "rgba8", GL_RGBA8, GL_RGBA, GL_RGBA8, GL_RGBA, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, true };
    FmtSet fmt;
    if (!strcmp(fmt_arg, "rgba8")) fmt = rung3;
    else if (!strcmp(fmt_arg, "half")) fmt = rung2;
    else if (!strcmp(fmt_arg, "f16")) fmt = rung1;
    else {
        if (probe_renderable(rung1.vel_i, rung1.vel_f, rung1.type) &&
            probe_renderable(rung1.scl_i, rung1.scl_f, rung1.type) &&
            probe_renderable(rung1.dye_i, rung1.dye_f, rung1.type)) fmt = rung1;
        else if (probe_renderable(rung2.dye_i, rung2.dye_f, rung2.type)) fmt = rung2;
        else if (probe_renderable(rung3.dye_i, rung3.dye_f, rung3.type)) fmt = rung3;
        else { fprintf(stderr, "[fluidgate] FATAL: no renderable format rung\n"); return 3; }
    }
    if (!probe_renderable(fmt.vel_i, fmt.vel_f, fmt.type)) {
        fprintf(stderr, "[fluidgate] FATAL: forced fmt %s not renderable\n", fmt.name);
        return 3;
    }
    fprintf(stderr, "[fluidgate] format rung: %s\n", fmt.name);

    // ---- programs (exact host prepend contract) --------------------------
    std::string common = read_file(shader_dir + "/fluid_common.glsl");
    if (common.empty()) { fprintf(stderr, "[fluidgate] FATAL: missing %s/fluid_common.glsl\n", shader_dir.c_str()); return 3; }
    std::string prepend = "#version 300 es\nprecision highp float;\n";
    if (fmt.packed) prepend += "#define FLUID_FMT_RGBA8\n";
    prepend += common;

    std::string err;
    std::string vsrc = prepend + read_file(shader_dir + "/fluid_quad.vert");
    GLuint vs = compile_shader(GL_VERTEX_SHADER, vsrc, err);
    if (!vs) { fprintf(stderr, "[fluidgate] FATAL vert: %s\n", err.c_str()); return 3; }

    auto make_prog = [&](const char* file) -> Prog {
        Prog p;
        std::string src = read_file(shader_dir + "/" + file);
        if (src.empty()) { fprintf(stderr, "[fluidgate] FATAL: missing shader %s\n", file); exit(3); }
        GLuint fs = compile_shader(GL_FRAGMENT_SHADER, prepend + src, err);
        if (!fs) { fprintf(stderr, "[fluidgate] FATAL %s: %s\n", file, err.c_str()); exit(3); }
        p.id = glCreateProgram();
        glAttachShader(p.id, vs);
        glAttachShader(p.id, fs);
        glLinkProgram(p.id);
        GLint ok = 0;
        glGetProgramiv(p.id, GL_LINK_STATUS, &ok);
        if (!ok) { fprintf(stderr, "[fluidgate] FATAL link %s\n", file); exit(3); }
        glDeleteShader(fs);
        return p;
    };
    Prog pSplat = make_prog("splat.frag");
    Prog pCurl = make_prog("curl.frag");
    Prog pVort = make_prog("vorticity.frag");
    Prog pDiv = make_prog("divergence.frag");
    Prog pPress = make_prog("pressure.frag");
    Prog pGrad = make_prog("gradient.frag");
    Prog pAdvect = make_prog("advect.frag");
    Prog pBloomPre = make_prog("bloom_prefilter.frag");
    Prog pBlur = make_prog("bloom_blur.frag");

    // Display pass: a material may ship display_<id>.frag as a variant;
    // every other pass is always the canonical shader set.
    Prog pDisplay;
    if (material) {
        std::string vpath = materials_dir + "/" + material + "/display_" + material + ".frag";
        std::string vsrc2 = read_file(vpath);
        if (!vsrc2.empty()) {
            fprintf(stderr, "[fluidgate] material '%s': display variant %s\n", material, vpath.c_str());
            GLuint fs = compile_shader(GL_FRAGMENT_SHADER, prepend + vsrc2, err);
            if (!fs) { fprintf(stderr, "[fluidgate] FATAL %s: %s\n", vpath.c_str(), err.c_str()); return 3; }
            pDisplay.id = glCreateProgram();
            glAttachShader(pDisplay.id, vs);
            glAttachShader(pDisplay.id, fs);
            glLinkProgram(pDisplay.id);
            GLint lok = 0;
            glGetProgramiv(pDisplay.id, GL_LINK_STATUS, &lok);
            if (!lok) { fprintf(stderr, "[fluidgate] FATAL link %s\n", vpath.c_str()); return 3; }
            glDeleteShader(fs);
        } else {
            fprintf(stderr, "[fluidgate] material '%s': no display variant, canonical display.frag\n", material);
            pDisplay = make_prog("display.frag");
        }
    } else {
        pDisplay = make_prog("display.frag");
    }

    // ---- geometry --------------------------------------------------------
    static const float QUAD[] = { -1, -1, 1, -1, -1, 1, 1, 1 };
    GLuint vao, vbo;
    glGenVertexArrays(1, &vao);
    glBindVertexArray(vao);
    glGenBuffers(1, &vbo);
    glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof QUAD, QUAD, GL_STATIC_DRAW);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    glEnableVertexAttribArray(0);
    glDisable(GL_BLEND);
    glDisable(GL_DEPTH_TEST);

    // ---- buffers (per-tier resolutions, design §2.4) ---------------------
    int simW, simH, dyeW, dyeH, bloomW, bloomH;
    get_res(tier->sim, width, height, &simW, &simH);
    get_res(tier->dye, width, height, &dyeW, &dyeH);
    if (dyeW > width || dyeH > height) { dyeW = width; dyeH = height; } // rig clamp
    get_res(tier->bloom, width, height, &bloomW, &bloomH);
    fprintf(stderr, "[fluidgate] tier=%s sim=%dx%d dye=%dx%d bloom=%dx%d jacobi=%d\n",
            tier->name, simW, simH, dyeW, dyeH, bloomW, bloomH, tier->jacobi);

    DoubleFbo vel, dye, press;
    Fbo curlF, divF, bloomA, bloomB;
    bool ok = true;
    ok &= make_fbo(&vel.a, simW, simH, fmt.vel_i, fmt.vel_f, fmt.type, GL_LINEAR);
    ok &= make_fbo(&vel.b, simW, simH, fmt.vel_i, fmt.vel_f, fmt.type, GL_LINEAR);
    ok &= make_fbo(&dye.a, dyeW, dyeH, fmt.dye_i, fmt.dye_f, fmt.type, GL_LINEAR);
    ok &= make_fbo(&dye.b, dyeW, dyeH, fmt.dye_i, fmt.dye_f, fmt.type, GL_LINEAR);
    ok &= make_fbo(&press.a, simW, simH, fmt.scl_i, fmt.scl_f, fmt.type, GL_NEAREST);
    ok &= make_fbo(&press.b, simW, simH, fmt.scl_i, fmt.scl_f, fmt.type, GL_NEAREST);
    ok &= make_fbo(&curlF, simW, simH, fmt.scl_i, fmt.scl_f, fmt.type, GL_NEAREST);
    ok &= make_fbo(&divF, simW, simH, fmt.scl_i, fmt.scl_f, fmt.type, GL_NEAREST);
    ok &= make_fbo(&bloomA, bloomW, bloomH, fmt.dye_i, fmt.dye_f, fmt.type, GL_LINEAR);
    ok &= make_fbo(&bloomB, bloomW, bloomH, fmt.dye_i, fmt.dye_f, fmt.type, GL_LINEAR);
    if (!ok) { fprintf(stderr, "[fluidgate] FATAL: FBO allocation failed\n"); return 3; }

    // In RGBA8 mode "zero" velocity/pressure/etc is the 0.5 gray midpoint —
    // reinitialize the packed sim buffers to encoded zero.
    if (fmt.packed) {
        glClearColor(0.5f, 0.5f, 0.5f, 1.0f);
        for (Fbo* f : { &vel.a, &vel.b, &press.a, &press.b, &curlF, &divF }) {
            glBindFramebuffer(GL_FRAMEBUFFER, f->fbo);
            glViewport(0, 0, f->w, f->h);
            glClear(GL_COLOR_BUFFER_BIT);
        }
        glClearColor(0, 0, 0, 1);
    }

    const float drawAspect = (float)width / (float)height;
    const float simAspect = (float)simW / (float)simH;
    const float dyeAspect = (float)dyeW / (float)dyeH;
    const float dt = 1.0f / (float)fps;
    const float bloomThreshold = fmt.packed ? FP::bloom_threshold_rgba8 : FP::bloom_threshold;

    const int sample_rate = wav_path ? wav_rate : 48000;
    const int samples_per_frame = sample_rate / fps;

    AudioSim audio(sample_rate);
    Conductor conductor(seed, tier->walkers, tier->walkers <= 2 ? FP::pulse_arms_low : FP::pulse_arms,
                        tier->walkers <= 2, drawAspect, fps);
    std::vector<SplatCmd> splats;
    FrameDrives drives = { FP::curl_min, FP::vel_dissipation_calm, FP::dye_dissipation_calm, 0.0f };

    std::vector<unsigned char> px((size_t)width * height * 4);
    std::vector<unsigned char> prev((size_t)width * height * 4);
    std::vector<float> monoChunk(samples_per_frame);
    size_t wav_pos = 0;
    double t = 0.0;
    bool have_prev = false;
    double lum = -1.0;
    float prevBeat = 0;
    bool nan_seen = false;
    std::string dump_base = std::string("fluid_") +
                            (material ? std::string(material) + "_" : std::string()) + tier->name +
                            (v1_mode ? "_v1" : "") + (fmt.packed ? "_rgba8" : "");

    for (int f = 0; f < frames; ++f) {
        double sim_time = (double)f / fps;
        double sq = 0.0;
        bool silent_frame = silence_tail > 0 && f >= frames - silence_tail;
        if (wav_path && !silent_frame) {
            for (int s = 0; s < samples_per_frame; ++s) {
                float l = 0.f, r = 0.f;
                if (wav_pos < wav.size() / 2) {
                    l = wav[2 * wav_pos]; r = wav[2 * wav_pos + 1];
                }
                ++wav_pos;
                monoChunk[s] = l;
                sq += 0.5 * (l * (double)l + r * (double)r);
            }
        } else if (!wav_path && !silent_frame) {
            for (int s = 0; s < samples_per_frame; ++s) {
                float v = 0.4f * sinf(2.f * 3.14159265f * 220.f * (float)t)
                        * (0.6f + 0.4f * sinf(2.f * 3.14159265f * 2.f * (float)t));
                monoChunk[s] = v;
                t += 1.0 / sample_rate;
                sq += v * (double)v;
            }
        } else {
            memset(monoChunk.data(), 0, monoChunk.size() * sizeof(float));
        }
        audio.feed(monoChunk.data(), samples_per_frame);
        float beatNow = audio.beatProcess(sim_time, dt, legacy_beat);

        // ---- conditioning (design §3.1): ANALYSIS-rate values ------------
        auto shape = [](float v, float gain) {
            return powf(clampf(v * gain, 0.0f, 1.0f), FP::gain_shape_pow);
        };
        Features feat;
        feat.nE = shape(audio.smoothEnergy, FP::gain_energy);
        feat.nB = shape(audio.smoothBass, FP::gain_bass);
        feat.nM = shape(audio.smoothMid, FP::gain_mid);
        feat.nT = shape(audio.smoothTreble, FP::gain_treble);
        if (v1_mode) {
            // v1 fallback: conductor-side slow EMA of nEnergy stands in for
            // the missing slowEnergy/phrase envelopes.
            conductor.v1Slow += (feat.nE - conductor.v1Slow) * clampf(dt / 1.4f, 0.0f, 1.0f);
            feat.nS = conductor.v1Slow;
            feat.nP = conductor.v1Slow;
        } else {
            feat.nS = shape(audio.slowEnergy, FP::gain_slow);
            feat.nP = shape(audio.phrase, FP::gain_phrase);
        }
        feat.cent = audio.centEma;
        feat.nFlux = audio.nFlux();
        feat.beatEdge = beatNow > 0.99f && prevBeat <= 0.99f;
        prevBeat = beatNow;

        conductor.frame(feat, dt, sim_time, splats, &drives);

        // ================= pass graph (design §2.2) =======================
        // 1. splats
        for (const SplatCmd& c : splats) {
            float radius = FP::splat_radius * c.radiusScale;
            if (drawAspect > 1.0f) radius *= drawAspect;
            pSplat.use();
            // velocity
            pSplat.f2("u_texel", 1.0f / simW, 1.0f / simH);
            bind_tex(0, vel.read().tex);
            pSplat.i1("u_base", 0);
            pSplat.f2("u_center", c.x, c.y);
            pSplat.f3("u_value", c.dx, c.dy, 0.0f);
            pSplat.f1("u_radius", radius);
            pSplat.f1("u_aspect", simAspect);
            pSplat.f1("u_dye_max", FP::dye_max);
            // Material hook: how the dye ceiling is applied. 0 = per-channel
            // min (Aurora — piled dye drifts to white); 1 = hue-preserving
            // rescale (marble — paint saturates to a flat opaque color).
            pSplat.f1("u_dye_clamp_hue", FP::dye_clamp_hue);
            pSplat.f1("u_is_velocity", 1.0f);
            bind_target(&vel.write(), width, height);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            vel.swap();
            // dye
            pSplat.f2("u_texel", 1.0f / dyeW, 1.0f / dyeH);
            bind_tex(0, dye.read().tex);
            pSplat.f3("u_value", c.r, c.g, c.b);
            pSplat.f1("u_aspect", dyeAspect);
            pSplat.f1("u_is_velocity", 0.0f);
            bind_target(&dye.write(), width, height);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            dye.swap();
        }

        float simTexX = 1.0f / simW, simTexY = 1.0f / simH;
        // 2. curl
        pCurl.use();
        pCurl.f2("u_texel", simTexX, simTexY);
        bind_tex(0, vel.read().tex);
        pCurl.i1("u_velocity", 0);
        bind_target(&curlF, width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        // 3. vorticity confinement
        pVort.use();
        pVort.f2("u_texel", simTexX, simTexY);
        bind_tex(0, vel.read().tex);
        bind_tex(1, curlF.tex);
        pVort.i1("u_velocity", 0);
        pVort.i1("u_curl", 1);
        // Buoyancy hook: density (dye luminance) drives a vertical body
        // force. drives.buoy is 0 without a material that enables it, which
        // reduces the pass to the original confinement-only math.
        bind_tex(2, dye.read().tex);
        pVort.i1("u_dye", 2);
        pVort.f1("u_buoyancy", drives.buoy);
        pVort.f1("u_curl_strength", drives.curl);
        pVort.f1("u_dt", dt);
        pVort.f1("u_vel_clamp", FP::vel_clamp);
        bind_target(&vel.write(), width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        vel.swap();
        // 4. divergence
        pDiv.use();
        pDiv.f2("u_texel", simTexX, simTexY);
        bind_tex(0, vel.read().tex);
        pDiv.i1("u_velocity", 0);
        bind_target(&divF, width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        // 5+6. pressure decay clear (folded into iteration 0) + Jacobi
        pPress.use();
        pPress.f2("u_texel", simTexX, simTexY);
        bind_tex(0, divF.tex);
        pPress.i1("u_divergence", 0);
        for (int it = 0; it < tier->jacobi; ++it) {
            pPress.f1("u_prev_scale", it == 0 ? FP::pressure_decay : 1.0f);
            bind_tex(1, press.read().tex);
            pPress.i1("u_pressure", 1);
            bind_target(&press.write(), width, height);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            press.swap();
        }
        // 7. gradient subtract
        pGrad.use();
        pGrad.f2("u_texel", simTexX, simTexY);
        bind_tex(0, press.read().tex);
        bind_tex(1, vel.read().tex);
        pGrad.i1("u_pressure", 0);
        pGrad.i1("u_velocity", 1);
        bind_target(&vel.write(), width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        vel.swap();
        // 8. advect velocity (self)
        pAdvect.use();
        pAdvect.f2("u_texel", simTexX, simTexY);
        pAdvect.f2("u_vel_texel", simTexX, simTexY);
        bind_tex(0, vel.read().tex);
        pAdvect.i1("u_velocity", 0);
        pAdvect.i1("u_source", 0);
        pAdvect.f1("u_dt", dt);
        pAdvect.f1("u_dissipation", drives.velDiss);
        pAdvect.f1("u_is_velocity", 1.0f);
        bind_target(&vel.write(), width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        vel.swap();
        // 9. advect dye
        pAdvect.f2("u_texel", 1.0f / dyeW, 1.0f / dyeH);
        bind_tex(0, vel.read().tex);
        bind_tex(1, dye.read().tex);
        pAdvect.i1("u_velocity", 0);
        pAdvect.i1("u_source", 1);
        pAdvect.f1("u_dissipation", drives.dyeDiss);
        pAdvect.f1("u_is_velocity", 0.0f);
        bind_target(&dye.write(), width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        dye.swap();
        // 10. bloom prefilter
        pBloomPre.use();
        pBloomPre.f2("u_texel", 1.0f / bloomW, 1.0f / bloomH);
        bind_tex(0, dye.read().tex);
        pBloomPre.i1("u_source", 0);
        pBloomPre.f1("u_threshold", bloomThreshold);
        pBloomPre.f1("u_knee", FP::bloom_knee);
        bind_target(&bloomA, width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        // 11. separable blur, spread ladder
        pBlur.use();
        pBlur.f2("u_texel", 1.0f / bloomW, 1.0f / bloomH);
        for (int bi = 0; bi < tier->n_blur; ++bi) {
            float s = (float)tier->blur_ladder[bi];
            bind_tex(0, bloomA.tex);
            pBlur.i1("u_source", 0);
            pBlur.f2("u_dir", s / bloomW, 0.0f);
            bind_target(&bloomB, width, height);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            bind_tex(0, bloomB.tex);
            pBlur.f2("u_dir", 0.0f, s / bloomH);
            bind_target(&bloomA, width, height);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        // 12. display
        pDisplay.use();
        pDisplay.f2("u_texel", 1.0f / dyeW, 1.0f / dyeH);
        bind_tex(0, dye.read().tex);
        bind_tex(1, bloomA.tex);
        pDisplay.i1("u_dye", 0);
        pDisplay.i1("u_bloom", 1);
        pDisplay.f1("u_bloom_intensity", FP::bloom_intensity);
        pDisplay.f1("u_base_glow", FP::base_glow);
        pDisplay.f1("u_vignette", FP::vignette);
        pDisplay.f1("u_exposure", FP::exposure);
        pDisplay.f1("u_dither", FP::dither);
        pDisplay.f1("u_time", (float)sim_time);
        pDisplay.f3("u_glow_a", FP::glow_a[0], FP::glow_a[1], FP::glow_a[2]);
        pDisplay.f3("u_glow_b", FP::glow_b[0], FP::glow_b[1], FP::glow_b[2]);
        bind_target(nullptr, width, height);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

        // ---- readback + stats (glsl_gate-identical TSV shape) ------------
        bool want_stats = stats != nullptr;
        bool want_dump = dump_dir && dump_every > 0 && ((f + 1) % dump_every == 0);
        bool last_frame = (f == frames - 1);
        if (want_stats || want_dump || last_frame) {
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
            double acc = 0.0;
            for (size_t i = 0; i < px.size(); i += 4)
                acc += 0.2126 * px[i] + 0.7152 * px[i + 1] + 0.0722 * px[i + 2];
            lum = acc / (width * height);
            if (lum != lum || (f > 30 && lum <= 0.0)) nan_seen = true;
            if (want_stats) {
                double dacc = 0.0;
                if (have_prev) {
                    for (size_t i = 0; i < px.size(); i += 4)
                        dacc += fabs((double)px[i] - prev[i])
                              + fabs((double)px[i + 1] - prev[i + 1])
                              + fabs((double)px[i + 2] - prev[i + 2]);
                    dacc /= (double)(width * height) * 3.0;
                }
                double sat = 0.0;
                for (size_t i = 0; i < px.size(); i += 4) {
                    unsigned char mx = px[i] > px[i+1] ? px[i] : px[i+1];
                    if (px[i+2] > mx) mx = px[i+2];
                    unsigned char mn = px[i] < px[i+1] ? px[i] : px[i+1];
                    if (px[i+2] < mn) mn = px[i+2];
                    sat += mx - mn;
                }
                sat /= (double)(width * height);
                double edge = 0.0;
                long ecnt = 0;
                for (int yy = 2; yy < height - 2; yy += 2) {
                    for (int xx = 2; xx < width - 2; xx += 2) {
                        const unsigned char* c = &px[(yy * width + xx) * 4];
                        const unsigned char* r = &px[(yy * width + xx + 2) * 4];
                        const unsigned char* u = &px[((yy + 2) * width + xx) * 4];
                        double lc = 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2];
                        double lr = 0.299 * r[0] + 0.587 * r[1] + 0.114 * r[2];
                        double lu = 0.299 * u[0] + 0.587 * u[1] + 0.114 * u[2];
                        edge += fabs(lr - lc) + fabs(lu - lc);
                        ++ecnt;
                    }
                }
                edge /= (double)(ecnt > 0 ? ecnt : 1);
                double rms = sqrt(sq / samples_per_frame);
                fprintf(stats, "%d\t%.5f\t%.3f\t%.3f\t%.3f\t%.3f\n", f, rms, lum,
                        have_prev ? dacc : 0.0, sat, edge);
                memcpy(prev.data(), px.data(), px.size());
                have_prev = true;
            }
            if (want_dump) dump_ppm(dump_dir, dump_base.c_str(), f, px, width, height);
            else if (last_frame && dump_dir && dump_every <= 0)
                dump_ppm(dump_dir, dump_base.c_str(), -1, px, width, height);
        }
    }

    printf("RESULT\tfluid%s%s:%s\t%s\tlum=%.2f\tparams=%s fmt=%s seed=%u%s%s\n",
           material ? "/" : "", material ? material : "", tier->name,
           nan_seen ? "FAIL" : "PASS", lum,
           FLUID_PARAMS_HASH, fmt.name, seed,
           v1_mode ? " v1" : "", nan_seen ? " NAN" : "");
    fflush(stdout);
    if (stats && stats != stdout) fclose(stats);

    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, surf);
    eglDestroyContext(dpy, ctx);
    eglTerminate(dpy);
    return nan_seen ? 1 : 0;
}
