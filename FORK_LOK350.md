# Wholphin · 荣耀智慧屏 LOK-350 兼容构建

这是 [Wholphin](https://github.com/damontecres/Wholphin) 的个人分支，只针对 **荣耀智慧屏 X1（LOK-350 / LOK-3xx，鸿鹄818 = Hi3751V811，HarmonyOS 1.0，2GB RAM）** 上的直连播放做兼容与性能调整，其余功能与上游一致。

**前提：服务端不转码，只直连。** 所有改动都在客户端完成，不会让 Jellyfin 起转码任务。

## 这个构建改了什么

1. **只走硬件解码器**（`HardwareOnlyVideoCodecSelector`）
   海思/HarmonyOS 的 MediaCodec 里，软件解码器（`c2.android.*`）常常声称支持比硬件解码器更高的 HEVC profile/level，media3 会优先选中它，结果是掉帧、卡顿甚至花屏。此构建把软件视频解码器从候选里剔除，强制回到鸿鹄818 的硬解通道；只有当某个编码格式完全没有硬解时，才回退到原来的候选列表。

2. **剥掉 HDR10+ 动态元数据**（`stripHdr10PlusMetadata`，复用上游的 `Hdr10PlusMaskingFilter`）
   这块屏只认 HDR10/HLG，没有 HDR10+ 通路。HDR10+ 片源的动态元数据喂给海思的显示链路，是黑屏/花屏的常见触发点之一。现在在码流层把 HDR10+ 的 SEI 剥掉，按普通 HDR10 播，**不经过服务器**。
   注意：HDR10 / HLG 本身仍按直连播，不再报"不支持"逼服务器转码。

3. **默认开启视频隧道（tunneling）**
   隧道模式让解码后的帧直接交给显示层，不经过 app 的合成，在这类电视 SoC 上掉帧明显更少。仍可在 设置 → 播放 → 实验性 里手动关掉（手动设置优先于默认值）。

4. **缓冲 15s / 40s，并加 128MB 字节上限**
   直连高码率 4K 时默认 50s 的缓冲在 2GB 内存上容易触发 GC 抖动；字节上限则防止单集把大半内存吃掉。

5. 设置里新增一个开关：**Disable Honor/HiSilicon compatibility mode**（设置 → 播放 → 实验性）。
   兼容模式按机型自动开启；想回到上游原版行为，打开这个开关即可，不用重新编译。

## 关于"某个片源还是播不了"

按代价从低到高排：

- **先关掉 tunneling 试一次**（设置 → 播放 → 实验性）。HDR + 隧道在这颗 SoC 上是已知的冲突组合，关掉隧道往往能出画面，代价是掉帧多一点。
- **杜比视界的片源基本无解**。P5 是 IPTPQc2 单独一层，P8/P7 的增强层这台电视也吃不下，不转码就是绿屏/黑屏，只能换片源或另存一份 SDR 版本。
- 10bit HEVC 的 4K 高码率本身就贴着这颗芯片的上限，掉帧属于预期内。

## 安装

下载 `Wholphin-default-debug-*.apk`，用 U 盘 / 当贝市场 / `adb install` 之类的方式装到电视上。

注意这是 **debug 构建**，包名是 `com.github.damontecres.wholphin.debug`，可以和官方版 Wholphin 共存，互不影响，方便对比。第一次装需要允许"安装未知来源应用"。

## 自己重新编译

推送到本仓库的 `lok350` 分支（或手动触发 Actions 里的 `LOK-350 build`）就会自动编译，产物会更新到 Releases 里的 `lok350` 标签下。

本地编译需要 JDK 21 + Android SDK（compileSdk 37）：

```bash
./gradlew assembleDefaultDebug
```

## 没验证到的部分

- 本仓库在 CI 上不带 wholphin-extensions 的私有源，因此 **没有 libmpv 和 ffmpeg/AV1 软解扩展**（MPV 后端不可用，ExoPlayer 后端完整）。需要 MPV 的话得自己配 `WholphinExtensionsUsername/Password` 仓库凭据。
- 以上改动是按 Hi3751V811 + HarmonyOS 1.0 的已知行为做的，没有在真机上逐项 A/B 过。哪一项对你无效或反而更糟，翻掉对应的常量/开关即可。