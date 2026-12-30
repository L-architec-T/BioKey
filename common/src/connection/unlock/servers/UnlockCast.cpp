#include "UnlockCast.h"

#include <algorithm>
#include <chrono>
#include <memory>

#include <boost/asio.hpp>
#include <nlohmann/json.hpp>
#include <openssl/evp.h>
#include <openssl/rand.h>
#include <spdlog/spdlog.h>

#include "platform/NetworkHelper.h"
#include "utils/AppInfo.h"

using boost::asio::ip::udp;

constexpr auto CAST_GROUP = "224.0.0.251";
constexpr auto KEY_LABEL = "biokey-cast";
constexpr uint8_t MAGIC[] = {'B', 'I', 'O', 'K', '1'};
constexpr size_t NONCE_SIZE = 12;
constexpr size_t GCM_TAG = 16;
constexpr size_t MAX_PACKET = 4096;
// The PC stops listening right after the answer, so its acknowledgement cannot be asked for again.
constexpr int DONE_COPIES = 3;

using CipherCtx = std::unique_ptr<EVP_CIPHER_CTX, decltype(&EVP_CIPHER_CTX_free)>;

static std::vector<uint8_t> Sha256Bytes(const std::string &text) {
  std::vector<uint8_t> hash(32);
  unsigned int length{};
  if(EVP_Digest(text.data(), text.size(), hash.data(), &length, EVP_sha256(), nullptr) != 1 || length != hash.size())
    return {};
  return hash;
}

std::vector<uint8_t> UnlockCast::DeviceTag(const std::string &deviceId) {
  auto hash = Sha256Bytes(deviceId);
  hash.resize(TAG_SIZE);
  return hash;
}

