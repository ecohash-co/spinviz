// glsl_gate.cpp — headless SpinViz ambient-GLSL gate, v1 (2026-08-31).
//
// Renders a single-pass fullscreen fragment shader against the SpinViz
// cinematic/ambient uniform contract (docs/gen5-native-visuals-dossier.md
// Appendix A) exactly the way the shipped apps do:
//   - Android: visualizer-core ShaderRenderer.kt + FFTAnalyzer.kt +
//     BeatDetector.kt (Ambient display mode, ShaderVisualizerRenderer path)
//   - tvOS: ShaderGLView.swift + ShaderAudio.swift + ShaderAudioLogic.swift
//
// Contract replicated here:
//   - real OpenGL ES 2.0 context (NVIDIA libGLESv2 via EGL device platform),
//     so shaders compile as version-less GLSL ES 1.00 exactly like devices.
//   - fixed shared vertex shader (fullscreen quad, v_uv 0..1, (0,0)=bottom-left)
//   - uniforms: u_time u_bass u_mid u_treble u_energy u_beat u_tempo
//     u_resolution u_fft (512x1 LUMINANCE 8-bit) u_waveform (1024x1
//     LUMINANCE 8-bit, bipolar (v+1)/2) u_slowEnergy u_phrase
//   - audio features: first-channel PCM -> 1024-pt Hann radix-2 FFT,
//     mags sqrt/512 clamped 0..1, bands 20-250/250-4000/4000-16000 Hz
//     (bins 0-5/5-85/85-341 @48k), band mean, energy = sum(mag)/512,
//     EMA alpha 0.3 at analysis rate (~47 Hz), then per-RENDER-frame lerp
//     0.12 (beat 0.25) — both platforms.
//   - beat: Android BeatDetector — 64-frame running mean of smoothed bass,
//     fire when bass > 1.4*avg && avg > 0.01 && cooldown 200 ms, snap 1,
//     time-based decay 0.85^(dt / (1/30 s)) (half-life 142.2 ms at any fps),
//     floor 0.01. Clocked on simulated time. --legacy-beat restores the old
//     per-render-frame *0.85 decay (30 fps: 142 ms, 60 fps: 71 ms) for
//     historical score comparison.
//   - v2 weather envelopes (tvOS ShaderAudioLogic): u_slowEnergy = EMA
//     alpha 0.015 of energy; u_phrase = EMA alpha 0.002 of
//     0.6*energy + 0.4*bass. --v1 pins both to 0 (v1-engine fallback test).
//   - u_tempo is fed 0 (tvOS ships 0; contract forbids depending on it).
//   - single pass, NO bloom/feedback: the engine post graph is engine-owned
//     and the contract requires every scene to look acceptable bare
//     (silent v1 fallback). Judging the bare scene is judging the contract.
//
// Output: identical RESULT + stats TSV shape to preset_gate v3, so
// score_reactivity.py works unchanged.
//
// Build:
//   g++ -O2 -o glsl_gate glsl_gate.cpp -lEGL -lGLESv2 -lm
//
// Usage:
//   ./glsl_gate [--frames N] [--fps N] [--wav f.wav] [--stats f.tsv|-]
//               [--dump dir] [--dump-every N] [--device cudaN] [--v1]
//               [--legacy-beat] [--width W] [--height H] shader.glsl [...]
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cmath>
#include <string>
#include <vector>

#include <GLES2/gl2.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>

#ifndef EGL_CUDA_DEVICE_NV
#define EGL_CUDA_DEVICE_NV 0x323A
#endif

// ---------------------------------------------------------------------------
// EGL init — same device-platform logic as preset_gate v3, but GLES2 API.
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
                        fprintf(stderr, "[glslgate] EGL device %d (cuda=%ld) initialized (EGL %d.%d)\n",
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
        if (eglInitialize(d, &maj, &min)) {
            fprintf(stderr, "[glslgate] default EGL display initialized (EGL %d.%d)\n", maj, min);
            return d;
        }
    }
    return EGL_NO_DISPLAY;
}

