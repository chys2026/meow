/*
 * guard_run.c —— 端内 Guard 壳载荷解密器（Unicorn TCI 解释执行，无 JIT）
 *
 * 背景
 * ----
 * 猫窝的 Guard 加密源包（wexguard / ftyguard）本质是：
 *   classes.dex 明文壳 + assets/xxxguard_v7|v8.so（ARM，OLLVM）+ assets/xxxyinidie.guard（1MB 密文）
 * 壳的 native 例程（JNI_OnLoad 里 RegisterNatives 注册的 getLoader）把 .guard 还原成
 * 明文载荷 zip，写到 Context.getCacheDir()/sharedb/config.db。
 *
 * PC/Docker 端用 unidbg 模拟 Android 跑这个 .so。iOS 没有 fork/exec，也拿不到 JIT，
 * 所以这里用 fork 出来的 Unicorn「TCI 解释模式」自己跑一遍，并且不实现整个 Dalvik，
 * 只实现这个 .so 真正用到的那一层 JNI（21 个）与 13 个 libc 符号 —— 面是静态数出来的，
 * 不是猜的。
 *
 * 设计要点
 * ----
 * 1) 不链接真 JVM：JNIEnv 是一张自己填的函数指针表，每个表项指向 STUB 页里独一无二
 *    的地址；命中 STUB 页即回调到 C，`x0` 写返回值、`PC = LR` 返回。这样 .so 里的
 *    `blr` 调用不需要任何指令改写。
 * 2) Java 对象是"句柄"：句柄表里记类型与负载（File 路径、InputStream/OutputStream、
 *    字符串、byte[]、Class、MethodID），全部映射到宿主真实文件系统 —— 与 unidbg 的
 *    AbstractJni 覆盖集一一对应，语义按 JVM 端 GuardShellMain 的注释对齐
 *    （例如 setWritable 必须成功返回 true，否则壳把"写入校验失败"当结论）。
 * 3) 产物口径与 JVM 端一致：壳写 sharedb/config.db（或 config.jar），
 *    delete() 之前先备份 .saved —— 直接照搬 JVM 端的救命补丁。
 *
 * 平台
 * ----
 * 只依赖 unicorn 与 libc。iOS / macOS 同一份代码；iPhone 上不 map 任何可执行页。
 */

#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <errno.h>
#include <sys/stat.h>
#include <sys/types.h>

#include <unicorn/unicorn.h>

#if defined(__APPLE__)
#include <unistd.h>
#include <dirent.h>
#endif

#ifndef PATH_MAX
#define PATH_MAX 1024
#endif

/* ---------------------------------------------------------------- 常量 */

#define STUB_BASE      0x50000000ULL
#define STUB_STRIDE    16ULL
#define STUB_COUNT     1024
#define HALT_ADDR      (STUB_BASE + STUB_STRIDE * (STUB_COUNT - 1))

#define ENV_TABLE      0x60000000ULL   /* JNINativeInterface 函数表 */
#define ENV_CELL       0x60010000ULL   /* 存放表指针的那格（真正的 JNIEnv*） */
#define VM_TABLE       0x60020000ULL   /* JNIInvokeInterface 函数表 */
#define VM_CELL        0x60030000ULL
#define JNI_LEN        234

#define HANDLE_BASE    0x90000000ULL
#define HANDLE_STRIDE  8ULL
#define HANDLE_MAX     4096

#define HEAP_BASE      0x71000000ULL
#define HEAP_MAX       (48ULL << 20)
#define STACK_TOP      0x7f000000ULL
#define STACK_SIZE     (2ULL << 20)
#define TLS_BASE       0x7e000000ULL

#define KIND_JNI       0
#define KIND_LIBC      1
#define KIND_VM        2

/* libc 符号在 STUB 页里的槽位（KIND_LIBC 的 sub） */
enum {
    L_MALLOC = 0, L_FREE, L_STRLEN, L_STRCPY, L_STRDUP, L_STRSTR, L_ATOI,
    L_TIME, L_LOCALTIME, L_STRFTIME, L_STACKCHK, L_ATEXIT, L_ATFINAL, L_COUNT
};

static const char *LIBC_NAMES[L_COUNT] = {
    "malloc", "free", "strlen", "strcpy", "strdup", "strstr", "atoi",
    "time", "localtime", "strftime", "__stack_chk_fail", "__cxa_atexit",
    "__cxa_finalize"
};

/* JNI 表索引（取自真实 jni.h，见 tmp/aiwex-guard/jniidx3.py） */
enum {
    J_GetVersion = 4, J_DefineClass = 5, J_FindClass = 6,
    J_GetSuperclass = 10, J_IsAssignableFrom = 11,
    J_Throw = 13, J_ThrowNew = 14, J_ExceptionOccurred = 15,
    J_ExceptionDescribe = 16, J_ExceptionClear = 17, J_FatalError = 18,
    J_PushLocalFrame = 19, J_PopLocalFrame = 20,
    J_NewGlobalRef = 21, J_DeleteGlobalRef = 22, J_DeleteLocalRef = 23,
    J_IsSameObject = 24, J_NewLocalRef = 25, J_EnsureLocalCapacity = 26,
    J_AllocObject = 27, J_NewObject = 28,
    J_GetObjectClass = 31, J_IsInstanceOf = 32, J_GetMethodID = 33,
    J_CallObjectMethod = 34, J_CallBooleanMethod = 37, J_CallIntMethod = 49,
    J_CallLongMethodV = 53, J_CallVoidMethod = 61,
    J_GetFieldID = 94, J_GetObjectField = 95, J_GetIntField = 100,
    J_GetStaticMethodID = 113, J_CallStaticObjectMethod = 114,
    J_CallStaticVoidMethod = 141,
    J_NewString = 163, J_GetStringLength = 164,
    J_NewStringUTF = 167, J_GetStringUTFLength = 168,
    J_GetStringUTFChars = 169, J_ReleaseStringUTFChars = 170,
    J_GetArrayLength = 171, J_NewObjectArray = 172,
    J_GetObjectArrayElement = 173, J_SetObjectArrayElement = 174,
    J_NewByteArray = 176,
    J_GetByteArrayElements = 184, J_ReleaseByteArrayElements = 192,
    J_GetByteArrayRegion = 200, J_SetByteArrayRegion = 208,
    J_RegisterNatives = 215, J_GetJavaVM = 219,
    J_ExceptionCheck = 228, J_GetDirectBufferAddress = 230,
    J_GetDirectBufferCapacity = 231
};

/* JNIInvokeInterface（JavaVM） */
enum { V_Destroy = 3, V_Attach = 4, V_Detach = 5, V_GetEnv = 6, V_AttachAsDaemon = 7 };

/* ---------------------------------------------------------------- 状态 */

static uc_engine *g_uc;
static uint64_t g_bias;
static int g_verbose;
static FILE *g_log;
static const char *g_workdir;

/* 句柄表 */
enum {
    HT_NONE = 0, HT_STRING, HT_CLASS, HT_METHOD, HT_FIELD,
    HT_FILE, HT_FIS, HT_FOS, HT_BAIS, HT_ARRAY, HT_CLASSLOADER, HT_CONTEXT, HT_OPAQUE
};

typedef struct {
    int type;
    char *text;      /* 字符串内容 / 类名 / 方法名 */
    char *sig;       /* 方法签名 */
    char *owner;     /* 所属类名 */
    char path[PATH_MAX];
    FILE *fp;
    unsigned char *buf;
    size_t len;
    size_t pos;
    uint64_t guest;  /* 数组数据在 guest 内存里的地址 */
    size_t glen;     /* 数组长度 */
} HEnt;

static HEnt g_handles[HANDLE_MAX];
static int g_handle_next = 1;

/* guest 堆 */
static uint64_t g_heap_ptr;
static uint64_t g_heap_end;

/* 注册的 native 方法 */
typedef struct { char name[96]; char sig[192]; uint64_t fn; } Native;
static Native g_natives[16];
static int g_native_count;

/* JNI_OnLoad 的返回值与 getLoader 的结果 */
static int g_jni_onload_ok;

static void vlog(const char *fmt, ...);

/* 从 .dynsym 取符号名 / 符号值（供 GLOB_DAT/JUMP_SLOT 与入口查找用） */
const char *elf_symbol_name(const unsigned char *img, size_t size, uint64_t phoff,
                            uint16_t phentsize, uint16_t phnum, uint32_t idx);
int elf_symbol_value(const unsigned char *img, size_t size, uint64_t phoff,
                     uint16_t phentsize, uint16_t phnum, const char *want, uint64_t *value);
int elf_symbol_st(const unsigned char *img, size_t size, uint64_t phoff,
                  uint16_t phentsize, uint16_t phnum, uint32_t idx,
                  const char **name_out, uint64_t *value_out);

static void logf_(const char *fmt, ...)
{
    va_list ap;
    va_start(ap, fmt);
    if (g_log) {
        vfprintf(g_log, fmt, ap);
        fputc('\n', g_log);
        fflush(g_log);
    } else {
        vfprintf(stderr, fmt, ap);
        fputc('\n', stderr);
    }
    va_end(ap);
}

/* ---------------------------------------------------------------- 工具 */

static void vlog(const char *fmt, ...)
{
    if (!g_verbose) return;
    FILE *out = g_log ? g_log : stderr;
    va_list ap;
    va_start(ap, fmt);
    vfprintf(out, fmt, ap);
    va_end(ap);
    fputc('\n', out);
    fflush(out);
}

