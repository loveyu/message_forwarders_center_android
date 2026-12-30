#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return 0;
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000L);
}

static char **copy_string_array(JNIEnv *env, jobjectArray array, jsize *out_len) {
    if (array == NULL) {
        if (out_len != NULL) *out_len = 0;
        char **res = (char **)calloc(1, sizeof(char *));
        return res;
    }
    jsize len = (*env)->GetArrayLength(env, array);
    if (out_len != NULL) *out_len = len;
    char **res = (char **)calloc((size_t)len + 1, sizeof(char *));
    if (res == NULL) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring jstr = (jstring)(*env)->GetObjectArrayElement(env, array, i);
        if (jstr == NULL) {
            res[i] = strdup("");
        } else {
            const char *utf = (*env)->GetStringUTFChars(env, jstr, NULL);
            res[i] = utf != NULL ? strdup(utf) : strdup("");
            if (utf != NULL) (*env)->ReleaseStringUTFChars(env, jstr, utf);
            (*env)->DeleteLocalRef(env, jstr);
        }
        if (res[i] == NULL) {
            for (jsize j = 0; j < i; j++) free(res[j]);
            free(res);
            return NULL;
        }
    }
    res[len] = NULL;
    return res;
}

static void free_string_array(char **arr) {
    if (arr == NULL) return;
    for (size_t i = 0; arr[i] != NULL; i++) {
        free(arr[i]);
    }
    free(arr);
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeCreateSubprocess(
    JNIEnv *env,
    jclass clazz,
    jstring jcmd,
    jobjectArray jargs,
    jobjectArray jenvp,
    jstring jcwd,
    jint rows,
    jint cols,
    jintArray jpidOut
) {
    (void)clazz;
    if (jcmd == NULL || jpidOut == NULL || (*env)->GetArrayLength(env, jpidOut) < 1) {
        return -EINVAL;
    }

    const char *cmd_utf = (*env)->GetStringUTFChars(env, jcmd, NULL);
    if (cmd_utf == NULL) return -ENOMEM;
    char *cmd = strdup(cmd_utf);
    (*env)->ReleaseStringUTFChars(env, jcmd, cmd_utf);
    if (cmd == NULL) return -ENOMEM;

    char *cwd = NULL;
    if (jcwd != NULL) {
        const char *cwd_utf = (*env)->GetStringUTFChars(env, jcwd, NULL);
        if (cwd_utf != NULL) {
            cwd = strdup(cwd_utf);
            (*env)->ReleaseStringUTFChars(env, jcwd, cwd_utf);
        }
    }

    char **argv = copy_string_array(env, jargs, NULL);
    char **envp = copy_string_array(env, jenvp, NULL);
    if (argv == NULL || envp == NULL) {
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -ENOMEM;
    }

    int ptm = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (ptm < 0) {
        int err = errno;
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -err;
    }

    char slave_name[128];
    if (grantpt(ptm) != 0 || unlockpt(ptm) != 0 || ptsname_r(ptm, slave_name, sizeof(slave_name)) != 0) {
        int err = errno;
        close(ptm);
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -err;
    }

    // 启用 UTF-8 IUTF8 标志，保证中文退格编辑正常
    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tcsetattr(ptm, TCSANOW, &tios);
    }

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    ioctl(ptm, TIOCSWINSZ, &ws);

    long max_fd = sysconf(_SC_OPEN_MAX);
    if (max_fd < 0 || max_fd > 4096) max_fd = 4096;

    pid_t pid = fork();
    if (pid < 0) {
        int err = errno;
        close(ptm);
        free(cmd);
        free(cwd);
        free_string_array(argv);
        free_string_array(envp);
        return -err;
    }

    if (pid == 0) {
        // 子进程：仅执行 async-signal-safe 操作
        sigset_t empty_mask;
        sigemptyset(&empty_mask);
        sigprocmask(SIG_SETMASK, &empty_mask, NULL);

        signal(SIGHUP, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);
        signal(SIGPIPE, SIG_DFL);
        signal(SIGALRM, SIG_DFL);
        signal(SIGTERM, SIG_DFL);
        signal(SIGCHLD, SIG_DFL);
        signal(SIGTSTP, SIG_DFL);
        signal(SIGTTIN, SIG_DFL);
        signal(SIGTTOU, SIG_DFL);

        close(ptm);
        setsid();

        int pts = open(slave_name, O_RDWR);
        if (pts < 0) {
            _exit(126);
        }
        ioctl(pts, TIOCSCTTY, 0);
        ioctl(pts, TIOCSWINSZ, &ws);

        dup2(pts, STDIN_FILENO);
        dup2(pts, STDOUT_FILENO);
        dup2(pts, STDERR_FILENO);

        for (int fd = 3; fd < (int)max_fd; fd++) {
            close(fd);
        }

        if (cwd != NULL && cwd[0] != '\0') {
            if (chdir(cwd) != 0) {
                // 目录不存在时继续在默认目录启动，不直接崩溃
            }
        }

        execve(cmd, argv, envp);
        _exit(127);
    }

    // 启用非阻塞模式，使 masterFd 写满时由 poll(POLLOUT, timeout) 有限等待而非无限阻塞持有 fdLock
    int ptm_flags = fcntl(ptm, F_GETFL, 0);
    if (ptm_flags >= 0) {
        fcntl(ptm, F_SETFL, ptm_flags | O_NONBLOCK);
    }

    // 父进程清理拷贝的内存
    free(cmd);
    free(cwd);
    free_string_array(argv);
    free_string_array(envp);

    jint jpid = (jint)pid;
    (*env)->SetIntArrayRegion(env, jpidOut, 0, 1, &jpid);
    return (jint)ptm;
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeSetPtyWindowSize(
    JNIEnv *env,
    jclass clazz,
    jint fd,
    jint rows,
    jint cols
) {
    (void)env;
    (void)clazz;
    if (fd < 0) return -EBADF;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);
    return ioctl(fd, TIOCSWINSZ, &ws) == 0 ? 0 : -errno;
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeWaitFor(
    JNIEnv *env,
    jclass clazz,
    jint pid
) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return -1;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t)pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeKillProcessGroup(
    JNIEnv *env,
    jclass clazz,
    jint pid,
    jint signalNum
) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return -EINVAL;
    int res = kill((pid_t)(-pid), signalNum);
    if (res != 0 && errno == ESRCH) {
        res = kill((pid_t)pid, signalNum);
    }
    return res == 0 ? 0 : -errno;
}

