#pragma once

#include <cstdint>
#include <memory>
#include <string>

class Engine;
class PistonEngineSimulator;
class Transmission;
class Vehicle;

// One simulated engine that is turned at the speed it is told and gives back its sound.
// Not thread safe: load() may run anywhere, afterwards one thread at a time may use the engine.
class EnginePlayer {
    public:
        static constexpr int SampleRate = 44100;
        static constexpr int BlockSamples = 64;

        // root holds the folders "assets" and "es"; script is a file made for one engine
        static std::unique_ptr<EnginePlayer> load(
            const std::string &root, const std::string &script, std::string &error);
        ~EnginePlayer();

        // rpm of the simulated engine
        void setTarget(double rpm) { m_targetRpm = rpm; }

        // About BlockSamples samples; returns how many were written
        int render(int16_t *out, int capacity);

        // Runs a moment without output, so that the sound starts already settled
        void settle(double rpm);

        // Coarser steps for an engine that is too heavy for this device. False when at the limit
        bool simplify();

        double getRedline() const { return m_redline; }
        double getRpm() const;
        int getFrequency() const;

    private:
        EnginePlayer() = default;

        Engine *m_engine = nullptr;
        Vehicle *m_vehicle = nullptr;
        Transmission *m_transmission = nullptr;
        PistonEngineSimulator *m_simulator = nullptr;

        double m_redline = 0.0;
        double m_targetRpm = 0.0;
        double m_rpm = 0.0;
        double m_slowRpm = 0.0;
        double m_throttle = 0.0;
        double m_stepRemainder = 0.0;
        int m_originalFrequency = 0;
};
