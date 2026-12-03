package com.suileyan.xpmibackup.ui;

import android.app.Fragment;
import android.content.Context;
import android.content.Intent;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.suileyan.xpmibackup.R;
import com.suileyan.comm.LogHelp;

/**
 * 备份配置界面（原「设备配置」）
 * 管理备份路径、最大备份数、上传线程数（切片并发）、切片大小、备份项并发与日志开关。
 *
 * 设备名称 / 设备描述输入已移除：两者不参与备份链路的任何判定，
 * 其中 device_name 仅作为宿主 DFS 上报的设备名，保留配置键与默认值即可。
 */
public class DeviceConfigFragment extends Fragment {

    private static final String TAG = "XpMiBackup";

    /** 并发/切片配置的合法上限：与 ConfigHelp 的钳制保持一致，避免保存后被静默截断 */
    /** 片级并发上限：8 是经验值（再高对单文件吞吐几乎无收益，只放大限流/502 与临时分片占用） */
    private static final int MAX_CHUNK_THREADS = 8;
    private static final int MAX_ITEM_THREADS = 16;
    private static final int MAX_CHUNK_SIZE_MB = 1024;
    /** 通道上限里最小的那个（139 = 64MB）：仅用于保存时给用户一句提示，真正回落发生在上传时 */
    private static final int MIN_PROVIDER_CHUNK_CAP_MB = 64;

    private TextView tvReserveHint;
    private EditText etBackupPath, etMaxBackups, etChunkThreads, etChunkSizeMb, etItemThreads;
    private Switch swLogEnabled;

    /**
     * 创建备份配置界面视图
     * 绑定输入框控件，加载已有配置，注册即时保存监听（失焦/文本变化即落盘，无保存按钮）
     */
    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        var t0 = System.currentTimeMillis();
        var view = inflater.inflate(R.layout.fragment_device_config, container, false);
        // 底部预留：内容穿过悬浮底栏背后（clipToPadding=false），滚到底时最后一项滚出遮挡范围
        if (getActivity() instanceof com.suileyan.xpmibackup.MainActivity main) {
            com.suileyan.xpmibackup.MainActivity.applyBottomClearance(view, main.getBottomContentPadding());
        }
        etBackupPath = view.findViewById(R.id.et_backup_path);
        etMaxBackups = view.findViewById(R.id.et_backup_max);
        etChunkThreads = view.findViewById(R.id.et_chunk_threads);
        etChunkSizeMb = view.findViewById(R.id.et_chunk_size_mb);
        etItemThreads = view.findViewById(R.id.et_item_threads);
        tvReserveHint = view.findViewById(R.id.tv_upload_reserve_hint);
        swLogEnabled = view.findViewById(R.id.sw_log_enabled);

        // 加载配置
        loadConfig();
        updateReserveHint();
        com.suileyan.comm.LogHelp.i(TAG, "STARTUP DeviceConfigFragment onCreateView: " + (System.currentTimeMillis() - t0) + "ms");

        // 即时保存：任一字段失焦即校验并落盘（NEW-M-01 的校验保留，失败只提示不回滚输入）
        registerAutoSave(view);
        // 点击输入框以外的区域也失焦 → 同样触发保存（否则焦点赖在输入框里，改完不落盘）
        setupTapOutsideToSave(view);