static uint64_t rd_reg(uc_engine *uc, int reg)
{
    uint64_t v = 0;
    uc_reg_read(uc, reg, &v);
    return v;
}

static void wr_reg(uc_engine *uc, int reg, uint64_t v)
{
    uc_reg_write(uc, reg, &v);
}

static int guest_read(uint64_t addr, void *dst, size_t len)
{
    if (len == 0) return 0;
    return uc_mem_read(g_uc, addr, dst, len) == UC_ERR_OK ? 0 : -1;
}

static int guest_write(uint64_t addr, const void *src, size_t len)
{
    if (len == 0) return 0;
    return uc_mem_write(g_uc, addr, src, len) == UC_ERR_OK ? 0 : -1;
}

static uint32_t guest_u32(uint64_t addr)
{
    uint32_t v = 0;
    guest_read(addr, &v, 4);
    return v;
}

/* 读 guest 侧 C 字符串（最多 4096 字节） */
static char *guest_str(uint64_t addr)
{
    if (addr == 0) return NULL;
    char *out = (char *)calloc(1, 4097);
    if (!out) return NULL;
    for (size_t i = 0; i < 4096; i++) {
        uint8_t c = 0;
        if (guest_read(addr + i, &c, 1) != 0) { out[i] = '\0'; return out; }
        out[i] = (char)c;
        if (c == 0) return out;
    }
    out[4096] = '\0';
    return out;
}

/* 把字节写进 guest 堆，返回 guest 地址 */
static uint64_t heap_alloc(size_t len, size_t align)
{
    if (align < 8) align = 8;
    uint64_t p = (g_heap_ptr + align - 1) & ~(uint64_t)(align - 1);
    if (p + len > g_heap_end) {
        logf_("[guard] guest heap exhausted (need %zu)", len);
        return 0;
    }
    g_heap_ptr = p + len;
    /* 清零，模拟 bss/新分配 */
    if (len > 0) {
        unsigned char *zero = (unsigned char *)calloc(1, len);
        if (zero) {
            uc_mem_write(g_uc, p, zero, len);
            free(zero);
        }
    }
    return p;
}

static uint64_t heap_write(const void *src, size_t len)
{
    uint64_t p = heap_alloc(len, 8);
    if (p == 0) return 0;
    if (len) guest_write(p, src, len);
    return p;
}

static uint64_t heap_str(const char *s)
{
    if (!s) return 0;
    return heap_write(s, strlen(s) + 1);
}

/* ---------------------------------------------------------------- 句柄 */

static uint64_t handle_new(int type)
{
    if (g_handle_next >= HANDLE_MAX) {
        logf_("[guard] handle table full");
        return 0;
    }
    int i = g_handle_next++;
    memset(&g_handles[i], 0, sizeof(HEnt));
    g_handles[i].type = type;
    return HANDLE_BASE + (uint64_t)i * HANDLE_STRIDE;
}

static int handle_index(uint64_t h)
{
    if (h < HANDLE_BASE) return -1;
    uint64_t d = h - HANDLE_BASE;
    if (d % HANDLE_STRIDE) return -1;
    int i = (int)(d / HANDLE_STRIDE);
    if (i <= 0 || i >= g_handle_next) return -1;
    return i;
}

static HEnt *handle_get(uint64_t h)
{
    int i = handle_index(h);
    return i < 0 ? NULL : &g_handles[i];
}

/*
 * ★ byte[] 在真机 JNI 里是裸指针，但我们 NewByteArray 返回的是句柄。
 *   凡是把 byte[] 当内存地址用的地方（InputStream.read / OutputStream.write /
 *   GetByteArrayRegion）都必须先过这一层，否则壳读到的 .guard 全是空的。
 */
static uint64_t resolve_bytes(uint64_t a)
{
    if (a >= HANDLE_BASE && a < HANDLE_BASE + (uint64_t)HANDLE_MAX * HANDLE_STRIDE) {
        HEnt *e = handle_get(a);
        if (e && e->type == HT_ARRAY) return e->guest;
    }
    return a;
}

static uint64_t handle_string(const char *s)
{
    if (!s) return 0;
    uint64_t h = handle_new(HT_STRING);
    HEnt *e = handle_get(h);
    if (e) e->text = strdup(s);
    return h;
}

static const char *handle_text(uint64_t h)
{
    HEnt *e = handle_get(h);
    return e ? e->text : NULL;
}

static uint64_t handle_class(const char *name)
{
    uint64_t h = handle_new(HT_CLASS);
    HEnt *e = handle_get(h);
    if (e) e->text = strdup(name ? name : "?");
    return h;
}

static uint64_t handle_method(const char *owner, const char *name, const char *sig, int is_field)
{
    uint64_t h = handle_new(is_field ? HT_FIELD : HT_METHOD);
    HEnt *e = handle_get(h);
    if (e) {
        e->owner = strdup(owner ? owner : "?");
        e->text = strdup(name ? name : "?");
        e->sig = strdup(sig ? sig : "?");
    }
    return h;
}

/* ---------------------------------------------------------------- STUB 分派 */

/*
 * ★ 槽位编码：每个 kind 留 300 个槽。曾经用 200，而 JNI 有 234 项，
 *   索引 >=200 的（RegisterNatives/ExceptionCheck/GetJavaVM…）会被算成 libc，
 *   表现是 JNI_OnLoad 一路成功却一个 native 都没注册。
 */
#define STUB_STRIDE_PER_KIND 300
static uint64_t stub_addr(int kind, int sub)
{
    int idx = kind * STUB_STRIDE_PER_KIND + sub;
    return STUB_BASE + (uint64_t)idx * STUB_STRIDE;
}

static int stub_decode(uint64_t addr, int *kind, int *sub)
{
    if (addr < STUB_BASE) return -1;
    uint64_t d = addr - STUB_BASE;
    if (d % STUB_STRIDE) return -1;
    uint64_t idx = d / STUB_STRIDE;
    *kind = (int)(idx / STUB_STRIDE_PER_KIND);
    *sub = (int)(idx % STUB_STRIDE_PER_KIND);
    return 0;
}

/* ---------------------------------------------------------------- 宿主文件系统 */

static void ensure_dir(const char *path)
{
    char tmp[PATH_MAX];
    snprintf(tmp, sizeof(tmp), "%s", path);
    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            mkdir(tmp, 0755);
            *p = '/';
        }
    }
    mkdir(tmp, 0755);
}

static int file_exists(const char *p)
{
    struct stat st;
    return stat(p, &st) == 0;
}

static long file_size(const char *p)
{
    struct stat st;
    if (stat(p, &st) != 0) return -1;
    return (long)st.st_size;
}

/* 目录 path 下的 name 拼成绝对路径 */
static void join_path(char *dst, size_t cap, const char *dir, const char *name)
{
    if (!name) { snprintf(dst, cap, "%s", dir ? dir : ""); return; }
    if (name[0] == '/') { snprintf(dst, cap, "%s", name); return; }
    snprintf(dst, cap, "%s/%s", dir ? dir : "", name);
}

/* ---------------------------------------------------------------- JNI 实现 */

static uint64_t g_classloader;
static uint64_t g_context;

/* 从一个 jobject 句柄取文件路径（File 对象） */
static const char *file_path_of(uint64_t h)
{
    HEnt *e = handle_get(h);
    if (!e) return NULL;
    return e->path[0] ? e->path : NULL;
}

static uint64_t open_fis(const char *path)
{
    FILE *fp = fopen(path, "rb");
    if (!fp) { vlog("[jni] FileInputStream open failed: %s", path); return 0; }
    uint64_t h = handle_new(HT_FIS);
    HEnt *e = handle_get(h);
    if (e) { e->fp = fp; snprintf(e->path, sizeof(e->path), "%s", path); }
    return h;
}

static uint64_t open_fos(const char *path)
{
    /*
     * ★ 只对父目录 ensure_dir：早先传了整个文件路径，直接把 config.db 建成了目录，
     *   紧接着的 fopen(...,"wb") 就报 EISDIR。
     */
    {
        char dir[PATH_MAX];
        snprintf(dir, sizeof(dir), "%s", path);
        char *slash = strrchr(dir, '/');
        if (slash && slash != dir) { *slash = '\0'; ensure_dir(dir); }
    }
    FILE *fp = fopen(path, "wb");
    if (!fp) { vlog("[jni] FileOutputStream open failed: %s (%s)", path, strerror(errno)); return 0; }
    uint64_t h = handle_new(HT_FOS);
    HEnt *e = handle_get(h);
    if (e) { e->fp = fp; snprintf(e->path, sizeof(e->path), "%s", path); }
    return h;
}

/* .guard 内容缓冲（ClassLoader.getResourceAsStream 用） */
static unsigned char *g_guard;
static size_t g_guard_len;

static uint64_t open_bais(const unsigned char *data, size_t len)
{
    uint64_t h = handle_new(HT_BAIS);
    HEnt *e = handle_get(h);
    if (e) {
        e->buf = (unsigned char *)data;   /* 不拥有 */
        e->len = len;
        e->pos = 0;
    }
    return h;
}

