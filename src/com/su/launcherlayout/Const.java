package com.su.launcherlayout;

/** 全局常量。 */
public final class Const {

    private Const() {
    }

    public static final String TAG = "LLB";

    /**
     * 被 hook 的目标桌面。
     *
     * <p><b>不再写死</b>：OPPO / realme / 一加的桌面在不同 ROM 上包名不一样
     * （ColorOS 与 realme UI 大多沿用 {@code com.android.launcher}，但历史上也出现过
     * {@code com.oplus.launcher} / {@code com.coloros.launcher} / {@code com.bbk.launcher2} 等）。
     * 这里保留一个默认值供老代码引用，真正要用的是 {@link #resolveTargetPkg(Context)}
     * 与 {@link #runtimePkg()}。
     */
    public static final String TARGET_PKG = "com.android.launcher";

    /** 已知桌面候选包名：LSPosed 作用域会全部列出，运行时再挑真正是桌面的那个。 */
    public static final String[] TARGET_PKGS = {
            "com.android.launcher",
            "com.oplus.launcher",
            "com.coloros.launcher",
            "com.realme.launcher",
            "com.android.launcher3",
            "com.bbk.launcher2",
            "net.oneplus.launcher",
            "com.oneplus.launcher",
            "com.oppo.launcher",
    };

    /** 桌面进程内记录「我确实跑在哪个包里」——比外部猜的准。 */
    private static volatile String sRuntimePkg;
    /** App 侧解析结果缓存。 */
    private static volatile String sAppResolved;

    /** 桌面进程启动时调用。 */
    static void setRuntimePkg(String pkg) {
        if (pkg != null && !pkg.isEmpty()) {
            sRuntimePkg = pkg;
        }
    }

    /** 当前进程所属桌面包名；不在桌面进程里则为 null。 */
    public static String runtimePkg() {
        return sRuntimePkg;
    }

    /** 是否是「我们的目标桌面」之一。 */
    public static boolean isTargetLauncher(String pkg) {
        if (pkg == null || pkg.isEmpty() || MODULE_PKG.equals(pkg)) {
            return false;
        }
        for (String p : TARGET_PKGS) {
            if (p.equals(pkg)) {
                return true;
            }
        }
        // 兜底：像桌面的包名（xxx.launcher / xxx.home）
        return pkg.endsWith(".launcher") || pkg.endsWith(".home");
    }

