/*
 * han_su — 独立 root 客户端（兜底 su），不依赖 KernelSU su_compat / allowlist / Shizuku。
 *
 * 原理：143204 提权成功后 pwn_stage 在 127.0.0.1:14444 提供 root shell
 * （context=u:r:ueventd:s0）。本程序把 `han_su -c CMD` 转成一条命令发过去，
 * 并在命令前尝试 setcon u:r:ksu:s0，使 lspctl / ksud 等需要 ksu 域的工具可用。
 *
 * 用法:
 *   han_su -c "id"            -> 执行并返回真实退出码
 *   han_su -c id -u           -> 合并 -c 后所有参数
 *   han_su id                 -> 兼容直接跟命令
 * 连接失败返回 127（调用方据此降级到 KernelSU su / Shizuku）。
 */
#include <arpa/inet.h>
#include <errno.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

#define ROOTD_PORT 14444
#define CONNECT_TIMEOUT_SEC 2
/* 【2026-12-27 MAG-AN00 实测】2s 接收超时会把 [6/7] insmod（sleep 2 + sleep 3）
 * 与 [7/7] enforcing_restore（sleep 1 + ping）这类长命令腰斩：han_su 提前 close，
 * 服务端持久 shell 仍在跑、后续连接排队，于是 `id` 都报 no response 并雪崩。
 * 【2026-12-31】修复网络含 dumpsys connectivity + 流量开关恢复（sleep 3 + sleep 5），
 * 10s 仍会截断成 no response(127)，App 误判「无可用 Root 通道」；放宽到 45s，
 * 读到完整 __HAN_SU_RC__=N 仍立即返回，短命令延迟不变。 */
#define RECV_TIMEOUT_SEC 45
#define MAX_OUTPUT (4 * 1024 * 1024)

static int connect_rootd(void) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family = AF_INET;
    addr.sin_port = htons(ROOTD_PORT);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    /* 【2026-12-27 实测】必须在 connect() 成功后再设 SO_RCVTIMEO/SO_SNDTIMEO：
     * 在 connect() 之前设置会让 App UID(10332) 连接 127.0.0.1:14444 直接返回
     * EINPROGRESS / EINTR（cannot connect），而 root 与 nc 都正常；
     * 后置后 App UID 稳定连上，recv 超时仍为 2 秒。 */
    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    struct timeval tv;
    tv.tv_sec = RECV_TIMEOUT_SEC;
    tv.tv_usec = 0;
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    tv.tv_sec = CONNECT_TIMEOUT_SEC;
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    return fd;
}

static int send_all(int fd, const char *buf, size_t len) {
    size_t sent = 0;
    while (sent < len) {
        ssize_t n = send(fd, buf + sent, len - sent, 0);
        if (n <= 0) return -1;
        sent += (size_t)n;
    }
    return 0;
}

