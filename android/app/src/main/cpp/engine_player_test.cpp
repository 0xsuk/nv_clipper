// engine_player_test <root> <script> [out.wav]: a short drive at the car's speeds, on the PC or the phone
#include "engine_player.h"

#include <chrono>
#include <cmath>
#include <cstdio>
#include <fstream>
#include <vector>

int main(int count, char **values) {
    using clock = std::chrono::steady_clock;
    const auto since = [](clock::time_point t) {
        return std::chrono::duration<double>(clock::now() - t).count();
    };
    std::string error;
    const auto start = clock::now();
    auto player = EnginePlayer::load(values[1], values[2], error);
    if (!player) {
        std::printf("FAILED %s: %s\n", values[2], error.c_str());
        return 1;
    }
    const double loaded = since(start);

    const double scale = player->getRedline() / 7000.0;
    player->settle(800 * scale);
    std::vector<int16_t> sound, block(4096);
    double off = 0, worst = 0, busy = 0;
    int checks = 0;
    for (double t = 0; t < 6; t += EnginePlayer::BlockSamples / 44100.0) {
        const double car = t < 1 ? 800 : t < 4 ? 800 + (t - 1) / 3 * 6000 : 6800 - (t - 4) / 2 * 5500;
        player->setTarget(car * scale);
        const auto begin = clock::now();
        const int n = player->render(block.data(), 4096);
        const double took = since(begin);
        busy += took;
        worst = std::max(worst, took);
        sound.insert(sound.end(), block.begin(), block.begin() + n);
        if (t > 0.5) { off += std::abs(player->getRpm() - car * scale) / (car * scale); ++checks; }
    }
    double energy = 0;
    int peak = 0, clipped = 0;
    for (int16_t s : sound) {
        energy += double(s) * s;
        peak = std::max(peak, std::abs(int(s)));
        clipped += std::abs(int(s)) >= 32767;
    }
    const std::string name = values[2];
    std::printf("%-28s redline %5.0f load %.2fs busy %3.0f%% worst %.2fms rpm off %4.1f%% rms %5.0f peak %5d clipped %d sound %.2fs\n",
        name.substr(name.rfind('/') + 1).c_str(), player->getRedline(), loaded, busy / 6 * 100, worst * 1000,
        off / checks * 100, std::sqrt(energy / sound.size()), peak, clipped, sound.size() / 44100.0);

    if (count > 3) {
        std::ofstream file(values[3], std::ios::binary);
        const auto word = [&](uint32_t v) { file.write(reinterpret_cast<char *>(&v), 4); };
        const uint32_t size = static_cast<uint32_t>(sound.size() * 2);
        file.write("RIFF", 4); word(36 + size); file.write("WAVEfmt ", 8); word(16); word(0x10001);
        word(44100); word(88200); word(0x100002); file.write("data", 4); word(size);
        file.write(reinterpret_cast<char *>(sound.data()), size);
    }
    player.reset();
    return 0;
}
