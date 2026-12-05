package com.su.launcherlayout;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.DialogInterface;
import android.graphics.PorterDuff;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/**
 * 单 Activity + 底部导航（仿 KernelSU 管理器的结构）。
 * 主页 / 备份 / 设置 三个页面，不重建视图，切换即时。
 */
public final class MainActivity extends BaseActivity {

    /** 门禁规则版本：改了检查项就 +1，老用户会重新走一次。 */
    private static final int GATE_VERSION = 1;

    static final int TAB_HOME = 0;
    static final int TAB_BACKUP = 1;
    static final int TAB_EXTRACT = 2;
    static final int TAB_SETTINGS = 3;

    private static final int[] TAB_ICON = {
            R.drawable.ic_home, R.drawable.ic_box, R.drawable.ic_list, R.drawable.ic_tune
    };
    private static final String[] TAB_NAME = {"主页", "备份", "提取", "设置"};

    private FrameLayout mContent;
    private final Page[] mPages = new Page[4];
    private final ImageView[] mNavIcons = new ImageView[4];
    private final TextView[] mNavLabels = new TextView[4];
    private TextView mBadge;
    private int mTab = TAB_HOME;

    // ------------------------------------------------------------------ 权限门禁
    // 安装后首次使用前必须全部通过：Root 授权 / LSPosed 激活 / 备份目录。
    private FrameLayout mGate;
    private TextView mGateRootStatus;
    private TextView mGateRootDetail;
    private TextView mGateLsposedStatus;
    private TextView mGateLsposedDetail;
    private TextView mGateDirStatus;
    private TextView mGateDirDetail;
    private View mGateDirButton;
    /** 第 2 项检查失败时出现的一排修复按钮（打开 LSPosed / 重启桌面）。 */
    private LinearLayout mGateFixRow;
    private boolean mGateRootOk;
    private boolean mGateLsposedOk;
    private boolean mGateDirOk;
    private boolean mGateRootChecking;
    private boolean mGateLsposedChecking = true;
    /** 「广播没回包」时正在进行二次判定（查注入/心跳），避免重复开线程。 */
    private boolean mGateDiagnosing;
    private long mGateLastCheckAt;

    // ------------------------------------------------------------------ 门禁记忆
    // 通过一次就记下来，之后启动直接进主界面（后台静默复核），不再每次都拦一遍。
    private static final String PREFS = "llb_app";
    private static final String KEY_GATE_AT = "gate_passed_at";
    private static final String KEY_GATE_VERSION = "gate_version";
    /** 静默复核连续失败几次才重新弹出检查页。 */
    private static final int SILENT_FAIL_LIMIT = 2;
    private int mSilentFails;

