# 端内 Guard 解密 runner

iOS 上跑 Guard 加密源包（`assets/xxxguard_v8.so` + `assets/xxxshinidie.guard`）的
解密器。纯 C，只依赖 Unicorn + libc，iOS / macOS 同一份源码。

## 为什么不用 unidbg

PC / Docker 端走 `jvm.GuardShellMain`：起子进程，用 unidbg 在 Android 环境里跑壳自带的
ARM `.so`，调 `DexNative.getLoader(Context)`，壳把明文载荷写成
`sharedb/config.db`，再 dex2jar + 修补。

iOS 的 OpenJDK 9 Zero 两条都不具备：

- 不能 `fork/exec` —— `ProcessBuilder.start()` 直接抛
  `java.lang.Error: iOS is not a supported OS platform.`，之后退化成
  `NoClassDefFoundError: Could not initialize class java.lang.ProcessImpl`；
- 加载不了 Android ELF（那是给 ART 的）。

## 现在怎么做

把同一套语义搬进进程，用 **Unicorn TCI**（`CONFIG_TCG_INTERPRETER`）解释执行
aarch64 访客代码。TCI 把代码缓存映射成 `PROT_READ|PROT_WRITE`、永不
`PROT_EXEC`，正好绕开 iOS 第三方 App 拿不到 `com.apple.security.cs.allow-jit`
的限制（同 QEMU TCTI / UTM SE 的路子）。

不用实现整个 Dalvik，只实现这个 `.so` 真正用到的那一层：

| 依赖面 | 内容 |
|---|---|
| libc | 13 个：`malloc free strlen strcpy strdup strstr atoi time localtime strftime __stack_chk_fail __cxa_atexit __cxa_finalize`（静态数出来的，无 pthread/mmap/dlopen） |
| JNI | 234 项表结构，静态扫描命中 21 个函数（`FindClass`/`GetMethodID`/`CallObjectMethod`/`NewByteArray`/`RegisterNatives` …） |
| 产物 | `sharedb/config.db`（明文 zip）；`delete()` 前先备份 `.saved`，照搬 JVM 端的救命补丁 |

设计要点：

1. **不链接真 JVM**。`JNIEnv` 是自填的函数指针表，每项指向 STUB 页里独一无二的地址；
   命中 STUB 页即回调 C，写 `x0`、`PC = LR` 返回 —— `.so` 里的 `blr` 不需要任何指令改写。
2. **Java 对象是句柄**。句柄表记类型与负载（File 路径、流、字符串、`byte[]`、Class、
   MethodID），全部映射到宿主真实文件系统，与 unidbg 的 `AbstractJni` 覆盖集一一对应。
3. **语义按 JVM 端注释对齐**。比如 `setReadOnly/setWritable` 必须返回 true，
   否则壳把"设置只读失败"当写入校验失败，走 `exists → setWritable → delete → 返回 null`。

## 与 JVM 端的等价性

对 hub 的 `docs/packs/aiwex/spider.jar` 实测，两边产物**逐字节一致**：

```
payload.zip  1006137 B   md5 312012d3bbd0fc4ea8340b7bc19d0fa4
└── classes.dex  2194016 B
```

（JVM 端用 `server/tools/guard` 的 `GuardShellMain` 跑同一份 jar 得到同一 md5。）

## 本地自检（macOS，开发机）

```bash
# 1) 编 TCI 版 unicorn（macOS 宿主架构即可）
cmake -S unicorn-engine-sys-tci -B build-host \
  -DCMAKE_BUILD_TYPE=Release -DUNICORN_ARCH=aarch64 \
  -DUNICORN_INTERPRETER=ON -DUNICORN_BUILD_TESTS=OFF -DUNICORN_INSTALL=OFF
cmake --build build-host -j

# 2) 编 runner
cc -O2 -o guardrun guard_run.c guard_main.c \
   -I<unicorn>/include build-host/libunicorn.a -lpthread -lm

# 3) 跑（so / guard 从壳 jar 的 assets 里解出来）
mkdir -p cache
./guardrun wexguard_v8.so wexshinidie.guard cache payload.zip -v
```

`-v` 会把每条 JNI / libc 调用打出来；排查壳为什么走失败分支时先看这个。

## 端上接入

- `platform.IosNative.guardAvailable()` / `guardDecrypt(so, guard, workDir, outZip)`
  由 `Meow/JvmBridge.m` 用 `RegisterNatives` 注册到 `meow_guard_decrypt()`；
- `core.GuardLocal.materialize()` 负责解 assets、调 runner、剥掉壳的 `assets/*.so`
  （留着会让 `Dex2Jvm.convertLocal` 判成"含 native，不要转"）、再走端内 dex2jar；
- `Jars.guardSupported()/materializeGuard()` 在 iOS 上改走这条；没编进 runner 的包
  （模拟器包）依旧老实报"本端不支持"。

## 编译/运行期的坑（都踩过）

| 症状 | 根因 |
|---|---|
| `JNI_OnLoad` 成功但一个 native 都没注册 | 桩槽用 200 进制编码，JNI 索引 ≥200 的（`RegisterNatives`/`ExceptionCheck`）被算成 libc |
| 调 `getLoader` 报 `UC_ERR_FETCH_UNMAPPED`，地址是期望值的两倍 | `RegisterNatives` 交出的 `fnPtr` 已经是「基址 + st_value」 |
| 壳算出 2037 年、直接返回 null | `localtime` 的形参是 `time_t*`，按值取就吃到指针本身 |
| `new File(dir, "x")` 全落在 CWD | 第一个实参是 File，`handle_text()` 取不到字符串，要回落 `file_path_of()` |
| `FileOutputStream(config.db)` 报 `EISDIR` | `ensure_dir` 传了整条文件路径，把文件建成了目录 |
| 明文包大小对、内容全 0 | `byte[]` 在 JNI 里是裸指针，而我们 `NewByteArray` 返回句柄，读写都要过 `resolve_bytes()` |

## 已知边界

- 只实现 AArch64 访客。壳包里只有 `*_v7.so`（ARM32）时直接返回失败，不会解出垃圾。
- 端内没有 companion 子进程，`Jars.forwardGuard()`（guard 站点转发）在 iOS 上仍拿不到；
  解密/挂载与 PC 对齐，站点级的隔离手段没有对应物。
