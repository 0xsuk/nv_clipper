// Plays the simulated engine through AAudio. One thread computes the sound just ahead of the speaker.
#include "engine_player.h"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <semaphore.h>
#include <sys/resource.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstdio>
#include <ctime>
#include <mutex>
#include <thread>
#include <vector>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "EngineSound", __VA_ARGS__)

namespace {
constexpr int Rate = EnginePlayer::SampleRate;
constexpr unsigned int RingSize = 1 << 15;
constexpr double StaleSeconds = 0.7;
constexpr double StillRpm = 150;
constexpr double FadeSeconds = 0.06;
constexpr double ShortestMs = 15, LongestMs = 100;

double seconds() {
    return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
}

// Tells the system how long each block may take, so that it picks a fast enough core and clock.
// The functions exist since Android 13.
class PerformanceHint {
    public:
        PerformanceHint(int64_t targetNanos) {
            void *library = dlopen("libandroid.so", RTLD_NOW);
            const auto manager = reinterpret_cast<void *(*)()>(dlsym(library, "APerformanceHint_getManager"));
            const auto create = reinterpret_cast<void *(*)(void *, const int32_t *, size_t, int64_t)>(
                dlsym(library, "APerformanceHint_createSession"));
            m_report = reinterpret_cast<int (*)(void *, int64_t)>(
                dlsym(library, "APerformanceHint_reportActualWorkDuration"));
            m_close = reinterpret_cast<void (*)(void *)>(dlsym(library, "APerformanceHint_closeSession"));
            if (!manager || !create || !m_report || !m_close || !manager()) return;
            const int32_t thread = gettid();
            m_session = create(manager(), &thread, 1, targetNanos);
        }
        ~PerformanceHint() { if (m_session) m_close(m_session); }
        void report(double took) {
            if (m_session) m_report(m_session, std::max<int64_t>(1, static_cast<int64_t>(took * 1e9)));
        }
        bool works() const { return m_session != nullptr; }

    private:
        void *m_session = nullptr;
        int (*m_report)(void *, int64_t) = nullptr;
        void (*m_close)(void *) = nullptr;
};

class EngineSound {
    public:
        void start() {
            if (m_run.exchange(true)) return;
            m_thread = std::thread([this] { run(); });
        }

        void stop() {
            if (!m_run.exchange(false)) return;
            sem_post(&m_wake);
            m_thread.join();
            delete m_next.exchange(nullptr);
        }

        // The old engine is handed back through collect(), so that freeing it never delays the sound
        void play(std::unique_ptr<EnginePlayer> player) { delete m_next.exchange(player.release()); }
        void collect() { delete m_old.exchange(nullptr); }

        void setCar(double rpm) {
            m_carRpm = rpm;
            m_carTime = seconds();
        }
        void setVolume(double volume) { m_volume = volume; }
        void setScale(double redline) { m_carRedline = redline; }
        // 0 lets the buffer grow by itself whenever the sound breaks up
        void setBuffer(double ms) {
            m_fixedMs = ms;
            m_bufferMs = ms > 0 ? ms : ShortestMs;
        }

        std::string stats() {
            const std::lock_guard<std::mutex> lock(m_statsMutex);
            return m_stats;
        }

    private:
        static aaudio_data_callback_result_t onData(AAudioStream *, void *self, void *data, int32_t frames) {
            static_cast<EngineSound *>(self)->fill(static_cast<int16_t *>(data), frames);
            return AAUDIO_CALLBACK_RESULT_CONTINUE;
        }

        // Happens when headphones, Bluetooth or the monitor come and go
        static void onError(AAudioStream *, void *self, aaudio_result_t) {
            static_cast<EngineSound *>(self)->m_lost = true;
        }

        unsigned int buffered() const {
            return m_written.load(std::memory_order_acquire) - m_read.load(std::memory_order_acquire);
        }

