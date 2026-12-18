#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#include <net.h>
#if NCNN_VULKAN
#include <gpu.h>
#endif

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <vector>

namespace {

constexpr char kTag[] = "RealESRGAN";
constexpr char kCancelled[] = "CANCELLED";
constexpr int kHalo = 10;
// A second, native-side safety net. Java rejects unsafe sizes before allocating the bitmaps.
constexpr uint64_t kMaxBitmapPixels = 256ull * 1024 * 1024;
constexpr uint32_t kMaxBitmapEdge = 32768;

struct JavaExceptionPending {};

class UtfString {
public:
    UtfString(JNIEnv* env, jstring value) : env_(env), value_(value) {
        if (!value_) throw std::invalid_argument("Missing model asset name");
        str_ = env_->GetStringUTFChars(value_, nullptr);
        if (!str_) throw JavaExceptionPending{};
    }
    ~UtfString() { env_->ReleaseStringUTFChars(value_, str_); }
    const char* get() const noexcept { return str_; }
    UtfString(const UtfString&) = delete;
    UtfString& operator=(const UtfString&) = delete;

private:
    JNIEnv* env_;
    jstring value_;
    const char* str_;
};

void throwJava(JNIEnv* env, const char* type, const char* message) noexcept {
    // Preserve an exception thrown directly by Java (for example inside the callback).
    if (env->ExceptionCheck()) return;
    jclass cls = env->FindClass(type);
    if (cls) {
        env->ThrowNew(cls, message);
        env->DeleteLocalRef(cls);
    }
}

void translateException(JNIEnv* env) noexcept {
    try {
        throw;
    } catch (const JavaExceptionPending&) {
        throwJava(env, "java/lang/RuntimeException", "JNI call failed");
    } catch (const std::invalid_argument& e) {
        throwJava(env, "java/lang/IllegalArgumentException", e.what());
    } catch (const std::bad_alloc&) {
        throwJava(env, "java/lang/RuntimeException", "Real-ESRGAN 内存不足");
    } catch (const std::exception& e) {
        throwJava(env, "java/lang/RuntimeException", e.what());
    } catch (...) {
        throwJava(env, "java/lang/RuntimeException", "Unexpected Real-ESRGAN error");
    }
}

class BitmapPixels {
public:
    static AndroidBitmapInfo describe(JNIEnv* env, jobject bitmap) {
        AndroidBitmapInfo info{};
        if (!bitmap || AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
            info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            (info.flags & ANDROID_BITMAP_FLAGS_IS_HARDWARE) ||
            info.width == 0 || info.height == 0 ||
            info.width > kMaxBitmapEdge || info.height > kMaxBitmapEdge ||
            uint64_t(info.width) * info.height > kMaxBitmapPixels ||
            uint64_t(info.width) * 4 > info.stride) {
            throw std::invalid_argument("Expected a bounded software ARGB_8888 Bitmap");
        }
        return info;
    }

    BitmapPixels(JNIEnv* env, jobject bitmap, const AndroidBitmapInfo& info)
        : env_(env), bitmap_(bitmap), info_(info) {
        if (AndroidBitmap_lockPixels(env_, bitmap_, &pixels_) != ANDROID_BITMAP_RESULT_SUCCESS) {
            throw std::runtime_error("Could not lock Bitmap pixels");
        }
        if (!pixels_) {
            AndroidBitmap_unlockPixels(env_, bitmap_);
            throw std::runtime_error("Bitmap pixels are not addressable");
        }
    }
    ~BitmapPixels() { AndroidBitmap_unlockPixels(env_, bitmap_); }

    uint8_t* row(int y) const noexcept {
        return static_cast<uint8_t*>(pixels_) + size_t(y) * info_.stride;
    }
    int width() const noexcept { return static_cast<int>(info_.width); }
    int height() const noexcept { return static_cast<int>(info_.height); }
    unsigned alphaType() const noexcept { return info_.flags & ANDROID_BITMAP_FLAGS_ALPHA_MASK; }
    BitmapPixels(const BitmapPixels&) = delete;
    BitmapPixels& operator=(const BitmapPixels&) = delete;

private:
    JNIEnv* env_;
    jobject bitmap_;
    AndroidBitmapInfo info_;
    void* pixels_ = nullptr;
};

class Progress {
public:
    Progress(JNIEnv* env, jobject callback) : env_(env), callback_(callback) {
        if (!callback_) return;
        jclass cls = env_->GetObjectClass(callback_);
        if (!cls) throw JavaExceptionPending{};
        cancel_ = env_->GetMethodID(cls, "isCancelled", "()Z");
        if (cancel_) {
            update_ = env_->GetMethodID(cls, "onProgress", "(II)V");
        }
        env_->DeleteLocalRef(cls);
        if (!cancel_ || !update_) throw JavaExceptionPending{};
    }

