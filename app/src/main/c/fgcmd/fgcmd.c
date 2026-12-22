#define _GNU_SOURCE

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <sys/un.h>
#include <unistd.h>

extern char **environ;

static int g_sig_pipe[2] = {-1, -1};

static void signal_handler(int signo) {
    if (g_sig_pipe[1] >= 0) {
        uint8_t b = (uint8_t)(signo & 0xFF);
        ssize_t ignored = write(g_sig_pipe[1], &b, 1);
        (void)ignored;
    }
}

typedef struct {
    char *buf;
    size_t len;
    size_t cap;
} StrBuf;

static int sb_reserve(StrBuf *sb, size_t extra) {
    if (sb->len + extra + 1 <= sb->cap) return 0;
    size_t next = sb->cap ? sb->cap * 2 : 1024;
    while (next < sb->len + extra + 1) next *= 2;
    char *p = (char *)realloc(sb->buf, next);
    if (!p) return -1;
    sb->buf = p;
    sb->cap = next;
    return 0;
}

static int sb_append_raw(StrBuf *sb, const char *s, size_t n) {
    if (sb_reserve(sb, n) != 0) return -1;
    memcpy(sb->buf + sb->len, s, n);
    sb->len += n;
    sb->buf[sb->len] = '\0';
    return 0;
}

static int sb_append_cstr(StrBuf *sb, const char *s) {
    return sb_append_raw(sb, s, strlen(s));
}

static int sb_append_json_str(StrBuf *sb, const char *s) {
    if (sb_append_raw(sb, "\"", 1) != 0) return -1;
    for (const unsigned char *p = (const unsigned char *)s; *p; p++) {
        unsigned char c = *p;
        switch (c) {
            case '"':  if (sb_append_raw(sb, "\\\"", 2) != 0) return -1; break;
            case '\\': if (sb_append_raw(sb, "\\\\", 2) != 0) return -1; break;
            case '\b': if (sb_append_raw(sb, "\\b", 2) != 0) return -1; break;
            case '\f': if (sb_append_raw(sb, "\\f", 2) != 0) return -1; break;
            case '\n': if (sb_append_raw(sb, "\\n", 2) != 0) return -1; break;
            case '\r': if (sb_append_raw(sb, "\\r", 2) != 0) return -1; break;
            case '\t': if (sb_append_raw(sb, "\\t", 2) != 0) return -1; break;
            default:
                if (c < 0x20) {
                    char esc[7];
                    snprintf(esc, sizeof(esc), "\\u%04x", c);
                    if (sb_append_raw(sb, esc, 6) != 0) return -1;
                } else {
                    if (sb_append_raw(sb, (const char *)p, 1) != 0) return -1;
                }
                break;
        }
    }
    return sb_append_raw(sb, "\"", 1);
}

static const char *base_name(const char *path) {
    if (!path) return "";
    const char *slash = strrchr(path, '/');
    return slash ? slash + 1 : path;
}

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = write(fd, p + sent, len - sent);
        if (n > 0) {
            sent += (size_t)n;
        } else if (n < 0 && errno == EINTR) {
            continue;
        } else {
            return -1;
        }
    }
    return 0;
}

/* 发送 4 字节大端长度头，同时通过 SCM_RIGHTS 透传 stdin/stdout/stderr 三个真实 fd */
static int send_header_with_fds(int sock_fd, uint32_t json_len) {
    uint32_t net_len = htonl(json_len);
    struct iovec iov = {
        .iov_base = &net_len,
        .iov_len = sizeof(net_len),
    };
    int fds[3] = {STDIN_FILENO, STDOUT_FILENO, STDERR_FILENO};
    union {
        char buf[CMSG_SPACE(sizeof(fds))];
        struct cmsghdr align;
    } cmsg_u;
    memset(&cmsg_u, 0, sizeof(cmsg_u));

    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_u.buf;
    msg.msg_controllen = sizeof(cmsg_u.buf);

    struct cmsghdr *cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(fds));
    memcpy(CMSG_DATA(cmsg), fds, sizeof(fds));

    ssize_t n;
    do {
        n = sendmsg(sock_fd, &msg, MSG_NOSIGNAL);
    } while (n < 0 && errno == EINTR);
    return (n == (ssize_t)sizeof(net_len)) ? 0 : -1;
}