        // 底部链接：Powered by 两位作者 + 脚本帮助（与 NAS 页一致，各自独立跳转）
        var tvFooterZgcwkj = (TextView) view.findViewById(R.id.tv_footer_zgcwkj);
        tvFooterZgcwkj.setPaintFlags(tvFooterZgcwkj.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        tvFooterZgcwkj.setOnClickListener(v -> openUrl(getString(R.string.author_url)));
        var tvFooterSuileyan = (TextView) view.findViewById(R.id.tv_footer_suileyan);
        tvFooterSuileyan.setPaintFlags(tvFooterSuileyan.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        tvFooterSuileyan.setOnClickListener(v -> openUrl(getString(R.string.suileyan_url)));
        var tvScriptHelp = (TextView) view.findViewById(R.id.tv_script_help);
        tvScriptHelp.setOnClickListener(v -> openScriptHelp());

        return view;
    }

    /**
     * 从配置文件读取所有配置项，填充到输入框
     */
    private void loadConfig() {
        var cfg = com.suileyan.comm.ConfigHelp.load();
        etBackupPath.setText(cfg.optString("backup_path", ""));
        etMaxBackups.setText(cfg.optString("backup_max", "5"));
        // 旧配置可能存着 32/64（历史上限 64）：显示时先按新上限收敛，否则用户一改任意字段就会
        // 因为这一格超界而整页保存失败（parseRange 会拦截）。
        etChunkThreads.setText(String.valueOf(Math.min(MAX_CHUNK_THREADS,
                com.suileyan.comm.ConfigHelp.uploadMaxConcurrentParts())));
        etChunkSizeMb.setText(cfg.optString("chunk_size_mb", "64"));
        // 备份项并发走 ConfigHelp.itemThreads()：兼顾旧键 serial_upload（逐项备份）/ upload_threads
        etItemThreads.setText(String.valueOf(com.suileyan.comm.ConfigHelp.itemThreads()));
        swLogEnabled.setChecked(!cfg.has("log_enabled") || "true".equalsIgnoreCase(cfg.optString("log_enabled", "true")));
    }

    /**
     * 注册即时保存：每个字段失焦即校验并落盘，无需保存按钮。
     *
     * 用 OnFocusChangeListener 而不是 TextWatcher：边打字边写会把中间态（如分片大小
     * 从 64 改成 8 的过程中出现的 6、""）写进配置，宿主进程可能正好读到半截值；
     * 失焦是"用户已确定这个字段"的信号，一次编辑只落盘一次。
     * 开关（Switch）改的是布尔值，没有中间态，直接监听勾选变化。
     *
     * 校验失败（NEW-M-01）只弹提示并保留用户输入，不静默回滚——否则用户看不到
     * 自己输错了什么，只会觉得"改了没生效"。
     */
    /**
     * 标题右侧「建议预留空间」：按当前切片大小与并发算出磁盘峰值，再加 2GB 余量。
     *
     * <p>峰值口径见 CloudFileHelp 的背压：在途分片 = 实际并发 + 2（排队额度），
     * 外加切片器正在写、尚未提交的那一片，所以是 (N + 3) × 切片大小。
     * 实际并发还要先被 1GB 预算折算：N = min(配置, 1GB / 切片)。
     */
    private void updateReserveHint() {
        if (tvReserveHint == null) return;
        var chunkMb = parseLongOr(etChunkSizeMb, 64L);
        var cfgThreads = (int) parseLongOr(etChunkThreads, 1L);
        var chunkBytes = Math.max(chunkMb, 1L) * 1024L * 1024L;
        var byBudget = Math.max(1L, (1024L * 1024L * 1024L) / chunkBytes);
        var effective = Math.min(Math.max(cfgThreads, 1L), byBudget);
        var peak = (effective + 3L) * chunkBytes;
        var suggest = peak + 2L * 1024L * 1024L * 1024L;
        tvReserveHint.setText(getString(R.string.upload_reserve_hint,
                com.suileyan.comm.TransferSpeed.human(suggest)));
    }

    private static long parseLongOr(EditText field, long fallback) {
        try {
            var text = field.getText() == null ? "" : field.getText().toString().trim();
            return text.isEmpty() ? fallback : Long.parseLong(text);
        } catch (Exception e) {
            return fallback;
        }
    }

    private void registerAutoSave(View view) {
        var fields = new EditText[]{
                view.findViewById(R.id.et_backup_path),
                view.findViewById(R.id.et_backup_max),
                view.findViewById(R.id.et_chunk_threads),
                view.findViewById(R.id.et_chunk_size_mb),
                view.findViewById(R.id.et_item_threads),
        };
        for (var f : fields) {
            f.setOnFocusChangeListener((v, hasFocus) -> {
                if (!hasFocus) {
                    saveConfig();
                }
            });
        }
        // 切片大小 / 并发改动时，标题右侧的「建议预留」跟着变（不等落盘）
        var reserveWatcher = new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {
            }

            @Override
            public void onTextChanged(CharSequence s, int a, int b, int c) {
                updateReserveHint();
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
            }
        };
        etChunkThreads.addTextChangedListener(reserveWatcher);
        etChunkSizeMb.addTextChangedListener(reserveWatcher);
        ((Switch) view.findViewById(R.id.sw_log_enabled)).setOnCheckedChangeListener((b, checked) -> saveConfig());
    }

