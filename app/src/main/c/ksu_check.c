/*
 * ksu_check — 以管理器 uid + 管理器持有的 [ksu_driver] fd 核验 KernelSU 激活状态。
 *
 * KernelSU 管理器首页「工作中」的判据（HomeViewModel.kt / ksu.cc）：
 *   ksuVersion = if (Natives.isManager) Natives.version else null
 *   is_manager() = (KSU_IOCTL_GET_INFO.flags & KSU_GET_INFO_FLAG_MANAGER) != 0
 * 内核 do_get_info 按 current->cred->uid 查 allowlist 决定是否置位该 bit；
 * 而新版 KSUD/ksuinit 不再创建 /dev/kernelsu 节点，改为给管理器进程注入
 * anon_inode:[ksu_driver] fd（ksu.cc scan_driver_fd()）。
 *
 * 因此本工具从目标管理器进程复制 [ksu_driver] fd（pidfd_getfd，失败回退
 * open /proc/<pid>/fd/<n>），再 setuid(manager_uid) 执行 KSU_IOCTL_GET_INFO，
 * 得到的 flags 与管理器 App 自身调用完全一致。
 *
 * 用法: ksu_check <manager_uid> [manager_package]
 * 输出:
 *   KSU_INFO rc=0 version=... flags=... features=... uapi=... uid=... fd_src=...
 *   KSU_ACTIVE=1|0
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <fcntl.h>
#include <limits.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <unistd.h>

struct ksu_get_info_cmd {
    uint32_t version;
    uint32_t flags;
    uint32_t features;
    uint32_t uapi_version;
};

#define KSU_IOCTL_GET_INFO         _IOR('K', 2, struct ksu_get_info_cmd)
#define KSU_GET_INFO_FLAG_MANAGER  (1U << 1)

/* arm64 Linux syscall numbers (bionic API 29 may not expose the macros) */
#ifndef SYS_pidfd_open
#define SYS_pidfd_open  434
#endif
#ifndef SYS_pidfd_getfd
#define SYS_pidfd_getfd 438
#endif

static int find_driver_fd_in_pid(int pid)
{
    char dirpath[64], target[PATH_MAX];
    snprintf(dirpath, sizeof(dirpath), "/proc/%d/fd", pid);
    DIR *dir = opendir(dirpath);
    if (!dir) return -1;
    int found = -1;
    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (de->d_name[0] == '.') continue;
        char *endptr = NULL;
        long n = strtol(de->d_name, &endptr, 10);
        if (endptr == de->d_name || *endptr != '\0' || n < 0 || n > INT_MAX) continue;
        char fdpath[80];
        snprintf(fdpath, sizeof(fdpath), "/proc/%d/fd/%s", pid, de->d_name);
        ssize_t len = readlink(fdpath, target, sizeof(target) - 1);
        if (len < 0) continue;
        target[len] = '\0';
        if (strstr(target, "[ksu_driver]") != NULL) {
            found = (int)n;
            break;
        }
    }
    closedir(dir);
    return found;
}

static int scan_self_driver_fd(void)
{
    return find_driver_fd_in_pid(getpid());
}

static int find_pid_by_name(const char *name)
{
    DIR *dir = opendir("/proc");
    if (!dir) return -1;
    int found = -1;
    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (de->d_name[0] < '0' || de->d_name[0] > '9') continue;
        int pid = atoi(de->d_name);
        if (pid <= 0) continue;
        char path[64], cmd[512];
        snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
        FILE *f = fopen(path, "rb");
        if (!f) continue;
        size_t n = fread(cmd, 1, sizeof(cmd) - 1, f);
        fclose(f);
        cmd[n] = '\0';
        /* cmdline 首个字符串需精确等于包名（忽略末尾或换行） */
        size_t len = strlen(name);
        if (n >= len && strncmp(cmd, name, len) == 0 && (n == len || cmd[len] == '\0')) {
            found = pid;
            break;
        }
    }
    closedir(dir);
    return found;
}

static int dup_process_fd(int pid, int fd)
{
    int pidfd = (int)syscall(SYS_pidfd_open, pid, 0);
    if (pidfd >= 0) {
        int copied = (int)syscall(SYS_pidfd_getfd, pidfd, fd, 0);
        close(pidfd);
        if (copied >= 0) return copied;
    }
    char path[80];
    snprintf(path, sizeof(path), "/proc/%d/fd/%d", pid, fd);
    return open(path, O_RDONLY | O_CLOEXEC);
}

int main(int argc, char **argv)
{
    unsigned long expect_uid = argc > 1 ? strtoul(argv[1], NULL, 10) : 0;
    const char *pkg = argc > 2 ? argv[2] : "me.weishu.kernelsu";
    const char *fd_src = "none";

    int fd = -1;
    int mgr_pid = find_pid_by_name(pkg);
    if (mgr_pid > 0) {
        int target_fd = find_driver_fd_in_pid(mgr_pid);
        if (target_fd >= 0) {
            fd = dup_process_fd(mgr_pid, target_fd);
            if (fd >= 0) fd_src = "manager_pidfd";
        }
    }
    if (fd < 0) {
        fd = open("/dev/kernelsu", O_RDONLY | O_CLOEXEC);
        if (fd >= 0) fd_src = "dev_kernelsu";
    }
    if (fd < 0) {
        int self_fd = scan_self_driver_fd();
        if (self_fd >= 0) {
            fd = self_fd;
            fd_src = "self";
        }
    }
    if (fd < 0) {
        printf("KSU_INFO rc=-1 version=0 flags=0 features=0 uapi=0 uid=%lu fd_src=none mgr_pid=%d\n",
               expect_uid, mgr_pid);
        printf("KSU_ACTIVE=0 REASON=NO_DRIVER_FD\n");
        return 0;
    }

    /* 用目标管理器 uid 执行 ioctl，复现管理器 App 的 isManager() 判定 */
    if (expect_uid > 0 && getuid() == 0) {
        if (setuid((uid_t)expect_uid) != 0) {
            printf("KSU_INFO rc=-1 version=0 flags=0 features=0 uapi=0 uid=%lu fd_src=%s\n",
                   expect_uid, fd_src);
            printf("KSU_ACTIVE=0 REASON=SETUID_FAILED\n");
            return 0;
        }
    }

    struct ksu_get_info_cmd info;
    memset(&info, 0, sizeof(info));
    int rc = ioctl(fd, KSU_IOCTL_GET_INFO, &info);
    printf("KSU_INFO rc=%d version=%u flags=%u features=%u uapi=%u uid=%lu fd_src=%s mgr_pid=%d\n",
           rc, info.version, info.flags, info.features, info.uapi_version,
           (unsigned long)getuid(), fd_src, mgr_pid);
    int active = rc == 0 && info.version > 0 &&
                 (info.flags & KSU_GET_INFO_FLAG_MANAGER) != 0;
    printf("KSU_ACTIVE=%d\n", active ? 1 : 0);
    return 0;
}
