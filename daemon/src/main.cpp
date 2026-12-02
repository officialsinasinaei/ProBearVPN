#include "ipc_server.hpp"
#include "log_ring.hpp"
#include "ovpn_engine.hpp"
#include "win_service.hpp"

#include <atomic>
#include <chrono>
#include <csignal>
#include <exception>
#include <iostream>
#include <sstream>
#include <string>
#include <thread>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <winsock2.h>
#include <windows.h>
#endif

namespace {

std::atomic<bool> g_quit{false};

void signal_handler(int) {
    g_quit.store(true);
}

void on_terminate() {
    std::string msg = "std::terminate called";
    if (auto ep = std::current_exception()) {
        try {
            std::rethrow_exception(ep);
        } catch (const std::exception& e) {
            msg += std::string(": ") + e.what();
        } catch (...) {
            msg += ": unknown exception";
        }
    }
    qobear::LogRing::instance().append("Fatal", msg, "ERROR");
    std::_Exit(1);
}

#ifdef _WIN32
LONG WINAPI unhandled_seh_filter(EXCEPTION_POINTERS* info) {
    std::ostringstream ss;
    if (info && info->ExceptionRecord) {
        const auto* er = info->ExceptionRecord;
        void* addr = er->ExceptionAddress;
        HMODULE mod = nullptr;
        char mod_path[MAX_PATH]{};
        uintptr_t offset = 0;
        if (GetModuleHandleExW(
                GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                reinterpret_cast<LPCWSTR>(addr), &mod) && mod) {
            GetModuleFileNameA(mod, mod_path, MAX_PATH);
            offset = reinterpret_cast<uintptr_t>(addr) - reinterpret_cast<uintptr_t>(mod);
        }
        ss << "Unhandled SEH exception code=0x" << std::hex << er->ExceptionCode
           << " addr=0x" << reinterpret_cast<uintptr_t>(addr)
           << " mod=" << (mod_path[0] ? mod_path : "unknown")
           << "+0x" << offset;
        if (er->ExceptionCode == EXCEPTION_ACCESS_VIOLATION && er->NumberParameters >= 2) {
            ss << " op=" << er->ExceptionInformation[0]
               << " target=0x" << er->ExceptionInformation[1];
        }
    } else {
        ss << "Unhandled SEH exception (no record)";
    }
    qobear::LogRing::instance().append("Fatal", ss.str(), "ERROR");
    return EXCEPTION_EXECUTE_HANDLER;
}
#endif

#ifdef _WIN32
BOOL WINAPI console_ctrl_handler(DWORD ctrl_type) {
    if (ctrl_type == CTRL_C_EVENT || ctrl_type == CTRL_CLOSE_EVENT || ctrl_type == CTRL_BREAK_EVENT) {
        g_quit.store(true);
        return TRUE;
    }
    return FALSE;
}
#endif

int run_console(const std::string& endpoint) {
    qobear::LogRing::instance().set_console_echo(true);
#ifdef _WIN32
    SetConsoleCtrlHandler(console_ctrl_handler, TRUE);
    qobear::ensure_wintun_available();
#endif
    std::signal(SIGINT, signal_handler);
    std::signal(SIGTERM, signal_handler);

    qobear::OvpnEngine engine;
    qobear::IpcServer ipc(engine, endpoint);
    if (!ipc.start()) {
        std::cerr << "Failed to start IPC server on " << endpoint << '\n';
        return 1;
    }

    std::cout << "qobear-daemon listening on " << endpoint << " (Ctrl+C to stop)\n";
    std::cout.flush();

    while (!g_quit.load()) {
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
    }

    ipc.stop();
    engine.disconnect();
    return 0;
}

void print_usage() {
    std::cout << "Usage: qobear-daemon [options]\n"
              << "  --console          Run in foreground console mode\n"
              << "  --endpoint <path>  Override IPC pipe/socket path\n"
              << "  --smoke-test       Verify native runtime & wintun.dll and exit\n"
#ifdef _WIN32
              << "  --service          Run as Windows Service (default when launched by SCM)\n"
              << "  --install          Install and start QobearVpnDaemon Windows Service\n"
              << "  --uninstall        Stop and uninstall QobearVpnDaemon Windows Service\n"
#endif
              << "  --help             Show this help\n";
}

int run_smoke_test() {
#ifdef _WIN32
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX);
    wchar_t exe_path[MAX_PATH]{};
    DWORD len = GetModuleFileNameW(nullptr, exe_path, MAX_PATH);
    std::wstring dll_path = L"wintun.dll";
    if (len > 0 && len < MAX_PATH) {
        std::wstring dir(exe_path, len);
        auto pos = dir.find_last_of(L"\\/");
        if (pos != std::wstring::npos) {
            dll_path = dir.substr(0, pos + 1) + L"wintun.dll";
        }
    }
    HMODULE wintun = LoadLibraryW(dll_path.c_str());
    if (!wintun) {
        std::cerr << "{\"status\":\"error\",\"platform\":\"windows\",\"wintun_loaded\":false,\"error\":\"Failed to load wintun.dll\"}\n";
        return 1;
    }
    FreeLibrary(wintun);
    qobear::OvpnEngine engine;
    (void)engine;
    std::cout << "{\"status\":\"ok\",\"platform\":\"windows\",\"wintun_loaded\":true}\n";
    return 0;
#elif defined(__APPLE__)
    qobear::OvpnEngine engine;
    (void)engine;
    std::cout << "{\"status\":\"ok\",\"platform\":\"macos\"}\n";
    return 0;
#else
    qobear::OvpnEngine engine;
    (void)engine;
    std::cout << "{\"status\":\"ok\",\"platform\":\"linux\"}\n";
    return 0;
#endif
}

}  // namespace

int main(int argc, char** argv) {
    std::set_terminate(on_terminate);
    qobear::LogRing::instance().enable_file_logging();
#ifdef _WIN32
    SetUnhandledExceptionFilter(unhandled_seh_filter);
    WSADATA wsa{};
    WSAStartup(MAKEWORD(2, 2), &wsa);
#endif

    bool console_mode = false;
    bool install_mode = false;
    bool uninstall_mode = false;
    bool service_mode = false;
    bool smoke_test = false;
    std::string endpoint = qobear::IpcServer::kDefaultEndpoint;

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg == "--console") {
            console_mode = true;
        } else if (arg == "--smoke-test") {
            smoke_test = true;
        } else if (arg == "--service") {
            service_mode = true;
        } else if (arg == "--install") {
            install_mode = true;
        } else if (arg == "--uninstall") {
            uninstall_mode = true;
        } else if (arg == "--endpoint" && i + 1 < argc) {
            endpoint = argv[++i];
        } else if (arg == "--help" || arg == "-h") {
            print_usage();
            return 0;
        }
    }

    int rc = 0;
    if (smoke_test) {
        rc = run_smoke_test();
#ifdef _WIN32
        WSACleanup();
#endif
        return rc;
    }

#ifdef _WIN32
    if (install_mode) {
        rc = qobear::install_windows_service();
    } else if (uninstall_mode) {
        rc = qobear::uninstall_windows_service();
    } else if (console_mode) {
        rc = run_console(endpoint);
    } else {
        rc = qobear::run_windows_service(endpoint);
        if (rc == -1 && !service_mode) {
            std::cerr << "Not running under Windows Service Control Manager; use --console for foreground mode.\n";
            print_usage();
            rc = 2;
        }
    }
    WSACleanup();
#else
    (void)install_mode;
    (void)uninstall_mode;
    (void)service_mode;
    (void)console_mode;
    rc = run_console(endpoint);
#endif
    return rc;
}