static uint64_t object_new(const char *cls, const char *sig, uint64_t a0, uint64_t a1)
{
    (void)sig;
    if (!cls) return 0;
    if (strcmp(cls, "java/io/File") == 0) {
        char path[PATH_MAX];
        /*
         * ★ 第一个实参可能是 File（new File(dir, "x")），那时 handle_text() 取不到字符串，
         *   必须回落到 file_path_of()，否则子路径会丢掉父目录，全部落在 CWD 上。
         */
        const char *s0 = handle_text(a0);
        if (!s0) s0 = file_path_of(a0);
        const char *s1 = handle_text(a1);
        if (!s1) s1 = file_path_of(a1);
        if (s0 && s1) join_path(path, sizeof(path), s0, s1);
        else if (s1) snprintf(path, sizeof(path), "%s", s1);
        else if (s0) snprintf(path, sizeof(path), "%s", s0);
        else return 0;
        uint64_t h = handle_new(HT_FILE);
        HEnt *e = handle_get(h);
        if (e) snprintf(e->path, sizeof(e->path), "%s", path);
        vlog("[jni] new File(%s)", path);
        return h;
    }
    if (strcmp(cls, "java/io/FileInputStream") == 0) {
        const char *p = NULL;
        const char *s0 = handle_text(a0);
        const char *fs = file_path_of(a0);
        if (s0) p = s0; else if (fs) p = fs; else if (a1) p = handle_text(a1);
        if (!p) return 0;
        vlog("[jni] new FileInputStream(%s)", p);
        return open_fis(p);
    }
    if (strcmp(cls, "java/io/FileOutputStream") == 0) {
        const char *p = NULL;
        const char *s0 = handle_text(a0);
        const char *fs = file_path_of(a0);
        if (s0) p = s0; else if (fs) p = fs; else if (a1) p = handle_text(a1);
        if (!p) return 0;
        vlog("[jni] new FileOutputStream(%s)", p);
        return open_fos(p);
    }
    if (strcmp(cls, "dalvik/system/DexClassLoader") == 0) {
        const char *p = handle_text(a0);
        vlog("[jni] new DexClassLoader(dexPath=%s)", p ? p : "?");
        uint64_t h = handle_new(HT_OPAQUE);
        return h;
    }
    if (strcmp(cls, "java/io/ByteArrayInputStream") == 0) {
        return open_bais(g_guard, g_guard_len);
    }
    vlog("[jni] new %s -> opaque", cls);
    return handle_new(HT_OPAQUE);
}

static uint64_t call_object_method(uint64_t obj, uint64_t mid, uint64_t a0, uint64_t a1, uint64_t a2)
{
    HEnt *m = handle_get(mid);
    HEnt *o = handle_get(obj);
    const char *name = m ? m->text : NULL;
    const char *sig = m ? m->sig : "";
    const char *owner = m ? m->owner : NULL;
    if (!name) { vlog("[jni] CallObjectMethod with unknown mid %#llx", (unsigned long long)mid); return 0; }

    vlog("[jni] %s->%s%s", owner ? owner : "?", name, sig ? sig : "");

    if (strstr(name, "getClassLoader")) return g_classloader;
    if (strstr(name, "getCacheDir") || strstr(name, "getCodeCacheDir") ||
        strstr(name, "getFilesDir") || strstr(name, "getDir")) {
        uint64_t h = handle_new(HT_FILE);
        HEnt *e = handle_get(h);
        if (e) snprintf(e->path, sizeof(e->path), "%s", g_workdir ? g_workdir : ".");
        return h;
    }
    if (strstr(name, "getExternalFilesDir") || strstr(name, "getExternalCacheDir")) return 0;

    /* ClassLoader.getResourceAsStream(name) -> .guard 内容 */
    if (strstr(name, "getResourceAsStream")) {
        const char *res = handle_text(a0);
        vlog("[jni] resource requested: %s", res ? res : "?");
        if (res && (strstr(res, "shinidie") || strstr(res, "yinidie") ||
                    strstr(res, ".guard") || strstr(res, ".grd"))) {
            return open_bais(g_guard, g_guard_len);
        }
        return 0;
    }

    if (o && o->type == HT_FILE) {
        const char *p = o->path;
        if (strstr(name, "getAbsolutePath") || strstr(name, "getCanonicalPath")) return handle_string(p);
        if (strcmp(name, "getPath") == 0) return handle_string(p);
        if (strcmp(name, "getName") == 0) {
            const char *slash = strrchr(p, '/');
            return handle_string(slash ? slash + 1 : p);
        }
        if (strcmp(name, "getParent") == 0 || strcmp(name, "getParentFile") == 0) {
            char tmp[PATH_MAX];
            snprintf(tmp, sizeof(tmp), "%s", p);
            char *slash = strrchr(tmp, '/');
            if (slash) *slash = '\0';
            else snprintf(tmp, sizeof(tmp), "/");
            if (strcmp(name, "getParent") == 0) return handle_string(tmp);
            uint64_t h = handle_new(HT_FILE);
            HEnt *e = handle_get(h);
            if (e) snprintf(e->path, sizeof(e->path), "%s", tmp);
            return h;
        }
        if (strcmp(name, "toString") == 0) return handle_string(p);
        if (strcmp(name, "listFiles") == 0) return 0;   /* 端内不解目录 */
        if (strcmp(name, "exists") == 0) return 0;
    }

    if (strcmp(name, "toString") == 0) {
        if (o && o->type == HT_STRING && o->text) return handle_string(o->text);
        return handle_string(owner ? owner : "");
    }
    (void)a1; (void)a2;
    return 0;
}

static int call_boolean_method(uint64_t obj, uint64_t mid, uint64_t a0, uint64_t a1)
{
    (void)a0; (void)a1;
    HEnt *m = handle_get(mid);
    HEnt *o = handle_get(obj);
    const char *name = m ? m->text : NULL;
    if (!name) return 0;
    if (o && o->type == HT_FILE) {
        const char *p = o->path;
        struct stat st;
        int st_ok = (stat(p, &st) == 0);
        if (strstr(name, "exists")) return st_ok;
        if (strstr(name, "isFile")) return st_ok && S_ISREG(st.st_mode);
        if (strstr(name, "isDirectory")) return st_ok && S_ISDIR(st.st_mode);
        if (strstr(name, "canRead")) return st_ok ? 1 : 0;
        if (strstr(name, "canWrite")) return 1;
        if (strstr(name, "mkdirs") || strstr(name, "mkdir")) {
            if (st_ok) return 1;
            ensure_dir(p);
            return file_exists(p) ? 1 : 0;
        }
        if (strstr(name, "delete")) {
            vlog("[jni] delete(%s) size=%ld", p, file_size(p));
            /*
             * ★ 照搬 JVM 端的救命补丁：壳的失败分支会 delete 掉解密产物，
             * 删除前先备份同目录同名 .saved，保证产物一定留得下来。
             */
            long sz = file_size(p);
            if (sz > 0) {
                char bak[PATH_MAX];
                snprintf(bak, sizeof(bak), "%s.saved", p);
                FILE *in = fopen(p, "rb");
                FILE *out = fopen(bak, "wb");
                if (in && out) {
                    unsigned char buf[65536];
                    size_t n;
                    while ((n = fread(buf, 1, sizeof(buf), in)) > 0) fwrite(buf, 1, n, out);
                    logf_("[guard] delete(): 已备份 %s (%ld bytes)", bak, sz);
                }
                if (in) fclose(in);
                if (out) fclose(out);
            }
            return remove(p) == 0 ? 1 : 0;
        }
        /*
         * ★ 关键：setReadOnly / setWritable 必须成功。JVM 端注释记着：
         * 之前默认 false，壳把"设置只读失败"当写入校验失败，走 exists→setWritable→delete→null。
         */
        if (strstr(name, "setReadOnly")) return 1;
        if (strstr(name, "setWritable")) return 1;
        if (strstr(name, "setReadable")) return 1;
        if (strstr(name, "setExecutable")) return 1;
        if (strstr(name, "renameTo")) return 1;
    }
    if (strstr(name, "equals")) return obj == a0;
    return 0;
}

static int call_int_method(uint64_t obj, uint64_t mid, uint64_t a0, uint64_t a1, uint64_t a2)
{
    HEnt *m = handle_get(mid);
    HEnt *o = handle_get(obj);
    const char *name = m ? m->text : NULL;
    if (!name) return 0;

    if (o && (o->type == HT_FIS || o->type == HT_BAIS)) {
        if (strstr(name, "read")) {
            int n = -1;
            if (o->type == HT_FIS) {
                if (strstr(m->sig, "[BII")) {
                    uint64_t dst = a0 + a1;
                    size_t want = (size_t)a2;
                    unsigned char *tmp = (unsigned char *)malloc(want ? want : 1);
                    if (!tmp) return -1;
                    n = (int)fread(tmp, 1, want, o->fp);
                    if (n > 0) guest_write(resolve_bytes(dst), tmp, (size_t)n);
                    free(tmp);
                } else {
                    size_t want = 8192;
                    if ((int)a1 > 0) want = (size_t)(int)a1;
                    unsigned char *tmp = (unsigned char *)malloc(want);
                    if (!tmp) return -1;
                    n = (int)fread(tmp, 1, want, o->fp);
                    if (n > 0) guest_write(resolve_bytes(a0), tmp, (size_t)n);
                    free(tmp);
                }
            } else {
                size_t remain = o->pos < o->len ? o->len - o->pos : 0;
                size_t want = 8192;
                if ((int)a1 > 0) want = (size_t)(int)a1;
                if (want > remain) want = remain;
                if (want > 0) {
                    guest_write(resolve_bytes(a0), o->buf + o->pos, want);
                    o->pos += want;
                    n = (int)want;
                } else {
                    n = -1;
                }
            }
            return n;
        }
        if (strstr(name, "available")) {
            if (o->type == HT_BAIS) return (int)(o->len - o->pos);
            return 0;
        }
        if (strstr(name, "skip")) return 0;
    }
    if (strstr(name, "hashCode")) return (int)(obj & 0x7fffffff);
    return 0;
}

