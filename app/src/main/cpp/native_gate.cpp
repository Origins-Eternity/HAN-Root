/*
 * HAN Root - native gate
 *
 * 把「免费声明是否弹出」的判断从 Kotlin/smali 下沉到 native，
 * 并在 native 侧完成签名证书 SHA-256 + classes.dex SHA/CRC 完整性比对。
 * 校验失败时静默跳过 Root 流程，不弹任何提示、不写敏感日志。
 *
 * 所有解析纯 C 实现（不依赖 Java API），Hook Java 层无法绕过。
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <zlib.h>
#include "gate_hashes.h"

/* ---------------- SHA-256（公版实现） ---------------- */
typedef struct { uint32_t h[8]; uint64_t len; uint8_t buf[64]; size_t buflen; } sha256_ctx;

static const uint32_t K256[64] = {
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2
};
#define ROTR(x,n) (((x)>>(n))|((x)<<(32-(n))))
static void sha256_block(sha256_ctx *c, const uint8_t *p) {
    uint32_t w[64], a,b,cc,d,e,f,g,h,t1,t2;
    for (int i=0;i<16;i++) w[i]=((uint32_t)p[i*4]<<24)|((uint32_t)p[i*4+1]<<16)|((uint32_t)p[i*4+2]<<8)|p[i*4+3];
    for (int i=16;i<64;i++) {
        uint32_t s0=ROTR(w[i-15],7)^ROTR(w[i-15],18)^(w[i-15]>>3);
        uint32_t s1=ROTR(w[i-2],17)^ROTR(w[i-2],19)^(w[i-2]>>10);
        w[i]=w[i-16]+s0+w[i-7]+s1;
    }
    a=c->h[0];b=c->h[1];cc=c->h[2];d=c->h[3];e=c->h[4];f=c->h[5];g=c->h[6];h=c->h[7];
    for (int i=0;i<64;i++) {
        uint32_t S1=ROTR(e,6)^ROTR(e,11)^ROTR(e,25);
        uint32_t ch=(e&f)^((~e)&g);
        t1=h+S1+ch+K256[i]+w[i];
        uint32_t S0=ROTR(a,2)^ROTR(a,13)^ROTR(a,22);
        uint32_t maj=(a&b)^(a&cc)^(b&cc);
        t2=S0+maj;
        h=g;g=f;f=e;e=d+t1;d=cc;cc=b;b=a;a=t1+t2;
    }
    c->h[0]+=a;c->h[1]+=b;c->h[2]+=cc;c->h[3]+=d;c->h[4]+=e;c->h[5]+=f;c->h[6]+=g;c->h[7]+=h;
}
static void sha256_init(sha256_ctx *c) {
    static const uint32_t iv[8]={0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19};
    memcpy(c->h,iv,sizeof(iv)); c->len=0; c->buflen=0;
}
static void sha256_update(sha256_ctx *c, const uint8_t *p, size_t n) {
    c->len+=n;
    while (n) {
        size_t take=64-c->buflen; if (take>n) take=n;
        memcpy(c->buf+c->buflen,p,take); c->buflen+=take; p+=take; n-=take;
        if (c->buflen==64) { sha256_block(c,c->buf); c->buflen=0; }
    }
}
static void sha256_final(sha256_ctx *c, uint8_t out[32]) {
    uint64_t bits=c->len*8;
    uint8_t pad=0x80, zero=0;
    sha256_update(c,&pad,1);
    while (c->buflen!=56) sha256_update(c,&zero,1);
    uint8_t tail[8];
    for (int i=0;i<8;i++) tail[i]=(uint8_t)(bits>>(56-8*i));
    sha256_update(c,tail,8);
    for (int i=0;i<8;i++) { out[i*4]=(uint8_t)(c->h[i]>>24); out[i*4+1]=(uint8_t)(c->h[i]>>16); out[i*4+2]=(uint8_t)(c->h[i]>>8); out[i*4+3]=(uint8_t)c->h[i]; }
}
static void sha256_bytes(const uint8_t *p, size_t n, uint8_t out[32]) {
    sha256_ctx c; sha256_init(&c); sha256_update(&c,p,n); sha256_final(&c,out);
}
static int hex_equals(const char *hex, const uint8_t *raw, size_t rawlen) {
    static const char *d="0123456789abcdef";
    if (!hex) return 0;
    for (size_t i=0;i<rawlen;i++) {
        char a=(char)(raw[i]>>4), b=(char)(raw[i]&15);
        if (hex[i*2]!=d[a] || hex[i*2+1]!=d[b]) return 0;
    }
    return hex[rawlen*2]=='\0';
}

