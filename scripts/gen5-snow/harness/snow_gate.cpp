// snow_gate.cpp — headless reference rig for the SNOW GLOBE particle engine.
//
// Sibling of fluid_gate.cpp. Same EGL bring-up, WAV parser, Android-faithful
// FFT/beat path, stats TSV and RESULT line, so score_reactivity.py works
// unchanged. What differs is the PASS GRAPH: three passes instead of twelve.
//
//   SPAWN   integrate particle state (RGBA16F ping-pong): position + velocity
//   RENDER  backdrop -> far particles -> village -> near particles ->
//           cover -> glass
//
// Why this engine exists: the stateless single-pass class cannot give a flake
// its own history, cannot settle snow, and cannot occlude particles behind
// architecture. All three need a buffer. See docs/snowglobe-particle-engine.md.
//
// Usage:
//   ./snow_gate [--frames N] [--fps N] [--width W] [--height H] [--dump dir]
//               [--dump-every N] [--wav f.wav] [--stats f.tsv|-] [--shaders dir]
//               [--pcount N] [--legacy-beat]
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

#ifndef EGL_CUDA_DEVICE_NV
#define EGL_CUDA_DEVICE_NV 0x323A
#endif

static float clampf(float v, float a, float b) { return v < a ? a : (v > b ? b : v); }

// The audio analyzer needs the engine's feature constants. The snow engine has
// no param table of its own yet, so they are declared here with the same
// values the fluid engine ships (params.json "features").
struct SnowParams {
    static constexpr int   spectrum_bins    = 341;
    static constexpr float centroid_f_lo    = 110.0f;
    static constexpr float centroid_f_hi    = 2200.0f;
    static constexpr float centroid_ema     = 0.10f;
    static constexpr float flux_ema         = 0.50f;
    static constexpr float flux_mean_alpha  = 0.01f;
};
#define FP SnowParams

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


// ---------------------------------------------------------------------------
// GL plumbing: programs with the exact host prepend, FBO ping-pong pools.
// ---------------------------------------------------------------------------
static std::string read_file(const std::string& p)
{
    FILE* f = fopen(p.c_str(), "rb");
    if (!f) return std::string();
    fseek(f, 0, SEEK_END);
    long n = ftell(f);
    fseek(f, 0, SEEK_SET);
    std::string s((size_t)n, '\0');
    if (fread(&s[0], 1, (size_t)n, f) != (size_t)n) s.clear();
    fclose(f);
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
        char buf[4096]; GLsizei n = 0;
        glGetShaderInfoLog(sh, sizeof buf, &n, buf);
        err.assign(buf, (size_t)n);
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
    void i1(const char* n, int v) const { GLint l = loc(n); if (l >= 0) glUniform1i(l, v); }
};

