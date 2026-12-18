package com.emoji.reactor.ui;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.emoji.reactor.R;
import com.emoji.reactor.data.ConfigContentProvider;
import com.emoji.reactor.data.ConfigManager;
import com.emoji.reactor.data.HybridEmojiRepository;
import com.emoji.reactor.data.LibraryStore;
import com.emoji.reactor.model.EmojiGroup;
import com.emoji.reactor.model.EmojiItem;
import com.emoji.reactor.model.GroupEmojiItem;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.slider.Slider;
import com.google.android.material.textfield.TextInputEditText;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class EditGroupActivity extends AppCompatActivity {

    public static final String EXTRA_GROUP = "extra_emoji_group";
    public static final int MAX_EMOJI_LIMIT = 20;

    private EmojiGroup currentGroup;
    private boolean isNew = false;

    private TextInputEditText etName;
    private TextView tvDelayVal;
    private Slider sliderDelay;
    private TextView tvSelectedTitle;
    private RecyclerView rvSelected;
    private SelectedEmojiAdapter selectedAdapter;

    private ContentObserver dynamicFaceObserver;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.ThreadPoolExecutor SYNC_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    1, 1, 30L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(4),
                    r -> {
                        Thread t = new Thread(r, "EditGroup-FaceSync");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());

    private EmojiPickerAdapter currentPickerAdapter;
    private MaterialButton currentBtnTabSysface;
    private boolean isSysfaceTabActive = true;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_edit_group);

        Toolbar toolbar = findViewById(R.id.toolbar_edit);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        etName = findViewById(R.id.et_group_name);
        tvDelayVal = findViewById(R.id.tv_delay_val);
        sliderDelay = findViewById(R.id.slider_delay);
        tvSelectedTitle = findViewById(R.id.tv_selected_title);
        rvSelected = findViewById(R.id.recycler_selected_emojis);
        MaterialButton btnAdd = findViewById(R.id.btn_add_emoji);
        ExtendedFloatingActionButton fabSave = findViewById(R.id.fab_save_group);

        // 获取传递的方案对象
        currentGroup = (EmojiGroup) getIntent().getSerializableExtra(EXTRA_GROUP);
        if (currentGroup == null) {
            isNew = true;
            currentGroup = new EmojiGroup();
            currentGroup.setName("我的自定义方案");
            currentGroup.setDelayMs(100);
        }

        etName.setText(currentGroup.getName());
        int delay = currentGroup.getDelayMs();
        if (delay < 50) delay = 50;
        if (delay > 300) delay = 300;
        sliderDelay.setValue(delay);
        tvDelayVal.setText(delay + " ms");

        sliderDelay.addOnChangeListener((slider, value, fromUser) -> {
            int val = (int) value;
            tvDelayVal.setText(val + " ms");
        });

        // 已选表情列表适配器
        selectedAdapter = new SelectedEmojiAdapter();
        // 严格截断到 20 个
        List<GroupEmojiItem> initialList = new ArrayList<>(currentGroup.getItems());
        if (initialList.size() > MAX_EMOJI_LIMIT) {
            initialList = initialList.subList(0, MAX_EMOJI_LIMIT);
        }
        selectedAdapter.setData(initialList);
        selectedAdapter.setListener(position -> {
            selectedAdapter.removeAt(position);
            updateTitleCount();
        });

        rvSelected.setLayoutManager(new LinearLayoutManager(this));
        rvSelected.setAdapter(selectedAdapter);
        updateTitleCount();

        // 注册 ContentObserver 监听动态表情同步完成通知
        registerDynamicFacesObserver();

        // 弹出表情挑选框
        btnAdd.setOnClickListener(v -> {
            if (selectedAdapter.getItemCount() >= MAX_EMOJI_LIMIT) {
                Toast.makeText(EditGroupActivity.this, getString(R.string.emoji_limit_reached, MAX_EMOJI_LIMIT), Toast.LENGTH_SHORT).show();
                return;
            }
            showEmojiPickerDialog();
        });

        // 保存方案
        fabSave.setOnClickListener(v -> saveAndExit());
    }

    private void registerDynamicFacesObserver() {
        dynamicFaceObserver = new ContentObserver(uiHandler) {
            @Override
            public void onChange(boolean selfChange) {
                super.onChange(selfChange);
                runOnUiThread(() -> {
                    HybridEmojiRepository.invalidateCache();
                    HybridEmojiRepository.loadMergedSysfacesAsync(EditGroupActivity.this, sysfaces -> {
                        if (currentBtnTabSysface != null) {
                            currentBtnTabSysface.setText("QQ小黄脸 (" + sysfaces.size() + ")");
                        }
                        if (currentPickerAdapter != null && isSysfaceTabActive) {
                            currentPickerAdapter.switchList(sysfaces);
                        }
                    });
                });
            }
        };
        getContentResolver().registerContentObserver(ConfigContentProvider.URI_DYNAMIC_FACES, true, dynamicFaceObserver);
    }

    private void updateTitleCount() {
        int count = selectedAdapter.getItemCount();
        tvSelectedTitle.setText("已配置表情序列 (" + count + "/" + MAX_EMOJI_LIMIT + "，点击右侧删除)");
    }

    private void showEmojiPickerDialog() {
        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_emoji_picker, null);
        TextView tvTitle = dialogView.findViewById(R.id.tv_picker_title);
        RecyclerView rvPicker = dialogView.findViewById(R.id.recycler_picker);
        MaterialButton btnTabSysface = dialogView.findViewById(R.id.btn_tab_sysface);
        MaterialButton btnTabEmoji = dialogView.findViewById(R.id.btn_tab_emoji);
        MaterialButton btnSyncEmoji = dialogView.findViewById(R.id.btn_sync_emoji);

        currentBtnTabSysface = btnTabSysface;
        isSysfaceTabActive = true;

        rvPicker.setLayoutManager(new GridLayoutManager(this, 5));

        final List<GroupEmojiItem> currentWorkingList = new ArrayList<>(selectedAdapter.getData());
        tvTitle.setText("选择表情 (已选 " + currentWorkingList.size() + "/" + MAX_EMOJI_LIMIT + ")");

        // 每次打开弹窗强行失效旧缓存，确保刚从 QQ 抓到的表情即刻上屏
        HybridEmojiRepository.invalidateCache();
        List<EmojiItem> initialSysfaces = HybridEmojiRepository.getMergedSysfaces(this);
        btnTabSysface.setText("QQ小黄脸 (" + initialSysfaces.size() + ")");

        EmojiPickerAdapter pickerAdapter = new EmojiPickerAdapter(initialSysfaces, currentWorkingList, currentCount -> {
            tvTitle.setText("选择表情 (已选 " + currentCount + "/" + MAX_EMOJI_LIMIT + ")");
        });
        currentPickerAdapter = pickerAdapter;
        rvPicker.setAdapter(pickerAdapter);

        // 分类 1：切换到小黄脸 (全量融合)
        btnTabSysface.setOnClickListener(v -> {
            isSysfaceTabActive = true;
            HybridEmojiRepository.invalidateCache();
            List<EmojiItem> sysfaces = HybridEmojiRepository.getMergedSysfaces(EditGroupActivity.this);
            pickerAdapter.switchList(sysfaces);
            btnTabSysface.setText("QQ小黄脸 (" + sysfaces.size() + ")");
            btnTabSysface.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.primary));
            btnTabSysface.setTextColor(androidx.core.content.ContextCompat.getColor(this, android.R.color.white));
            btnTabEmoji.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, android.R.color.transparent));
            btnTabEmoji.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.primary));
        });

        // 分类 2：切换到原生 Emoji (全量)
        btnTabEmoji.setOnClickListener(v -> {
            isSysfaceTabActive = false;
            List<EmojiItem> emojis = HybridEmojiRepository.getAllEmojis(EditGroupActivity.this);
            pickerAdapter.switchList(emojis);
            btnTabEmoji.setText("全量 Emoji (" + emojis.size() + ")");
            btnTabEmoji.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.primary));
            btnTabEmoji.setTextColor(androidx.core.content.ContextCompat.getColor(this, android.R.color.white));
            btnTabSysface.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, android.R.color.transparent));
            btnTabSysface.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.primary));
        });

        // 标题栏：同步QQ最新表情
        if (btnSyncEmoji != null) {
            btnSyncEmoji.setOnClickListener(v -> triggerEmojiSync());
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(dialogView)
                .setPositiveButton("完成", (d, which) -> {
                    selectedAdapter.setData(currentWorkingList);
                    updateTitleCount();
                })
                .setNegativeButton("取消", null)
                .setOnDismissListener(d -> {
                    currentPickerAdapter = null;
                    currentBtnTabSysface = null;
                })
                .create();

        dialog.show();
    }

    private void triggerEmojiSync() {
        // [共享目录导入] 模块 App 进程死亡期间，QQ 经共享 media 目录落盘的表情在此异步导入，避免阻塞 UI 主线程。
        SYNC_EXECUTOR.execute(() -> {
            int[] counts = importFacesFromQqMedia();
            int importedFaces = counts[0];
            int renamedFaces = counts[1];
            uiHandler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (importedFaces > 0) {
                    Toast.makeText(this, "已从 QQ 共享目录导入 " + importedFaces + " 个新表情", Toast.LENGTH_SHORT).show();
                }
                if (renamedFaces > 0) {
                    Toast.makeText(this, "已为 " + renamedFaces + " 个表情补全官方名称", Toast.LENGTH_SHORT).show();
                }
                HybridEmojiRepository.invalidateCache();
                if (currentBtnTabSysface != null && currentPickerAdapter != null) {
                    isSysfaceTabActive = true;
                    HybridEmojiRepository.loadMergedSysfacesAsync(this, sysfaces -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (currentBtnTabSysface != null && sysfaces != null) {
                            currentBtnTabSysface.setText("QQ小黄脸 (" + sysfaces.size() + ")");
                        }
                        if (currentPickerAdapter != null && sysfaces != null) {
                            currentPickerAdapter.switchList(sysfaces);
                        }
                    });
                }
            });
        });

        // [同步通道修复] 合法跨进程通信模型：
        // 通道 1：基于已注册的原生 IBinder 的跨进程 RPC 调用 (0 广播，0 延迟，免疫后台冻结)
        // 通道 2：[缺陷修复] Binder 不可用时降级发定向广播 ACTION_TRIGGER_EMOJI_SYNC。
        //   原 implementation 的缺陷：Binder 句柄存在模块 App 进程静态字段，QQ 仅在自己启动时注册一次；
        //   模块 App 进程被系统回收后重新拉起 → 静态字段 null → 误判"QQ 尚未运行"（即使 QQ 一直在跑）。
        //   广播兜底后：QQ 进程内已注册的接收器收到信号 → 执行同步并自愈重注册 Binder，通道 1 随之恢复。
        IBinder binder = ConfigContentProvider.getLiveQqSyncBinder();
        if (binder == null || !binder.isBinderAlive()) {
            try {
                Bundle b = getContentResolver().call(ConfigContentProvider.CONTENT_URI, ConfigContentProvider.METHOD_GET_SYNC_BINDER, null, null);
                if (b != null) {
                    binder = b.getBinder(ConfigContentProvider.KEY_SYNC_BINDER);
                }
            } catch (Throwable ignored) {
                com.emoji.reactor.util.AppLogger.logOnce("EditGroupActivity", "get-sync-binder", ignored);
            }
        }

        if (binder != null && binder.isBinderAlive()) {
            try {
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    binder.transact(1, data, reply, 0);
                    reply.readException();
                    Toast.makeText(this, "已通过直接 Binder 通道向 QQ 宿主发送同步请求，正在检索与下载最新官方表情...", Toast.LENGTH_SHORT).show();
                    return;
                } finally {
                    data.recycle();
                    reply.recycle();
                }
            } catch (Throwable t) {
                com.emoji.reactor.util.AppLogger.d("EditGroupActivity", "Binder transact 失败: " + t.getMessage());
            }
        }

        // 通道 2 兜底：定向广播触发 QQ 进程内已注册的接收器 (MainHook.ACTION_TRIGGER_EMOJI_SYNC)
        try {
            Intent syncIntent = new Intent(com.emoji.reactor.data.ConfigManager.ACTION_TRIGGER_EMOJI_SYNC);
            syncIntent.setPackage("com.tencent.mobileqq");
            syncIntent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND);
            sendBroadcast(syncIntent);
            Toast.makeText(this, "已通过广播通道向 QQ 宿主发送同步请求（Binder 通道自愈中），正在检索最新官方表情...", Toast.LENGTH_SHORT).show();
            com.emoji.reactor.util.AppLogger.i("EditGroupActivity", "Binder 句柄不可用，已降级广播通道触发 QQ 进程表情同步");
        } catch (Throwable t) {
            com.emoji.reactor.util.AppLogger.e("EditGroupActivity", "广播通道触发同步失败", t);
            // 通道 3 最后兜底：冷态或宿主确实未运行，友好引导用户启动 QQ
            new AlertDialog.Builder(this)
                    .setTitle("提示")
                    .setMessage("手机 QQ 尚未运行或处于后台休眠状态，是否启动 QQ 以完成表情同步？")
                    .setPositiveButton("启动 QQ", (d, which) -> {
                        try {
                            Intent launchIntent = getPackageManager().getLaunchIntentForPackage("com.tencent.mobileqq");
                            if (launchIntent != null) {
                                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                startActivity(launchIntent);
                            }
                        } catch (Exception ignored) {
                            com.emoji.reactor.util.AppLogger.logOnce("EditGroupActivity", "launch-qq", ignored);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        }
    }

    /**
     * [共享目录导入器] 扫描 QQ media 共享目录 (Android/media/com.tencent.mobileqq/emoji_reactor/qq_faces/)：
     * 1. 图片复制到模块私有 live_faces/face_<id>.png（QQ 同步条目的取图路径，幂等：已存在跳过）
     * 2. 元数据经 LibraryStore.applyFromSharedMedia 入统一表情库（新增 + 存量占位名升级为真名）
     * 返回本次新导入的表情数量。
     */
    private int[] importFacesFromQqMedia() {
        int imported = 0;
        int[] renamedOut = new int[1];
        try {
            File qqFacesDir = com.emoji.reactor.util.StoragePaths.getQqMediaFacesDir();
            File metaFile = new File(qqFacesDir, "faces_meta.json");
            if (!metaFile.exists() || metaFile.length() <= 0) return new int[]{0, 0};
            byte[] buf = new byte[(int) metaFile.length()];
            try (java.io.FileInputStream fis = new java.io.FileInputStream(metaFile)) {
                int off = 0, r;
                while (off < buf.length && (r = fis.read(buf, off, buf.length - off)) > 0) {
                    off += r;
                }
            }
            String json = new String(buf, 0, buf.length, StandardCharsets.UTF_8);
            JSONArray arr = new JSONArray(json);
            File liveDir = new File(getFilesDir(), "live_faces");
            if (!liveDir.exists()) liveDir.mkdirs();
            // 图片先行幂等复制：live_faces 缺失的条目从共享目录补齐
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                String id = obj.optString("emojiId", "").trim();
                if (id.isEmpty()) continue;
                File src = new File(qqFacesDir, "face_" + id + ".dat");
                if (!src.exists() || src.length() <= 0) {
                    src = new File(qqFacesDir, "face_" + id + ".png");
                }
                if (!src.exists() || src.length() <= 0) continue;
                File dst = new File(liveDir, "face_" + id + ".png");
                if (!dst.exists() || dst.length() <= 0) {
                    java.nio.file.Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
            // 元数据入库（新增 + 占位名升级）
            imported = LibraryStore.applyFromSharedMedia(this, arr, renamedOut);
        } catch (Exception e) {
            com.emoji.reactor.util.AppLogger.d("EditGroupActivity", "importFacesFromQqMedia 安全跳过: " + e.getMessage());
        }
        return new int[]{imported, renamedOut[0]};
    }

    private void saveAndExit() {
        String name = etName.getText() != null ? etName.getText().toString().trim() : "";
        if (name.isEmpty()) {
            Toast.makeText(this, "请输入方案名称", Toast.LENGTH_SHORT).show();
            return;
        }

        List<GroupEmojiItem> emojis = selectedAdapter.getData();
        if (emojis.isEmpty()) {
            Toast.makeText(this, "请至少添加一个表情", Toast.LENGTH_SHORT).show();
            return;
        }

        if (emojis.size() > MAX_EMOJI_LIMIT) {
            emojis = emojis.subList(0, MAX_EMOJI_LIMIT);
        }

        currentGroup.setName(name);
        currentGroup.setDelayMs((int) sliderDelay.getValue());
        currentGroup.setItems(emojis);

        List<EmojiGroup> groups = ConfigManager.loadGroups(this);
        if (isNew) {
            groups.add(currentGroup);
        } else {
            for (int i = 0; i < groups.size(); i++) {
                if (groups.get(i).getId().equals(currentGroup.getId())) {
                    groups.set(i, currentGroup);
                    break;
                }
            }
        }

        ConfigManager.saveGroups(this, groups);
        Toast.makeText(this, "方案已保存", Toast.LENGTH_SHORT).show();
        setResult(RESULT_OK);
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (dynamicFaceObserver != null) {
            getContentResolver().unregisterContentObserver(dynamicFaceObserver);
            dynamicFaceObserver = null;
        }
    }
}