// ---------------------------------------------------------------------------
// WAV loader — verbatim from preset_gate v3 (PCM16 / float32, -> stereo).
// ---------------------------------------------------------------------------
static bool load_wav(const char* path, std::vector<float>& stereo, int& sample_rate)
{
    FILE* fp = fopen(path, "rb");
    if (!fp) { fprintf(stderr, "[glslgate] cannot open wav %s\n", path); return false; }
    unsigned char hdr[12];
    if (fread(hdr, 1, 12, fp) != 12 || memcmp(hdr, "RIFF", 4) || memcmp(hdr + 8, "WAVE", 4)) {
        fprintf(stderr, "[glslgate] %s: not a RIFF WAVE\n", path); fclose(fp); return false;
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
            if (fread(data.data(), 1, sz, fp) != sz) { fprintf(stderr, "[glslgate] %s: short data chunk\n", path); fclose(fp); return false; }
        } else {
            fseek(fp, (long)((sz + 1) & ~1u), SEEK_CUR);
            continue;
        }
        if (sz & 1) fseek(fp, 1, SEEK_CUR);
    }
    fclose(fp);
    if (data.empty() || channels < 1 || sample_rate <= 0) {
        fprintf(stderr, "[glslgate] %s: missing fmt/data\n", path); return false;
    }
    size_t nsamp = 0;
    std::vector<float> raw;
    if (fmt == 1 && bits == 16) {
        nsamp = data.size() / 2 / channels;
        raw.resize(nsamp * channels);
        const short* s = (const short*)data.data();
        for (size_t i = 0; i < nsamp * channels; ++i)
            raw[i] = s[i] / 32768.0f;
    } else if (fmt == 3 && bits == 32) {
        nsamp = data.size() / 4 / channels;
        raw.assign((const float*)data.data(), (const float*)data.data() + nsamp * channels);
    } else {
        fprintf(stderr, "[glslgate] %s: unsupported wav fmt=%d bits=%d\n", path, fmt, bits);
        return false;
    }
    stereo.resize(nsamp * 2);
    for (size_t i = 0; i < nsamp; ++i) {
        float l = raw[i * channels];
        float r = channels >= 2 ? raw[i * channels + 1] : l;
        stereo[2 * i] = l;
        stereo[2 * i + 1] = r;
    }
    fprintf(stderr, "[glslgate] wav %s: %zu samples @ %d Hz, %d ch -> stereo\n",
            path, nsamp, sample_rate, channels);
    return true;
}

static void dump_ppm(const char* dump_dir, const char* file, int frame_or_neg,
                     const std::vector<unsigned char>& px, int width, int height)
{
    std::string base(file);
    size_t slash = base.find_last_of('/');
    if (slash != std::string::npos) base = base.substr(slash + 1);
    for (auto& ch : base) if (ch == ' ') ch = '_';
    char suffix[32] = "";
    if (frame_or_neg >= 0) snprintf(suffix, sizeof suffix, "_f%04d", frame_or_neg);
    std::string out = std::string(dump_dir) + "/" + base + suffix + ".ppm";
    FILE* fp = fopen(out.c_str(), "wb");
    if (!fp) return;
    fprintf(fp, "P6\n%d %d\n255\n", width, height);
    for (int row = height - 1; row >= 0; --row) {
        for (int col = 0; col < width; ++col) {
            const unsigned char* p = &px[(row * width + col) * 4];
            fwrite(p, 1, 3, fp);
        }
    }
    fclose(fp);
    fprintf(stderr, "[glslgate] dumped %s\n", out.c_str());
}

// ---------------------------------------------------------------------------
// Audio feature simulator — bit-faithful port of the app analysis chain.
//   FFTAnalyzer.kt: ring buffer, Hann, radix-2 FFT, mags sqrt/512, band
//   means, energy = sum(unclamped mag)/512, EMA alpha 0.3.
//   BeatDetector.kt: 64-history running mean, 1.4x threshold, 200 ms
//   cooldown, decay 0.85 (clock = simulated time, not wall clock).
//   ShaderAudioLogic.swift: slowEnergy EMA 0.015, phrase EMA 0.002 of
//   0.6*energy + 0.4*bass (computed per analysis frame, like tvOS).
// ---------------------------------------------------------------------------
// Beat decay / render-lerp factors — time-based, 30 fps anchor (BeatDetector.kt /
// ShaderAudioLogic.swift). 0.85^dt/(1/30 s) → half-life 142.2 ms at any cadence;
// the 30 fps anchor returns the exact constants so 30 fps runs stay bit-identical.
static constexpr double BEAT_ANCHOR_DT = 1.0 / 30.0;
static constexpr float BEAT_DECAY = 0.85f;
static constexpr float BEAT_SMOOTH_RATE = 0.25f;
static constexpr double BEAT_MAX_DT = 0.25;

