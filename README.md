# mixR1：R1 音箱「小智语音 + 工作咩音乐」混合构建

本仓库只放**补丁和 GitHub Actions**，不镜像上游源码。构建时 Actions 会 checkout 上游项目，再按 `patches/` 打补丁。

- 上游：<https://github.com/shj4588/Phicomm_R1_XiaoZhi_Client>
- 工作咩：<https://github.com/zanjie1999/workdayAlarmClockAndroid>

## 为什么要混合

R1 的四麦阵列（`RK_MA4`）被原厂进程 `com.phicomm.speaker.device` **硬独占**（`subdevices_count=1, avail=0`，`owner_pid` 就是原厂进程）。独立 App 用 `AudioRecord`、`tinycap` 包括 shell 身份都录到 0 字节；无 root，绕不过去。

所以：

- **语音**必须留在寄生态（注入原厂进程，复用已打开的 fd），它能拿到四麦；
- **音乐/闹钟**交给工作咩，它在 `127.0.0.1:8080` 已有完整 HTTP 接口，自带网易云在线解析，**不需要 docker**；
- 两者之间只走 localhost HTTP，不碰设备权限。

## 用法

在 Actions 页面手动运行 **Build R1 APK (verify / mixed)**：

| 模式 | 行为 | 用途 |
|---|---|---|
| `verify` | 原样构建上游代码，不打补丁 | **先跑这个**，确认工具链和环境没问题 |
| `mixed` | 应用 `patches/` 后构建 | 出混合版 APK |

产物在对应 run 的 Artifacts 里；失败时另有日志 artifact。

## 补丁内容（`patches/apply_patch.py`）

只改 2 个源文件 + 新增 1 个类，不动 `PlayerBridge`（11896 行）和 `MusicResume`（863 行状态机）：

1. 新增 `v2src/cn/workbuddy/r1client/WorkdayProxy.java`
2. `XiaoZhiWs.java`：player / alarm 两个 MCP 分发改道；tools/list 发送前按白名单过滤
3. `XzBootstrap.java`：`onTtsStart` / `onTtsStop` 加两行，给工作咩音乐让路 / 接回

所有替换都是精确字符串 + assert，原文对不上立即失败。

**回退**：把 `WorkdayProxy.ENABLED` 改成 `false` 重新构建，行为与上游原版完全一致。

## 能力边界

工作咩 8080 已实测的接口：

- 无参：`/1key` `/stop` `/pause` `/resume` `/next` `/prev` `/volp` `/volm`
- 带参：`/playmusic?id=` `/playlist?id=` `/play?url=` `/timeStop?min=` `/addAlarm?hhmm=&type2=` `/delAlarm?hhmm=`
- 查询：`/status`（播放状态）、`/cfg.json`（音量/歌单/闹钟/配置）

因此混合版**不支持**：按歌名搜歌、跳转进度、收藏、单独停用某个闹钟。这些工具从 `tools/list` 里过滤掉，避免模型乱调。

TTS 让路只在"原本确实在播"时才暂停，说完接回；本来停着的不会被擅自启动。

## 风险

- Janus 注入会替换原厂 `com.phicomm.speaker.device`，原厂云知声语音随之消失；装机前务必备份原厂 APK。
- 工作咩 App 必须常驻，否则语音能听但不能放歌（会返回明确错误，不崩）。
- 官方环境说明只在 **Windows + Git Bash** 验证过，所以 workflow 用 `windows-latest`，不要改成 Ubuntu。
