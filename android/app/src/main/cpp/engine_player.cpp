#include "engine_player.h"

#include "scripting/include/compiler.h"
#include "include/piston_engine_simulator.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <fstream>
#include <iterator>
#include <sstream>
#include <vector>

namespace {
std::vector<int16_t> readWave(const std::string &path) {
    std::ifstream file(path, std::ios::binary);
    const std::vector<char> bytes((std::istreambuf_iterator<char>(file)), {});
    std::vector<int16_t> samples;
    for (size_t i = 12; i + 8 <= bytes.size();) {
        uint32_t size;
        std::memcpy(&size, &bytes[i + 4], sizeof(size));
        if (std::memcmp(&bytes[i], "data", 4) == 0) {
            samples.resize(std::min<size_t>(size, bytes.size() - i - 8) / 2);
            std::memcpy(samples.data(), &bytes[i + 8], samples.size() * 2);
            break;
        }
        i += 8 + static_cast<size_t>(size) + (size & 1);
    }
    return samples;
}

Vehicle *defaultVehicle() {
    Vehicle::Parameters p;
    p.mass = 1500;
    p.diffRatio = 3.4;
    p.tireRadius = 0.25;
    p.dragCoefficient = 0.25;
    p.crossSectionArea = 2;
    p.rollingResistance = 100;
    Vehicle *vehicle = new Vehicle;
    vehicle->initialize(p);
    return vehicle;
}

Transmission *defaultTransmission() {
    const double gears[] = { 3, 2, 1 };
    Transmission::Parameters p;
    p.GearCount = 3;
    p.GearRatios = gears;
    p.MaxClutchTorque = 1000;
    Transmission *transmission = new Transmission;
    transmission->initialize(p);
    return transmission;
}
}

std::unique_ptr<EnginePlayer> EnginePlayer::load(
    const std::string &root, const std::string &script, std::string &error)
{
    std::ostringstream log;
    es_script::Compiler compiler;
    compiler.initialize({ piranha::IrPath(root + "/assets"), piranha::IrPath(root + "/es") });
    const bool compiled = compiler.compile(piranha::IrPath(script), log);
    es_script::Compiler::Output output;
    if (compiled) output = compiler.execute();
    compiler.destroy();
    if (!compiled || output.engine == nullptr) {
        error = compiled ? "no engine in the script" : log.str();
        return nullptr;
    }

    std::unique_ptr<EnginePlayer> player(new EnginePlayer);
    Engine *engine = player->m_engine = output.engine;
    player->m_vehicle = output.vehicle != nullptr ? output.vehicle : defaultVehicle();
    player->m_transmission = output.transmission != nullptr ? output.transmission : defaultTransmission();

    PistonEngineSimulator *simulator = player->m_simulator = static_cast<PistonEngineSimulator *>(
        engine->createSimulator(player->m_vehicle, player->m_transmission));
    engine->calculateDisplacement();
    player->m_originalFrequency = static_cast<int>(engine->getSimulationFrequency());
    simulator->setSimulationFrequency(player->m_originalFrequency);

    Synthesizer &synthesizer = simulator->synthesizer();
    Synthesizer::AudioParameters audio = synthesizer.getAudioParameters();
    audio.inputSampleNoise = static_cast<float>(engine->getInitialJitter());
    audio.airNoise = static_cast<float>(engine->getInitialNoise());
    audio.dF_F_mix = static_cast<float>(engine->getInitialHighFrequencyGain());
    audio.levelerTarget = 24000.0f; // the default, 30000, clips a few percent of the samples
    synthesizer.setAudioParameters(audio);

    for (int i = 0; i < engine->getExhaustSystemCount(); ++i) {
        ImpulseResponse *response = engine->getExhaustSystem(i)->getImpulseResponse();
        const std::vector<int16_t> samples = readWave(response->getFilename());
        if (samples.empty()) {
            error = "can't read " + response->getFilename();
            return nullptr;
        }
        synthesizer.initializeImpulseResponse(
            samples.data(), static_cast<unsigned int>(samples.size()),
            static_cast<float>(response->getVolume()), i);
    }

    // The synthesizer starts out full of silence, which would only delay the sound
    std::vector<int16_t> silence(synthesizer.getAvailableAudio());
    simulator->readAudioOutput(static_cast<int>(silence.size()), silence.data());

    engine->getIgnitionModule()->m_enabled = true;
    simulator->m_dyno.m_enabled = true;
    simulator->m_dyno.m_hold = true;
    player->m_redline = units::toRpm(engine->getRedline());
    return player;
}

