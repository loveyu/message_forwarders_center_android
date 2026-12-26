/*
 * VPN Bridge wrapper — launches hev-socks5-tunnel with a TUN fd
 * received via Unix domain socket (SCM_RIGHTS).
 *
 * After TUN fd transfer, the control socket is kept open for stats
 * queries: send byte 0x01 → receive 4 × uint64_t (tx_packets,
 * tx_bytes, rx_packets, rx_bytes) in return.
 *
 * Usage: vpnbridge --control-socket NAME --config PATH
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <unistd.h>
#include <stdint.h>
#include <poll.h>
#include <pthread.h>
#include <sys/socket.h>
#include <linux/un.h>
#include <errno.h>

#include "hev-main.h"

/* Only set by sigterm_handler (async-signal-safe). */
static volatile sig_atomic_t g_sigterm_received = 0;
/* Set by main() right after hev_socks5_tunnel_main() returns. */
static volatile sig_atomic_t g_tunnel_exited = 0;

static void
sigterm_handler (int signum)
{
    (void)signum;
    g_sigterm_received = 1;
}

/*
 * Write all bytes to fd, retrying on EINTR. Returns 0 on success, -1 on error.
 */
static int
write_all (int fd, const void *buf, size_t len)
{
    const unsigned char *p = (const unsigned char *)buf;
    size_t sent = 0;

    while (sent < len) {
        ssize_t n = write (fd, p + sent, len - sent);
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

/*
 * Connect to the Android LocalServerSocket, receive the TUN fd via
 * SCM_RIGHTS.  Returns the TUN fd on success, -1 on error.
 * *out_ctrl_fd receives the connected socket fd (caller must close it).
 */
static int
receive_tun_fd (const char *socket_name, int *out_ctrl_fd)
{
    int fd;
    struct sockaddr_un addr;
    struct msghdr msg;
    struct iovec iov;
    char buf[1] = {0};
    union {
        char buf[CMSG_SPACE (sizeof (int))];
        struct cmsghdr align;
    } cmsgbuf;
    memset (&cmsgbuf, 0, sizeof (cmsgbuf));

    size_t name_len = strlen (socket_name);
    if (name_len == 0 || name_len > sizeof (addr.sun_path) - 2) {
        fprintf (stderr, "invalid control socket name length: %zu\n", name_len);
        return -1;
    }

    fd = socket (AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        fprintf (stderr, "socket: %s\n", strerror (errno));
        return -1;
    }

    memset (&addr, 0, sizeof (addr));
    addr.sun_family = AF_UNIX;
    addr.sun_path[0] = '\0';
    memcpy (addr.sun_path + 1, socket_name, name_len);

    socklen_t addr_len
        = (socklen_t)(offsetof (struct sockaddr_un, sun_path) + 1 + name_len);
    if (connect (fd, (struct sockaddr *)&addr, addr_len) < 0) {
        fprintf (stderr, "connect: %s\n", strerror (errno));
        close (fd);
        return -1;
    }

    memset (&msg, 0, sizeof (msg));
    iov.iov_base = buf;
    iov.iov_len = 1;
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsgbuf.buf;
    msg.msg_controllen = sizeof (cmsgbuf.buf);

    ssize_t recv_len;
    do {
        recv_len = recvmsg (fd, &msg, 0);
    } while (recv_len < 0 && errno == EINTR);
    if (recv_len <= 0) {
        fprintf (stderr, "recvmsg: %s\n",
                 recv_len == 0 ? "peer closed connection" : strerror (errno));
        close (fd);
        return -1;
    }

    if (msg.msg_flags & MSG_CTRUNC) {
        fprintf (stderr, "recvmsg: control message truncated\n");
        for (struct cmsghdr *tc = CMSG_FIRSTHDR (&msg); tc != NULL;
             tc = CMSG_NXTHDR (&msg, tc)) {
            if (tc->cmsg_level == SOL_SOCKET && tc->cmsg_type == SCM_RIGHTS
                && tc->cmsg_len >= CMSG_LEN (sizeof (int))) {
                size_t count = (tc->cmsg_len - CMSG_LEN (0)) / sizeof (int);
                for (size_t i = 0; i < count; i++) {
                    int leaked_fd = -1;
                    memcpy (&leaked_fd, CMSG_DATA (tc) + i * sizeof (int), sizeof (int));
                    if (leaked_fd >= 0) close (leaked_fd);
                }
            }
        }
        close (fd);
        return -1;
    }

    struct cmsghdr *cmsg = CMSG_FIRSTHDR (&msg);
    if (!cmsg || cmsg->cmsg_level != SOL_SOCKET
        || cmsg->cmsg_type != SCM_RIGHTS
        || cmsg->cmsg_len < CMSG_LEN (sizeof (int))) {
        fprintf (stderr, "no valid fd received\n");
        close (fd);
        return -1;
    }

    int tun_fd = -1;
    memcpy (&tun_fd, CMSG_DATA (cmsg), sizeof (tun_fd));
    if (tun_fd < 0) {
        fprintf (stderr, "invalid tun fd: %d\n", tun_fd);
        close (fd);
        return -1;
    }

    /*
     * Return the connected socket fd for later stats queries.
     * Caller must close it when done.
     */
    *out_ctrl_fd = fd;
    return tun_fd;
}

/*
 * Thread function: monitors g_sigterm_received and serves control commands.
 * Runs in normal thread context so hev_socks5_tunnel_quit() is never called
 * inside the SIGTERM handler.
 *
 * Commands (single byte):
 *   0x01  STATS_QUERY  →  respond with 4 × uint64_t
 *                         [tx_packets, tx_bytes, rx_packets, rx_bytes]
 */
static void *
stats_thread (void *arg)
{
    int fd = (int)(intptr_t)arg;
    unsigned char cmd;
    struct pollfd pfd;
    int should_quit = 0;

    pfd.fd = fd;
    pfd.events = POLLIN;

    for (;;) {
        if (g_tunnel_exited)
            break;
        if (g_sigterm_received) {
            should_quit = 1;
            break;
        }

        pfd.revents = 0;
        int pr = poll (&pfd, 1, 100);
        if (pr < 0) {
            if (errno == EINTR)
                continue;
            break;
        }
        if (pr == 0)
            continue;
        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            /* Control socket closed by parent (stop() or crash): tear down tunnel. */
            should_quit = 1;
            break;
        }

        if (pfd.revents & POLLIN) {
            ssize_t n = read (fd, &cmd, 1);
            if (n <= 0) {
                if (n < 0 && errno == EINTR)
                    continue;
                should_quit = 1;
                break; /* connection closed or error */
            }

            if (cmd == 0x01) {
                size_t s_tx_p, s_tx_b, s_rx_p, s_rx_b;
                hev_socks5_tunnel_stats (&s_tx_p, &s_tx_b, &s_rx_p, &s_rx_b);
                uint64_t resp[4]
                    = { (uint64_t)s_tx_p, (uint64_t)s_tx_b,
                        (uint64_t)s_rx_p, (uint64_t)s_rx_b };
                if (write_all (fd, resp, sizeof (resp)) < 0) {
                    should_quit = 1;
                    break;
                }
            }
        }
    }

    if (should_quit && !g_tunnel_exited) {
        hev_socks5_tunnel_quit ();
    }

    return NULL;
}

int
main (int argc, char *argv[])
{
    const char *control_socket = NULL;
    const char *config_path = NULL;

    for (int i = 1; i < argc; i++) {
        if (strcmp (argv[i], "--control-socket") == 0 && i + 1 < argc) {
            control_socket = argv[++i];
        } else if (strcmp (argv[i], "--config") == 0 && i + 1 < argc) {
            config_path = argv[++i];
        }
    }

    if (!control_socket || !config_path) {
        fprintf (stderr, "Usage: %s --control-socket NAME --config PATH\n",
                 argv[0]);
        return 1;
    }

    int ctrl_fd;
    int tun_fd = receive_tun_fd (control_socket, &ctrl_fd);
    if (tun_fd < 0) {
        fprintf (stderr, "Failed to receive TUN fd\n");
        return 2;
    }

    signal (SIGTERM, sigterm_handler);
    signal (SIGPIPE, SIG_IGN);

    if (g_sigterm_received) {
        close (ctrl_fd);
        close (tun_fd);
        return 0;
    }

    /* Start stats/signal monitor thread – pass fd by value and join before closing ctrl_fd */
    pthread_t thr;
    int thr_started = (pthread_create (&thr, NULL, stats_thread, (void *)(intptr_t)ctrl_fd) == 0);

    int res = hev_socks5_tunnel_main (config_path, tun_fd);
    g_tunnel_exited = 1;

    /*
     * Tunnel is done. Shutdown ctrl_fd to wake stats_thread, join it,
     * then perform single-owner close(ctrl_fd) to avoid double-close UB.
     */
    shutdown (ctrl_fd, SHUT_RDWR);
    if (thr_started) {
        pthread_join (thr, NULL);
    }
    close (ctrl_fd);
    close (tun_fd);
    return res < 0 ? 3 : 0;
}
