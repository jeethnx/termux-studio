#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <termios.h>
#include <unistd.h>

/*
 * Native Termux Studio embedded rish client (librish.so).
 *
 * Talks directly over 127.0.0.1 to ShizukuShellServer using V2 framed multiplexing:
 *   Handshake (LF-terminated lines):
 *     AUTH <token>
 *     V2
 *     STATUS                    (returns OK <summary> | ERR <msg> and closes)
 *   or:
 *     MODE <SHELL|EXEC>
 *     TTY <1|0> <rows> <cols>
 *     TERM <term>
 *     CWD <b64_cwd>
 *     [CMD <b64_cmd>]           (when MODE EXEC)
 *     GO
 *   Server replies: OK | ERR <msg>
 *   Followed by binary frames: [uint8_t type][uint32_t big-endian len][payload]
 *     C->S: 0x01 STDIN, 0x02 STDIN_EOF, 0x03 WINCH (uint16 rows, uint16 cols), 0x04 SIGNAL (uint8 sig)
 *     S->C: 0x10 STDOUT, 0x11 STDERR, 0x12 EXIT (int32 big-endian exit_code)
 */

#define FRAME_STDIN     0x01
#define FRAME_STDIN_EOF 0x02
#define FRAME_WINCH     0x03
#define FRAME_SIGNAL    0x04

#define FRAME_STDOUT    0x10
#define FRAME_STDERR    0x11
#define FRAME_EXIT      0x12

static struct termios g_orig_termios;
static int g_termios_raw = 0;
static int g_sig_pipe[2] = {-1, -1};
static int g_winch_pipe[2] = {-1, -1};

static void restore_termios(void) {
    if (g_termios_raw) {
        tcsetattr(STDIN_FILENO, TCSANOW, &g_orig_termios);
        g_termios_raw = 0;
    }
}

static void handle_sigwinch(int sig) {
    (void)sig;
    if (g_winch_pipe[1] >= 0) {
        uint8_t b = 1;
        ssize_t ignored = write(g_winch_pipe[1], &b, 1);
        (void)ignored;
    }
}

static void handle_forward_signal(int sig) {
    if (g_sig_pipe[1] >= 0) {
        uint8_t b = (uint8_t)(sig & 0xFF);
        ssize_t ignored = write(g_sig_pipe[1], &b, 1);
        (void)ignored;
    }
}

static int set_raw_mode(void) {
    if (!isatty(STDIN_FILENO)) return 0;
    if (tcgetattr(STDIN_FILENO, &g_orig_termios) != 0) return -1;
    struct termios raw = g_orig_termios;
    raw.c_iflag &= (tcflag_t)~(IGNBRK | BRKINT | PARMRK | ISTRIP | INLCR | IGNCR | ICRNL | IXON);
    raw.c_oflag &= (tcflag_t)~(OPOST);
    raw.c_lflag &= (tcflag_t)~(ECHO | ECHONL | ICANON | ISIG | IEXTEN);
    raw.c_cflag &= (tcflag_t)~(CSIZE | PARENB);
    raw.c_cflag |= CS8;
    raw.c_cc[VMIN] = 1;
    raw.c_cc[VTIME] = 0;
    if (tcsetattr(STDIN_FILENO, TCSANOW, &raw) != 0) return -1;
    g_termios_raw = 1;
    atexit(restore_termios);
    return 0;
}

static void query_winsize(uint16_t *rows, uint16_t *cols) {
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    if ((ioctl(STDIN_FILENO, TIOCGWINSZ, &ws) == 0 || ioctl(STDOUT_FILENO, TIOCGWINSZ, &ws) == 0)
        && ws.ws_row > 0 && ws.ws_col > 0) {
        *rows = ws.ws_row;
        *cols = ws.ws_col;
    } else {
        *rows = 24;
        *cols = 80;
    }
}

static int write_all(int fd, const uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        off += (size_t)n;
    }
    return 0;
}

static int read_exact(int fd, uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = read(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        off += (size_t)n;
    }
    return 0;
}