    /**
     * 点击输入框以外的区域：收起软键盘 + 让输入框失焦（失焦即触发保存）。
     *
     * 根布局是 ScrollView，触摸事件不会自动让 EditText 失焦——用户改完分片大小，
     * 直接点页面空白处或往下滚动，焦点仍留在输入框里，配置不会落盘。
     *
     * 返回 false 表示不消费事件：滚动、点击底部链接等原有行为完全不受影响。
     * 命中判定统一换算到 EditText 父容器坐标系（事件坐标与被触摸视图/输入框父容器不同源）。
     * 用 ACTION_DOWN 而非 ACTION_UP：与"点击空白处"的直觉一致（按下即响应），
     * 且不会拖到手指抬起、滚动手势中途误触发。
     */
    private void setupTapOutsideToSave(View root) {
        root.setOnTouchListener((v, event) -> {
            if (event.getAction() != MotionEvent.ACTION_DOWN) {
                return false;
            }
            var focused = v.findFocus();
            if (!(focused instanceof EditText)) {
                return false;
            }
            // 事件坐标是相对被触摸视图的，getHitRect 也是相对其父容器——换算到同一坐标系再判定。
            var focusedPos = new int[2];
            focused.getLocationInWindow(focusedPos);
            var rootPos = new int[2];
            v.getLocationInWindow(rootPos);
            var wx = event.getX() + (rootPos[0] - focusedPos[0]);
            var wy = event.getY() + (rootPos[1] - focusedPos[1]);
            var hit = new Rect();
            focused.getHitRect(hit);
            // 命中当前输入框自身 → 用户还在编辑它，不动焦点
            if (hit.contains((int) wx, (int) wy)) {
                return false;
            }
            focused.clearFocus();
            hideSoftInput(focused);
            return false;
        });
    }