        void fill(int16_t *target, int frames) {
            const int available = static_cast<int>(buffered());
            const int count = std::min(frames, available);
            const unsigned int start = m_read.load(std::memory_order_relaxed);
            for (int i = 0; i < count; ++i) target[i] = m_ring[(start + i) % RingSize];
            std::fill(target + count, target + frames, static_cast<int16_t>(0));
            m_read.store(start + count, std::memory_order_release);
            if (m_playing) {
                m_lowest = std::min(m_lowest.load(), available - count);
                if (count < frames) ++m_gaps;
            }
            sem_post(&m_wake);
        }

        bool open() {
            AAudioStreamBuilder *builder = nullptr;
            if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return false;
            AAudioStreamBuilder_setSampleRate(builder, Rate);
            AAudioStreamBuilder_setChannelCount(builder, 1);
            AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
            AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            AAudioStreamBuilder_setDataCallback(builder, onData, this);
            AAudioStreamBuilder_setErrorCallback(builder, onError, this);
            const aaudio_result_t result = AAudioStreamBuilder_openStream(builder, &m_stream);
            AAudioStreamBuilder_delete(builder);
            if (result != AAUDIO_OK) {
                LOG("can't open the speaker: %s", AAudio_convertResultToText(result));
                m_stream = nullptr;
                return false;
            }
            m_lost = false;
            m_xruns = 0;
            AAudioStream_setBufferSizeInFrames(m_stream, 2 * AAudioStream_getFramesPerBurst(m_stream));
            AAudioStream_requestStart(m_stream);
            LOG("speaker: burst %d, buffer %d, low latency %d",
                AAudioStream_getFramesPerBurst(m_stream), AAudioStream_getBufferSizeInFrames(m_stream),
                AAudioStream_getPerformanceMode(m_stream) == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            return true;
        }

        void close() {
            if (m_stream == nullptr) return;
            AAudioStream_requestStop(m_stream);
            AAudioStream_close(m_stream);
            m_stream = nullptr;
            m_playing = false;
            m_read = m_written.load();
        }

        void run() {
            pthread_setname_np(pthread_self(), "engine-sound");
            setpriority(PRIO_PROCESS, gettid(), -19);
            PerformanceHint hint(static_cast<int64_t>(0.6e9 * EnginePlayer::BlockSamples / Rate));
            LOG("sound thread: nice %d, performance hint %d", getpriority(PRIO_PROCESS, gettid()), hint.works());

            EnginePlayer *engine = nullptr;
            std::vector<int16_t> block(4096);
            double level = 0, quietSince = seconds(), busy = 0, lastReport = seconds(), calmSince = seconds();
            double worst = 0;
            long made = 0;
            int heavySeconds = 0;

            while (m_run) {
                const double now = seconds();
                const bool alive = now - m_carTime < StaleSeconds && m_carRpm > StillRpm;
                const bool change = m_next.load() != nullptr;

                if (change && level <= 0 && m_old.load() == nullptr) {
                    EnginePlayer *next = m_next.exchange(nullptr);
                    if (next != nullptr) {
                        m_old = engine;
                        engine = next;
                        heavySeconds = 0;
                        if (m_fixedMs <= 0) m_bufferMs = ShortestMs;
                    }
                    continue;
                }

                const bool wanted = engine != nullptr && alive && !change;
                if (wanted || level > 0) {
                    quietSince = now;
                    if (m_stream == nullptr && !open()) {
                        level = 0;
                        usleep(500000);
                        continue;
                    }
                }
                if (m_lost) {
                    close();
                    continue;
                }
                if (m_stream != nullptr && now - quietSince > 5) close();
                if (m_stream == nullptr) {
                    wait(50);
                    report(lastReport, busy, made, worst, engine, false);
                    continue;
                }

                const int target = static_cast<int>(m_bufferMs * Rate / 1000);
                if (static_cast<int>(buffered()) >= target) {
                    m_playing = level > 0;
                    wait(5);
                }
                else if (!wanted && level <= 0) {
                    m_playing = false;
                    write(std::vector<int16_t>(EnginePlayer::BlockSamples).data(), EnginePlayer::BlockSamples);
                }
                else {
                    const double redline = engine->getRedline();
                    const double scale = m_carRedline > 0 ? redline / m_carRedline : 1.0;
                    if (alive) engine->setTarget(std::min(m_carRpm * scale, redline * 1.02));
                    const double begin = seconds();
                    const int count = engine->render(block.data(), static_cast<int>(block.size()));
                    const double took = seconds() - begin;
                    hint.report(took);
                    busy += took;
                    worst = std::max(worst, took);
                    made += count;
                    const double step = (wanted ? 1 : -1) / (FadeSeconds * Rate);
                    const double volume = m_volume;
                    for (int i = 0; i < count; ++i) {
                        level = std::clamp(level + step, 0.0, 1.0);
                        m_gain += (volume - m_gain) * 0.001;
                        block[i] = static_cast<int16_t>(block[i] * level * m_gain);
                    }
                    write(block.data(), count);
                }

                if (now - lastReport >= 1) {
                    const double load = made > 0 ? busy * Rate / made : 0;
                    const int gaps = m_gaps;
                    if (gaps > 0) calmSince = now;
                    if (m_fixedMs <= 0) {
                        if (gaps > 0) m_bufferMs = std::min(LongestMs, m_bufferMs + 8);
                        else if (now - calmSince > 60 && m_bufferMs > ShortestMs) {
                            m_bufferMs = std::max(ShortestMs, m_bufferMs - 2);
                            calmSince = now - 30;
                        }
                    }
                    // No buffer helps when a second of sound takes longer than a second
                    heavySeconds = load > 0.92 ? heavySeconds + 1 : 0;
                    if (heavySeconds >= 2 && engine != nullptr) {
                        if (engine->simplify()) LOG("too heavy, now %d steps a second", engine->getFrequency());
                        heavySeconds = 0;
                    }
                    const int xruns = AAudioStream_getXRunCount(m_stream);
                    if (xruns > m_xruns) {
                        m_xruns = xruns;
                        AAudioStream_setBufferSizeInFrames(m_stream, std::min(
                            AAudioStream_getBufferCapacityInFrames(m_stream),
                            AAudioStream_getBufferSizeInFrames(m_stream) + AAudioStream_getFramesPerBurst(m_stream)));
                    }
                    report(lastReport, busy, made, worst, engine, level > 0);
                }
            }
            close();
            delete engine;
        }

        void wait(int ms) {
            timespec until;
            clock_gettime(CLOCK_REALTIME, &until);
            until.tv_nsec += ms * 1000000L;
            if (until.tv_nsec >= 1000000000L) {
                until.tv_nsec -= 1000000000L;
                ++until.tv_sec;
            }
            sem_timedwait(&m_wake, &until);
        }

        void write(const int16_t *samples, int count) {
            const unsigned int position = m_written.load(std::memory_order_relaxed);
            count = std::min(count, static_cast<int>(RingSize - buffered()));
            for (int i = 0; i < count; ++i) m_ring[(position + i) % RingSize] = samples[i];
            m_written.store(position + count, std::memory_order_release);
        }

        // From a sample leaving this app to the speaker, as far as Android knows
        double speakerMs() const {
            int64_t frame = 0, time = 0;
            if (m_stream == nullptr
                    || AAudioStream_getTimestamp(m_stream, CLOCK_MONOTONIC, &frame, &time) != AAUDIO_OK) return 0;
            const double since = seconds() - time * 1e-9;
            return std::max(0.0, ((AAudioStream_getFramesWritten(m_stream) - frame) / double(Rate) - since) * 1000);
        }

        void report(double &last, double &busy, long &made, double &worst, EnginePlayer *engine, bool sounding) {
            const double now = seconds();
            if (now - last < 1) return;
            last = now;
            const int gaps = m_gaps.exchange(0);
            const int lowest = m_lowest.exchange(INT_MAX);
            char text[256];
            std::snprintf(text, sizeof(text),
                "sounding=%d rpm=%.0f load=%.0f gaps=%d buffer=%.0f lowest=%.1f speaker=%.0f worst=%.1f hz=%d",
                sounding, engine != nullptr ? engine->getRpm() : 0.0, made > 0 ? 100 * busy * Rate / made : 0.0,
                gaps, m_bufferMs.load(), lowest == INT_MAX ? -1.0 : 1000.0 * lowest / Rate, speakerMs(),
                worst * 1000, engine != nullptr ? engine->getFrequency() : 0);
            busy = worst = 0;
            made = 0;
            if (sounding) LOG("%s", text);
            const std::lock_guard<std::mutex> lock(m_statsMutex);
            m_stats = text;
        }

        std::thread m_thread;
        std::atomic<bool> m_run{ false }, m_playing{ false }, m_lost{ false };
        std::atomic<EnginePlayer *> m_next{ nullptr }, m_old{ nullptr };
        std::atomic<double> m_carRpm{ 0 }, m_carTime{ -10 }, m_volume{ 0.5 }, m_carRedline{ 7000 };
        std::atomic<double> m_fixedMs{ 0 }, m_bufferMs{ ShortestMs };
        double m_gain = 0;

        AAudioStream *m_stream = nullptr;
        int m_xruns = 0;
        std::vector<int16_t> m_ring = std::vector<int16_t>(RingSize);
        std::atomic<unsigned int> m_written{ 0 }, m_read{ 0 };
        std::atomic<int> m_gaps{ 0 }, m_lowest{ INT_MAX };
        sem_t m_wake = [] { sem_t s; sem_init(&s, 0, 0); return s; }();

        std::mutex m_statsMutex;
        std::string m_stats;
};

EngineSound &sound() {
    static EngineSound *instance = new EngineSound;
    return *instance;
}

std::string text(JNIEnv *env, jstring value) {
    const char *chars = env->GetStringUTFChars(value, nullptr);
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}
}

extern "C" {
// Slow (compiles the engine): call from a worker thread, one at a time. Returns null or what went wrong
JNIEXPORT jstring JNICALL Java_com_nvclipper_android_EngineSound_nativeLoad(
    JNIEnv *env, jclass, jstring root, jstring script, jdouble idle)
{
    std::string error;
    const double start = seconds();
    std::unique_ptr<EnginePlayer> player = EnginePlayer::load(text(env, root), text(env, script), error);
    if (!player) return env->NewStringUTF(error.c_str());
    const double compiled = seconds();
    player->settle(idle * player->getRedline());
    LOG("loaded in %.2f s, settled in %.2f s", compiled - start, seconds() - compiled);
    sound().collect();
    sound().play(std::move(player));
    return nullptr;
}
JNIEXPORT void JNICALL Java_com_nvclipper_android_EngineSound_nativeStart(JNIEnv *, jclass) { sound().start(); }
JNIEXPORT void JNICALL Java_com_nvclipper_android_EngineSound_nativeStop(JNIEnv *, jclass) {
    sound().stop();
    sound().collect();
}
JNIEXPORT void JNICALL Java_com_nvclipper_android_EngineSound_nativeCollect(JNIEnv *, jclass) { sound().collect(); }
JNIEXPORT void JNICALL Java_com_nvclipper_android_EngineSound_nativeCar(JNIEnv *, jclass, jdouble rpm) {
    sound().setCar(rpm);
}
JNIEXPORT void JNICALL Java_com_nvclipper_android_EngineSound_nativeSettings(
    JNIEnv *, jclass, jdouble volume, jdouble carRedline, jdouble bufferMs)
{
    sound().setVolume(volume);
    sound().setScale(carRedline);
    sound().setBuffer(bufferMs);
}
JNIEXPORT jstring JNICALL Java_com_nvclipper_android_EngineSound_nativeStats(JNIEnv *env, jclass) {
    return env->NewStringUTF(sound().stats().c_str());
}
}
