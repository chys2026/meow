# iOS 独立端（内嵌 OpenJDK 9 Zero + ApiServer）

目标：iPhone / iPad 上**不连外部后端**也能跑完整猫窝——同一份 `web/dist`、
同一套 `/api` 契约、同一个 `ApiServer`，源（包括 jar 生态）在端内执行。
形态对齐 TV 的「壳 + 端内网关 + dex」，区别是 iOS 用 **JVM 解释器**替代 ART。

## 结论与边界

| 能力 | 状态 |
|---|---|
| WKWebView 加载同一份前端 | ✅ |
| 端内 `ApiServer`（Java）监听 9978 | ✅ 真机（静态链接 JDK9 Zero） |
| `spider.jar`（class 形态）`URLClassLoader` 加载 | ✅ 路径已接好，需导入源包验证 |
| dex 形态 jar | ✅ 端内 dex2jar（`core.Dex2JvmInProcess` + `vendor/dex2jar`，Zero 下较慢）；有 `spiderJvm` 时优先用它 |
| 带 native `.so`/JNI 的 jar（Guard 加密） | ✅ 1.5.12 起：端内 Unicorn TCI 解释执行解密（仅 AArch64；纯 ARM32 壳包、guard 站点转发除外） |
| 转码（ffmpeg） | ❌ 端上没有 ffmpeg，路由会报不可用 |
| js / py 源（drpy 脚本） | ✅ 端内 Node 跑 drpy 载荷 + 端内 CPython 跑 pyrt（均随包），见 [iOS 运行时](../../site/docs/dev/ios-runtime.md) |
| App Store | ❌ 侧载（GPL OpenJDK + 动态 jar）；不打算上架 |

## 架构

```
Meow.app
├─ web/                    同一份 web/dist（静态服务 9979）
├─ openjdk/                OpenJDK 9 Zero 运行时（lib/modules + conf + cacerts）
├─ jvm/
│   ├─ host.jar            ApiServer（--release 9 编译，Dex2Jvm 换桩）
│   └─ libs/*.jar          okhttp / gson / android-json / bcprov / smbj ...
└─ Meow (Mach-O)
    ├─ WKWebView  http://127.0.0.1:9979/
    ├─ 静态文件服务（Network.framework，仅 GET/HEAD）
    └─ JvmBridge.mm  JNI_CreateJavaVM → ApiServer.main(--port=9978 --data-dir=...)
```

- 前端 `resolveBase()` 通过注入的 `localStorage['meow.api']` + `meow.api.scope=ios`
  取到 `http://127.0.0.1:9978`；页面从 9979 加载，跨源由宿主 CORS（localhost 放行）处理。
- `JvmBridge.mm` 里的 `_dlopen` 包装是静态 JVM 的必要接法：libjvm 用
  `dlopen(NULL, RTLD_FIRST)` 找自己的 JNI 原生方法，包装器把句柄指向主镜像。

## 构建

macOS + Xcode CLT（XcodeGen、libtool、xcrun）：

```bash
cd client && pnpm install && pnpm build

bash client/apps/ios/scripts/prepare-runtime.sh   # 下载 JDK9 bundle、合并 libOpenJDK.a、裁运行时
bash client/apps/ios/scripts/build-host.sh        # --release 9 编 ApiServer

cd client/apps/ios
xcodegen generate

# 真机未签名 IPA
xcodebuild -project Meow.xcodeproj -scheme Meow -configuration Release \
  -sdk iphoneos -derivedDataPath build/dd-device \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO build
mkdir -p build/ipa/Payload
cp -R build/dd-device/Build/Products/Release-iphoneos/Meow.app build/ipa/Payload/
(cd build/ipa && zip -qry Meow-unsigned-local.ipa Payload)
```

模拟器（不内嵌 JVM，用 `--api-base` 连 macOS 上的同一个 ApiServer 做 UI 验证）：

```bash
xcodebuild -project Meow.xcodeproj -scheme MeowSim -configuration Debug \
  -sdk iphonesimulator -derivedDataPath build/dd-sim \
  CODE_SIGNING_ALLOWED=NO CODE_SIGNING_REQUIRED=NO build
xcrun simctl launch <udid> com.meow.player.ios.sim --api-base=http://127.0.0.1:9978
```

CI：`.github/workflows/_ios.yml`（推 `feat/ios-jvm` 触发）——构建模拟器包、启动
macOS 宿主、截图、出未签名 IPA、上传 artifacts。

## OpenJDK modules 裁减（Phase 1，2026-11-26）

`openjdk/lib/modules` 压缩后 44MB，占整包 44%，是唯一能一次砍十几 MB 的地方。
Phase 1 只删**运行期绝不使用**的工具链 / CORBA / JAX-WS / JAXB 模块：

