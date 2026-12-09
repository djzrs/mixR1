package cn.workbuddy.r1client;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * 工作咩能力代理：把 self.r1player.* / self.r1alarm.* 转发给同机运行的
 * 工作咩闹钟（127.0.0.1:8080）。
 *
 * 背景：R1 的四麦阵列被原厂进程（本进程）硬独占，独立 App 打不开；
 * 所以语音留在寄生态，音乐/闹钟交给工作咩的 Go 引擎，两者用 localhost HTTP 对接。
 *
 * 设计原则：
 * 1. ENABLED=false 时，XiaoZhiWs 完全走原来的 PlayerBridge / Alarm，零行为变化。
 * 2. 工具列表按白名单过滤，模型看不到工作咩不支持的工具，不会乱调。
 * 3. TTS 期间自动给工作咩的音乐让路（duckForTts / restoreAfterTts），
 *    且只暂停"原本就在播"的音乐，不擅自启动播放。
 * 4. 任何 HTTP 失败都以 "ERR" 开头返回，沿用 XiaoZhiWs 既有错误判定。
 */
public final class WorkdayProxy {

    private static final String TAG = "R1CLIENT";
    private static final String BASE = "http://127.0.0.1:8080";
    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int READ_TIMEOUT_MS = 4000;

    /** 总开关。出问题时改为 false 重新构建，即回到原版行为。 */
    public static volatile boolean ENABLED = true;

    private static final String DOWN =
            "工作咩闹钟没有响应（127.0.0.1:8080），请确认它的 App 还在运行";

    /** 支持的播放工具白名单（其余工具在 tools/list 里直接不出现） */
    private static final Set<String> PLAYER_OPS = new HashSet<>(Arrays.asList(
            "play", "resume", "pause", "stop", "next", "prev", "volume",
            "playing", "list", "play_song", "play_online", "play_index", "play_radio",
            "random", "random_online"));

    /** 支持的闹钟工具白名单 */
    private static final Set<String> ALARM_OPS = new HashSet<>(Arrays.asList(
            "list", "add", "del", "dismiss", "vol"));

    /** 是否由我们为了 TTS 而暂停过音乐（避免把本来停着的音乐启动起来） */
    private static volatile boolean pausedByUs = false;

    private WorkdayProxy() {
    }

    // ------------------------------------------------------------------ 工具过滤

    public static boolean isSupportedPlayerOp(String op) {
        return PLAYER_OPS.contains(op);
    }

    public static boolean isSupportedAlarmOp(String op) {
        return ALARM_OPS.contains(op);
    }