struct Fbo { GLuint tex = 0, fbo = 0; int w = 0, h = 0; };
struct DoubleFbo {
    Fbo a, b;
    Fbo& read() { return a; }
    Fbo& write() { return b; }
    void swap() { Fbo t = a; a = b; b = t; }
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

static void bind_target(const Fbo* f, int defW, int defH)
{
    if (f) { glBindFramebuffer(GL_FRAMEBUFFER, f->fbo); glViewport(0, 0, f->w, f->h); }
    else   { glBindFramebuffer(GL_FRAMEBUFFER, 0);      glViewport(0, 0, defW, defH); }
}

static void bind_tex(int unit, GLuint tex)
{
    glActiveTexture(GL_TEXTURE0 + unit);
    glBindTexture(GL_TEXTURE_2D, tex);
}

static const char* VERT =
    "#version 300 es\n"
    "in vec2 a_position;\n"
    "in vec2 a_uv;\n"
    "out vec2 v_uv;\n"
    "void main(){ v_uv = a_uv; gl_Position = vec4(a_position,0.0,1.0); }\n";

int main(int argc, char** argv)
{
    int width = 640, height = 360, frames = 90, fps = 30;
    int dump_every = 0, device = -1;
    int pcount = 64;
    bool legacy_beat = false;
    const char* dump_dir = nullptr;
    const char* wav_path = nullptr;
    const char* stats_path = nullptr;
    std::string shader_dir = "shaders";

    for (int i = 1; i < argc; ++i) {
        if (!strcmp(argv[i], "--frames") && i+1 < argc) frames = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--fps") && i+1 < argc) fps = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--width") && i+1 < argc) width = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--height") && i+1 < argc) height = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--dump") && i+1 < argc) dump_dir = argv[++i];
        else if (!strcmp(argv[i], "--dump-every") && i+1 < argc) dump_every = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--wav") && i+1 < argc) wav_path = argv[++i];
        else if (!strcmp(argv[i], "--stats") && i+1 < argc) stats_path = argv[++i];
        else if (!strcmp(argv[i], "--shaders") && i+1 < argc) shader_dir = argv[++i];
        else if (!strcmp(argv[i], "--pcount") && i+1 < argc) pcount = atoi(argv[++i]);
        else if (!strcmp(argv[i], "--legacy-beat")) legacy_beat = true;
        else {
            fprintf(stderr,
                    "usage: %s [--frames N] [--fps N] [--width W] [--height H]\n"
                    "          [--dump dir] [--dump-every N] [--wav f.wav] [--stats f.tsv|-]\n"
                    "          [--shaders dir] [--pcount N] [--legacy-beat]\n", argv[0]);
            return 2;
        }
    }

    std::vector<float> wav;
    int wav_rate = 48000;
    if (wav_path && !load_wav(wav_path, wav, wav_rate)) return 2;
    const int sample_rate = wav_path ? wav_rate : 48000;
    const int samples_per_frame = sample_rate / fps;

    EGLDisplay dpy = init_egl_display(device);
    if (dpy == EGL_NO_DISPLAY) { fprintf(stderr, "no EGL display\n"); return 2; }
    EGLint cfgAttr[] = { EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE,
                         EGL_OPENGL_ES3_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
                         EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE };
    EGLConfig cfg; EGLint ncfg = 0;
    if (!eglChooseConfig(dpy, cfgAttr, &cfg, 1, &ncfg) || ncfg < 1) return 2;
    EGLint pbAttr[] = { EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE };
    EGLSurface surf = eglCreatePbufferSurface(dpy, cfg, pbAttr);
    eglBindAPI(EGL_OPENGL_ES_API);
    EGLint ctxAttr[] = { EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE };
    EGLContext ctx = eglCreateContext(dpy, cfg, EGL_NO_CONTEXT, ctxAttr);
    if (ctx == EGL_NO_CONTEXT) return 2;
    if (!eglMakeCurrent(dpy, surf, surf, ctx)) return 2;

    // These shaders declare their own "#version 300 es"; only the precision
    // statement is prepended, exactly like the fluid host does for its
    // version-less sources would be wrong here.
    std::string prepend = "#version 300 es\nprecision highp float;\n";
    auto make_prog = [&](const char* file) -> Prog {
        Prog p;
        std::string raw = read_file(shader_dir + "/" + file);
        // the file declares its own #version; drop it so the host prepend is
        // the single version statement
        size_t vp = raw.find("#version");
        if (vp != std::string::npos) {
            size_t nl = raw.find('\n', vp);
            if (nl != std::string::npos) raw.erase(vp, nl + 1 - vp);
        }
        std::string src = prepend + raw;
        std::string err;
        GLuint vs = compile_shader(GL_VERTEX_SHADER, VERT, err);
        GLuint fs = compile_shader(GL_FRAGMENT_SHADER, src, err);
        if (!vs || !fs) { fprintf(stderr, "compile %s: %s\n", file, err.c_str()); return p; }
        p.id = glCreateProgram();
        glAttachShader(p.id, vs); glAttachShader(p.id, fs);
        glLinkProgram(p.id);
        GLint ok = 0; glGetProgramiv(p.id, GL_LINK_STATUS, &ok);
        if (!ok) { fprintf(stderr, "link %s failed\n", file); p.id = 0; }
        glDeleteShader(vs); glDeleteShader(fs);
        return p;
    };

    Prog pSpawn = make_prog("snow_spawn.frag");
    Prog pRender = make_prog("snow_render.frag");
    Prog pCover = make_prog("snow_cover.frag");
    if (!pSpawn.id || !pRender.id) return 3;
    if (!pCover.id) fprintf(stderr, "warning: cover pass unavailable, snow will not settle\n");

    // ---- sprite program: one GL_POINT per particle ----------------------
    // This replaces the fragment-side accumulation loop (8192 texel reads per
    // pixel). Cost is 4 * pcount * pcount vertices per layer, and the
    // rasteriser only touches covered pixels.
    Prog pSprite;
    {
        std::string vsrc = read_file(shader_dir + "/snow_sprite.vert");
        std::string fsrc = read_file(shader_dir + "/snow_sprite.frag");
        size_t vp = vsrc.find("#version"); if (vp != std::string::npos) vsrc.erase(vp, vsrc.find('\n', vp) + 1 - vp);
        size_t fp = fsrc.find("#version"); if (fp != std::string::npos) fsrc.erase(fp, fsrc.find('\n', fp) + 1 - fp);
        std::string err;
        GLuint vs = compile_shader(GL_VERTEX_SHADER, "#version 300 es\n" + vsrc, err);
        GLuint fs = compile_shader(GL_FRAGMENT_SHADER, "#version 300 es\n" + fsrc, err);
        if (!vs || !fs) { fprintf(stderr, "sprite compile: %s\n", err.c_str()); return 3; }
        pSprite.id = glCreateProgram();
        glAttachShader(pSprite.id, vs); glAttachShader(pSprite.id, fs);
        glLinkProgram(pSprite.id);
        GLint ok = 0; glGetProgramiv(pSprite.id, GL_LINK_STATUS, &ok);
        if (!ok) { fprintf(stderr, "sprite link failed\n"); return 3; }
        glDeleteShader(vs); glDeleteShader(fs);
    }


    GLenum ifmt = GL_RGBA32F, fmt = GL_RGBA, type = GL_FLOAT;
    bool haveFloat = probe_renderable(GL_RGBA32F, GL_RGBA, GL_FLOAT);
    if (!haveFloat) { ifmt = GL_RGBA16F; type = GL_HALF_FLOAT;
        if (!probe_renderable(GL_RGBA16F, GL_RGBA, GL_HALF_FLOAT)) {
            fprintf(stderr, "FATAL: no float renderable\n"); return 3; } }

    DoubleFbo particles;
    if (!make_fbo(&particles.a, pcount, pcount, ifmt, fmt, type, GL_NEAREST) ||
        !make_fbo(&particles.b, pcount, pcount, ifmt, fmt, type, GL_NEAREST)) return 3;
    // cover is ping-pong: the accumulation pass reads last frame's value
    DoubleFbo cover;
    fprintf(stderr, "[snow] cover fmt probe: R16F/RED/%s renderable=%d\n",
            haveFloat ? "FLOAT" : "HALF_FLOAT",
            (int)probe_renderable(GL_R16F, GL_RED, haveFloat ? GL_FLOAT : GL_HALF_FLOAT));
    if (!make_fbo(&cover.a, width, height, GL_R16F, GL_RED, haveFloat ? GL_FLOAT : GL_HALF_FLOAT, GL_LINEAR) ||
        !make_fbo(&cover.b, width, height, GL_R16F, GL_RED, haveFloat ? GL_FLOAT : GL_HALF_FLOAT, GL_LINEAR)) return 3;
    Fbo screen;
    make_fbo(&screen, width, height, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, GL_NEAREST);
    Fbo particleLayerFbo;
    make_fbo(&particleLayerFbo, width, height, GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, GL_LINEAR);


    static const float QUAD[] = { -1,-1, 1,-1, -1,1, 1,1 };
    static const float UV[]   = {  0,0,  1,0,  0,1, 1,1 };
    GLuint vao, vbo, uvb;
    glGenVertexArrays(1, &vao); glBindVertexArray(vao);
    glGenBuffers(1, &vbo); glBindBuffer(GL_ARRAY_BUFFER, vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof QUAD, QUAD, GL_STATIC_DRAW);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    glEnableVertexAttribArray(0);
    glGenBuffers(1, &uvb); glBindBuffer(GL_ARRAY_BUFFER, uvb);
    glBufferData(GL_ARRAY_BUFFER, sizeof UV, UV, GL_STATIC_DRAW);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
    glEnableVertexAttribArray(1);
    glDisable(GL_BLEND); glDisable(GL_DEPTH_TEST);

    FILE* stats = nullptr;
    if (stats_path) stats = strcmp(stats_path, "-") ? fopen(stats_path, "w") : stdout;
    if (stats) fprintf(stats, "frame\trms\tlum\tdelta\tsat\tedge\n");

    AudioSim audio(sample_rate);
    std::vector<float> monoChunk((size_t)samples_per_frame);
    size_t wav_pos = 0;
    float rBass = 0, rMid = 0, rTreble = 0, rEnergy = 0, rBeat = 0, rSlow = 0;
    const float globeY = 0.56f, globeR = 0.34f;
    const float aspect = (float)width / (float)height;
    float simTime = 0.0f;
    std::vector<unsigned char> px((size_t)width * height * 4);
    float prevLum = -1;

    for (int f = 0; f < frames; ++f) {
        for (int s = 0; s < samples_per_frame; ++s) {
            float l = 0.f;
            if (wav_path && wav_pos < wav.size() / 2) l = wav[2 * wav_pos];
            ++wav_pos;
            monoChunk[(size_t)s] = l;
        }
        audio.feed(monoChunk.data(), samples_per_frame);
        float beatNow = audio.beatProcess(simTime, 1.0 / fps, legacy_beat);
        rBass += (audio.smoothBass - rBass) * 0.12f;
        rMid += (audio.smoothMid - rMid) * 0.12f;
        rTreble += (audio.smoothTreble - rTreble) * 0.12f;
        rEnergy += (audio.smoothEnergy - rEnergy) * 0.12f;
        {
            // Time-based beat lerp (0.25 at the 30 fps anchor; identical at 30 fps).
            float alpha = 0.25f;
            if (!legacy_beat && fabs(1.0 / fps - 1.0 / 30.0) >= 1e-9)
                alpha = (float)(1.0 - pow(0.75, (1.0 / fps) * 30.0));
            rBeat += (beatNow - rBeat) * alpha;
        }
        rSlow += (audio.smoothEnergy - rSlow) * 0.01f;
        simTime += 1.0f / fps;

        float en = clampf(powf(clampf(rEnergy * 300.0f, 0.0f, 1.0f), 0.8f), 0.0f, 1.0f);
        float slow = clampf(powf(clampf(rSlow * 300.0f, 0.0f, 1.0f), 0.8f), 0.0f, 1.0f);

        bind_target(&particles.write(), width, height);
        pSpawn.use();
        bind_tex(0, particles.read().tex);
        pSpawn.i1("u_state", 0);
        pSpawn.f1("u_dt", 1.0f / fps);
        pSpawn.f1("u_time", simTime);
        pSpawn.f2("u_globe", 0.5f, globeY);
        pSpawn.f1("u_radius", globeR);
        pSpawn.f1("u_aspect", aspect);
        pSpawn.f1("u_energy", en);
        pSpawn.f1("u_beat", rBeat);
        pSpawn.f1("u_seed", 1.0f);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        particles.swap();

        // ---- PASS 2: particle sprites into their own additive target -----
        bind_target(&particleLayerFbo, width, height);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE);
        pSprite.use();
        bind_tex(0, particles.read().tex);
        pSprite.i1("u_state", 0);
        pSprite.f2("u_particleRes", (float)pcount, (float)pcount);
        pSprite.f2("u_globe", 0.5f, globeY);
        pSprite.f1("u_radius", globeR);
        pSprite.f1("u_aspect", aspect);
        pSprite.f1("u_sizeScale", 1.0f);
        pSprite.f1("u_layer", 0.0f);
        for (int layer = 0; layer < 2; ++layer) {
            pSprite.f1("u_layer", (float)layer);
            glDrawArrays(GL_TRIANGLES, 0, 6 * pcount * pcount);
        }
        glDisable(GL_BLEND);

        // ---- PASS 3: composite -------------------------------------------
        bind_target(&screen, width, height);
        pRender.use();
        bind_tex(0, particles.read().tex);
        bind_tex(1, cover.read().tex);
        bind_tex(2, particleLayerFbo.tex);
        pRender.i1("u_particles", 2);
        pRender.i1("u_state", 0);
        pRender.i1("u_cover", 1);
        pRender.f2("u_particleRes", (float)pcount, (float)pcount);
        pRender.f2("u_globe", 0.5f, globeY);
        pRender.f1("u_radius", globeR);
        pRender.f1("u_aspect", aspect);
        pRender.f1("u_time", simTime);
        pRender.f1("u_energy", en);
        pRender.f1("u_beat", rBeat);
        pRender.f1("u_slow", slow);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);

        // ---- PASS 4: settle -------------------------------------------
        if (pCover.id) {
            bind_target(&cover.write(), width, height);
            pCover.use();
            bind_tex(0, cover.read().tex);
            bind_tex(1, particles.read().tex);
            bind_tex(2, screen.tex);
            bind_tex(3, particleLayerFbo.tex);
            pCover.i1("u_prevCover", 0);
            pCover.i1("u_particles", 1);
            pCover.i1("u_scene", 2);
            pCover.i1("u_particles_density", 3);
            pCover.f2("u_sceneTexel", 1.0f / width, 1.0f / height);
            pCover.f2("u_particleRes", (float)pcount, (float)pcount);
            pCover.f1("u_dt", 1.0f / fps);
            pCover.f1("u_energy", en);
            pCover.f1("u_radius", globeR);
            pCover.f2("u_globe", 0.5f, globeY);
            pCover.f1("u_aspect", aspect);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
            cover.swap();
        }

        glBindFramebuffer(GL_FRAMEBUFFER, screen.fbo);
        glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, px.data());
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        double sum = 0, sum2 = 0, sat = 0, edge = 0;
        for (int y = 0; y < height; ++y)
            for (int x = 0; x < width; ++x) {
                size_t i = ((size_t)y * width + x) * 4;
                float r = px[i] / 255.f, g = px[i+1] / 255.f, b = px[i+2] / 255.f;
                float lum = 0.299f * r + 0.587f * g + 0.114f * b;
                sum += lum; sum2 += lum * lum;
                float mx = fmaxf(r, fmaxf(g, b)), mn = fminf(r, fminf(g, b));
                sat += mx > 0 ? (mx - mn) / mx : 0;
                if (x + 1 < width) {
                    size_t j = i + 4;
                    float l2 = 0.299f * (px[j]/255.f) + 0.587f * (px[j+1]/255.f) + 0.114f * (px[j+2]/255.f);
                    edge += fabsf(lum - l2);
                }
            }
        double npx = (double)width * height;
        float lum = (float)(sum / npx);
        float rms = (float)sqrt(sum2 / npx);
        float delta = prevLum < 0 ? 0.f : fabsf(lum - prevLum);
        prevLum = lum;
        if (stats) fprintf(stats, "%d\t%.6f\t%.4f\t%.4f\t%.4f\t%.4f\n",
                           f, rms, lum * 100.0, delta * 100.0, sat / npx, edge / npx);
        if (dump_dir && dump_every > 0 && (f % dump_every) == 0)
            dump_ppm(dump_dir, "snow_gate", f, px, width, height);
    }
    if (stats && stats != stdout) fclose(stats);

    float mlum = 0;
    { double s = 0; for (size_t i = 0; i < px.size(); i += 4)
        s += 0.299 * px[i] + 0.587 * px[i+1] + 0.114 * px[i+2];
      mlum = (float)(s / (px.size() / 4)); }
    fprintf(stderr, "RESULT\tsnow_gate\tPASS\tlum=%.2f\tpcount=%d fmt=%s\n",
            mlum, pcount, haveFloat ? "f32" : "f16");
    return 0;
}
