package com.starlitme.musicplayer;

import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 权限申请与使用情况说明页。
 *
 * 入口：设置页「关于」区的「权限申请与使用情况说明」行（右侧箭头提示可进入）。
 *
 * 为什么正文放在 {@code res/raw/permissions.json} 而不是写死在布局里：
 * 这类合规文案会随商店要求反复修订，且条目是「权限名 + 中文名 + 适用范围 +
 * 用途说明」这种多字段结构。放进布局就得为每条权限抄一份 XML（改字段要全改），
 * 放进一份 JSON 则**改文案、加权限、加字段都不用碰 Java**——本页只负责渲染。
 *
 * 渲染约定（字段含义见 permissions.json 顶部）：
 * <ul>
 *   <li>{@code intro} → 顶部引导语</li>
 *   <li>{@code sections[]} → 分组；每组 {@code title} / {@code subtitle}（可无）/
 *       {@code note}（可无，浅灰底块）/ {@code items[]} 权限条目</li>
 *   <li>{@code items[].tags} → 右侧小标签（版本区间、「可选功能」这类限定词），可为空</li>
 *   <li>{@code commitments[]} → 页尾「数据承诺」逐条列出</li>
 * </ul>
 *
 * 容错：JSON 解析失败时页面显示一行「权限说明加载失败」而不是崩溃——
 * 这是出问题时用户唯一能自查的地方，宁可样式退化也不能白屏或闪退。
 */
public class PermissionsActivity extends AppCompatActivity {

    /** 列表项类型：一块内容一个类型，Adapter 按类型选布局 */
    private static final int TYPE_INTRO = 0;
    private static final int TYPE_SECTION = 1;
    private static final int TYPE_PERMISSION = 2;
    private static final int TYPE_NOTE = 3;
    private static final int TYPE_COMMITMENTS = 4;

    /** 渲染用的扁平行模型（分组标题/权限条目/补充说明/承诺都是一行） */
    private static final class Item {
        final int type;
        /** 权限条目：权限常量名 */
        String name;
        /** 权限条目：中文名 */
        String cn;
        /** 权限条目：用途说明 */
        String text;
        /** 权限条目：右侧小标签 */
        List<String> tags = new ArrayList<>();
        /** 分组标题 / 补充说明 / 引导语：正文 */
        String title;
        /** 分组标题：副标题 */
        String subtitle;
        /** 承诺条目 */
        List<String> lines = new ArrayList<>();

        Item(int type) {
            this.type = type;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_permissions);

        findViewById(R.id.perm_back).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        RecyclerView rv = findViewById(R.id.perm_rv);
        rv.setLayoutManager(new LinearLayoutManager(this));
        rv.setAdapter(new PermissionsAdapter(loadItems()));
    }

    /**
     * 读 {@code res/raw/permissions.json} 并拍平成扁平行列表。
     *
     * 为什么要拍平：分组卡片式布局要「一屏内可变高度卡片」，用嵌套 RecyclerView 或
     * 卡片内嵌动态子 View 都会让复用与滚动位置处理复杂化；拍平成一维行后，分组标题
     * 只是一行特殊样式的 item，滚动/复用交给 RecyclerView 常规处理。
     */
    private List<Item> loadItems() {
        List<Item> out = new ArrayList<>();
        try (InputStream in = getResources().openRawResource(R.raw.permissions)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            JSONObject root = new JSONObject(new String(bos.toByteArray(),
                    StandardCharsets.UTF_8));

            // ① 引导语（无则不占位）
            String intro = text(root, "intro");
            if (!intro.isEmpty()) {
                Item it = new Item(TYPE_INTRO);
                it.title = intro;
                out.add(it);
            }

            // ② 分组：标题 → 逐条权限 → 该组补充说明
            JSONArray sections = root.optJSONArray("sections");
            if (sections != null) {
                for (int i = 0; i < sections.length(); i++) {
                    JSONObject sec = sections.optJSONObject(i);
                    if (sec == null) {
                        continue;
                    }
                    Item head = new Item(TYPE_SECTION);
                    head.title = text(sec, "title");
                    head.subtitle = text(sec, "subtitle");
                    out.add(head);

                    JSONArray items = sec.optJSONArray("items");
                    if (items != null) {
                        for (int j = 0; j < items.length(); j++) {
                            JSONObject o = items.optJSONObject(j);
                            if (o == null) {
                                continue;
                            }
                            Item p = new Item(TYPE_PERMISSION);
                            p.name = text(o, "name");
                            p.cn = text(o, "cn");
                            p.text = text(o, "text");
                            JSONArray tags = o.optJSONArray("tags");
                            if (tags != null) {
                                for (int k = 0; k < tags.length(); k++) {
                                    if (tags.isNull(k)) {
                                        continue;
                                    }
                                    String tag = tags.optString(k, "");
                                    if (!tag.isEmpty()) {
                                        p.tags.add(tag);
                                    }
                                }
                            }
                            out.add(p);
                        }
                    }

                    String note = text(sec, "note");
                    if (!note.isEmpty()) {
                        Item nt = new Item(TYPE_NOTE);
                        nt.title = note;
                        out.add(nt);
                    }
                }
            }

            // ③ 页尾数据承诺
            JSONArray commitments = root.optJSONArray("commitments");
            if (commitments != null && commitments.length() > 0) {
                Item c = new Item(TYPE_COMMITMENTS);
                for (int i = 0; i < commitments.length(); i++) {
                    String line = commitments.optString(i, "");
                    if (!line.isEmpty()) {
                        c.lines.add(line);
                    }
                }
                out.add(c);
            }
        } catch (Throwable t) {
            // 故意吞掉异常原因：这是给用户看的兜底行，堆栈写在界面上没有意义
            Item err = new Item(TYPE_INTRO);
            err.title = "权限说明加载失败，请升级到最新版本后再试。";
            out.add(err);
        }
        return out;
    }

