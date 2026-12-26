package com.starlitme.musicplayer;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 批量在线匹配标签：对每一首选中的歌，取评分最高的候选，
 * 补齐 歌词 / 封面 后写入文件标签，并同步 MediaStore 行。
 *
 * 设计要点：
 *  - **逐个处理**（不是并发处理多首歌）：每首内部仍会并发查询多个音源
 *    （OnlineTagApi.searchAsync 自己并发），若再对多首歌并发，会同时打出
 *    几十个请求，容易被音源限流/封禁。逐首最稳，进度也直观。
 *  - 复用单曲编辑的两套逻辑：写入走 {@link TagWriter}（与手动保存完全一致），
 *    歌词走 {@link OnlineLrcApi#fetchForCandidateAsync}、封面走
 *    {@link OnlineTagApi#downloadImage}（与"匹配"按钮后自动拉取一致）。
 *  - 歌词/封面的异步回调通过 CountDownLatch 等待，**绝不阻塞主线程**
 *    （整个批处理跑在独立工作线程上）。
 *  - 任一环节失败只影响当前这首，记录原因后继续下一首；可随时取消。
 */
public final class BatchTagMatcher {

    /** 等待歌词/封面回调的上限（毫秒）：超时就按"没有"处理，不拖住整批 */
    private static final long ASYNC_WAIT_MS = 12000;

    public static final class Track {
        public String path;        // 音频文件绝对路径
        public String uri;         // 媒体库 uri（Android 10 回写用，可空）
        public String title;       // 用于搜索的曲名
        public String artist;      // 用于搜索的歌手
        public String album;       // 现有专辑（仅展示/兜底，不参与搜索）
        public int durationSec;    // 用于评分（0=未知）

        public Track(String path, String uri, String title, String artist,
                     String album, int durationSec) {
            this.path = path;
            this.uri = uri;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.durationSec = durationSec;
        }
    }

    public static final class Result {
        public Track track;
        public boolean ok;
        public String matchedTitle = "";
        public String matchedArtist = "";
        public String matchedAlbum = "";
        /** 实际写入文件的值（候选为空时会回退到原有值），列表回填用这三个 */
        public String writtenTitle = "";
        public String writtenArtist = "";
        public String writtenAlbum = "";
        public String sourceLabel = "";
        public int score;
        public boolean gotLyrics;
        public boolean gotCover;
        public String failReason;   // ok=false 时填

        Result(Track t) {
            this.track = t;
        }
    }

    public interface Listener {
        /** 开始处理第 index 首（从 1 计） */
        void onProgress(int index, int total, Track track);

        /** 每首处理完立即回调（成功或失败） */
        void onOne(Result result);

        /** 全部结束（或被取消）；cancelled=true 表示中途取消 */
        void onFinished(List<Result> results, boolean cancelled);
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public BatchTagMatcher(Context ctx) {
        this.app = ctx.getApplicationContext();
    }

    /** 请求取消：当前这首处理完后停止（不会中断正在写的文件） */
    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    public void run(final List<Track> tracks, final Listener listener) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Result> results = new ArrayList<>();
                boolean wasCancelled = false;
                for (int i = 0; i < tracks.size(); i++) {
                    if (cancelled.get()) {
                        wasCancelled = true;
                        break;
                    }
                    final Track t = tracks.get(i);
                    final int idx = i + 1;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            listener.onProgress(idx, tracks.size(), t);
                        }
                    });
                    Result r = matchOne(t);
                    results.add(r);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            listener.onOne(r);
                        }
                    });
                }
                final boolean done = wasCancelled;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onFinished(results, done);
                    }
                });
            }
        }, "batch-tag-match").start();
    }

    /** 处理单首：搜索 → 取最高分 → 补歌词/封面 → 写标签 → 同步媒体库 */
    private Result matchOne(final Track t) {
        final Result r = new Result(t);

        // 1) 搜索（回调固定切主线程，这里在工作线程上等）
        final List<OnlineTagApi.Candidate> box = new ArrayList<>();
        final CountDownLatch searchLatch = new CountDownLatch(1);
        OnlineTagApi.searchAsync(app, t.title, t.artist, t.durationSec,
                new OnlineTagApi.Callback() {
                    @Override
                    public void onResult(List<OnlineTagApi.Candidate> candidates) {
                        if (candidates != null && !candidates.isEmpty()) {
                            box.add(candidates.get(0));   // searchAsync 已按评分排序
                        }
                        searchLatch.countDown();
                    }
                });
        if (!await(searchLatch)) {
            r.failReason = "搜索超时";
            return r;
        }
        if (box.isEmpty()) {
            r.failReason = "没有找到匹配结果";
            return r;
        }
        if (cancelled.get()) {
            r.failReason = "已取消";
            return r;
        }

        final OnlineTagApi.Candidate c = box.get(0);
        r.matchedTitle = c.title == null ? "" : c.title;
        r.matchedArtist = c.artist == null ? "" : c.artist;
        r.matchedAlbum = c.album == null ? "" : c.album;
        r.sourceLabel = c.sourceLabel == null ? "" : c.sourceLabel;
        r.score = c.score;

        // 2) 歌词（QQ 详情补碟片/音轨也一并做掉）
        final String[] lrc = {""};
        final String[] extraDisc = {""};
        final String[] extraTrack = {""};
        final CountDownLatch lrcLatch = new CountDownLatch(1);
        try {
            OnlineLrcApi.fetchForCandidateAsync(app, c, new OnlineLrcApi.LrcCallback() {
                @Override
                public void onResult(List<OnlineLrcApi.LrcCandidate> list) {
                    if (list != null && !list.isEmpty()) {
                        lrc[0] = list.get(0).lrc == null ? "" : list.get(0).lrc;
                    }
                    lrcLatch.countDown();
                }
            });
        } catch (Throwable e) {
            Log.d("BatchTag", "lyrics request failed: " + e);
            lrcLatch.countDown();
        }
        if (!await(lrcLatch)) {
            Log.d("BatchTag", "lyrics wait timeout for " + t.path);
        }
        r.gotLyrics = lrc[0] != null && !lrc[0].isEmpty();

        if (OnlineTagApi.SRC_QQ.equals(c.sourceId) && c.songmid != null && !c.songmid.isEmpty()) {
            final CountDownLatch qqLatch = new CountDownLatch(1);
            try {
                OnlineTagApi.fetchQqDetailAsync(app, c.songmid, new OnlineTagApi.QqDetailCallback() {
                    @Override
                    public void onResult(String disc, String trackNo) {
                        extraDisc[0] = disc == null ? "" : disc;
                        extraTrack[0] = trackNo == null ? "" : trackNo;
                        qqLatch.countDown();
                    }
                });
            } catch (Throwable e) {
                qqLatch.countDown();
            }
            await(qqLatch);
        }

        // 3) 封面
        final byte[][] cover = {null};
        final CountDownLatch coverLatch = new CountDownLatch(1);
        try {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String url = c.coverUrl;
                        if ((url == null || url.isEmpty())
                                && OnlineTagApi.SRC_WY.equals(c.sourceId)
                                && c.songId != null && !c.songId.isEmpty()) {
                            url = OnlineTagApi.fetchWyCoverUrl(
                                    OnlineTagApi.baseUrl(app, c.sourceId), c.songId);
                        }
                        if (url != null && !url.isEmpty()) {
                            cover[0] = TagWriter.toJpeg(OnlineTagApi.downloadImage(url));
                        }
                    } catch (Throwable e) {
                        Log.d("BatchTag", "cover failed: " + e);
                    } finally {
                        coverLatch.countDown();
                    }
                }
            }, "batch-cover").start();
        } catch (Throwable e) {
            coverLatch.countDown();
        }
        if (!await(coverLatch)) {
            Log.d("BatchTag", "cover wait timeout for " + t.path);
        }
        r.gotCover = cover[0] != null && cover[0].length > 0;

        if (cancelled.get()) {
            r.failReason = "已取消";
            return r;
        }

        // 4) 写标签：字段与单曲编辑一致（空值=删字段，所以现有值做兜底）
        try {
            TagWriter.Edit e = new TagWriter.Edit();
            e.title = pick(c.title, t.title);
            e.artist = pick(c.artist, t.artist);
            e.album = pick(c.album, t.album);
            e.albumArtist = nz(c.albumArtist);
            e.year = nz(c.year);
            e.track = pick(extraTrack[0], c.trackNo);
            e.disc = pick(extraDisc[0], c.disc);
            e.genre = nz(c.genre);
            e.lyrics = lrc[0] == null ? "" : lrc[0];
            e.coverOp = r.gotCover ? TagWriter.COVER_CHANGED : TagWriter.COVER_UNTOUCHED;
            e.coverBytes = cover[0];
            TagWriter.write(app, t.path, t.uri, e);

            // 5) 媒体库行同步（列表显示的就是这些列）
            TagWriter.syncMediaStoreRow(app, t.uri, t.path, e.title, e.artist, e.album);
            // 记下实际写入值：调用方据此回填内存列表（MediaStore 不会自动重提取）
            r.writtenTitle = e.title;
            r.writtenArtist = e.artist;
            r.writtenAlbum = e.album;
            r.ok = true;
        } catch (Throwable ex) {
            Log.d("BatchTag", "write failed: " + ex);
            r.failReason = ex.getMessage() == null ? ex.toString() : ex.getMessage();
        }
        return r;
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(ASYNC_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 首选 a，为空则用 b */
    private static String pick(String a, String b) {
        return (a != null && !a.trim().isEmpty()) ? a : nz(b);
    }
}
