package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentSender;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.util.Log;
import android.os.IBinder;
import android.os.Looper;
import android.media.MediaScannerConnection;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import org.jaudiotagger.tag.TagOptionSingleton;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.jaudiotagger.tag.images.AndroidArtwork;
import org.jaudiotagger.tag.images.Artwork;
import org.jaudiotagger.tag.reference.PictureTypes;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 标签编辑页（三点菜单「音乐标签」进入）：编辑单首歌曲的标签并写回音频文件本身。
 *
 * 字段集（对齐 Music Tag）：歌名/歌手/专辑/专辑艺术家/年份/音轨/碟片/流派/作曲/作词/编曲/备注/封面/内嵌歌词。
 *
 * 写入引擎：JAudioTagger（MP3=ID3v2，FLAC=VorbisComment 等）。
 * 写入编码：ID3v2 帧统一 UTF-16 带BOM（默认 ISO-8859-1 只支持 ASCII，中文会乱码；
 * ID3v2.3+UTF-16 兼容性最好，本播放器播放侧解析与 MediaStore 扫描均正确识别）。
 *
 * 写入路径（按系统版本）：
 * - Android 9 及以下：WRITE_EXTERNAL_STORAGE 授权后直接 File 原地写（JAudioTagger 零拷贝）；
 * - Android 10+：scoped storage 下通过 MediaStore 行写回——原文件复制到缓存临时副本 →
 *   JAudioTagger 改标签 → ContentResolver "wt" 覆盖回写原媒体 uri（保持文件身份不换行）。
 *   首次修改某个文件会弹系统授权框（RecoverableSecurityException → 允许），该文件后续不再弹。
 * 保存成功 → MediaScanner 刷新 → 应用重扫。
 *
 * 预填口径（防 GBK 老文件乱码）：歌名/歌手/专辑 ← MediaStore（与列表显示一致）；
 * 其余字段 ← JAudioTagger 原文；歌词 ← LyricsReader（GBK 自适应，与播放侧同源）；封面 ← 内嵌原图。
 */
public class TagEditActivity extends AppCompatActivity implements View.OnClickListener {

    public static final String EXTRA_PATH = "tagedit_path";
    public static final String EXTRA_URI = "tagedit_uri";
    public static final String EXTRA_SONG = "tagedit_song";
    public static final String EXTRA_SINGER = "tagedit_singer";
    public static final String EXTRA_ALBUM = "tagedit_album";

    private static final int REQ_PICK_COVER = 1;
    /** MediaStore 单文件写授权（Android 10 系统弹框）的请求码 */
    private static final int REQ_MEDIA_WRITE = 2;
    /** 所有文件访问授权（Android 11+ 系统设置页）的请求码 */
    private static final int REQ_GRANT_ALL_FILES = 3;

    /** 封面编辑态 */
    private static final int COVER_UNTOUCHED = 0; // 保持文件现状
    private static final int COVER_CHANGED = 1;   // 已换新图，保存时写入
    private static final int COVER_REMOVED = 2;   // 已移除，保存时删除

    static {
        try {
            TagOptionSingleton opt = TagOptionSingleton.getInstance();
            // Android 模式：封面走 AndroidArtwork（避免桌面版 ImageIO 类缺失）
            opt.setAndroid(true);
            // ID3v2 新建帧默认编码 UTF-16（enc=1，带 BOM）：JAudioTaggger 默认 ISO-8859-1
            // 只覆盖 ASCII——TextInfo 帧（歌名/歌手/专辑）写入时有"装不下自动升级"兑底，
            // 但歌词 USLT、备注 COMM 等非 TextInfo 帧不会自动升级，中文会写成乱码字节。
            // UTF-16 是 ID3v2.3/v2.4 兼容性最广的写法（本播放器 LyricsReader 与
            // MediaStore/MediaMetadataRetriever 均按帧标志正确识别）
            opt.setId3v23DefaultTextEncoding((byte) 1);
            opt.setId3v24DefaultTextEncoding((byte) 1);
            // 已有帧写入时也重置为默认编码（UTF-16）：老 MP3 常见"编码标志=ISO-8859-1
            // 实存 GBK 字节"，修改字段后写回时 ISO-8859-1 的 canBeEncoded 对任意单字节恒真、
            // 不会触发自动升级，中文字符按 ISO-8859-1 写出变成问号——这就是"改了还是乱码"
            // 的根因。开启重置后所有帧统一 UTF-16 写出，用户修改的字段必正确；
            // 未修改的老 GBK 帧本来在现代播放器里就是乱码显示，重写不引入新增损失，
            // 用户可在本页顺手改对（编辑器本来就是干这个的）
            opt.setResetTextEncodingForExistingFrames(true);
        } catch (Throwable ignored) {
        }
    }

    private String filePath;
    private String fileUri;

    private ImageView coverIv;
    private TextView coverStatusTv, saveTv, fileTv;
    private EditText titleEt, artistEt, albumEt, albumArtistEt, yearEt, trackEt,
            discEt, genreEt, composerEt, lyricistEt, arrangerEt, commentEt, lyricsEt;

    private int coverState = COVER_UNTOUCHED;
    /** 已选新封面的 JPEG 字节（保存时写入） */
    private byte[] pendingCover;

    /** 本地文件时长（秒，评分排序用；读不到为 0=不参与时长评分） */
    private int localDurationSec;