static jint read_fd_into_jbytearray(
    JNIEnv *env,
    jint fd,
    jbyteArray buffer,
    jint maxLen
) {
    jsize bufLen = (*env)->GetArrayLength(env, buffer);
    if (maxLen > bufLen) maxLen = bufLen;
    if (maxLen <= 0) return -EINVAL;

    uint8_t stackBuf[4096];
    uint8_t *dst = stackBuf;
    size_t toRead = (size_t)maxLen;
    int heapAllocated = 0;
    if (toRead > sizeof(stackBuf)) {
        dst = (uint8_t *)malloc(toRead);
        if (dst == NULL) return -ENOMEM;
        heapAllocated = 1;
    }

    ssize_t n;
    do {
        n = read(fd, dst, toRead);
    } while (n < 0 && errno == EINTR);

    int ret;
    if (n > 0) {
        (*env)->SetByteArrayRegion(env, buffer, 0, (jsize)n, (const jbyte *)dst);
        ret = (int)n;
    } else if (n == 0) {
        ret = 0;
    } else {
        ret = -errno;
    }

    if (heapAllocated) free(dst);
    return ret;
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeCreateWakePipe(
    JNIEnv *env,
    jclass clazz,
    jintArray jfdsOut
) {
    (void)clazz;
    if (jfdsOut == NULL || (*env)->GetArrayLength(env, jfdsOut) < 2) {
        return -EINVAL;
    }
    int fds[2] = {-1, -1};
    if (pipe2(fds, O_NONBLOCK | O_CLOEXEC) != 0) {
        return -errno;
    }
    jint out[2] = {(jint)fds[0], (jint)fds[1]};
    (*env)->SetIntArrayRegion(env, jfdsOut, 0, 2, out);
    return 0;
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeWakePipe(
    JNIEnv *env,
    jclass clazz,
    jint writeFd
) {
    (void)env;
    (void)clazz;
    if (writeFd < 0) return -EBADF;
    uint8_t b = 1;
    ssize_t n;
    do {
        n = write(writeFd, &b, 1);
    } while (n < 0 && errno == EINTR);
    if (n == 1) return 0;
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return 0;
    return n < 0 ? -errno : -EIO;
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeRead(
    JNIEnv *env,
    jclass clazz,
    jint fd,
    jbyteArray buffer,
    jint maxLen
) {
    (void)clazz;
    if (fd < 0 || buffer == NULL || maxLen <= 0) return -EINVAL;
    return read_fd_into_jbytearray(env, fd, buffer, maxLen);
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeReadWithWake(
    JNIEnv *env,
    jclass clazz,
    jint masterFd,
    jint wakeFd,
    jbyteArray buffer,
    jint maxLen
) {
    (void)clazz;
    if (masterFd < 0 || buffer == NULL || maxLen <= 0) return -EINVAL;

    for (;;) {
        if (wakeFd >= 0) {
            struct pollfd pfds[2];
            pfds[0].fd = masterFd;
            pfds[0].events = POLLIN;
            pfds[1].fd = wakeFd;
            pfds[1].events = POLLIN;

            for (;;) {
                pfds[0].revents = 0;
                pfds[1].revents = 0;
                int pr = poll(pfds, 2, -1);
                if (pr < 0) {
                    if (errno == EINTR) continue;
                    return -errno;
                }
                if (pfds[1].revents & (POLLIN | POLLHUP | POLLERR | POLLNVAL)) {
                    uint8_t drain[32];
                    while (read(wakeFd, drain, sizeof(drain)) > 0) {}
                    return 0;
                }
                if (pfds[0].revents & POLLNVAL) {
                    return -EBADF;
                }
                if (pfds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
                    break;
                }
            }
        }

        jint n = read_fd_into_jbytearray(env, masterFd, buffer, maxLen);
        if (wakeFd >= 0 && (n == -EAGAIN || n == -EWOULDBLOCK)) {
            continue;
        }
        return n;
    }
}

JNIEXPORT jint JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeWrite(
    JNIEnv *env,
    jclass clazz,
    jint fd,
    jbyteArray data,
    jint offset,
    jint length
) {
    (void)clazz;
    if (fd < 0 || data == NULL || offset < 0 || length < 0) return -EINVAL;
    if (length == 0) return 0;
    jsize arrLen = (*env)->GetArrayLength(env, data);
    if (offset > arrLen || length > arrLen - offset) return -EINVAL;

    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (bytes == NULL) return -ENOMEM;

    const uint8_t *ptr = (const uint8_t *)(bytes + offset);
    size_t remaining = (size_t)length;
    size_t written = 0;
    int err = 0;
    const int64_t deadline_ms = monotonic_ms() + 3000LL;

    while (remaining > 0) {
        ssize_t n = write(fd, ptr + written, remaining);
        if (n > 0) {
            written += (size_t)n;
            remaining -= (size_t)n;
            continue;
        }
        if (n < 0 && errno == EINTR) {
            continue;
        }
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            int64_t wait_ms = deadline_ms - monotonic_ms();
            if (wait_ms <= 0) {
                err = EAGAIN;
                break;
            }
            struct pollfd pfd;
            pfd.fd = fd;
            pfd.events = POLLOUT;
            pfd.revents = 0;
            int pr = poll(&pfd, 1, (int)wait_ms);
            if (pr == 0) {
                err = EAGAIN;
                break;
            }
            if (pr < 0) {
                if (errno == EINTR) continue;
                err = errno;
                break;
            }
            if (pfd.revents & POLLNVAL) {
                err = EBADF;
                break;
            }
            if (pfd.revents & (POLLERR | POLLHUP)) {
                err = EIO;
                break;
            }
            continue;
        }
        err = n < 0 ? errno : EIO;
        break;
    }

    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
    return err == 0 ? (jint)written : -err;
}

JNIEXPORT void JNICALL
Java_info_loveyu_mfca_shell_PtyNative_nativeClose(
    JNIEnv *env,
    jclass clazz,
    jint fd
) {
    (void)env;
    (void)clazz;
    if (fd >= 0) {
        close(fd);
    }
}
