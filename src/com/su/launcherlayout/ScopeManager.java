package com.su.launcherlayout;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * 作用域（scope）自动授予。
 *
 * <p>两条路，按顺序尝试：
 *
 * <ol>
 *   <li><b>框架服务（首选，官方支持）</b><br>
 *       libxposed Service API：{@link XposedServiceHelper} 绑定框架下发的
 *       {@link XposedService}，再调用 {@link XposedService#requestScope}。
 *       框架会弹一个确认框，用户点允许即可 —— 这是唯一被 LSPosed 承认的写法，
 *       管理器那边也会同步显示。旧的 LSPosed 没有这个服务，{@code service == null}。</li>
 *
 *   <li><b>root 直改配置库（兜底）</b><br>
 *       用户已明确授权 root。做法：把 {@code /data/adb/lspd/config/modules_config.db}
 *       用 root 拷到本 App 私有目录 → 用 App 自带的 SQLite 打开 → 确保
 *       {@code modules.enabled=1} 并往 {@code scope} 里插入桌面包 →
 *       原样拷回（保留属主/权限/上下文）。改之前一定先备份，路径写进日志。</li>
 * </ol>
 *
 * <p><b>只读原则</b>：除兜底路径外不碰框架文件；兜底路径失败会尽量还原备份。
 */
final class ScopeManager {

    private ScopeManager() {
    }

    /** 结果回调，永远在主线程。 */
    interface Callback {
        void done(boolean ok, String summary);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** LSPosed 配置库（新版 LSPosed 一直是这个位置）。 */
    static final String LSPD_DB = "/data/adb/lspd/config/modules_config.db";

    private static volatile XposedService sService;
    private static volatile boolean sRegistered;

    // ------------------------------------------------------------------ 服务绑定

    /** 在 Application.onCreate 里调一次；也可以重复调，内部幂等。 */
    static synchronized void ensure() {
        if (sRegistered) {
            return;
        }
        sRegistered = true;
        try {
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService service) {
                    sService = service;
                    UiLog.log("🔗 已连上框架服务（作用域申请可用）");
                }

                @Override
                public void onServiceDied(XposedService service) {
                    if (sService == service) {
                        sService = null;
                    }
                }
            });
        } catch (Throwable t) {
            UiLog.log("框架服务不可用：" + t);
        }
    }

    static XposedService service() {
        return sService;
    }

    /** 框架服务的自述（给界面显示用）。 */
    static String describe() {
        XposedService s = sService;
        if (s == null) {
            return "未连接（旧版 LSPosed 或模块未启用）";
        }
        try {
            return s.getFrameworkName() + " " + s.getFrameworkVersion()
                    + " · service API " + s.getApiVersion();
        } catch (Throwable t) {
            return "已连接（版本读取失败: " + t.getClass().getSimpleName() + "）";
        }
    }

    // ------------------------------------------------------------------ 申请

    /** 申请方式。 */
    static final int MODE_OFFICIAL = 0;   // 官方：Service API 的 requestScope（默认）
    static final int MODE_ROOT = 1;       // 备用：root 直改 LSPosed 配置库

    /**
     * 申请作用域（后台线程，内部会阻塞等框架回调）。
     *
     * <p>按官方文档，作用域的首选申请方式是 Service API 的
     * {@code XposedService#requestScope(List, OnScopeEventListener)}：框架给用户弹窗，
     * 用户点允许即完成，管理器里同步可见。
     *
     * <p>注意：「启用模块」这一步 <b>API 没有提供</b> —— {@link XposedService} 里只有
     * scope / runningTargets / hotReload / 远程偏好。启用开关只能由用户在管理器里打开，
     * 或用备用方案 root 改库。
     */
    static void requestAsync(final Context c, final String target, final int mode,
                             final Callback cb) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String[] res = new String[2];
                boolean ok;
                try {
                    res[0] = (mode == MODE_ROOT) ? rootGrant(c, target) : officialGrant(c, target);
                    ok = true;
                } catch (Throwable t) {
                    res[0] = "申请失败：" + t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : "（" + t.getMessage() + "）");
                    ok = false;
                }
                final boolean fok = ok;
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.done(fok, res[0]);
                    }
                });
            }
        }, "llb-scope").start();
    }

    /**
     * 官方路径：只走 Service API（和 BlockShot 一模一样）。
     *
     * <p>看过 LSPosed 自己的实现（daemon 里的 {@code LSPModuleService.requestScope}）就明白了：
     * 申请**不是弹应用内对话框**，而是往通知栏发一条通知（允许 / 拒绝 / 不再询问）；
     * 用户点「允许」后框架调用 {@code ConfigManager.setModuleScope()}，而这个方法第一行就是
     * <b>{@code enableModule(packageName)}</b> —— 也就是说
     * <b>批准作用域申请会把模块开关一起打开</b>。
     *
     * <p>所以我们以前「{@code getScope()} 里已经有桌面就直接返回」是错的：
     * 那样等于把唯一能打开模块开关的官方动作跳过了。现在**每次都发**，
     * 只要作用域/开关还没到位，就靠这次通知把两者一起拿下来。
     */
    private static String officialGrant(Context c, String target) {
        ensure();
        StringBuilder sb = new StringBuilder();
        XposedService s = sService;

        if (s == null) {
            sb.append("框架服务未连接：\n")
                    .append("· 旧版 LSPosed 没有 Service API；\n")
                    .append("· 或模块还没在管理器里启用（启用后重新打开 App 才会连上）。\n")
                    .append("可改用备用方案：设置 →「备用：root 改配置库」。");
            return sb.toString();
        }

        boolean has = false;
        try {
            has = containsIgnoreCase(s.getScope(), target);
        } catch (Throwable ignored) {
        }

        String fired;
        try {
            fired = fireScopeRequest(s, target);
            UiLog.log("▶ 官方作用域申请：" + fired);
        } catch (Throwable t) {
            fired = "发送失败：" + t.getClass().getSimpleName();
            UiLog.log("✗ 官方作用域申请异常：" + t);
        }

        if (fired.startsWith("已向 LSPosed")) {
            sb.append(fired).append("\n\n")
                    .append("现在去**通知栏**点 lsposed 那条「作用域申请」的「允许」——\n")
                    .append("· 批准时框架会把作用域加上，并把**模块开关一起打开**（官方实现就是这样）；\n")
                    .append("· 点「不再询问」的话，以后申请会被直接拒绝，只能走备用方案；\n")
                    .append("· 点完回到本页会自动复核。\n\n");
            if (has) {
                sb.append("（当前作用域里已经有「").append(target)
                        .append("」，这次申请主要是为了把模块开关打开。）\n");
            }
        } else {
            sb.append(fired).append("\n");
        }
        sb.append("模块开关：").append(enabledState(target)).append('\n');
        sb.append("桌面进程：").append(injected(target));
        return sb.toString().trim();
    }

    private static SQLiteDatabase openRead(File f) {
        try {
            return SQLiteDatabase.openDatabase(f.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 守护进程日志里跟本模块有关的最后几行 —— 这是「模块到底有没有被加载」的硬证据。
     *
     * <p>LSPosed 把模块的 log 也写进 {@code /data/adb/lspd/log/*.log}，
     * 所以就算桌面进程不回包、心跳文件也读不到，这里仍能看到
     * {@code onModuleLoaded / onPackageReady / detach} 之类的记录。
     */
    static String daemonLogTail() {
        if (!Diag.suAvailable()) {
            return "未知（无 root）";
        }
        String r = Diag.su("grep -hai 'LLB' /data/adb/lspd/log/*.log 2>/dev/null | tail -3").trim();
        if (r.isEmpty()) {
            return "无（守护日志里没有本模块记录 ⇒ 框架没往桌面进程注入过）";
        }
        return r.replace('\n', ' ');
    }

    /**
     * 只读：从配置库副本读出本模块的真实状态。
     *
     * <p>LSPosed 2.x 的开关就是 {@code modules.enabled}，作用域行靠 {@code mid} 关联。
     * 直接把三个数字（enabled / mid / 作用域行数）报出来，界面不用再猜。
     */
    static String enabledState(String target) {
        if (!Diag.suAvailable()) {
            return "未知（无 root，读不到配置库）";
        }
        String path = "/data/local/tmp/llb_ro_" + android.os.Process.myPid() + ".db";
        String r = Diag.su("cp -f '" + LSPD_DB + "' '" + path + "' && chmod 666 '" + path
                + "' && echo OK");
        if (!r.contains("OK")) {
            return "未知（配置库读取失败）";
        }
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY);
            List<String> mcols = columns(db, "modules");
            String pkgCol = pick(mcols, "module_pkg_name", "module", "package_name", "pkg");
            String enCol = pick(mcols, "enabled", "enable");
            String midCol = mcols.contains("mid") ? "mid" : null;
            if (pkgCol == null || enCol == null) {
                return (isEnabled(db) ? "已启用 ✓" : "未启用 ✗") + "（表结构："
                        + (mcols == null ? "?" : mcols.toString()) + "）";
            }
            Cursor cu = null;
            int enabled = -1;
            long mid = -1;
            try {
                cu = db.rawQuery("SELECT " + enCol + (midCol != null ? "," + midCol : "")
                                + " FROM modules WHERE " + pkgCol + "=?",
                        new String[]{Const.MODULE_PKG});
                if (cu.moveToFirst()) {
                    enabled = cu.getInt(0);
                    mid = midCol != null ? cu.getLong(1) : -1;
                }
            } finally {
                if (cu != null) {
                    cu.close();
                }
            }
            if (enabled < 0) {
                return "未注册（modules 表里没有本模块）";
            }
            int scopeRows = -1;
            if (mid > 0 && tables(db).contains("scope")) {
                List<String> scols = columns(db, "scope");
                String key = scols.contains("mid") ? "mid" : pick(scols, "module_pkg_name");
                String pkgc = pick(scols, "app_pkg_name", "package_name", "pkg");
                if (key != null && pkgc != null) {
                    scopeRows = count(db, "SELECT COUNT(*) FROM scope WHERE " + key
                                    + "=? AND " + pkgc + "=?",
                            new String[]{String.valueOf(mid), target});
                }
            }
            String tail = "（mid=" + mid + (scopeRows >= 0 ? "，作用域行=" + scopeRows : "") + "）";
            return enabled == 1
                    ? "已启用 ✓ enabled=1" + tail
                    : "未启用 ✗ enabled=0" + tail + " —— 通知栏批准或备用方案都能开";
        } catch (Throwable t) {
            return "未知（" + t.getClass().getSimpleName() + "）";
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
            Diag.su("rm -f '" + path + "'");
        }
    }

    /** 备用路径：root 直改（启用 + 作用域），写完回读校验。 */
    private static String rootGrant(Context c, String target) {
        ensure();
        if (!Diag.suAvailable()) {
            return "拿不到 root，无法使用备用方案。";
        }
        return grantViaRoot(c, target) + "\n桌面进程：" + injected(target);
    }

    /**
     * 读桌面进程里的心跳文件（需要 root）。
     *
     * <p>{@code Bridge.install()} 每次成功注册广播接收器都会写一行
     * {@code <桌面 files>/llb_bridge_ready}。它比广播回包可靠得多：文件在、时间新，
     * 就说明模块真的进了桌面进程 —— 广播被 ROM 拦下来时也能据此判定「已激活」。
     */
    static String heartbeatFile(String pkg) {
        if (!Diag.suAvailable()) {
            return "未知（无 root）";
        }
        String cmd = "for f in /data/user_de/0/" + pkg + "/files/llb_bridge_ready"
                + " /data/user/0/" + pkg + "/files/llb_bridge_ready; do "
                + "if [ -f $f ]; then echo -n 'FOUND '; cat $f; echo; fi; done";
        String r = Diag.su(cmd).trim();
        if (r.isEmpty()) {
            return "无（桌面进程里没有心跳 ⇒ 模块没注入过）";
        }
        return "✅ 有 · " + r.replace('\n', ' ');
    }

    /**
     * 通过框架服务看「桌面进程有没有真的挂上模块」。
     *
     * <p>{@code getRunningTargets()} 只有 service API 102 才有，而我们编译用的是 101 的
     * jar（兼容老框架），所以这里走反射：没有就当未知，不崩。
     */
    static String injected(String target) {
        XposedService s = sService;
        if (s == null) {
            return "未知（框架服务未连接）";
        }
        try {
            Object list = s.getClass().getMethod("getRunningTargets").invoke(s);
            if (!(list instanceof java.util.List) || ((java.util.List<?>) list).isEmpty()) {
                return "未注入（框架说当前没有已挂载的进程）";
            }
            StringBuilder sb = new StringBuilder();
            for (Object t : (java.util.List<?>) list) {
                String n = str(t, "getProcessName");
                String pid = str(t, "getPid");
                if (n != null && n.startsWith(target)) {
                    return "✅ 已注入 " + n + " pid=" + pid;
                }
                sb.append(n).append('(').append(pid).append(") ");
            }
            return "未注入（已挂载： " + sb.toString().trim() + "）";
        } catch (Throwable t) {
            return "未知（该 LSPosed 不提供进程列表）";
        }
    }

    private static String str(Object o, String method) {
        try {
            Object v = o.getClass().getMethod(method).invoke(o);
            return v == null ? "?" : String.valueOf(v);
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 实测一次「桌面进程能否回包」—— 比任何推断都直接。
     * 会在 timeout 内等 ACTION_RESULT 回执。
     */
    static String ping(Context c, final String target, long timeoutMs) {
        final Object lock = new Object();
        final boolean[] got = {false};
        final long[] at = {0};
        final String[] msgHolder = {null};
        android.content.BroadcastReceiver rx = new android.content.BroadcastReceiver() {
            @Override
            public void onReceive(android.content.Context ctx, android.content.Intent intent) {
                synchronized (lock) {
                    got[0] = true;
                    at[0] = System.currentTimeMillis();
                    msgHolder[0] = intent.getStringExtra(Const.EX_MSG);
                    lock.notifyAll();
                }
            }
        };
        long t0 = System.currentTimeMillis();
        try {
            registerResultReceiver(c, rx);
            android.content.Intent i = new android.content.Intent(Const.ACTION_INFO);
            i.putExtra(Const.EX_TOKEN, "ping-" + t0);
            i.putExtra(Const.EX_OP, Const.OP_INFO);
            i.setPackage(target);
            i.addFlags(android.content.Intent.FLAG_RECEIVER_FOREGROUND);
            c.sendBroadcast(i);
            synchronized (lock) {
                if (!got[0]) {
                    lock.wait(timeoutMs);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                c.unregisterReceiver(rx);
            } catch (Throwable ignored) {
            }
        }
        synchronized (lock) {
            if (!got[0]) {
                return "无回包（" + timeoutMs + " ms）";
            }
            return "回包 " + (at[0] - t0) + " ms" + (msgHolder[0] == null ? "" : "（" + msgHolder[0] + "）");
        }
    }

    private static void registerResultReceiver(Context c, android.content.BroadcastReceiver rx) {
        // 回执广播由桌面进程发出，Android 13+ 动态注册必须显式 EXPORTED
        Bridge.registerExportedReceiver(c, rx, new android.content.IntentFilter(Const.ACTION_RESULT));
    }

    /** 走框架服务申请，成功后返回说明；失败返回 null。 */
    /**
     * 发一次作用域申请，立刻返回（不等结果）。
     *
     * <p>LSPosed 收到后做两件事：先立刻回调 {@code onScopeRequestPrompted}（我们的接口里没有
     * 这个方法，所以只看后两个），再往通知栏发一条通知；用户点「允许」才回调
     * {@code onScopeRequestApproved}。等它就意味着界面要卡到用户去点通知，不能等。
     */
    private static String fireScopeRequest(final XposedService s, final String target) {
        final List<String> ask = new ArrayList<>();
        ask.add(target);
        s.requestScope(ask, new XposedService.OnScopeEventListener() {
            @Override
            public void onScopeRequestApproved(final List<String> approved) {
                UiLog.log("✅ 框架已批准作用域：" + approved + "（模块开关应已同时打开）");
            }

            @Override
            public void onScopeRequestFailed(final String message) {
                UiLog.log("✗ 作用域申请未被批准：" + message
                        + "（可能点了「不再询问」，用设置里的备用 root 方案）");
            }
        });
        return "已向 LSPosed 发出作用域申请（通知栏里确认）";
    }

    private static boolean containsIgnoreCase(List<String> list, String v) {
        for (String s : list) {
            if (s != null && s.equalsIgnoreCase(v)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ root 直改

    /**
     * 直接改 LSPosed 配置库（root）。全程在私有目录里操作，
     * 只在最后一步把文件拷回去，失败会还原备份。
     */
    private static String grantViaRoot(Context c, String target) {
        StringBuilder sb = new StringBuilder();
        if (!Diag.suAvailable()) {
            return sb + "❌ 拿不到 root，无法直改配置库。\n"
                    + "请先在 KernelSU / Magisk 里给本 App 授权，再用上面的框架服务方式申请。";
        }
        String probe = Diag.su("ls -l '" + LSPD_DB + "' 2>&1").trim();
        if (probe.isEmpty() || probe.contains("No such file")) {
            return sb + "❌ 找不到 LSPosed 配置库：" + LSPD_DB + "\n"
                    + "可能不是 LSPosed（或换了存储位置），请在管理器里手动勾作用域。";
        }
        sb.append("配置库：").append(probe).append('\n');

        String work = c.getFilesDir().getAbsolutePath() + "/lspd";
        String name = "work.db";
        try {
            // 目录必须对本 App 可写：SQLite 写库时要在同目录建 -journal / -wal，
            // 目录不可写就会抛 SQLiteReadOnlyDatabaseException（"attempt to write a readonly database"）。
            Diag.su("rm -rf '" + work + "' && mkdir -p '" + work + "' && chmod 777 '" + work + "'");
            // 连 -wal / -shm 一起拷（有 WAL 时只拷主库会丢最新内容）
            String cp = Diag.su("cd '" + work + "' && cp -f '" + LSPD_DB + "' " + name
                    + " ; [ -f '" + LSPD_DB + "-wal' ] && cp -f '" + LSPD_DB + "-wal' " + name + "-wal ; "
                    + "[ -f '" + LSPD_DB + "-shm' ] && cp -f '" + LSPD_DB + "-shm' " + name + "-shm ; "
                    + "chmod 666 '" + work + "'/* ; ls '" + work + "'").trim();
            if (!new File(work, name).exists()) {
                return sb + "❌ 拷贝配置库失败：" + cp;
            }
            sb.append("已拷到私有目录：").append(cp.replace('\n', ' ')).append('\n');

            // root 拷过来的文件属主是 root、且可能带着 WAL/journal 遗留；
            // 这里让 App 自己再复制一份（属主变成 App），彻底避开「只读库」这种坑。
            File raw = new File(work, name);
            File own = new File(work, name + ".own");
            if (copyViaJava(raw, own)) {
                File dst = new File(work, name);
                if (dst.delete() && own.renameTo(dst)) {
                    sb.append("已转为 App 属主副本（可写）\n");
                } else {
                    sb.append("⚠️ 转属主副本失败，继续尝试直接写\n");
                }
            }
            Diag.su("rm -f '" + work + "/" + name + "-journal' '" + work + "/" + name
                    + "-wal' '" + work + "/" + name + "-shm'");

            String owner = Diag.su("stat -c '%U:%G %a' '" + LSPD_DB + "' 2>/dev/null").trim();
            sb.append("原属主/权限：").append(owner.isEmpty() ? "?" : owner).append('\n');

            // 备份到配置目录 + Download（两份）
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String bakInPlace = LSPD_DB + ".llb_bak_" + stamp;
            String bakDownload = "/storage/emulated/0/Download/llb_lspd_modules_config_" + stamp + ".db";
            Diag.su("cp -f '" + LSPD_DB + "' '" + bakInPlace + "' && chmod 600 '" + bakInPlace + "'");
            Diag.su("mkdir -p /storage/emulated/0/Download && cp -f '" + LSPD_DB + "' '"
                    + bakDownload + "' && chmod 644 '" + bakDownload + "'");
            sb.append("已备份：").append(bakInPlace).append("\n        ").append(bakDownload).append('\n');
            UiLog.log("🛟 LSPosed 配置已备份：" + bakInPlace);

            // 关键：写库前把守护进程「暂停」（SIGSTOP）。
            // 不然它可能拿内存里的旧配置把我们写进去的 enabled=1 覆盖回去 ——
            // 这就是「只勾了作用域、模块开关没打开」的根因之一：
            // 作用域行能让它读到，但 enabled 被它写回了 0。
            String pause = Diag.su("p=$(pidof lspd); if [ -n \"$p\" ]; then kill -19 $p"
                    + " && echo PAUSED:$p; else echo NOPID; fi").trim();
            sb.append("暂停守护进程：").append(pause).append('\n');

            // 改库
            String changed = modify(c, new File(work, name), target);
            sb.append(changed).append('\n');
            if (changed.startsWith("✗") || changed.startsWith("❌")) {
                return sb.toString();
            }

            // 拷回
            String put = Diag.su("cp -f '" + work + "/" + name + "' '" + LSPD_DB + "'"
                    + " && rm -f '" + LSPD_DB + "-wal' '" + LSPD_DB + "-shm'"
                    + " && chown " + (owner.isEmpty() ? "root:root" : owner.split(" ")[0])
                    + " '" + LSPD_DB + "'"
                    + " && chmod " + (owner.split(" ").length > 1 ? owner.split(" ")[1] : "660")
                    + " '" + LSPD_DB + "'"
                    + " && (restorecon '" + LSPD_DB + "' 2>/dev/null; true)"
                    + " && touch '/data/adb/lspd/config' 2>/dev/null; echo PUT_OK").trim();
            if (!put.contains("PUT_OK")) {
                Diag.su("p=$(pidof lspd); [ -n \"$p\" ] && kill -18 $p; true");
                sb.append("❌ 拷回失败：").append(put).append('\n')
                        .append("已尝试还原：")
                        .append(Diag.su("cp -f '" + bakInPlace + "' '" + LSPD_DB + "' && echo RESTORED").trim());
                return sb.toString();
            }
            // 回读校验
            String back = Diag.su("cp -f '" + LSPD_DB + "' '" + work + "/check.db' && chmod 666 '" + work
                    + "/check.db' >/dev/null 2>&1; echo OK").trim();
            String verify = back.contains("OK") ? verifyScope(new File(work, "check.db"), target) : "（无法回读校验）";
            sb.append("回读校验：").append(verify).append('\n');
            boolean nowOn = false;
            SQLiteDatabase chk = openRead(new File(work, "check.db"));
            if (back.contains("OK") && chk != null) {
                try {
                    nowOn = isEnabled(chk);
                } finally {
                    try {
                        chk.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            sb.append(nowOn ? "模块开关：已启用 ✓（配置库里 enabled=1）\n"
                    : "模块开关：仍未启用 ✗（配置库里 enabled 还是 0）\n");
            Diag.su("p=$(pidof lspd); [ -n \"$p\" ] && kill -18 $p; true");
            Diag.su("rm -rf '" + work + "'");

            sb.append("\n改完必须重启手机才彻底生效（守护进程也会重新读库）。\n")
                    .append("备份：").append(bakInPlace);
            return sb.toString();
        } catch (Throwable t) {
            Diag.su("rm -rf '" + work + "'");
            return sb + "❌ root 直改失败：" + t;
        }
    }

    /**
     * 往私有副本里写「注册 + 启用 + 作用域」。
     *
     * <p>真实表结构（LSPosed 1.9.x 实测，2026-12 RMX3888 / Android 16）：
     * <pre>
     * modules        (module_pkg_name PK, apk_path)
     * modules_state  (module_pkg_name, user_id, enabled, scope_request_blocked, PK(module_pkg_name,user_id))
     * scope          (module_pkg_name, app_pkg_name, user_id, PK(三者))
     * </pre>
     * 老版本把 enabled 直接放在 modules 里 —— 所以这里**不写死表名**：
     * 谁有「模块名列 + enabled 列」就当启用表用。1.4.0 就是因为写死了
     * {@code modules.enabled} 才导致「作用域写了但模块仍是关闭状态」。
     */
    /**
     * 按 LSPosed 真实表结构写库。
     *
     * <p>LSPosed 2.x 的建表语句（官方 ConfigManager 里就这么写的）：
     * <pre>
     * modules(mid INTEGER PRIMARY KEY AUTOINCREMENT,
     *         module_pkg_name TEXT NOT NULL UNIQUE,
     *         apk_path TEXT NOT NULL,
     *         enabled BOOLEAN DEFAULT 0)
     * scope(mid INTEGER, app_pkg_name TEXT, user_id INTEGER,
     *       PRIMARY KEY(mid, app_pkg_name, user_id),
     *       FOREIGN KEY(mid) REFERENCES modules(mid))
     * </pre>
     *
     * <p>所以真正的「模块开关」是 <b>modules.enabled</b>，作用域行的链接列是
     * <b>数字 mid</b>，不是包名。以前这里往 scope.mid 塞包名字符串、又去找一个并不存在的
     * modules_state 表 —— 表现就是「作用域勾上了、开关没打开」。
     * 现在：先拿本模块的 mid，再 modules.enabled=1，再按 mid 补 scope 行。
     */
    private static String modify(Context c, File dbFile, String target) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE);
            final String pkg = Const.MODULE_PKG;
            final String apk = c.getApplicationInfo().sourceDir;
            final int userId = android.os.Process.myUid() / 100000;

            List<String> tables = tables(db);
            StringBuilder sb = new StringBuilder();
            sb.append("库内表：").append(tables).append('\n');
            if (!tables.contains("modules")) {
                return "❌ 这不是 LSPosed 配置库（没有 modules 表），已放弃写入";
            }

            // ---------- 1) modules：注册/刷新本模块 ----------
            List<String> mcols = columns(db, "modules");
            String pkgCol = pick(mcols, "module_pkg_name", "module", "package_name", "pkg");
            String apkCol = pick(mcols, "apk_path", "path", "apk");
            if (pkgCol == null) {
                return "❌ modules 表里找不到模块名列（" + mcols + "），已放弃写入";
            }
            long mid = moduleId(db, pkgCol, "mid", pkg);
            android.content.ContentValues mcv = new android.content.ContentValues();
            mcv.put(pkgCol, pkg);
            if (apkCol != null) {
                mcv.put(apkCol, apk);
            }
            if (mid > 0) {
                db.update("modules", mcv, pkgCol + "=?", new String[]{pkg});
                sb.append("modules：已有记录 mid=").append(mid).append("，已刷新 apk_path\n");
            } else {
                long id = db.insertWithOnConflict("modules", null, mcv, SQLiteDatabase.CONFLICT_IGNORE);
                mid = id > 0 ? id : moduleId(db, pkgCol, "mid", pkg);
                sb.append("modules：已注册本模块 mid=").append(mid).append('\n');
            }

            // ---------- 2) 开关：modules.enabled（官方就是这么存的） ----------
            boolean enabledAny = false;
            if (pick(mcols, "enabled", "enable") != null) {
                android.content.ContentValues ev = new android.content.ContentValues();
                ev.put(pick(mcols, "enabled", "enable"), 1);
                int n = db.update("modules", ev, pkgCol + "=?", new String[]{pkg});
                enabledAny = n > 0;
                sb.append("modules.enabled=1（影响 ").append(n).append(" 行）\n");
            }
            // 少数分支版本另有按用户存的启用表，一起置 1
            for (String t : tables) {
                if ("modules".equals(t)) {
                    continue;
                }
                List<String> cols = columns(db, t);
                String k = pick(cols, "module_pkg_name", "module", "package_name");
                String en = pick(cols, "enabled", "enable");
                if (k == null || en == null) {
                    continue;
                }
                android.content.ContentValues ev = new android.content.ContentValues();
                ev.put(en, 1);
                String blockCol = pick(cols, "scope_request_blocked");
                if (blockCol != null) {
                    ev.put(blockCol, 0);
                }
                int n = db.update(t, ev, k + "=?", new String[]{pkg});
                if (n > 0) {
                    enabledAny = true;
                    sb.append(t).append(".").append(en).append("=1（影响 ").append(n).append(" 行）\n");
                }
            }
            // 顺手清掉「不再询问」标记，否则框架会直接拒绝作用域申请
            for (String t : tables) {
                List<String> cols = columns(db, t);
                String blockCol = pick(cols, "scope_request_blocked");
                String k = pick(cols, "module_pkg_name", "module", "package_name");
                if (blockCol != null && k != null) {
                    android.content.ContentValues bv = new android.content.ContentValues();
                    bv.put(blockCol, 0);
                    int n = db.update(t, bv, k + "=?", new String[]{pkg});
                    if (n > 0) {
                        sb.append(t).append(".scope_request_blocked=0（清掉「不再询问」）\n");
                    }
                }
            }
            if (!enabledAny) {
                sb.append("⚠️ 没有可写的启用列（表结构：").append(mcols).append("）\n");
            }

            // ---------- 3) scope：按 mid（或包名）补桌面行 ----------
            List<String> scols = columns(db, "scope");
            String sKey = pick(scols, "module_pkg_name", "mid", "module", "module_pkg");
            String sPkg = pick(scols, "app_pkg_name", "package_name", "pkg_name", "pkg", "app_pkg");
            String sUser = pick(scols, "user_id", "user", "userId");
            if (sKey == null || sPkg == null) {
                return sb + "❌ scope 表结构不认识（列：" + scols + "），已放弃写入";
            }
            boolean keyIsMid = "mid".equalsIgnoreCase(sKey);
            long keyVal = keyIsMid ? mid : 0;
            if (keyIsMid && mid <= 0) {
                return sb + "❌ 拿不到本模块的 mid，拒绝写 scope（否则会写坏外键）";
            }
            boolean dup = count(db, "SELECT COUNT(*) FROM scope WHERE "
                    + (keyIsMid ? "mid=?" : sKey + "=?")
                    + " AND " + sPkg + "=? AND " + (sUser == null ? "1=1" : sUser + "=?"),
                    keyIsMid
                            ? (sUser == null ? new String[]{String.valueOf(keyVal), target}
                            : new String[]{String.valueOf(keyVal), target, String.valueOf(userId)})
                            : (sUser == null ? new String[]{pkg, target}
                            : new String[]{pkg, target, String.valueOf(userId)})) > 0;
            if (dup) {
                sb.append("scope：已有 「").append(target).append("」\n");
            } else {
                android.content.ContentValues scv = new android.content.ContentValues();
                if (keyIsMid) {
                    scv.put(sKey, keyVal);
                } else {
                    scv.put(sKey, pkg);
                }
                scv.put(sPkg, target);
                if (sUser != null) {
                    scv.put(sUser, userId);
                }
                db.insertWithOnConflict("scope", null, scv, SQLiteDatabase.CONFLICT_IGNORE);
                sb.append("scope：已写入 「").append(target).append("」（").append(sKey)
                        .append("=").append(keyIsMid ? String.valueOf(keyVal) : pkg).append("）\n");
            }
            return sb.toString();
        } catch (Throwable t) {
            return "❌ 写库异常：" + t;
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 取本模块在 modules 表里的数字主键（mid）；没有就返回 -1。 */
    private static long moduleId(SQLiteDatabase db, String pkgCol, String midCol, String pkg) {
        Cursor cu = null;
        try {
            boolean hasMid = columns(db, "modules").contains(midCol);
            if (!hasMid) {
                return -1;
            }
            cu = db.rawQuery("SELECT " + midCol + " FROM modules WHERE " + pkgCol + "=?",
                    new String[]{pkg});
            if (cu.moveToFirst()) {
                return cu.getLong(0);
            }
        } catch (Throwable ignored) {
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return -1;
    }

    private static int rowCount(SQLiteDatabase db, String table, String keyCol, String mid) {
        return count(db, "SELECT COUNT(*) FROM \"" + table + "\" WHERE " + keyCol + "=?", new String[]{mid});
    }

    private static int rowCountUser(SQLiteDatabase db, String table, String keyCol, String mid,
                                    String userCol, int user) {
        return count(db, "SELECT COUNT(*) FROM \"" + table + "\" WHERE " + keyCol + "=? AND "
                + userCol + "=?", new String[]{mid, String.valueOf(user)});
    }

    private static int count(SQLiteDatabase db, String sql, String[] args) {
        Cursor cu = null;
        try {
            cu = db.rawQuery(sql, args);
            return cu.moveToFirst() ? cu.getInt(0) : 0;
        } catch (Throwable t) {
            return 0;
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
    }

    /** 该模块在启用表里已经存在的 user_id 列表。 */
    private static List<Integer> userIds(SQLiteDatabase db, String table, String keyCol,
                                         String mid, String userCol) {
        List<Integer> out = new ArrayList<>();
        Cursor cu = null;
        try {
            cu = db.rawQuery("SELECT " + userCol + " FROM \"" + table + "\" WHERE " + keyCol + "=?",
                    new String[]{mid});
            while (cu.moveToNext()) {
                out.add(cu.getInt(0));
            }
        } catch (Throwable ignored) {
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return out;
    }

    private static String verifyScope(File f, String target) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
            List<String> scols = columns(db, "scope");
            String sMid = pick(scols, "mid", "module", "module_pkg_name", "module_pkg");
            String sPkg = pick(scols, "app_pkg_name", "package_name", "pkg_name", "pkg", "app_pkg");
            if (sMid == null || sPkg == null) {
                return "表结构不认识";
            }
            boolean has = hasScopeRow(db, sMid, sPkg, Const.MODULE_PKG, target);
            boolean on = isEnabled(db);
            return (has ? "作用域 ✓" : "作用域 ✗") + " / " + (on ? "已启用 ✓" : "未启用 ✗");
        } catch (Throwable t) {
            return "读取失败：" + t;
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 回读：本模块在启用表里是不是 enabled=1。 */
    private static boolean isEnabled(SQLiteDatabase db) {
        for (String t : tables(db)) {
            List<String> cols = columns(db, t);
            String k = pick(cols, "module_pkg_name", "mid", "module", "package_name");
            String en = pick(cols, "enabled", "enable");
            if (k == null || en == null) {
                continue;
            }
            Cursor cu = null;
            try {
                cu = db.rawQuery("SELECT " + en + " FROM \"" + t + "\" WHERE " + k + "=?",
                        new String[]{Const.MODULE_PKG});
                while (cu.moveToNext()) {
                    if (cu.getInt(0) == 1) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (cu != null) {
                    cu.close();
                }
            }
        }
        return false;
    }

    private static boolean hasScopeRow(SQLiteDatabase db, String midCol, String pkgCol,
                                       String mid, String target) {
        Cursor cu = null;
        try {
            cu = db.rawQuery("SELECT 1 FROM scope WHERE " + midCol + "=? AND " + pkgCol + "=? LIMIT 1",
                    new String[]{mid, target});
            return cu.moveToFirst();
        } catch (Throwable t) {
            return false;
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
    }

    private static List<String> tables(SQLiteDatabase db) {
        List<String> out = new ArrayList<>();
        Cursor cu = null;
        try {
            cu = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
            while (cu.moveToNext()) {
                String n = cu.getString(0);
                if (n != null && !n.startsWith("sqlite_")) {
                    out.add(n);
                }
            }
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return out;
    }

    private static List<String> columns(SQLiteDatabase db, String table) {
        List<String> out = new ArrayList<>();
        Cursor cu = null;
        try {
            cu = db.rawQuery("PRAGMA table_info(\"" + table + "\")", null);
            while (cu.moveToNext()) {
                out.add(cu.getString(cu.getColumnIndexOrThrow("name")));
            }
        } finally {
            if (cu != null) {
                cu.close();
            }
        }
        return out;
    }

    private static String pick(List<String> cols, String... candidates) {
        for (String cand : candidates) {
            for (String col : cols) {
                if (col.equalsIgnoreCase(cand)) {
                    return col;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ 备用

    /** 把配置库备份拷回原处（万一写坏了用）。 */
    static String restoreLatestBackup() {
        String ls = Diag.su("ls -t /data/adb/lspd/config/modules_config.db.llb_bak_* 2>/dev/null | head -1").trim();
        if (ls.isEmpty()) {
            return "没有找到备份";
        }
        String r = Diag.su("cp -f '" + ls + "' '" + LSPD_DB + "' && rm -f '" + LSPD_DB
                + "-wal' '" + LSPD_DB + "-shm' && echo OK").trim();
        return r.contains("OK") ? "已从 " + ls + " 还原" : "还原失败：" + r;
    }

    /** 读一次作用域（用于诊断文本，失败返回空表）。 */
    static List<String> currentScope() {
        XposedService s = sService;
        if (s == null) {
            return new ArrayList<>();
        }
        try {
            List<String> l = s.getScope();
            return l == null ? new ArrayList<String>() : l;
        } catch (Throwable t) {
            return new ArrayList<>();
        }
    }

    /** 供诊断用：把当前作用域写进一段文本。 */
    static String scopeSummary() {
        XposedService s = sService;
        if (s == null) {
            return "框架服务未连接（无法读取作用域；用 root 直读配置库的方式见下）";
        }
        try {
            return s.getScope().toString();
        } catch (Throwable t) {
            return "读取失败：" + t;
        }
    }

    /** 未被使用但保留：把文件拷进私有目录的小工具（部分机型 su 输出被裁剪时用）。 */
    private static boolean copyViaJava(File src, File dst) {
        FileInputStream in = null;
        FileOutputStream out = null;
        try {
            in = new FileInputStream(src);
            out = new FileOutputStream(dst);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                if (in != null) {
                    in.close();
                }
                if (out != null) {
                    out.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