    @Override
    protected View buildContentView() {
        Theme.init(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.page);

        mContent = new FrameLayout(this);
        root.addView(mContent, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(buildNav());

        mPages[TAB_HOME] = new PageHome(this);
        mPages[TAB_BACKUP] = new PageBackup(this);
        mPages[TAB_EXTRACT] = new PageExtract(this);
        mPages[TAB_SETTINGS] = new PageSettings(this);
        showTab(TAB_HOME);
        // 权限门禁覆盖层：三项全过前挡住主界面与底部导航
        mGate = buildGate();
        root.addView(mGate, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    /** 状态栏图标跟随深浅色，并去掉启动白闪。 */
    private void tuneWindow() {
        try {
            getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(Theme.page));
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                View dv = getWindow().getDecorView();
                int flags = dv.getSystemUiVisibility();
                if (Theme.dark) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                dv.setSystemUiVisibility(flags);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void afterCreate() {
        tuneWindow();
        if (gatePassedBefore()) {
            // 以前全部通过过：直接进主界面，后台静默复核一次。
            mGate.setVisibility(View.GONE);
            request(Const.ACTION_INFO, null);
        } else {
            startGateChecks();
            request(Const.ACTION_INFO, null);
        }
    }

    // ------------------------------------------------------------------ 门禁记忆实现

    private android.content.SharedPreferences appPrefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    /** 之前是否已经通过过检查（且是同一版本的门禁规则）。 */
    private boolean gatePassedBefore() {
        long at = appPrefs().getLong(KEY_GATE_AT, 0);
        int ver = appPrefs().getInt(KEY_GATE_VERSION, 0);
        return at > 0 && ver == GATE_VERSION;
    }

    private void rememberGatePass() {
        appPrefs().edit().putLong(KEY_GATE_AT, System.currentTimeMillis())
                .putInt(KEY_GATE_VERSION, GATE_VERSION).apply();
    }

    private void forgetGatePass() {
        appPrefs().edit().remove(KEY_GATE_AT).apply();
    }

    /** 设置页的「重新检查使用条件」：忘掉通过记录，重新走一遍。 */
    void recheckGate() {
        forgetGatePass();
        mGate.setVisibility(View.VISIBLE);
        startGateChecks();
        request(Const.ACTION_INFO, null);
    }

    /** 静默复核失败到阈值：把检查页重新亮出来，并说明发生了什么。 */
    private void revealGate(String why) {
        if (isGateShowing()) {
            return;
        }
        forgetGatePass();
        mGate.setVisibility(View.VISIBLE);
        startGateChecks();
        UiLog.log("⚠️ 复核未通过（" + why + "），已打开检查页");
    }

    // ------------------------------------------------------------------ 底部导航

    private View buildNav() {
        LinearLayout wrap = UiKit.column(this);
        wrap.setBackgroundColor(Theme.nav);

        View hair = new View(this);
        hair.setBackgroundColor(Theme.outlineVariant);
        wrap.addView(hair, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiKit.dp(this, 0.6f))));

        LinearLayout bar = UiKit.row(this);
        bar.setPadding(0, UiKit.dp(this, 4), 0, UiKit.dp(this, 4));
        for (int i = 0; i < 4; i++) {
            final int t = i;
            LinearLayout item = UiKit.column(this);
            item.setGravity(Gravity.CENTER);
            item.setPadding(0, UiKit.dp(this, 8), 0, UiKit.dp(this, 8));
            item.setBackground(UiKit.clickable(this, 0x00000000, Theme.R_SMALL));

            FrameLayout iconWrap = new FrameLayout(this);
            ImageView ic = UiKit.icon(this, TAB_ICON[i], 22, Theme.onSurfaceVariant);
            iconWrap.addView(ic);
            if (i == TAB_BACKUP) {
                mBadge = UiKit.badge(this, "0");
                mBadge.setVisibility(View.GONE);
                FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                // 贴在图标右上角：不要 margin，否则会被推出 FrameLayout 跑到隔壁 tab 上
                bp.gravity = Gravity.TOP | Gravity.END;
                iconWrap.addView(mBadge, bp);
            }
            // 竖向 LinearLayout 里 addView 不带参数时默认宽是 MATCH_PARENT，
            // 那样 iconWrap 会铺满整个 tab 宽度、角标就被推到隔壁 tab 上了。
            item.addView(iconWrap, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView lab = UiKit.text(this, TAB_NAME[i], Theme.onSurfaceVariant, 11f);
            // 竖向 LinearLayout 里 addView 不带参数时宽度是 MATCH_PARENT，
            // 文字会按左对齐铺满整格 → 和居中的图标错位。必须显式居中。
            lab.setGravity(Gravity.CENTER);
            lab.setPadding(0, UiKit.dp(this, 4), 0, 0);
            item.addView(lab);

            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showTab(t);
                }
            });
            mNavIcons[i] = ic;
            mNavLabels[i] = lab;
            bar.addView(item, UiKit.weight(this, 1f, 0, 0));
        }
        wrap.addView(bar);
        return wrap;
    }

    void showTab(int t) {
        if (t < 0 || t > 3) {
            return;
        }
        mTab = t;
        mContent.removeAllViews();
        View v = mPages[t].view();
        if (v.getParent() instanceof ViewGroup) {
            ((ViewGroup) v.getParent()).removeView(v);
        }
        mContent.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        for (int i = 0; i < 4; i++) {
            final boolean sel = (i == t);
            mNavIcons[i].setColorFilter(sel ? Theme.primary : Theme.onSurfaceVariant,
                    PorterDuff.Mode.SRC_IN);
            mNavLabels[i].setTextColor(sel ? Theme.primary : Theme.onSurfaceVariant);
            mNavLabels[i].setTypeface(sel
                    ? android.graphics.Typeface.create("sans-serif-medium",
                    android.graphics.Typeface.NORMAL)
                    : android.graphics.Typeface.SANS_SERIF);
        }
        mPages[t].onShow();
    }

    int currentTab() {
        return mTab;
    }

    private void updateBadge() {
        if (mBadge == null) {
            return;
        }
        final int n = backupCount();
        if (n > 0) {
            mBadge.setText(n > 99 ? "99+" : String.valueOf(n));
            mBadge.setVisibility(View.VISIBLE);
        } else {
            mBadge.setVisibility(View.GONE);
        }
    }

    // ------------------------------------------------------------------ 回执分发

    @Override
    protected void onResult(String op, boolean ok, String msg, String dir,
                            String[] items, String[] grids) {
        if (Const.OP_INFO.equals(op) && ok) {
            currentGrid = UiKit.parseGrid(dir);
            mSilentFails = 0;
        } else if (Const.OP_INFO.equals(op) && !ok && !isGateShowing()) {
            mSilentFails++;
            if (mSilentFails >= SILENT_FAIL_LIMIT) {
                revealGate("桌面进程拒绝响应");
            }
        }
        updateGateFromResult(op, ok, msg);
        // 只分发给**当前页**。
        // 其它页的视图是懒建的（没显示过就还没 build），提前塞结果会摸到 null 控件 ——
        // 之前就是这样空指针闪退的。未显示的页在 onShow() 里会自己重新拉一次数据。
        if (mTab >= 0 && mTab < mPages.length && mPages[mTab] != null) {
            mPages[mTab].onResult(op, ok, msg, dir, items, grids);
        }
        updateBadge();
    }

