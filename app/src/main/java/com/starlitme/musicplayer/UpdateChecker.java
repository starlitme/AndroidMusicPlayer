package com.starlitme.musicplayer;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 检查更新：读 GitHub Releases 的最新发布，与本机版本比较。
 *
 * ## 数据来源
 *   GET https://api.github.com/repos/starlitme/AndroidMusicPlayer/releases/latest
 *   → tag_name / body / html_url / assets[].browser_download_url
 *
 * ## 两个源 + 失败处理
 *  1. **GitHub 为主源**（发布最及时）；**Gitee 为备用源**——国内可直连，
 *     在 GitHub 不可达时兜底。两者 release 需同步维护（Gitee 可用其
 *     「同步 GitHub」功能），否则备用源会报出落后版本。
 *  2. **两轮尝试后即如实失败**，不接第三方代理（请求会经第三方、用户不知情）。
 *  3. **单源超时 6 秒**（连接与读取各 6s），两源最坏 12s；界面上可随时取消。
 *  4. **可取消**：调用方 dismiss 进度框并调 {@link Request#cancel()} 即可中断，
 *     Worker 进入下一源前检查取消标志，不会在后台空跑。
 *  5. 失败提示可读（"网络不可用，请稍后重试"），限流单独提示。
 *
 * ## 两个源的返回差异（Gitee 不能用同一套解析）
 *  - GitHub `/releases/latest` → **单个对象**；Gitee 只提供 `/releases` →
 *    **数组**，且顺序是**旧的在前**，必须自己取版本最高的一条。
 *  - 资源项：Gitee 只有 `browser_download_url` 与 `name`，
 *    **没有 size、没有 sha256 digest**；也没有 `html_url`（页面链接需自行拼）。
 *  - 所以解析拆成两个方法，进页面链接也分别构造。
 *
 * ## 只在必要时联网
 * 未认证 GitHub API 限流 60 次/小时/IP，因此只做**手动**触发，不轮询。
 *
 * 纯函数（parseLatest / isNewer）与网络分离，由 UpdateCheckerTest 覆盖。
 */
final class UpdateChecker {

    private static final String TAG = "UpdateChecker";

    /** GitHub API：最新发布（单对象） */
    private static final String API =
            "https://api.github.com/repos/starlitme/AndroidMusicPlayer/releases/latest";
    /** Gitee API：发布列表（数组，旧的在前，需自行取最高版本）。
     *  per_page 给足，避免一条版本要看多页 */
    private static final String API_GITEE =
            "https://gitee.com/api/v5/repos/starlitme/AndroidMusicPlayer/releases?per_page=20";

    /** 超时（连接与读取各 6 秒） */
    private static final int TIMEOUT_MS = 6000;

    /** GitHub 要求带 UA；沿用仓库已有的自报 UA */
    private static final String GITHUB_UA = AppInfo.USER_AGENT;

    /** 领域结果 */
    static final class Result {
        boolean ok;              // 请求是否成功
        String error;            // 失败原因（ok=false）
        String tag;              // 形如 v1.1.4
        String notes;            // release 正文
        String pageUrl;          // release 页面（html_url）
        String apkUrl;           // APK 直链（可能为空）
        long apkSize;            // 字节（0=未知）
        String sha256;           // 资产摘要（可能为空）
        boolean newer;           // 是否比本机新
        boolean fromGitee;       // 是否来自 Gitee 备用源（UI 可提示来源）

        boolean hasApk() {
            return apkUrl != null && !apkUrl.isEmpty();
        }
    }

    interface Callback {
        void onResult(Result r);
    }

    /** 进行中的请求句柄：用于取消 */
    static final class Request {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        /** 请求是否已被取消 */
        boolean isCancelled() {
            return cancelled.get();
        }

        /** 请求是否仍在进行（未被取消） */
        void cancel() {
            cancelled.set(true);
        }
    }

    private UpdateChecker() {
    }

    /**
     * 主线程 Handler，**惰性创建**。
     *
     * 不能写成静态字段初始化：JVM 单测里 android.os.Looper 是 stub，
     * 类加载时 new Handler(...) 会抛 "not mocked"，导致整个类的静态块失败、
     * 连纯逻辑方法（isNewer/parseLatest）都调不到。
     */
    private static Handler mainHandler() {
        return new Handler(Looper.getMainLooper());
    }

    /**
     * 异步检查更新。
     *
     * @param currentVersionName 本机 versionName（如 "1.1.3"，无 v 前缀）
     * @param cb                 结果回调（主线程）
     * @return 请求句柄，调用方可在用户取消时 cancel()
     */
    static Request check(final String currentVersionName, final Callback cb) {
        final Request req = new Request();
        final ExecutorService pool = Executors.newSingleThreadExecutor();
        pool.execute(new Runnable() {
            @Override
            public void run() {
                if (req.isCancelled()) {
                    pool.shutdown();
                    return;   // 已取消：不联网、也不回主线程打扰 UI
                }
                Result got;
                // 主源 GitHub → 备用源 Gitee（国内可直连）。两源各自超时 6s。
                try {
                    String body = httpGet(API);
                    got = parseLatest(body, currentVersionName);
                } catch (Throwable t) {
                    Log.d(TAG, "github failed, try gitee: " + t);
                    got = checkGitee(currentVersionName, req);
                    if (got == null) {
                        // 已取消：静默退出
                        pool.shutdown();
                        return;
                    }
                    if (!got.ok) {
                        String m = String.valueOf(t.getMessage());
                        got.error = (m.contains("403") || m.contains("429"))
                                ? "请求过于频繁，请稍后再试" : "网络不可用，请稍后重试";
                    }
                }
                final Result r = got;

                mainHandler().post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onResult(r);
                    }
                });
                pool.shutdown();
            }
        });
        return req;
    }

    /**
     * 备用源 Gitee：返回 null 表示已取消（调用方应静默退出）。
     *
     * 网络失败时返回 ok=false 但**不带 error**，由调用方填入 GitHub 的失败原因，
     * 避免"两个源都失败"时把用户搞糊涂（只需一句话说明）。
     */
    private static Result checkGitee(String currentVersionName, Request req) {
        if (req.isCancelled()) {
            return null;
        }
        try {
            String body = httpGet(API_GITEE);
            Result r = parseGiteeReleases(body, currentVersionName);
            r.fromGitee = true;
            return r;
        } catch (Throwable t) {
            Log.d(TAG, "gitee also failed: " + t);
            Result r = new Result();
            r.ok = false;
            r.fromGitee = true;
            return r;
        }
    }

    /**
     * 解析 Gitee 发布列表。与 GitHub 的差异：
     *  - 返回**数组**且**旧的在前**：取 tag 版本最高的一条，不靠数组顺序
     *  - 资源项无 size / 无 sha256 digest：留空（弹窗会跳过体积显示）
     *  - 无 html_url：页面链接按 tag 自行拼
     */
    static Result parseGiteeReleases(String json, String currentVersionName) {
        Result r = new Result();
        try {
            JSONArray arr = new JSONArray(json);
            if (arr.length() == 0) {
                r.ok = false;
                r.error = "备用源没有发布版本";
                return r;
            }
            // 找版本最高的一条（数组顺序不可依赖）
            JSONObject best = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String tag = o.optString("tag_name", "");
                if (tag.isEmpty()) {
                    continue;
                }
                if (best == null || isNewer(tag, best.optString("tag_name", ""))) {
                    best = o;
                }
            }
            if (best == null) {
                r.ok = false;
                r.error = "备用源没有可用的发布版本";
                return r;
            }
            r.ok = true;
            r.tag = best.optString("tag_name", "");
            r.notes = best.optString("body", "");
            r.pageUrl = AppInfo.REPO_URL_GITEE + "/releases/tag/" + r.tag;

            JSONArray assets = best.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) {
                        continue;
                    }
                    String name = a.optString("name", "");
                    // 只要 APK，排除仓库自动附带的 .zip/.tar.gz 源码包
                    if (name.toLowerCase().endsWith(".apk")) {
                        r.apkUrl = a.optString("browser_download_url", "");
                        break;
                    }
                }
            }
            r.newer = isNewer(r.tag, currentVersionName);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "解析备用源发布信息失败";
        }
        return r;
    }

    /** 带超时的 GET（不复用 OnlineTagApi.httpGet：那里超时是 8+8 秒，太久了） */
    private static String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", GITHUB_UA);
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new Exception("http " + code);
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            conn.disconnect();
        }
    }

    // ==================== 纯函数（单测友好） ====================

    /**
     * 解析 GitHub release JSON。
     * 兼容字段缺失：没有 assets 也能给出页面链接。
     */
    static Result parseLatest(String json, String currentVersionName) {
        Result r = new Result();
        try {
            JSONObject o = new JSONObject(json);
            // GitHub 出错时返回 {"message":"..."} 而没有 tag_name
            if (!o.has("tag_name")) {
                r.ok = false;
                r.error = o.optString("message", "没有可用的发布版本");
                return r;
            }
            r.ok = true;
            r.tag = o.optString("tag_name", "");
            r.notes = o.optString("body", "");
            r.pageUrl = o.optString("html_url", "");

            JSONArray assets = o.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) {
                        continue;
                    }
                    String name = a.optString("name", "");
                    if (name.toLowerCase().endsWith(".apk")) {
                        r.apkUrl = a.optString("browser_download_url", "");
                        r.apkSize = a.optLong("size", 0L);
                        String dg = a.optString("digest", "");
                        if (dg.startsWith("sha256:")) {
                            r.sha256 = dg.substring("sha256:".length());
                        }
                        break;   // 取第一个 APK 即可
                    }
                }
            }
            r.newer = isNewer(r.tag, currentVersionName);
        } catch (Throwable t) {
            r.ok = false;
            r.error = "解析发布信息失败";
        }
        return r;
    }

    /**
     * remote 是否比 local 新。按数字分段比较，避免 "1.1.10" &lt; "1.1.9" 的字典序陷阱。
     * 任一侧无法解析时返回 false（宁可漏报也不误报）。
     */
    static boolean isNewer(String remote, String local) {
        int[] a = parseNumbers(remote);
        int[] b = parseNumbers(local);
        if (a.length == 0 || b.length == 0) {
            return false;
        }
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) {
                return x > y;
            }
        }
        return false;   // 完全相同
    }

    /** 从 "v1.2.3" / "1.2.3-beta" 这类串里抽出数字段 */
    private static int[] parseNumbers(String s) {
        if (s == null) {
            return new int[0];
        }
        java.util.List<Integer> out = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                cur.append(c);
            } else if (cur.length() > 0) {
                out.add(safeInt(cur.toString()));
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) {
            out.add(safeInt(cur.toString()));
        }
        int[] arr = new int[out.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = out.get(i);
        }
        return arr;
    }

    private static int safeInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 字节 → 可读大小（用于弹窗展示） */
    static String readableSize(long bytes) {
        if (bytes <= 0) {
            return "";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.CHINA, "%.1f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024.0);
    }
}