/* ---------------- 小端读取 ---------------- */
static uint16_t rd16(const uint8_t *p){ return (uint16_t)(p[0]|((uint16_t)p[1]<<8)); }
static uint32_t rd32(const uint8_t *p){ return (uint32_t)p[0]|((uint32_t)p[1]<<8)|((uint32_t)p[2]<<16)|((uint32_t)p[3]<<24); }
static uint64_t rd64(const uint8_t *p){ return (uint64_t)rd32(p)|((uint64_t)rd32(p+4)<<32); }

/* ---------------- 读整个 APK ---------------- */
static uint8_t *read_apk(const char *path, size_t *out_len) {
    FILE *f=fopen(path,"rb"); if (!f) return NULL;
    if (fseek(f,0,SEEK_END)!=0) { fclose(f); return NULL; }
    long sz=ftell(f); if (sz<=0 || fseek(f,0,SEEK_SET)!=0) { fclose(f); return NULL; }
    uint8_t *buf=(uint8_t*)malloc((size_t)sz);
    if (!buf) { fclose(f); return NULL; }
    if (fread(buf,1,(size_t)sz,f)!=(size_t)sz) { free(buf); fclose(f); return NULL; }
    fclose(f); *out_len=(size_t)sz; return buf;
}

/* ---------------- 定位 EOCD ---------------- */
static long find_eocd(const uint8_t *d, size_t n) {
    if (n<22) return -1;
    size_t start=n-22, floor=(n>66000)?(n-66000):0;
    for (size_t i=start;;i--) {
        if (d[i]==0x50&&d[i+1]==0x4b&&d[i+2]==0x05&&d[i+3]==0x06) return (long)i;
        if (i==floor) break;
    }
    return -1;
}

/* ---------------- 签名证书 SHA-256 校验（APK Signing Block v2/v3） ---------------- */
static int verify_signature(const uint8_t *d, size_t n) {
    long eocd=find_eocd(d,n); if (eocd<0) return 0;
    uint32_t cdoff=rd32(d+eocd+16);
    if (cdoff<32 || (size_t)cdoff>n-22) return 0;
    /* APK Sig Block 尾部 magic + size */
    if (memcmp(d+cdoff-16,"APK Sig Block 42",16)!=0) return 0;
    uint64_t blocksz=rd64(d+cdoff-24);
    if (blocksz<24 || blocksz>(uint64_t)cdoff-8) return 0;
    uint64_t p=(uint64_t)cdoff-blocksz;   /* 跳过首个 size 字段，指向第一对 ID/value */
    uint64_t pend=(uint64_t)cdoff-24;
    uint8_t certsha[32];
    while (p+12<=pend && p+12<=n) {
        uint64_t pairlen=rd64(d+p); p+=8;
        if (pairlen<4 || pairlen>pend-p) break;
        uint32_t id=rd32(d+p); p+=4;
        const uint8_t *val=d+p;
        size_t vlen=(size_t)(pairlen-4);
        if (id==0x7109871aU || id==0xf05368c0U) { /* v2 / v3 */
            if (vlen>=4) {
                uint32_t seqLen=rd32(val);
                if (seqLen<=vlen-4) {
                    uint32_t q=4, seqEnd=4+seqLen;
                    while (q+4<=seqEnd) {
                        uint32_t slen=rd32(val+q); q+=4;
                        if (slen==0 || slen>seqEnd-q) break;
                        const uint8_t *signer=val+q; q+=slen;
                        if (slen<4) continue;
                        uint32_t sdLen=rd32(signer);
                        if (sdLen<4 || sdLen>slen-4) continue;
                        const uint8_t *sd=signer+4;      /* signed data */
                        uint32_t dpLen=rd32(sd);
                        if (dpLen>sdLen-4) continue;
                        uint32_t cp=4+dpLen;             /* certificates offset */
                        if (cp+4>sdLen) continue;
                        uint32_t certsLen=rd32(sd+cp); cp+=4;
                        if (certsLen<4 || certsLen>sdLen-cp) continue;
                        uint32_t certLen=rd32(sd+cp); cp+=4;
                        if (certLen==0 || certLen>certsLen-4) continue;
                        sha256_bytes(sd+cp,certLen,certsha);
                        if (hex_equals(GATE_CERT_SHA256,certsha,32)) return 1;
                    }
                }
            }
        }
        p+=pairlen;
    }
    return 0;
}