EnginePlayer::~EnginePlayer() {
    if (m_simulator != nullptr) {
        m_simulator->releaseSimulation();
        delete m_simulator;
    }
    delete m_vehicle;
    delete m_transmission;
    if (m_engine != nullptr) {
        m_engine->destroy();
        delete m_engine;
    }
}

double EnginePlayer::getRpm() const {
    return std::abs(m_engine->getRpm());
}

int EnginePlayer::getFrequency() const {
    return m_simulator->getSimulationFrequency();
}

bool EnginePlayer::simplify() {
    const int next = static_cast<int>(getFrequency() * 0.85);
    if (next < std::max(6000, m_originalFrequency / 2)) return false;
    m_simulator->setSimulationFrequency(next);
    m_stepRemainder = 0.0;
    return true;
}

void EnginePlayer::settle(double rpm) {
    m_targetRpm = m_rpm = m_slowRpm = rpm;
    std::vector<int16_t> unused(4096);
    for (int i = 0; i < SampleRate / 4; i += BlockSamples) {
        render(unused.data(), static_cast<int>(unused.size()));
    }
}

int EnginePlayer::render(int16_t *out, int capacity) {
    const double dt = BlockSamples / static_cast<double>(SampleRate);

    // The speed arrives in small jumps, about a hundred a second
    m_rpm += (m_targetRpm - m_rpm) * (1 - std::exp(-dt / 0.025));
    m_slowRpm += (m_rpm - m_slowRpm) * (1 - std::exp(-dt / 0.15));

    // The pedal isn't read from the car yet, so guess it: gaining speed means open, losing it closed.
    // Pulling through a gear gains roughly a tenth of the range each second.
    const double gain = (m_rpm - m_slowRpm) / 0.15 / m_redline;
    const double guess = std::clamp(gain >= 0 ? 0.3 + 7.0 * gain : 0.3 + 5.0 * gain, 0.02, 1.0);
    m_throttle += (guess - m_throttle) * (1 - std::exp(-dt / 0.08));

    // The dyno keeps whatever direction the engine already turns in, and from a standstill that is backwards for
    // most engines, which sounds quite different. So push it the way its starter motor would.
    const double way = m_simulator->m_starterMotor.m_rotationSpeed < 0 ? -1 : 1;
    if (m_engine->getOutputCrankshaft()->m_body.v_theta * way <= 0) {
        for (int i = 0; i < m_engine->getCrankshaftCount(); ++i) {
            m_engine->getCrankshaft(i)->m_body.v_theta = way * units::rpm(100);
        }
    }
    m_simulator->m_dyno.m_rotationSpeed = units::rpm(m_rpm);
    m_engine->setSpeedControl(m_throttle);

    const double wanted = dt * getFrequency() + m_stepRemainder;
    const int steps = static_cast<int>(wanted);
    m_stepRemainder = wanted - steps;
    if (steps == 0) return 0;

    m_simulator->startSteps(steps);
    while (m_simulator->simulateStep()) {}
    m_simulator->endFrame();

    Synthesizer &synthesizer = m_simulator->synthesizer();
    synthesizer.renderAudio();
    return m_simulator->readAudioOutput(std::min(capacity, synthesizer.getAvailableAudio()), out);
}
