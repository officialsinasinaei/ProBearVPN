#ifdef _WIN32

#include "win_service.hpp"
#include "ipc_server.hpp"
#include "log_ring.hpp"
#include "ovpn_engine.hpp"

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#include <atomic>
#include <filesystem>
#include <iostream>
#include <string>

namespace qobear {

namespace {

constexpr const wchar_t* kServiceName = L"QobearVpnDaemon";
constexpr const wchar_t* kServiceDisplayName = L"QobearVPN Daemon Service";

SERVICE_STATUS g_status{};
SERVICE_STATUS_HANDLE g_status_handle = nullptr;
HANDLE g_stop_event = nullptr;
std::string g_ipc_endpoint = IpcServer::kDefaultEndpoint;

void report_status(DWORD state, DWORD win32_exit = NO_ERROR, DWORD wait_hint = 0) {
    static DWORD check_point = 1;
    g_status.dwCurrentState = state;
    g_status.dwWin32ExitCode = win32_exit;
    g_status.dwWaitHint = wait_hint;
    g_status.dwControlsAccepted = (state == SERVICE_START_PENDING)
        ? 0
        : (SERVICE_ACCEPT_STOP | SERVICE_ACCEPT_SHUTDOWN);
    g_status.dwCheckPoint = (state == SERVICE_RUNNING || state == SERVICE_STOPPED) ? 0 : check_point++;
    if (g_status_handle) {
        SetServiceStatus(g_status_handle, &g_status);
    }
}

VOID WINAPI service_ctrl_handler(DWORD ctrl) {
    if (ctrl == SERVICE_CONTROL_STOP || ctrl == SERVICE_CONTROL_SHUTDOWN) {
        report_status(SERVICE_STOP_PENDING, NO_ERROR, 5000);
        if (g_stop_event) SetEvent(g_stop_event);
    }
}

VOID WINAPI service_main(DWORD, LPWSTR*) {
    g_status_handle = RegisterServiceCtrlHandlerW(kServiceName, service_ctrl_handler);
    if (!g_status_handle) return;

    g_status.dwServiceType = SERVICE_WIN32_OWN_PROCESS;
    g_status.dwServiceSpecificExitCode = 0;
    report_status(SERVICE_START_PENDING, NO_ERROR, 3000);

    g_stop_event = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!g_stop_event) {
        report_status(SERVICE_STOPPED, GetLastError());
        return;
    }

    ensure_wintun_available();

    OvpnEngine engine;
    IpcServer ipc(engine, g_ipc_endpoint);
    if (!ipc.start()) {
        LogRing::instance().append("Service", "IpcServer::start failed", "ERROR");
        CloseHandle(g_stop_event);
        g_stop_event = nullptr;
        report_status(SERVICE_STOPPED, ERROR_SERVICE_SPECIFIC_ERROR);
        return;
    }

    LogRing::instance().append("Service", "QobearVpnDaemon service running");
    report_status(SERVICE_RUNNING);
    WaitForSingleObject(g_stop_event, INFINITE);

    LogRing::instance().append("Service", "QobearVpnDaemon service stopping");
    ipc.stop();
    engine.disconnect();
    CloseHandle(g_stop_event);
    g_stop_event = nullptr;
    report_status(SERVICE_STOPPED);
}

std::wstring exe_path() {
    wchar_t buf[MAX_PATH]{};
    DWORD n = GetModuleFileNameW(nullptr, buf, MAX_PATH);
    return std::wstring(buf, n);
}

}  // namespace

bool ensure_wintun_available() {
    namespace fs = std::filesystem;
    fs::path p(exe_path());
    fs::path dir = p.parent_path();
    SetDllDirectoryW(dir.c_str());

    HMODULE mod = LoadLibraryW(L"wintun.dll");
    if (mod) {
        FreeLibrary(mod);
        LogRing::instance().append("Wintun", "Loaded wintun.dll from " + dir.string());
        return true;
    }
    LogRing::instance().append("Wintun", "wintun.dll not found next to binary or in PATH", "WARN");
    return false;
}

int run_windows_service(const std::string& ipc_endpoint) {
    g_ipc_endpoint = ipc_endpoint;
    SERVICE_TABLE_ENTRYW table[] = {
        {const_cast<LPWSTR>(kServiceName), service_main},
        {nullptr, nullptr}
    };
    if (!StartServiceCtrlDispatcherW(table)) {
        if (GetLastError() == ERROR_FAILED_SERVICE_CONTROLLER_CONNECT) {
            return -1;
        }
        return 1;
    }
    return 0;
}

int install_windows_service() {
    SC_HANDLE scm = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CREATE_SERVICE);
    if (!scm) {
        std::cerr << "OpenSCManagerW failed (run as Administrator): " << GetLastError() << '\n';
        return 1;
    }
    std::wstring path = L"\"" + exe_path() + L"\"";
    SC_HANDLE svc = CreateServiceW(
        scm,
        kServiceName,
        kServiceDisplayName,
        SERVICE_ALL_ACCESS,
        SERVICE_WIN32_OWN_PROCESS,
        SERVICE_AUTO_START,
        SERVICE_ERROR_NORMAL,
        path.c_str(),
        nullptr, nullptr, nullptr,
        nullptr,  // LocalSystem
        nullptr);
    if (!svc) {
        DWORD err = GetLastError();
        CloseServiceHandle(scm);
        if (err == ERROR_SERVICE_EXISTS) {
            std::cout << "Service QobearVpnDaemon already exists.\n";
            return 0;
        }
        std::cerr << "CreateServiceW failed: " << err << '\n';
        return 1;
    }
    SC_ACTION actions[3] = {
        {SC_ACTION_RESTART, 1000},
        {SC_ACTION_RESTART, 3000},
        {SC_ACTION_RESTART, 5000}
    };
    SERVICE_FAILURE_ACTIONSW sfa{};
    sfa.dwResetPeriod = 60;
    sfa.cActions = 3;
    sfa.lpsaActions = actions;
    ChangeServiceConfig2W(svc, SERVICE_CONFIG_FAILURE_ACTIONS, &sfa);

    StartServiceW(svc, 0, nullptr);
    CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    std::cout << "Installed and started QobearVpnDaemon service.\n";
    return 0;
}

int uninstall_windows_service() {
    SC_HANDLE scm = OpenSCManagerW(nullptr, nullptr, SC_MANAGER_CONNECT);
    if (!scm) {
        std::cerr << "OpenSCManagerW failed (run as Administrator): " << GetLastError() << '\n';
        return 1;
    }
    SC_HANDLE svc = OpenServiceW(scm, kServiceName, SERVICE_STOP | DELETE);
    if (!svc) {
        CloseServiceHandle(scm);
        std::cerr << "OpenServiceW failed: " << GetLastError() << '\n';
        return 1;
    }
    SERVICE_STATUS st{};
    ControlService(svc, SERVICE_CONTROL_STOP, &st);
    BOOL ok = DeleteService(svc);
    DWORD err = GetLastError();
    CloseServiceHandle(svc);
    CloseServiceHandle(scm);
    if (!ok) {
        std::cerr << "DeleteService failed: " << err << '\n';
        return 1;
    }
    std::cout << "Uninstalled QobearVpnDaemon service.\n";
    return 0;
}

}  // namespace qobear

#endif