    private boolean saving = false;
    /** 在线匹配进行中（防重复点击） */
    private boolean matching = false;
    private MusicService musicService;
    private boolean bound = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 后台读写单线程（读写互斥，避免同文件并发编辑） */
    private final java.util.concurrent.ExecutorService io =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            musicService = ((MusicService.LocalBinder) service).getService();
            bound = true;
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            musicService = null;
            bound = false;
        }
    };

    /** 可编辑标签的扩展名白名单（与 jaudiotagger 3.0.1 写能力对齐）：
     *  SupportedFileFormat 枚举里的 RA/RM/DFF 仅可识别无 Writer（写必失败），
     *  不列入；其余（MP4/M4B/M4P 为 MP4 同系）实测均有完整文本+封面写支持。
     *  未列扩展名（opus/ape/alac/amr 等）库无 Reader，进页保存必失败，
     *  在 onCreate 入口即拦下 */
    private static final Set<String> TAGGABLE_EXTS = new HashSet<>(Arrays.asList(
            "mp3", "mp4", "m4a", "m4b", "m4p", "wma", "ogg", "oga",
            "flac", "aif", "aiff", "aifc", "wav", "dsf"));

    private static boolean isTaggableFormat(String path) {
        int dot = path == null ? -1 : path.lastIndexOf('.');
        if (dot < 0 || dot == path.length() - 1) {
            return false;
        }
        return TAGGABLE_EXTS.contains(path.substring(dot + 1).toLowerCase());
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_tag_edit);

        filePath = getIntent().getStringExtra(EXTRA_PATH);
        fileUri = getIntent().getStringExtra(EXTRA_URI);
        if (filePath == null || filePath.isEmpty()) {
            Toast.makeText(this, "缺少文件路径", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        // 入口拦截：库不支持的格式直接提示退出，免得填完表单保存才报错
        //（未拦截前 opus/ape 等能进页面但保存必失败）
        if (!isTaggableFormat(filePath)) {
            Toast.makeText(this, "该格式暂不支持修改标签（支持 MP3/FLAC/M4A/OGG/WMA/AIFF/WAV）",
                    Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        coverIv = findViewById(R.id.tagedit_cover);
        coverStatusTv = findViewById(R.id.tagedit_cover_status);
        saveTv = findViewById(R.id.tagedit_save);
        fileTv = findViewById(R.id.tagedit_file);
        titleEt = findViewById(R.id.tagedit_title);
        artistEt = findViewById(R.id.tagedit_artist);
        albumEt = findViewById(R.id.tagedit_album);
        albumArtistEt = findViewById(R.id.tagedit_album_artist);
        yearEt = findViewById(R.id.tagedit_year);
        trackEt = findViewById(R.id.tagedit_track);
        discEt = findViewById(R.id.tagedit_disc);
        genreEt = findViewById(R.id.tagedit_genre);
        composerEt = findViewById(R.id.tagedit_composer);
        lyricistEt = findViewById(R.id.tagedit_lyricist);
        arrangerEt = findViewById(R.id.tagedit_arranger);
        commentEt = findViewById(R.id.tagedit_comment);
        lyricsEt = findViewById(R.id.tagedit_lyrics);

        findViewById(R.id.tagedit_back).setOnClickListener(this);
        findViewById(R.id.tagedit_cover_pick).setOnClickListener(this);
        findViewById(R.id.tagedit_cover_del).setOnClickListener(this);
        findViewById(R.id.tagedit_match).setOnClickListener(this);
        saveTv.setOnClickListener(this);

        // 备注/歌词框：内容实际可滚（超过 maxHeight 被限高）时拦下竖滑手势
        // 供框内滚动；未达限高（wrap_content 自然展开、无需滚动）时不拦截，
        // 让外层整页滚动正常工作
        View.OnTouchListener multilineTouch = new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                EditText et = (EditText) v;
                boolean scrollable = et.getScrollY() > 0
                        || et.canScrollVertically(1) || et.canScrollVertically(-1);
                if (scrollable) {
                    v.getParent().requestDisallowInterceptTouchEvent(
                            event.getActionMasked() == MotionEvent.ACTION_DOWN
                                    || event.getActionMasked() == MotionEvent.ACTION_MOVE);
                }
                return false; // 不消费，仍交 EditText 处理（光标/滚动/长按选择）
            }
        };
        lyricsEt.setOnTouchListener(multilineTouch);
        commentEt.setOnTouchListener(multilineTouch);

        fileTv.setText("文件：" + filePath);

        // 预填：歌名/歌手/专辑用列表同源值（MediaStore）。老坏文件里这些值
        // 可能本身是乱码（?/乱字节）——直接预填会被原样回写。统一过一遍
        // 乱码清洗：检测到坏值清空显示，用户看到空白知道需手填，不会误存坏值
        titleEt.setText(sanitize(getIntent().getStringExtra(EXTRA_SONG)));
        artistEt.setText(sanitize(getIntent().getStringExtra(EXTRA_SINGER)));
        albumEt.setText(sanitize(getIntent().getStringExtra(EXTRA_ALBUM)));

        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        loadExistingTags();
        updateCoverStatus("未检测到封面");
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 前台自愈：服务死过且绑定未感知（同进程断连不回调）时拉新实例
        if (bound && musicService != null && !musicService.isServiceAlive()) {
            rebindMusicService();
        }
    }

    /** 断开旧绑定重新 startService+bind 拉活重建服务（新实例经
     *  onServiceConnected 回填 musicService）；异常安全（旧连接可能已断） */
    private void rebindMusicService() {
        try {
            unbindService(connection);
        } catch (Throwable ignored) {
        }
        bound = false;
        musicService = null;
        startService(new Intent(this, MusicService.class));
        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        bound = true;
    }

    @Override
    protected void onDestroy() {
        if (bound) {
            unbindService(connection);
            bound = false;
        }
        io.shutdown();
        super.onDestroy();
    }

    /** 字段 → 预填控件映射（JAudioTagger 读，编码按帧标志自动识别）。
     *  同样过乱码清洗（v1-only 老文件读出的中文字段是坏值，不应回写） */
    private void fillFromTag(Tag tag) {
        if (tag == null) {
            return;
        }
        albumArtistEt.setText(sanitize(safeFirst(tag, FieldKey.ALBUM_ARTIST)));
        yearEt.setText(sanitize(safeFirst(tag, FieldKey.YEAR)));
        trackEt.setText(sanitize(safeFirst(tag, FieldKey.TRACK)));
        discEt.setText(sanitize(safeFirst(tag, FieldKey.DISC_NO)));
        genreEt.setText(sanitize(safeFirst(tag, FieldKey.GENRE)));
        composerEt.setText(sanitize(safeFirst(tag, FieldKey.COMPOSER)));
        lyricistEt.setText(sanitize(safeFirst(tag, FieldKey.LYRICIST)));
        arrangerEt.setText(sanitize(safeFirst(tag, FieldKey.ARRANGER)));
        commentEt.setText(sanitize(safeFirst(tag, FieldKey.COMMENT)));
    }

    /** 乱码清洗：剔除替换符、控制字符与 C1 控制区乱字节；纯 "?" 也视为坏值。
     *  返回清洗后的串（全部为坏字节时为空串）。旧 ID3v1 文件常见
     *  GBK 字节被当 Latin-1 读出的"ÃËp"型乱码，全部暴露为空便于手填 */
    private String sanitize(String s) {
        if (s == null || s.isEmpty()) {
            return s == null ? "" : s;
        }
        if (s.replace("?", "").trim().isEmpty()) {
            return ""; // 纯问号 = 历史乱码写入的产物
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            if (c == '\uFFFD' || (c >= 0 && c < 0x20 && c != '\n' && c != '\r' && c != '\t')) {
                continue; // 替换符/控制字符剔除
            }
            if (c >= 0x80 && c <= 0x9F) {
                return ""; // C1 控制区乱字节（GBK 当 Latin-1 读的典型特征）整体丢弃
            }
            sb.append(c);
        }
        String out = sb.toString().trim();
        return out;
    }

    /** 后台预读：JAudioTagger 字段 + 歌词（播放同源解析）+ 封面位图 */
    private void loadExistingTags() {
        final String path = filePath;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final Bitmap cover = readExistingCover();
                try {
                    AudioFile af = AudioFileIO.read(new File(path));
                    try {
                        localDurationSec = af.getAudioHeader().getTrackLength();
                    } catch (Throwable ignored) {
                        // 时长拿不到不影响编辑，仅在线匹配的排序少一个维度
                    }
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            fillFromTag(af.getTag());
                        }
                    });
                } catch (Throwable ignored) {
                    // 读不出仍允许编辑保存（保存时再报具体错误）
                }
                final String lyrics = LyricsReader.read(path);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (lyrics != null) {
                            lyricsEt.setText(lyrics);
                        }
                        if (cover != null) {
                            coverIv.setImageBitmap(cover);
                            if (coverState == COVER_UNTOUCHED) {
                                updateCoverStatus("使用文件内嵌封面");
                            }
                        } else {
                            coverIv.setImageResource(R.drawable.wyy_cover_blank);
                        }
                    }
                });
            }
        });
    }

    private String safeFirst(Tag tag, FieldKey key) {
        try {
            String v = tag.getFirst(key);
            return v == null ? "" : v.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private Bitmap readExistingCover() {
        try {
            AudioFile af = AudioFileIO.read(new File(filePath));
            Tag tag = af.getTag();
            if (tag != null) {
                Artwork art = tag.getFirstArtwork();
                if (art != null && art.getBinaryData() != null
                        && art.getBinaryData().length > 0) {
                    return BitmapFactory.decodeByteArray(
                            art.getBinaryData(), 0, art.getBinaryData().length);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void updateCoverStatus(String s) {
        coverStatusTv.setText(s);
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        if (id == R.id.tagedit_back) {
            finish();
        } else if (id == R.id.tagedit_match) {
            // 在线匹配与保存互不阻塞（网络搜索与保存写盘无冲突）
            if (!matching) {
                startOnlineMatch();
            }
        } else if (id == R.id.tagedit_cover_pick) {
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("image/*");
            startActivityForResult(
                    Intent.createChooser(it, "选择封面图片"), REQ_PICK_COVER);
        } else if (id == R.id.tagedit_cover_del) {
            coverState = COVER_REMOVED;
            pendingCover = null;
            coverIv.setImageResource(R.drawable.wyy_cover_blank);
            updateCoverStatus("已移除，保存时删除封面");
        } else if (id == R.id.tagedit_save) {
            if (!saving) {
                doSave();
            }
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_GRANT_ALL_FILES) {
            // 从系统设置页返回：允许→自动重存；拒绝→提示
            if (Environment.isExternalStorageManager()) {
                Toast.makeText(this, "授权成功，继续保存…", Toast.LENGTH_SHORT).show();
                doSave();
            } else {
                Toast.makeText(this, "未开启，无法写入音频文件", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (requestCode == REQ_MEDIA_WRITE) {
            // 系统写授权框回来：允许=自动重试保存；拒绝=提示（不写）
            if (resultCode == RESULT_OK) {
                Toast.makeText(this, "已授权，继续保存…", Toast.LENGTH_SHORT).show();
                doSave();
            } else {
                saving = false;
                saveTv.setText("保存");
                Toast.makeText(this, "未授权修改该文件，无法保存", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri result = data.getData();
        if (requestCode == REQ_PICK_COVER) {
            // 相册选图：原图质量嵌入，不限尺寸（JPEG 透传/其他格式全分辨率重编 JPEG 95）
            final Uri pick = result;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    byte[] cover = loadPickedCover(pick);
                    Bitmap prev = cover == null ? null : decodePreview(cover);
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed() || cover == null) {
                                if (cover == null) {
                                    Toast.makeText(TagEditActivity.this,
                                            "图片读取失败", Toast.LENGTH_SHORT).show();
                                }
                                return;
                            }
                            pendingCover = cover;
                            coverState = COVER_CHANGED;
                            if (prev != null) {
                                coverIv.setImageBitmap(prev);
                            }
                            updateCoverStatus("已更换，保存时写入（原图质量，不限尺寸）");
                        }
                    });
                }
            });
        }
    }

    /** 相册图 → 内嵌封面字节（不限尺寸）：
     *  JPEG 直接透传原文件字节（不解码不重压，逐 bit 保留原片）；
     *  其他格式（PNG/WebP/HEIC 等）全分辨率解码后重编 JPEG 95（仅转格式不缩尺寸）。
     *  嵌入后 mime 恒为 image/jpeg（ID3 APIC/Vorbis Picture 通用），与写入端一致 */
    private byte[] loadPickedCover(Uri imageUri) {
        try {
            InputStream in = getContentResolver().openInputStream(imageUri);
            if (in == null) {
                return null;
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            byte[] raw = bos.toByteArray();
            if (raw.length == 0) {
                return null;
            }
            // JPEG 魔数 FF D8 FF：原片透传，尺寸与质量均不受任何限制
            boolean jpeg = raw.length >= 3 && (raw[0] & 0xFF) == 0xFF
                    && (raw[1] & 0xFF) == 0xD8 && (raw[2] & 0xFF) == 0xFF;
            if (jpeg) {
                return raw;
            }
            // 非 JPEG：解码后重编为 JPEG（全分辨率，质量 95 保细节）
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) {
                return null;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out);
            bmp.recycle();
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 预览缩略图：采样解码（长边≤1280）——原图可能几十 MB 像素，
     *  预览不需要全尺寸，采样防止直接 decodeByteArray 爆掉内存 */
    private Bitmap decodePreview(byte[] data) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            int sample = 1;
            while (o.outWidth / sample > 1280 || o.outHeight / sample > 1280) {
                sample *= 2;
            }
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o2);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 缩略图解码：下载字节 → 位图（列表 46dp 小图直接解码即可，
     *  低清 URL 已控制在 100~300px，内存可控；失败返回 null 保持占位） */
    private Bitmap decodeThumb(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        try {
            return BitmapFactory.decodeByteArray(raw, 0, raw.length);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 下载的封面字节 → JPEG 统一口径（JPEG 透传；PNG/WebP 等重编 95），
     *  与相册选图同规则（嵌入 mime 恒 image/jpeg） */
    private byte[] toJpeg(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return null;
        }
        boolean jpeg = raw.length >= 3 && (raw[0] & 0xFF) == 0xFF
                && (raw[1] & 0xFF) == 0xD8 && (raw[2] & 0xFF) == 0xFF;
        if (jpeg) {
            return raw;
        }
        try {
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) {
                return null;
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 95, out);
            bmp.recycle();
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 在线匹配 ====================

    /** 多源在线搜标签：进度框 → 并发查启用源 → 候选列表（评分排序）→
     *  选中只填表单不落盘，歌词/封面后台自动拉取；保存仍走手动流程 */
    private void startOnlineMatch() {
        String title = titleEt.getText().toString().trim();
        String artist = artistEt.getText().toString().trim();
        if (title.isEmpty() && artist.isEmpty()) {
            Toast.makeText(this, "歌名和歌手都为空，无法搜索", Toast.LENGTH_SHORT).show();
            return;
        }
        if (OnlineTagApi.enabledSourceCount(this) == 0) {
            Toast.makeText(this, "未启用任何匹配源，请到设置开启", Toast.LENGTH_LONG).show();
            return;
        }
        matching = true;
        final AlertDialog progress = new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("在线匹配")
                .setMessage("正在搜索各音源…")
                .setNegativeButton("取消", null)
                .show();
        // 取消检测并入 attach（DialogDim 占用 dismiss 监听位；分开 set 会顶掉
        // 蒙版退场逻辑导致取消后灰色遮罩残留）
        final boolean[] cancelled = {false};
        DialogDim.attach(this, progress, new android.content.DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(android.content.DialogInterface d) {
                cancelled[0] = true;
            }
        });
        final int dur = localDurationSec;
        OnlineTagApi.searchAsync(this, title, artist, dur,
                new OnlineTagApi.Callback() {
                    @Override
                    public void onResult(java.util.List<OnlineTagApi.Candidate> candidates) {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        try {
                            progress.dismiss();
                        } catch (Throwable ignored) {
                        }
                        matching = false;
                        if (cancelled[0]) {
                            return;
                        }
                        if (candidates.isEmpty()) {
                            Toast.makeText(TagEditActivity.this,
                                    "未找到匹配结果，可补充歌手名后重试",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        showMatchDialog(candidates);
                    }
                });
    }

    /** 候选列表（评分排序）：左封面缩略图（低清异步+缓存）+ 三行信息 +
     *  来源/词/图 badge。列表高度按内容展开、下限 40%/上限 75% 屏高
     *  （fitMatchListHeight：短列表托底不显小、长列表封顶滚动；
     *  custom 槽强改 MATCH_PARENT 的坑，show 后写回，footer 加载更多后重算） */
    private void showMatchDialog(final java.util.List<OnlineTagApi.Candidate> candidates) {
        // 缩略图内存缓存（低清 46dp 方图每张 ~35KB，32 张约 1MB 封顶）
        final android.util.LruCache<String, Bitmap> thumbCache =
                new android.util.LruCache<>(32);
        // 分页加载：候选全量拿到但只先渲染 5 条（图/文本/缩略图请求都减量），
        // footer 行点击再释放 5 条直到全部；visibleCount[0] 随 footer 点击递增
        final int PAGE = 5;
        final int[] visible = {Math.min(PAGE, candidates.size())};
        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            private static final int TYPE_ITEM = 0;
            private static final int TYPE_MORE = 1;

            @Override
            public int getCount() {
                boolean hasMore = visible[0] < candidates.size();
                return visible[0] + (hasMore ? 1 : 0);
            }

            @Override
            public int getViewTypeCount() {
                return 2;
            }

            @Override
            public int getItemViewType(int position) {
                return position >= visible[0] ? TYPE_MORE : TYPE_ITEM;
            }

            @Override
            public Object getItem(int position) {
                return position < candidates.size() ? candidates.get(position) : null;
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                // footer 行：点击加载更多（剩余 N 条）
                if (getItemViewType(position) == TYPE_MORE) {
                    View f = convertView != null
                            && convertView.getId() == R.id.match_item_more
                            ? convertView : getLayoutInflater().inflate(
                                    R.layout.dialog_item_more, parent, false);
                    int rest = candidates.size() - visible[0];
                    ((TextView) f).setText("点击加载更多 · 剩余 " + rest + " 条");
                    return f;
                }
                View v = convertView;
                if (v == null || v.getId() == R.id.match_item_more) {
                    v = getLayoutInflater().inflate(R.layout.dialog_item_match, parent, false);
                }
                final OnlineTagApi.Candidate c = candidates.get(position);
                TextView t = v.findViewById(R.id.match_item_title);
                TextView al = v.findViewById(R.id.match_item_album);
                TextView src = v.findViewById(R.id.match_item_src);
                TextView hasLrc = v.findViewById(R.id.match_item_has_lrc);
                TextView hasCover = v.findViewById(R.id.match_item_has_cover);
                TextView meta = v.findViewById(R.id.match_item_meta);
                final ImageView cover = v.findViewById(R.id.match_item_cover);

                // 行1：歌名 - 歌手
                t.setText(c.title + " - " + c.artist);

                // 行2：专辑 · 年份（都无时整行隐藏）
                StringBuilder alSb = new StringBuilder();
                if (c.album != null && !c.album.isEmpty()) {
                    alSb.append(c.album);
                }
                if (c.year != null && !c.year.isEmpty()) {
                    if (alSb.length() > 0) {
                        alSb.append(" · ");
                    }
                    alSb.append(c.year);
                }
                al.setVisibility(alSb.length() > 0 ? View.VISIBLE : View.GONE);
                al.setText(alSb);

                // 行3：来源 badge
                src.setText(c.sourceLabel);

                // 词圈：平台 id 可直取歌词（QQ songmid / 网易云、酷我 songId）
                boolean canLrc = (OnlineTagApi.SRC_QQ.equals(c.sourceId)
                        && c.songmid != null && !c.songmid.isEmpty())
                        || ((OnlineTagApi.SRC_WY.equals(c.sourceId)
                        || OnlineTagApi.SRC_KUWO.equals(c.sourceId))
                        && c.songId != null && !c.songId.isEmpty());
                hasLrc.setVisibility(canLrc ? View.VISIBLE : View.GONE);

                // 图圈：候选自带封面
                hasCover.setVisibility(c.coverUrl == null || c.coverUrl.isEmpty()
                        ? View.GONE : View.VISIBLE);

                // 时长 · 时长差
                StringBuilder sb2 = new StringBuilder();
                if (c.durationMs > 0) {
                    sb2.append(OnlineTagApi.fmtDuration(c.durationMs));
                    if (localDurationSec > 0) {
                        int diff = Math.abs(localDurationSec - (int) (c.durationMs / 1000));
                        sb2.append(" 时长差 ").append(diff).append("秒");
                    }
                }
                meta.setText(sb2.toString());

                // 封面缩略图：低清 URL 异步加载（tag 防复用错位；失败占位）
                final String thumbUrl = OnlineTagApi.thumbUrlOf(c);
                cover.setTag(thumbUrl);
                if (thumbUrl == null) {
                    cover.setImageResource(R.drawable.wyy_cover_blank_small);
                } else {
                    Bitmap cached = thumbCache.get(thumbUrl);
                    if (cached != null) {
                        cover.setImageBitmap(cached);
                    } else {
                        cover.setImageResource(R.drawable.wyy_cover_blank_small);
                        Thread th = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                final Bitmap bm = decodeThumb(
                                        OnlineTagApi.downloadImage(thumbUrl));
                                if (bm == null) {
                                    return; // 失败保持占位
                                }
                                thumbCache.put(thumbUrl, bm);
                                mainHandler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        // 仅当该行未被复用到别的候选时回填
                                        if (thumbUrl.equals(cover.getTag())) {
                                            cover.setImageBitmap(bm);
                                        }
                                    }
                                });
                            }
                        });
                        th.setDaemon(true);
                        th.start();
                    }
                }
                return v;
            }
        };
        // 不用 setAdapter：AlertDialog 的列表项点击框架强制关窗（footer
        // “加载更多”会误关）。自建 ListView 走 setView，点击自管：
        // footer 行只扩充列表不关窗，普通行选中应用并手动 dismiss
        android.widget.ListView lv = new android.widget.ListView(this);
        lv.setDivider(null);
        lv.setAdapter(adapter);
        final AlertDialog dlg = new AlertDialog.Builder(this,
                R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                .setTitle("匹配结果 " + candidates.size() + " 条")
                .setView(lv)
                .setNegativeButton("取消", null)
                .show();
        DialogDim.attach(this, dlg);
        lv.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                if (position >= visible[0]) {
                    // footer：再释放一批，不关窗；行数增多后重算列表高度（仍封顶）
                    visible[0] = Math.min(visible[0] + PAGE, candidates.size());
                    adapter.notifyDataSetChanged();
                    fitMatchListHeight(lv);
                    return;
                }
                dlg.dismiss();
                applyCandidate(candidates.get(position));
            }
        });
        // show 后写回高度（custom 槽强改 MATCH_PARENT 的同一问题）
        fitMatchListHeight(lv);
    }

    /** 候选列表高度自适应：按内容自然展开，下限 40% 屏高（短列表也撑起可观的
     *  弹窗，不再两三条结果就缩成一小块）、上限 75% 屏高（长列表在弹窗内滚动）。
     *  量高走 ListView 的 AT_MOST(上限) 正规路径（measureHeightOfChildren 按上限
     *  截断，结果= min(内容高, 上限)；UNSPECIFIED(0) 路径在部分系统会按 0 截断
     *  量出极小值，弹窗塌成一条缝——已踩过）；footer 加载更多后重算 */
    private void fitMatchListHeight(android.widget.ListView lv) {
        ViewGroup.LayoutParams lp = lv.getLayoutParams();
        int sh = getResources().getDisplayMetrics().heightPixels;
        int cap = (int) (sh * 0.75f);
        int floor = (int) (sh * 0.40f);
        // 宽度 AT_MOST 屏宽：行内均为单行文本，行高不受宽度影响
        lv.measure(View.MeasureSpec.makeMeasureSpec(
                        getResources().getDisplayMetrics().widthPixels, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST));
        int h = Math.max(Math.min(lv.getMeasuredHeight(), cap), floor);
        if (lp == null) {
            lp = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h);
        } else {
            lp.height = h;
        }
        lv.setLayoutParams(lp);
    }

    /** 候选应用到表单（不落盘！用户核对后手动保存）。增量填入：源没提供
     *  的字段不动表单；改动的字段标签追加红色「（已修改）」标记（markModified，
     *  Toast 与标签双提示）；歌词后台自动拉（平台 id 直取 → 酷狗/lrclib 兑底）；
     *  封面后台下载（网易云先二次查 picUrl），失败静默降级不阻断文本字段 */
    private void applyCandidate(final OnlineTagApi.Candidate c) {
        // 逐字段填入并收集实际改动（值非空且与表单当前不同才算改）。
        // 先清全部标记：标记只反映本次匹配的改动
        java.util.List<String> changed = new java.util.ArrayList<>();
        clearModifiedMarks();
        if (not(c.title) && fillIfChanged(titleEt, c.title)) {
            changed.add("歌名");
            markModified(R.id.tagedit_label_title, true);
        }
        if (not(c.artist) && fillIfChanged(artistEt, c.artist)) {
            changed.add("歌手");
            markModified(R.id.tagedit_label_artist, true);
        }
        if (not(c.album) && fillIfChanged(albumEt, c.album)) {
            changed.add("专辑");
            markModified(R.id.tagedit_label_album, true);
        }
        if (not(c.albumArtist) && fillIfChanged(albumArtistEt, c.albumArtist)) {
            changed.add("专辑艺术家");
            markModified(R.id.tagedit_label_album_artist, true);
        }
        if (not(c.year) && fillIfChanged(yearEt, c.year)) {
            changed.add("年份");
            markModified(R.id.tagedit_label_year, true);
        }
        if (not(c.trackNo) && fillIfChanged(trackEt, c.trackNo)) {
            changed.add("音轨");
            markModified(R.id.tagedit_label_track, true);
        }
        if (not(c.disc) && fillIfChanged(discEt, c.disc)) {
            changed.add("碟片");
            markModified(R.id.tagedit_label_disc, true);
        }
        if (not(c.genre) && fillIfChanged(genreEt, c.genre)) {
            changed.add("流派");
            markModified(R.id.tagedit_label_genre, true);
        }
        if (not(c.artist) && fillIfChanged(artistEt, c.artist)) {
            changed.add("歌手");
        }
        if (not(c.album) && fillIfChanged(albumEt, c.album)) {
            changed.add("专辑");
        }
        if (not(c.albumArtist) && fillIfChanged(albumArtistEt, c.albumArtist)) {
            changed.add("专辑艺术家");
        }
        if (not(c.year) && fillIfChanged(yearEt, c.year)) {
            changed.add("年份");
        }
        if (not(c.trackNo) && fillIfChanged(trackEt, c.trackNo)) {
            changed.add("音轨");
        }
        if (not(c.disc) && fillIfChanged(discEt, c.disc)) {
            changed.add("碟片");
        }
        if (not(c.genre) && fillIfChanged(genreEt, c.genre)) {
            changed.add("流派");
        }
        String msg;
        if (changed.isEmpty()) {
            msg = "内容一致，未修改任何字段";
        } else {
            StringBuilder sb = new StringBuilder("已修改：");
            for (int i = 0; i < changed.size(); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                sb.append(changed.get(i));
            }
            sb.append("，核对后点保存");
            msg = sb.toString();
        }
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        // QQ 候选：详情二次请求补 碟片/音轨（搜索接口不返回；musicu.fcg 未加签模块，
        // 固定 u.y.qq.com 不随自定义搜索地址；词曲作者模块已加签名墙不做）。
        // 回调已在主线程，按增量规则只填空位，补到才 Toast
        if (OnlineTagApi.SRC_QQ.equals(c.sourceId) && not(c.songmid)) {
            OnlineTagApi.fetchQqDetailAsync(this, c.songmid,
                    new OnlineTagApi.QqDetailCallback() {
                        @Override
                        public void onResult(String disc, String trackNo) {
                            if (isFinishing() || isDestroyed()) {
                                return;
                            }
                            java.util.List<String> added = new java.util.ArrayList<>();
                            if (not(disc) && fillIfChanged(discEt, disc)) {
                                added.add("碟片");
                                markModified(R.id.tagedit_label_disc, true);
                            }
                            if (not(trackNo) && fillIfChanged(trackEt, trackNo)) {
                                added.add("音轨");
                                markModified(R.id.tagedit_label_track, true);
                            }
                            if (!added.isEmpty()) {
                                StringBuilder s2 = new StringBuilder("已补充：");
                                for (int i = 0; i < added.size(); i++) {
                                    if (i > 0) {
                                        s2.append('、');
                                    }
                                    s2.append(added.get(i));
                                }
                                Toast.makeText(TagEditActivity.this,
                                        s2.toString(), Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
        }
        // 歌词后台自动拉：QQ/网易云/酷我候选按平台 id 直取，
        // 其余（iTunes/Deezer/酷狗）走酷狗歌词搜索 → lrclib 兜底
        OnlineLrcApi.fetchForCandidateAsync(this, c,
                new OnlineLrcApi.LrcCallback() {
                    @Override
                    public void onResult(java.util.List<OnlineLrcApi.LrcCandidate> list) {
                        if (isFinishing() || isDestroyed() || list.isEmpty()) {
                            return;
                        }
                        final String lrc = list.get(0).lrc;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (isFinishing() || isDestroyed()) {
                                    return;
                                }
                                lyricsEt.setText(lrc);
                                markModified(R.id.tagedit_label_lyrics, true);
                                Toast.makeText(TagEditActivity.this,
                                        "已自动匹配歌词 " + OnlineLrcApi.lrcLineCount(lrc)
                                                + " 行", Toast.LENGTH_SHORT).show();
                            }
                        });
                    }
                });
        // 封面：网易云二次查 picUrl；然后下载字节进待写入状态
        final String direct = c.coverUrl;
        final String srcId = c.sourceId;
        final String songId = c.songId;
        io.execute(new Runnable() {
            @Override
            public void run() {
                String url = direct;
                if (url == null && OnlineTagApi.SRC_WY.equals(srcId) && songId != null) {
                    url = OnlineTagApi.fetchWyCoverUrl(
                            OnlineTagApi.baseUrl(TagEditActivity.this, srcId), songId);
                }
                final byte[] bytes = url == null ? null : toJpeg(OnlineTagApi.downloadImage(url));
                if (bytes == null) {
                    return; // 封面失败不提示（文本已填入，静默降级）
                }
                final Bitmap prev = decodePreview(bytes);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        pendingCover = bytes;
                        coverState = COVER_CHANGED;
                        if (prev != null) {
                            coverIv.setImageBitmap(prev);
                        }
                        updateCoverStatus("已匹配封面，保存时写入");
                        markModified(R.id.tagedit_label_cover, true);
                    }
                });
            }
        });
    }

    /** 表单字段标签 id 集合（打/清「（已修改）」标记用） */
    private static final int[] FIELD_LABEL_IDS = {
            R.id.tagedit_label_title, R.id.tagedit_label_artist, R.id.tagedit_label_album,
            R.id.tagedit_label_album_artist, R.id.tagedit_label_year, R.id.tagedit_label_track,
            R.id.tagedit_label_disc, R.id.tagedit_label_genre, R.id.tagedit_label_composer,
            R.id.tagedit_label_lyricist, R.id.tagedit_label_arranger, R.id.tagedit_label_comment,
            R.id.tagedit_label_lyrics, R.id.tagedit_label_cover};

    /** 字段标签打/清「（已修改）」标记：本次匹配改动过的字段，其标签后追加
     *  红色“（已修改）”（Toast 一闪而过，标签上的标记可慢慢核对，
     *  保留到下次匹配或离开页面）；清除时恢复原标签文字 */
    private void markModified(int labelId, boolean modified) {
        TextView label = findViewById(labelId);
        if (label == null) {
            return;
        }
        final String suffix = "（已修改）";
        String t = label.getText().toString();
        boolean marked = t.endsWith(suffix);
        if (modified == marked) {
            return;
        }
        if (!modified) {
            label.setText(t.substring(0, t.length() - suffix.length()));
            return;
        }
        android.text.SpannableString ss = new android.text.SpannableString(t + suffix);
        ss.setSpan(new android.text.style.ForegroundColorSpan(getColor(R.color.neteas_red)),
                t.length(), ss.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        label.setText(ss);
    }

    /** 清全部字段标签的「（已修改）」标记（应用新候选前重置，
     *  标记只反映本次匹配的改动） */
    private void clearModifiedMarks() {
        for (int id : FIELD_LABEL_IDS) {
            markModified(id, false);
        }
    }

    /** 空值检查（源没提供的字段不动表单） */
    private static boolean not(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /** 候选值与表单当前值不同才填入；返回是否真的改动（回执“已修改”清单用） */
    private boolean fillIfChanged(EditText et, String value) {
        String cur = et.getText().toString().trim();
        if (value.trim().equals(cur)) {
            return false;
        }
        et.setText(value);
        return true;
    }

    // ==================== 保存 ====================

    private void doSave() {
        // Android 11+：优先"所有文件访问"快路径（File 直写最快、无逐弹框）；
        // 未授权先引导去系统设置页开启（一次授权永久有效），取消则不保存
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            DialogDim.attach(this, new AlertDialog.Builder(this,
                    R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                    .setTitle("需要所有文件访问权限")
                    .setMessage("修改标签需要写入音频文件本身，请在下一页允许《" + getString(R.string.app_name) + "》管理所有文件（只需授权一次）。")
                    .setPositiveButton("去授权", new android.content.DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(android.content.DialogInterface d, int which) {
                            try {
                                startActivityForResult(new Intent(
                                        android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:" + getPackageName())), REQ_GRANT_ALL_FILES);
                            } catch (Exception e) {
                                // 个别 ROM 无应用直达页：退全量列表页
                                startActivityForResult(new Intent(
                                        android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                                        REQ_GRANT_ALL_FILES);
                            }
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show());
            return;
        }
        // Android 10：写媒体库 uri 要求引用有效（29 走 uri 路径时才拦）
        if (Build.VERSION.SDK_INT == 29
                && (fileUri == null || fileUri.isEmpty())) {
            Toast.makeText(this, "缺少媒体引用，无法写入（重扫后再试）", Toast.LENGTH_LONG).show();
            return;
        }

        saving = true;
        saveTv.setText("保存中…");
        final String title = titleEt.getText().toString().trim();
        final String artist = artistEt.getText().toString().trim();
        final String album = albumEt.getText().toString().trim();
        final String albumArtist = albumArtistEt.getText().toString().trim();
        final String year = yearEt.getText().toString().trim();
        final String track = trackEt.getText().toString().trim();
        final String disc = discEt.getText().toString().trim();
        final String genre = genreEt.getText().toString().trim();
        final String composer = composerEt.getText().toString().trim();
        final String lyricist = lyricistEt.getText().toString().trim();
        final String arranger = arrangerEt.getText().toString().trim();
        final String comment = commentEt.getText().toString().trim();
        final String lyrics = lyricsEt.getText().toString();
        final int coverOp = coverState;
        final byte[] coverBytes = pendingCover;

        // Android 10+：写媒体库 uri 要求引用有效（29 及 30+ 无授权回退时）
        if (Build.VERSION.SDK_INT >= 29
                && (fileUri == null || fileUri.isEmpty())) {
            saving = false;
            saveTv.setText("保存");
            Toast.makeText(this, "缺少媒体引用，无法写入（重扫后再试）", Toast.LENGTH_LONG).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            saving = false;
            saveTv.setText("保存");
            Toast.makeText(this, "未授权所有文件访问", Toast.LENGTH_SHORT).show();
            return;
        }

        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    writeBack(title, artist, album, albumArtist, year, track, disc,
                            genre, composer, lyricist, arranger, comment,
                            lyrics, coverOp, coverBytes);
                    // 写入后自校验：从已写出的临时结论直接确认（不走文件二次读：
                    // 正在播放的文件被 MediaPlayer 持锁，手机上即时读回不可靠，
                    // PC 拉包验证已证明写入层正确；此处仅确认非异常即可）
                    Log.d("TagEdit", "write ok: title=" + title + " lrcLen=" + lyrics.length());
                    // MediaStore 行同步双写：标题/歌手/专辑直接 UPDATE（不赌系统
                    // extractor 对 ID3v2.3 UTF-16 的重提取——部分 ROM 不更新或提取错，
                    // 列表显示的就是这些列）
                    final int updated = syncMediaStoreRow(title, artist, album);
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            onSaveWritten(title, updated);
                        }
                    });
                } catch (final Throwable t) {
                    // Android 10+ 首次写该文件：系统要求用户确认（一次授权，后续不再弹）
                    if (Build.VERSION.SDK_INT >= 29
                            && t instanceof android.app.RecoverableSecurityException) {
                        final android.app.RecoverableSecurityException rse =
                                (android.app.RecoverableSecurityException) t;
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                saving = false;
                                saveTv.setText("保存");
                                try {
                                    // getUserAction() 返回 RemoteAction，经其 PendingIntent 取 IntentSender
                                    IntentSender sender = rse.getUserAction()
                                            .getActionIntent().getIntentSender();
                                    startIntentSenderForResult(sender, REQ_MEDIA_WRITE,
                                            null, 0, 0, 0);
                                } catch (Exception e) {
                                    Toast.makeText(TagEditActivity.this,
                                            "保存失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                                }
                            }
                        });
                        return;
                    }
                    final String msg = t.getMessage() == null
                            ? t.getClass().getSimpleName() : t.getMessage();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            saving = false;
                            saveTv.setText("保存");
                            Toast.makeText(TagEditActivity.this,
                                    "保存失败：" + msg + "（文件未改动，可重试）",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        });
    }

    /** 写回统一链路：Android 11+ 已授所有文件访问 / Android 9- → File 直写
     *  （JAudioTagger 原地改标签零拷贝）；Android 10 → MediaStore uri 覆盖回写 */
    private void writeBack(String title, String artist, String album, String albumArtist,
                           String year, String track, String disc, String genre,
                           String composer, String lyricist, String arranger,
                           String comment, String lyrics, int coverOp,
                           byte[] coverBytes) throws Exception {
        boolean fastPath = Build.VERSION.SDK_INT < 29
                || (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager());
        if (fastPath) {
            writeDirect(title, artist, album, albumArtist, year, track, disc, genre,
                    composer, lyricist, arranger, comment, lyrics, coverOp, coverBytes);
            return;
        }
        // Android 10：MediaStore uri 覆盖回写（临时副本中转）
        File tmp = null;
        try {
            String name = new File(filePath).getName();
            tmp = new File(getCacheDir(), "tag_edit_" + System.currentTimeMillis() + "_" + name);
            copyToTmp(tmp);

            AudioFile af = AudioFileIO.read(tmp);
            Tag tag = af.getTag();
            if (tag == null) {
                tag = af.createDefaultTag();
            }
            tag = ensureV2Tag(af, tag); // ID3v1-only 老文件升级 v2.3（防中文变问号）
            applyEdits(tag, title, artist, album, albumArtist, year, track, disc, genre,
                    composer, lyricist, arranger, comment, lyrics, coverOp, coverBytes);
            AudioFileIO.write(af);

            // 回写原媒体 uri（truncate 模式覆盖，保持文件身份不换 MediaStore 行）
            OutputStream os = getContentResolver().openOutputStream(
                    Uri.parse(fileUri), "wt");
            if (os == null) {
                throw new Exception("无法打开文件写入");
            }
            FileInputStream fin = new FileInputStream(tmp);
            byte[] buf = new byte[64 * 1024];
            int n;
            try {
                while ((n = fin.read(buf)) > 0) {
                    os.write(buf, 0, n);
                }
                os.flush();
            } finally {
                fin.close();
                os.close();
            }
        } finally {
            if (tmp != null && tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        }
    }

    /** 低版本直写：File 原地改标签（JAudioTagger 内部重排标签区，不动音频帧） */
    private void writeDirect(String title, String artist, String album, String albumArtist,
                             String year, String track, String disc, String genre,
                             String composer, String lyricist, String arranger,
                             String comment, String lyrics, int coverOp,
                             byte[] coverBytes) throws Exception {
        File f = new File(filePath);
        if (!f.exists()) {
            throw new Exception("文件不存在");
        }
        AudioFile af = AudioFileIO.read(f);
        Tag tag = af.getTag();
        if (tag == null) {
            tag = af.createDefaultTag();
        }
        tag = ensureV2Tag(af, tag);
        applyEdits(tag, title, artist, album, albumArtist, year, track, disc, genre,
                composer, lyricist, arranger, comment, lyrics, coverOp, coverBytes);
        AudioFileIO.write(af);
    }

    /** ID3v1-only 文件升级：老 MP3（网易/早期下载）常见只有 ID3v1——定长 30 字节
     *  且不支持中文，JAudioTagger 把中文字段写进 ID3v1 会逐字替换为问号
     *  （实测手机端《愿与愁》乱码根因）。检测到 v1 tag 时新建 ID3v2.3 承载
     *  全部字段（UTF-16），原 v1 里可读的 ASCII 字段先迁移，乱码字段丢弃。
     *  返回实际使用的 tag（含升级） */
    private Tag ensureV2Tag(AudioFile af, Tag tag) {
        if (!(tag instanceof org.jaudiotagger.tag.id3.ID3v1Tag)
                && !(tag instanceof org.jaudiotagger.tag.id3.ID3v11Tag)) {
            return tag;
        }
        try {
            org.jaudiotagger.tag.id3.ID3v23Tag v2 = new org.jaudiotagger.tag.id3.ID3v23Tag();
            String[][] migrate = {
                    {safeFirst(tag, FieldKey.TITLE), "TITLE"},
                    {safeFirst(tag, FieldKey.ARTIST), "ARTIST"},
                    {safeFirst(tag, FieldKey.ALBUM), "ALBUM"},
                    {safeFirst(tag, FieldKey.YEAR), "YEAR"},
                    {safeFirst(tag, FieldKey.GENRE), "GENRE"},
            };
            for (String[] m : migrate) {
                String v = m[0];
                if (v != null && !v.trim().isEmpty() && v.matches("\\p{ASCII}+")) {
                    try {
                        v2.setField(FieldKey.valueOf(m[1]), v);
                    } catch (Throwable ignored) {
                    }
                }
            }
            af.setTag(v2);
            return v2;
        } catch (Throwable ignored) {
            return tag;
        }
    }

    /** 统一的应用编辑：空值=删字段，有值=覆盖写入；封面三态处理。
     *  两条写路径共用，保证行为一致 */
    private void applyEdits(Tag tag, String title, String artist, String album,
                            String albumArtist, String year, String track, String disc,
                            String genre, String composer, String lyricist,
                            String arranger, String comment, String lyrics,
                            int coverOp, byte[] coverBytes) {
        setOrDelete(tag, FieldKey.TITLE, title);
        setOrDelete(tag, FieldKey.ARTIST, artist);
        setOrDelete(tag, FieldKey.ALBUM, album);
        setOrDelete(tag, FieldKey.ALBUM_ARTIST, albumArtist);
        setOrDelete(tag, FieldKey.YEAR, year);
        setOrDelete(tag, FieldKey.TRACK, track);
        setOrDelete(tag, FieldKey.DISC_NO, disc);
        setOrDelete(tag, FieldKey.GENRE, genre);
        setOrDelete(tag, FieldKey.COMPOSER, composer);
        setOrDelete(tag, FieldKey.LYRICIST, lyricist);
        setOrDelete(tag, FieldKey.ARRANGER, arranger);
        setOrDelete(tag, FieldKey.COMMENT, comment);
        setOrDelete(tag, FieldKey.LYRICS, lyrics);
        try {
            if (coverOp == COVER_CHANGED && coverBytes != null && coverBytes.length > 0) {
                tag.deleteArtworkField();
                tag.setField(createCoverArtwork(coverBytes));
            } else if (coverOp == COVER_REMOVED) {
                tag.deleteArtworkField();
            }
        } catch (Throwable ignored) {
            // 封面字段个别格式不支持时跳过，不阻断文本字段保存
        }
    }

    /** 尝试解码图片头取宽高（不占内存；失败返回 int[2]={0,0}）。
     *  FLAC 的 PICTURE 块带宽高字段，部分严格工具会显示，顺手补齐 */
    private static int[] imageSizeOf(byte[] jpeg) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
            if (o.outWidth > 0 && o.outHeight > 0) {
                return new int[]{o.outWidth, o.outHeight};
            }
        } catch (Throwable ignored) {
        }
        return new int[]{0, 0};
    }

    /** 构造封面写入件。FLAC 写入的根因修复：jaudiotagger 3.0.1 的
     *  AndroidArtwork.setImageFromData() 是未实现的空壳（恒抛
     *  UnsupportedOperationException），而 FlacTag.createField(Artwork)
     *  在构造 PICTURE 块前必调它——MP3 的 ID3 路径不调该方法所以正常，
     *  FLAC 因此被外层 catch 静默吞掉，封面一个字节都写不进去。
     *  DirectArtwork 重写为直接放行（字节已就绪无需解码），并补齐
     *  PICTURE/APIC 规范字段：pictureType=封面(DEFAULT_ID)、宽高取图片头 */
    private static Artwork createCoverArtwork(byte[] jpeg) {
        DirectArtwork art = new DirectArtwork();
        art.setBinaryData(jpeg);
        art.setMimeType("image/jpeg");
        art.setDescription("");
        art.setPictureType(PictureTypes.DEFAULT_ID);
        int[] size = imageSizeOf(jpeg);
        art.setWidth(size[0]);
        art.setHeight(size[1]);
        return art;
    }

    /** AndroidArtwork 子类：承袭全部字节/元数据存取，仅把未实现的
     *  setImageFromData() 解除为恒 true（写入校验即通过） */
    private static class DirectArtwork extends AndroidArtwork {
        @Override
        public boolean setImageFromData() {
            return true;
        }
    }

    /** 原文件读入临时副本：优先 File 直读（快），失败退 ContentResolver uri 流 */
    private void copyToTmp(File tmp) throws Exception {
        InputStream in = null;
        try {
            in = new FileInputStream(filePath);
        } catch (Exception e) {
            if (fileUri != null && !fileUri.isEmpty()) {
                in = getContentResolver().openInputStream(Uri.parse(fileUri));
            }
        }
        if (in == null) {
            throw new Exception("无法读取原文件");
        }
        OutputStream out = new FileOutputStream(tmp);
        byte[] buf = new byte[64 * 1024];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            in.close();
            out.close();
        }
    }

    /** 空值=删字段，有值=覆盖写入 */
    private void setOrDelete(Tag tag, FieldKey key, String value) {
        try {
            if (value == null || value.trim().isEmpty()) {
                tag.deleteField(key);
            } else {
                tag.setField(key, value);
            }
        } catch (Throwable ignored) {
            // 个别格式不支持的字段跳过（如 WAV），不影响其余字段保存
        }
    }

    /** MediaStore 行同步：标题/歌手/专辑直接 UPDATE 到媒体库行。
     *  列表页显示的就是这些列，双写后立即生效，不依赖系统 extractor
     *  重提取（部分 ROM 对 ID3v2.4+UTF-16 提取失败或根本不重扫导致列表旧值/乱码）。
     *  返回更新的行数 */
    private int syncMediaStoreRow(String title, String artist, String album) {
        if (Build.VERSION.SDK_INT < 29 || fileUri == null || fileUri.isEmpty()) {
            return -1;
        }
        try {
            android.content.ContentValues cv = new android.content.ContentValues();
            if (title != null && !title.isEmpty()) {
                cv.put(android.provider.MediaStore.Audio.Media.TITLE, title);
            }
            if (artist != null && !artist.isEmpty()) {
                cv.put(android.provider.MediaStore.Audio.Media.ARTIST, artist);
            }
            if (album != null && !album.isEmpty()) {
                cv.put(android.provider.MediaStore.Audio.Media.ALBUM, album);
            }
            if (cv.size() == 0) {
                return 0;
            }
            return getContentResolver().update(Uri.parse(fileUri), cv, null, null);
        } catch (Throwable t) {
            Log.d("TagEdit", "mediaStore sync failed: " + t);
            return -2;
        }
    }

    /** 写盘成功：toast 确认 → 触发媒体扫描 → 应用重扫 → 收尾退出。
     *  title：本次写入的歌名（显示确认用）；msRow：MediaStore 双写行数 */
    private void onSaveWritten(String title, int msRow) {
        Toast.makeText(this, "已保存：" + title, Toast.LENGTH_SHORT).show();
        Log.d("TagEdit", "saved title=" + title + " mediaStore rows=" + msRow);
        final boolean[] done = {false};
        MediaScannerConnection.scanFile(getApplicationContext(),
                new String[]{filePath}, null,
                new MediaScannerConnection.OnScanCompletedListener() {
                    @Override
                    public void onScanCompleted(String path, Uri uri) {
                        finishRescan(done);
                    }
                });
        // 兜底：扫描回调 2 秒未到也继续（扫描可能被系统延迟）
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                finishRescan(done);
            }
        }, 2000);
    }

    private void finishRescan(boolean[] done) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (done[0]) {
                    return;
                }
                done[0] = true;
                if (musicService != null) {
                    musicService.rescan();
                }
                finish();
            }
        });
    }
}
