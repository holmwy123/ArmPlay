/*
 * ArmPlay's addition to LibretroDroid (GPL-3.0, like the rest of it): NetPlay in lockstep.
 *
 * Two phones run the same game. Before a frame runs, every player's buttons for THAT frame must be here; until they are, the frame
 * waits (the picture just holds). The local player's buttons are read once per frame and used `delay` frames later, which gives them
 * time to travel to the other phone. Both phones then feed the core exactly the same buttons on exactly the same frames, so both
 * games stay identical, frame for frame, without sending any video.
 */
#ifndef LIBRETRODROID_NETPLAY_H
#define LIBRETRODROID_NETPLAY_H

#include <cstdint>
#include <mutex>
#include <map>
#include <vector>
#include <array>
#include <atomic>

namespace libretrodroid {

class Input;

struct NetInput {
    uint16_t buttons = 0;          // RetroPad buttons, bit n = RETRO_DEVICE_ID_JOYPAD n
    int16_t axes[4] = {0, 0, 0, 0}; // left x, left y, right x, right y
};

class NetPlay {
public:
    static NetPlay& get() {
        static NetPlay instance;
        return instance;
    }
    NetPlay(NetPlay const&) = delete;
    void operator=(NetPlay const&) = delete;

    void start(int localPlayer, int playerCount, int inputDelay);
    void stop();
    bool active() const { return on.load(); }

    // The core's thread, once per frame: false if the frame has to wait (someone's buttons haven't arrived).
    // When true, the local player's buttons are read now (for frame + delay) and this frame's buttons are set.
    bool begin(Input& input);
    void end();
    int16_t state(unsigned port, unsigned device, unsigned index, unsigned id);

    // From the app: another player's buttons for one frame
    void pushRemote(int frame, int player, const NetInput& in);
    // To the app: the local player's buttons since the last call, 6 numbers each (frame, buttons, 4 axes)
    std::vector<int32_t> takeOutgoing();
    int frame();

    // Sync checks: every 120 frames a fingerprint of the game's whole state (small games only), to compare between phones
    bool checkDue();
    void addCheck(int frame, uint32_t hash);
    std::vector<int32_t> takeChecks();

private:
    NetPlay() = default;

    std::mutex lock;
    std::atomic<bool> on { false };
    int local = 0;
    int players = 2;
    int delay = 2;
    int current = 0;
    std::map<int, std::array<NetInput, 4>> inputs;
    std::map<int, int> have;
    std::array<NetInput, 4> now {};
    std::vector<int32_t> outbox;
    std::vector<int32_t> checks;
};

}

#endif //LIBRETRODROID_NETPLAY_H