static float beatDecayFactor(double dt, bool legacy)
{
    if (legacy) return BEAT_DECAY;
    if (dt < 0) dt = 0;
    if (dt > BEAT_MAX_DT) dt = BEAT_MAX_DT;
    if (fabs(dt - BEAT_ANCHOR_DT) < 1e-9) return BEAT_DECAY;
    return (float)pow((double)BEAT_DECAY, dt / BEAT_ANCHOR_DT);
}

static float beatSmoothAlpha(double dt, bool legacy)
{
    if (legacy) return BEAT_SMOOTH_RATE;
    if (dt < 0) dt = 0;
    if (dt > BEAT_MAX_DT) dt = BEAT_MAX_DT;
    if (fabs(dt - BEAT_ANCHOR_DT) < 1e-9) return BEAT_SMOOTH_RATE;
    return (float)(1.0 - pow((double)(1.0f - BEAT_SMOOTH_RATE), dt / BEAT_ANCHOR_DT));
}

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

    // analysis-rate outputs (EMA-smoothed, ~47 Hz)
    float smoothBass = 0, smoothMid = 0, smoothTreble = 0, smoothEnergy = 0;
    float mags[HALF_FFT] = {0};       // clamped 0..1
    float waveform[FFT_SIZE] = {0};   // -1..1

    // BeatDetector state
    float energyHistory[64] = {0};
    int histPos = 0, histFilled = 0;
    double lastBeatTime = -1e9;
    float beatValue = 0;

    // v2 weather envelopes (analysis rate)
    float slowEnergy = 0, phrase = 0;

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

    // Android FFTAnalyzer.feedPcm reads the FIRST channel only.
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

    // Call once per render frame AFTER feed(), like ShaderVisualizerRenderer.
    // simTime in seconds (fixed timestep), replaces wall clock; dt is the
    // elapsed time since the previous call (seconds). legacy restores the old
    // per-call *0.85 decay for historical comparison.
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
            beatValue *= beatDecayFactor(dt, legacy);
            if (beatValue < 0.01f) beatValue = 0.0f;
        }
        return beatValue;
    }

