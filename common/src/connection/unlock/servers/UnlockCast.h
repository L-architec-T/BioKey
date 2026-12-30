#ifndef PCBU_DESKTOP_UNLOCKCAST_H
#define PCBU_DESKTOP_UNLOCKCAST_H

#include <atomic>
#include <cstdint>
#include <functional>
#include <optional>
#include <string>
#include <thread>
#include <vector>

#include "storage/PairedDevicesStorage.h"

/**
 * Way round for routers that no longer pass anything directly between two Wi-Fi devices (client
 * isolation, stuck tables) while broadcasts still get through: the phone is woken up but its TCP
 * connection to TCPUnlockServer never succeeds. The same challenge/response then travels in
 * multicast packets, on the unlock port, for as long as one TCPUnlockServer runs.
 *
 * Group 224.0.0.251 (link scope, the one routers never filter since mDNS uses it).
 * Packet: "BIOK1" | direction (1): 'Q' phone -> PC, 'R' PC -> phone | SHA-256(deviceId)[0..16]
 *         | session (16, random, chosen by the phone) | nonce (12) | AES-256-GCM(JSON), the 38
 *         bytes before the nonce being authenticated, key = SHA-256(encryptionKey || "biokey-cast").
 *
 * Phone -> PC: {"op":"hello"}                             repeated until the challenge arrives
 *              {"op":"wait","token"}                      every 2 s while the user is being asked
 *              {"op":"answer","token","error","passwordKey"}  repeated until "done"
 * PC -> phone: {"op":"challenge","protoVersion","user","program","token"}, {"op":"done"}
 *
 * Everybody on the network receives these packets, hence two rules. Nothing is ever sent in
 * clear, refusals included. And whatever moves the unlock forward must carry the token, drawn
 * for this one attempt: a recorded packet is worthless afterwards. Any other packet is ignored
 * rather than reported, so that nobody can make an unlock fail by sending garbage.
 */
class UnlockCast {
public:
  struct Callbacks {
    /** The phone holds the challenge and is asking its user. */
    std::function<void()> onWaiting{};
    /** Called at most once per answer received; error is empty when unlocking was approved. */
    std::function<void(const PairedDevice &device, const std::string &error, const std::string &passwordKey)> onAnswer{};
  };

  UnlockCast(std::string user, std::string program, std::string token, uint16_t port, Callbacks callbacks);
  ~UnlockCast();

  void Start();
  void Stop();

  static constexpr size_t TAG_SIZE = 16;
  static constexpr size_t HEAD_SIZE = 5 + 1 + 16 + 16;

  static std::vector<uint8_t> Seal(const std::vector<uint8_t> &head, const std::string &encKey, const std::string &json);
  static std::optional<std::string> Open(const std::vector<uint8_t> &packet, const std::string &encKey);
  static std::vector<uint8_t> DeviceTag(const std::string &deviceId);

private:
  void Run();
  /** The packets to send back, if any. */
  std::vector<std::vector<uint8_t>> Handle(const std::vector<uint8_t> &packet);

  std::string m_User, m_Program, m_Token;
  uint16_t m_Port;
  Callbacks m_Callbacks;
  std::vector<PairedDevice> m_Devices{};
  bool m_Answered{};

  std::thread m_Thread{};
  std::atomic<bool> m_IsRunning{};
};

#endif
