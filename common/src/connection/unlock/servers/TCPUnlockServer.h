#ifndef PCBU_DESKTOP_TCPUNLOCKSERVER_H
#define PCBU_DESKTOP_TCPUNLOCKSERVER_H

#include "UnlockCast.h"
#include "connection/unlock/BaseUnlockConnection.h"

class TCPUnlockServer : public BaseUnlockConnection {
public:
  TCPUnlockServer();

  bool IsServer() override;
  bool Start() override;
  void Stop() override;
  [[nodiscard]] bool HasClient() const override;

private:
  void AcceptThread();
  void ClientThread(SOCKET clientSocket);
  void OnCastAnswer(const PairedDevice &device, const std::string &error, const std::string &passwordKey);

  SOCKET m_ServerSocket;
  std::atomic<int> m_NumConnections{};

  std::unique_ptr<UnlockCast> m_Cast{};
  std::atomic<int64_t> m_CastLastSeen{};
};

#endif