    /**
     * App 侧解析「该把广播发给谁」：
     * 1) 桌面进程里记录过的真身最准；
     * 2) 否则问系统「当前默认桌面的包名」；
     * 3) 再否则按候选表找第一个已安装的；
     * 4) 都没有就用默认值。
     */
    public static String resolveTargetPkg(android.content.Context ctx) {
        if (sRuntimePkg != null) {
            return sRuntimePkg;
        }
        if (sAppResolved != null) {
            return sAppResolved;
        }
        String found = null;
        if (ctx != null) {
            try {
                android.content.Intent home = new android.content.Intent(
                        android.content.Intent.ACTION_MAIN);
                home.addCategory(android.content.Intent.CATEGORY_HOME);
                android.content.pm.ResolveInfo ri = ctx.getPackageManager()
                        .resolveActivity(home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
                if (ri != null && ri.activityInfo != null) {
                    String p = ri.activityInfo.packageName;
                    if (p != null && !"android".equals(p) && !MODULE_PKG.equals(p)) {
                        found = p;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (found == null) {
                for (String p : TARGET_PKGS) {
                    try {
                        ctx.getPackageManager().getPackageInfo(p, 0);
                        found = p;
                        break;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (found == null) {
            found = TARGET_PKG;
        }
        sAppResolved = found;
        return found;
    }

    /** 诊断用：当前装了哪些「能当桌面」的包。 */
    public static String[] installedLaunchers(android.content.Context ctx) {
        try {
            android.content.Intent home = new android.content.Intent(
                    android.content.Intent.ACTION_MAIN);
            home.addCategory(android.content.Intent.CATEGORY_HOME);
            java.util.List<android.content.pm.ResolveInfo> list = ctx.getPackageManager()
                    .queryIntentActivities(home, 0);
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
            if (list != null) {
                for (android.content.pm.ResolveInfo ri : list) {
                    if (ri.activityInfo != null && ri.activityInfo.packageName != null) {
                        set.add(ri.activityInfo.packageName);
                    }
                }
            }
            return set.toArray(new String[0]);
        } catch (Throwable t) {
            return new String[0];
        }
    }

    /** 本模块 App 包名。 */
    public static final String MODULE_PKG = "com.su.launcherlayout";

    /** 备份写入的默认目录（桌面进程以自身身份写入共享存储）。可在设置里改。 */
    public static final String PUBLIC_ROOT = "/sdcard/Download";

    /** 备份目录前缀，形如 LauncherLayoutBackup-20261012_060342。 */
    public static final String BACKUP_PREFIX = "LauncherLayoutBackup-";

    /** 模块 App -> 桌面进程。 */
    public static final String ACTION_BACKUP = "com.su.launcherlayout.action.BACKUP";
    public static final String ACTION_RESTORE = "com.su.launcherlayout.action.RESTORE";
    public static final String ACTION_LIST = "com.su.launcherlayout.action.LIST";
    public static final String ACTION_PING = "com.su.launcherlayout.action.PING";
    /** 让桌面进程自杀，由系统自动重新拉起（模块注入生效 / 恢复布局后重载都用它）。 */
    public static final String ACTION_RESTART = "com.su.launcherlayout.action.RESTART";
    /** 查询当前网格 / 当前库名 / 库目录。 */
    public static final String ACTION_INFO = "com.su.launcherlayout.action.INFO";
    /** 列出某个备份目录里所有可恢复的库文件（供用户自由选择）。 */
    public static final String ACTION_FILES = "com.su.launcherlayout.action.FILES";
    /** 读取自动备份设置。 */
    public static final String ACTION_GET_CONFIG = "com.su.launcherlayout.action.GET_CONFIG";
    /** 写入自动备份设置。 */
    public static final String ACTION_SET_CONFIG = "com.su.launcherlayout.action.SET_CONFIG";
    /** 设置备份根目录。 */
    public static final String ACTION_SET_ROOT = "com.su.launcherlayout.action.SET_ROOT";
    /** 设置保留策略 / 鸣谢链接等扩展项。 */
    public static final String ACTION_SET_EXTRA = "com.su.launcherlayout.action.SET_EXTRA";
    /** 一键删除全部备份。 */
    public static final String ACTION_DELETE_ALL = "com.su.launcherlayout.action.DELETE_ALL";
    /** 丢弃隐藏安全备份。 */
    public static final String ACTION_DROP_GHOST = "com.su.launcherlayout.action.DROP_GHOST";
    /** 找回隐藏安全备份（去掉名字前面的点，转成一份正常可见的备份）。 */
    public static final String ACTION_RECOVER_GHOST = "com.su.launcherlayout.action.RECOVER_GHOST";
    /** 列出桌面分组（文件夹）与应用，供分组提取 APK。 */
    public static final String ACTION_GROUPS = "com.su.launcherlayout.action.GROUPS";
    /** 诊断：把桌面数据库的表结构回传（认不出条目表时用）。 */
    public static final String ACTION_SCHEMA = "com.su.launcherlayout.action.SCHEMA";

    /** 桌面进程 -> 模块 App 的回执。 */
    public static final String ACTION_RESULT = "com.su.launcherlayout.action.RESULT";

    public static final String EX_TOKEN = "token";
    public static final String EX_OP = "op";
    public static final String EX_OK = "ok";
    public static final String EX_MSG = "msg";
    public static final String EX_DIR = "dir";
    public static final String EX_ITEMS = "items";
    /** 与 items 平行的网格标注（如 "5×8"），仅备份列表用。 */
    public static final String EX_GRIDS = "grids";
    /** 恢复时用户选定的具体库文件名。 */
    public static final String EX_DBFILE = "dbfile";

    public static final String EX_CFG7 = "cfg7";
    public static final String EX_CFG30 = "cfg30";
    public static final String EX_CFG180 = "cfg180";
    public static final String EX_CFG_SHUTDOWN = "cfgShutdown";
    public static final String EX_CFG_DIGEST = "cfgDigest";
    /** 备份根目录。 */
    public static final String EX_ROOT = "root";
    /** 自动备份最多保留份数（0 = 不限制）。 */
    public static final String EX_KEEP_AUTO = "keepAuto";
    /** 是否显示操作日志面板。 */
    public static final String EX_LOG_ON = "logOn";
    public static final String EX_LINK1_NAME = "l1n";
    public static final String EX_LINK1_URL = "l1u";
    public static final String EX_LINK2_NAME = "l2n";
    public static final String EX_LINK2_URL = "l2u";

    public static final String OP_PING = "ping";
    public static final String OP_BACKUP = "backup";
    public static final String OP_RESTORE = "restore";
    public static final String OP_LIST = "list";
    public static final String OP_RESTART = "restart";
    public static final String OP_INFO = "info";
    public static final String OP_FILES = "files";
    public static final String OP_GET_CONFIG = "getconfig";
    public static final String OP_SET_CONFIG = "setconfig";
    public static final String OP_SET_ROOT = "setroot";
    public static final String OP_SET_EXTRA = "setextra";
    public static final String OP_DELETE_ALL = "deleteall";
    public static final String OP_DROP_GHOST = "dropghost";
    public static final String OP_RECOVER_GHOST = "recoverghost";
    public static final String OP_GROUPS = "groups";
    public static final String OP_SCHEMA = "schema";
}
