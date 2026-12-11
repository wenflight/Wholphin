# Wholphin · 荣耀智慧屏 LOK-350 兼容构建

这是 [Wholphin](https://github.com/damontecres/Wholphin) 的个人分支，只针对 **荣耀智慧屏 X1（LOK-350 / LOK-3xx，鸿鹄818 = Hi3751V811，HarmonyOS 1.0，2GB RAM）** 上的直连播放做兼容与性能调整，其余功能与上游一致。

**前提：视频一律不转码。** 4K HEVC 重编码这台 NAS 扛不住，所以视频轨永远是原始码流。在这个前提下有两种播放方式：

- **Direct Play**：文件原样直连，服务端只当文件服务器；
- **Direct Stream（重封装）**：视频 `-c:v copy` 原样转发，**只有音频被重编码成 AAC 立体声**。实测 i5-4278U 上 `speed≈20x`，CPU 占用可以忽略，弱 NAS 也够用。

服务端需要打开「允许重封装」和「允许音频转码」，**「允许视频转码」保持关闭**。

## 这个构建改了什么

0. **音频按真实解码能力上报 + 按编码选择重封装容器 + 强制立体声**（修"Unable to get media URL"和 H264 卡缓冲）
   这个 CI 构建拿不到上游私有的 ffmpeg 解码扩展，所以 ExoPlayer 只能依赖系统 MediaCodec。原版 DeviceProfile 却声明支持 AC3/E-AC3/DTS/TrueHD 等编码，于是服务端放心直连，客户端选轨时发现音频 `UNSUPPORTED`，转而请求转码；服务端又不转视频，最终一个 URL 都拿不到，弹出 "Unable to get media URL from the server"。
   现在在这台电视上只声明平台真正能解的音频（AAC/MP3/FLAC/OPUS/VORBIS/PCM），其余让服务端走 Direct Stream：视频 copy、音频转 AAC。**HEVC 使用 MKV + HTTP**（ExoPlayer 对 TS 里的 HEVC 支持差），**H264 使用 HLS + TS**（实测 H264 被切到 MKV 后会反复卡在同一时间戳，而 NAS 已高速完成 remux，因此不能再用同一条 progressive MKV 路径）。
   另外把声道数限制为 2：实测服务端按原片转成 AAC 5.1 后，海思的 AudioFlinger 创建 6 声道 PCM 轨直接报 `createTrack returned error -38`（机身喇叭只接受立体声）。

1. **解码器排序**（`HiSiliconVideoCodecSelector`）
   海思/HarmonyOS 的 MediaCodec 里有两类坑：软件解码器（`c2.android.*`）常常声称支持比硬件解码器更高的 HEVC profile/level，media3 会优先选中它，结果是掉帧、卡顿甚至花屏；而同一颗芯片又把同一个编码器暴露两份——旧的 `OMX.hisi.*` 和新的 `c2.hisi.*`。OMX 是老通路，10bit HEVC 在它上面容易回填 8bit 缓冲，表现就是**发绿/发灰**。
   现在把软件解码器剔除（只在完全没有硬解时才回退），并按 `c2.* → OMX.* → 其他`、非 `.secure` 优先的顺序排序。只有某个编码格式完全没有硬解时，才退回原始候选列表。

2. **仅对 HDR10 / HDR10+ 保持 SDR 窗口，杜比视界保持原通路**
   真机对照已经收敛到 HDR10 / BT.2020 / SMPTE2084 显示通路：两部 HDR10 片绿紫花屏，而 10bit HEVC 的 SDR 片、8bit H264 的 SDR 片和杜比视界片颜色正常。强制请求 `COLOR_MODE_HDR` 对纯 HDR10 / HDR10+ 会送进有问题的显示链路，因此这两类保持 SDR 窗口，让系统做常规的 HDR→SDR 转换；**杜比视界仍请求 HDR 窗口，不改变已经正常的播放路径**。HDR10 / HDR10+ 的颜色可能不如真正的 HDR 输出鲜艳，但目标是先消除绿紫花屏，且不需要服务端转视频。

3. **剥掉 HDR10+ 动态元数据**（`stripHdr10PlusMetadata`，复用上游的 `Hdr10PlusMaskingFilter`）
   这块屏只认 HDR10/HLG，没有 HDR10+ 通路。HDR10+ 片源的动态元数据喂给海思的显示链路，是黑屏/花屏的常见触发点之一。现在在码流层把 HDR10+ 的 SEI 剥掉，按普通 HDR10 播，**不经过服务器**。
   注意：HDR10 / HLG 本身仍按直连播，不再报"不支持"逼服务器转码。

4. **解不了的片源自动交给外部播放器（MX Player 兜底）**
   直连播放出错、解码器直接拒绝这个片源，**或服务端干脆一个 URL 都给不出来**（需要转码但转码被禁用）时，不再停在错误页，而是把播放进度交给已安装的外部播放器。兼容模式下会优先挑 MX Player，其次是 VLC；都没有时才弹系统选择器。
   设置里可以在 设置 → 播放 → 实验性 里关掉这一行为（**Don't fall back to an external player**），关掉后就恢复成显示播放错误。也可以先在 设置 → 播放 → 外部播放器 里手动指定要用的播放器。
   这样做的前提是：MX Player 自带解封装和解码通路，能播这类畸形码流。

5. **默认关闭视频隧道（tunneling）**
   HDR + 隧道在这颗 SoC 上存在冲突。兼容模式现在默认关闭 tunneling，让 decoded frame 回到普通 Surface 合成路径，配合 SDR 窗口处理 HDR10 花屏。仍可在 设置 → 播放 → 实验性 里手动打开做 A/B（手动设置优先于默认值）。

6. **缓冲 15s / 40s，并加 128MB 字节上限**
   直连高码率 4K 时默认 50s 的缓冲在 2GB 内存上容易触发 GC 抖动；字节上限则防止单集把大半内存吃掉。

7. 设置里新增两个开关（设置 → 播放 → 实验性）：
   - **Disable Honor/HiSilicon compatibility mode**：兼容模式按机型自动开启；想回到上游原版行为，打开这个开关即可，不用重新编译。
   - **Don't fall back to an external player**：关掉外部播放器兜底。

## 关于"某个片源还是播不了"

按代价从低到高排：

- **HDR 片先保持 tunneling 关闭并完整重装本版再测**。如果仍花屏，再到 设置 → 播放 → 实验性 手动打开 tunneling 做一次反向 A/B；播放页的新日志会明确打印实际生效的 tunneling 和 HDR 窗口决策。
- **杜比视界不要套用 HDR10 的兼容处理**。真机上 DV 已能正常播放，本版会保留 DV 的 HDR 窗口；只有单独标记为 HDR10 / HDR10+ 的片源才强制 SDR 窗口。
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