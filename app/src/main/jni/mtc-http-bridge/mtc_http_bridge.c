/*
 * MTC Proxy — Ultra-Fast Pure C Local SOCKS5 -> HTTP CONNECT Bridge (v2 Max-Speed)
 * - Linux Kernel Zero-Copy splice() relay (no userspace packet copy!)
 * - 512KB SO_RCVBUF / SO_SNDBUF + TCP_NODELAY + TCP_QUICKACK
 * - Instant SOCKS5 UDP_ASSOCIATE rejection (eliminates 1-3s QUIC/UDP 443 hang on HTTP proxies)
 * - RLIMIT_NOFILE raised to 65535
 */

#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>

#define LOG_TAG "MtcHttpBridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define SPLICE_CHUNK (131072)
#define SOCK_BUF_SIZE (524288)

static volatile int g_running = 0;
static int g_listen_fd = -1;
static pthread_t g_accept_thread;
static char g_up_host[256] = {0};
static int g_up_port = 0;
static char g_auth_b64[512] = {0};

static void tune_socket(int fd) {
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
#ifdef TCP_QUICKACK
    setsockopt(fd, IPPROTO_TCP, TCP_QUICKACK, &one, sizeof(one));
#endif
    int buf = SOCK_BUF_SIZE;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &buf, sizeof(buf));
    setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &buf, sizeof(buf));
    struct timeval tv;
    tv.tv_sec = 30;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
}

static void base64_encode(const unsigned char *in, size_t len, char *out, size_t out_max) {
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t i = 0, j = 0;
    while (i < len && j + 4 < out_max) {
        uint32_t a = i < len ? in[i++] : 0;
        uint32_t b = i < len ? in[i++] : 0;
        uint32_t c = i < len ? in[i++] : 0;
        uint32_t triple = (a << 16) | (b << 8) | c;
        size_t rem = len - (i - 3);
        out[j++] = tbl[(triple >> 18) & 0x3F];
        out[j++] = tbl[(triple >> 12) & 0x3F];
        out[j++] = (rem > 1) ? tbl[(triple >> 6) & 0x3F] : '=';
        out[j++] = (rem > 2) ? tbl[triple & 0x3F] : '=';
    }
    out[j] = '\0';
}

static int read_exact(int fd, uint8_t *buf, size_t n) {
    size_t got = 0;
    while (got < n) {
        ssize_t r = recv(fd, buf + got, n - got, 0);
        if (r <= 0) return -1;
        got += (size_t)r;
    }
    return 0;
}

static int write_all(int fd, const uint8_t *buf, size_t n) {
    size_t sent = 0;
    while (sent < n) {
        ssize_t w = send(fd, buf + sent, n - sent, MSG_NOSIGNAL);
        if (w <= 0) return -1;
        sent += (size_t)w;
    }
    return 0;
}

static int connect_upstream(void) {
    struct addrinfo hints, *res = NULL, *rp = NULL;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;
    char port_str[16];
    snprintf(port_str, sizeof(port_str), "%d", g_up_port);
    if (getaddrinfo(g_up_host, port_str, &hints, &res) != 0 || !res) {
        return -1;
    }
    int fd = -1;
    for (rp = res; rp != NULL; rp = rp->ai_next) {
        fd = socket(rp->ai_family, rp->ai_socktype, rp->ai_protocol);
        if (fd < 0) continue;
        tune_socket(fd);
        if (connect(fd, rp->ai_addr, rp->ai_addrlen) == 0) {
            break;
        }
        close(fd);
        fd = -1;
    }
    freeaddrinfo(res);
    return fd;
}

static int splice_once(int in_fd, int out_fd, int pipefd[2]) {
    ssize_t n = splice(in_fd, NULL, pipefd[1], NULL, SPLICE_CHUNK, SPLICE_F_MOVE | SPLICE_F_NONBLOCK);
    if (n <= 0) {
        if (n < 0 && (errno == EAGAIN || errno == EINTR)) return 1;
        return -1;
    }
    ssize_t remaining = n;
    while (remaining > 0) {
        ssize_t w = splice(pipefd[0], NULL, out_fd, NULL, (size_t)remaining, SPLICE_F_MOVE);
        if (w <= 0) {
            if (w < 0 && errno == EINTR) continue;
            return -1;
        }
        remaining -= w;
    }
    return 0;
}