static long long call_long_method(uint64_t obj, uint64_t mid)
{
    HEnt *m = handle_get(mid);
    HEnt *o = handle_get(obj);
    const char *name = m ? m->text : NULL;
    if (!m || !name) return 0;
    if (o && o->type == HT_FILE) {
        if (strstr(name, "length")) {
            long sz = file_size(o->path);
            return sz < 0 ? 0 : sz;
        }
        if (strstr(name, "lastModified")) return (long long)time(NULL) * 1000;
    }
    return 0;
}

static void call_void_method(uint64_t obj, uint64_t mid, uint64_t a0, uint64_t a1, uint64_t a2)
{
    HEnt *m = handle_get(mid);
    HEnt *o = handle_get(obj);
    const char *name = m ? m->text : NULL;
    if (!m || !name) return;
    vlog("[jni] void %s->%s%s (%#llx,%lld,%lld)", m->owner ? m->owner : "?", name,
         m->sig ? m->sig : "", (unsigned long long)a0, (long long)a1, (long long)a2);
    if (o && o->type == HT_FOS) {
        if (strstr(name, "write")) {
            size_t off = (size_t)a1, len = (size_t)a2;
            int rc = -99;
            if (len > 0) {
                unsigned char *tmp = (unsigned char *)malloc(len);
                if (tmp) {
                    rc = guest_read(resolve_bytes(a0) + off, tmp, len);
                    if (rc == 0) { fwrite(tmp, 1, len, o->fp); }
                    free(tmp);
                }
            }
            if (g_verbose) {
                vlog("[jni]   write fp=%p len=%zu rc=%d host=%ld arr=%#llx",
                     (void *)o->fp, len, rc, file_size(o->path), (unsigned long long)a0);
            }
            return;
        }
        if (strstr(name, "flush")) { if (o->fp) fflush(o->fp); return; }
        if (strstr(name, "close")) { if (o->fp) { fclose(o->fp); o->fp = NULL; } return; }
    }
    if (o && (o->type == HT_FIS || o->type == HT_BAIS)) {
        if (strstr(name, "close")) {
            if (o->type == HT_FIS && o->fp) { fclose(o->fp); o->fp = NULL; }
            return;
        }
    }
}

/* ---------------------------------------------------------------- libc 实现 */

static uint64_t libc_dispatch_inner(int sub, uint64_t a0, uint64_t a1, uint64_t a2, uint64_t a3);

static uint64_t libc_dispatch(int sub, uint64_t a0, uint64_t a1, uint64_t a2, uint64_t a3)
{
    uint64_t ret = libc_dispatch_inner(sub, a0, a1, a2, a3);
    if (g_verbose) {
        char s0[96] = "";
        if ((sub == L_STRLEN || sub == L_STRDUP || sub == L_STRSTR || sub == L_ATOI) ||
            sub == L_STRCPY || sub == L_FREE) {
            char *t = guest_str(a0);
            if (t) {
                snprintf(s0, sizeof(s0), " \"%s\"", t);
                free(t);
            }
        }
        vlog("[libc] %s(%#llx,%#llx)%s -> %#llx", LIBC_NAMES[sub],
             (unsigned long long)a0, (unsigned long long)a1, s0, (unsigned long long)ret);
    }
    return ret;
}

static uint64_t libc_dispatch_inner(int sub, uint64_t a0, uint64_t a1, uint64_t a2, uint64_t a3)
{
    switch (sub) {
        case L_MALLOC: {
            size_t n = (size_t)a0;
            if (n == 0) n = 1;
            return heap_alloc(n, 16);
        }
        case L_FREE:
            return 0;   /* bump 堆，不回收 */
        case L_STRLEN: {
            char *s = guest_str(a0);
            size_t n = s ? strlen(s) : 0;
            free(s);
            return n;
        }
        case L_STRCPY: {
            char *s = guest_str(a1);
            if (!s) return a0;
            guest_write(a0, s, strlen(s) + 1);
            free(s);
            return a0;
        }
        case L_STRDUP: {
            char *s = guest_str(a0);
            if (!s) return 0;
            uint64_t p = heap_str(s);
            free(s);
            return p;
        }
        case L_STRSTR: {
            char *h = guest_str(a0);
            char *n = guest_str(a1);
            uint64_t r = 0;
            if (h && n && n[0]) {
                char *pos = strstr(h, n);
                if (pos) r = a0 + (uint64_t)(pos - h);
            }
            free(h); free(n);
            return r;
        }
        case L_ATOI: {
            char *s = guest_str(a0);
            int v = s ? atoi(s) : 0;
            free(s);
            return (uint64_t)(int64_t)v;
        }
        case L_TIME: {
            time_t t = time(NULL);
            if (a0) {
                uint64_t v = (uint64_t)t;
                guest_write(a0, &v, 8);
            }
            return (uint64_t)t;
        }
        case L_LOCALTIME: {
            /*
             * ★ POSIX：struct tm *localtime(const time_t *timep) —— 形参是指针，不是值。
             *   早先按值取，日期算成 2037 年，壳拿它当有效期直接走失败分支返回 null。
             */
            time_t t = 0;
            int64_t gv = 0;
            guest_read(a0, &gv, 8);
            t = (time_t)gv;
            struct tm tmv;
            localtime_r(&t, &tmv);
            /*
             * Android arm64 的 struct tm：9 个 int + long tm_gmtoff + const char *tm_zone。
             */
            uint64_t buf = heap_alloc(64, 8);
            int32_t ints[9] = {
                tmv.tm_sec, tmv.tm_min, tmv.tm_hour, tmv.tm_mday, tmv.tm_mon,
                tmv.tm_year, tmv.tm_wday, tmv.tm_yday, tmv.tm_isdst
            };
            guest_write(buf, ints, sizeof(ints));
            int64_t gmt = 0;
            guest_write(buf + 40, &gmt, 8);
            return buf;
        }
        case L_STRFTIME: {
            /* a0=dst, a1=max, a2=fmt, a3=struct tm* */
            char *fmt = guest_str(a2);
            if (!fmt) return 0;
            int32_t ints[9] = {0};
            guest_read(a3, ints, sizeof(ints));
            struct tm tmv;
            memset(&tmv, 0, sizeof(tmv));
            tmv.tm_sec = ints[0]; tmv.tm_min = ints[1]; tmv.tm_hour = ints[2];
            tmv.tm_mday = ints[3]; tmv.tm_mon = ints[4]; tmv.tm_year = ints[5];
            tmv.tm_wday = ints[6]; tmv.tm_yday = ints[7]; tmv.tm_isdst = ints[8];
            char out[1024];
            size_t n = strftime(out, sizeof(out), fmt, &tmv);
            free(fmt);
            if (n == 0) return 0;
            if (n >= a1) n = (size_t)a1 - 1;
            guest_write(a0, out, n);
            char z = 0;
            guest_write(a0 + n, &z, 1);
            return n;
        }
        case L_STACKCHK:
            logf_("[guard] __stack_chk_fail —— 栈保护触发");
            return 0;
        case L_ATEXIT:
        case L_ATFINAL:
            return 0;
        default:
            return 0;
    }
}

/* ---------------------------------------------------------------- 主分派 */

static uint64_t g_last_jni;

