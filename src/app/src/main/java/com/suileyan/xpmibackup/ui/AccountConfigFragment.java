package com.suileyan.xpmibackup.ui;

import java.util.List;
import android.app.Fragment;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.suileyan.cloud.CloudAccount;
import com.suileyan.cloud.CloudAccountStore;
import com.suileyan.cloud.CredentialChecker;
import com.suileyan.cloud.ProviderRegistry;
import com.suileyan.comm.Async;
import com.suileyan.xpmibackup.R;

/**
 * 云盘账号页面
 * 列出已登录的云盘账号，支持添加（139 账密登录）与删除
 */
public class AccountConfigFragment extends Fragment {

    private LinearLayout accountList;
    private TextView tvEmpty;

    /**
     * 初始化界面：绑定添加按钮，刷新云盘账号列表
     */
    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
        var t0 = System.currentTimeMillis();
        var view = inflater.inflate(R.layout.fragment_account_config, container, false);
        // 底部预留：内容穿过悬浮底栏背后（clipToPadding=false），滚到底时最后一项滚出遮挡范围
        if (getActivity() instanceof com.suileyan.xpmibackup.MainActivity main) {
            com.suileyan.xpmibackup.MainActivity.applyBottomClearance(view, main.getBottomContentPadding());
        }

        accountList = view.findViewById(R.id.cloud_account_list);
        tvEmpty = view.findViewById(R.id.tv_cloud_empty);
        view.findViewById(R.id.btn_add_cloud_account).setOnClickListener(v -> openLogin());