static void relay_loop_zero_copy(int cfd, int ufd) {
    int p_c2u[2] = {-1, -1};
    int p_u2c[2] = {-1, -1};
    int use_splice = (pipe2(p_c2u, O_NONBLOCK) == 0 && pipe2(p_u2c, O_NONBLOCK) == 0);
    if (use_splice) {
#ifdef F_SETPIPE_SZ
        fcntl(p_c2u[0], F_SETPIPE_SZ, 262144);
        fcntl(p_u2c[0], F_SETPIPE_SZ, 262144);
#endif
    }

    uint8_t *fallback_buf = use_splice ? NULL : (uint8_t *)malloc(65536);
    if (!use_splice && !fallback_buf) goto cleanup;

    struct pollfd pfds[2];
    pfds[0].fd = cfd;
    pfds[0].events = POLLIN;
    pfds[1].fd = ufd;
    pfds[1].events = POLLIN;

    while (g_running) {
        int rc = poll(pfds, 2, 30000);
        if (rc <= 0) break;

        if (pfds[0].revents & (POLLIN | POLLERR | POLLHUP)) {
            if (use_splice) {
                if (splice_once(cfd, ufd, p_c2u) < 0) break;
            } else {
                ssize_t n = recv(cfd, fallback_buf, 65536, 0);
                if (n <= 0 || write_all(ufd, fallback_buf, (size_t)n) < 0) break;
            }
        }
        if (pfds[1].revents & (POLLIN | POLLERR | POLLHUP)) {
            if (use_splice) {
                if (splice_once(ufd, cfd, p_u2c) < 0) break;
            } else {
                ssize_t n = recv(ufd, fallback_buf, 65536, 0);
                if (n <= 0 || write_all(cfd, fallback_buf, (size_t)n) < 0) break;
            }
        }
    }

cleanup:
    if (fallback_buf) free(fallback_buf);
    if (p_c2u[0] >= 0) close(p_c2u[0]);
    if (p_c2u[1] >= 0) close(p_c2u[1]);
    if (p_u2c[0] >= 0) close(p_u2c[0]);
    if (p_u2c[1] >= 0) close(p_u2c[1]);
}