    /** 收起软键盘；activity 已 detached 时直接跳过 */
    private void hideSoftInput(View view) {
        try {
            var imm = (InputMethodManager) view.getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }
        } catch (Exception ignored) {
            // 键盘已收起 / 窗口已销毁：无需处理
        }
    }

    /**
     * 将输入框内容保存到配置文件
     * 校验（LOW-45）：备份路径非空、最大备份数为非负整数、三个并发/切片项在合法区间内
     *
     * @return 是否保存成功（校验失败或 IO 异常返回 false）
     */
    private boolean saveConfig() {
        try {
            var cfg = com.suileyan.comm.ConfigHelp.load();
            var path = etBackupPath.getText().toString().trim();
            if (path.isEmpty()) {
                Toast.makeText(getActivity(), R.string.toast_backup_path_required, Toast.LENGTH_SHORT).show();
                return false;
            }
            var maxBackups = parseRange(etMaxBackups, 0, Integer.MAX_VALUE, R.string.toast_backup_max_invalid);
            if (maxBackups < 0) return false;
            var chunkThreads = parseRange(etChunkThreads, 1, MAX_CHUNK_THREADS, R.string.toast_chunk_threads_invalid);
            if (chunkThreads < 0) return false;
            var chunkSizeMb = parseRange(etChunkSizeMb, 0, MAX_CHUNK_SIZE_MB, R.string.toast_chunk_size_invalid);
            if (chunkSizeMb < 0) return false;
            var itemThreads = parseRange(etItemThreads, 1, MAX_ITEM_THREADS, R.string.toast_item_threads_invalid);
            if (itemThreads < 0) return false;

            cfg.put("backup_path", path);
            cfg.put("backup_max", String.valueOf(maxBackups));
            // 分片上传并发上限：写新键（默认 1，串行，优先数据安全）。旧键 chunk_threads 保留只读兼容，
            // 由 ConfigHelp.uploadMaxConcurrentParts() 统一解析，不再由界面维护，避免新旧两套键并存。
            cfg.put("upload_max_concurrent_parts", String.valueOf(chunkThreads));
            cfg.remove("chunk_threads");
            cfg.put("chunk_size_mb", String.valueOf(chunkSizeMb));
            cfg.put("item_threads", String.valueOf(itemThreads));
            cfg.put("log_enabled", swLogEnabled.isChecked() ? "true" : "false");
            // 旧并发键已被 item_threads 取代：保存时一并清掉，避免新旧两套键长期并存
            cfg.remove("upload_threads");
            cfg.remove("serial_upload");
            // 设备ID 不再由界面维护：保留已有值，缺失时兜底（备份前置校验要求非空）
            if (cfg.optString("device_id", "").trim().isEmpty()) {
                cfg.put("device_id", "miback");
            }
            com.suileyan.comm.ConfigHelp.save(cfg);
            // 用户配了超过已知上限的值：告诉他会在上传时回落，而不是让他以为"配了没用"
            if (chunkSizeMb > MIN_PROVIDER_CHUNK_CAP_MB) {
                Toast.makeText(getActivity(),
                        getString(R.string.toast_chunk_size_will_clamp, MIN_PROVIDER_CHUNK_CAP_MB),
                        Toast.LENGTH_LONG).show();
            }
            return true;
        } catch (Exception e) {
            LogHelp.e(TAG, "save backup config failed: " + e.getMessage(), e);
            return false;
        }
    }

    /**
     * 解析并校验 [min, max] 区间内的整数；非法或越界时弹出对应提示并返回 -1
     */
    private int parseRange(EditText field, int min, int max, int errRes) {
        try {
            var v = Integer.parseInt(field.getText().toString().trim());
            if (v < min || v > max) throw new NumberFormatException("out of range");
            return v;
        } catch (NumberFormatException e) {
            Toast.makeText(getActivity(), errRes, Toast.LENGTH_SHORT).show();
            return -1;
        }
    }

    /** 打开 http(s) 链接，非 http(s) 拦截；无浏览器时静默失败（与 NAS 页一致） */
    private void openUrl(String url) {
        if (url == null) return;
        try {
            var uri = Uri.parse(url);
            var scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                LogHelp.w(TAG, "blocked non-http(s) url: " + url);
                return;
            }
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (Exception e) {
            LogHelp.e(TAG, "open url failed: " + url, e);
        }
    }

    /** 打开「如何自定义脚本」说明页（overlay 叠加，与 NAS 页一致） */
    private void openScriptHelp() {
        var help = new ScriptHelpFragment();
        var ft = getFragmentManager().beginTransaction();
        var overlay = getActivity() != null ? getActivity().findViewById(R.id.overlay_container) : null;
        if (overlay != null) {
            overlay.setTranslationX(0f);
            overlay.setVisibility(View.VISIBLE);
        }
        ft.setCustomAnimations(R.animator.slide_in_right, R.animator.no_anim,
                R.animator.no_anim, R.animator.no_anim);
        ft.add(R.id.overlay_container, help);
        ft.addToBackStack("script-help");
        ft.commit();
    }
}
