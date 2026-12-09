#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
对 Phicomm_R1_XiaoZhi_Client 打「工作咩混合模式」补丁。

设计原则：
  - 所有替换都用精确字符串 + assert，原文对不上就立刻失败，不做模糊匹配。
  - 只改 2 个源文件 + 复制 1 个新类 + 改 1 个 smali 唤醒词，不动 PlayerBridge / MusicResume 等大文件。
  - WorkdayProxy.ENABLED=false 时行为与上游原版一致，可安全回退。

用法：
    python apply_patch.py <device目录> <WorkdayProxy.java路径>
"""
import io
import os
import shutil
import sys

DEVICE = os.path.abspath(sys.argv[1])
PROXY_SRC = os.path.abspath(sys.argv[2])
V2 = os.path.join(DEVICE, "v2src", "cn", "workbuddy", "r1client")
UP_PATH = os.path.join(DEVICE, "uni_smali", "com", "unisound", "vui",
                       "util", "UserPerferenceUtil.smali")


def read(path):
    with io.open(path, encoding="utf-8") as f:
        return f.read()


def write(path, text):
    with io.open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(text)


def replace_once(text, old, new, label):
    count = text.count(old)
    if count != 1:
        raise SystemExit("PATCH FAIL [%s]: expected 1 match, found %d" % (label, count))
    print("  ok  %s" % label)
    return text.replace(old, new, 1)


def replace_exact(text, old, new, expect, label):
    count = text.count(old)
    if count != expect:
        raise SystemExit("PATCH FAIL [%s]: expected %d match, found %d"
                         % (label, expect, count))
    print("  ok  %s (x%d)" % (label, count))
    return text.replace(old, new)


# ---------------------------------------------------------------- 0. 前置检查
for name in ("XiaoZhiWs.java", "XzBootstrap.java"):
    if not os.path.isfile(os.path.join(V2, name)):
        raise SystemExit("缺少源文件: " + os.path.join(V2, name))
if not os.path.isfile(PROXY_SRC):
    raise SystemExit("缺少 WorkdayProxy.java: " + PROXY_SRC)
if not os.path.isfile(UP_PATH):
    raise SystemExit("缺少 smali: " + UP_PATH)

# ---------------------------------------------------------------- 1. 新类
dst = os.path.join(V2, "WorkdayProxy.java")
shutil.copyfile(PROXY_SRC, dst)
print("  ok  复制 WorkdayProxy.java")

# ---------------------------------------------------------------- 2. XiaoZhiWs
p = os.path.join(V2, "XiaoZhiWs.java")
s = read(p)

s = replace_once(s,
    """        if (name.startsWith(PLAYER_PREFIX)) {
            ret = PlayerBridge.dispatch(name.substring(PLAYER_PREFIX.length()), args);
            isError = ret.startsWith("ERR");
        } else if (name.startsWith(LIGHT_PREFIX)) {""",
    """        if (name.startsWith(PLAYER_PREFIX)) {
            String op = name.substring(PLAYER_PREFIX.length());
            ret = WorkdayProxy.ENABLED
                    ? WorkdayProxy.dispatch(op, args)
                    : PlayerBridge.dispatch(op, args);
            isError = ret.startsWith("ERR");
        } else if (name.startsWith(LIGHT_PREFIX)) {""",
    "player 分发改道")

s = replace_once(s,
    """        } else if (name.startsWith(ALARM_PREFIX)) {
            // v1.3.245：闹钟与 web 的 /api/act?op=alarm_* 走同一个 Alarm.mcp 入口
            ret = Alarm.mcp(name.substring(ALARM_PREFIX.length()), args);
            isError = ret.startsWith("ERR");""",
    """        } else if (name.startsWith(ALARM_PREFIX)) {
            // v1.3.245：闹钟与 web 的 /api/act?op=alarm_* 走同一个 Alarm.mcp 入口
            String op = name.substring(ALARM_PREFIX.length());
            ret = WorkdayProxy.ENABLED
                    ? WorkdayProxy.alarm(op, args)
                    : Alarm.mcp(name.substring(ALARM_PREFIX.length()), args);
            isError = ret.startsWith("ERR");""",
    "alarm 分发改道")

s = replace_once(s,
    """            JSONObject result = new JSONObject();
            result.put("tools", tools);
            sendMcpResult(id, result);""",
    """            WorkdayProxy.filterTools(tools);
            JSONObject result = new JSONObject();
            result.put("tools", tools);
            sendMcpResult(id, result);""",
    "tools/list 过滤插入")

write(p, s)

# ---------------------------------------------------------------- 3. XzBootstrap（TTS 让路）
p = os.path.join(V2, "XzBootstrap.java")
s = read(p)

s = replace_once(s,
    """            public void onTtsStart() { SessionController s = session; if (s != null) s.onTtsStart(); }""",
    """            public void onTtsStart() { WorkdayProxy.duckForTts(); SessionController s = session; if (s != null) s.onTtsStart(); }""",
    "TTS 开始时给工作咩音乐让路")

s = replace_once(s,
    """            public void onTtsStop() { SessionController s = session; if (s != null) s.onTtsStop(); }""",
    """            public void onTtsStop() { SessionController s = session; if (s != null) s.onTtsStop(); WorkdayProxy.restoreAfterTts(); }""",
    "TTS 结束后接回工作咩音乐")

write(p, s)

# ---------------------------------------------------------------- 4. 唤醒词改回小讯小讯
# 上游 v1.3.71 把原厂声学模型认得的「小讯小讯」硬编码成了「小智小智」，
# 3448 原厂 USC 模型对后者置信度不足 → 只有 partial、无 BUS WAKEUP。
# getDefaultWakeupWord / getMainWakeupWord 两处 const-string 都要改。
p = UP_PATH
s = read(p)
s = replace_exact(s,
    'const-string v0, "\\u5c0f\\u667a\\u5c0f\\u667a"',
    'const-string v0, "\\u5c0f\\u8baf\\u5c0f\\u8baf"',
    2,
    "唤醒词 小智小智 -> 小讯小讯")
write(p, s)

print("PATCH OK")
