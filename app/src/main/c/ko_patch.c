/*
 * ko_patch.c — 静态可执行文件
 * 把 KernelSU ko 的 UND 符号按本次开机的 /proc/kallsyms 重定位为 SHN_ABS 绝对地址，
 * alias ubsan 符号，改 vermagic；并可按当前管理器把 get_info 报告的 UAPI 版本改成
 * 4/5/6/7，避免“请更新内核 / 识别不到管理器”的 UAPI 不匹配。
 *
 * 用法: ko_patch <in.ko> <out.ko> <ks.txt> [vermagic] [uapi]
 *   ks.txt 每行格式: "<addr> <type> <name>"  (即 /proc/kallsyms)
 *   uapi 省略时保持 ko 原值（当前内置 ko 为 6）。
 *
 * 【2026-12-25 兼容 GKI ko -> 厂商 5.10 内核】
 * 官方 KernelSU v3.3.2 lkm-aarch64-android12-5.10 ko 编译自 GKI 5.10.252（开 CFI+KASAN），
 * 落到厂商 5.10.236-android12-9（clang-12，CFI 用 __cfi_slowpath_diag，无 KASAN）时会缺
 * __cfi_slowpath / kasan_flag_enabled，个别加固内核还会把 commit_creds 首条 kallsyms 记成 0。
 * 处理：
 *   1) find_sym 跳过 addr==0 的首条匹配，继续找非零地址。
 *   2) 符号别名：__cfi_slowpath -> __cfi_slowpath_diag；
 *      __ubsan_handle_cfi_check_fail_abort -> __ubsan_handle_cfi_check_fail；
 *      vmalloc -> vmalloc_noprof。
 *   3) 名称归一化（去 $ / .llvm. / .cfi_jt / .isra. / .constprop. / .part. 后缀）兜底。
 *   4) kasan_flag_enabled 若内核未开 KASAN（符号不存在），把它绑到 ko 自身零初始化 .bss
 *      的节内偏移（SHN_ABS 无法表达节相对，故改 st_shndx=.bss, st_value=bss 内偏移），
 *      使 static_key.enabled==0，跳过 KASAN 分支，而不是让 insmod 报 Unknown symbol。
 *   5) commit_creds 被加固内核在 /proc/kallsyms 中隐藏/清零时（REA-AN00 g3f22bda13048 实测），
 *      用本地已知内核符号表的锚点符号 + 链接期偏移反推 KASLR slide，再算出 commit_creds。
 *   6) 打印 unresolved=N 列表，便于日志直接定位仍缺失的符号。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#define DEFAULT_VERMAGIC "5.15.194-android13-8-gd1cdcc28f0f7 SMP preempt mod_unload modversions aarch64"
#define DEFAULT_UAPI 6

typedef struct { char *name; char *norm; uint64_t addr; } Sym;

static unsigned char *buf;
static size_t buflen;

static uint16_t rd16(size_t o) { return (uint16_t)(buf[o] | (buf[o+1] << 8)); }
static uint32_t rd32(size_t o) { return (uint32_t)buf[o] | ((uint32_t)buf[o+1]<<8) | ((uint32_t)buf[o+2]<<16) | ((uint32_t)buf[o+3]<<24); }
static uint64_t rd64(size_t o) { uint64_t r=0; for (int i=7;i>=0;i--) r=(r<<8)|buf[o+i]; return r; }
static void wr16(size_t o, uint16_t v) { buf[o]=v&0xff; buf[o+1]=(v>>8)&0xff; }
static void wr32(size_t o, uint32_t v) { for(int i=0;i<4;i++) buf[o+i]=(v>>(8*i))&0xff; }
static void wr64(size_t o, uint64_t v) { for (int i=0;i<8;i++) buf[o+i]=(v>>(8*i))&0xff; }

/* ELF64 section header: 64 bytes */
typedef struct {
    uint32_t name; uint32_t type; uint64_t flags; uint64_t addr;
    uint64_t offset; uint64_t size; uint32_t link; uint32_t info;
    uint64_t addralign; uint64_t entsize;
} Shdr;