        refreshList();
        com.suileyan.comm.LogHelp.i("XpMiBackup", "STARTUP AccountConfigFragment onCreateView: " + (System.currentTimeMillis() - t0) + "ms");
        return view;
    }

    /**
     * 重新可见时刷新列表：登录页/选择页保存账号后返回，新账号立即可见
     */
    @Override
    public void onResume() {
        super.onResume();
        refreshList();
    }

    /**
     * 重新渲染云盘账号列表；无账号时显示空提示
     * 公开供 WebViewLoginFragment 保存成功后直接调用（不依赖 onResume 时序）
     */
    public void refreshList() {
        // 视图可能尚未创建（如后台回调触发），防空指针（MED-38）
        if (accountList == null || tvEmpty == null) {
            return;
        }
        // 账号列表涉及凭据解密（PBKDF2 600000 迭代，首次约 2 秒），后台加载避免主线程阻塞（启动黑屏）
        com.suileyan.comm.Async.run("account-render", () -> {
            var accounts = CloudAccountStore.list();
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                if (!isAdded()) return;
                accountList.removeAllViews();
                if (accounts.isEmpty()) {
                    tvEmpty.setVisibility(View.VISIBLE);
                    return;
                }
                tvEmpty.setVisibility(View.GONE);
                for (var account : accounts) {
                    // 115 / 123 不对外提供：账号列表隐藏（同 115 策略）。
                    // 123 的接口实现仍在 ProviderRegistry 里（存量账号可被识别），只是产品上不再露出
                    if (com.suileyan.cloud.CloudAccount.PROVIDER_115.equals(account.provider)) continue;
                    if (com.suileyan.cloud.CloudAccount.PROVIDER_123.equals(account.provider)) continue;
                    // 老账号 uid 回填放在刷新时机执行（展示函数不再写盘，HIGH-04）
                    com.suileyan.cloud.AccountDisplay.healAccountUidIfNeeded(account);
                    accountList.addView(createAccountRow(account));
                }
            });
        });
    }

    /**
     * 构造单条云盘账号卡片行：类型图标 + 名称 + 删除按钮
     * 尺寸/间距按 8pt 栅格与圆角阶梯取值（见 res/values/dimens.xml）
     */
    private View createAccountRow(CloudAccount account) {
        // 外层容器：卡片背景 + 间距；内部 = 头部行（可点）+ 备份历史面板（可展开）
        var container = new LinearLayout(getActivity());
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackgroundResource(R.drawable.bg_card);
        var containerLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        containerLp.bottomMargin = dp(12);
        container.setLayoutParams(containerLp);

        var row = new LinearLayout(getActivity());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(14), dp(12), dp(14));

        var icon = new ImageView(getActivity());
        icon.setImageResource(R.drawable.ic_tab_cloud);
        icon.setColorFilter(getResources().getColor(R.color.icon_on_tile));
        icon.setBackgroundResource(R.drawable.bg_account_icon);
        icon.setPadding(dp(10), dp(10), dp(10), dp(10));
        var iconLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        iconLp.setMarginEnd(dp(12));
        icon.setLayoutParams(iconLp);
        row.addView(icon);

        var info = new LinearLayout(getActivity());
        info.setOrientation(LinearLayout.VERTICAL);
        info.setGravity(Gravity.CENTER_VERTICAL);
        info.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        var nameText = new TextView(getActivity());
        nameText.setTextSize(15f);
        nameText.setTypeface(nameText.getTypeface(), android.graphics.Typeface.BOLD);
        nameText.setTextColor(getResources().getColor(R.color.text_primary));
        nameText.setText(com.suileyan.cloud.AccountDisplay.providerLabel(account.provider));
        info.addView(nameText);

        var subText = new TextView(getActivity());
        subText.setTextSize(12f);
        subText.setTextColor(getResources().getColor(R.color.text_secondary));
        // 副标题显示脱敏账号（区分同网盘不同账户）；无账号信息时提示
        var accountInfo = com.suileyan.cloud.AccountDisplay.accountInfo(account);
        if (accountInfo.isEmpty()) {
            subText.setText(R.string.account_no_info);
        } else {
            subText.setText(accountInfo);
        }
        subText.setPadding(0, dp(2), 0, 0);
        info.addView(subText);

        // 状态行：左侧「凭证有效 / 失效…」，右侧容量，两个 TextView 独立更新。
        // 拆开的原因：凭证检查与容量查询是两条异步链、完成顺序不固定，
        // 共用一个 TextView 时后到的会覆盖先到的（表现为"容量一闪就没"或"永远没有"）。
        var statusRow = new LinearLayout(getActivity());
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.setPadding(0, dp(2), 0, 0);

        var statusText = new TextView(getActivity());
        statusText.setTextSize(12f);
        statusText.setTextColor(getResources().getColor(R.color.text_secondary));
        statusRow.addView(statusText);

        var quotaText = new TextView(getActivity());
        quotaText.setTextSize(12f);
        quotaText.setTextColor(getResources().getColor(R.color.text_secondary));
        var quotaLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        quotaLp.setMarginStart(dp(8));
        quotaText.setLayoutParams(quotaLp);
        quotaText.setVisibility(View.GONE);
        statusRow.addView(quotaText);

        info.addView(statusRow);
        // 登记"当前行"的容量视图：异步回调只改这一份，避免改到已废弃的旧视图
        QUOTA_VIEWS.put(account.id, quotaText);

        row.addView(info);

        // 右侧按钮区：失效/弱凭据时显示"重新登录"，其后为删除按钮
        var btnArea = new LinearLayout(getActivity());
        btnArea.setOrientation(LinearLayout.HORIZONTAL);
        btnArea.setGravity(Gravity.CENTER_VERTICAL);
        btnArea.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        var btnRelogin = new Button(getActivity());
        btnRelogin.setText(R.string.relogin_account);
        btnRelogin.setTextSize(12f);
        btnRelogin.setAllCaps(false);
        btnRelogin.setTextColor(getResources().getColor(R.color.md3_on_primary));
        btnRelogin.setBackgroundResource(R.drawable.bg_button_primary);
        btnRelogin.setPadding(dp(14), 0, dp(14), 0);
        btnRelogin.setMinWidth(0);
        btnRelogin.setMinimumWidth(0);
        var reloginLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
        reloginLp.setMarginEnd(dp(8));
        btnRelogin.setLayoutParams(reloginLp);
        // 初始隐藏：仅在凭证失效/建议重新登录时显示
        btnRelogin.setVisibility(View.GONE);
        btnRelogin.setOnClickListener(v -> openLoginFor(account.provider));
        btnArea.addView(btnRelogin);

        var btnDelete = new Button(getActivity());
        btnDelete.setText(R.string.delete_account);
        btnDelete.setTextSize(12f);
        btnDelete.setAllCaps(false);
        btnDelete.setTextColor(getResources().getColor(R.color.md3_on_error));
        btnDelete.setBackgroundResource(R.drawable.bg_button_danger);
        btnDelete.setPadding(dp(14), 0, dp(14), 0);
        btnDelete.setMinWidth(0);
        btnDelete.setMinimumWidth(0);
        btnDelete.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
        btnDelete.setOnClickListener(v -> deleteAccount(account));
        btnArea.addView(btnDelete);

        row.addView(btnArea);

        // 异步校验凭证状态（不阻塞列表渲染；行被移除后忽略结果）
        startCredentialCheck(account, statusText, btnRelogin);

        container.addView(row);

        // 备份历史面板：点头部展开/收起（首次展开才去拉远端目录，避免进页面就打 N 个请求）
        var panel = new LinearLayout(getActivity());
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setVisibility(View.GONE);
        var panelLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.setMargins(dp(16), 0, dp(16), dp(12));
        panel.setLayoutParams(panelLp);
        container.addView(panel);
        row.setOnClickListener(v -> toggleBackupHistory(account, panel));

        return container;
    }

    /** 展开/收起该账号的云端备份历史 */
    private void toggleBackupHistory(CloudAccount account, LinearLayout panel) {
        if (panel.getVisibility() == View.VISIBLE) {
            animateCollapse(panel, panel::removeAllViews);
            return;
        }
        // 先展开、先给反馈，数据回来再填进去：
        // 原来要等 listEntries() 返回才展开，点下去到看见内容之间会有明显空档
        renderLoading(panel);
        animateExpand(panel);
        loadBackupHistory(account, panel);
    }

    /** 展开瞬间的占位：转圈 + 文案（数据回来会被替换掉） */
    private void renderLoading(LinearLayout panel) {
        panel.removeAllViews();
        var loading = new LinearLayout(getActivity());
        loading.setOrientation(LinearLayout.HORIZONTAL);
        loading.setGravity(Gravity.CENTER_VERTICAL);
        loading.setPadding(0, dp(10), 0, dp(10));

        var spinner = new android.widget.ProgressBar(getActivity(), null,
                android.R.attr.progressBarStyleSmall);
        var spinnerLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        spinnerLp.setMarginEnd(dp(8));
        spinner.setLayoutParams(spinnerLp);
        loading.addView(spinner);

        var text = new TextView(getActivity());
        text.setTextSize(12f);
        text.setTextColor(getResources().getColor(R.color.text_secondary));
        text.setText(R.string.backup_history_loading_hint);
        loading.addView(text);

        panel.addView(loading);
    }

    private static final int ANIM_MS = 180;
    private static final int ANIM_MS_FAST = 140;

    /** 高度从 0 展开 + 淡入：直接 setVisibility 会「啪」地出现，高度动画看起来才是拉开的 */
    private void animateExpand(View view) {
        var parent = (View) view.getParent();
        var width = parent == null ? ViewGroup.LayoutParams.MATCH_PARENT : parent.getWidth();
        view.measure(View.MeasureSpec.makeMeasureSpec(Math.max(width, 0), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        var target = Math.max(view.getMeasuredHeight(), 0);
        var lp = view.getLayoutParams();
        lp.height = 0;
        view.setVisibility(View.VISIBLE);
        view.setAlpha(0f);
        var anim = android.animation.ValueAnimator.ofInt(0, target);
        anim.setDuration(ANIM_MS);
        anim.setInterpolator(new android.view.animation.DecelerateInterpolator());
        anim.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            view.requestLayout();
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                // 收尾回到 wrap_content，后续内容变化（删除一行）才能自然重排
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                view.requestLayout();
            }
        });
        anim.start();
        view.animate().alpha(1f).setDuration(ANIM_MS).start();
    }

    /** 高度收到 0 后隐藏，再执行收尾（如清空子视图） */
    private void animateCollapse(View view, Runnable after) {
        var lp = view.getLayoutParams();
        var anim = android.animation.ValueAnimator.ofInt(view.getHeight(), 0);
        anim.setDuration(ANIM_MS);
        anim.setInterpolator(new android.view.animation.AccelerateInterpolator());
        anim.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            view.requestLayout();
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                view.setVisibility(View.GONE);
                if (after != null) after.run();
            }
        });
        anim.start();
        view.animate().alpha(0f).setDuration(ANIM_MS).start();
    }

    /** 列表刷新：淡入 + 轻微上浮，替换内容时不至于"闪一下全变" */
    private void fadeInContent(View view) {
        view.setAlpha(0f);
        view.setTranslationY(dp(6));
        view.animate().alpha(1f).translationY(0f).setDuration(ANIM_MS)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    /** 让指定备份行滑出并淡出，结束后回调（用于删除后刷新） */
    private void animateRemoval(LinearLayout panel, String entryName, Runnable after) {
        View target = null;
        for (int i = 0; i < panel.getChildCount(); i++) {
            var child = panel.getChildAt(i);
            if (entryName.equals(child.getTag())) {
                target = child;
                break;
            }
        }
        if (target == null) {
            after.run();
            return;
        }
        final var row = target;
        var lp = row.getLayoutParams();
        var startHeight = row.getHeight();
        var anim = android.animation.ValueAnimator.ofInt(startHeight, 0);
        anim.setDuration(ANIM_MS_FAST);
        anim.addUpdateListener(a -> {
            lp.height = (int) a.getAnimatedValue();
            row.requestLayout();
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator a) {
                after.run();
            }
        });
        anim.start();
        row.animate().alpha(0f).translationX(dp(24)).setDuration(ANIM_MS_FAST).start();
    }

    /** 拉取并渲染备份目录列表（MIUI/backup/<时间戳>） */
    private void loadBackupHistory(CloudAccount account, LinearLayout panel) {
        Async.run("hist-" + account.id, () -> {
            List<com.suileyan.cloud.RemoteEntry> entries;
            String error = null;
            try {
                var provider = com.suileyan.cloud.ProviderRegistry.forAccount(account);
                entries = provider == null ? null : provider.listEntries(backupRoot());
            } catch (Exception e) {
                entries = null;
                error = e.getMessage();
            }
            final var list = entries;
            final var err = error;
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                if (panel.getParent() == null) return;
                renderBackupHistory(account, panel, list, err);
                if (panel.getVisibility() == View.VISIBLE) {
                    // 展开动画已经在点击时走过，这里只做内容替换的淡入
                    fadeInContent(panel);
                } else {
                    // 刷新过程中用户收起了面板：内容照常填好，下次展开直接看到
                    animateExpand(panel);
                }
            });
        });
    }

    private void renderBackupHistory(CloudAccount account, LinearLayout panel,
                                     List<com.suileyan.cloud.RemoteEntry> entries, String error) {
        panel.removeAllViews();
        var tip = new TextView(getActivity());
        tip.setTextSize(12f);
        if (error != null) {
            tip.setTextColor(getResources().getColor(R.color.md3_error));
            tip.setText(getString(R.string.backup_history_failed, error));
            panel.addView(tip);
            return;
        }
        // 只保留备份目录：宿主建的目录名是 yyyyMMdd_HHmmss
        var dirs = new java.util.ArrayList<com.suileyan.cloud.RemoteEntry>();
        if (entries != null) {
            for (var e : entries) {
                if (e.directory && e.name != null && e.name.length() == 15 && e.name.charAt(8) == '_') {
                    dirs.add(e);
                }
            }
        }
        if (dirs.isEmpty()) {
            tip.setTextColor(getResources().getColor(R.color.text_secondary));
            tip.setText(R.string.backup_history_empty);
            panel.addView(tip);
            return;
        }
        dirs.sort((a, b) -> b.name.compareTo(a.name));
        for (var e : dirs) {
            panel.addView(createBackupItem(account, panel, e));
        }
    }

    /** 单条备份：时间 + 删除 */
    private View createBackupItem(CloudAccount account, LinearLayout panel,
                                  com.suileyan.cloud.RemoteEntry entry) {
        var line = new LinearLayout(getActivity());
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(0, dp(8), 0, dp(8));
        line.setTag(entry.name);

        var name = new TextView(getActivity());
        name.setTextSize(13f);
        name.setTextColor(getResources().getColor(R.color.text_primary));
        name.setText(formatStamp(entry.name));
        name.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        line.addView(name);

        var del = new Button(getActivity());
        del.setText(R.string.delete_backup);
        del.setTextSize(12f);
        del.setAllCaps(false);
        del.setTextColor(getResources().getColor(R.color.md3_on_error));
        del.setBackgroundResource(R.drawable.bg_button_danger);
        del.setPadding(dp(12), 0, dp(12), 0);
        del.setMinWidth(0);
        del.setMinimumWidth(0);
        del.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)));
        del.setOnClickListener(v -> confirmDeleteBackup(account, panel, entry));
        line.addView(del);
        return line;
    }

    /** 20261203_023621 → 2026-12-03 02:36 */
    private static String formatStamp(String name) {
        try {
            return name.substring(0, 4) + "-" + name.substring(4, 6) + "-" + name.substring(6, 8)
                    + " " + name.substring(9, 11) + ":" + name.substring(11, 13);
        } catch (Exception e) {
            return name;
        }
    }

    private String backupRoot() {
        var root = com.suileyan.comm.ConfigHelp.getString("backup_path", "MIUI/backup");
        return root == null || root.isEmpty() ? "MIUI/backup" : root;
    }

    /** 删除前二次确认：删的是云端整份备份，不可撤销 */
    private void confirmDeleteBackup(CloudAccount account, LinearLayout panel,
                                     com.suileyan.cloud.RemoteEntry entry) {
        if (getActivity() == null) return;
        new android.app.AlertDialog.Builder(getActivity())
                .setTitle(R.string.delete_backup_title)
                .setMessage(getString(R.string.delete_backup_message, formatStamp(entry.name)))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.delete_backup, (d, w) -> deleteBackup(account, panel, entry))
                .show();
    }

    private void deleteBackup(CloudAccount account, LinearLayout panel,
                              com.suileyan.cloud.RemoteEntry entry) {
        Async.run("del-" + account.id + "-" + entry.name, () -> {
            String error = null;
            try {
                var provider = com.suileyan.cloud.ProviderRegistry.forAccount(account);
                if (provider == null) {
                    error = "provider null";
                } else {
                    provider.deleteDir(backupRoot() + "/" + entry.name);
                }
            } catch (Exception e) {
                error = e.getMessage();
            }
            final var err = error;
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                if (panel.getParent() == null) return;
                if (err != null) {
                    Toast.makeText(getActivity(), getString(R.string.backup_delete_failed, err),
                            Toast.LENGTH_LONG).show();
                    return;
                }
                Toast.makeText(getActivity(), R.string.backup_delete_ok, Toast.LENGTH_SHORT).show();
                // 先让被删的那一行滑出消失，再整体刷新，比瞬间重建整块列表自然
                animateRemoval(panel, entry.name, () -> loadBackupHistory(account, panel));
            });
        });
    }

    /**
     * 异步检查账号凭证状态并更新状态行
     * 检查在共享守护线程池执行（Async），结果回主线程更新文本/颜色与"重新登录"按钮
     */
    private void startCredentialCheck(CloudAccount account, TextView statusText, Button btnRelogin) {
        statusText.setText(R.string.cred_checking);
        statusText.setTextColor(getResources().getColor(R.color.text_secondary));
        Async.run("cred-check-" + account.id, () -> {
            var status = CredentialChecker.check(account);
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                // 行可能已被移除/重建（Fragment 重绘），通过 tag 兜底防止更新到孤儿 view
                if (statusText.getParent() == null) return;
                applyCredentialStatus(account, status, statusText, btnRelogin);
                // 凭据有效才去查容量：失效时查必然失败，还会白打一次接口
                if (status == CredentialChecker.Status.VALID) {
                    startQuotaFetch(account);
                }
            });
        });
    }

    /**
     * 异步拉取容量，追加到「凭证有效」后面（形如「凭证有效 · 9.5/10.0 GB」）。
     *
     * <p>为什么单独一次请求、而不是塞进 CredentialChecker：容量查询在各家的成本不同
     * （有的要走 OSS/网关），凭证有效性只需一次轻量调用，混在一起会让账号页变慢。
     *
     * <p>Provider 没实现（quota() 返回 null）就什么都不显示——不显示假数据。
     */
    /** 容量结果缓存：accountId → 结果（含"查不到"），账号行重建时直接回填，不重复打接口 */
    private static final java.util.Map<String, CachedQuota> QUOTA_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 拿到值的缓存时长：账号行重建很频繁，60 秒内直接复用 */
    private static final long QUOTA_TTL_MS = 60_000L;
    /** 没取到（未实现/失败）的缓存时长：短一些，避免偶发失败被长期记住 */
    private static final long QUOTA_MISS_TTL_MS = 20_000L;

    /**
     * accountId → 当前这一行的容量 TextView。
     *
     * <p>账号列表每次进页面都会重建视图，异步查容量的回调如果只持有「发起时那个 view」，
     * 完成时它早已脱离父容器（getParent()==null），结果被丢弃。所以按账号记住"最新那一行"，回调里改它。
     */
    private static final java.util.Map<String, TextView> QUOTA_VIEWS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CachedQuota {
        final com.suileyan.cloud.CloudQuota quota;
        final long at;

        CachedQuota(com.suileyan.cloud.CloudQuota quota, long at) {
            this.quota = quota;
            this.at = at;
        }
    }

    private void startQuotaFetch(CloudAccount account) {
        var cached = QUOTA_CACHE.get(account.id);
        if (cached != null) {
            var ttl = cached.quota == null ? QUOTA_MISS_TTL_MS : QUOTA_TTL_MS;
            if (System.currentTimeMillis() - cached.at < ttl) {
                renderQuota(account, cached.quota);
                return;
            }
        }
        // 先占位，避免同一账号在 onResume 等时机并发重复请求
        QUOTA_CACHE.put(account.id, new CachedQuota(null, System.currentTimeMillis()));
        Async.run("quota-" + account.id, () -> {
            var quota = (com.suileyan.cloud.CloudQuota) null;
            try {
                var provider = com.suileyan.cloud.ProviderRegistry.forAccount(account);
                if (provider != null) {
                    quota = provider.quota();
                }
            } catch (Exception e) {
                com.suileyan.comm.LogHelp.w("XpMiBackup", "quota " + account.provider
                        + " -> 异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                return;
            }
            QUOTA_CACHE.put(account.id, new CachedQuota(quota, System.currentTimeMillis()));
            if (quota == null) {
                com.suileyan.comm.LogHelp.d("XpMiBackup", "quota " + account.provider + " -> 不支持/查询失败");
            } else {
                com.suileyan.comm.LogHelp.i("XpMiBackup", "quota " + account.provider + " -> " + quota.display());
            }
            final var q = quota;
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> renderQuota(account, q));
        });
    }

    /** 把容量画到该账号「当前那一行」的容量控件上；null 表示该通道没有可靠数据，保持隐藏 */
    private void renderQuota(CloudAccount account, com.suileyan.cloud.CloudQuota quota) {
        var view = QUOTA_VIEWS.get(account.id);
        if (view == null) {
            return;
        }
        if (quota == null) {
            view.setVisibility(View.GONE);
            return;
        }
        view.setText(quota.display());
        view.setVisibility(View.VISIBLE);
        com.suileyan.comm.LogHelp.d("XpMiBackup", "quota applied " + account.provider + " -> " + quota.display());
    }

    /** 按凭证状态刷新状态行文本/颜色，并决定是否显示"重新登录"按钮 */
    private void applyCredentialStatus(CloudAccount account, CredentialChecker.Status status,
                                       TextView statusText, Button btnRelogin) {
        switch (status) {
            case VALID:
                // 这里只管凭证状态；容量由独立 TextView 渲染，两边互不覆盖
                statusText.setText(R.string.cred_valid);
                statusText.setTextColor(getResources().getColor(R.color.md3_success));
                btnRelogin.setVisibility(View.GONE);
                break;
            case WEAK:
                statusText.setText(R.string.cred_weak);
                statusText.setTextColor(getResources().getColor(R.color.md3_warning));
                btnRelogin.setVisibility(View.VISIBLE);
                break;
            case INVALID:
                statusText.setText(R.string.cred_invalid);
                statusText.setTextColor(getResources().getColor(R.color.md3_error));
                btnRelogin.setVisibility(View.VISIBLE);
                break;
            case ERROR:
                statusText.setText(R.string.cred_error);
                statusText.setTextColor(getResources().getColor(R.color.text_secondary));
                btnRelogin.setVisibility(View.GONE);
                break;
            default: // CHECKING
                statusText.setText(R.string.cred_checking);
                statusText.setTextColor(getResources().getColor(R.color.text_secondary));
                btnRelogin.setVisibility(View.GONE);
                break;
        }
    }

    /**
     * 打开网盘选择列表页
     */
    private void openLogin() {
        var ft = getFragmentManager().beginTransaction();
        // 二级页面：压到 overlay 层（不触碰 tab 层常驻页面），右滑进入/左滑退出，返回时反向
        var overlay = getActivity() != null ? getActivity().findViewById(R.id.overlay_container) : null;
        if (overlay != null) {
            // 防御：清除预测返回推开后可能残留的容器偏移，确保页面从正常位置显示
            overlay.setTranslationX(0f);
            overlay.setVisibility(View.VISIBLE);
        }
        // add 叠放：下层页 view 常驻，预测返回跟手时露出"上一层"；pop 用 0ms 空动画避免转场闪烁
        ft.setCustomAnimations(R.animator.slide_in_right, R.animator.no_anim,
                R.animator.no_anim, R.animator.no_anim);
        ft.add(R.id.overlay_container, new CloudProviderSelectFragment());
        ft.addToBackStack("cloud-provider-select");
        ft.commit();
    }

    /**
     * 凭证失效时直接打开指定网盘登录页重新登录（跳过网盘选择）
     * @param provider 网盘类型（WebViewLoginFragment.PROVIDER_*）
     */
    private void openLoginFor(String provider) {
        var login = new WebViewLoginFragment();
        var args = new Bundle();
        args.putString(WebViewLoginFragment.ARG_PROVIDER, provider);
        login.setArguments(args);
        var ft = getFragmentManager().beginTransaction();
        var overlay = getActivity() != null ? getActivity().findViewById(R.id.overlay_container) : null;
        if (overlay != null) {
            overlay.setTranslationX(0f);
            overlay.setVisibility(View.VISIBLE);
        }
        ft.setCustomAnimations(R.animator.slide_in_right, R.animator.no_anim,
                R.animator.no_anim, R.animator.no_anim);
        ft.add(R.id.overlay_container, login);
        ft.addToBackStack("cloud-login");
        ft.commit();
    }

    /**
     * 删除云盘账号（同时清理加密凭据）
     */
    private void deleteAccount(CloudAccount account) {
        CloudAccountStore.remove(account.id);
        // 若删除的是当前云盘备份目标，清除目标回到 NAS 模式
        if (ProviderRegistry.isCloudTarget()) {
            ProviderRegistry.clearCloudTarget();
        }
        ProviderRegistry.invalidateAll();
        CredentialChecker.invalidate(account.id);
        Toast.makeText(getActivity(), R.string.toast_account_removed, Toast.LENGTH_SHORT).show();
        refreshList();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
