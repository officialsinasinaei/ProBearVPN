#pragma once

#include <string>

namespace qobear {

#ifdef _WIN32
// Ensures the executable directory is in the DLL search path and checks if wintun.dll is loadable.
bool ensure_wintun_available();

// Runs the daemon as a Windows Service ("QobearVpnDaemon").
// Returns 0 on clean service stop, or -1 if not started by the Service Control Manager.
int run_windows_service(const std::string& ipc_endpoint);

// Optional CLI helpers for service registration.
int install_windows_service();
int uninstall_windows_service();
#endif

}  // namespace qobear