/* ---------------- 在 ZIP 中找到指定文件的压缩数据 ---------------- */
typedef struct { int method; uint32_t csize, usize; const uint8_t *data; } zip_entry;
static int find_zip_entry(const uint8_t *d, size_t n, const char *name, zip_entry *out) {
    long eocd=find_eocd(d,n); if (eocd<0) return 0;
    uint32_t cdoff=rd32(d+eocd+16), total=rd16(d+eocd+10);
    if ((size_t)cdoff>n) return 0;
    size_t nameLen=strlen(name);
    uint32_t p=cdoff;
    for (uint32_t i=0;i<total;i++) {
        if (p+46>n || rd32(d+p)!=0x02014b50U) break;
        uint16_t method=(uint16_t)rd16(d+p+10);
        uint32_t csize=rd32(d+p+20), usize=rd32(d+p+24);
        uint16_t nl=(uint16_t)rd16(d+p+28), el=(uint16_t)rd16(d+p+30), cl=(uint16_t)rd16(d+p+32);
        uint32_t loff=rd32(d+p+42);
        if (p+46+nl<=n && nl==nameLen && memcmp(d+p+46,name,nameLen)==0) {
            if (loff+30>n || rd32(d+loff)!=0x04034b50U) return 0;
            uint16_t lnl=(uint16_t)rd16(d+loff+26), lel=(uint16_t)rd16(d+loff+28);
            size_t dataOff=(size_t)loff+30+lnl+lel;
            if (dataOff+csize>n) return 0;
            out->method=method; out->csize=csize; out->usize=usize; out->data=d+dataOff;
            return 1;
        }
        p+=46+(uint32_t)nl+el+cl;
    }
    return 0;
}

/* ---------------- classes.dex SHA-256 / CRC32 校验 ---------------- */
static int verify_dex(const uint8_t *d, size_t n) {
    zip_entry e;
    if (!find_zip_entry(d,n,"classes.dex",&e)) return 0;
    uint8_t *plain=NULL;
    const uint8_t *src=e.data; size_t len=e.csize;
    if (e.method==8) { /* deflate */
        plain=(uint8_t*)malloc(e.usize?e.usize:1);
        if (!plain) return 0;
        z_stream zs; memset(&zs,0,sizeof(zs));
        if (inflateInit2(&zs,-MAX_WBITS)!=Z_OK) { free(plain); return 0; }
        zs.next_in=(Bytef*)e.data; zs.avail_in=e.csize;
        zs.next_out=plain; zs.avail_out=e.usize;
        int r=inflate(&zs,Z_FINISH);
        inflateEnd(&zs);
        if (r!=Z_STREAM_END || zs.total_out!=e.usize) { free(plain); return 0; }
        src=plain; len=e.usize;
    } else if (e.method!=0) { return 0; }
    uint8_t digest[32];
    sha256_bytes(src,len,digest);
    uint32_t crc=(uint32_t)crc32(0L,src,(uInt)len);
    if (plain) free(plain);
    return hex_equals(GATE_DEX_SHA256,digest,32) && crc==GATE_DEX_CRC32;
}

