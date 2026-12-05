package com.su.launcherlayout;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 一键诊断：把「适配一台新机型需要知道的一切」收集成一份纯文本。
 *
 * <p>关键点：**即使模块没注入、广播全无响应也能用** —— 因为所有需要特权的读取
 * 都是走 root 把文件拷到本 App 私有目录、再用 App 自己的 SQLite 打开，
 * 不依赖桌面进程里的桥。
 *
 * <p>收集内容：
 * <ol>
 *   <li>系统 / ROM / 内核 / SELinux / root 方案；</li>
 *   <li>系统认的桌面包名、所有能当桌面的包、桌面包是否安装；</li>
 *   <li>桌面 databases 目录清单；每个库的表名 + 列名 + 行数（识别条目表用）；</li>
 *   <li>LSPosed 配置库：模块是否启用、作用域勾了哪些包（这是「注入了没」的铁证）；</li>
 *   <li>模块自身的安装信息与 logcat 里本模块的日志尾巴。</li>
 * </ol>
 */
final class Diag {

    private Diag() {
    }

    private static final String[] KNOWN_LAUNCHERS = Const.TARGET_PKGS;

    /** 生成诊断文本（耗时，务必在后台线程调用）。 */
    static String collect(Context c) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("== LauncherLayoutBackup 诊断报告 ==\n");
        sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(new Date())).append('\n');

        // ---------- 1. 设备 ----------
        sb.append("\n---- 设备 ----\n");
        sb.append("厂商/型号: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("设备代号: ").append(Build.DEVICE).append(" / 产品: ").append(Build.PRODUCT).append('\n');
        sb.append("系统: Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ROM: ").append(Build.DISPLAY).append('\n');
        sb.append("指纹: ").append(Build.FINGERPRINT).append('\n');
        sb.append("ABI: ").append(Build.SUPPORTED_ABIS == null ? "?" : Build.SUPPORTED_ABIS[0]).append('\n');
        sb.append("SELinux: ").append(sh("getenforce").trim()).append('\n');
        sb.append("内核: ").append(sh("uname -r").trim()).append('\n');
        sb.append("root: ").append(suAvailable() ? "可用" : "不可用").append('\n');
        String ksu = sh("cat /proc/version 2>/dev/null | grep -o KernelSU").trim();
        if (!ksu.isEmpty()) {
            sb.append("KernelSU: ").append(ksu).append('\n');
        }

        // ---------- 2. 桌面 ----------
        sb.append("\n---- 桌面 ----\n");
        String home = sh("cmd package resolve-activity --brief --user 0 -a android.intent.action.MAIN"
                + " -c android.intent.category.HOME 2>/dev/null | tail -1").trim();
        if (home.isEmpty()) {
            home = su("cmd package resolve-activity --brief --user 0 -a android.intent.action.MAIN"
                    + " -c android.intent.category.HOME 2>/dev/null | tail -1").trim();
        }
        sb.append("系统 HOME 解析: ").append(home.isEmpty() ? "(取不到)" : home).append('\n');
        String[] launchers = Const.installedLaunchers(c);
        sb.append("App 侧看到的桌面候选: ");
        if (launchers.length == 0) {
            sb.append("(空)");
        }
        for (int i = 0; i < launchers.length; i++) {
            sb.append(i == 0 ? "" : ", ").append(launchers[i]);
        }
        sb.append('\n');
        sb.append("模块当前认定的桌面: ").append(Const.resolveTargetPkg(c))
                .append(Const.runtimePkg() == null ? "（推断，未注入）" : "（桌面进程回报，已注入）")
                .append('\n');
        for (String p : KNOWN_LAUNCHERS) {
            if (installed(c, p)) {
                sb.append("  候选已安装: ").append(p)
                        .append(" ").append(versionOf(c, p)).append('\n');
            }
        }
        String tgt = Const.resolveTargetPkg(c);
        String pid = su("pidof " + tgt + " 2>/dev/null || pgrep -f " + tgt + " 2>/dev/null").trim();
        if (pid.isEmpty()) {
            pid = sh("pidof " + tgt).trim();
        }
        sb.append("桌面进程 pid: ").append(pid.isEmpty() ? "(没跑)" : pid).append('\n');
        sb.append("桌面进程列表:\n").append(sh("ps -A | grep -i -E '"
                + joinedLaunchers() + "' | head -20").trim()).append('\n');

        // ---------- 3. 数据库 ----------
        sb.append("\n---- 桌面数据库 ----\n");
        int user = android.os.Process.myUid() / 100000;
        String[] dirs = {
                "/data/user_de/" + user + "/" + tgt + "/databases",
                "/data/user/" + user + "/" + tgt + "/databases",
                "/data/data/" + tgt + "/databases",
        };
        boolean dumpedAny = false;
        for (String d : dirs) {
            String ls = su("ls -l '" + d + "' 2>&1").trim();
            if (ls.isEmpty() || ls.contains("No such file")) {
                continue;
            }
            sb.append("\n[目录] ").append(d).append('\n').append(ls).append('\n');
            // 把每个 .db 拷到私有目录后用 App 的 SQLite 读结构
            String names = su("ls '" + d + "' 2>/dev/null | grep -E '\\.db$'").trim();
            if (names.isEmpty()) {
                continue;
            }
            for (String n : names.split("\n")) {
                n = n.trim();
                if (n.isEmpty()) {
                    continue;
                }
                dumpedAny = true;
                sb.append(dumpDb(c, d, n));
            }
            break; // 同一个库不会同时存在两份，找到一个就够
        }
        if (!dumpedAny) {
            sb.append("(拿不到数据库，可能是 root 未授权)\n");
        }

        // ---------- 4. LSPosed ----------
        sb.append("\n---- LSPosed ----\n");
        String lsLspd = su("ls -l /data/adb/lspd 2>&1").trim();
        sb.append("/data/adb/lspd:\n").append(lsLspd.isEmpty() ? "(无)" : lsLspd).append('\n');
        sb.append("LSPosed 版本: ").append(su(
                "grep -E '^(version|versionCode)=' /data/adb/modules/lsposed/module.prop 2>/dev/null"
                        + " | tr '\\n' ' '").trim()).append('\n');
        sb.append("/data/adb/lspd/modules:\n").append(
                su("ls -l /data/adb/lspd/modules 2>&1 | head -20").trim()).append('\n');
        String cfg = "/data/adb/lspd/config/modules_config.db";
        sb.append(dumpLsposedConfig(c, cfg));

        // ---------- 5. 模块自身 ----------
        sb.append("\n---- 本模块 ----\n");
        sb.append("包名: ").append(Const.MODULE_PKG).append('\n');
        sb.append("版本: ").append(versionOf(c, Const.MODULE_PKG)).append('\n');
        sb.append("APK: ").append(c.getApplicationInfo().sourceDir).append('\n');
        sb.append("注入状态: ").append(Const.runtimePkg() == null
                ? "未注入（桌面进程里没有本模块）"
                : ("已注入 " + Const.runtimePkg())).append('\n');
        sb.append("manager 包: ").append(LsposedHelper.managerPkg(c)).append('\n');
        sb.append("框架服务: ").append(ScopeManager.describe()).append('\n');
        sb.append("作用域(服务): ").append(ScopeManager.scopeSummary()).append('\n');
        sb.append("注入状态(服务): ").append(ScopeManager.injected(tgt)).append('\n');
        // 心跳文件：桌面进程自己写的，不依赖广播 —— 判断「到底注入没」最可靠的一条
        sb.append("心跳文件: ").append(ScopeManager.heartbeatFile(tgt)).append('\n');
        sb.append("模块开关(库): ").append(ScopeManager.enabledState(tgt)).append('\n');
        sb.append("守护日志(LLB): ").append(ScopeManager.daemonLogTail()).append('\n');
        // 实测回包：这是「到底通没通」的唯一硬证据，比任何推断都直接
        sb.append("桌面回包: ").append(ScopeManager.ping(c, tgt, 4000)).append('\n');

        // ---------- 5.5 LSPosed 守护进程日志 ----------
        sb.append("\n---- LSPosed 守护进程日志（最近 60 行）----\n");
        String lspdLog = su("ls -t /data/adb/lspd/log/* 2>/dev/null | head -1").trim();
        if (lspdLog.isEmpty()) {
            sb.append("(没有日志文件)\n");
        } else {
            sb.append("[文件] ").append(lspdLog).append('\n');
            sb.append(su("tail -60 '" + lspdLog + "' 2>&1").trim()).append('\n');
        }

        // ---------- 6. 日志 ----------
        sb.append("\n---- 模块日志（最近 120 行）----\n");
        // -s 过滤 + -t 组合在不同 ROM 上会拿到空结果，改成 grep 全量缓冲
        String log = su("logcat -d -v time 2>/dev/null | grep -aiE 'LLB|LSPosedFramework'"
                + " | tail -200").trim();
        sb.append(log.isEmpty() ? "(无)" : log).append('\n');

        sb.append("\n== 报告结束 ==\n");
        return sb.toString();
    }

    /** 把一份诊断写到 Download，返回文件路径（失败返回 null）。 */
    static String exportToDownload(Context c, String text) {
        try {
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String name = "llb_diag_" + Build.MODEL + "_" + stamp + ".txt";
            String path = "/storage/emulated/0/Download/" + name;
            // 先写私有文件，再用 root 拷过去（模块本身零权限，不能直接写 sdcard）
            File tmp = new File(c.getFilesDir(), "diag.txt");
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(text.getBytes("UTF-8"));
            fos.close();
            String out = su("mkdir -p /storage/emulated/0/Download && cp -f '"
                    + tmp.getAbsolutePath() + "' '" + path + "' && chmod 644 '" + path
                    + "' && echo OK");
            if (!out.contains("OK")) {
                return null;
            }
            return path;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 细分

    private static String dumpDb(Context c, String dir, String name) {
        StringBuilder sb = new StringBuilder();
        sb.append("  · ").append(name);
        String d = c.getFilesDir().getAbsolutePath() + "/diag";
        // 关键：root 拷过来的文件属主是桌面 uid、权限 660，App 直接 open 会 EACCES。
        // 必须 chmod 666 后再用 SQLite 打开（1.4.0 少了这一步，整个表结构全是「读取失败」）。
        String copy = su("mkdir -p '" + d + "' && cp -f '" + dir + "/" + name + "' '" + d
                + "/" + name + "' && chmod 666 '" + d + "/" + name + "' && echo OK");
        if (!copy.contains("OK")) {
            sb.append("  ← 拷贝失败\n");
            return sb.toString();
        }
        SQLiteDatabase db = null;
        try {
            File f = new File(c.getFilesDir().getAbsolutePath() + "/diag/" + name);
            db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            sb.append('\n');
            Cursor t = null;
            try {
                t = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
                while (t.moveToNext()) {
                    String table = t.getString(0);
                    if (table == null || table.startsWith("sqlite_")) {
                        continue;
                    }
                    StringBuilder cols = new StringBuilder();
                    Cursor pc = null;
                    try {
                        pc = db.rawQuery("PRAGMA table_info(\"" + table + "\")", null);
                        while (pc.moveToNext()) {
                            if (cols.length() > 0) {
                                cols.append(", ");
                            }
                            cols.append(pc.getString(pc.getColumnIndexOrThrow("name")));
                        }
                    } finally {
                        if (pc != null) {
                            pc.close();
                        }
                    }
                    long n = -1;
                    Cursor cc = null;
                    try {
                        cc = db.rawQuery("SELECT COUNT(*) FROM \"" + table + "\"", null);
                        if (cc.moveToFirst()) {
                            n = cc.getLong(0);
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        if (cc != null) {
                            cc.close();
                        }
                    }
                    sb.append("     - ").append(table).append(" (").append(n).append(" 行): ")
                            .append(cols).append('\n');
                }
            } finally {
                if (t != null) {
                    t.close();
                }
            }
        } catch (Throwable e) {
            sb.append("  ← 读取失败: ").append(e).append('\n');
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return sb.toString();
    }

    /** LSPosed 的配置库：模块是否启用、作用域里有没有桌面 —— 这是「注入了没」的铁证。 */
    private static String dumpLsposedConfig(Context c, String path) {
        StringBuilder sb = new StringBuilder();
        String copy = su("mkdir -p '" + c.getFilesDir().getAbsolutePath() + "/diag' && cp -f '"
                + path + "' '" + c.getFilesDir().getAbsolutePath() + "/diag/lspd.db'"
                + " && chmod 666 '" + c.getFilesDir().getAbsolutePath() + "/diag/lspd.db' && echo OK");
        if (!copy.contains("OK")) {
            sb.append("配置库: 读取失败（不存在或 root 未授权）\n");
            return sb.toString();
        }
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(
                    new File(c.getFilesDir(), "diag/lspd.db").getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            sb.append("配置库表:\n");
            Cursor t = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
            StringBuilder tables = new StringBuilder();
            while (t.moveToNext()) {
                tables.append(t.getString(0)).append(' ');
            }
            t.close();
            sb.append("  ").append(tables).append('\n');

            // modules 表：本模块是否启用
            Cursor m = null;
            try {
                m = db.rawQuery("SELECT * FROM modules", null);
                String[] cn = m.getColumnNames();
                while (m.moveToNext()) {
                    StringBuilder line = new StringBuilder();
                    for (int i = 0; i < cn.length; i++) {
                        line.append(cn[i]).append('=');
                        try {
                            line.append(m.getString(i));
                        } catch (Throwable ignored) {
                            line.append('?');
                        }
                        line.append(' ');
                    }
                    sb.append("  [modules] ").append(line).append('\n');
                }
            } catch (Throwable ignored) {
            } finally {
                if (m != null) {
                    m.close();
                }
            }
            // scope 表：作用域勾了哪些包
            Cursor s = null;
            try {
                s = db.rawQuery("SELECT * FROM scope", null);
                String[] cn = s.getColumnNames();
                while (s.moveToNext()) {
                    StringBuilder line = new StringBuilder();
                    for (int i = 0; i < cn.length; i++) {
                        line.append(cn[i]).append('=');
                        try {
                            line.append(s.getString(i));
                        } catch (Throwable ignored) {
                            line.append('?');
                        }
                        line.append(' ');
                    }
                    sb.append("  [scope] ").append(line).append('\n');
                }
            } catch (Throwable ignored) {
            } finally {
                if (s != null) {
                    s.close();
                }
            }
            sb.append("\n  ⇒ 本模块登记: ").append(selfCheck(db)).append('\n');
        } catch (Throwable e) {
            sb.append("配置库读取失败: ").append(e).append('\n');
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Throwable ignored) {
                }
            }
            su("rm -rf '" + c.getFilesDir().getAbsolutePath() + "/diag'");
        }
        return sb.toString();
    }

    /**
     * 一句话结论：LSPosed 里本模块「登记了吗 / 开没开 / 作用域里有桌面吗」。
     * 这三件事就是注入失败的全部常见原因，别再让人翻表。
     */
    private static String selfCheck(SQLiteDatabase db) {
        StringBuilder sb = new StringBuilder();
        String mid = Const.MODULE_PKG;
        int reg = 0;
        try {
            Cursor cu = db.rawQuery("SELECT COUNT(*) FROM modules WHERE module_pkg_name=?",
                    new String[]{mid});
            if (cu.moveToFirst()) {
                reg = cu.getInt(0);
            }
            cu.close();
        } catch (Throwable ignored) {
        }
        sb.append(reg > 0 ? "已登记" : "未登记（LSPosed 根本不认识本模块）");

        boolean sawEnabledCol = false;
        boolean on = false;
        try {
            Cursor t = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null);
            java.util.List<String> tables = new java.util.ArrayList<>();
            while (t.moveToNext()) {
                tables.add(t.getString(0));
            }
            t.close();
            for (String tab : tables) {
                java.util.List<String> cols = new java.util.ArrayList<>();
                Cursor pc = db.rawQuery("PRAGMA table_info(\"" + tab + "\")", null);
                while (pc.moveToNext()) {
                    cols.add(pc.getString(pc.getColumnIndexOrThrow("name")));
                }
                pc.close();
                if (!cols.contains("module_pkg_name") || !cols.contains("enabled")) {
                    continue;
                }
                sawEnabledCol = true;
                Cursor cu = db.rawQuery("SELECT enabled FROM \"" + tab
                        + "\" WHERE module_pkg_name=?", new String[]{mid});
                while (cu.moveToNext()) {
                    if (cu.getInt(0) == 1) {
                        on = true;
                        sb.append(" · ").append(tab).append("=已启用");
                    } else {
                        sb.append(" · ").append(tab).append("=未启用 ← 就是这里");
                    }
                }
                cu.close();
            }
        } catch (Throwable ignored) {
        }
        if (!sawEnabledCol) {
            sb.append(" · 没找到 enabled 列（老版本？）");
        } else if (!on) {
            sb.append(" · 结论：模块开关是关的，注入不可能生效");
        }
        return sb.toString();
    }

    private static String joinedLaunchers() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < KNOWN_LAUNCHERS.length; i++) {
            if (i > 0) {
                sb.append('|');
            }
            sb.append(KNOWN_LAUNCHERS[i]);
        }
        return sb.toString();
    }

    private static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String versionOf(Context c, String pkg) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(pkg, 0);
            return pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable ignored) {
            return "?";
        }
    }

    // ------------------------------------------------------------------ shell

    static boolean suAvailable() {
        return !su("id").trim().isEmpty();
    }

    static String sh(String cmd) {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmd});
            String out = BaseActivity.readAll(p.getInputStream());
            p.waitFor();
            return out;
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String su(String cmd) {
        for (String su : BaseActivity.suCandidates()) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{su, "-c", cmd});
                String out = BaseActivity.readAll(p.getInputStream());
                String err = BaseActivity.readAll(p.getErrorStream());
                int rc = p.waitFor();
                if (rc == 0 || !out.isEmpty()) {
                    return out.isEmpty() ? err : out;
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }
}