    /**
     * 在 tools/list 发出前剔除不支持的工具，并把留下来的工具描述改成
     * 工作咩真实支持的语义。
     *
     * 上游描述是按它自己的「本地曲库 + 自动在线搜索」写的（play_song 要 title、
     * play_index 要序号、random 是入口）。工作咩只有「按数字 ID 播放」和
     * 「按歌单 ID 播放」，没有按歌名搜索的 HTTP 接口。描述不改的话模型会
     * 稳定地传 title / index，然后被我们判成「缺少歌曲 id」。
     */
    public static void filterTools(JSONArray tools) {
        if (!ENABLED || tools == null) {
            return;
        }
        try {
            for (int i = tools.length() - 1; i >= 0; i--) {
                JSONObject t = tools.optJSONObject(i);
                if (t == null) {
                    continue;
                }
                String name = t.optString("name", "");
                if (name.startsWith("self.r1player.")) {
                    String op = name.substring("self.r1player.".length());
                    if (!isSupportedPlayerOp(op)) {
                        tools.remove(i);
                        continue;
                    }
                    rewriteDescription(t, op);
                } else if (name.startsWith("self.r1alarm.")) {
                    if (!isSupportedAlarmOp(name.substring("self.r1alarm.".length()))) {
                        tools.remove(i);
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "workday filterTools: " + t);
        }
    }

    /** 把上游工具说明改成工作咩（只有数字 ID / 歌单 ID）能兑现的说法。 */
    private static void rewriteDescription(JSONObject t, String op) {
        String desc;
        if ("random".equals(op) || "random_online".equals(op)) {
            desc = "开始播放音乐。用户说「播放音乐」「放歌」「随便放」「来点音乐」"
                    + "「随机放」等、没有指定具体歌名时一律用它，从默认歌单开始放，"
                    + "不需要任何参数。这是让音箱出声的首选入口，不要用 play_song。"
                    + "它会一直播下去，不用一首首点。";
        } else if ("play_song".equals(op)) {
            desc = "播放指定的一首歌。工作咩只认数字歌曲 ID，必须传 id（例如 1973314938），"
                    + "不要把歌名原样传进来。用户说了一个歌名但你不知道它的数字 ID 时，"
                    + "改用 random 播放默认歌单，不要反复回复「缺少歌曲 ID」。"
                    + "用户只是说「播放音乐」而没点歌时，也改用 random。";
        } else if ("play_index".equals(op)) {
            desc = "播放指定 ID 的歌曲。工作咩没有曲库序号，请传 id（数字歌曲 ID），"
                    + "不要传从 1 开始的序号。不知道 ID 时用 random。";
        } else if ("play".equals(op)) {
            desc = "继续播放（接暂停处）。这不会选歌；用户要开始听音乐请用 random。";
        } else if ("list".equals(op) || "playing".equals(op)) {
            desc = "查看当前播放状态（歌名、是否暂停）。工作咩没有可查询的本地曲库清单，"
                    + "不要用它来数歌手或列歌。";
        } else if ("play_radio".equals(op)) {
            desc = "播放网络电台，需要传 url（音频直链）。";
        } else if ("volume".equals(op)) {
            desc = "设置音量 0~100，传 v（整数）。";
        } else {
            return;
        }
        // 参数名也对齐：模型看到 schema 要 title / index 就还会继续传错的字段
        try {
            t.put("description", desc);
            JSONObject schema = t.optJSONObject("inputSchema");
            if (schema != null) {
                JSONObject props = schema.optJSONObject("properties");
                if (props != null) {
                    if ("play_song".equals(op) || "play_index".equals(op)) {
                        props.remove("title");
                        props.remove("songTitle");
                        props.remove("index");
                        props.put("id", propDef("数字歌曲 ID"));
                    } else if ("random".equals(op) || "random_online".equals(op)
                            || "list".equals(op) || "playing".equals(op) || "play".equals(op)) {
                        props = new JSONObject();
                        schema.put("properties", props);
                    } else if ("play_radio".equals(op)) {
                        props.remove("name");
                        props.put("url", propDef("电台音频直链"));
                    } else if ("volume".equals(op)) {
                        props.remove("level");
                        props.put("v", propDef("0~100"));
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static JSONObject propDef(String desc) {
        JSONObject p = new JSONObject();
        try {
            p.put("type", "string");
            p.put("description", desc);
        } catch (Throwable ignored) {
        }
        return p;
    }

    // ------------------------------------------------------------ TTS 让路 / 恢复

    /**
     * 小智开口前调用。只有"原本确实在播放"才暂停，并记录欠账；
     * 本来就是停止/暂停状态则什么都不做。
     */
    public static void duckForTts() {
        if (!ENABLED) {
            return;
        }
        JSONObject st = json("/status");
        if (st == null) {
            return;
        }
        boolean stop = st.optBoolean("isStop", false);
        boolean paused = st.optBoolean("isPaused", false);
        if (!stop && !paused) {
            pausedByUs = action("/pause");
            if (pausedByUs) {
                Log.i(TAG, "workday music ducked for TTS");
                SessionLog.i("workday music ducked for TTS");
            }
        }
    }

    /** 小智说完话后调用。只接回我们自己暂停的那一次。 */
    public static void restoreAfterTts() {
        if (!ENABLED) {
            return;
        }
        if (!pausedByUs) {
            return;
        }
        pausedByUs = false;
        if (action("/resume")) {
            Log.i(TAG, "workday music restored after TTS");
            SessionLog.i("workday music restored after TTS");
        }
    }

    // ------------------------------------------------------------------ HTTP

    private static String httpGet(String path) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(BASE + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setUseCaches(false);
            int code = conn.getResponseCode();
            boolean good = code >= 200 && code < 300;
            InputStream in = good ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) {
                return good ? "" : null;
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            return good ? sb.toString() : null;
        } catch (Throwable t) {
            Log.w(TAG, "workday GET " + path + " 失败: " + t);
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static boolean action(String path) {
        return httpGet(path) != null;
    }

    private static boolean command(String command) {
        return httpGet("/echo?msg=" + enc(command)) != null;
    }

    /**
     * 播放工作咩配置的默认歌单。用 /playlist?id= 而不是 /1key：
     * 前者是明确的「开始放这个歌单」，后者是开关，再点一次会停。
     */
    private static boolean playDefaultList() {
        JSONObject cfg = json("/cfg.json");
        String id = cfg == null ? "" : cfg.optString("defPlayListId", "");
        if (!id.isEmpty() && action("/playlist?id=" + enc(id))) {
            Log.i(TAG, "workday play default playlist " + id);
            return true;
        }
        // 兜底：/1key（先看状态，已经在播就不点，避免被它停掉）
        JSONObject st = json("/status");
        if (st != null && !st.optBoolean("isStop", true)) {
            return true;
        }
        return action("/1key");
    }

    private static JSONObject json(String path) {
        String s = httpGet(path);
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return new JSONObject(s);
        } catch (Throwable t) {
            Log.w(TAG, "workday json " + path + " 解析失败: " + t);
            return null;
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static String err(String text) {
        return "ERR" + text;
    }

    // ------------------------------------------------------------------ 播放

    public static String dispatch(String op, JSONObject args) {
        try {
            switch (op) {
                case "random":
                case "random_online": {
                    return playDefaultList() ? "已开始播放默认歌单" : err(DOWN);
                }
                case "play":
                case "resume": {
                    String url = args == null ? "" : args.optString("url", "");
                    String id = args == null ? "" : args.optString("id", "");
                    if (!url.isEmpty()) {
                        return action("/play?url=" + enc(url)) ? "开始播放" : err(DOWN);
                    }
                    if (!id.isEmpty()) {
                        return action("/playmusic?id=" + enc(id)) ? "开始播放歌曲 " + id : err(DOWN);
                    }
                    return playDefaultList() ? "已开始播放默认歌单" : err(DOWN);
                }
                case "pause":
                    return action("/pause") ? "已暂停" : err(DOWN);
                case "stop":
                    pausedByUs = false;
                    return action("/stop") ? "已停止播放" : err(DOWN);
                case "next":
                    return action("/next") ? "已切到下一首" : err(DOWN);
                case "prev":
                    return action("/prev") ? "已切到上一首" : err(DOWN);
                case "volume": {
                    int v = args == null ? -1 : args.optInt("v", -1);
                    if (v < 0) {
                        JSONObject cfg = json("/cfg.json");
                        return cfg == null ? err(DOWN) : "当前音量 " + cfg.optString("volDefault", "?");
                    }
                    return command("vol " + v) ? "音量已设为 " + v : err(DOWN);
                }
                case "playing":
                case "list":
                    return describeNowPlaying();
                case "play_song":
                case "play_online":
                case "play_index": {
                    String id = args == null ? "" : args.optString("id", "");
                    if (id.isEmpty() && args != null) {
                        id = args.optString("songId", "");
                    }
                    if (id.isEmpty()) {
                        // 模型偶尔仍会按老描述传 title/index。工作咩没有搜歌接口，
                        // 与其报「缺少歌曲 id」让用户去网页控制台，不如直接开始放歌。
                        return playDefaultList()
                                ? "已开始播放默认歌单（工作咩暂不支持按歌名点播，请在网页控制台查歌曲 ID）"
                                : err(DOWN);
                    }
                    return action("/playmusic?id=" + enc(id)) ? "开始播放歌曲 " + id : err(DOWN);
                }
                case "play_radio": {
                    String url = args == null ? "" : args.optString("url", "");
                    if (url.isEmpty()) {
                        return err("缺少电台地址");
                    }
                    return action("/play?url=" + enc(url)) ? "开始播放电台" : err(DOWN);
                }
                default:
                    return err("工作咩模式不支持该操作：" + op);
            }
        } catch (Throwable t) {
            Log.w(TAG, "workday dispatch " + op + " 异常: " + t);
            return err("命令执行异常：" + t);
        }
    }

    private static String describeNowPlaying() {
        JSONObject st = json("/status");
        if (st == null) {
            return err(DOWN);
        }
        boolean stop = st.optBoolean("isStop", false);
        boolean paused = st.optBoolean("isPaused", false);
        String title = st.optString("nowPlaying", "");
        if (stop || title.isEmpty()) {
            return "当前没有在播放";
        }
        return (paused ? "已暂停：" : "正在播放：") + title;
    }

    // ------------------------------------------------------------------ 闹钟

    public static String alarm(String op, JSONObject args) {
        try {
            switch (op) {
                case "list":
                    return alarmList();
                case "add":
                    return alarmAdd(args);
                case "del":
                    return alarmDel(args);
                case "dismiss":
                    pausedByUs = false;
                    return action("/stop") ? "已停止本次响铃" : err(DOWN);
                case "vol": {
                    JSONObject cfg = json("/cfg.json");
                    if (cfg == null) {
                        return err(DOWN);
                    }
                    return "闹钟音量 " + cfg.optString("volAlarm", "?") + "，需要在网页控制台修改";
                }
                default:
                    return err("工作咩模式不支持该闹钟操作：" + op);
            }
        } catch (Throwable t) {
            Log.w(TAG, "workday alarm " + op + " 异常: " + t);
            return err("闹钟操作异常：" + t);
        }
    }

    private static String alarmList() {
        JSONObject cfg = json("/cfg.json");
        if (cfg == null) {
            return err(DOWN);
        }
        JSONObject alarm = cfg.optJSONObject("alarm");
        if (alarm == null || alarm.length() == 0) {
            return "当前没有设置闹钟";
        }
        List<String> times = new ArrayList<>();
        Iterator<String> it = alarm.keys();
        while (it.hasNext()) {
            times.add(it.next());
        }
        Collections.sort(times);
        StringBuilder sb = new StringBuilder("当前闹钟：");
        int i = 1;
        for (String time : times) {
            sb.append("\n").append(i++).append(". ").append(time)
              .append("　重复类型 ").append(String.valueOf(alarm.opt(time)));
        }
        return sb.toString();
    }

    private static String alarmAdd(JSONObject args) {
        if (args == null) {
            return err("缺少闹钟参数");
        }
        int hour = args.optInt("hour", -1);
        int minute = args.optInt("minute", 0);
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return err("时间不合法");
        }
        String types = typesOf(args);
        if (types.isEmpty()) {
            return err("缺少重复方式");
        }
        String hhmm = String.format("%02d%02d", hour, minute);
        return action("/addAlarm?hhmm=" + hhmm + "&type2=" + enc(types))
                ? "已添加 " + hhmm.substring(0, 2) + ":" + hhmm.substring(2) + " 的闹钟"
                : err(DOWN);
    }

    private static String alarmDel(JSONObject args) {
        if (args == null) {
            return err("缺少闹钟参数");
        }
        int hour = args.optInt("hour", -1);
        int minute = args.optInt("minute", -1);
        if (hour < 0 || minute < 0) {
            return err("请说明要删几点几分的闹钟");
        }
        String hhmm = String.format("%02d%02d", hour, minute);
        return action("/delAlarm?hhmm=" + hhmm)
                ? "已删除 " + hhmm.substring(0, 2) + ":" + hhmm.substring(2) + " 的闹钟"
                : err(DOWN);
    }

    /** repeat = once / daily / weekly（+days）→ 工作咩 type2 */
    private static String typesOf(JSONObject args) {
        String repeat = args.optString("repeat", "daily");
        if ("once".equals(repeat)) {
            return "3";
        }
        if ("daily".equals(repeat)) {
            return "4";
        }
        List<Integer> types = new ArrayList<>();
        for (int d : parseDays(args.optString("days", ""))) {
            types.add(d == 7 ? 5 : d + 5);
        }
        StringBuilder sb = new StringBuilder();
        for (int t : types) {
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(t);
        }
        return sb.toString();
    }

    private static List<Integer> parseDays(String days) {
        List<Integer> out = new ArrayList<>();
        if (days == null || days.isEmpty()) {
            return out;
        }
        String s = days.replace('，', ',').replace(" ", "");
        for (String part : s.split(",")) {
            if (part.isEmpty()) {
                continue;
            }
            int dash = part.indexOf('-');
            if (dash > 0) {
                try {
                    int a = Integer.parseInt(part.substring(0, dash));
                    int b = Integer.parseInt(part.substring(dash + 1));
                    for (int i = a; i <= b && i <= 7; i++) {
                        out.add(i);
                    }
                } catch (Throwable ignored) {
                }
            } else {
                try {
                    int d = Integer.parseInt(part);
                    if (d >= 1 && d <= 7) {
                        out.add(d);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return out;
    }
}