    @Override
    protected void onTimeout() {
        if (!isGateShowing()) {
            mSilentFails++;
            if (mSilentFails >= SILENT_FAIL_LIMIT) {
                revealGate("桌面进程无响应");
            }
        }
        if (isGateShowing()) {
            mGateLsposedChecking = false;
            mGateLsposedOk = false;
            setGateStatus(mGateLsposedStatus, mGateLsposedDetail,
                    "… 复核中", "桌面进程没回包，正在查「模块到底进没进去」…");
            diagnoseInactive();
        }
        if (mTab >= 0 && mTab < mPages.length && mPages[mTab] instanceof PageHome) {
            ((PageHome) mPages[mTab]).showOffline();
        }
        if (mTab >= 0 && mTab < mPages.length && mPages[mTab] instanceof PageSettings) {
            ((PageSettings) mPages[mTab]).showOffline();
        }
    }

    /** 供各页面共用的请求刷新。 */
    void refreshAll() {
        request(Const.ACTION_INFO, null);
    }

    @Override
    protected void onDirPicked(String path) {
        // 门禁页没有对应 Page，直接在这里落地，选完立刻就能过第 3 项
        if (isGateShowing()) {
            applyRoot(path);
            updateGateDir();
            maybeHideGate();
            toast("备份目录：" + path);
            return;
        }
        if (mTab >= 0 && mTab < mPages.length && mPages[mTab] != null) {
            mPages[mTab].onDirPicked(path);
        }
    }

    @Override
    protected void onExtractDirPicked(android.net.Uri uri) {
        if (mTab >= 0 && mTab < mPages.length && mPages[mTab] != null) {
            mPages[mTab].onExtractDirPicked(uri);
        }
    }

    // ------------------------------------------------------------------ 权限门禁实现

    private boolean isGateShowing() {
        return mGate != null && mGate.getVisibility() == View.VISIBLE;
    }