```
jdk.compiler jdk.javadoc jdk.jshell jdk.jdi jdk.jdeps jdk.jlink jdk.jconsole
jdk.rmic jdk.internal.vm.ci java.corba java.xml.ws jdk.xml.ws java.xml.bind
jdk.xml.bind java.se java.se.ee
```

`java.se` / `java.se.ee` 是聚合模块，不删会把 corba/ws/bind 当依赖重新拉回来。

生成方式（**必须 JDK 9 的 jlink**；JDK 17 会报 `版本 17.0 与目标 9.0 不匹配`）：

```bash
bash scripts/trim-java-modules.sh \
  <openjdk-9_ios-arm64_bundle.tar.gz> <jdk9>/bin/jlink \
  build/openjdk-trim/lib/modules
```

实测：modules 133.35MB → 90.84MB（zip 43.97 → 33.24MB），IPA 100,147,348 →
**88,335,877 B**；模块数 72 → 56，`jimage` 校验关键模块都在、被删模块没被依赖拉回。
宿主在同一模块集下（`java --limit-modules <list>`）启动、`/api/health`、导入配置均通过。

**不能删**（删了不是少功能，是起不来/全站 TLS 失败）：
`java.base`、`java.logging`、`java.xml`、`java.security.jgss`、`jdk.httpserver`、
`java.sql`（Gson 内部引用）、`java.naming`（bcprov 引用）、`java.scripting`、
`jdk.charsets`（GBK）、`jdk.crypto.ec`（TLS）、`jdk.zipfs`、`jdk.unsupported`。

**Phase 2 未做**：`java.desktop`（21.2MB，Kotlin jar 的 `java.beans`、imageio/awt 会用到）、
`jdk.localedata`（15.9MB，只影响本地化日期格式）、`jdk.scripting.nashorn`（4.5MB，
`javax.script` 引擎）。删这三个到 ~72–75MB，但要先用实际 jar 源扫 class 引用并真机回归。

**恢复原版**：`prepare-runtime.sh` 每次都会重新下载完整 bundle，不跑 trim 即原版；
IPA 回滚直接重装 `ipa-test` 上的完整包（`Meow-unsigned-test.ipa`，发布记录里带 sha256）。
裁减产物（90MB）不入库，只由脚本生成。

**CI 接线**：`_ios.yml` 的 `Apply trimmed OpenJDK modules (Phase 1)` 在 `prepare-runtime.sh` 之后运行。
裁减需要 JDK 9 jlink（iOS runner 上只有 11/17/21/25），所以产物由本脚本在本地生成，
固定放在独立 release tag **`ios-openjdk9-modules-v1.0-lib`** 的资产
`openjdk9-ios-arm64-modules-phase1-v1.0-lib.zip`（**不进仓库、不挂 ipa-test、不用 latest**）。
CI 只下载 + 校验 `sha256 b871d4a0…`，覆盖 `build/openjdk/lib/modules`，再验模块数 56、关键模块、
raw < 110MB；IPA 打包后再验一次 modules 体积。资产里有 `manifest.json` 记录上游 bundle
（`Oct4Pie/lib-openjdk-9-ios` tag `v1.0-lib`，bundle sha256 `24adf2e6…`）、删除清单与恢复方式。
上游升级时重新生成并新建 tag；恢复=删除该 CI step，或重跑 `prepare-runtime.sh` 用完整 bundle。

## 已知风险 / 待验证

1. **JDK 9 静态库是 2020 年的构建**（Oct4Pie/lib-openjdk-9-ios）。它能在
   iOS 15~18 上启动与否只能在真机验证；现代 iOS 的信号/线程差异可能要补丁。
2. **cacerts**：预编译包里是 32 字节占位文件；构建脚本会换成构建机的真实信任库
   （PKCS12）。若 CI 没装 JDK，HTTPS 会失败。
3. **JVM 进程内、不能隔离**：一个坏 jar 只能靠 JVM 异常边界；native 崩溃会带走 App。
4. **性能**：Zero 是解释器，比 JIT 慢 5–20 倍；HTML 解析/搜索扇出要在真机量。
5. **9000 个 node_modules 的 danmu_api** 没有塞进 JVM；弹幕先走
   `/api/proxy/danmaku` 的后端/内置路径，端内 Python/Node 聚合器不在本分支范围。

## 许可

端内 JVM 来自 OpenJDK 9（GPLv2 + Classpath Exception），属于**侧载实验**，
不用于 App Store 分发；详见 `THIRD-PARTY-NOTICES.md`。