static void *client_worker(void *arg) {
    int cfd = (int)(intptr_t)arg;
    int ufd = -1;
    tune_socket(cfd);

    /* 1. SOCKS5 Greeting */
    uint8_t hdr[2];
    if (read_exact(cfd, hdr, 2) < 0 || hdr[0] != 0x05) goto done;
    uint8_t methods[256];
    if (hdr[1] > 0 && read_exact(cfd, methods, hdr[1]) < 0) goto done;
    uint8_t no_auth[2] = {0x05, 0x00};
    if (write_all(cfd, no_auth, 2) < 0) goto done;

    /* 2. SOCKS5 Request — Instant reject on UDP ASSOCIATE (0x03) so QUIC/UDP 443 falls back to TCP in <1ms */
    uint8_t req[4];
    if (read_exact(cfd, req, 4) < 0 || req[0] != 0x05 || req[1] != 0x01) {
        uint8_t err_rep[10] = {0x05, 0x07, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
        write_all(cfd, err_rep, 10);
        goto done;
    }

    char target_host[300] = {0};
    if (req[3] == 0x01) {
        uint8_t ip4[4];
        if (read_exact(cfd, ip4, 4) < 0) goto done;
        snprintf(target_host, sizeof(target_host), "%u.%u.%u.%u", ip4[0], ip4[1], ip4[2], ip4[3]);
    } else if (req[3] == 0x03) {
        uint8_t dlen = 0;
        if (read_exact(cfd, &dlen, 1) < 0) goto done;
        if (read_exact(cfd, (uint8_t *)target_host, dlen) < 0) goto done;
        target_host[dlen] = '\0';
    } else if (req[3] == 0x04) {
        uint8_t ip6[16];
        if (read_exact(cfd, ip6, 16) < 0) goto done;
        char ip6_str[INET6_ADDRSTRLEN];
        inet_ntop(AF_INET6, ip6, ip6_str, sizeof(ip6_str));
        snprintf(target_host, sizeof(target_host), "[%s]", ip6_str);
    } else {
        goto done;
    }

    uint8_t port_bytes[2];
    if (read_exact(cfd, port_bytes, 2) < 0) goto done;
    uint16_t target_port = (uint16_t)((port_bytes[0] << 8) | port_bytes[1]);

    /* 3. Connect to upstream HTTP Proxy & send CONNECT */
    ufd = connect_upstream();
    if (ufd < 0) {
        uint8_t fail_rep[10] = {0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
        write_all(cfd, fail_rep, 10);
        goto done;
    }

    char connect_req[1280];
    int req_len;
    if (g_auth_b64[0] != '\0') {
        req_len = snprintf(
            connect_req, sizeof(connect_req),
            "CONNECT %s:%u HTTP/1.1\r\nHost: %s:%u\r\nProxy-Authorization: Basic %s\r\nProxy-Connection: Keep-Alive\r\n\r\n",
            target_host, target_port, target_host, target_port, g_auth_b64
        );
    } else {
        req_len = snprintf(
            connect_req, sizeof(connect_req),
            "CONNECT %s:%u HTTP/1.1\r\nHost: %s:%u\r\nProxy-Connection: Keep-Alive\r\n\r\n",
            target_host, target_port, target_host, target_port
        );
    }
    if (req_len <= 0 || write_all(ufd, (const uint8_t *)connect_req, (size_t)req_len) < 0) {
        goto done;
    }

    /* 4. Read HTTP CONNECT response headers until \r\n\r\n */
    char resp[2048];
    size_t rpos = 0;
    int header_done = 0;
    while (rpos + 1 < sizeof(resp)) {
        ssize_t r = recv(ufd, resp + rpos, 1, 0);
        if (r <= 0) break;
        rpos += 1;
        resp[rpos] = '\0';
        if (rpos >= 4 && memcmp(resp + rpos - 4, "\r\n\r\n", 4) == 0) {
            header_done = 1;
            break;
        }
    }
    if (!header_done || (strstr(resp, " 200") == NULL && strstr(resp, " 20") == NULL)) {
        uint8_t fail_rep[10] = {0x05, 0x01, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
        write_all(cfd, fail_rep, 10);
        goto done;
    }

    /* 5. SOCKS5 Success & Linux Kernel Zero-Copy splice() Relay */
    uint8_t ok_rep[10] = {0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0};
    if (write_all(cfd, ok_rep, 10) < 0) goto done;

    relay_loop_zero_copy(cfd, ufd);

done:
    if (ufd >= 0) close(ufd);
    if (cfd >= 0) close(cfd);
    return NULL;
}

static void *accept_loop(void *arg) {
    (void)arg;
    while (g_running && g_listen_fd >= 0) {
        struct sockaddr_in caddr;
        socklen_t clen = sizeof(caddr);
        int cfd = accept(g_listen_fd, (struct sockaddr *)&caddr, &clen);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            break;
        }
        pthread_t tid;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_attr_setstacksize(&attr, 131072);
        if (pthread_create(&tid, &attr, client_worker, (void *)(intptr_t)cfd) != 0) {
            close(cfd);
        }
        pthread_attr_destroy(&attr);
    }
    return NULL;
}

JNIEXPORT void JNICALL
Java_com_mtcproxy_app_NativeHttpBridge_raiseFdLimit(JNIEnv *env, jclass clazz) {
    struct rlimit rl;
    if (getrlimit(RLIMIT_NOFILE, &rl) == 0) {
        rlim_t target = 65535;
        if (rl.rlim_max < target) target = rl.rlim_max;
        if (rl.rlim_cur < target) {
            rl.rlim_cur = target;
            setrlimit(RLIMIT_NOFILE, &rl);
        }
    }
}

JNIEXPORT jint JNICALL
Java_com_mtcproxy_app_NativeHttpBridge_startBridge(
    JNIEnv *env, jclass clazz,
    jstring jHost, jint upPort,
    jstring jUser, jstring jPass
) {
    if (g_running) {
        g_running = 0;
        if (g_listen_fd >= 0) {
            shutdown(g_listen_fd, SHUT_RDWR);
            close(g_listen_fd);
            g_listen_fd = -1;
        }
    }

    const char *host = (*env)->GetStringUTFChars(env, jHost, NULL);
    const char *user = (*env)->GetStringUTFChars(env, jUser, NULL);
    const char *pass = (*env)->GetStringUTFChars(env, jPass, NULL);

    strncpy(g_up_host, host ? host : "", sizeof(g_up_host) - 1);
    g_up_port = (int)upPort;
    g_auth_b64[0] = '\0';

    if (user && user[0] != '\0') {
        char cred[384];
        snprintf(cred, sizeof(cred), "%s:%s", user, pass ? pass : "");
        base64_encode((const unsigned char *)cred, strlen(cred), g_auth_b64, sizeof(g_auth_b64));
    }

    if (host) (*env)->ReleaseStringUTFChars(env, jHost, host);
    if (user) (*env)->ReleaseStringUTFChars(env, jUser, user);
    if (pass) (*env)->ReleaseStringUTFChars(env, jPass, pass);

    int lfd = socket(AF_INET, SOCK_STREAM, 0);
    if (lfd < 0) return -1;
    int one = 1;
    setsockopt(lfd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    addr.sin_port = htons(0);

    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) < 0 || listen(lfd, 256) < 0) {
        close(lfd);
        return -1;
    }

    socklen_t alen = sizeof(addr);
    if (getsockname(lfd, (struct sockaddr *)&addr, &alen) < 0) {
        close(lfd);
        return -1;
    }
    int local_port = ntohs(addr.sin_port);

    g_listen_fd = lfd;
    g_running = 1;
    if (pthread_create(&g_accept_thread, NULL, accept_loop, NULL) != 0) {
        g_running = 0;
        close(lfd);
        g_listen_fd = -1;
        return -1;
    }
    pthread_detach(g_accept_thread);
    LOGI("Zero-Copy splice() HTTP Bridge listening on 127.0.0.1:%d -> %s:%d", local_port, g_up_host, g_up_port);
    return local_port;
}

JNIEXPORT void JNICALL
Java_com_mtcproxy_app_NativeHttpBridge_stopBridge(JNIEnv *env, jclass clazz) {
    g_running = 0;
    if (g_listen_fd >= 0) {
        shutdown(g_listen_fd, SHUT_RDWR);
        close(g_listen_fd);
        g_listen_fd = -1;
    }
}
