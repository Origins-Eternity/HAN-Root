/*
 * ksu_check — 以管理器 uid 身份核验 KernelSU 内核 UAPI 激活状态。
 *
 * KernelSU 管理器首页「工作中」的判据（manager/app/src/main/java/.../HomeViewModel.kt）：
 *   ksuVersion = if (Natives.isManager) Natives.version else null
 * 而 Natives.isManager（manager/app/src/main/cpp/ksu.cc）读取
 *   KSU_IOCTL_GET_INFO 返回的 flags & KSU_GET_INFO_FLAG_MANAGER (1 << 1)。
 * 内核 do_get_info 按 current->cred->uid 查 allowlist 决定是否置位该 bit，
 * 因此本工具以 root 打开驱动 fd 后 setuid(manager_uid) 再 ioctl，
 * 得到的 flags 与管理器 App 自身调用完全一致。
 *
 * 用法: ksu_check <manager_uid>
 * 输出:
 *   KSU_INFO rc=0 version=... flags=... features=... uapi=... uid=...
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
#include <unistd.h>

struct ksu_get_info_cmd {
    uint32_t version;
    uint32_t flags;
    uint32_t features;
    uint32_t uapi_version;
};

#define KSU_IOCTL_GET_INFO        _IOR('K', 2, struct ksu_get_info_cmd)
#define KSU_GET_INFO_FLAG_MANAGER (1U << 1)

static int scan_driver_fd(void)
{
    DIR *dir = opendir("/proc/self/fd");
    if (!dir) return -1;
    int found = -1;
    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (de->d_name[0] == '.') continue;
        char *endptr = NULL;
        long n = strtol(de->d_name, &endptr, 10);
        if (endptr == de->d_name || *endptr != '\0' || n < 0 || n > INT_MAX) continue;
        char path[64], target[PATH_MAX];
        snprintf(path, sizeof(path), "/proc/self/fd/%s", de->d_name);
        ssize_t len = readlink(path, target, sizeof(target) - 1);
        if (len < 0) continue;
        target[len] = '\0';
        const char *base = strrchr(target, '/');
        base = base ? base + 1 : target;
        if (strstr(base, "[ksu_driver]") != NULL) {
            found = (int)n;
            break;
        }
    }
    closedir(dir);
    return found;
}

int main(int argc, char **argv)
{
    unsigned long expect_uid = argc > 1 ? strtoul(argv[1], NULL, 10) : 0;
    int fd = open("/dev/kernelsu", O_RDONLY | O_CLOEXEC);
    if (fd < 0) fd = scan_driver_fd();
    if (fd < 0) {
        printf("KSU_INFO rc=-1 version=0 flags=0 features=0 uapi=0 uid=%lu\n", expect_uid);
        printf("KSU_ACTIVE=0 REASON=NO_DRIVER_FD\n");
        return 0;
    }

    /* 用目标管理器 uid 执行 ioctl，复现管理器 App 的 isManager() 判定 */
    if (expect_uid > 0 && getuid() == 0) {
        if (setuid((uid_t)expect_uid) != 0) {
            printf("KSU_INFO rc=-1 version=0 flags=0 features=0 uapi=0 uid=%lu\n", expect_uid);
            printf("KSU_ACTIVE=0 REASON=SETUID_FAILED\n");
            return 0;
        }
    }

    struct ksu_get_info_cmd info;
    memset(&info, 0, sizeof(info));
    int rc = ioctl(fd, KSU_IOCTL_GET_INFO, &info);
    printf("KSU_INFO rc=%d version=%u flags=%u features=%u uapi=%u uid=%lu\n",
           rc, info.version, info.flags, info.features, info.uapi_version,
           (unsigned long)getuid());
    int active = rc == 0 && info.version > 0 &&
                 (info.flags & KSU_GET_INFO_FLAG_MANAGER) != 0;
    printf("KSU_ACTIVE=%d\n", active ? 1 : 0);
    return 0;
}
