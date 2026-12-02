cmake_minimum_required(VERSION 3.20)
project(qobear_daemon LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(DEPS "${CMAKE_CURRENT_LIST_DIR}/../third_party/openvpn3")
if(NOT EXISTS "${DEPS}/source-lock.json")
    message(FATAL_ERROR "Missing third_party/openvpn3/source-lock.json")
endif()

file(READ "${DEPS}/source-lock.json" SOURCE_LOCK)
string(JSON CORE_COMMIT GET "${SOURCE_LOCK}" coreCommit)
set(CORE "${DEPS}/openvpn3-${CORE_COMMIT}" CACHE PATH "Pinned OpenVPN 3 core directory")

if(NOT EXISTS "${CORE}/client/ovpncli.cpp")
    message(FATAL_ERROR "OpenVPN 3 sources missing. Run: python scripts/fetch_openvpn_deps.py")
endif()
if(NOT EXISTS "${DEPS}/asio-asio-1-30-2/asio/include/asio.hpp")
    message(FATAL_ERROR "Asio 1.30.2 missing. Run: python scripts/fetch_openvpn_deps.py")
endif()

set(ENABLE_TESTING OFF CACHE BOOL "" FORCE)
set(ENABLE_PROGRAMS OFF CACHE BOOL "" FORCE)
set(GEN_FILES OFF CACHE BOOL "" FORCE)
set(MBEDTLS_FATAL_WARNINGS OFF CACHE BOOL "" FORCE)
add_subdirectory("${DEPS}/mbedtls-mbedtls-3.6.7" mbedtls EXCLUDE_FROM_ALL)

set(FMT_TEST OFF CACHE BOOL "" FORCE)
set(FMT_DOC OFF CACHE BOOL "" FORCE)
add_subdirectory("${DEPS}/fmt-11.1.4" fmt EXCLUDE_FROM_ALL)

set(OVPN_SOURCES
    "${CORE}/client/ovpncli.cpp"
    "${CORE}/openvpn/crypto/data_epoch.cpp"
    "${DEPS}/lz4-1.10.0/lib/lz4.c"
)

add_library(qobear_daemon_core STATIC
    src/geo_bypass.cpp
    src/split_relay.cpp
    src/ovpn_engine.cpp
    src/ipc_server.cpp
    src/win_service.cpp
    src/wintun_client.cpp
    ${OVPN_SOURCES}
)

target_include_directories(qobear_daemon_core PUBLIC
    "${CMAKE_CURRENT_LIST_DIR}/src"
    "${CORE}"
    "${DEPS}/asio-asio-1-30-2/asio/include"
    "${DEPS}/lz4-1.10.0/lib"
)

target_compile_definitions(qobear_daemon_core PUBLIC
    USE_ASIO
    ASIO_STANDALONE
    USE_MBEDTLS
    HAVE_LZ4
    OPENVPN_CORE_API_VISIBILITY_HIDDEN
)

if(WIN32)
    target_include_directories(qobear_daemon_core PUBLIC "${CMAKE_CURRENT_LIST_DIR}/win_deps")
    target_compile_definitions(qobear_daemon_core PUBLIC
        _WIN32_WINNT=0x0A00
        WIN32_LEAN_AND_MEAN
        NOMINMAX
        _CRT_SECURE_NO_WARNINGS
        TAP_WIN_COMPONENT_ID=tap0901
        ASIO_DISABLE_LOCAL_SOCKETS
        OPENVPN_EXTERNAL_TUN_FACTORY
    )
    if(MSVC)
        target_compile_options(qobear_daemon_core PRIVATE /bigobj)
    else()
        target_compile_options(qobear_daemon_core PRIVATE -Wa,-mbig-obj)
        if(MINGW)
            target_link_options(qobear_daemon_core PUBLIC -static -static-libgcc -static-libstdc++)
        endif()
    endif()
    target_link_libraries(qobear_daemon_core PUBLIC
        mbedtls mbedx509 mbedcrypto fmt::fmt
        ws2_32 wsock32 iphlpapi fwpuclnt wininet setupapi rpcrt4 wtsapi32 advapi32 ole32 shell32 bcrypt
    )
elseif(APPLE)
    find_library(CORE_FOUNDATION CoreFoundation REQUIRED)
    find_library(IOKIT IOKit REQUIRED)
    find_library(CORE_SERVICES CoreServices REQUIRED)
    find_library(SYSTEM_CONFIGURATION SystemConfiguration REQUIRED)
    find_package(Threads REQUIRED)
    target_link_libraries(qobear_daemon_core PUBLIC
        mbedtls mbedx509 mbedcrypto fmt::fmt Threads::Threads
        ${CORE_FOUNDATION} ${IOKIT} ${CORE_SERVICES} ${SYSTEM_CONFIGURATION}
    )
else()
    find_package(Threads REQUIRED)
    target_link_libraries(qobear_daemon_core PUBLIC
        mbedtls mbedx509 mbedcrypto fmt::fmt Threads::Threads
    )
endif()

add_executable(qobear-daemon src/main.cpp)
target_link_libraries(qobear-daemon PRIVATE qobear_daemon_core)

enable_testing()
add_executable(qobear-daemon-tests tests/daemon_tests.cpp)
target_link_libraries(qobear-daemon-tests PRIVATE qobear_daemon_core)
add_test(NAME daemon_tests COMMAND qobear-daemon-tests WORKING_DIRECTORY "${CMAKE_CURRENT_LIST_DIR}/..")

if(WIN32)
    set(WINTUN_CANDIDATES
        "${CMAKE_CURRENT_LIST_DIR}/wintun/amd64/wintun.dll"
        "${CMAKE_CURRENT_LIST_DIR}/../third_party/wintun/bin/amd64/wintun.dll"
        "${CMAKE_CURRENT_LIST_DIR}/../third_party/wintun/wintun.dll"
    )
    foreach(WINTUN_DLL IN LISTS WINTUN_CANDIDATES)
        if(EXISTS "${WINTUN_DLL}")
            add_custom_command(TARGET qobear-daemon POST_BUILD
                COMMAND ${CMAKE_COMMAND} -E copy_if_different
                    "${WINTUN_DLL}" "$<TARGET_FILE_DIR:qobear-daemon>/wintun.dll"
                COMMENT "Copying wintun.dll next to qobear-daemon.exe"
            )
            break()
        endif()
    endforeach()
endif()