    void check() const {
        if (!callback_) return;
        jboolean stop = env_->CallBooleanMethod(callback_, cancel_);
        if (env_->ExceptionCheck()) throw JavaExceptionPending{};
        if (stop) throw std::runtime_error(kCancelled);
    }

    void report(int done, int total) const {
        if (!callback_) return;
        env_->CallVoidMethod(callback_, update_, done, total);
        if (env_->ExceptionCheck()) throw JavaExceptionPending{};
    }

private:
    JNIEnv* env_;
    jobject callback_;
    jmethodID cancel_ = nullptr;
    jmethodID update_ = nullptr;
};

struct Session {
    std::mutex busy;
    std::unique_ptr<ncnn::Net> net;
    int graphScale = 0;
    int targetScale = 0;
    int tile = 64;
    bool useVulkan = false;
};

std::mutex sessionsMutex;
std::unordered_map<jlong, std::shared_ptr<Session>> sessions;
jlong nextHandle = 1;

std::shared_ptr<Session> getSession(jlong key) {
    std::lock_guard<std::mutex> lk(sessionsMutex);
    const auto it = sessions.find(key);
    if (it == sessions.end()) throw std::invalid_argument("Unknown or closed Real-ESRGAN handle");
    return it->second;
}

jlong addSession(const std::shared_ptr<Session>& session) {
    std::lock_guard<std::mutex> lk(sessionsMutex);
    if (nextHandle == std::numeric_limits<jlong>::max()) {
        throw std::runtime_error("Native handle limit reached");
    }
    jlong key = nextHandle++;
    sessions.emplace(key, session);
    return key;
}

void validateAsset(const char* path, const char* extension) {
    const std::string name(path);
    constexpr char prefix[] = "models/";
    if (name.compare(0, sizeof(prefix) - 1, prefix) != 0 ||
        name.find("..") != std::string::npos || name.size() >= 256 ||
        !std::all_of(name.begin(), name.end(), [](unsigned char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                   (c >= '0' && c <= '9') || c == '/' || c == '.' || c == '_' || c == '-';
        })) {
        throw std::invalid_argument("Invalid bundled model asset path");
    }
    const std::string suffix(extension);
    if (name.size() <= sizeof(prefix) - 1 + suffix.size() ||
        name.compare(name.size() - suffix.size(), suffix.size(), suffix) != 0) {
        throw std::invalid_argument("Invalid bundled model asset extension");
    }
}

#if NCNN_VULKAN
std::once_flag gpuOnce;
bool gpuInstanceStarted = false;
int gpuIndex = -1;

int chooseGpu() {
    std::call_once(gpuOnce, [] {
        if (ncnn::create_gpu_instance() != 0) return;
        gpuInstanceStarted = true;
        const int count = ncnn::get_gpu_count();
        const int preferred = ncnn::get_default_gpu_index();
        const auto acceptable = [count](int i) {
            if (i < 0 || i >= count) return false;
            const int type = ncnn::get_gpu_info(i).type();
            // ncnn reports physical discrete/integrated GPUs as 0/1. A CPU ICD should use
            // the actual ncnn CPU backend rather than masquerading as a GPU accelerator.
            return type == 0 || type == 1;
        };
        if (acceptable(preferred)) gpuIndex = preferred;
        for (int i = 0; gpuIndex < 0 && i < count; ++i) {
            if (acceptable(i)) gpuIndex = i;
        }
    });
    return gpuIndex;
}
#endif

std::unique_ptr<ncnn::Net> loadNet(AAssetManager* mgr, const char* param, const char* weights,
                                   int device, int& tile) {
    const bool useGpu = device >= 0;
    auto net = std::make_unique<ncnn::Net>();
    net->opt.num_threads = 4;
    net->opt.lightmode = true;
    net->opt.use_vulkan_compute = useGpu;
    net->opt.use_fp16_packed = useGpu;
    net->opt.use_fp16_storage = useGpu;
    net->opt.use_fp16_arithmetic = false;
    net->opt.use_bf16_storage = false;
    net->opt.use_int8_inference = false;

#if NCNN_VULKAN
    if (useGpu) {
        const auto* vk = ncnn::get_gpu_device(device);
        if (!vk || !vk->is_valid()) throw std::runtime_error("Vulkan device initialization failed");
        net->set_vulkan_device(vk);
        const uint32_t budget = vk->get_heap_budget();  // MiB, queried by ncnn.
        tile = budget >= 1400 ? 128 : budget >= 550 ? 96 : 64;
    }
#endif
    const int paramResult = net->load_param(mgr, param);
    if (paramResult) {
        throw std::runtime_error("Could not load the Real-ESRGAN model graph (" +
                                 std::to_string(paramResult) + ")");
    }
    const int weightResult = net->load_model(mgr, weights);
    if (weightResult) {
        throw std::runtime_error("Could not load the Real-ESRGAN model weights (" +
                                 std::to_string(weightResult) + ")");
    }
    if (useGpu && !net->opt.use_vulkan_compute) {
        throw std::runtime_error("ncnn did not enable Vulkan for this model");
    }
    const auto& inputs = net->input_names();
    const auto& outputs = net->output_names();
    if (inputs.size() != 1 || outputs.size() != 1 ||
        std::string(inputs.front()) != "data" || std::string(outputs.front()) != "output") {
        throw std::runtime_error("Unexpected Real-ESRGAN graph inputs or outputs");
    }
    return net;
}

// Reflect101 (mirror with endpoints excluded), including 1px and tiny images.
int reflect101(int x, int limit) noexcept {
    if (limit == 1) return 0;
    if (x >= 0 && x < limit) return x;
    // x lies within a 10 px halo; limit is bounded before this point.
    const int period = 2 * (limit - 1);
    const int n = x % period;
    const int positive = n < 0 ? n + period : n;
    return positive < limit ? positive : period - positive;
}

ncnn::Mat readTile(const BitmapPixels& src, int x, int y, int w, int h) {
    ncnn::Mat in(w + 2 * kHalo, h + 2 * kHalo, 3, sizeof(float), 1);
    if (in.empty()) throw std::bad_alloc{};
    constexpr float div255 = 1.f / 255.f;
    const auto alphaType = src.alphaType();
    const bool premul = alphaType != ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE &&
                        alphaType != ANDROID_BITMAP_FLAGS_ALPHA_UNPREMUL;
    const bool hasReflectX = x - kHalo < 0 || x + w + kHalo > src.width();
    auto red = in.channel(0);
    auto green = in.channel(1);
    auto blue = in.channel(2);
    for (int ty = 0; ty < in.h; ++ty) {
        const uint8_t* row = src.row(reflect101(y + ty - kHalo, src.height()));
        float* r = red.row(ty);
        float* g = green.row(ty);
        float* b = blue.row(ty);
        for (int tx = 0; tx < in.w; ++tx) {
            const int sx = x + tx - kHalo;
            const uint8_t* p = row + 4 * (hasReflectX ? reflect101(sx, src.width()) : sx);
            // Android RGBA bytes are normally premultiplied. The model expects straight RGB.
            if (premul && p[3] < 255) {
                const float inv = p[3] == 0 ? 0.f : 1.f / p[3];
                r[tx] = std::min(1.f, p[0] * inv);
                g[tx] = std::min(1.f, p[1] * inv);
                b[tx] = std::min(1.f, p[2] * inv);
            } else {
                r[tx] = p[0] * div255;
                g[tx] = p[1] * div255;
                b[tx] = p[2] * div255;
            }
        }
    }
    return in;
}

using CubicPhases = std::array<std::array<float, 4>, 4>;

float cubic(float x) noexcept {
    x = std::abs(x);
    constexpr float a = -.75f; // ncnn's bicubic coefficient.
    if (x <= 1.f) return ((a + 2.f) * x - (a + 3.f)) * x * x + 1.f;
    if (x < 2.f) return (((a * x - 5.f * a) * x + 8.f * a) * x - 4.f * a);
    return 0.f;
}

CubicPhases makeAlphaPhases(int scale) noexcept {
    CubicPhases phases{};
    for (int phase = 0; phase < scale; ++phase) {
        const float coord = (phase + .5f) / scale - .5f;
        const float fract = coord - std::floor(coord);
        for (int tap = 0; tap < 4; ++tap) phases[phase][tap] = cubic(fract - (tap - 1));
    }
    return phases;
}

uint8_t byte(float value) {
    if (!std::isfinite(value)) throw std::runtime_error("Real-ESRGAN produced non-finite pixels");
    return uint8_t(std::clamp(value, 0.f, 255.f) + .5f);
}

uint8_t sampleAlpha(const BitmapPixels& src, int x, int y, int scale,
                    const CubicPhases& phases) {
    const int xPhase = x % scale;
    const int yPhase = y % scale;
    const int firstX = x / scale - (xPhase < scale / 2 ? 2 : 1);
    const int firstY = y / scale - (yPhase < scale / 2 ? 2 : 1);
    float alpha = 0.f;
    for (int yy = 0; yy < 4; ++yy) {
        const uint8_t* row = src.row(std::clamp(firstY + yy, 0, src.height() - 1));
        float line = 0.f;
        for (int xx = 0; xx < 4; ++xx) {
            const int sx = std::clamp(firstX + xx, 0, src.width() - 1);
            line += row[4 * sx + 3] * phases[xPhase][xx];
        }
        alpha += line * phases[yPhase][yy];
    }
    return byte(alpha);
}

const auto kLanczos3 = [] {
    // The only additional resample is an exact 2:1 reduction of the photo x4 graph.
    // For output x the graph sample center is 2x+0.5. A radius of 3x2 (antialias) gives 12 taps.
    std::array<float, 12> weights{};
    constexpr double pi = 3.14159265358979323846;
    const auto sinc = [=](double n) { return std::abs(n) < 1e-12 ? 1.0 : std::sin(pi * n) / (pi * n); };
    double sum = 0.0;
    for (int i = 0; i < int(weights.size()); ++i) {
        const double n = (i - 5.5) / 2.0;
        const double w = sinc(n) * sinc(n / 3.0);
        weights[i] = static_cast<float>(w);
        sum += w;
    }
    for (auto& w : weights) w = static_cast<float>(w / sum);
    return weights;
}();

float asNeuralFloat(float n) {
    if (!std::isfinite(n)) throw std::runtime_error("Real-ESRGAN produced non-finite pixels");
    return std::clamp(n, 0.f, 1.f);
}

ncnn::Mat reducePhotoTile(const ncnn::Mat& feat, int w, int h, int tileX, int tileY,
                          const BitmapPixels& src, const Progress& progress) {
    const int pad = kHalo * 4;
    const int xMin = std::max(0, pad - tileX * 4);
    const int yMin = std::max(0, pad - tileY * 4);
    const int xMax = std::min(feat.w - 1, pad + (src.width() - tileX) * 4 - 1);
    const int yMax = std::min(feat.h - 1, pad + (src.height() - tileY) * 4 - 1);
    const int hRows = h * 2 + 10;
    std::vector<float> horizontal(size_t(w) * hRows);
    std::vector<std::array<int, kLanczos3.size()>> xTaps(w);
    for (int x = 0; x < w; ++x) {
        for (int i = 0; i < int(kLanczos3.size()); ++i) {
            xTaps[x][i] = std::clamp(pad + x * 2 - 5 + i, xMin, xMax);
        }
    }
    ncnn::Mat resized(w, h, 3, sizeof(float), 1);
    if (resized.empty()) throw std::bad_alloc{};
    for (int c = 0; c < 3; ++c) {
        progress.check();
        const auto srcPlane = feat.channel(c);
        for (int y = 0; y < hRows; ++y) {
            const float* source = srcPlane.row(std::clamp(pad + y - 5, yMin, yMax));
            float* dest = horizontal.data() + size_t(y) * w;
            for (int x = 0; x < w; ++x) {
                float value = 0.f;
                for (int i = 0; i < int(kLanczos3.size()); ++i) {
                    value += asNeuralFloat(source[xTaps[x][i]]) * kLanczos3[i];
                }
                dest[x] = value;
            }
        }
        auto dst = resized.channel(c);
        for (int y = 0; y < h; ++y) {
            float* dest = dst.row(y);
            std::fill_n(dest, w, 0.f);
            for (int i = 0; i < int(kLanczos3.size()); ++i) {
                const float* row = horizontal.data() + size_t(2 * y + i) * w;
                const float weight = kLanczos3[i];
                for (int x = 0; x < w; ++x) dest[x] += row[x] * weight;
            }
        }
    }
    return resized;
}

void writeTile(const ncnn::Mat& feat, const BitmapPixels& src, const BitmapPixels& dst,
               const Session& s, int x, int y, int w, int h, const Progress& progress,
               const CubicPhases& phases) {
    int pad = kHalo * s.graphScale;
    const int width = w * s.targetScale;
    const int height = h * s.targetScale;
    ncnn::Mat pixels = feat;
    if (s.graphScale != s.targetScale) {
        pixels = reducePhotoTile(feat, width, height, x, y, src, progress);
        pad = 0;
    }
    const bool preserveAlpha = src.alphaType() != ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE;
    const bool premult = dst.alphaType() != ANDROID_BITMAP_FLAGS_ALPHA_UNPREMUL;
    const int startX = x * s.targetScale;
    const int startY = y * s.targetScale;
    const auto red = pixels.channel(0);
    const auto green = pixels.channel(1);
    const auto blue = pixels.channel(2);
    for (int py = 0; py < height; ++py) {
        if (!(py % 32)) progress.check();
        const float* r = red.row(py + pad) + pad;
        const float* g = green.row(py + pad) + pad;
        const float* b = blue.row(py + pad) + pad;
        uint8_t* out = dst.row(startY + py) + size_t(startX) * 4;
        for (int px = 0; px < width; ++px) {
            const uint8_t alpha = preserveAlpha ?
                sampleAlpha(src, startX + px, startY + py, s.targetScale, phases) : 255;
            const float colorScale = premult ? float(alpha) : 255.f;
            out[4 * px + 0] = byte(asNeuralFloat(r[px]) * colorScale);
            out[4 * px + 1] = byte(asNeuralFloat(g[px]) * colorScale);
            out[4 * px + 2] = byte(asNeuralFloat(b[px]) * colorScale);
            out[4 * px + 3] = alpha;
        }
    }
}

void processImage(const Session& s, const BitmapPixels& src, const BitmapPixels& dst,
                  const Progress& progress) {
    const auto phases = makeAlphaPhases(s.targetScale);
    const int tilesX = (src.width() + s.tile - 1) / s.tile;
    const int tilesY = (src.height() + s.tile - 1) / s.tile;
    const int count = tilesX * tilesY;
    progress.report(0, count);
    int done = 0;
    for (int y = 0; y < src.height(); y += s.tile) {
        const int h = std::min(s.tile, src.height() - y);
        for (int x = 0; x < src.width(); x += s.tile) {
            progress.check();
            const int w = std::min(s.tile, src.width() - x);
            const ncnn::Mat input = readTile(src, x, y, w, h);
            ncnn::Mat output;
            {
                auto ex = s.net->create_extractor();
                const int in = ex.input("data", input);
                if (in) {
                    throw std::runtime_error("Real-ESRGAN could not set the input tile (" +
                                             std::to_string(in) + ")");
                }
                const int result = ex.extract("output", output);
                if (result) {
                    if (result == -100) throw std::bad_alloc{};
                    throw std::runtime_error("Real-ESRGAN tile inference failed (" +
                                             std::to_string(result) + ")");
                }
            }
            progress.check();
            if (output.empty()) throw std::runtime_error("Real-ESRGAN returned an empty tile");
            if (output.elempack != 1) {
                ncnn::Mat unpacked;
                ncnn::Option conversion;
                conversion.num_threads = 1;
                ncnn::convert_packing(output, unpacked, 1, conversion);
                output = unpacked;
            }
            if (!output.empty() && output.elembits() == 16) {
                ncnn::Mat fp32;
                ncnn::Option conversion;
                conversion.num_threads = 1;
                ncnn::cast_float16_to_float32(output, fp32, conversion);
                output = fp32;
            }
            if (output.empty() || output.dims != 3 || output.c != 3 || output.elempack != 1 ||
                output.elemsize != sizeof(float) || output.w != input.w * s.graphScale ||
                output.h != input.h * s.graphScale) {
                throw std::runtime_error("Real-ESRGAN returned an unexpected tile layout or size");
            }
            writeTile(output, src, dst, s, x, y, w, h, progress, phases);
            progress.report(++done, count);
        }
    }
    progress.check();
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_resonance_realesrgan_NativeBridge_open(JNIEnv* env, jclass, jobject assetMgr,
                                               jstring param, jstring weights, jint graphScale,
                                               jint targetScale, jboolean preferVulkan) {
    try {
        if ((graphScale != 2 && graphScale != 4) || (targetScale != 2 && targetScale != 4) ||
            targetScale > graphScale) {
            throw std::invalid_argument("Unsupported Real-ESRGAN scale");
        }
        if (!assetMgr) throw std::invalid_argument("AssetManager is required");
        auto* mgr = AAssetManager_fromJava(env, assetMgr);
        if (!mgr) throw std::invalid_argument("Could not open app assets");
        const UtfString graphName(env, param);
        const UtfString weightName(env, weights);
        validateAsset(graphName.get(), ".param");
        validateAsset(weightName.get(), ".bin");
        auto s = std::make_shared<Session>();
        s->graphScale = graphScale;
        s->targetScale = targetScale;
#if NCNN_VULKAN
        if (preferVulkan) {
            const int device = chooseGpu();
            if (device >= 0) {
                try {
                    s->net = loadNet(mgr, graphName.get(), weightName.get(), device, s->tile);
                    s->useVulkan = true;
                } catch (const std::exception& e) {
                    __android_log_print(ANDROID_LOG_WARN, kTag, "Vulkan opening failed: %s", e.what());
                }
            }
        }
#else
        (void)preferVulkan;
#endif
        if (!s->net) {
            s->tile = 64;
            s->net = loadNet(mgr, graphName.get(), weightName.get(), -1, s->tile);
        }
        __android_log_print(ANDROID_LOG_INFO, kTag, "Opened %s session, %dx graph, %dx output, %d tile",
                           s->useVulkan ? "Vulkan" : "CPU", s->graphScale, s->targetScale, s->tile);
        return addSession(s);
    } catch (...) {
        translateException(env);
        return 0;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_resonance_realesrgan_NativeBridge_backend(JNIEnv* env, jclass, jlong handle) {
    try {
        const auto s = getSession(handle);
        return env->NewStringUTF(s->useVulkan ? "Vulkan" : "CPU");
    } catch (...) {
        translateException(env);
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_resonance_realesrgan_NativeBridge_process(JNIEnv* env, jclass, jlong handle, jobject input,
                                                  jobject output, jobject callback) {
    try {
        const auto s = getSession(handle);
        const std::unique_lock<std::mutex> lock(s->busy, std::try_to_lock);
        if (!lock.owns_lock()) throw std::runtime_error("Real-ESRGAN handle is already processing");
        const Progress progress(env, callback);
        progress.check();
        if (env->IsSameObject(input, output)) {
            throw std::invalid_argument("Input and output must be different Bitmaps");
        }
        const auto srcInfo = BitmapPixels::describe(env, input);
        const auto dstInfo = BitmapPixels::describe(env, output);
        if (uint64_t(srcInfo.width) * s->targetScale != dstInfo.width ||
            uint64_t(srcInfo.height) * s->targetScale != dstInfo.height) {
            throw std::invalid_argument("Output Bitmap dimensions do not match the requested scale");
        }
        if ((srcInfo.flags & ANDROID_BITMAP_FLAGS_ALPHA_MASK) != ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE &&
            (dstInfo.flags & ANDROID_BITMAP_FLAGS_ALPHA_MASK) == ANDROID_BITMAP_FLAGS_ALPHA_OPAQUE) {
            throw std::invalid_argument("Output Bitmap must support source transparency");
        }
        jclass bitmap = env->GetObjectClass(output);
        if (!bitmap) throw JavaExceptionPending{};
        jmethodID isMutable = env->GetMethodID(bitmap, "isMutable", "()Z");
        env->DeleteLocalRef(bitmap);
        if (!isMutable) throw JavaExceptionPending{};
        const jboolean mutableOutput = env->CallBooleanMethod(output, isMutable);
        if (env->ExceptionCheck()) throw JavaExceptionPending{};
        if (!mutableOutput) {
            throw std::invalid_argument("Output Bitmap must be mutable");
        }
        const BitmapPixels src(env, input, srcInfo);
        const BitmapPixels dst(env, output, dstInfo);
        processImage(*s, src, dst, progress);
    } catch (...) {
        translateException(env);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_resonance_realesrgan_NativeBridge_close(JNIEnv* env, jclass, jlong handle) {
    try {
        std::shared_ptr<Session> released;
        {
            std::lock_guard<std::mutex> lk(sessionsMutex);
            const auto it = sessions.find(handle);
            if (it == sessions.end()) return;
            released = std::move(it->second);
            sessions.erase(it);
        }
        // Destroy the model outside the registry lock. Any in-flight process owns another ref.
    } catch (...) {
        translateException(env);
    }
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM*, void*) {
    // JNI library unload cannot race with an active native Java method.
    sessions.clear();
#if NCNN_VULKAN
    if (gpuInstanceStarted) ncnn::destroy_gpu_instance();
#endif
}