static uint64_t jni_dispatch(int idx, uint64_t a0, uint64_t a1, uint64_t a2,
                             uint64_t a3, uint64_t a4, uint64_t a5)
{
    switch (idx) {
        case J_GetVersion:
            return 0x00010006;

        case J_DefineClass: {
            char *name = guest_str(a1);
            uint64_t h = handle_class(name ? name : "?");
            vlog("[jni] DefineClass(%s) len=%llu", name ? name : "?", (unsigned long long)a4);
            free(name);
            return h;
        }

        case J_FindClass: {
            char *name = guest_str(a1);
            vlog("[jni] FindClass(%s)", name ? name : "?");
            uint64_t h = handle_class(name ? name : "?");
            free(name);
            return h;
        }

        case J_ExceptionOccurred: return 0;
        case J_ExceptionDescribe: return 0;
        case J_ExceptionClear:    return 0;
        case J_ExceptionCheck:    return 0;
        case J_Throw:             return 0;
        case J_ThrowNew: {
            char *cls = guest_str(a1);
            char *msg = guest_str(a2);
            logf_("[guard] Java 异常：%s %s", cls ? cls : "?", msg ? msg : "");
            free(cls); free(msg);
            return 0;
        }
        case J_FatalError: {
            char *msg = guest_str(a1);
            logf_("[guard] FatalError: %s", msg ? msg : "");
            free(msg);
            return 0;
        }
        case J_PushLocalFrame:
        case J_PopLocalFrame: return 0;
        case J_EnsureLocalCapacity: return 0;
        case J_NewGlobalRef:
        case J_NewLocalRef: return a1;
        case J_DeleteGlobalRef:
        case J_DeleteLocalRef: return 0;
        case J_IsSameObject: return a1 == a2 ? 1 : 0;
        case J_IsAssignableFrom: return 1;
        case J_AllocObject: {
            const char *cls = handle_text(a1);
            return object_new(cls, "", 0, 0);
        }

        case J_NewObject: {
            const char *cls = handle_text(a1);
            HEnt *m = handle_get(a2);
            vlog("[jni] NewObject(%s) sig=%s", cls ? cls : "?", m && m->sig ? m->sig : "?");
            return object_new(cls, m ? m->sig : "", a3, a4);
        }

        case J_GetObjectClass: {
            HEnt *o = handle_get(a1);
            if (!o) return 0;
            switch (o->type) {
                case HT_FILE: return handle_class("java/io/File");
                case HT_FIS:  return handle_class("java/io/FileInputStream");
                case HT_FOS:  return handle_class("java/io/FileOutputStream");
                case HT_BAIS: return handle_class("java/io/ByteArrayInputStream");
                case HT_STRING: return handle_class("java/lang/String");
                case HT_CLASSLOADER: return handle_class("java/lang/ClassLoader");
                default: return handle_class("java/lang/Object");
            }
        }

        case J_GetMethodID: {
            const char *cls = handle_text(a1);
            char *name = guest_str(a2);
            char *sig = guest_str(a3);
            vlog("[jni] GetMethodID(%s, %s, %s)", cls ? cls : "?", name ? name : "?", sig ? sig : "?");
            uint64_t h = handle_method(cls, name, sig, 0);
            free(name); free(sig);
            return h;
        }

        case J_GetStaticMethodID: {
            const char *cls = handle_text(a1);
            char *name = guest_str(a2);
            char *sig = guest_str(a3);
            vlog("[jni] GetStaticMethodID(%s, %s, %s)", cls ? cls : "?", name ? name : "?", sig ? sig : "?");
            uint64_t h = handle_method(cls, name, sig, 0);
            free(name); free(sig);
            return h;
        }

        case J_GetFieldID: {
            const char *cls = handle_text(a1);
            char *name = guest_str(a2);
            char *sig = guest_str(a3);
            uint64_t h = handle_method(cls, name, sig, 1);
            free(name); free(sig);
            return h;
        }

        case J_GetObjectField:
        case J_GetIntField: return 0;

        case J_CallObjectMethod:
            return call_object_method(a1, a2, a3, a4, a5);

        case J_CallBooleanMethod:
            return (uint64_t)call_boolean_method(a1, a2, a3, a4);

        case J_CallIntMethod:
            return (uint64_t)(int64_t)call_int_method(a1, a2, a3, a4, a5);

        case J_CallLongMethodV:
        case 52: /* CallLongMethod */
            return (uint64_t)call_long_method(a1, a2);

        case J_CallVoidMethod:
            call_void_method(a1, a2, a3, a4, a5);
            return 0;

        case J_CallStaticObjectMethod: {
            HEnt *m = handle_get(a2);
            const char *name = m ? m->text : "";
            vlog("[jni] CallStatic %s.%s", m && m->owner ? m->owner : "?", name ? name : "?");
            if (strstr(name, "classLoader")) return g_classloader;
            if (strstr(name, "getSystemService")) return 0;
            return 0;
        }

        case J_CallStaticVoidMethod:
            return 0;

        case J_NewString:
        case J_NewStringUTF: {
            char *s = guest_str(a1);
            uint64_t h = handle_string(s ? s : "");
            vlog("[jni] NewStringUTF(%s)", s ? s : "");
            free(s);
            return h;
        }

        case J_GetStringLength:
        case J_GetStringUTFLength: {
            const char *s = handle_text(a1);
            return s ? (uint64_t)strlen(s) : 0;
        }

        case J_GetStringUTFChars: {
            const char *s = handle_text(a1);
            if (!s) return 0;
            if (a2) {
                uint8_t one = 1;
                guest_write(a2, &one, 1);
            }
            return heap_str(s);
        }

        case J_ReleaseStringUTFChars: return 0;

        case J_GetArrayLength: {
            HEnt *e = handle_get(a1);
            if (!e) return 0;
            if (e->type == HT_ARRAY) return e->glen;
            return e->len;
        }

        case J_NewByteArray: {
            size_t n = (size_t)a1;
            uint64_t buf = heap_alloc(n ? n : 1, 8);
            uint64_t h = handle_new(HT_ARRAY);
            HEnt *e = handle_get(h);
            if (e) { e->guest = buf; e->glen = n; e->len = n; }
            return h;
        }

        case J_GetByteArrayElements: {
            HEnt *e = handle_get(a1);
            if (!e) return 0;
            if (a2) { uint8_t zero = 0; guest_write(a2, &zero, 1); }
            return e->type == HT_ARRAY ? e->guest : 0;
        }

        case J_ReleaseByteArrayElements: return 0;

        case J_GetByteArrayRegion: {
            HEnt *e = handle_get(a1);
            if (!e || e->type != HT_ARRAY) return 0;
            guest_write(a3, (unsigned char *)"", 0);
            /* a2=start a3=buf a4=len —— 直接内存对拷 */
            uint64_t len = a4;
            if ((size_t)a2 + len <= e->glen) {
                for (uint64_t i = 0; i < len; i++) {
                    uint8_t b = 0;
                    guest_read(e->guest + a2 + i, &b, 1);
                    guest_write(a3 + i, &b, 1);
                }
            }
            return 0;
        }

        case J_SetByteArrayRegion: return 0;

        case J_RegisterNatives: {
            uint64_t methods = a2;
            int n = (int)a3;
            HEnt *c = handle_get(a1);
            vlog("[jni] RegisterNatives(%s, %d)", c && c->text ? c->text : "?", n);
            for (int i = 0; i < n && i < 16; i++) {
                uint64_t ent = methods + (uint64_t)i * 24;
                uint64_t pname = 0, psig = 0, pfn = 0;
                guest_read(ent, &pname, 8);
                guest_read(ent + 8, &psig, 8);
                guest_read(ent + 16, &pfn, 8);
                char *name = guest_str(pname);
                char *sig = guest_str(psig);
                if (g_native_count < 16) {
                    Native *nt = &g_natives[g_native_count++];
                    snprintf(nt->name, sizeof(nt->name), "%s", name ? name : "?");
                    snprintf(nt->sig, sizeof(nt->sig), "%s", sig ? sig : "?");
                    nt->fn = pfn;
                }
                vlog("[jni]    native %s %s -> %#llx", name ? name : "?", sig ? sig : "",
                     (unsigned long long)pfn);
                free(name); free(sig);
            }
            return 0;
        }

        case J_GetJavaVM: {
            if (a1) {
                uint64_t vm = VM_CELL;
                guest_write(a1, &vm, 8);
            }
            return 0;
        }

        case J_GetDirectBufferAddress: return 0;
        case J_GetDirectBufferCapacity: return 0;

        default:
            logf_("[guard] 未实现的 JNI idx=%d（a1=%#llx a2=%#llx）", idx,
                  (unsigned long long)a1, (unsigned long long)a2);
            return 0;
    }
}

/* ---------------------------------------------------------------- hook */

static void mem_fault_hook(uc_engine *uc, uc_mem_type type, uint64_t address, int size,
                           int64_t value, void *user)
{
    (void)value; (void)user;
    uint64_t pc = rd_reg(uc, UC_ARM64_REG_PC);
    uint64_t lr = rd_reg(uc, UC_ARM64_REG_LR);
    uint64_t sp = rd_reg(uc, UC_ARM64_REG_SP);
    logf_("[guard] 访存失败 type=%d addr=%#llx size=%d pc=%#llx lr=%#llx sp=%#llx",
          (int)type, (unsigned long long)address, size,
          (unsigned long long)pc, (unsigned long long)lr, (unsigned long long)sp);
    uc_emu_stop(uc);
}

static void stub_hook(uc_engine *uc, uint64_t address, uint32_t size, void *user)
{
    (void)size; (void)user;
    if (address == HALT_ADDR) {
        uc_emu_stop(uc);
        return;
    }

    int kind = 0, sub = 0;
    if (stub_decode(address, &kind, &sub) != 0) return;

    uint64_t x[8];
    static const int XREGS[8] = {
        UC_ARM64_REG_X0, UC_ARM64_REG_X1, UC_ARM64_REG_X2, UC_ARM64_REG_X3,
        UC_ARM64_REG_X4, UC_ARM64_REG_X5, UC_ARM64_REG_X6, UC_ARM64_REG_X7
    };
    for (int i = 0; i < 8; i++) {
        x[i] = 0;
        uc_reg_read(uc, XREGS[i], &x[i]);
    }
    uint64_t lr = rd_reg(uc, UC_ARM64_REG_LR);

    uint64_t ret = 0;
    if (kind == KIND_JNI) {
        ret = jni_dispatch(sub, x[0], x[1], x[2], x[3], x[4], x[5]);
    } else if (kind == KIND_LIBC) {
        ret = libc_dispatch(sub, x[0], x[1], x[2], x[3]);
    } else if (kind == KIND_VM) {
        switch (sub) {
            case V_GetEnv: {
                /* GetEnv(JavaVM*, void** penv, jint version) —— penv 是第 2 个参数 */
                if (x[1]) {
                    uint64_t env = ENV_CELL;
                    guest_write(x[1], &env, 8);
                }
                ret = 0;   /* JNI_OK */
                break;
            }
            case V_Attach: {
                if (x[1]) {
                    uint64_t env = ENV_CELL;
                    guest_write(x[1], &env, 8);
                }
                ret = 0;
                break;
            }
            default:
                ret = 0;
                break;
        }
    }

    wr_reg(uc, UC_ARM64_REG_X0, ret);
    wr_reg(uc, UC_ARM64_REG_PC, lr);
}

/* ---------------------------------------------------------------- ELF 装载 */

typedef struct {
    uint64_t off, vaddr, filesz, memsz;
    uint32_t flags, type;
} Phdr;

