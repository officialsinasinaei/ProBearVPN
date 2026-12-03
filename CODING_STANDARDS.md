# Coding Standards

## C++ Daemon Networking (`daemon/src/`)

- **POSIX socket teardown:** On Linux, `::close(fd)` does not wake a thread blocked in `::accept(fd)` or `::recv(fd)`. Every POSIX listening or worker socket must call `::shutdown(fd, SHUT_RDWR)` before `::close(fd)`, and every POSIX `accept_loop()` must bound blocking with `::poll(&pfd, 1, timeout_ms)` before `::accept()`.