static void read_shdr(size_t o, Shdr *s) {
    s->name=rd32(o); s->type=rd32(o+4); s->flags=rd64(o+8); s->addr=rd64(o+16);
    s->offset=rd64(o+24); s->size=rd64(o+32); s->link=rd32(o+40); s->info=rd32(o+44);
    s->addralign=rd64(o+48); s->entsize=rd64(o+56);
}

static const char *str_at(size_t base, uint32_t off) {
    size_t p = base + off;
    if (p >= buflen) return "";
    return (const char *)(buf + p);
}

/* 去掉 clang LTO / CFI 给符号加的后缀，返回新串（调用方 free） */
static char *normalize_name(const char *s) {
    size_t end = strlen(s);
    const char *markers[] = {"$", ".llvm.", ".cfi_jt", ".isra.", ".constprop.", ".part.", ".cold"};
    for (size_t m=0; m<sizeof(markers)/sizeof(markers[0]); m++) {
        const char *p = strstr(s, markers[m]);
        if (p && (size_t)(p - s) < end) end = (size_t)(p - s);
    }
    char *out = malloc(end + 1);
    if (!out) return NULL;
    memcpy(out, s, end);
    out[end] = '\0';
    return out;
}

/* 从 kallsyms 读符号表 */
static Sym *load_syms(const char *path, int *out_n) {
    FILE *f = fopen(path, "r");
    if (!f) { perror("open kallsyms"); return NULL; }
    Sym *arr = malloc(sizeof(Sym) * 700000);
    if (!arr) { fclose(f); return NULL; }
    int n = 0;
    char line[512];
    while (fgets(line, sizeof(line), f)) {
        char addr[64]={0}, type[8]={0}, name[256]={0};
        if (sscanf(line, "%63s %7s %255s", addr, type, name) != 3) continue;
        arr[n].addr = strtoull(addr, NULL, 16);
        arr[n].name = strdup(name);
        arr[n].norm = normalize_name(name);
        if (!arr[n].name || !arr[n].norm) break;
        n++;
    }
    fclose(f);
    *out_n = n;
    return arr;
}

/* 精确 + 非零地址优先；命中 addr==0 时继续向后找真正的非零地址 */
static uint64_t find_sym(Sym *s, int n, const char *name) {
    for (int i=0;i<n;i++) if (strcmp(s[i].name, name)==0 && s[i].addr) return s[i].addr;
    return 0;
}

/* 归一化名称兜底（精确定位失败时使用） */
static uint64_t find_sym_norm(Sym *s, int n, const char *name) {
    char *norm = normalize_name(name);
    if (!norm) return 0;
    uint64_t addr = 0;
    for (int i=0;i<n;i++) if (s[i].addr && strcmp(s[i].norm, norm)==0) { addr = s[i].addr; break; }
    free(norm);
    return addr;
}

/* 别名解析：先精确、再归一化，按候选列表顺序 */
static uint64_t resolve_alias(Sym *s, int n, const char *primary, const char *alias) {
    uint64_t a = find_sym(s, n, primary);
    if (!a) a = find_sym_norm(s, n, primary);
    if (a) return a;
    if (alias) {
        a = find_sym(s, n, alias);
        if (!a) a = find_sym_norm(s, n, alias);
    }
    return a;
}

/*
 * commit_creds 隐藏地址兜底（5.10.236-android12-9-* 全系列，REA g3f22bda13048 /
 * LGE g49e82b2e0691 实测）：厂商加固内核会把 /proc/kallsyms 中 commit_creds 地址
 * 隐藏为 0/缺失，但同内核大量普通符号地址正常。同系列 5.10.236 链接期布局一致
 * （g3f22bda 完整 kallsyms 与 g4b262e profile 的 selinux_state/root_user 等完全相同），
 * 用多个锚点反推 KASLR slide：slide = anchor_runtime - anchor_link，
 * 要求 2MB 对齐且至少 2 个锚点给出相同 slide（防止个别锚点也被隐藏或布局不同误判），
 * commit_creds = 0xffffffc008355258 + slide。
 */