/* ---------------- 标记文件：句柄式，不暴露明文布尔 ---------------- */
static char *marker_token(JNIEnv *env, jstring filesDir, jstring seed) {
    const char *dir=env->GetStringUTFChars(filesDir,NULL);
    const char *sd=env->GetStringUTFChars(seed,NULL);
    if (!dir||!sd) { if(dir)env->ReleaseStringUTFChars(filesDir,dir); if(sd)env->ReleaseStringUTFChars(seed,sd); return NULL; }
    char path[1024];
    snprintf(path,sizeof(path),"%s/.hanroot_gate",dir);
    /* token = SHA256("HANROOT-NOTICE|" + seed) 前 32 位十六进制 */
    char input[2048];
    snprintf(input,sizeof(input),"HANROOT-NOTICE|%s",sd);
    uint8_t digest[32]; sha256_bytes((const uint8_t*)input,strlen(input),digest);
    static const char *hexd="0123456789abcdef";
    char token[65];
    for (int i=0;i<32;i++) { token[i*2]=hexd[digest[i]>>4]; token[i*2+1]=hexd[digest[i]&15]; }
    token[64]='\0';
    env->ReleaseStringUTFChars(filesDir,dir);
    env->ReleaseStringUTFChars(seed,sd);
    char *out=(char*)malloc(strlen(path)+1);
    if (out) strcpy(out,path);
    /* 把 token 拼进返回缓冲：path\0token\0 */
    size_t need=strlen(path)+1+65;
    char *buf=(char*)malloc(need);
    if (buf) { snprintf(buf,need,"%s|%s",path,token); }
    free(out);
    return buf;
}

/* ---------------- JNI 导出 ---------------- */
extern "C" {

/* 是否应展示免费声明：判断在 native 完成，仅回调 runnable，不返回布尔 */
JNIEXPORT void JNICALL
Java_com_sunday_hanroot_NativeGate_maybeShowNotice(JNIEnv *env, jclass, jstring filesDir, jstring seed, jboolean legacyShown, jobject onShow) {
    char *spec=marker_token(env,filesDir,seed);
    if (!spec) return;
    char *sep=strchr(spec,'|');
    if (!sep) { free(spec); return; }
    *sep='\0';
    const char *path=spec, *token=sep+1;
    int show=1;
    FILE *f=fopen(path,"rb");
    if (f) {
        char got[128]={0};
        if (fread(got,1,sizeof(got)-1,f)>0 && strncmp(got,token,64)==0) show=0;
        fclose(f);
    }
    /* 兼容旧版：SharedPreferences 的 free_notice_shown 已为 true 时静默迁移标记 */
    if (show && legacyShown==JNI_TRUE) {
        FILE *w=fopen(path,"wb");
        if (w) { fwrite(token,1,strlen(token),w); fclose(w); show=0; }
    }
    free(spec);
    if (show && onShow) {
        jclass rc=env->GetObjectClass(onShow);
        jmethodID run=env->GetMethodID(rc,"run","()V");
        if (run) env->CallVoidMethod(onShow,run);
    }
}

/* 写入「不再提示」标记 */
JNIEXPORT void JNICALL
Java_com_sunday_hanroot_NativeGate_markNoticeShown(JNIEnv *env, jclass, jstring filesDir, jstring seed) {
    char *spec=marker_token(env,filesDir,seed);
    if (!spec) return;
    char *sep=strchr(spec,'|');
    if (!sep) { free(spec); return; }
    *sep='\0';
    FILE *f=fopen(spec,"wb");
    if (f) { fwrite(sep+1,1,strlen(sep+1),f); fclose(f); }
    free(spec);
}

/* 完整性闸门：通过才回调 runnable，失败静默无痕 */
JNIEXPORT void JNICALL
Java_com_sunday_hanroot_NativeGate_runGuarded(JNIEnv *env, jclass, jstring apkPath, jobject onPass) {
    const char *path=env->GetStringUTFChars(apkPath,NULL);
    if (!path) return;
    size_t n=0;
    uint8_t *apk=read_apk(path,&n);
    env->ReleaseStringUTFChars(apkPath,path);
    if (!apk) return;
    int ok=verify_signature(apk,n) && verify_dex(apk,n);
    free(apk);
    if (ok && onPass) {
        jclass rc=env->GetObjectClass(onPass);
        jmethodID run=env->GetMethodID(rc,"run","()V");
        if (run) env->CallVoidMethod(onPass,run);
    }
}

} /* extern "C" */
