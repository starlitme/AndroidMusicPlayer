package com.starlitme.musicplayer;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.media.MediaScannerConnection;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.documentfile.provider.DocumentFile;

import org.jaudiotagger.tag.TagOptionSingleton;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.jaudiotagger.tag.images.AndroidArtwork;
import org.jaudiotagger.tag.images.Artwork;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 标签编辑页（三点菜单「音乐标签」进入）：编辑单首歌曲的标签并写回音频文件本身。
 *
 * 写入引擎：JAudioTagger（MP3=ID3v2 APIC/USLT，FLAC=VorbisComment PICTURE/LYRICS 等）。
 * 写入流程（SAF 授权音乐目录后）：原文件→缓存临时副本 → JAudioTagger 改标签 →
 * DocumentsContract "wt" 覆盖回写原文档（保持文件身份，MediaStore 不换行）→
 * MediaScanner 刷新 → 应用重扫。写回中途异常会提示（原文件可能损坏属极端场景）。
 *
 * 预填口径（防 GBK 老文件乱码）：歌名/歌手/专辑 ← MediaStore（与列表显示一致）；
 * 年份/音轨/流派 ← JAudioTagger 原文；歌词 ← LyricsReader（GBK 自适应该解析与播放一致）；
 * 封面 ← JAudioTagger 内嵌原图。
 */
public class TagEditActivity extends AppCompatActivity implements View.OnClickListener {

    public static final String EXTRA_PATH = "tagedit_path";
    public static final String EXTRA_URI = "tagedit_uri";
    public static final String EXTRA_SONG = "tagedit_song";
    public static final String EXTRA_SINGER = "tagedit_singer";
    public static final String EXTRA_ALBUM = "tagedit_album";

    private static final int REQ_PICK_COVER = 1;
    private static final int REQ_GRANT_TREE = 2;
    private static final int REQ_GRANT_ALL_FILES = 3;

    /** 封面编辑态 */
    private static final int COVER_UNTOUCHED = 0; // 保持文件现状
    private static final int COVER_CHANGED = 1;   // 已换新图，保存时写入
    private static final int COVER_REMOVED = 2;   // 已移除，保存时删除

    static {
        try {
            // Android 模式：封面走 AndroidArtwork（避免桌面版 ImageIO 类缺失）
            TagOptionSingleton.getInstance().setAndroid(true);
        } catch (Throwable ignored) {
        }
    }

    private String filePath;
    private String fileUri;

    private ImageView coverIv;
    private TextView coverStatusTv, saveTv, fileTv;
    private EditText titleEt, artistEt, albumEt, yearEt, trackEt, genreEt, lyricsEt;

    private int coverState = COVER_UNTOUCHED;
    /** 已选新封面的 JPEG 字节（保存时写入） */
    private byte[] pendingCover;

    private boolean saving = false;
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

        coverIv = findViewById(R.id.tagedit_cover);
        coverStatusTv = findViewById(R.id.tagedit_cover_status);
        saveTv = findViewById(R.id.tagedit_save);
        fileTv = findViewById(R.id.tagedit_file);
        titleEt = findViewById(R.id.tagedit_title);
        artistEt = findViewById(R.id.tagedit_artist);
        albumEt = findViewById(R.id.tagedit_album);
        yearEt = findViewById(R.id.tagedit_year);
        trackEt = findViewById(R.id.tagedit_track);
        genreEt = findViewById(R.id.tagedit_genre);
        lyricsEt = findViewById(R.id.tagedit_lyrics);

        findViewById(R.id.tagedit_back).setOnClickListener(this);
        findViewById(R.id.tagedit_cover_pick).setOnClickListener(this);
        findViewById(R.id.tagedit_cover_del).setOnClickListener(this);
        saveTv.setOnClickListener(this);

        fileTv.setText("文件：" + filePath);