private:
    void analyze()
    {
        int wp = writePos;
        for (int i = 0; i < FFT_SIZE; ++i) {
            float s = ring[(wp + i) % FFT_SIZE];
            waveform[i] = s;
            re[i] = s * hann[i];
            im[i] = 0.0f;
        }
        fft();
        float totalEnergy = 0;
        float rawMags[HALF_FFT];
        for (int i = 0; i < HALF_FFT; ++i) {
            float m = sqrtf(re[i] * re[i] + im[i] * im[i]) / MAG_SCALE;
            rawMags[i] = m;                 // energy uses unclamped (Kotlin quirk)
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
        (void)rawMags;

        smoothBass += EMA_ALPHA * (rawBass - smoothBass);
        smoothMid += EMA_ALPHA * (rawMid - smoothMid);
        smoothTreble += EMA_ALPHA * (rawTreble - smoothTreble);
        smoothEnergy += EMA_ALPHA * (rawEnergy - smoothEnergy);

        // tvOS v2 weather envelopes (ShaderAudioLogic constants)
        slowEnergy += 0.015f * (smoothEnergy - slowEnergy);
        float phraseTarget = 0.6f * smoothEnergy + 0.4f * smoothBass;
        if (phraseTarget > 1) phraseTarget = 1;
        phrase += 0.002f * (phraseTarget - phrase);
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
// GL helpers
// ---------------------------------------------------------------------------
// Exact copy of android-tv/visualizer-core assets/shaders/vertex_quad.glsl
// (== apple-tv Shaders/vertex_quad.glsl — byte-identical per contract).
static const char* VERTEX_SRC =
    "attribute vec2 a_position;\n"
    "attribute vec2 a_uv;\n"
    "varying vec2 v_uv;\n"
    "\n"
    "void main() {\n"
    "    v_uv = a_uv;\n"
    "    gl_Position = vec4(a_position, 0.0, 1.0);\n"
    "}\n";

static GLuint compile_shader(GLenum type, const char* src, std::string& err)
{
    GLuint sh = glCreateShader(type);
    glShaderSource(sh, 1, &src, nullptr);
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

static void setup_lum_texture(GLuint tex, int width)
{
    glBindTexture(GL_TEXTURE_2D, tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    std::vector<unsigned char> zeros(width, 0);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_LUMINANCE, width, 1, 0,
                 GL_LUMINANCE, GL_UNSIGNED_BYTE, zeros.data());
}

static std::string read_file(const char* path)
{
    FILE* fp = fopen(path, "rb");
    if (!fp) return "";
    std::string s;
    char buf[8192];
    size_t n;
    while ((n = fread(buf, 1, sizeof buf, fp)) > 0) s.append(buf, n);
    fclose(fp);
    return s;
}

int main(int argc, char** argv)
{
    int width = 640, height = 360, frames = 90, fps = 60;
    int dump_every = 0, device = -1;
    bool v1_mode = false;
    bool legacy_beat = false;
    std::vector<const char*> files;
    const char* dump_dir = nullptr;
    const char* wav_path = nullptr;
    const char* stats_path = nullptr;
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
        if (!strcmp(argv[i], "--v1")) { v1_mode = true; continue; }
        if (!strcmp(argv[i], "--legacy-beat")) { legacy_beat = true; continue; }
        files.push_back(argv[i]);
    }
    if (files.empty() || fps <= 0) {
        fprintf(stderr, "usage: %s [--frames N] [--fps N] [--wav f.wav] [--stats f.tsv|-]\n"
                        "          [--dump dir] [--dump-every N] [--device cudaN] [--v1]\n"
                        "          [--legacy-beat] [--width W] [--height H] shader.glsl [...]\n", argv[0]);
        return 2;
    }

    std::vector<float> wav;       // interleaved stereo
    int wav_rate = 48000;
    if (wav_path && !load_wav(wav_path, wav, wav_rate)) return 2;

    FILE* stats = nullptr;
    if (stats_path) {
        stats = strcmp(stats_path, "-") ? fopen(stats_path, "w") : stdout;
        if (!stats) { fprintf(stderr, "[glslgate] cannot open stats file %s\n", stats_path); return 2; }
    }

    EGLDisplay dpy = init_egl_display(device);
    if (dpy == EGL_NO_DISPLAY) { fprintf(stderr, "[glslgate] FATAL: no EGL display\n"); return 3; }

    eglBindAPI(EGL_OPENGL_ES_API);

    const EGLint cfg_attribs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE };
    EGLConfig cfg = nullptr; EGLint ncfg = 0;
    EGLSurface surf = EGL_NO_SURFACE;
    if (eglChooseConfig(dpy, cfg_attribs, &cfg, 1, &ncfg) && ncfg > 0) {
        const EGLint pb[] = { EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE };
        surf = eglCreatePbufferSurface(dpy, cfg, pb);
    }
    if (surf == EGL_NO_SURFACE) {
        fprintf(stderr, "[glslgate] FATAL: no ES2 pbuffer surface (0x%x)\n", eglGetError());
        return 3;
    }
    const EGLint ctx_attribs[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctx_attribs);
    if (ctx == EGL_NO_CONTEXT) { fprintf(stderr, "[glslgate] FATAL: eglCreateContext failed 0x%x\n", eglGetError()); return 3; }
    if (!eglMakeCurrent(dpy, surf, surf, ctx)) {
        fprintf(stderr, "[glslgate] FATAL: eglMakeCurrent failed 0x%x\n", eglGetError());
        return 3;
    }
    fprintf(stderr, "[glslgate] GL_RENDERER=%s GL_VERSION=%s GLSL=%s\n",
            (const char*)glGetString(GL_RENDERER), (const char*)glGetString(GL_VERSION),
            (const char*)glGetString(GL_SHADING_LANGUAGE_VERSION));

    // Shared GL state (mirrors ShaderRenderer.onSurfaceCreated)
    glClearColor(0, 0, 0, 1);
    glDisable(GL_DEPTH_TEST);
    glViewport(0, 0, width, height);

    static const float QUAD_VERTICES[] = { -1,-1,  1,-1,  -1,1,  1,1 };
    static const float QUAD_UVS[]      = {  0,0,  1,0,   0,1,  1,1 };

    GLuint texs[2];
    glGenTextures(2, texs);
    GLuint fftTex = texs[0], wavTex = texs[1];
    setup_lum_texture(fftTex, 512);
    setup_lum_texture(wavTex, 1024);

    std::string vs_err;
    GLuint vs = compile_shader(GL_VERTEX_SHADER, VERTEX_SRC, vs_err);
    if (!vs) { fprintf(stderr, "[glslgate] FATAL: vertex shader: %s\n", vs_err.c_str()); return 3; }

    const int sample_rate = wav_path ? wav_rate : 48000;
    const int samples_per_frame = sample_rate / fps;

    std::vector<unsigned char> px(width * height * 4);
    std::vector<unsigned char> prev(width * height * 4);
    unsigned char fftBytes[512], wavBytes[1024];
    std::vector<float> monoChunk(samples_per_frame);

    for (const char* file : files) {
        std::string frag_src = read_file(file);
        bool failed = false;
        std::string fail_msg;
        double lum = -1.0;

        if (frag_src.empty()) {
            failed = true;
            fail_msg = "cannot read shader file";
        }

        GLuint prog = 0;
        if (!failed) {
            std::string err;
            GLuint fs = compile_shader(GL_FRAGMENT_SHADER, frag_src.c_str(), err);
            if (!fs) {
                failed = true;
                fail_msg = "fragment compile: " + err;
                fprintf(stderr, "[glslgate] %s compile error:\n%s\n", file, err.c_str());
            } else {
                prog = glCreateProgram();
                glAttachShader(prog, vs);
                glAttachShader(prog, fs);
                glLinkProgram(prog);
                GLint ok = 0;
                glGetProgramiv(prog, GL_LINK_STATUS, &ok);
                if (!ok) {
                    char log[4096] = {0};
                    glGetProgramInfoLog(prog, sizeof log - 1, nullptr, log);
                    failed = true;
                    fail_msg = std::string("link: ") + log;
                    fprintf(stderr, "[glslgate] %s link error:\n%s\n", file, log);
                    glDeleteProgram(prog);
                    prog = 0;
                }
                glDeleteShader(fs);
            }
        }

        if (!failed) {
            glUseProgram(prog);
            GLint uTime = glGetUniformLocation(prog, "u_time");
            GLint uBass = glGetUniformLocation(prog, "u_bass");
            GLint uMid = glGetUniformLocation(prog, "u_mid");
            GLint uTreble = glGetUniformLocation(prog, "u_treble");
            GLint uEnergy = glGetUniformLocation(prog, "u_energy");
            GLint uBeat = glGetUniformLocation(prog, "u_beat");
            GLint uTempo = glGetUniformLocation(prog, "u_tempo");
            GLint uSlowEnergy = glGetUniformLocation(prog, "u_slowEnergy");
            GLint uPhrase = glGetUniformLocation(prog, "u_phrase");
            GLint uRes = glGetUniformLocation(prog, "u_resolution");
            GLint uFft = glGetUniformLocation(prog, "u_fft");
            GLint uWav = glGetUniformLocation(prog, "u_waveform");
            GLint aPos = glGetAttribLocation(prog, "a_position");
            GLint aUv = glGetAttribLocation(prog, "a_uv");

            AudioSim audio(sample_rate);
            // render-frame lerped values (ShaderRenderer / ShaderGLView)
            float rBass = 0, rMid = 0, rTreble = 0, rEnergy = 0, rBeat = 0;
            float rSlow = 0, rPhrase = 0;
            size_t wav_pos = 0;
            double t = 0.0;  // synthetic clock
            bool have_prev = false;

            for (int f = 0; f < frames; ++f) {
                double sim_time = (double)f / fps;
                double sq = 0.0;
                if (wav_path) {
                    for (int s = 0; s < samples_per_frame; ++s) {
                        float l = 0.f, r = 0.f;
                        if (wav_pos < wav.size() / 2) {
                            l = wav[2 * wav_pos]; r = wav[2 * wav_pos + 1];
                        }
                        ++wav_pos;
                        monoChunk[s] = l;  // Android FFTAnalyzer: first channel
                        sq += 0.5 * (l * (double)l + r * (double)r);
                    }
                } else {
                    for (int s = 0; s < samples_per_frame; ++s) {
                        float v = 0.4f * sinf(2.f * 3.14159265f * 220.f * (float)t)
                                * (0.6f + 0.4f * sinf(2.f * 3.14159265f * 2.f * (float)t));
                        monoChunk[s] = v;
                        t += 1.0 / sample_rate;
                        sq += v * (double)v;
                    }
                }
                audio.feed(monoChunk.data(), samples_per_frame);
                float beatNow = audio.beatProcess(sim_time, 1.0 / fps, legacy_beat);

                // per-render-frame smoothing (0.12, beat 0.25 — both apps)
                rBass += (audio.smoothBass - rBass) * 0.12f;
                rMid += (audio.smoothMid - rMid) * 0.12f;
                rTreble += (audio.smoothTreble - rTreble) * 0.12f;
                rEnergy += (audio.smoothEnergy - rEnergy) * 0.12f;
                rBeat += (beatNow - rBeat) * beatSmoothAlpha(1.0 / fps, legacy_beat);
                float slowTarget = v1_mode ? 0.f : audio.slowEnergy;
                float phraseTarget = v1_mode ? 0.f : audio.phrase;
                rSlow += (slowTarget - rSlow) * 0.12f;
                rPhrase += (phraseTarget - rPhrase) * 0.12f;

                glClear(GL_COLOR_BUFFER_BIT);
                glUseProgram(prog);
                if (uTime >= 0) glUniform1f(uTime, (float)sim_time);
                if (uBass >= 0) glUniform1f(uBass, rBass);
                if (uMid >= 0) glUniform1f(uMid, rMid);
                if (uTreble >= 0) glUniform1f(uTreble, rTreble);
                if (uEnergy >= 0) glUniform1f(uEnergy, rEnergy);
                if (uBeat >= 0) glUniform1f(uBeat, rBeat);
                if (uTempo >= 0) glUniform1f(uTempo, 0.0f);  // tvOS ships 0
                if (uSlowEnergy >= 0) glUniform1f(uSlowEnergy, rSlow);
                if (uPhrase >= 0) glUniform1f(uPhrase, rPhrase);
                if (uRes >= 0) glUniform2f(uRes, (float)width, (float)height);

                if (uFft >= 0) {
                    for (int i = 0; i < 512; ++i) {
                        float v = audio.mags[i];
                        v = v < 0 ? 0 : (v > 1 ? 1 : v);
                        fftBytes[i] = (unsigned char)(int)(v * 255.0f);
                    }
                    glActiveTexture(GL_TEXTURE0);
                    glBindTexture(GL_TEXTURE_2D, fftTex);
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 512, 1,
                                    GL_LUMINANCE, GL_UNSIGNED_BYTE, fftBytes);
                    glUniform1i(uFft, 0);
                }
                if (uWav >= 0) {
                    for (int i = 0; i < 1024; ++i) {
                        float v = (audio.waveform[i] + 1.0f) * 0.5f;
                        v = v < 0 ? 0 : (v > 1 ? 1 : v);
                        wavBytes[i] = (unsigned char)(int)(v * 255.0f);
                    }
                    glActiveTexture(GL_TEXTURE1);
                    glBindTexture(GL_TEXTURE_2D, wavTex);
                    glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, 1024, 1,
                                    GL_LUMINANCE, GL_UNSIGNED_BYTE, wavBytes);
                    glUniform1i(uWav, 1);
                }

                if (aPos >= 0) {
                    glEnableVertexAttribArray(aPos);
                    glVertexAttribPointer(aPos, 2, GL_FLOAT, GL_FALSE, 0, QUAD_VERTICES);
                }
                if (aUv >= 0) {
                    glEnableVertexAttribArray(aUv);
                    glVertexAttribPointer(aUv, 2, GL_FLOAT, GL_FALSE, 0, QUAD_UVS);
                }
                glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
                if (aPos >= 0) glDisableVertexAttribArray(aPos);
                if (aUv >= 0) glDisableVertexAttribArray(aUv);

                bool want_stats = stats != nullptr;
                bool want_dump = dump_dir && dump_every > 0 && ((f + 1) % dump_every == 0);
                bool last_frame = (f == frames - 1);
                if (want_stats || want_dump || last_frame) {
                    glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
                    double acc = 0.0;
                    for (size_t i = 0; i < px.size(); i += 4)
                        acc += 0.2126 * px[i] + 0.7152 * px[i + 1] + 0.0722 * px[i + 2];
                    lum = acc / (width * height);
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
                    if (want_dump) dump_ppm(dump_dir, file, f, px, width, height);
                    else if (last_frame && dump_dir && dump_every <= 0)
                        dump_ppm(dump_dir, file, -1, px, width, height);
                }
            }
            glDeleteProgram(prog);
        }

        for (auto& ch : fail_msg)  // keep RESULT a single TSV line
            if (ch == '\n' || ch == '\r' || ch == '\t') ch = ' ';
        printf("RESULT\t%s\t%s\tlum=%.2f\t%s\n", file,
               failed ? "FAIL" : "PASS", lum,
               failed ? fail_msg.c_str() : "-");
        fflush(stdout);
        if (stats && stats != stdout) fflush(stats);
    }

    if (stats && stats != stdout) fclose(stats);
    glDeleteShader(vs);
    glDeleteTextures(2, texs);
    eglMakeCurrent(dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroySurface(dpy, surf);
    eglDestroyContext(dpy, ctx);
    eglTerminate(dpy);
    return 0;
}