static int send_frame(int fd, uint8_t type, const uint8_t *payload, uint32_t len) {
    uint8_t hdr[5];
    hdr[0] = type;
    hdr[1] = (uint8_t)((len >> 24) & 0xFF);
    hdr[2] = (uint8_t)((len >> 16) & 0xFF);
    hdr[3] = (uint8_t)((len >> 8) & 0xFF);
    hdr[4] = (uint8_t)(len & 0xFF);
    if (write_all(fd, hdr, sizeof(hdr)) != 0) return -1;
    if (len > 0 && payload != NULL) {
        if (write_all(fd, payload, len) != 0) return -1;
    }
    return 0;
}

static int read_line(int fd, char *out, size_t max_len) {
    size_t pos = 0;
    while (pos + 1 < max_len) {
        char c = 0;
        ssize_t n = read(fd, &c, 1);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) break;
        if (c == '\n') break;
        if (c != '\r') out[pos++] = c;
    }
    out[pos] = '\0';
    return (int)pos;
}

static char *b64_encode(const uint8_t *data, size_t len) {
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t out_len = 4 * ((len + 2) / 3);
    char *out = (char *)malloc(out_len + 1);
    if (!out) return NULL;
    size_t i = 0, j = 0;
    while (i < len) {
        uint32_t a = i < len ? data[i++] : 0;
        uint32_t b = i < len ? data[i++] : 0;
        uint32_t c = i < len ? data[i++] : 0;
        uint32_t triple = (a << 16) | (b << 8) | c;
        out[j++] = tbl[(triple >> 18) & 0x3F];
        out[j++] = tbl[(triple >> 12) & 0x3F];
        out[j++] = tbl[(triple >> 6) & 0x3F];
        out[j++] = tbl[triple & 0x3F];
    }
    size_t mod = len % 3;
    if (mod == 1) {
        out[out_len - 1] = '=';
        out[out_len - 2] = '=';
    } else if (mod == 2) {
        out[out_len - 1] = '=';
    }
    out[out_len] = '\0';
    return out;
}

static int read_trimmed_file(const char *path, char *buf, size_t cap) {
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -1;
    ssize_t n = read(fd, buf, cap - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = '\0';
    while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r' || buf[n - 1] == ' ' || buf[n - 1] == '\t')) {
        buf[--n] = '\0';
    }
    return n > 0 ? 0 : -1;
}

static int locate_bridge_files(char *port_out, size_t port_cap, char *token_out, size_t token_cap) {
    const char *candidates[5];
    char prefix_tmp[512];
    int count = 0;

    const char *env_tmp = getenv("STUDIO_BRIDGE_TMP");
    if (env_tmp && env_tmp[0] != '\0') candidates[count++] = env_tmp;

    const char *prefix = getenv("PREFIX");
    if (prefix && prefix[0] != '\0') {
        snprintf(prefix_tmp, sizeof(prefix_tmp), "%s/tmp", prefix);
        candidates[count++] = prefix_tmp;
    }
    candidates[count++] = "/data/data/com.termux/files/usr/tmp";
    candidates[count++] = "/tmp";

    for (int i = 0; i < count; i++) {
        char ppath[640], tpath[640];
        snprintf(ppath, sizeof(ppath), "%s/.shizuku_port", candidates[i]);
        snprintf(tpath, sizeof(tpath), "%s/.studio_bridge_token", candidates[i]);
        if (read_trimmed_file(ppath, port_out, port_cap) == 0 &&
            read_trimmed_file(tpath, token_out, token_cap) == 0) {
            return 0;
        }
    }
    return -1;
}

static int connect_loopback(int port) {
    int sock = socket(AF_INET, SOCK_STREAM, 0);
    if (sock < 0) return -1;
    int one = 1;
    setsockopt(sock, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (connect(sock, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(sock);
        return -1;
    }
    return sock;
}

/* Single-quote an argument safely for /system/bin/sh -c */
static char *join_shell_args(int argc, char **argv, int start) {
    size_t cap = 256;
    for (int i = start; i < argc; i++) {
        cap += strlen(argv[i]) * 4 + 4;
    }
    char *out = (char *)malloc(cap);
    if (!out) return NULL;
    size_t pos = 0;
    for (int i = start; i < argc; i++) {
        if (i > start) out[pos++] = ' ';
        const char *s = argv[i];
        int needs_quote = (s[0] == '\0');
        for (const char *p = s; *p; p++) {
            char c = *p;
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
                  c == '_' || c == '-' || c == '.' || c == '/' || c == ':' || c == '=' || c == '@' || c == ',')) {
                needs_quote = 1;
                break;
            }
        }
        if (!needs_quote) {
            size_t sl = strlen(s);
            memcpy(out + pos, s, sl);
            pos += sl;
        } else {
            out[pos++] = '\'';
            for (const char *p = s; *p; p++) {
                if (*p == '\'') {
                    memcpy(out + pos, "'\\''", 4);
                    pos += 4;
                } else {
                    out[pos++] = *p;
                }
            }
            out[pos++] = '\'';
        }
    }
    out[pos] = '\0';
    return out;
}

