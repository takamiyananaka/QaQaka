package com.emoji.reactor.ui;

import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;

import com.emoji.reactor.R;
import com.emoji.reactor.data.ConfigManager;
import com.emoji.reactor.data.HybridEmojiRepository;
import com.emoji.reactor.model.EmojiItem;
import com.emoji.reactor.util.AppLogger;
import com.emoji.reactor.util.BitmapCacheManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "发表情"面板白名单配置页 (FacePanelConfigActivity)
 * 用户从官方表情库中挑选常用表情加入面板白名单,
 * QQ 群聊长按菜单 → 发表情 → 浮窗仅展示白名单表情。
 *
 * 保存即时生效: ConfigManager.setFacePanelIds 自动执行
 * SP → DE Storage → 四重穿透文件 → 热刷新广播 全链路同步。
 */
public class FacePanelConfigActivity extends AppCompatActivity {

    private static final int MAX_PANEL_SIZE = 30;

    private final List<Integer> selectedIds = new ArrayList<>();
    private final Map<Integer, String> faceNameMap = new ConcurrentHashMap<>();
    private final Map<Integer, String> facePathMap = new ConcurrentHashMap<>();

    private FaceGridAdapter selectedAdapter;
    private GridView gvSelected;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_face_panel);

        Toolbar toolbar = findViewById(R.id.toolbar_face_panel);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        gvSelected = findViewById(R.id.gv_face_selected);
        selectedAdapter = new FaceGridAdapter(true);
        gvSelected.setAdapter(selectedAdapter);
        gvSelected.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= selectedIds.size()) return;
            int removedId = selectedIds.remove(position);
            persistAndRefresh();
            Toast.makeText(this, "已移除: " + resolveName(removedId), Toast.LENGTH_SHORT).show();
        });

        com.google.android.material.button.MaterialButton btnAdd = findViewById(R.id.btn_add_from_library);
        if (btnAdd != null) {
            btnAdd.setOnClickListener(v -> showLibraryPickerDialog());
        }

        // 初始化: 面板白名单 + 表情库名称/路径映射
        selectedIds.addAll(ConfigManager.loadFacePanelIds(this));
        selectedAdapter.notifyDataSetChanged();
        loadEmojiLibrary();
    }

    private void loadEmojiLibrary() {
        HybridEmojiRepository.loadMergedSysfacesAsync(getApplicationContext(), list -> {
            if (list == null) return;
            runOnUiThread(() -> {
                for (EmojiItem item : list) {
                    if (item == null) continue;
                    int id = item.getId();
                    if (id < 0) continue;
                    String name = item.getName();
                    if (name != null && !name.trim().isEmpty()) {
                        faceNameMap.put(id, name.trim());
                    }
                    String path = item.getImagePath();
                    if (path != null && !path.trim().isEmpty()) {
                        facePathMap.put(id, path.trim());
                    }
                }
                selectedAdapter.notifyDataSetChanged();
            });
        });
    }

    private String resolveName(int faceId) {
        String n = faceNameMap.get(faceId);
        if (n != null && !n.isEmpty()) return n;
        try {
            String classic = com.emoji.reactor.model.DefaultPresets.CLASSIC_FACE_NAME_MAP.get(faceId);
            if (classic != null && !classic.trim().isEmpty()) return classic;
        } catch (Exception e) {
            AppLogger.logOnce("FacePanelConfig", "resolveName", e);
        }
        return "表情" + faceId;
    }

    private void persistAndRefresh() {
        ConfigManager.setFacePanelIds(this, selectedIds);
        selectedAdapter.notifyDataSetChanged();
    }

    // ==================== 表情库选择对话框 ====================

    private void showLibraryPickerDialog() {
        try {
            List<EmojiItem> library = HybridEmojiRepository.getMergedSysfaces(getApplicationContext());
            if (library == null || library.isEmpty()) {
                Toast.makeText(this, R.string.face_panel_library_empty, Toast.LENGTH_SHORT).show();
                return;
            }
            // 展示完整官方表情库 (340+ 个官方 ID + QQ 同步入库条目), 不做已验证集合过滤。
            // 说明: faces_meta.json 只是 Dumper 同步的"下架经典表情"子集(约 37 个),
            // 并非 QQ 表情全集; 官方 ID 名称表见 DefaultPresets.CLASSIC_FACE_NAME_MAP。
            List<EmojiItem> items = new ArrayList<>();
            for (EmojiItem item : library) {
                if (item != null && item.getId() >= 0) items.add(item);
            }
            if (items.isEmpty()) {
                Toast.makeText(this, R.string.face_panel_library_empty, Toast.LENGTH_SHORT).show();
                return;
            }

            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.VERTICAL);
            int pad = dp(12);
            root.setPadding(pad, pad, pad, pad);

            TextView tip = new TextView(this);
            tip.setText(R.string.face_panel_pick_hint);
            tip.setTextSize(13);
            tip.setTextColor(Color.GRAY);
            root.addView(tip, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            GridView grid = new GridView(this);
            grid.setNumColumns(5);
            grid.setHorizontalSpacing(dp(4));
            grid.setVerticalSpacing(dp(8));
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(300));
            gridLp.topMargin = dp(8);
            root.addView(grid, gridLp);

            LibraryGridAdapter libAdapter = new LibraryGridAdapter(items);
            grid.setAdapter(libAdapter);
            grid.setOnItemClickListener((parent, view, position, id) -> {
                if (position < 0 || position >= items.size()) return;
                int faceId = items.get(position).getId();
                if (selectedIds.contains(faceId)) {
                    Toast.makeText(this, "已在面板中: " + resolveName(faceId), Toast.LENGTH_SHORT).show();
                    return;
                }
                if (selectedIds.size() >= MAX_PANEL_SIZE) {
                    Toast.makeText(this, getString(R.string.face_panel_max_reached, MAX_PANEL_SIZE), Toast.LENGTH_SHORT).show();
                    return;
                }
                selectedIds.add(faceId);
                persistAndRefresh();
                libAdapter.notifyDataSetChanged();
            });

            new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.face_panel_pick_title)
                    .setView(root)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        } catch (Throwable t) {
            AppLogger.e("FacePanelConfig", "showLibraryPickerDialog 异常", t);
        }
    }

    // ==================== 已选网格适配器 ====================

    private final class FaceGridAdapter extends android.widget.BaseAdapter {
        private final boolean removable;

        FaceGridAdapter(boolean removable) {
            this.removable = removable;
        }

        @Override
        public int getCount() {
            return selectedIds.size();
        }

        @Override
        public Object getItem(int position) {
            return position < selectedIds.size() ? selectedIds.get(position) : null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView iv;
            TextView tv;
            if (convertView instanceof LinearLayout) {
                cell = (LinearLayout) convertView;
                iv = (ImageView) cell.getChildAt(0);
                tv = (TextView) cell.getChildAt(1);
            } else {
                cell = new LinearLayout(FacePanelConfigActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER);
                int p = dp(2);
                cell.setPadding(p, p, p, p);

                iv = new ImageView(FacePanelConfigActivity.this);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(40), dp(40));
                cell.addView(iv, ivLp);

                tv = new TextView(FacePanelConfigActivity.this);
                tv.setTextSize(9);
                tv.setGravity(Gravity.CENTER);
                tv.setSingleLine(true);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tvLp.topMargin = dp(2);
                cell.addView(tv, tvLp);
            }

            int faceId = selectedIds.get(position);
            tv.setText(resolveName(faceId));
            if (removable) {
                tv.setTextColor(Color.GRAY);
            }
            applyFaceImage(iv, faceId);
            return cell;
        }
    }

    // ==================== 表情库网格适配器 ====================

    private final class LibraryGridAdapter extends android.widget.BaseAdapter {
        private final List<EmojiItem> items;

        LibraryGridAdapter(List<EmojiItem> items) {
            this.items = items;
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return position < items.size() ? items.get(position) : null;
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView iv;
            TextView tv;
            if (convertView instanceof LinearLayout) {
                cell = (LinearLayout) convertView;
                iv = (ImageView) cell.getChildAt(0);
                tv = (TextView) cell.getChildAt(1);
            } else {
                cell = new LinearLayout(FacePanelConfigActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER);
                int p = dp(2);
                cell.setPadding(p, p, p, p);

                iv = new ImageView(FacePanelConfigActivity.this);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(40), dp(40));
                cell.addView(iv, ivLp);

                tv = new TextView(FacePanelConfigActivity.this);
                tv.setTextSize(9);
                tv.setGravity(Gravity.CENTER);
                tv.setSingleLine(true);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                tvLp.topMargin = dp(2);
                cell.addView(tv, tvLp);
            }

            EmojiItem item = items.get(position);
            int faceId = item.getId();
            tv.setText(resolveName(faceId));
            tv.setTextColor(selectedIds.contains(faceId) ? 0xFF4CAF50 : Color.GRAY);
            applyFaceImage(iv, faceId);
            return cell;
        }
    }

    // ==================== 表情图片加载 (模块进程内) ====================

    /**
     * 模块进程内表情图片加载:
     * 1. EmojiItem.imagePath (模块私有 live_faces/face_<id>.png)
     * 2. 模块 APK drawable face_<id> (官方底库条目)
     * 3. 失败时显示名称文字 (ImageView 置空, 名称兜底展示)
     */
    private void applyFaceImage(ImageView iv, int faceId) {
        iv.setImageDrawable(null);
        iv.setTag(faceId);

        Drawable d = loadFaceDrawableInModule(faceId);
        if (d != null) {
            iv.setImageDrawable(d);
        }
        // 失败时名称文字兜底 (tv 已由 getView 设置), 发送能力不受图片显示影响
    }

    private Drawable loadFaceDrawableInModule(int faceId) {
        try {
            // 通道 1: 模块私有落盘图片 (QQ 同步入库条目)
            String path = facePathMap.get(faceId);
            if (path != null && !path.isEmpty()) {
                java.io.File f = new java.io.File(path);
                if (f.exists() && f.length() > 0) {
                    android.graphics.Bitmap bm = BitmapCacheManager.loadBitmap(path, 96, 96);
                    if (bm != null) {
                        return new android.graphics.drawable.BitmapDrawable(getResources(), bm);
                    }
                }
            }
            // 通道 2: 模块 APK 官方底库 drawable (face_<id>)
            try {
                int resId = getResources().getIdentifier("face_" + faceId, "drawable", getPackageName());
                if (resId > 0) {
                    return getResources().getDrawable(resId);
                }
            } catch (Exception e) {
                AppLogger.logOnce("FacePanelConfig", "loadFaceDrawable", e);
            }
        } catch (Throwable t) {
            AppLogger.d("FacePanelConfig", "loadFaceDrawableInModule 安全跳过: " + t.getMessage());
        }
        return null;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
