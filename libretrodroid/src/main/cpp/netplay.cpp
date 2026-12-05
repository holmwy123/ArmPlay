/*
 * ArmPlay's addition to LibretroDroid (GPL-3.0): NetPlay in lockstep. See netplay.h.
 */
#include "netplay.h"
#include "input.h"

#include "../../libretro-common/include/libretro.h"

namespace libretrodroid {

void NetPlay::start(int localPlayer, int playerCount, int inputDelay) {
    std::lock_guard<std::mutex> l(lock);
    local = localPlayer;
    players = playerCount < 1 ? 1 : (playerCount > 4 ? 4 : playerCount);
    delay = inputDelay < 0 ? 0 : inputDelay;
    current = 0;
    inputs.clear();
    have.clear();
    outbox.clear();
    checks.clear();
    now = {};
    // the first `delay` frames: nobody has pressed anything yet, on either phone
    int all = (1 << players) - 1;
    for (int f = 0; f < delay; f++) {
        inputs[f] = {};
        have[f] = all;
    }
    on.store(true);
}

void NetPlay::stop() {
    on.store(false);
    std::lock_guard<std::mutex> l(lock);
    inputs.clear();
    have.clear();
    outbox.clear();
    checks.clear();
    now = {};
}

bool NetPlay::begin(Input& input) {
    std::lock_guard<std::mutex> l(lock);
    int all = (1 << players) - 1;
    auto h = have.find(current);
    if (h == have.end() || (h->second & all) != all) return false;

    // this phone's player: read from the controller / touch controls (always port 0 on each phone), used `delay` frames from now
    NetInput mine;
    for (unsigned id = 0; id < 16; id++) {
        if (input.getInputState(0, RETRO_DEVICE_JOYPAD, 0, id)) mine.buttons |= (uint16_t) (1u << id);
    }
    mine.axes[0] = input.getInputState(0, RETRO_DEVICE_ANALOG, RETRO_DEVICE_INDEX_ANALOG_LEFT, RETRO_DEVICE_ID_ANALOG_X);
    mine.axes[1] = input.getInputState(0, RETRO_DEVICE_ANALOG, RETRO_DEVICE_INDEX_ANALOG_LEFT, RETRO_DEVICE_ID_ANALOG_Y);
    mine.axes[2] = input.getInputState(0, RETRO_DEVICE_ANALOG, RETRO_DEVICE_INDEX_ANALOG_RIGHT, RETRO_DEVICE_ID_ANALOG_X);
    mine.axes[3] = input.getInputState(0, RETRO_DEVICE_ANALOG, RETRO_DEVICE_INDEX_ANALOG_RIGHT, RETRO_DEVICE_ID_ANALOG_Y);

    int f = current + delay;
    if ((have[f] & (1 << local)) == 0) {
        inputs[f][local] = mine;
        have[f] |= (1 << local);
        outbox.push_back(f);
        outbox.push_back(mine.buttons);
        for (int a = 0; a < 4; a++) outbox.push_back(mine.axes[a]);
    }

    now = inputs[current];
    return true;
}

void NetPlay::end() {
    std::lock_guard<std::mutex> l(lock);
    inputs.erase(current);
    have.erase(current);
    current++;
}

int16_t NetPlay::state(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port >= (unsigned) players || port >= 4) return 0;
    const NetInput& s = now[port];
    switch (device) {
        case RETRO_DEVICE_JOYPAD:
            if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t) s.buttons;
            return id < 16 ? (int16_t) ((s.buttons >> id) & 1u) : 0;
        case RETRO_DEVICE_ANALOG:
            if (index == RETRO_DEVICE_INDEX_ANALOG_LEFT) return id == RETRO_DEVICE_ID_ANALOG_X ? s.axes[0] : s.axes[1];
            if (index == RETRO_DEVICE_INDEX_ANALOG_RIGHT) return id == RETRO_DEVICE_ID_ANALOG_X ? s.axes[2] : s.axes[3];
            return 0;
        default:
            return 0;
    }
}

void NetPlay::pushRemote(int frame, int player, const NetInput& in) {
    if (player < 0 || player >= 4) return;
    std::lock_guard<std::mutex> l(lock);
    if (frame < current || frame > current + 600) return;
    if (have[frame] & (1 << player)) return;
    inputs[frame][player] = in;
    have[frame] |= (1 << player);
}

std::vector<int32_t> NetPlay::takeOutgoing() {
    std::lock_guard<std::mutex> l(lock);
    std::vector<int32_t> out;
    out.swap(outbox);
    return out;
}

int NetPlay::frame() {
    std::lock_guard<std::mutex> l(lock);
    return current;
}

bool NetPlay::checkDue() {
    std::lock_guard<std::mutex> l(lock);
    return current > 0 && current % 120 == 0;
}

void NetPlay::addCheck(int frame, uint32_t hash) {
    std::lock_guard<std::mutex> l(lock);
    checks.push_back(frame);
    checks.push_back((int32_t) hash);
    if (checks.size() > 64) checks.erase(checks.begin(), checks.begin() + 2);
}

std::vector<int32_t> NetPlay::takeChecks() {
    std::lock_guard<std::mutex> l(lock);
    std::vector<int32_t> out;
    out.swap(checks);
    return out;
}

}