static int build_stub_page(void)
{
    /* STUB 页必须是一张“只有我们自己的回调”的代码页 */
    uint64_t size = (uint64_t)STUB_COUNT * STUB_STRIDE;
    if (uc_mem_map(g_uc, STUB_BASE, size, UC_PROT_ALL) != UC_ERR_OK) {
        logf_("[guard] map stub page failed");
        return -1;
    }
    /* 每个槽位填 nop 兜底（正常不会执行到，都会被 hook 拦下） */
    unsigned char *page = (unsigned char *)calloc(1, (size_t)size);
    if (!page) return -1;
    for (int i = 0; i < STUB_COUNT; i++) {
        uint32_t nop = 0xd503201f;
        memcpy(page + i * STUB_STRIDE, &nop, 4);
        uint32_t ret = 0xd65f03c0;
        memcpy(page + i * STUB_STRIDE + 4, &ret, 4);
    }
    uc_mem_write(g_uc, STUB_BASE, page, (size_t)size);
    free(page);
    return 0;
}

static int build_env_table(void)
{
    uint64_t size = JNI_LEN * 8;
    uint64_t page = (size + 0xfff) & ~0xfffULL;
    if (uc_mem_map(g_uc, ENV_TABLE, page, UC_PROT_ALL) != UC_ERR_OK) return -1;
    uint64_t *tab = (uint64_t *)calloc(1, page);
    if (!tab) return -1;
    for (int i = 0; i < JNI_LEN; i++) tab[i] = stub_addr(KIND_JNI, i);
    uc_mem_write(g_uc, ENV_TABLE, tab, size);
    free(tab);

    /*
     * ★ 机器层面 JNIEnv 是「指向函数表的指针的指针」：
     *   原生函数签名是 (JNIEnv *env, ...)，所以 x0 指向一格，那格里才是函数表地址。
     *   壳的 JNI_OnLoad 就是 `ldr x8,[x0]` 再 `ldr x8,[x8,#0x30]`，必须逐层对上。
     */
    if (uc_mem_map(g_uc, ENV_CELL, 0x1000, UC_PROT_ALL) != UC_ERR_OK) return -1;
    uint64_t table = ENV_TABLE;
    uc_mem_write(g_uc, ENV_CELL, &table, 8);

    /* JavaVM 同理：vm 指向一格，格里是 JNIInvokeInterface 表 */
    if (uc_mem_map(g_uc, VM_TABLE, 0x1000, UC_PROT_ALL) != UC_ERR_OK) return -1;
    uint64_t vm[16];
    memset(vm, 0, sizeof(vm));
    for (int i = 3; i < 8; i++) vm[i] = stub_addr(KIND_VM, i);
    uc_mem_write(g_uc, VM_TABLE, vm, sizeof(vm));

    if (uc_mem_map(g_uc, VM_CELL, 0x1000, UC_PROT_ALL) != UC_ERR_OK) return -1;
    uint64_t vmtab = VM_TABLE;
    uc_mem_write(g_uc, VM_CELL, &vmtab, 8);
    return 0;
}

/*
 * 把 .so 装进 guest：
 *   - 一次性 map [0, max(vaddr+memsz)) + bias
 *   - 按 PT_LOAD 拷数据、清 bss
 *   - 应用 .rela.dyn / .rela.plt
 */
static int load_elf(const unsigned char *img, size_t size, uint64_t *entry_out)
{
    if (size < 64) return -1;
    uint64_t phoff = 0;
    uint16_t phentsize = 0, phnum = 0;
    memcpy(&phoff, img + 32, 8);
    memcpy(&phentsize, img + 54, 2);
    memcpy(&phnum, img + 56, 2);
    if (phoff == 0 || phnum == 0) return -1;

    uint64_t max_end = 0;
    for (int i = 0; i < phnum; i++) {
        uint64_t o = phoff + (uint64_t)i * phentsize;
        uint32_t type = 0;
        uint64_t vaddr = 0, filesz = 0, memsz = 0;
        memcpy(&type, img + o, 4);
        memcpy(&vaddr, img + o + 16, 8);
        memcpy(&filesz, img + o + 32, 8);
        memcpy(&memsz, img + o + 40, 8);
        if (type == 1 && vaddr + memsz > max_end) max_end = vaddr + memsz;
    }
    if (max_end == 0) return -1;

    g_bias = 0x40000000ULL;
    uint64_t span = (max_end + 0xfff) & ~0xfffULL;
    if (uc_mem_map(g_uc, g_bias, span, UC_PROT_ALL) != UC_ERR_OK) {
        logf_("[guard] map image failed (span=%#llx)", (unsigned long long)span);
        return -1;
    }

    for (int i = 0; i < phnum; i++) {
        uint64_t o = phoff + (uint64_t)i * phentsize;
        uint32_t type = 0;
        uint64_t off = 0, vaddr = 0, filesz = 0, memsz = 0;
        memcpy(&type, img + o, 4);
        memcpy(&off, img + o + 8, 8);
        memcpy(&vaddr, img + o + 16, 8);
        memcpy(&filesz, img + o + 32, 8);
        memcpy(&memsz, img + o + 40, 8);
        if (type != 1) continue;
        if (filesz && off + filesz <= size) {
            uc_mem_write(g_uc, g_bias + vaddr, img + off, (size_t)filesz);
        }
        if (memsz > filesz) {
            unsigned char *zero = (unsigned char *)calloc(1, (size_t)(memsz - filesz));
            if (zero) {
                uc_mem_write(g_uc, g_bias + vaddr + filesz, zero, (size_t)(memsz - filesz));
                free(zero);
            }
        }
    }

    /* relocations：从 PT_DYNAMIC 找 .rela.dyn 的位置 */
    uint64_t dyn_off = 0, dyn_size = 0, dyn_addr = 0;
    for (int i = 0; i < phnum; i++) {
        uint64_t o = phoff + (uint64_t)i * phentsize;
        uint32_t type = 0;
        uint64_t off = 0, vaddr = 0, filesz = 0;
        memcpy(&type, img + o, 4);
        memcpy(&off, img + o + 8, 8);
        memcpy(&vaddr, img + o + 16, 8);
        memcpy(&filesz, img + o + 32, 8);
        if (type == 2) { dyn_off = off; dyn_size = filesz; dyn_addr = vaddr; }
    }
    (void)dyn_addr;

    /* 从 .dynamic 里取 RELA / RELASZ / JMPREL / PLTRELSZ */
    uint64_t rela = 0, relasz = 0, jmprel = 0, pltrelsz = 0, relacount = 0;
    if (dyn_off) {
        for (uint64_t p = dyn_off; p + 16 <= dyn_off + dyn_size && p + 16 <= size; p += 16) {
            int64_t tag = 0; uint64_t val = 0;
            memcpy(&tag, img + p, 8);
            memcpy(&val, img + p + 8, 8);
            if (tag == 0) break;
            if (tag == 7) rela = val;            /* DT_RELA */
            if (tag == 8) relasz = val;          /* DT_RELASZ */
            if (tag == 23) jmprel = val;         /* DT_JMPREL */
            if (tag == 2) pltrelsz = val;        /* DT_PLTRELSZ */
            if (tag == 0x6ffffff9) relacount = val; /* DT_RELACOUNT */
        }
    }
    (void)relacount;

    int rel_relative = 0, rel_abs = 0, rel_stub = 0, rel_skip = 0;
    (void)rel_skip;
    int total = 0;
    if (rela && relasz) total += (int)(relasz / 24);
    if (jmprel && pltrelsz) total += (int)(pltrelsz / 24);
    if (total == 0) { logf_("[guard] 该 so 无重定位"); return 0; }

    for (int pass = 0; pass < 2; pass++) {
        uint64_t addr = pass == 0 ? rela : jmprel;
        uint64_t bytes = pass == 0 ? relasz : pltrelsz;
        if (!addr || !bytes) continue;
        for (uint64_t k = 0; k + 24 <= bytes; k += 24) {
            uint64_t r_off = 0, r_info = 0;
            int64_t r_add = 0;
            memcpy(&r_off, img + addr + k, 8);
            memcpy(&r_info, img + addr + k + 8, 8);
            memcpy(&r_add, img + addr + k + 16, 8);
            uint32_t rtype = (uint32_t)r_info;
            uint32_t symidx = (uint32_t)(r_info >> 32);
            uint64_t where = g_bias + r_off;
            /*
             * AArch64 的常见类型（这里踩过坑：257 不是 RELATIVE）：
             *   1027 R_AARCH64_RELATIVE   -> base + addend
             *    257 R_AARCH64_ABS64      -> base + st_value(sym) + addend
             *   1025 GLOB_DAT / 1026 JUMP_SLOT -> 垫层桩
             *   1028+ TLS 系列           -> 不支持
             */
            if (rtype == 1027) {
                uint64_t v = g_bias + (uint64_t)r_add;
                uc_mem_write(g_uc, where, &v, 8);
                rel_relative++;
            } else if (rtype == 257) {
                const char *nm = NULL;
                uint64_t st = 0;
                uint64_t v = 0;
                if (elf_symbol_st(img, size, phoff, phentsize, phnum, symidx, &nm, &st) == 0
                    && st != 0) {
                    v = g_bias + st + (uint64_t)r_add;
                } else {
                    v = g_bias + (uint64_t)r_add;
                }
                uc_mem_write(g_uc, where, &v, 8);
                vlog("[guard] ABS64 %#llx <- %s(%#llx) => %#llx", (unsigned long long)where,
                     nm ? nm : "?", (unsigned long long)st, (unsigned long long)v);
                rel_abs++;
            } else if (rtype == 1026 || rtype == 1025) {
                const char *nm = NULL;
                uint64_t st = 0;
                elf_symbol_st(img, size, phoff, phentsize, phnum, symidx, &nm, &st);
                uint64_t stub = 0;
                if (nm && *nm) {
                    for (int s = 0; s < L_COUNT; s++) {
                        if (strcmp(nm, LIBC_NAMES[s]) == 0) {
                            stub = stub_addr(KIND_LIBC, s);
                            break;
                        }
                    }
                    if (!stub) {
                        /* OLLVM 的 x.N/y.N 是最小静态函数，直接指向 so 内真实地址 */
                        if (st != 0) {
                            stub = g_bias + st;
                            vlog("[guard] 内部符号 %s -> %#llx", nm, (unsigned long long)stub);
                        } else {
                            logf_("[guard] 未提供的导入符号：%s（槽位置空）", nm);
                            stub = stub_addr(KIND_LIBC, L_ATFINAL);
                        }
                    }
                }
                uc_mem_write(g_uc, where, &stub, 8);
                rel_stub++;
            } else {
                vlog("[guard] 跳过重定位类型 %u @ %#llx", rtype, (unsigned long long)where);
            }
        }
    }

    logf_("[guard] 重定位：RELATIVE=%d ABS64=%d 桩/内部=%d（relasz=%llu pltrelsz=%llu）",
          rel_relative, rel_abs, rel_stub,
          (unsigned long long)relasz, (unsigned long long)pltrelsz);

    uint64_t entry = 0;
    memcpy(&entry, img + 24, 8);
    if (entry_out) *entry_out = g_bias + entry;
    return 0;
}

