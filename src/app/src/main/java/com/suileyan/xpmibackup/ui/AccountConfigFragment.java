package com.suileyan.xpmibackup.ui;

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
        var row = new LinearLayout(getActivity());
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_card);
        row.setPadding(dp(16), dp(14), dp(12), dp(14));
        var rowLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = dp(12);
        row.setLayoutParams(rowLp);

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

        // 凭证状态行：异步检查后显示"有效/失效需重新登录/网络异常"（凭证预处理，NEW-H-04）
        var statusText = new TextView(getActivity());
        statusText.setTextSize(12f);
        statusText.setTextColor(getResources().getColor(R.color.text_secondary));
        statusText.setPadding(0, dp(2), 0, 0);
        info.addView(statusText);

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

        return row;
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
                applyCredentialStatus(status, statusText, btnRelogin);
                // 凭据有效才去查容量：失效时查必然失败，还会白打一次接口
                if (status == CredentialChecker.Status.VALID) {
                    startQuotaFetch(account, statusText);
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
    /** 容量结果缓存：accountId → [时间戳, 已拉取]；重复进入页面 60 秒内不再打接口 */
    private static final java.util.Map<String, Long> QUOTA_FETCHED_AT = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long QUOTA_TTL_MS = 60_000L;

    private void startQuotaFetch(CloudAccount account, TextView statusText) {
        // 去重：账号行会因为 onCreateView/onResume 等被重建，同一账号短时间内会查两次以上
        var last = QUOTA_FETCHED_AT.get(account.id);
        if (last != null && System.currentTimeMillis() - last < QUOTA_TTL_MS) {
            return;
        }
        QUOTA_FETCHED_AT.put(account.id, System.currentTimeMillis());
        Async.run("quota-" + account.id, () -> {
            var quota = (com.suileyan.cloud.CloudQuota) null;
            try {
                // 必须用 forAccount：get(id) 收的是方案 id，按 account.id 传会直接抛
                var provider = com.suileyan.cloud.ProviderRegistry.forAccount(account);
                if (provider != null) {
                    quota = provider.quota();
                }
            } catch (Exception e) {
                // 容量是"锦上添花"的信息，失败绝不影响账号页；但必须留痕，否则无从判断是"没实现"还是"炸了"
                com.suileyan.comm.LogHelp.w("XpMiBackup",
                        "quota " + account.provider + " -> 异常: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                return;
            }
            if (quota == null) {
                // 没实现或查询失败：留一行便于核对哪家还没接上（不打扰用户，只在日志里）
                com.suileyan.comm.LogHelp.d("XpMiBackup", "quota " + account.provider + " -> 不支持/查询失败");
                return;
            }
            final var q = quota;
            com.suileyan.comm.LogHelp.i("XpMiBackup", "quota " + account.provider + " -> " + q.display());
            if (getActivity() == null) return;
            getActivity().runOnUiThread(() -> {
                if (statusText.getParent() == null) return;
                statusText.setText(getString(R.string.cred_valid_with_quota, q.display()));
            });
        });
    }

    /** 按凭证状态刷新状态行文本/颜色，并决定是否显示"重新登录"按钮 */
    private void applyCredentialStatus(CredentialChecker.Status status, TextView statusText, Button btnRelogin) {
        switch (status) {
            case VALID:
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