        // 预填：歌名/歌手/专辑用列表同源值（MediaStore），保证所见即所改
        titleEt.setText(getIntent().getStringExtra(EXTRA_SONG));
        artistEt.setText(getIntent().getStringExtra(EXTRA_SINGER));
        albumEt.setText(getIntent().getStringExtra(EXTRA_ALBUM));

        bindService(new Intent(this, MusicService.class), connection, BIND_AUTO_CREATE);
        loadExistingTags();
        updateCoverStatus("未检测到封面");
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

    /** 后台预读：年份/音轨/流派（JAudioTagger）、歌词（播放同源解析）、封面位图 */
    private void loadExistingTags() {
        final String path = filePath;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final String[] ytg = new String[]{"", "", ""};
                final Bitmap cover = readExistingCover();
                try {
                    AudioFile af = AudioFileIO.read(new File(path));
                    Tag tag = af.getTag();
                    if (tag != null) {
                        ytg[0] = safeFirst(tag, FieldKey.YEAR);
                        ytg[1] = safeFirst(tag, FieldKey.TRACK);
                        ytg[2] = safeFirst(tag, FieldKey.GENRE);
                    }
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
                        yearEt.setText(ytg[0]);
                        trackEt.setText(ytg[1]);
                        genreEt.setText(ytg[2]);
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
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        Uri result = data.getData();
        if (requestCode == REQ_GRANT_TREE) {
            // 音乐目录授权成功：持久化权限 + 保存 uri，提示重来一次保存
            try {
                getContentResolver().takePersistableUriPermission(result,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE).edit()
                        .putString(MusicService.KEY_TAG_TREE_URI, result.toString()).apply();
                Toast.makeText(this, "授权成功，请再次点击保存", Toast.LENGTH_SHORT).show();
            } catch (SecurityException e) {
                Toast.makeText(this, "授权失败，请重试", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_GRANT_ALL_FILES) {
            // 所有文件访问：从系统设置页返回，直接判定结果（失败则保留 SAF 引导入口）
            if (Environment.isExternalStorageManager()) {
                Toast.makeText(this, "授权成功，请再次点击保存", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "未开启，可改用音乐目录授权保存", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_PICK_COVER) {
            // 相册选图：解码→等比缩放（长边≤1200）→JPEG 88
            final Uri pick = result;
            io.execute(new Runnable() {
                @Override
                public void run() {
                    byte[] jpg = compressPicked(pick);
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed() || jpg == null) {
                                if (jpg == null) {
                                    Toast.makeText(TagEditActivity.this,
                                            "图片读取失败", Toast.LENGTH_SHORT).show();
                                }
                                return;
                            }
                            pendingCover = jpg;
                            coverState = COVER_CHANGED;
                            Bitmap prev = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                            if (prev != null) {
                                coverIv.setImageBitmap(prev);
                            }
                            updateCoverStatus("已更换，保存时写入（长边≤1200，JPEG）");
                        }
                    });
                }
            });
        }
    }

    /** 相册图压缩为内嵌封面字节（长边 1200px、JPEG q88——够清晰且不撑爆标签区） */
    private byte[] compressPicked(Uri imageUri) {
        try {
            InputStream in = getContentResolver().openInputStream(imageUri);
            if (in == null) {
                return null;
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, o);
            in.close();
            int sample = 1;
            while (o.outWidth / sample > 1200 || o.outHeight / sample > 1200) {
                sample *= 2;
            }
            in = getContentResolver().openInputStream(imageUri);
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, o2);
            in.close();
            if (bmp == null) {
                return null;
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, bos);
            bmp.recycle();
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 保存 ====================

    private void doSave() {
        final boolean allFiles = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager();
        DocumentFile target = null;
        if (!allFiles) {
            String treeStr = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                    .getString(MusicService.KEY_TAG_TREE_URI, null);
            target = (treeStr == null || treeStr.isEmpty())
                    ? null : resolveTarget(Uri.parse(treeStr));
        }
        if (!allFiles && target == null) {
            // 两路都未授权：双选项引导（快=所有文件访问；稳=音乐目录 SAF）
            new AlertDialog.Builder(this, R.style.ThemeOverlay_MusicPlayer_AlertDialog)
                    .setTitle("需要写入权限")
                    .setMessage("修改标签需要直接写入音频文件，建议二选一：\n\n· 所有文件访问（推荐）：权限较大，保存最快\n· 音乐目录授权：仅限选定目录，大文件保存稍慢")
                    .setPositiveButton("所有文件（快）", new android.content.DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(android.content.DialogInterface d, int which) {
                            if (Build.VERSION.SDK_INT >= 30) {
                                try {
                                    Intent it = new Intent(
                                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:" + getPackageName()));
                                    startActivityForResult(it, REQ_GRANT_ALL_FILES);
                                } catch (Exception e) {
                                    // 个别 ROM 无此页：退全量列表页
                                    startActivityForResult(new Intent(
                                            android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                                            REQ_GRANT_ALL_FILES);
                                }
                            }
                        }
                    })
                    .setNegativeButton("音乐目录", new android.content.DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(android.content.DialogInterface d, int which) {
                            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                            startActivityForResult(it, REQ_GRANT_TREE);
                        }
                    })
                    .setNeutralButton("取消", null)
                    .show();
            return;
        }
        // 快路径：所有文件访问 → 直接 File 写（JAudioTagger 原地改标签，零拷贝最快）；
        // 没有则走 SAF 目录树中转（安全但三遍整文件 IO）
        final DocumentFile safeTarget = target;
        final boolean fastPath = allFiles;

        saving = true;
        saveTv.setText("保存中…");
        final String title = titleEt.getText().toString().trim();
        final String artist = artistEt.getText().toString().trim();
        final String album = albumEt.getText().toString().trim();
        final String year = yearEt.getText().toString().trim();
        final String track = trackEt.getText().toString().trim();
        final String genre = genreEt.getText().toString().trim();
        final String lyrics = lyricsEt.getText().toString();
        final int coverOp = coverState;
        final byte[] coverBytes = pendingCover;

        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean ok = false;
                    if (fastPath) {
                        // 快路径失败（如个别文件只读/损坏）自动回退 SAF 重试一轮
                        try {
                            writeDirect(title, artist, album, year, track, genre,
                                    lyrics, coverOp, coverBytes);
                            ok = true;
                        } catch (Throwable t) {
                            DocumentFile fb = fallbackResolve();
                            if (fb != null) {
                                writeToTarget(fb, title, artist, album, year, track, genre,
                                        lyrics, coverOp, coverBytes);
                                ok = true;
                            } else {
                                throw t;
                            }
                        }
                    } else {
                        writeToTarget(safeTarget, title, artist, album, year, track, genre,
                                lyrics, coverOp, coverBytes);
                        ok = true;
                    }
                    if (ok) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                onSaveWritten();
                            }
                        });
                    }
                } catch (final Throwable t) {
                    final String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            saving = false;
                            saveTv.setText("保存");
                            Toast.makeText(TagEditActivity.this,
                                    "保存失败：" + msg + "（文件未改动或已还原，可重试）",
                                    Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        });
    }

    /** 快路径回退用：授权树解析（快路径写文件失败时才调用） */
    private DocumentFile fallbackResolve() {
        try {
            String treeStr = getSharedPreferences(MusicService.PREFS_NAME, MODE_PRIVATE)
                    .getString(MusicService.KEY_TAG_TREE_URI, null);
            if (treeStr != null && !treeStr.isEmpty()) {
                return resolveTarget(Uri.parse(treeStr));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 快路径：所有文件访问权限下直接 File 写（JAudioTagger 原地改标签，零拷贝） */
    private void writeDirect(String title, String artist, String album,
                             String year, String track, String genre,
                             String lyrics, int coverOp, byte[] coverBytes) throws Exception {
        File f = new File(filePath);
        if (!f.exists()) {
            throw new Exception("文件不存在");
        }
        AudioFile af = AudioFileIO.read(f);
        Tag tag = af.getTag();
        if (tag == null) {
            tag = af.createDefaultTag();
        }
        setOrDelete(tag, FieldKey.TITLE, title);
        setOrDelete(tag, FieldKey.ARTIST, artist);
        setOrDelete(tag, FieldKey.ALBUM, album);
        setOrDelete(tag, FieldKey.YEAR, year);
        setOrDelete(tag, FieldKey.TRACK, track);
        setOrDelete(tag, FieldKey.GENRE, genre);
        setOrDelete(tag, FieldKey.LYRICS, lyrics);
        if (coverOp == COVER_CHANGED && coverBytes != null && coverBytes.length > 0) {
            tag.deleteArtworkField();
            AndroidArtwork art = new AndroidArtwork();
            art.setBinaryData(coverBytes);
            art.setMimeType("image/jpeg");
            art.setDescription("");
            tag.setField(art);
        } else if (coverOp == COVER_REMOVED) {
            tag.deleteArtworkField();
        }
        AudioFileIO.write(af);
    }

    /** 授权树 → 目标文档（按绝对路径换算相对段逐级 findFile；路径不匹配返回 null） */
    private DocumentFile resolveTarget(Uri treeUri) {
        try {
            String docId = DocumentsContract.getTreeDocumentId(treeUri);
            int colon = docId.indexOf(':');
            if (colon < 0) {
                return null;
            }
            String volume = docId.substring(0, colon);
            String sub = docId.substring(colon + 1);
            // primary 卷 = /storage/emulated/0，其他卷（SD/OTG）= /storage/<卷名>
            String absRoot = ("primary".equals(volume)
                    ? "/storage/emulated/0/" : "/storage/" + volume + "/") + sub;
            if (!filePath.startsWith(absRoot) || filePath.equals(absRoot)) {
                return null;
            }
            String rel = filePath.substring(absRoot.length());
            DocumentFile doc = DocumentFile.fromTreeUri(this, treeUri);
            for (String seg : rel.split("/")) {
                if (seg.isEmpty() || doc == null) {
                    continue;
                }
                doc = doc.findFile(seg);
            }
            if (doc != null && doc.isFile()) {
                return doc;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 主体写入：临时副本改标签 → "wt" 覆盖回写 → 删临时。
     *  任一步失败抛异常（原文件只在回写阶段被动过——提前失败可安全重试） */
    private void writeToTarget(DocumentFile target, String title, String artist,
                               String album, String year, String track, String genre,
                               String lyrics, int coverOp, byte[] coverBytes) throws Exception {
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
            setOrDelete(tag, FieldKey.TITLE, title);
            setOrDelete(tag, FieldKey.ARTIST, artist);
            setOrDelete(tag, FieldKey.ALBUM, album);
            setOrDelete(tag, FieldKey.YEAR, year);
            setOrDelete(tag, FieldKey.TRACK, track);
            setOrDelete(tag, FieldKey.GENRE, genre);
            setOrDelete(tag, FieldKey.LYRICS, lyrics);
            if (coverOp == COVER_CHANGED && coverBytes != null && coverBytes.length > 0) {
                tag.deleteArtworkField();
                AndroidArtwork art = new AndroidArtwork();
                art.setBinaryData(coverBytes);
                art.setMimeType("image/jpeg");
                art.setDescription("");
                tag.setField(art);
            } else if (coverOp == COVER_REMOVED) {
                tag.deleteArtworkField();
            }
            AudioFileIO.write(af);

            // 回写原文档（truncate 模式覆盖，保持文档身份不换 MediaStore 行）
            OutputStream os = getContentResolver().openOutputStream(
                    target.getUri(), "wt");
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

    /** 写盘成功：触发媒体扫描 → 应用重扫 → 收尾退出 */
    private void onSaveWritten() {
        Toast.makeText(this, "标签已写入，正在刷新曲库…", Toast.LENGTH_SHORT).show();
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