std::vector<uint8_t> UnlockCast::Seal(const std::vector<uint8_t> &head, const std::string &encKey, const std::string &json) {
  auto key = Sha256Bytes(encKey + KEY_LABEL);
  CipherCtx ctx(EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
  if(key.empty() || !ctx)
    return {};

  auto packet = head;
  packet.resize(head.size() + NONCE_SIZE + json.size() + GCM_TAG);
  auto nonce = packet.data() + head.size();
  auto body = nonce + NONCE_SIZE;
  int length{};
  if(RAND_bytes(nonce, NONCE_SIZE) != 1 || EVP_EncryptInit_ex(ctx.get(), EVP_aes_256_gcm(), nullptr, key.data(), nonce) != 1 ||
     EVP_EncryptUpdate(ctx.get(), nullptr, &length, head.data(), static_cast<int>(head.size())) != 1 ||
     EVP_EncryptUpdate(ctx.get(), body, &length, reinterpret_cast<const uint8_t *>(json.data()), static_cast<int>(json.size())) != 1 ||
     EVP_EncryptFinal_ex(ctx.get(), body + length, &length) != 1 ||
     EVP_CIPHER_CTX_ctrl(ctx.get(), EVP_CTRL_GCM_GET_TAG, GCM_TAG, body + json.size()) != 1)
    return {};
  return packet;
}

std::optional<std::string> UnlockCast::Open(const std::vector<uint8_t> &packet, const std::string &encKey) {
  if(packet.size() <= HEAD_SIZE + NONCE_SIZE + GCM_TAG)
    return {};
  auto key = Sha256Bytes(encKey + KEY_LABEL);
  CipherCtx ctx(EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
  if(key.empty() || !ctx)
    return {};

  auto nonce = packet.data() + HEAD_SIZE;
  auto body = nonce + NONCE_SIZE;
  auto bodySize = packet.size() - HEAD_SIZE - NONCE_SIZE - GCM_TAG;
  std::string json(bodySize, '\0');
  auto out = reinterpret_cast<uint8_t *>(json.data());
  int length{};
  if(EVP_DecryptInit_ex(ctx.get(), EVP_aes_256_gcm(), nullptr, key.data(), nonce) != 1 ||
     EVP_DecryptUpdate(ctx.get(), nullptr, &length, packet.data(), HEAD_SIZE) != 1 ||
     EVP_DecryptUpdate(ctx.get(), out, &length, body, static_cast<int>(bodySize)) != 1 ||
     EVP_CIPHER_CTX_ctrl(ctx.get(), EVP_CTRL_GCM_SET_TAG, GCM_TAG, const_cast<uint8_t *>(body + bodySize)) != 1 ||
     EVP_DecryptFinal_ex(ctx.get(), out + length, &length) != 1)
    return {};
  return json;
}

UnlockCast::UnlockCast(std::string user, std::string program, std::string token, uint16_t port, Callbacks callbacks)
    : m_User(std::move(user)), m_Program(std::move(program)), m_Token(std::move(token)), m_Port(port), m_Callbacks(std::move(callbacks)) {}

UnlockCast::~UnlockCast() {
  Stop();
}

void UnlockCast::Start() {
  if(m_IsRunning.exchange(true))
    return;
  for(const auto &device : PairedDevicesStorage::GetDevicesForUser(m_User)) {
    if(!device.encryptionKey.empty())
      m_Devices.emplace_back(device);
  }
  m_Thread = std::thread([this]() {
    // Only a way round: whatever goes wrong here must leave the TCP server alone.
    try {
      Run();
    } catch(const std::exception &ex) {
      spdlog::warn("UnlockCast: stopped: {}", ex.what());
    }
  });
}

void UnlockCast::Stop() {
  m_IsRunning = false;
  if(m_Thread.joinable())
    m_Thread.join();
}

void UnlockCast::Run() {
  boost::system::error_code ec;
  boost::asio::io_context context;
  udp::socket socket(context);
  auto group = boost::asio::ip::make_address_v4(CAST_GROUP);

  socket.open(udp::v4());
  socket.set_option(udp::socket::reuse_address(true));
  socket.bind(udp::endpoint(udp::v4(), m_Port));
  socket.non_blocking(true);
  socket.set_option(boost::asio::ip::multicast::hops(1), ec);
  socket.set_option(boost::asio::ip::multicast::enable_loopback(true), ec);

  std::vector<boost::asio::ip::address_v4> cards{};
  for(const auto &target : NetworkHelper::GetBroadcastTargets()) {
    auto address = boost::asio::ip::make_address_v4(target.sourceIP, ec);
    if(ec)
      continue;
    socket.set_option(boost::asio::ip::multicast::join_group(group, address), ec);
    if(ec)
      spdlog::debug("UnlockCast: cannot join on {}: {}", target.sourceIP, ec.message());
    else
      cards.emplace_back(address);
  }
  spdlog::info("UnlockCast started on port '{}'.", m_Port);

  std::vector<uint8_t> buffer(MAX_PACKET);
  while(m_IsRunning) {
    udp::endpoint sender;
    auto size = socket.receive_from(boost::asio::buffer(buffer), sender, 0, ec);
    if(ec) {
      std::this_thread::sleep_for(std::chrono::milliseconds(20));
      continue;
    }
    for(const auto &reply : Handle({buffer.begin(), buffer.begin() + static_cast<std::ptrdiff_t>(size)})) {
      for(const auto &card : cards) {
        socket.set_option(boost::asio::ip::multicast::outbound_interface(card), ec);
        if(!ec)
          socket.send_to(boost::asio::buffer(reply), udp::endpoint(group, m_Port), 0, ec);
      }
    }
  }
  spdlog::info("UnlockCast stopped.");
}

std::vector<std::vector<uint8_t>> UnlockCast::Handle(const std::vector<uint8_t> &packet) {
  constexpr size_t magicSize = sizeof(MAGIC);
  if(packet.size() <= HEAD_SIZE || !std::equal(MAGIC, MAGIC + magicSize, packet.begin()) || packet[magicSize] != 'Q')
    return {};
  auto device = std::ranges::find_if(m_Devices, [&](const PairedDevice &candidate) {
    auto tag = DeviceTag(candidate.id);
    return std::equal(tag.begin(), tag.end(), packet.begin() + magicSize + 1);
  });
  if(device == m_Devices.end())
    return {};
  auto opened = Open(packet, device->encryptionKey);
  if(!opened.has_value())
    return {};

  std::vector<uint8_t> head(packet.begin(), packet.begin() + HEAD_SIZE);
  head[magicSize] = 'R';
  try {
    auto json = nlohmann::json::parse(opened.value());
    std::string op = json.at("op");
    if(op == "hello") {
      nlohmann::json challenge = {{"op", "challenge"},
                                  {"protoVersion", AppInfo::GetUnlockProtocolVersion()},
                                  {"user", m_User},
                                  {"program", m_Program},
                                  {"token", m_Token}};
      return {Seal(head, device->encryptionKey, challenge.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace))};
    }

    // From here on, only the phone that read the challenge of this very attempt is listened to.
    if(m_Token.empty() || json.at("token") != m_Token)
      return {};
    if(op == "wait") {
      if(!m_Answered)
        m_Callbacks.onWaiting();
      return {};
    }
    if(op == "answer") {
      std::string error = json.at("error");
      std::string passwordKey = json.at("passwordKey");
      if(!m_Answered) {
        m_Answered = true;
        m_Callbacks.onAnswer(*device, error, passwordKey);
      }
      return std::vector(DONE_COPIES, Seal(head, device->encryptionKey, R"({"op":"done"})"));
    }
  } catch(const nlohmann::json::exception &) {
    spdlog::warn("UnlockCast: malformed message ignored.");
  }
  return {};
}