int main(int argc, char **argv) {
    char *cmd = NULL;
    int idx = 1;
    if (idx < argc && strcmp(argv[idx], "-c") == 0) idx++;

    if (idx < argc) {
        size_t total = 1;
        for (int i = idx; i < argc; i++) total += strlen(argv[i]) + 2;
        cmd = (char *)calloc(total, 1);
        if (!cmd) return 2;
        for (int i = idx; i < argc; i++) {
            if (i > idx) strcat(cmd, " ");
            strcat(cmd, argv[i]);
        }
    }

    int fd = connect_rootd();
    if (fd < 0) {
        fprintf(stderr, "han_su: cannot connect to 127.0.0.1:%d (%s)\n", ROOTD_PORT, strerror(errno));
        free(cmd);
        return 127;
    }

    if (cmd) {
        /* setcon 只在支持时生效；失败不阻断命令。__HAN_SU_RC__ 用于回传真实退出码。 */
        static const char prefix[] =
            "if command -v setcon >/dev/null 2>&1; then setcon u:r:ksu:s0 2>/dev/null; fi; ";
        /* 用换行而不是 "; " 拼接：软重启看门狗等命令以 `&` 结尾，
         * 拼成 `&; echo` 会触发 sh 语法错误、服务端不回显 __HAN_SU_RC__，
         * 导致 han_su 误报 no response（exit=127）。换行形式对前台/后台命令都合法。 */
        static const char suffix[] = "\necho __HAN_SU_RC__=$?";
        size_t len = strlen(prefix) + strlen(cmd) + strlen(suffix) + 2;
        char *line = (char *)malloc(len);
        if (!line) {
            close(fd);
            free(cmd);
            return 2;
        }
        snprintf(line, len, "%s%s%s\n", prefix, cmd, suffix);
        int rc = send_all(fd, line, strlen(line));
        free(line);
        if (rc != 0) {
            close(fd);
            free(cmd);
            return 127;
        }
    } else {
        /* 无参数：交互模式，stdin 原样转发 */
        char buf[4096];
        ssize_t n;
        while ((n = read(STDIN_FILENO, buf, sizeof(buf))) > 0) {
            if (send_all(fd, buf, (size_t)n) != 0) break;
        }
    }

    shutdown(fd, SHUT_WR);

    if (!cmd) {
        /* 交互模式：直接透传 stdout */
        char out[4096];
        ssize_t n;
        while ((n = recv(fd, out, sizeof(out), 0)) > 0) fwrite(out, 1, (size_t)n, stdout);
        fflush(stdout);
        close(fd);
        return 0;
    }

    /* 一次性收完输出，解析末尾 __HAN_SU_RC__=N 并去掉该标记行 */
    size_t cap = 8192, used = 0;
    char *buf = (char *)malloc(cap);
    if (!buf) {
        close(fd);
        free(cmd);
        return 2;
    }
    char chunk[4096];
    ssize_t n;
    while ((n = recv(fd, chunk, sizeof(chunk), 0)) > 0) {
        if (used + (size_t)n + 1 > cap) {
            if (cap >= MAX_OUTPUT) break;
            cap = cap * 2;
            if (cap > MAX_OUTPUT) cap = MAX_OUTPUT;
            char *nb = (char *)realloc(buf, cap);
            if (!nb) break;
            buf = nb;
        }
        memcpy(buf + used, chunk, (size_t)n);
        used += (size_t)n;
        /* 14444 的持久 shell 不会主动关闭 stdout；读到完整的 __HAN_SU_RC__=N 行
         * 就立刻收尾返回，不必等 SO_RCVTIMEO 2s 超时或 EOF，命令延迟降到毫秒级。 */
        buf[used] = '\0';
        char *p = strstr(buf, "__HAN_SU_RC__=");
        if (p && strchr(p, '\n')) break;
    }
    buf[used] = '\0';
    close(fd);

    int exit_code = 0;
    static const char marker[] = "__HAN_SU_RC__=";
    char *pos = NULL;
    if (used >= strlen(marker)) {
        size_t from = used - strlen(marker) - 16;
        if (from > used) from = 0;
        pos = strstr(buf + from, marker);
    }
    if (pos) {
        char *end = NULL;
        long v = strtol(pos + strlen(marker), &end, 10);
        if (end != pos + strlen(marker)) exit_code = (int)v;
        /* 去掉 marker 所在行（含前面的换行或整行） */
        char *line_start = pos;
        while (line_start > buf && line_start[-1] != '\n') line_start--;
        size_t head = (size_t)(line_start - buf);
        if (head > 0 && buf[head - 1] == '\n') head--;
        buf[head] = '\0';
        used = head;
    }
    if (!pos) {
        /* 服务端接受了连接但没回显 __HAN_SU_RC__（例如 u:r:ueventd:s0 域的 root_payload
         * 在 Enforcing 下 shell 卡死）。必须返回 127 让调用方触发通道降级与守护复活，
         * 不能返回 exit=0 空输出——否则 execSu 会误判成功、永不复活 14444。 */
        fprintf(stderr, "han_su: no response from 127.0.0.1:%d\n", ROOTD_PORT);
        free(buf);
        free(cmd);
        return 127;
    }
    if (used > 0) fwrite(buf, 1, used, stdout);
    fflush(stdout);
    free(buf);
    free(cmd);
    return exit_code;
}
