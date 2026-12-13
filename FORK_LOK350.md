# Wholphin · 荣耀智慧屏 LOK-350 兼容构建

这是 [Wholphin](https://github.com/damontecres/Wholphin) 的个人分支，针对 **荣耀智慧屏 X1（LOK-350 / LOK-3xx，鸿鹄818 = Hi3751V811，HarmonyOS 1.0，2GB RAM）** 的 Jellyfin 播放做兼容调整，其余功能与上游一致。

## 本版的核心方案：完整解码扩展 + 原始文件 Direct Play

本版已经把上游扩展仓库公开 CI 产物中的 **FFmpeg、AV1 和完整 libmpv AAR** 放进 `app/libs`（仅保留这台电视使用的 arm64-v8a 原生库），不再使用 MPV stub，也不再依赖无法匿名访问的 GitHub Packages 私有 Maven。AAR 来源：

- 仓库：`damontecres/wholphin-extensions`
- 公开 CI run：`42729749420`
- 产物：`wholphin-mpv-aar`

LOK 上推荐使用 **ExoPlayer + FFmpeg 音频扩展**，视频优先走原始文件的 **Direct Play**：

- 视频不重编码、不重封装，保留原始 MKV，由客户端剥离导致海思 `OMX.hisi.video.decoder.hevc` 花屏的 HDR `ColorInfo` 元数据；
- 兼容层默认将含 HDR10 兼容层的杜比视界 Profile 8（`dvhe.08` / `dvh1.08`，即 `DOVIWithHDR10` / `DOVIWithHDR10Plus`）降级走普通 HEVC 解码，并同样剥离 `ColorInfo` 与 HDR10+ SEI，使其与 HDR10/HDR10+ 使用同一条已验证正常的播放路径；仅纯杜比视界 Profile 5（`dvhe.05`，无 HDR10 基础层）在不支持杜比视界的电视上无法通过直连还原准确色彩；
- E-AC3、AC3、DTS、TrueHD 等音频由客户端自带解码器处理，不再因为系统 MediaCodec 不认 E-AC3 而要求服务端转音频；
- 多声道 PCM 由 Media3 的恒定功率混音矩阵在客户端转成立体声，保留中置对白，避开海思 AudioFlinger 创建 6 声道 AudioTrack 时的 `createTrack returned error -38`；这条路径强制关闭不支持 PCM 处理的 audio offload；
- 所有 HDR10 / HDR10+ / Profile 8 均强制保持 SDR 窗口。

MPV 仅作为手动实验后端保留，不再强制选择。真机日志显示它在这台电视上会直接 Surface 解码启动失败，随后退到 `mediacodec-copy`，把 Main10 转成 8bit NV12 并错误标记为 BT.709，导致 HDR 和杜比视界全部花屏。

这也意味着正常情况下 NAS 不再参与转码或 remux，只负责读取并发送原文件。只有客户端确实无法 Direct Play 时才保留 Direct Stream 兜底：HEVC 使用 MKV + HTTP，H264 使用 HLS + TS，音频转 AAC/MP3；服务端“允许视频转码”仍可保持关闭。

## 为什么改走这条路

前面的版本只能使用系统解码器，因此采用“视频 copy、音频在 NAS 转 AAC 立体声”的 Direct Stream。真机测试发现：

- H264 的《野兽之心》在 progressive MKV remux 路径上反复卡在同一位置，但 NAS 已高速完成 remux；
- HDR10 / HDR10+ 片源绿紫花屏，SDR 和杜比视界正常；
- 同样的 HDR10 片源在飞牛影视和 MX Player 上可以正常播放，证明电视的 HDR10 硬件与显示能力本身没有问题。

因此继续调整服务端 remux 参数不是根治办法。补回上游完整的 MPV/FFmpeg 解码栈后，可以直接播放原文件，同时消除“音频能力虚报”和“remux 显示异常”这两个根因。

## 保留的兼容措施

- **海思解码器排序**：ExoPlayer 回退路径剔除会虚报能力的软解，优先硬件 Codec2，其次 OMX。
- **HDR10+ 动态元数据剥离**：通过 `BitstreamFilteringCodecAdapterFactory` 同时覆盖 `video/dolby-vision` 与 `video/hevc`（修复之前仅作用于杜比视界而遗漏纯 HDR10+ HEVC 轨道的问题），并清理 `KEY_HDR10_PLUS_INFO`；MPV 路径由自身渲染器处理。
- **优先使用内置 FFmpeg 音频扩展并兜底立体声限幅**：LOK 兼容模式下默认优先走 `EXTENSION_RENDERER_MODE_PREFER` 启用 `FfmpegAudioRenderer`（除非手动禁用扩展），并在回退 Direct Stream 的转码配置中限制 `maxAudioChannels = "2"`，避免服务端输出 `-ac 6`。
- **默认剥离 HDR `ColorInfo` 并降级杜比视界 Profile 8（开箱即用）**：LOK 兼容模式下默认开启 `HevcColorInfoStripExtractorsFactory`，在 `MediaCodec.configure()` 前省略 HDR `ColorInfo`（匹配 MX Player HW+ 最小化配置），并将 `dvhe.08` / `dvh1.08` 降级为普通 HEVC 走 HDR10 基础层，解决 HDR10 / HDR10+ / Profile 8 绿紫花屏；同时强制使用 SDR 窗口。实验性设置中保留了 **Keep HDR color metadata in MediaCodec format**（默认关闭）供调试切换。
- **默认关闭 ExoPlayer tunneling**：手动设置仍优先。
- **15s / 40s 缓冲和 128MB 上限**：避免 2GB 内存被高码率缓冲吃满。
- **播放失败带进度转交外部播放器**：优先 MX Player，其次 VLC；服务端完全不给 URL 时也会尝试兜底。

设置 → 播放 → 实验性 中仍可：

- 打开 **Disable Honor/HiSilicon compatibility mode** 回到上游行为，也可用于手动比较 ExoPlayer；
- 打开 **Don't fall back to an external player** 关闭外部播放器兜底；
- 打开 **Keep HDR color metadata in MediaCodec format** 仅用于调试对比（关闭状态下默认剥离 HDR `ColorInfo` 并降级 Profile 8）。

## 安装与自动更新

- 从 [Releases](https://github.com/wenflight/Wholphin/releases/latest) 下载 `Wholphin-arm64-v8a.apk`（推荐）或通用包 `Wholphin.apk`，用 U 盘、当贝市场或 `adb install` 安装。
- 本分支构建的是使用独立签名密钥签名的 **正式 Release 版**（包名与官方一致：`com.github.damontecres.wholphin`），应用内自动更新默认指向 `wenflight/Wholphin`，后续每日同步上游产生新版本后可直接在电视端自动检查并覆盖升级。
- **首次从官方原版或早期 Debug 测试版切换安装本版时，因应用签名不同，需先卸载旧版再安装。**

## 自动同步上游与重新编译

工作流 [.github/workflows/lok350.yml](.github/workflows/lok350.yml) 已配置为：

1. **每日定时检查上游正式 Release**：每天 UTC 20:00（北京时间次日 04:00）自动查询 `damontecres/Wholphin` 的最新正式版 Release（`releases/latest`，忽略 `main` 分支开发提交和预发布版）；仅当上游发布新的正式 Release 时，才将该 Release 标签合并进 `lok350` 并自动编译发布签名 Release APK（若出现合并冲突会自动中止并在本仓库创建 Issue 提醒）。
2. **手动/推送触发**：向 `lok350` 分支推送提交，或在 Actions 中手动运行 `LOK-350 Release & Upstream Sync`，均会编译签名 Release APK 并发布到 Releases。

本地编译 Release 版需要 JDK 21 + Android SDK（compileSdk 37）：

```bash
./gradlew assembleDefaultRelease
```

解码扩展已随仓库放在 `app/libs`，Gradle 会优先使用这些本地 AAR，不需要 `WholphinExtensionsUsername/Password`。

## 验证重点

1. 在播放设置中确认播放器后端为 **ExoPlayer**（切勿使用 **MPV**，LOK 上 MPV 会退回 `mediacodec-copy` 导致 10bit HDR 花屏），**Media Extensions** 不要设为 Disabled，且 **HDR formats** 保持默认 **Auto**（不要手动禁用 Dolby Vision，否则服务端会重封装而不是 DirectPlay Profile 8）；播放页应显示 **Backend: EXO_PLAYER**、**Play method: DirectPlay**、原始容器 MKV。
2. 《蜘蛛侠》《绵羊侦探团》等 HDR10 / HDR10+ 片源应默认直接正常播放，无需再手动改实验开关。
3. 《超级少女》《海洋奇缘》《星球大战》等 `DOVIWithHDR10` / `DOVIWithHDR10Plus`（Profile 8）片源应降级为 HEVC HDR10 基础层并正常出画，不再绿紫花屏。
4. 《野兽之心》应能越过之前固定卡住的位置，E-AC3 由本机 FFmpeg 解码并混成立体声。

如果仍有异常，请上传包含当次播放过程的日志，并注明片名和选择的后端；新版日志会记录实际后端、HDR 窗口、audio offload 和立体声混音配置。
