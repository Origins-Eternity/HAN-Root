/*
 * ko_patch.c — 静态可执行文件
 * 把 KernelSU ko 的 UND 符号按本次开机的 /proc/kallsyms 重定位为 SHN_ABS 绝对地址，
 * alias ubsan 符号，改 vermagic；并可按当前管理器把 get_info 报告的 UAPI 版本改成
 * 4/5/6/7，避免“请更新内核 / 识别不到管理器”的 UAPI 不匹配。
 *
 * 用法: ko_patch <in.ko> <out.ko> <ks.txt> [vermagic] [uapi]
 *   ks.txt 每行格式: "<addr> <type> <name>"  (即 /proc/kallsyms)
 *   uapi 省略时保持 ko 原值（当前内置 ko 为 6）。
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#define DEFAULT_VERMAGIC "5.15.194-android13-8-gd1cdcc28f0f7 SMP preempt mod_unload modversions aarch64"
#define DEFAULT_UAPI 6

typedef struct { char *name; uint64_t addr; } Sym;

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
        n++;
    }
    fclose(f);
    *out_n = n;
    return arr;
}

static uint64_t find_sym(Sym *s, int n, const char *name) {
    /* 线性查找足够（约 58 万行，patch 约 200 个符号，可接受；如需更快可排序） */
    for (int i=0;i<n;i++) if (strcmp(s[i].name, name)==0) return s[i].addr;
    return 0;
}

static uint64_t find_or_alias(Sym *s, int n, const char *name, const char *alias) {
    uint64_t a = find_sym(s, n, name);
    if (a) return a;
    if (alias) return find_sym(s, n, alias);
    return 0;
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
    const char *shstrtab = (const char *)(buf + shstr.offset);

    /* .symtab (type==2) */
    int si=-1;
    for (int i=0;i<shnum;i++) if (sh[i].type==2) { si=i; break; }
    if (si<0) { fprintf(stderr,"no symtab\n"); return 1; }
    Shdr symsec = sh[si];
    size_t strtab_off = sh[symsec.link].offset;
    size_t nentries = symsec.size / 24;

    int patched=0;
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
            addr = find_sym(syms, ns, "__ubsan_handle_cfi_check_fail");
        else
            addr = find_sym(syms, ns, nm);
        if (addr) {
            wr16(x+6, 0xfff1);   /* SHN_ABS */
            wr64(x+8, addr);
            patched++;
        }
    }
    fprintf(stderr, "patched=%d\n", patched);

    /* .modinfo: 替换 vermagic (原地覆盖，新串不大于旧串) */
    int mi=-1;
    for (int i=0;i<shnum;i++) {
        const char *sn = shstrtab + sh[i].name;
        if (strcmp(sn, ".modinfo")==0) { mi=i; break; }
    }
    if (mi>=0) {
        size_t mo=sh[mi].offset, mz=sh[mi].size, pos=mo;
        while (pos < mo+mz) {
            const char *e = (const char *)(buf+pos);
            size_t elen = strlen(e);
            if (strncmp(e, "vermagic=", 9)==0) {
                size_t need = strlen("vermagic=")+strlen(vermagic)+1;
                if (need <= elen+1) {
                    memset(buf+pos, 0, elen+1);
                    snprintf((char*)(buf+pos), elen+1, "vermagic=%s", vermagic);
                } else {
                    fprintf(stderr, "vermagic too long, kept original\n");
                }
                break;
            }
            pos += elen+1;
        }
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
                const char *sn = shstrtab + sh[i].name;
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
                const char *sn = shstrtab + sh[i].name;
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