static uint64_t resolve_commit_creds_fallback(Sym *s, int n, const char *vermagic,
                                              uint64_t *out_slide, const char **out_anchor) {
    if (out_slide) *out_slide = 0;
    if (out_anchor) *out_anchor = "";
    if (!vermagic || !strstr(vermagic, "5.10.236-android12-9-")) return 0;
    static const struct { const char *name; uint64_t link; } anchors[] = {
        {"_text",                0xffffffc008000000ULL},
        {"_stext",               0xffffffc008010000ULL},
        {"do_exit",              0xffffffc00801fa50ULL},
        {"__cfi_slowpath_diag",  0xffffffc00808ea78ULL},
        {"sock_rfree",           0xffffffc0081f9d04ULL},
        {"module_layout",        0xffffffc0084430bcULL},
        {"__sock_wfree",         0xffffffc0093812c0ULL},
        {"sys_call_table",       0xffffffc00a14f6e0ULL},
        {"security_hook_heads",  0xffffffc00a345890ULL},
        {"init_task",            0xffffffc00a81bf80ULL},
        {"selinux_state",        0xffffffc00ae84b38ULL},
    };
    const uint64_t LINK_COMMIT_CREDS = 0xffffffc008355258ULL;
    uint64_t slides[sizeof(anchors) / sizeof(anchors[0])];
    const char *names[sizeof(anchors) / sizeof(anchors[0])];
    size_t cnt = 0;
    for (size_t i = 0; i < sizeof(anchors) / sizeof(anchors[0]); i++) {
        uint64_t a = find_sym(s, n, anchors[i].name);
        if (!a) a = find_sym_norm(s, n, anchors[i].name);
        if (!a || a < anchors[i].link) continue;
        uint64_t slide = a - anchors[i].link;
        if ((slide & 0x1fffffULL) != 0) continue;
        if (slide >= 0x3000000000ULL) continue;
        slides[cnt] = slide;
        names[cnt] = anchors[i].name;
        cnt++;
    }
    if (cnt < 2) return 0;
    /* 取出现次数最多的 slide，且需至少 2 个锚点一致 */
    uint64_t best = 0;
    size_t bestVotes = 0;
    const char *bestName = "";
    for (size_t i = 0; i < cnt; i++) {
        size_t votes = 0;
        for (size_t j = 0; j < cnt; j++) if (slides[j] == slides[i]) votes++;
        if (votes > bestVotes) { bestVotes = votes; best = slides[i]; bestName = names[i]; }
    }
    if (bestVotes < 2) return 0;
    if (out_slide) *out_slide = best;
    if (out_anchor) *out_anchor = bestName;
    return LINK_COMMIT_CREDS + best;
}