    private FrameLayout buildGate() {
        FrameLayout gate = new FrameLayout(this);
        gate.setBackgroundColor(Theme.page);

        ScrollView scroll = new ScrollView(this);
        LinearLayout box = UiKit.column(this);
        UiKit.pad(this, box, 20, 24, 24);
        scroll.addView(box, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        box.addView(UiKit.pageTitle(this, "使用前检查"));
        box.addView(UiKit.rowSummary(this, "三项全部通过后自动进入主界面 · v" + appVersion()));
        box.addView(new View(this), UiKit.full(this, 8, 0));

        // 1) Root 授权
        LinearLayout rootCard = UiKit.card(this);
        UiKit.pad(this, rootCard, 16, 14, 14);
        rootCard.addView(UiKit.rowTitle(this, "1. Root 授权（恢复必需）"));
        mGateRootStatus = UiKit.text(this, "… 检测中", Theme.onSurfaceVariant, 13f);
        rootCard.addView(mGateRootStatus, UiKit.full(this, 4, 0));
        mGateRootDetail = UiKit.text(this,
                "正在尝试 su（首次会弹出管理器授权，请点允许）…", Theme.onSurfaceVariant, 12f);
        rootCard.addView(mGateRootDetail, UiKit.full(this, 2, 0));
        box.addView(rootCard, UiKit.full(this, 0, 10));

        // 2) LSPosed 激活
        LinearLayout lsCard = UiKit.card(this);
        UiKit.pad(this, lsCard, 16, 14, 14);
        lsCard.addView(UiKit.rowTitle(this, "2. LSPosed 模块激活（备份/恢复必需）"));
        mGateLsposedStatus = UiKit.text(this, "… 检测中", Theme.onSurfaceVariant, 13f);
        lsCard.addView(mGateLsposedStatus, UiKit.full(this, 4, 0));
        mGateLsposedDetail = UiKit.text(this,
                "正在联系桌面进程…", Theme.onSurfaceVariant, 12f);
        lsCard.addView(mGateLsposedDetail, UiKit.full(this, 2, 0));
        box.addView(lsCard, UiKit.full(this, 0, 10));

        // 3) 备份目录
        LinearLayout dirCard = UiKit.card(this);
        UiKit.pad(this, dirCard, 16, 14, 14);
        dirCard.addView(UiKit.rowTitle(this, "3. 备份目录（备份必需）"));
        mGateDirStatus = UiKit.text(this, "… 检测中", Theme.onSurfaceVariant, 13f);
        dirCard.addView(mGateDirStatus, UiKit.full(this, 4, 0));
        mGateDirDetail = UiKit.text(this, "正在读取配置…", Theme.onSurfaceVariant, 12f);
        dirCard.addView(mGateDirDetail, UiKit.full(this, 2, 0));
        LinearLayout dirRow = UiKit.row(this);
        dirRow.addView(UiKit.filled(this, "用默认目录", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String d = defaultRoot();
                UiLog.log("⚙️ 使用默认备份目录: " + d);
                applyRoot(d);
                updateGateDir();
                maybeHideGate();
                toast("备份目录：" + d);
            }
        }), UiKit.weight(this, 1f, 0, 5));
        dirRow.addView(UiKit.subtle(this, "自己选目录", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickDir();
            }
        }), UiKit.weight(this, 1f, 5, 0));
        mGateDirButton = dirRow;
        mGateDirButton.setVisibility(View.GONE);
        dirCard.addView(mGateDirButton, UiKit.full(this, 8, 0));
        box.addView(dirCard, UiKit.full(this, 0, 10));

        // ---------- 一键修复（常驻，不藏在「检查失败才出现」里） ----------
        box.addView(UiKit.sectionLabel(this, "一键修复"), UiKit.full(this, 6, 4));
        mGateFixRow = UiKit.column(this);

        LinearLayout fixRow1 = UiKit.row(this);
        fixRow1.addView(UiKit.filled(this, "申请作用域（官方）", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                grantScopeFix();
            }
        }), UiKit.weight(this, 1f, 0, 5));
        fixRow1.addView(UiKit.subtle(this, "重启桌面进程", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                UiLog.log("▶ 重启桌面进程（让作用域生效）");
                restartLauncher();
                toast("已发重启请求；没反应会自动提示用 root 强停");
            }
        }), UiKit.weight(this, 1f, 5, 0));
        mGateFixRow.addView(fixRow1, UiKit.full(this, 6, 0));

        LinearLayout fixRow2 = UiKit.row(this);
        fixRow2.addView(UiKit.subtle(this, "去 LSPosed 启用模块", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!LsposedHelper.openModulePage(MainActivity.this)) {
                    toast("打不开管理器，请手动打开 LSPosed → 模块 → 打开本模块开关");
                    return;
                }
                UiLog.log("已打开 LSPosed 管理器：打开本模块开关 → 勾「"
                        + Const.resolveTargetPkg(MainActivity.this) + "」");
                toast("打开本模块开关并勾「系统桌面」，回来点「重新检测全部」");
            }
        }), UiKit.weight(this, 1f, 0, 5));
        fixRow2.addView(UiKit.tonal(this, "一键获取适配信息", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exportAdapt();
            }
        }), UiKit.weight(this, 1f, 5, 0));
        mGateFixRow.addView(fixRow2, UiKit.full(this, 6, 0));

        // 备用方案一直都在，之前只是藏在设置页里 —— 放回门禁页，直接能点。
        LinearLayout fixRow3 = UiKit.row(this);
        fixRow3.addView(UiKit.subtle(this, "备用：root 改库（真开模块开关）",
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        grantScopeViaRoot();
                    }
                }), UiKit.weight(this, 1f, 0, 0));
        mGateFixRow.addView(fixRow3, UiKit.full(this, 6, 0));

        mGateFixRow.addView(UiKit.text(this,
                "「申请作用域（官方）」走 LSPosed 官方 Service API，弹窗点允许即可；"
                        + "「启用模块」没有官方接口，得在管理器里拨开关 —— "
                        + "不想手动可用设置页的「备用：root 改配置库」。",
                Theme.onSurfaceVariant, 11f), UiKit.full(this, 6, 0));
        box.addView(mGateFixRow, UiKit.full(this, 0, 4));

        box.addView(UiKit.filled(this, "重新检测全部", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startGateChecks();
                request(Const.ACTION_INFO, null);
            }
        }), UiKit.full(this, 4, 0));

        gate.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return gate;
    }

    /** 第 2 项（LSPosed 作用域）没过时补一句「现在该点哪个」。按钮本身一直显示。 */
    private void showGateFix() {
        if (mGateLsposedDetail != null) {
            mGateLsposedDetail.setText("桌面进程里还没有本模块。步骤：①「申请作用域（官方）」→ 通知栏点「允许」"
                    + "（批准会同时打开模块开关）；② 没通知就用「备用：root 改库」；"
                    + "③ 重启手机（勾选「" + Const.resolveTargetPkg(this) + "」这台一般不用手动加）。");
        }
    }

    /**
     * 回到前台自动复核一次 —— 用户去 LSPosed 拨完开关、或重启完桌面回来，
     * 不用自己找「重新检测全部」。
     */
    @Override
    protected void onResume() {
        super.onResume();
        if (!isGateShowing()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (mGateLastCheckAt != 0 && now - mGateLastCheckAt < 1500) {
            return;
        }
        mGateLastCheckAt = now;
        startGateChecks();
    }

    private void startGateChecks() {
        mGateLastCheckAt = System.currentTimeMillis();
        mGateRootOk = false;
        mGateLsposedOk = false;
        mGateDirOk = false;
        mGateRootChecking = true;
        mGateLsposedChecking = true;
        setGateStatus(mGateRootStatus, mGateRootDetail,
                "… 检测中", "正在尝试 su（首次会弹出管理器授权，请点允许）…");
        setGateStatus(mGateLsposedStatus, mGateLsposedDetail,
                "… 检测中", "正在联系桌面进程（" + Const.resolveTargetPkg(this) + "）…");
        setGateStatus(mGateDirStatus, mGateDirDetail,
                "… 检测中", "正在读取配置…");
        if (mGateDirButton != null) {
            mGateDirButton.setVisibility(View.GONE);
        }
        checkRootAsync();
    }

    /**
     * 申请作用域 —— **官方优先**。
     *
     * <p>官方：Service API 的 {@code requestScope()}，框架弹窗、用户点允许，
     * 管理器同步可见，不碰任何文件。
     * <p>备用：root 直改 LSPosed 配置库（见 {@link #grantScopeViaRoot()}）。
     */
    void grantScopeFix() {
        final String target = Const.resolveTargetPkg(this);
        UiLog.log("▶ 申请作用域（官方 Service API）：" + target);
        toast("正在向框架申请作用域…");
        ScopeManager.requestAsync(this, target, ScopeManager.MODE_OFFICIAL,
                new ScopeManager.Callback() {
                    @Override
                    public void done(boolean ok, String summary) {
                        UiLog.log(summary);
                        if (summary.contains("已向 LSPosed 发出")) {
                            // 官方申请 = 通知栏里点「允许」，批准时会顺带打开模块开关
                            toast("已发出申请：去通知栏点 lsposed 那条「允许」");
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("去通知栏点「允许」")
                                    .setMessage("LSPosed 的官方申请方式是**发一条通知**，不是弹应用内对话框。\n\n"
                                            + "下拉通知栏 → 找到 lsposed 的「作用域申请」→ 点「允许」。\n"
                                            + "批准时框架会把作用域加上，并且**把模块开关一起打开**"
                                            + "（LSPosed 的 setModuleScope 里就是先 enableModule）。\n\n"
                                            + "点完回到本页会自动复核。\n\n"
                                            + "────\n" + summary)
                                    .setPositiveButton("去通知栏", null)
                                    .setNeutralButton("用 root 备用方案", new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface d, int w) {
                                            grantScopeViaRoot();
                                        }
                                    })
                                    .show();
                        } else if (summary.contains("已启用 ✓")) {
                            toast("✅ 作用域与开关都就绪，重启桌面…");
                            restartaAndRecheck();
                        } else {
                            toast("没能自动完成，看弹窗说明");
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("申请结果")
                                    .setMessage(summary)
                                    .setPositiveButton("知道了", null)
                                    .setNeutralButton("用 root 备用方案", new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface d, int w) {
                                            grantScopeViaRoot();
                                        }
                                    })
                                    .show();
                        }
                    }
                });
    }

    /** 模块没启用时的引导（API 没有开启接口，只能去管理器）。 */
    private void showEnableHint() {
        new AlertDialog.Builder(this)
                .setTitle("还差一步：启用模块")
                .setMessage("作用域已经授权了，但 LSPosed 里这个模块的开关还是关的 —— "
                        + "API 没有开启它的接口，只能你自己拨一下。\n\n"
                        + "点「去打开」会直接跳到本模块页面，打开开关后回来点「重新检测全部」。\n\n"
                        + "不想手动也行：设置 →「备用：root 直接改配置库」。")
                .setPositiveButton("去打开", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        if (!LsposedHelper.openModulePage(MainActivity.this)) {
                            toast("打不开管理器，请手动打开 LSPosed → 模块");
                        }
                    }
                })
                .setNeutralButton("用 root 备用方案", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        grantScopeViaRoot();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 备用方案：root 直接改 LSPosed 配置库（启用 + 作用域），写前自动备份。 */
    void grantScopeViaRoot() {
        new AlertDialog.Builder(this)
                .setTitle("备用方案：直接改 LSPosed 配置库")
                .setMessage("会用 root 把「启用 + 作用域」直接写进 modules_config.db"
                        + "（写的是 LSPosed 自己的字段：modules.enabled=1 + scope 行）：\n"
                        + "· 写之前自动备份两份（配置目录 + Download）；\n"
                        + "· 写完立刻回读校验；\n"
                        + "· 表结构认不出来就直接放弃，不硬写。\n\n"
                        + "个别 LSPosed 版本会用内存里的配置覆盖回去，那种情况还是得在管理器里拨开关。")
                .setPositiveButton("继续", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        doRootGrant();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 改完库必须重启手机，守护进程才会彻底重新读库。 */
    private void promptReboot() {
        new AlertDialog.Builder(this)
                .setTitle("写入成功，重启后生效")
                .setMessage("配置库里已经是 enabled=1。\n\n"
                        + "为什么还要重启：LSPosed 守护进程启动时才读这份配置，"
                        + "而且只有进程**重新启动**时才会被注入 —— 桌面进程一直在跑，"
                        + "光重启桌面有时也抢不到，重启手机最稳。")
                .setPositiveButton("现在重启", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        UiLog.log("▶ root 重启手机");
                        String r = Diag.su("svc power reboot || reboot");
                        toast(r == null || r.trim().isEmpty() ? "已发送重启命令" : r.trim());
                    }
                })
                .setNeutralButton("重启桌面就行", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        restartaAndRecheck();
                    }
                })
                .setNegativeButton("稍后", null)
                .show();
    }

    private void doRootGrant() {
        final String target = Const.resolveTargetPkg(this);
        UiLog.log("▶ 备用方案：root 直改配置库（启用 + 作用域）");
        toast("正在写入并校验…");
        ScopeManager.requestAsync(this, target, ScopeManager.MODE_ROOT,
                new ScopeManager.Callback() {
                    @Override
                    public void done(boolean ok, String summary) {
                        UiLog.log(summary);
                        boolean good = summary.contains("模块开关：已启用 ✓")
                                || summary.contains("enabled=1");
                        if (good) {
                            toast("✅ 配置库已写入 enabled=1");
                            promptReboot();
                        } else {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("备用方案结果")
                                    .setMessage(summary)
                                    .setPositiveButton("知道了", null)
                                    .show();
                        }
                    }
                });
    }

    /** 重启桌面 + 稍后自动重新检测，省得用户自己找按钮。 */
    private void restartaAndRecheck() {
        final String target = Const.resolveTargetPkg(this);
        UiLog.log("▶ 重启桌面进程（让作用域生效）");
        restartLauncher();
        H.postDelayed(new Runnable() {
            @Override
            public void run() {
                startGateChecks();
                request(Const.ACTION_INFO, null);
            }
        }, 2500);
        // 重启后实测一次回包：这是「到底通没通」的唯一硬证据
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String ping = ScopeManager.ping(MainActivity.this, target, 6000);
                final String inj = ScopeManager.injected(target);
                H.post(new Runnable() {
                    @Override
                    public void run() {
                        UiLog.log("🔎 回包：" + ping + " · 注入：" + inj);
                        toast(ping.startsWith("回包") ? "✅ 桌面已通（" + ping + "）"
                                : "仍不通：" + inj);
                    }
                });
            }
        }, "llb-ping").start();
    }

    /**
     * 一键适配信息：收集 + 打包 zip（**只放应用内部**）。
     *
     * <p>之后由用户自己决定去哪：左边「保存到文件」弹系统目录选择器（SAF，
     * 可以选 Download、SD 卡、网盘），中间「发送」走分享面板。不再自动往 Download 塞。
     */
    void exportAdapt() {
        toast("正在打包…");
        UiLog.log("▶ 一键获取适配信息");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String[] note = new String[3];
                final String path = AdaptExport.export(MainActivity.this, note);
                H.post(new Runnable() {
                    @Override
                    public void run() {
                        if (path == null) {
                            UiLog.log("❌ 打包失败：" + note[0]);
                            toast("打包失败：" + (note[0] == null ? "未知" : note[0]));
                            return;
                        }
                        UiLog.log("📦 适配包已生成（应用内部）: " + path);
                        mPendingAdapt = new File(path);
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("适配包已生成")
                                .setMessage(new File(path).getName()
                                        + "\n\n点「保存到文件」自己选输出目录；"
                                        + "或点「发送」直接发出去。")
                                .setPositiveButton("保存到文件", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int w) {
                                        pickSaveDir();
                                    }
                                })
                                .setNeutralButton("发送", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int w) {
                                        shareFile(mPendingAdapt, "application/zip");
                                    }
                                })
                                .setNegativeButton("关闭", null)
                                .show();
                    }
                });
            }
        }, "llb-adapt").start();
    }

    /** 等待「保存到文件」的文件（应用内部的那份）。 */
    private File mPendingAdapt;

    /** 弹系统目录选择器（SAF），让用户自己选输出位置。 */
    void pickSaveDir() {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(i, REQ_SAVE_FILE);
        } catch (Throwable t) {
            toast("没有可用的文件选择器：" + t);
        }
    }

    /** SAF 选定目录后把适配包写进去。 */
    @Override
    protected void onSaveDirPicked(android.net.Uri tree) {
        final File src = mPendingAdapt;
        if (src == null || !src.exists()) {
            toast("文件不见了，请重新生成");
            return;
        }
        try {
            android.content.ContentResolver cr = getContentResolver();
            android.provider.DocumentsContract.getTreeDocumentId(tree);
            android.net.Uri parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                    tree, android.provider.DocumentsContract.getTreeDocumentId(tree));
            android.net.Uri dst = android.provider.DocumentsContract.createDocument(
                    cr, parent, "application/zip", src.getName());
            if (dst == null) {
                toast("这个位置不支持写入，换一个目录试试");
                return;
            }
            java.io.InputStream in = new java.io.FileInputStream(src);
            java.io.OutputStream os = cr.openOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                os.write(buf, 0, n);
            }
            os.flush();
            os.close();
            in.close();
            UiLog.log("💾 已保存到所选目录: " + src.getName());
            toast("✅ 已保存 " + src.getName());
        } catch (Throwable t) {
            UiLog.log("❌ 保存失败：" + t);
            toast("保存失败：" + t.getClass().getSimpleName());
        }
    }

    /** 用系统分享面板把文件发出去（走自己的 ShareProvider，不用 file:// ）。 */
    private void shareFile(File f, String mime) {
        if (f == null || !f.exists()) {
            toast("文件不见了，请重新生成");
            return;
        }
        try {
            android.net.Uri uri = ShareProvider.uriFor(f);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, f.getName());
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "发送 " + f.getName()));
        } catch (Throwable t) {
            UiLog.log("❌ 分享失败：" + t);
            toast("分享失败：" + t.getClass().getSimpleName());
        }
    }

    /** 版本号，显示在检查页上，方便确认装的是哪一版。 */
    String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    private void checkRootAsync() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                String found = null;
                String detail = "";
                for (String su : suCandidates()) {
                    try {
                        java.lang.Process proc = Runtime.getRuntime()
                                .exec(new String[]{su, "-c", "id"});
                        boolean done = proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
                        if (!done) {
                            proc.destroy();
                            detail = su + " 等待授权超时（请在管理器里点允许）";
                            continue;
                        }
                        int rc = proc.exitValue();
                        String out = readAll(proc.getInputStream());
                        if (rc == 0 && out.contains("uid=0")) {
                            found = su;
                            break;
                        }
                        detail = su + " exit=" + rc + (out.trim().isEmpty() ? "" : " " + out.trim());
                    } catch (Throwable t) {
                        detail = su + " " + t.getMessage();
                    }
                }
                final boolean ok = found != null;
                final String f = found;
                final String d = detail;
                H.post(new Runnable() {
                    @Override
                    public void run() {
                        mGateRootChecking = false;
                        mGateRootOk = ok;
                        if (ok) {
                            setGateStatus(mGateRootStatus, mGateRootDetail,
                                    "✓ 已授权", "su 可用：" + f);
                        } else {
                            setGateStatus(mGateRootStatus, mGateRootDetail,
                                    "✗ 未授权",
                                    "打开 KernelSU / Magisk / APatch 管理器，找到「桌面布局备份」"
                                            + "并授予 root 授权，然后点「重新检测全部」。"
                                            + (d.isEmpty() ? "" : "\n（" + d + "）"));
                        }
                        maybeHideGate();
                    }
                });
            }
        }, "llb-gate-root").start();
    }


    private void updateGateFromResult(String op, boolean ok, String msg) {
        if (!isGateShowing()) {
            return;
        }
        if (Const.OP_INFO.equals(op)) {
            mGateLsposedChecking = false;
            if (ok) {
                mGateLsposedOk = true;
                setGateStatus(mGateLsposedStatus, mGateLsposedDetail,
                        "✓ 已激活", "桌面进程已注入，当前库已就绪。");
            } else {
                mGateLsposedOk = false;
                setGateStatus(mGateLsposedStatus, mGateLsposedDetail,
                        "… 复核中", (msg == null ? "桌面进程无响应" : msg)
                                + "；正在查「模块到底进没进去」…");
                diagnoseInactive();
            }
            updateGateDir();
            maybeHideGate();
        } else if (Const.OP_SET_ROOT.equals(op)) {
            if (ok) {
                updateGateDir();
                maybeHideGate();
            }
        }
    }

    /**
     * 广播没回包时的二次判定。
     *
     * <p>以前这里直接写「✗ 未激活」—— 但真机上模块其实**已经注入**了，
     * 只是桌面进程没把广播回给我们（ROM 冻进程 / 限广播），于是永远显示未激活。
     * 现在改成三路取证：
     * <ol>
     *   <li>LSPosed 配置库里本模块的 enabled（只读）；</li>
     *   <li>框架服务 getRunningTargets() 里有没有桌面进程；</li>
     *   <li>桌面进程自己写的心跳文件（有 ⇒ 桥已注册）。</li>
     * </ol>
     * 只要 2 或 3 成立就判「已激活（广播不回包）」，并给出准确的下一步。
     */
    private void diagnoseInactive() {
        if (mGateDiagnosing) {
            return;
        }
        mGateDiagnosing = true;
        final String target = Const.resolveTargetPkg(this);
        new Thread(new Runnable() {
            @Override
            public void run() {
                String en;
                String inj;
                String hb;
                try {
                    en = ScopeManager.enabledState(target);
                } catch (Throwable t) {
                    en = "未知（" + t.getClass().getSimpleName() + "）";
                }
                try {
                    inj = ScopeManager.injected(target);
                } catch (Throwable t) {
                    inj = "未知（" + t.getClass().getSimpleName() + "）";
                }
                try {
                    hb = ScopeManager.heartbeatFile(target);
                } catch (Throwable t) {
                    hb = "未知（" + t.getClass().getSimpleName() + "）";
                }
                String lg;
                try {
                    lg = ScopeManager.daemonLogTail();
                } catch (Throwable t) {
                    lg = "未知（" + t.getClass().getSimpleName() + "）";
                }
                final String flg = lg;
                final String fen = en;
                final String finj = inj;
                final String fhb = hb;
                H.post(new Runnable() {
                    @Override
                    public void run() {
                        mGateDiagnosing = false;
                        if (!isGateShowing() || mGateLsposedOk) {
                            return;
                        }
                        boolean injected = finj.contains("已注入") || fhb.startsWith("✅");
                        String facts = "· 模块开关：" + fen + "\n· 注入："
                                + finj + "\n· 心跳：" + fhb
                                + "\n· 守护日志：" + flg;
                        if (injected) {
                            mGateLsposedOk = true;
                            mGateLsposedChecking = false;
                            setGateStatus(mGateLsposedStatus, mGateLsposedDetail,
                                    "✓ 已激活（广播不回包）",
                                    "模块已在桌面进程里跑起来了，只是桌面进程没回包（常见于"
                                            + "进程被冻结/限广播）。功能页若显示离线，点「重启桌面进程」再试。\n"
                                            + facts);
                            UiLog.log("✅ 二次判定：模块已注入（广播未回包）\n" + facts);
                            updateGateDir();
                            maybeHideGate();
                        } else {
                            mGateLsposedChecking = false;
                            mGateLsposedOk = false;
                            setGateStatus(mGateLsposedStatus, mGateLsposedDetail,
                                    "✗ 未激活",
                                    "桌面进程里确实没有本模块。按顺序来：\n"
                                            + "①「申请作用域（官方）」→ 去**通知栏**点 lsposed 那条「允许」"
                                            + "（批准会顺带把模块开关打开）；\n"
                                            + "② 没看到通知就用第三行「备用：root 改库」；\n"
                                            + "③ 重启手机（不是重启桌面）让框架重新读配置。\n" + facts);
                            UiLog.log("✗ 未激活\n" + facts);
                            showGateFix();
                        }
                    }
                });
            }
        }, "llb-verdict").start();
    }

    private void updateGateDir() {
        // 以 App 本地这份为准：桥没注入也能设、也能过（以前只认桥，卡死在这里）
        String local = localRoot();
        if (local != null) {
            mGateDirOk = true;
            cfg.put("rootSet", "1");
            cfg.put("root", local);
            setGateStatus(mGateDirStatus, mGateDirDetail, "✓ 已设定", local);
            if (mGateDirButton != null) {
                mGateDirButton.setVisibility(View.GONE);
            }
        } else if ("1".equals(cfg.get("rootSet"))) {
            mGateDirOk = true;
            String rp = cfg.get("root");
            setGateStatus(mGateDirStatus, mGateDirDetail,
                    "✓ 已设定", rp == null ? "" : rp);
            if (mGateDirButton != null) {
                mGateDirButton.setVisibility(View.GONE);
            }
        } else {
            mGateDirOk = false;
            setGateStatus(mGateDirStatus, mGateDirDetail,
                    "✗ 未设定", "点「用默认目录」一步就好；自己挑任意目录也行（Download 也可以）。");
            if (mGateDirButton != null) {
                mGateDirButton.setVisibility(View.VISIBLE);
            }
        }
    }

    private void setGateStatus(TextView status, TextView detail, String s, String d) {
        if (status != null) {
            status.setText(s);
            status.setTextColor(s.startsWith("✓") ? Theme.primary : Theme.onSurfaceVariant);
        }
        if (detail != null) {
            detail.setText(d);
        }
    }

    private void maybeHideGate() {
        if (!isGateShowing()) {
            return;
        }
        if (mGateRootOk && mGateLsposedOk && mGateDirOk) {
            mGate.setVisibility(View.GONE);
            rememberGatePass();          // 记住：以后启动不再拦
            UiLog.log("✅ 权限检测全部通过，进入主界面（以后启动不再重复检查）");
            showTab(TAB_HOME);
        }
    }
}