    /** 把 permissions.json 的扁平行渲染成对应布局（六种行样式各一个 ViewHolder） */
    private class PermissionsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {

        private final List<Item> items;

        PermissionsAdapter(List<Item> items) {
            this.items = items;
        }

        @Override
        public int getItemViewType(int position) {
            return items.get(position).type;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LayoutInflater li = LayoutInflater.from(PermissionsActivity.this);
            switch (viewType) {
                case TYPE_SECTION:
                    return new SectionVH(li.inflate(R.layout.item_perm_section, parent, false));
                case TYPE_PERMISSION:
                    return new PermissionVH(li.inflate(R.layout.item_perm_card, parent, false));
                case TYPE_NOTE:
                    return new NoteVH(li.inflate(R.layout.item_perm_note, parent, false));
                case TYPE_COMMITMENTS:
                    return new CommitmentsVH(li.inflate(R.layout.item_perm_commitments, parent, false));
                case TYPE_INTRO:
                default:
                    return new IntroVH(li.inflate(R.layout.item_perm_intro, parent, false));
            }
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Item it = items.get(position);
            if (holder instanceof IntroVH) {
                ((IntroVH) holder).tv.setText(it.title);
            } else if (holder instanceof SectionVH) {
                SectionVH h = (SectionVH) holder;
                h.title.setText(it.title);
                // 副标题可缺省：没有就整行收起，不留空白段落
                boolean hasSub = it.subtitle != null && !it.subtitle.isEmpty();
                h.sub.setText(hasSub ? it.subtitle : "");
                h.sub.setVisibility(hasSub ? View.VISIBLE : View.GONE);
            } else if (holder instanceof PermissionVH) {
                PermissionVH h = (PermissionVH) holder;
                h.name.setText(it.name);
                h.cn.setText(it.cn);
                h.text.setText(it.text);
                bindTags(h.tags, it.tags);
            } else if (holder instanceof NoteVH) {
                ((NoteVH) holder).tv.setText(it.title);
            } else if (holder instanceof CommitmentsVH) {
                bindCommitments((CommitmentsVH) holder, it.lines);
            }
        }

        @Override
        public int getItemCount() {
            return items.size();
        }
    }

    /** 右侧小标签：条数不定（0~2 个），所以在运行时建 TextView，而不是在布局里写死槽位 */
    private void bindTags(LinearLayout container, List<String> tags) {
        container.removeAllViews();
        if (tags.isEmpty()) {
            container.setVisibility(View.GONE);
            return;
        }
        container.setVisibility(View.VISIBLE);
        for (String tag : tags) {
            TextView tv = new TextView(this);
            tv.setText(tag);
            tv.setTextSize(10.5f);
            tv.setTextColor(getColor(R.color.grey_light));
            tv.setBackgroundResource(R.drawable.perm_tag_bg);
            int padH = dp(5);
            int padV = dp(1.5f);
            tv.setPadding(padH, padV, padH, padV);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(4);
            container.addView(tv, lp);
        }
    }

    /** 页尾数据承诺：逐行渲染（条数由 JSON 决定，故运行时建 TextView） */
    private void bindCommitments(CommitmentsVH h, List<String> lines) {
        h.box.removeAllViews();
        for (int i = 0; i < lines.size(); i++) {
            TextView tv = new TextView(this);
            tv.setText(lines.get(i));
            tv.setTextSize(13f);
            tv.setTextColor(getColor(R.color.grey_light));
            tv.setLineSpacing(dp(3), 1f);
            tv.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                lp.topMargin = dp(7);
            }
            h.box.addView(tv, lp);
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * 读取可缺省的文本字段：**JSON 里的 {@code null} 要当"没写"处理**。
     *
     * 为什么不能直接写 {@code o.optString(key, "")}：Android 的 org.json 在值存在但为
     * JSON null 时会把这个 null 原样返回，随后 {@code toString()} 得到字符串 **"null"**
     * ——默认值只在"键不存在"时生效。表现就是页面底部平白多出一块写着 `null` 的灰块
     * （踩过）。所以这里先判 IS_NULL，再回退默认值。
     */
    private static String text(JSONObject o, String key) {
        if (o == null || o.isNull(key)) {
            return "";
        }
        return o.optString(key, "");
    }

    // ==================== ViewHolder（一个行样式一个） ====================

    private static class IntroVH extends RecyclerView.ViewHolder {
        final TextView tv;

        IntroVH(View v) {
            super(v);
            tv = v.findViewById(R.id.perm_intro);
        }
    }

    private static class SectionVH extends RecyclerView.ViewHolder {
        final TextView title, sub;

        SectionVH(View v) {
            super(v);
            title = v.findViewById(R.id.perm_section_title);
            sub = v.findViewById(R.id.perm_section_sub);
        }
    }

    private static class PermissionVH extends RecyclerView.ViewHolder {
        final TextView name, cn, text;
        final LinearLayout tags;

        PermissionVH(View v) {
            super(v);
            name = v.findViewById(R.id.perm_name);
            cn = v.findViewById(R.id.perm_cn);
            text = v.findViewById(R.id.perm_text);
            tags = v.findViewById(R.id.perm_tags);
        }
    }

    private static class NoteVH extends RecyclerView.ViewHolder {
        final TextView tv;

        NoteVH(View v) {
            super(v);
            tv = v.findViewById(R.id.perm_note);
        }
    }

    private static class CommitmentsVH extends RecyclerView.ViewHolder {
        final LinearLayout box;

        CommitmentsVH(View v) {
            super(v);
            box = v.findViewById(R.id.perm_commitments);
        }
    }
}