static void print_usage(void) {
    fprintf(stderr,
        "Termux Studio Native rish (Shizuku + Wireless ADB PTY shell)\n"
        "Usage:\n"
        "  rish                  Open an interactive UID 2000/0 shell\n"
        "  rish -i               Force interactive shell\n"
        "  rish -t <cmd...>      Run command with PTY allocation (e.g. top, vi)\n"
        "  rish -c \"<cmd>\"       Execute a shell command string\n"
        "  rish <cmd> [args...]  Execute a privileged command directly\n"
        "  rish --status         Show active Shizuku / Wireless ADB backend status\n"
        "  rish --version        Print native rish version\n");
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    int force_tty = 0;
    int force_interactive = 0;
    int status_only = 0;
    int arg_idx = 1;
    char *cmd_str = NULL;

    while (arg_idx < argc) {
        const char *a = argv[arg_idx];
        if (strcmp(a, "--help") == 0 || strcmp(a, "-h") == 0) {
            print_usage();
            return 0;
        } else if (strcmp(a, "--version") == 0 || strcmp(a, "-V") == 0) {
            printf("Termux Studio native rish 2.0 (NDK PTY)\n");
            return 0;
        } else if (strcmp(a, "--status") == 0) {
            status_only = 1;
            arg_idx++;
            break;
        } else if (strcmp(a, "-i") == 0) {
            force_interactive = 1;
            arg_idx++;
        } else if (strcmp(a, "-t") == 0) {
            force_tty = 1;
            arg_idx++;
        } else if (strcmp(a, "-c") == 0) {
            if (arg_idx + 1 >= argc) {
                fprintf(stderr, "rish: -c requires a command argument\n");
                return 2;
            }
            if (arg_idx + 2 == argc) {
                cmd_str = strdup(argv[arg_idx + 1]);
            } else {
                cmd_str = join_shell_args(argc, argv, arg_idx + 1);
            }
            arg_idx = argc;
            break;
        } else if (strcmp(a, "--") == 0) {
            arg_idx++;
            break;
        } else {
            break;
        }
    }

    if (!status_only && cmd_str == NULL && arg_idx < argc) {
        if (arg_idx + 1 == argc) {
            cmd_str = strdup(argv[arg_idx]);
        } else {
            cmd_str = join_shell_args(argc, argv, arg_idx);
        }
    }

    char port_str[32], token[256];
    if (locate_bridge_files(port_str, sizeof(port_str), token, sizeof(token)) != 0) {
        fprintf(stderr, "rish: Termux Studio privilege bridge is not running. Open Termux Studio and retry.\n");
        free(cmd_str);
        return 1;
    }

    char *endptr = NULL;
    long port_val = strtol(port_str, &endptr, 10);
    if (endptr == port_str || *endptr != '\0' || port_val <= 0 || port_val > 65535) {
        fprintf(stderr, "rish: invalid bridge port '%s'\n", port_str);
        free(cmd_str);
        return 1;
    }
    int port = (int)port_val;

    int sock = connect_loopback(port);
    if (sock < 0) {
        fprintf(stderr, "rish: cannot connect to bridge on 127.0.0.1:%d (%s)\n", port, strerror(errno));
        free(cmd_str);
        return 1;
    }

    char line[4096];
    snprintf(line, sizeof(line), "AUTH %s\nV2\n", token);
    if (write_all(sock, (const uint8_t *)line, strlen(line)) != 0) {
        fprintf(stderr, "rish: handshake write failed\n");
        close(sock);
        free(cmd_str);
        return 1;
    }

    if (status_only) {
        const char *st = "STATUS\n";
        write_all(sock, (const uint8_t *)st, strlen(st));
        if (read_line(sock, line, sizeof(line)) <= 0) {
            fprintf(stderr, "rish: bridge closed connection\n");
            close(sock);
            return 1;
        }
        close(sock);
        if (strncmp(line, "OK ", 3) == 0) {
            printf("rish (native NDK): %s\n", line + 3);
            return 0;
        }
        fprintf(stderr, "rish: %s\n", strncmp(line, "ERR ", 4) == 0 ? line + 4 : line);
        return 1;
    }

    int is_exec = (cmd_str != NULL && !force_interactive);
    int stdin_tty = isatty(STDIN_FILENO);
    int use_tty = (!is_exec && stdin_tty) || (force_tty && stdin_tty);
    uint16_t rows = 24, cols = 80;
    query_winsize(&rows, &cols);

    const char *term = getenv("TERM");
    if (!term || term[0] == '\0') term = "xterm-256color";

    char cwd_buf[2048];
    if (getcwd(cwd_buf, sizeof(cwd_buf)) == NULL) {
        strcpy(cwd_buf, "/data/local/tmp");
    }
    char *cwd_b64 = b64_encode((const uint8_t *)cwd_buf, strlen(cwd_buf));
    char *cmd_b64 = is_exec ? b64_encode((const uint8_t *)cmd_str, strlen(cmd_str)) : NULL;

    snprintf(line, sizeof(line), "MODE %s\nTTY %d %u %u\nTERM %s\n",
             is_exec ? "EXEC" : "SHELL", use_tty ? 1 : 0, (unsigned)rows, (unsigned)cols, term);
    write_all(sock, (const uint8_t *)line, strlen(line));

    if (cwd_b64) {
        write_all(sock, (const uint8_t *)"CWD ", 4);
        write_all(sock, (const uint8_t *)cwd_b64, strlen(cwd_b64));
        write_all(sock, (const uint8_t *)"\n", 1);
        free(cwd_b64);
    }
    if (cmd_b64) {
        write_all(sock, (const uint8_t *)"CMD ", 4);
        write_all(sock, (const uint8_t *)cmd_b64, strlen(cmd_b64));
        write_all(sock, (const uint8_t *)"\n", 1);
        free(cmd_b64);
    }
    free(cmd_str);
    cmd_str = NULL;

    write_all(sock, (const uint8_t *)"GO\n", 3);

    if (read_line(sock, line, sizeof(line)) <= 0) {
        fprintf(stderr, "rish: bridge closed before start\n");
        close(sock);
        return 1;
    }
    if (strncmp(line, "OK", 2) != 0) {
        fprintf(stderr, "rish: %s\n", strncmp(line, "ERR ", 4) == 0 ? line + 4 : line);
        close(sock);
        return 1;
    }

    if (pipe(g_sig_pipe) == 0) {
        fcntl(g_sig_pipe[0], F_SETFL, O_NONBLOCK);
        fcntl(g_sig_pipe[1], F_SETFL, O_NONBLOCK);
    }
    if (pipe(g_winch_pipe) == 0) {
        fcntl(g_winch_pipe[0], F_SETFL, O_NONBLOCK);
        fcntl(g_winch_pipe[1], F_SETFL, O_NONBLOCK);
    }

    if (use_tty) {
        set_raw_mode();
        struct sigaction sa_w;
        memset(&sa_w, 0, sizeof(sa_w));
        sa_w.sa_handler = handle_sigwinch;
        sigaction(SIGWINCH, &sa_w, NULL);
    } else {
        struct sigaction sa_s;
        memset(&sa_s, 0, sizeof(sa_s));
        sa_s.sa_handler = handle_forward_signal;
        sigaction(SIGINT, &sa_s, NULL);
        sigaction(SIGTERM, &sa_s, NULL);
        sigaction(SIGHUP, &sa_s, NULL);
    }

    int stdin_open = 1;
    int exit_code = 0;
    int got_exit = 0;
    uint8_t io_buf[8192];

    while (!got_exit) {
        struct pollfd fds[4];
        int nfds = 0;
        int idx_sock = nfds;
        fds[nfds].fd = sock;
        fds[nfds].events = POLLIN;
        fds[nfds].revents = 0;
        nfds++;

        int idx_stdin = -1;
        if (stdin_open) {
            idx_stdin = nfds;
            fds[nfds].fd = STDIN_FILENO;
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            nfds++;
        }

        int idx_winch = -1;
        if (g_winch_pipe[0] >= 0) {
            idx_winch = nfds;
            fds[nfds].fd = g_winch_pipe[0];
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            nfds++;
        }

        int idx_sig = -1;
        if (g_sig_pipe[0] >= 0) {
            idx_sig = nfds;
            fds[nfds].fd = g_sig_pipe[0];
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            nfds++;
        }

        int pr = poll(fds, (nfds_t)nfds, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }

        /* 1. Terminal resize */
        if (idx_winch >= 0 && (fds[idx_winch].revents & POLLIN)) {
            uint8_t drain[32];
            while (read(g_winch_pipe[0], drain, sizeof(drain)) > 0) {}
            uint16_t nr = 24, nc = 80;
            query_winsize(&nr, &nc);
            uint8_t payload[4];
            payload[0] = (uint8_t)((nr >> 8) & 0xFF);
            payload[1] = (uint8_t)(nr & 0xFF);
            payload[2] = (uint8_t)((nc >> 8) & 0xFF);
            payload[3] = (uint8_t)(nc & 0xFF);
            send_frame(sock, FRAME_WINCH, payload, 4);
        }

        /* 2. Forwarded signals (non-raw EXEC mode) */
        if (idx_sig >= 0 && (fds[idx_sig].revents & POLLIN)) {
            uint8_t sig_byte = SIGINT;
            while (read(g_sig_pipe[0], &sig_byte, 1) == 1) {
                send_frame(sock, FRAME_SIGNAL, &sig_byte, 1);
            }
        }

        /* 3. Local stdin -> remote */
        if (idx_stdin >= 0 && (fds[idx_stdin].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = read(STDIN_FILENO, io_buf, sizeof(io_buf));
            if (n > 0) {
                if (send_frame(sock, FRAME_STDIN, io_buf, (uint32_t)n) != 0) break;
            } else if (n == 0 || (n < 0 && errno != EINTR && errno != EAGAIN)) {
                stdin_open = 0;
                send_frame(sock, FRAME_STDIN_EOF, NULL, 0);
            }
        }

        /* 4. Remote frames -> local stdout / stderr / exit */
        if (fds[idx_sock].revents & (POLLIN | POLLHUP | POLLERR)) {
            uint8_t hdr[5];
            if (read_exact(sock, hdr, sizeof(hdr)) != 0) {
                break;
            }
            uint8_t ftype = hdr[0];
            uint32_t flen = ((uint32_t)hdr[1] << 24) | ((uint32_t)hdr[2] << 16) |
                            ((uint32_t)hdr[3] << 8)  | (uint32_t)hdr[4];

            if (ftype == FRAME_EXIT) {
                if (flen == 4) {
                    uint8_t eb[4];
                    if (read_exact(sock, eb, 4) == 0) {
                        uint32_t u = ((uint32_t)eb[0] << 24) | ((uint32_t)eb[1] << 16) |
                                     ((uint32_t)eb[2] << 8)  | (uint32_t)eb[3];
                        exit_code = (int)(int32_t)u;
                    }
                } else if (flen > 0) {
                    uint32_t rem = flen;
                    while (rem > 0) {
                        uint32_t chunk = rem > sizeof(io_buf) ? (uint32_t)sizeof(io_buf) : rem;
                        if (read_exact(sock, io_buf, chunk) != 0) break;
                        rem -= chunk;
                    }
                }
                got_exit = 1;
                break;
            }

            int out_fd = (ftype == FRAME_STDERR) ? STDERR_FILENO : STDOUT_FILENO;
            uint32_t rem = flen;
            while (rem > 0) {
                uint32_t chunk = rem > sizeof(io_buf) ? (uint32_t)sizeof(io_buf) : rem;
                if (read_exact(sock, io_buf, chunk) != 0) {
                    got_exit = 1;
                    break;
                }
                if (ftype == FRAME_STDOUT || ftype == FRAME_STDERR) {
                    write_all(out_fd, io_buf, chunk);
                }
                rem -= chunk;
            }
        }
    }

    restore_termios();
    if (g_sig_pipe[0] >= 0) close(g_sig_pipe[0]);
    if (g_sig_pipe[1] >= 0) close(g_sig_pipe[1]);
    if (g_winch_pipe[0] >= 0) close(g_winch_pipe[0]);
    if (g_winch_pipe[1] >= 0) close(g_winch_pipe[1]);
    close(sock);
    return exit_code;
}