/* 取 .dynsym / .dynstr 的文件偏移与 SYMENT */
static int dynsym_layout(const unsigned char *img, size_t size, uint64_t phoff,
                         uint16_t phentsize, uint16_t phnum,
                         uint64_t *sym_off_out, uint64_t *str_off_out, uint64_t *syment_out)
{
    uint64_t dynsym = 0, dynstr = 0, syment = 24;
    uint64_t dyn_off = 0, dyn_size = 0;
    for (int i = 0; i < phnum; i++) {
        uint64_t o = phoff + (uint64_t)i * phentsize;
        uint32_t type = 0;
        uint64_t off = 0, filesz = 0;
        memcpy(&type, img + o, 4);
        memcpy(&off, img + o + 8, 8);
        memcpy(&filesz, img + o + 32, 8);
        if (type == 2) { dyn_off = off; dyn_size = filesz; }
    }
    if (!dyn_off) return -1;
    for (uint64_t p = dyn_off; p + 16 <= dyn_off + dyn_size && p + 16 <= size; p += 16) {
        int64_t tag = 0; uint64_t val = 0;
        memcpy(&tag, img + p, 8);
        memcpy(&val, img + p + 8, 8);
        if (tag == 0) break;
        if (tag == 6) dynsym = val;     /* DT_SYMTAB */
        if (tag == 5) dynstr = val;     /* DT_STRTAB */
        if (tag == 11) syment = val;    /* DT_SYMENT */
    }
    if (!dynsym || !dynstr) return -1;

    uint64_t sym_off = 0, str_off = 0;
    for (int i = 0; i < phnum; i++) {
        uint64_t o = phoff + (uint64_t)i * phentsize;
        uint32_t type = 0;
        uint64_t off = 0, vaddr = 0, filesz = 0;
        memcpy(&type, img + o, 4);
        memcpy(&off, img + o + 8, 8);
        memcpy(&vaddr, img + o + 16, 8);
        memcpy(&filesz, img + o + 32, 8);
        if (type != 1) continue;
        if (dynsym >= vaddr && dynsym < vaddr + filesz) sym_off = off + (dynsym - vaddr);
        if (dynstr >= vaddr && dynstr < vaddr + filesz) str_off = off + (dynstr - vaddr);
    }
    if (!sym_off || !str_off) return -1;
    if (syment == 0) syment = 24;
    *sym_off_out = sym_off;
    *str_off_out = str_off;
    *syment_out = syment;
    return 0;
}

/* 从 .dynsym 里取符号名 */
const char *elf_symbol_name(const unsigned char *img, size_t size, uint64_t phoff,
                            uint16_t phentsize, uint16_t phnum, uint32_t idx)
{
    static char namebuf[256];
    uint64_t sym_off = 0, str_off = 0, syment = 24;
    if (dynsym_layout(img, size, phoff, phentsize, phnum, &sym_off, &str_off, &syment) != 0)
        return NULL;
    uint64_t e = sym_off + (uint64_t)idx * syment;
    if (e + 4 > size) return NULL;
    uint32_t nameoff = 0;
    memcpy(&nameoff, img + e, 4);
    uint64_t s = str_off + nameoff;
    if (s >= size) return NULL;
    size_t n = 0;
    while (s + n < size && img[s + n] && n < sizeof(namebuf) - 1) {
        namebuf[n] = (char)img[s + n];
        n++;
    }
    namebuf[n] = '\0';
    return namebuf;
}

/* 按索引取符号名与 st_value */
int elf_symbol_st(const unsigned char *img, size_t size, uint64_t phoff,
                  uint16_t phentsize, uint16_t phnum, uint32_t idx,
                  const char **name_out, uint64_t *value_out)
{
    uint64_t sym_off = 0, str_off = 0, syment = 24;
    if (dynsym_layout(img, size, phoff, phentsize, phnum, &sym_off, &str_off, &syment) != 0)
        return -1;
    uint64_t e = sym_off + (uint64_t)idx * syment;
    if (e + 24 > size) return -1;
    uint64_t v = 0;
    memcpy(&v, img + e + 8, 8);
    if (name_out) *name_out = elf_symbol_name(img, size, phoff, phentsize, phnum, idx);
    if (value_out) *value_out = v;
    return 0;
}

/* 按名字查符号的 st_value（未加基址） */
int elf_symbol_value(const unsigned char *img, size_t size, uint64_t phoff,
                     uint16_t phentsize, uint16_t phnum, const char *want, uint64_t *value)
{
    uint64_t sym_off = 0, str_off = 0, syment = 24;
    if (dynsym_layout(img, size, phoff, phentsize, phnum, &sym_off, &str_off, &syment) != 0)
        return -1;
    for (uint32_t i = 0; i < 1024; i++) {
        const char *nm = elf_symbol_name(img, size, phoff, phentsize, phnum, i);
        if (!nm) break;
        if (*nm && strcmp(nm, want) == 0) {
            uint64_t e = sym_off + (uint64_t)i * syment;
            uint64_t v = 0;
            if (e + 16 > size) return -1;
            memcpy(&v, img + e + 8, 8);
            *value = v;
            return 0;
        }
    }
    return -1;
}

/* ---------------------------------------------------------------- 调用 guest 函数 */

static int call_guest(uint64_t fn, uint64_t *args, int nargs, uint64_t *ret, uint64_t timeout_us)
{
    for (int i = 0; i < nargs && i < 8; i++) {
        wr_reg(g_uc, UC_ARM64_REG_X0 + i, args[i]);
    }
    wr_reg(g_uc, UC_ARM64_REG_LR, HALT_ADDR);
    wr_reg(g_uc, UC_ARM64_REG_PC, fn);

    uc_err err = uc_emu_start(g_uc, fn, HALT_ADDR, timeout_us, 0);
    if (err != UC_ERR_OK) {
        logf_("[guard] 执行失败：%s（fn=%#llx pc=%#llx x0=%#llx x1=%#llx sp=%#llx）",
              uc_strerror(err), (unsigned long long)fn,
              (unsigned long long)rd_reg(g_uc, UC_ARM64_REG_PC),
              (unsigned long long)rd_reg(g_uc, UC_ARM64_REG_X0),
              (unsigned long long)rd_reg(g_uc, UC_ARM64_REG_X1),
              (unsigned long long)rd_reg(g_uc, UC_ARM64_REG_SP));
        return -1;
    }
    if (ret) *ret = rd_reg(g_uc, UC_ARM64_REG_X0);
    return 0;
}

/* ---------------------------------------------------------------- 对外主流程 */

static void setup_tls(void)
{
    if (uc_mem_map(g_uc, TLS_BASE, 0x2000, UC_PROT_ALL) != UC_ERR_OK) return;
    /* [tp + 0x28] 是栈保护字；填一个固定值 */
    uint64_t canary = 0x1234567890abcdefULL;
    uc_mem_write(g_uc, TLS_BASE + 0x28, &canary, 8);
    uint64_t tp = TLS_BASE + 0x1000;
    uc_reg_write(g_uc, UC_ARM64_REG_TPIDR_EL0, &tp);
}

static int find_payload(const char *cache, char *out, size_t cap)
{
    static const char *cands[] = {
        "sharedb/config.db.saved", "sharedb/config.db",
        "sharedb/config.jar.saved", "sharedb/config.jar",
        "config.db.saved", "config.db", "config.jar.saved", "config.jar"
    };
    for (size_t i = 0; i < sizeof(cands) / sizeof(cands[0]); i++) {
        char p[PATH_MAX];
        snprintf(p, sizeof(p), "%s/%s", cache, cands[i]);
        if (file_exists(p) && file_size(p) > 0) {
            snprintf(out, cap, "%s", p);
            return 0;
        }
    }
    return -1;
}

/*
 * meow_guard_decrypt
 * ------------------
 * so_path   : 壳自带的 ELF（assets/xxxguard_v8.so 解出来的绝对路径）
 * guard_path: assets/xxxshinidie.guard 的绝对路径
 * workdir   : 空目录（壳会把 sharedb/ 写在这里）
 * out       : 解密产物落盘路径（payload zip）
 *
 * 返回 0 成功。失败时把原因写进 err。
 */