int main(int argc, char **argv) {
    const char *sock_path = getenv("FG_CLI_SOCK");
    if (!sock_path || sock_path[0] == '\0') {
        fprintf(stderr, "fgcmd: FG_CLI_SOCK 未设置，CLI 插件服务未启动\n");
        return 127;
    }

    const char *cmd_name = base_name(argc > 0 ? argv[0] : "");
    int arg_start = 1;
    if ((strcmp(cmd_name, "libfgcmd.so") == 0 || strcmp(cmd_name, "fgcmd") == 0) && argc >= 2) {
        cmd_name = argv[1];
        arg_start = 2;
    }

    char cwd[PATH_MAX];
    if (!getcwd(cwd, sizeof(cwd))) {
        strcpy(cwd, "/");
    }

    StrBuf sb = {0};
    if (sb_append_cstr(&sb, "{\"cmd\":") != 0 ||
        sb_append_json_str(&sb, cmd_name) != 0 ||
        sb_append_cstr(&sb, ",\"cwd\":") != 0 ||
        sb_append_json_str(&sb, cwd) != 0 ||
        sb_append_cstr(&sb, ",\"args\":[") != 0) {
        fprintf(stderr, "fgcmd: 内存不足\n");
        free(sb.buf);
        return 1;
    }

    for (int i = arg_start; i < argc; i++) {
        if (i > arg_start && sb_append_raw(&sb, ",", 1) != 0) {
            free(sb.buf);
            return 1;
        }
        if (sb_append_json_str(&sb, argv[i]) != 0) {
            free(sb.buf);
            return 1;
        }
    }

    if (sb_append_cstr(&sb, "],\"env\":[") != 0) {
        free(sb.buf);
        return 1;
    }
    if (environ) {
        for (int i = 0; environ[i] != NULL; i++) {
            if (i > 0 && sb_append_raw(&sb, ",", 1) != 0) {
                free(sb.buf);
                return 1;
            }
            if (sb_append_json_str(&sb, environ[i]) != 0) {
                free(sb.buf);
                return 1;
            }
        }
    }
    if (sb_append_cstr(&sb, "]}") != 0) {
        free(sb.buf);
        return 1;
    }

    int sock_fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (sock_fd < 0) {
        fprintf(stderr, "fgcmd: 创建 socket 失败: %s\n", strerror(errno));
        free(sb.buf);
        return 126;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        fprintf(stderr, "fgcmd: FG_CLI_SOCK 路径过长\n");
        close(sock_fd);
        free(sb.buf);
        return 126;
    }
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    if (connect(sock_fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        fprintf(stderr, "fgcmd: 无法连接 FlowGate CLI 插件服务 (%s): %s\n", sock_path, strerror(errno));
        close(sock_fd);
        free(sb.buf);
        return 127;
    }

    if (send_header_with_fds(sock_fd, (uint32_t)sb.len) != 0 ||
        write_all(sock_fd, sb.buf, sb.len) != 0) {
        fprintf(stderr, "fgcmd: 发送命令请求失败: %s\n", strerror(errno));
        close(sock_fd);
        free(sb.buf);
        return 126;
    }
    free(sb.buf);

    // 注册信号转发管道，确保 Ctrl+C 与窗口缩放实时传递到主进程 Go 命令
    if (pipe2(g_sig_pipe, O_NONBLOCK | O_CLOEXEC) == 0) {
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_handler = signal_handler;
        sigemptyset(&sa.sa_mask);
        sigaction(SIGINT, &sa, NULL);
        sigaction(SIGTERM, &sa, NULL);
        sigaction(SIGHUP, &sa, NULL);
        sigaction(SIGWINCH, &sa, NULL);
    }

    uint8_t exit_buf[4];
    size_t exit_read = 0;

    while (exit_read < sizeof(exit_buf)) {
        struct pollfd pfds[2];
        pfds[0].fd = sock_fd;
        pfds[0].events = POLLIN;
        pfds[1].fd = g_sig_pipe[0];
        pfds[1].events = POLLIN;
        nfds_t nfds = (g_sig_pipe[0] >= 0) ? 2 : 1;

        int pr = poll(pfds, nfds, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (nfds == 2 && (pfds[1].revents & POLLIN)) {
            uint8_t sig_bytes[16];
            ssize_t sn = read(g_sig_pipe[0], sig_bytes, sizeof(sig_bytes));
            if (sn > 0) {
                (void)send(sock_fd, sig_bytes, (size_t)sn, MSG_NOSIGNAL);
            }
        }
        if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
            ssize_t rn = read(sock_fd, exit_buf + exit_read, sizeof(exit_buf) - exit_read);
            if (rn > 0) {
                exit_read += (size_t)rn;
            } else if (rn == 0) {
                break;
            } else if (errno != EINTR) {
                break;
            }
        }
    }

    close(sock_fd);
    if (g_sig_pipe[0] >= 0) close(g_sig_pipe[0]);
    if (g_sig_pipe[1] >= 0) close(g_sig_pipe[1]);

    if (exit_read == sizeof(exit_buf)) {
        uint32_t net_code = 0;
        memcpy(&net_code, exit_buf, sizeof(net_code));
        int32_t code = (int32_t)ntohl(net_code);
        return code & 0xFF;
    }
    return 1;
}