int main(int argc, char **argv) {
    if (argc < 4) {
        fprintf(stderr, "usage: ko_patch <in.ko> <out.ko> <ks.txt> [vermagic] [uapi]\n");
        return 2;
    }
    const char *in=argv[1], *out=argv[2], *kspath=argv[3];
    const char *vermagic = (argc>=5) ? argv[4] : DEFAULT_VERMAGIC;
    int uapi = (argc>=6) ? atoi(argv[5]) : DEFAULT_UAPI;
    if (uapi < 1 || uapi > 7) {
        fprintf(stderr, "uapi=%d out of range (1..7), keep original\n", uapi);
        uapi = 0;
    }

    FILE *f = fopen(in, "rb");
    if (!f) { perror("open in.ko"); return 1; }
    fseek(f, 0, SEEK_END); buflen = ftell(f); fseek(f, 0, SEEK_SET);
    buf = malloc(buflen);
    if (!buf || fread(buf, 1, buflen, f) != buflen) { fprintf(stderr,"read failed\n"); return 1; }
    fclose(f);

    int ns; Sym *syms = load_syms(kspath, &ns);
    if (!syms) return 1;

    /* ELF64 header: e_shoff @0x28, e_shentsize @0x3a, e_shnum @0x3c, e_shstrndx @0x3e */
    uint64_t shoff = rd64(0x28);
    uint16_t shentsize = rd16(0x3a), shnum = rd16(0x3c), shstrndx = rd16(0x3e);
    Shdr *sh = calloc(shnum, sizeof(Shdr));
    for (int i=0;i<shnum;i++) read_shdr(shoff + (size_t)i*shentsize, &sh[i]);

    Shdr shstr = sh[shstrndx];
    size_t shstr_off = shstr.offset;
    /* 注意：后面 vermagic 放不下时可能 realloc(buf)，所以不要缓存指向 buf 的指针，
     * 所有地方统一用 buf + shstr_off 现算。 */

    /* 找到 .bss (SHT_NOBITS==8) 节索引，给缺失的 kasan_flag_enabled 提供零地址兜底 */
    int bss_idx = -1;
    uint64_t bss_size = 0;
    for (int i=0;i<shnum;i++) {
        const char *sn = (const char *)(buf + shstr_off) + sh[i].name;
        if (sh[i].type == 8 && strcmp(sn, ".bss") == 0) {
            bss_idx = i; bss_size = sh[i].size; break;
        }
    }

    /* .symtab (type==2) */
    int si=-1;
    for (int i=0;i<shnum;i++) if (sh[i].type==2) { si=i; break; }
    if (si<0) { fprintf(stderr,"no symtab\n"); return 1; }
    Shdr symsec = sh[si];
    size_t strtab_off = sh[symsec.link].offset;
    size_t nentries = symsec.size / 24;

    int patched=0, unresolved=0;
    char unresolved_names[1024] = {0};
    /* 顺带记录 do_get_info 的位置，供 UAPI patch 精确定位（避免误改其他 MOVK） */
    uint64_t get_info_val = 0, get_info_sz = 0;
    uint16_t get_info_shndx = 0;
    for (size_t i=0;i<nentries;i++) {
        size_t x = symsec.offset + i*24;
        uint16_t shndx = rd16(x+6);
        const char *nm = str_at(strtab_off, rd32(x));
        if (nm && strcmp(nm, "do_get_info")==0 && shndx < shnum && shndx != 0) {
            get_info_val = rd64(x+8);
            get_info_sz = rd64(x+16);
            get_info_shndx = shndx;
        }
        if (shndx != 0) continue;              /* 只处理 UNDEF */
        if (!nm || !*nm) continue;
        uint64_t addr = 0;
        if (strcmp(nm, "__ubsan_handle_cfi_check_fail_abort")==0)
            addr = resolve_alias(syms, ns, "__ubsan_handle_cfi_check_fail_abort", "__ubsan_handle_cfi_check_fail");
        else if (strcmp(nm, "__cfi_slowpath")==0)
            addr = resolve_alias(syms, ns, "__cfi_slowpath", "__cfi_slowpath_diag");
        else if (strcmp(nm, "vmalloc")==0)
            addr = resolve_alias(syms, ns, "vmalloc", "vmalloc_noprof");
        else if (strcmp(nm, "commit_creds")==0) {
            addr = resolve_alias(syms, ns, nm, NULL);
            if (!addr) {
                uint64_t slide = 0;
                const char *anchor = "";
                addr = resolve_commit_creds_fallback(syms, ns, vermagic, &slide, &anchor);
                if (addr) {
                    fprintf(stderr, "commit_creds -> anchor %s slide=0x%llx addr=0x%llx\n",
                            anchor, (unsigned long long)slide, (unsigned long long)addr);
                }
            }
        }
        else
            addr = resolve_alias(syms, ns, nm, NULL);

        if (addr) {
            wr16(x+6, 0xfff1);   /* SHN_ABS */
            wr64(x+8, addr);
            patched++;
        } else if (strcmp(nm, "kasan_flag_enabled")==0 && bss_idx >= 0 && bss_size >= 8) {
            /* 内核未开 KASAN：static_key 绑到本 ko 零初始化 .bss 内偏移，
             * 加载后该 word 恒为 0 => KASAN 分支关闭，避免 insmod Unknown symbol。 */
            wr16(x+6, (uint16_t)bss_idx);
            wr64(x+8, 0);
            patched++;
            fprintf(stderr, "kasan_flag_enabled -> .bss zero (KASAN off in kernel)\n");
        } else {
            unresolved++;
            size_t used = strlen(unresolved_names);
            if (used < sizeof(unresolved_names) - 128) {
                if (used) strcat(unresolved_names, ",");
                strcat(unresolved_names, nm);
            }
        }
    }
    fprintf(stderr, "patched=%d\n", patched);
    if (unresolved) fprintf(stderr, "unresolved=%d %s\n", unresolved, unresolved_names);

    /* .modinfo: 替换 vermagic。
     * 【2026-12-26 X50/X60GT 根因】原实现只做原地覆盖，若新 vermagic 长于 ko 内原串
     * （ksu-332-android12-510.ko 原串 "5.10.252-dirty ..." 仅 57 字符，而
     * X50 g4b262e / X60GT g240cf 需要 77 字符），就打印 "vermagic too long, kept original"，
     * 导致 insmod 必然 vermagic mismatch，[6/7] 反复卡死/异常中断。
     * 现在放不下时把整段 .modinfo 追加到文件末尾重建，并把 ELF 节表里的
     * sh_offset / sh_size 指向新位置（内核模块加载器按 sh_offset 读 .modinfo，
     * 其余节不受影响），从而支持任意长度 vermagic。 */
    int mi=-1;
    for (int i=0;i<shnum;i++) {
        const char *sn = (const char *)(buf + shstr_off) + sh[i].name;
        if (strcmp(sn, ".modinfo")==0) { mi=i; break; }
    }
    if (mi>=0) {
        size_t mo=sh[mi].offset, mz=sh[mi].size, pos=mo;
        int found = 0;
        while (pos < mo+mz) {
            const char *e = (const char *)(buf+pos);
            size_t elen = strlen(e);
            if (strncmp(e, "vermagic=", 9)==0) {
                found = 1;
                size_t need = strlen("vermagic=")+strlen(vermagic)+1;
                if (need <= elen+1) {
                    memset(buf+pos, 0, elen+1);
                    snprintf((char*)(buf+pos), elen+1, "vermagic=%s", vermagic);
                } else {
                    size_t new_off = buflen;
                    size_t extra = need + 256;
                    unsigned char *nb = realloc(buf, buflen + extra);
                    if (!nb) {
                        fprintf(stderr, "vermagic too long, kept original (oom)\n");
                    } else {
                        buf = nb;
                        size_t w = new_off, p2 = mo;
                        while (p2 < mo+mz) {
                            const char *e2 = (const char *)(buf+p2);
                            size_t l2 = strlen(e2)+1;
                            if (strncmp(e2, "vermagic=", 9)==0) {
                                int n = snprintf((char*)(buf+w), extra, "vermagic=%s", vermagic);
                                w += (size_t)n + 1;
                            } else {
                                memcpy(buf+w, e2, l2);
                                w += l2;
                            }
                            p2 += l2;
                        }
                        /* .modinfo 节头: sh_offset @+24, sh_size @+32 */
                        wr64(shoff + (size_t)mi*shentsize + 24, new_off);
                        wr64(shoff + (size_t)mi*shentsize + 32, w - new_off);
                        buflen = w;
                        fprintf(stderr, "vermagic relocated to 0x%zx (%zu bytes)\n", new_off, w - new_off);
                    }
                }
                break;
            }
            pos += elen+1;
        }
        if (!found) fprintf(stderr, "vermagic= not found in .modinfo\n");
    }

    /*
     * UAPI patch:
     * do_get_info 里用 mov x8,#5 + movk x8,#6,lsl#32 一次性写 features(5) 和 uapi_version(6)。
     * 把 movk 的 imm16 改成目标 UAPI 即可，ksu_get_info_cmd 在 UAPI4/5/6/7 都是 16 字节，
     * 字段偏移一致，管理器按不同 UAPI 读取也不会错位。
     */
    if (uapi > 0) {
        const uint32_t OLD = 0xf2c000c8u;                 /* movk x8, #6, lsl #32 */
        const uint32_t NEW = 0xf2c00008u | ((uint32_t)uapi << 5);
        size_t begin = 0, end = buflen;
        int precise = 0;
        if (get_info_val && get_info_sz && get_info_shndx < shnum) {
            Shdr ts = sh[get_info_shndx];
            if (get_info_val >= ts.addr && get_info_val - ts.addr < ts.size) {
                begin = (size_t)(ts.offset + (get_info_val - ts.addr));
                end = begin + (size_t)get_info_sz;
                precise = 1;
            }
        }
        size_t hit = (size_t)-1;
        for (size_t p = begin; p + 4 <= end; p += 4) {
            if (rd32(p) == OLD) { hit = p; break; }
        }
        if (hit == (size_t)-1 && precise) {
            /* 符号大小不可靠时，退回整个 .text 搜索；该指令在 ko 中只出现一次 */
            for (int i=0;i<shnum;i++) {
                const char *sn = (const char *)(buf + shstr_off) + sh[i].name;
                if (strcmp(sn, ".text") != 0) continue;
                begin = (size_t)sh[i].offset;
                end = begin + (size_t)sh[i].size;
                for (size_t p = begin; p + 4 <= end; p += 4) {
                    if (rd32(p) == OLD) { hit = p; break; }
                }
                break;
            }
        }
        if (hit != (size_t)-1) {
            wr32(hit, NEW);
            fprintf(stderr, "uapi_patched=1 uapi=%d off=0x%zx\n", uapi, hit);
        } else {
            /* 官方 v3.3.2 android12-5.10 等新 ko 原生即 UAPI7：do_get_info 用
             * mov x8, #0x700000007 (orr x8, xzr, #imm，编码 0xb2000be8) 一次写入。
             * 目标也是 7 时无需改二进制，如实报原生匹配，避免日志误显 uapi_patched=0。 */
            int native_uapi7 = 0;
            for (int i=0;i<shnum && !native_uapi7;i++) {
                const char *sn = (const char *)(buf + shstr_off) + sh[i].name;
                if (strcmp(sn, ".text") != 0) continue;
                size_t t0 = (size_t)sh[i].offset, t1 = t0 + (size_t)sh[i].size;
                for (size_t p = t0; p + 4 <= t1; p += 4) {
                    if (rd32(p) == 0xb2000be8u) { native_uapi7 = 1; break; }
                }
            }
            if (native_uapi7 && uapi == 7) {
                fprintf(stderr, "uapi_patched=1 uapi=%d (native UAPI7, unchanged)\n", uapi);
            } else if (native_uapi7) {
                fprintf(stderr, "uapi_patched=0 native UAPI7 ko, target uapi=%d differs (keep native 7)\n", uapi);
            } else {
                fprintf(stderr, "uapi_patched=0 (movk pattern not found, keep original)\n");
            }
        }
    }

    FILE *fo = fopen(out, "wb");
    if (!fo) { perror("open out.ko"); return 1; }
    fwrite(buf, 1, buflen, fo); fclose(fo);
    fprintf(stderr, "wrote %s (%zu bytes)\n", out, buflen);
    return 0;
}