/* runner 是否可用（编进了这个包就是 1；模拟器包不会编进来）。 */
int meow_guard_available(void)
{
    return 1;
}

int meow_guard_decrypt(const char *so_path, const char *guard_path, const char *workdir,
                       const char *out, char *err, size_t errlen, int verbose)
{
    g_verbose = verbose;
    g_workdir = workdir;
    g_handle_next = 1;
    g_native_count = 0;
    g_jni_onload_ok = 0;

    if (err && errlen) err[0] = '\0';

    /* 读 .so */
    FILE *fp = fopen(so_path, "rb");
    if (!fp) { if (err) snprintf(err, errlen, "open so failed"); return -2; }
    fseek(fp, 0, SEEK_END);
    long sz = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    if (sz <= 0) { fclose(fp); if (err) snprintf(err, errlen, "empty so"); return -2; }
    unsigned char *img = (unsigned char *)malloc((size_t)sz);
    if (!img) { fclose(fp); return -2; }
    if (fread(img, 1, (size_t)sz, fp) != (size_t)sz) { fclose(fp); free(img); return -2; }
    fclose(fp);

    /* 读 .guard */
    fp = fopen(guard_path, "rb");
    if (!fp) { free(img); if (err) snprintf(err, errlen, "open guard failed"); return -2; }
    fseek(fp, 0, SEEK_END);
    long gsz = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    g_guard = (unsigned char *)malloc((size_t)gsz);
    if (!g_guard) { fclose(fp); free(img); return -2; }
    if (fread(g_guard, 1, (size_t)gsz, fp) != (size_t)gsz) { fclose(fp); free(img); free(g_guard); return -2; }
    fclose(fp);
    g_guard_len = (size_t)gsz;

    uc_err uerr = uc_open(UC_ARCH_ARM64, UC_MODE_ARM, &g_uc);
    if (uerr != UC_ERR_OK) {
        if (err) snprintf(err, errlen, "uc_open: %s", uc_strerror(uerr));
        free(img); free(g_guard);
        return -3;
    }

    g_heap_ptr = HEAP_BASE;
    g_heap_end = HEAP_BASE + HEAP_MAX;

    if (uc_mem_map(g_uc, HEAP_BASE, HEAP_MAX, UC_PROT_ALL) != UC_ERR_OK ||
        uc_mem_map(g_uc, STACK_TOP - STACK_SIZE, STACK_SIZE, UC_PROT_ALL) != UC_ERR_OK) {
        if (err) snprintf(err, errlen, "map heap/stack failed");
        uc_close(g_uc); free(img); free(g_guard);
        return -3;
    }
    setup_tls();
    wr_reg(g_uc, UC_ARM64_REG_SP, STACK_TOP - 0x100);

    if (build_stub_page() != 0 || build_env_table() != 0) {
        if (err) snprintf(err, errlen, "map stub/env failed");
        return -3;
    }

    uc_hook hook;
    uc_hook_add(g_uc, &hook, UC_HOOK_CODE, (void *)stub_hook, NULL,
                STUB_BASE, STUB_BASE + (uint64_t)STUB_COUNT * STUB_STRIDE);

    uc_hook mhook;
    uc_hook_add(g_uc, &mhook, UC_HOOK_MEM_READ_UNMAPPED | UC_HOOK_MEM_WRITE_UNMAPPED |
                UC_HOOK_MEM_FETCH_UNMAPPED, (void *)mem_fault_hook, NULL, 1, 0);

    uint64_t entry = 0;
    if (load_elf(img, (size_t)sz, &entry) != 0) {
        if (err) snprintf(err, errlen, "load elf failed");
        return -3;
    }

    /* 预置：ClassLoader / Context 句柄 */
    g_classloader = handle_new(HT_CLASSLOADER);
    g_context = handle_new(HT_CONTEXT);

    /* 1) .init_array —— OLLVM 的数据解密就挂在这里，必须先跑 */
    {
        uint64_t init = 0, initsz = 0;
        uint64_t phoff = 0; uint16_t phentsize = 0, phnum = 0;
        memcpy(&phoff, img + 32, 8);
        memcpy(&phentsize, img + 54, 2);
        memcpy(&phnum, img + 56, 2);
        uint64_t dyn_off = 0, dyn_size = 0;
        for (int i = 0; i < phnum; i++) {
            uint64_t o = phoff + (uint64_t)i * phentsize;
            uint32_t type = 0; uint64_t off = 0, filesz = 0;
            memcpy(&type, img + o, 4);
            memcpy(&off, img + o + 8, 8);
            memcpy(&filesz, img + o + 32, 8);
            if (type == 2) { dyn_off = off; dyn_size = filesz; }
        }
        for (uint64_t p = dyn_off; dyn_off && p + 16 <= dyn_off + dyn_size; p += 16) {
            int64_t tag = 0; uint64_t val = 0;
            memcpy(&tag, img + p, 8);
            memcpy(&val, img + p + 8, 8);
            if (tag == 0) break;
            if (tag == 25) init = val;        /* DT_INIT_ARRAY */
            if (tag == 27) initsz = val;      /* DT_INIT_ARRAYSZ */
        }
        if (init && initsz) {
            for (uint64_t k = 0; k + 8 <= initsz; k += 8) {
                uint64_t fn = 0;
                uc_mem_read(g_uc, g_bias + init + k, &fn, 8);
                if (!fn) continue;
                vlog("[guard] init_array[%llu] -> %#llx", (unsigned long long)(k / 8),
                     (unsigned long long)fn);
                if (call_guest(fn, NULL, 0, NULL, 30ull * 1000000ull) != 0) {
                    logf_("[guard] init_array 执行失败，继续尝试");
                }
            }
        }
    }

    /* 2) JNI_OnLoad */
    {
        uint64_t phoff = 0; uint16_t phentsize = 0, phnum = 0;
        memcpy(&phoff, img + 32, 8);
        memcpy(&phentsize, img + 54, 2);
        memcpy(&phnum, img + 56, 2);
        uint64_t fn = 0;
        if (elf_symbol_value(img, (size_t)sz, phoff, phentsize, phnum,
                             "JNI_OnLoad", &fn) != 0 || fn == 0) {
            if (err) snprintf(err, errlen, "JNI_OnLoad not found");
            return -4;
        }
        vlog("[guard] JNI_OnLoad @ %#llx", (unsigned long long)(g_bias + fn));
        uint64_t args[2] = { VM_CELL, 0x00010006 };   /* JNI_OnLoad(JavaVM*, reserved) */
        uint64_t ret = 0;
        if (call_guest(g_bias + fn, args, 2, &ret, 60ull * 1000000ull) != 0) {
            if (err) snprintf(err, errlen, "JNI_OnLoad 执行失败");
            return -4;
        }
        logf_("[guard] JNI_OnLoad -> %#llx，注册 native %d 个",
              (unsigned long long)ret, g_native_count);
        g_jni_onload_ok = 1;
    }

    /* 3) 找 getLoader 并调用 */
    {
        uint64_t fn = 0;
        for (int i = 0; i < g_native_count; i++) {
            if (strcmp(g_natives[i].name, "getLoader") == 0) { fn = g_natives[i].fn; break; }
        }
        if (fn == 0) {
            if (err) snprintf(err, errlen, "getLoader 未注册");
            return -5;
        }
        /*
         * ★ RegisterNatives 交出来的 fnPtr 已经在「基址 + st_value」上（重定位/装载时
         * 由壳自己的 ELF 基址决定），这里不能再加一次 base。
         */
        vlog("[guard] getLoader @ %#llx", (unsigned long long)fn);
        uint64_t args[3] = { ENV_CELL, 0, g_context };
        uint64_t ret = 0;
        if (call_guest(fn, args, 3, &ret, 240ull * 1000000ull) != 0) {
            if (err) snprintf(err, errlen, "getLoader 执行失败");
            return -5;
        }
        logf_("[guard] getLoader -> %#llx", (unsigned long long)ret);
    }

    /* 4) 取产物 */
    {
        char payload[PATH_MAX];
        char cache[PATH_MAX];
        snprintf(cache, sizeof(cache), "%s", workdir);
        if (find_payload(cache, payload, sizeof(payload)) != 0) {
            if (err) snprintf(err, errlen, "壳没有产出 sharedb/config.db");
            logf_("[guard] 产物未找到，workdir=%s", workdir);
            return -6;
        }
        long psz = file_size(payload);
        FILE *in = fopen(payload, "rb");
        if (!in) { if (err) snprintf(err, errlen, "payload open failed"); return -6; }
        /* 只对父目录 ensure_dir（这里曾把 payload.zip 本身建成目录） */
        {
            char odir[PATH_MAX];
            snprintf(odir, sizeof(odir), "%s", out);
            char *slash = strrchr(odir, '/');
            if (slash && slash != odir) { *slash = '\0'; ensure_dir(odir); }
        }
        FILE *o = fopen(out, "wb");
        if (!o) { fclose(in); if (err) snprintf(err, errlen, "out open failed"); return -6; }
        unsigned char buf[65536];
        size_t n;
        while ((n = fread(buf, 1, sizeof(buf), in)) > 0) fwrite(buf, 1, n, o);
        fclose(in);
        fclose(o);
        logf_("[guard] payload %s -> %s（%ld B）", payload, out, psz);
    }

    /* 关闭 guest 资源由调用方进程负责；这里保留 uc 供复用 */
    return 0;
}
