package com.su.launcherlayout;

import android.content.Context;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 一键适配信息打包。
 *
 * <p>一台新机型上「功能不生效」，作者需要的东西其实就这几样：
 * 桌面包名、桌面库的真实表结构、LSPosed 的启用/作用域记录、注入状态、日志。
 * 与其让人一条条复制，不如一次全打包成一个 zip 丢到 Download 里。
 *
 * <p>全程走 root 读文件 —— 所以**模块完全没注入也能用**。
 */
final class AdaptExport {

    private AdaptExport() {
    }

    /**
     * 打包并写到 Download，返回 zip 路径；失败返回 null。
     *
     * @param out 可选输出：[0]=失败原因 / 提示，[1]=App 专属外部目录副本路径，[2]=本地 zip 绝对路径
     */
    static String export(Context c, String[] out) {
        File work = new File(c.getFilesDir(), "adapt");
        File zip = null;
        try {
            deleteRec(work);
            if (!work.mkdirs() && !work.exists()) {
                if (out != null) {
                    out[0] = "无法创建临时目录";
                }
                return null;
            }

            // ---------- 1) 报告 ----------
            String report;
            try {
                report = Diag.collect(c);
            } catch (Throwable t) {
                report = "Diag.collect 失败: " + t;
            }
            write(new File(work, "report.txt"), report);

            // ---------- 2) 元信息 ----------
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            StringBuilder meta = new StringBuilder();
            meta.append("== 一键适配信息 ==\n");
            meta.append("生成时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                    .format(new Date())).append('\n');
            meta.append("模块版本: ").append(versionOf(c)).append('\n');
            meta.append("模块包名: ").append(Const.MODULE_PKG).append('\n');
            meta.append("机型: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                    .append(" (").append(Build.DEVICE).append(")\n");
            meta.append("系统: Android ").append(Build.VERSION.RELEASE)
                    .append(" / API ").append(Build.VERSION.SDK_INT)
                    .append(" / ").append(Build.DISPLAY).append('\n');
            meta.append("认定的桌面: ").append(Const.resolveTargetPkg(c)).append('\n');
            meta.append("注入状态: ").append(Const.runtimePkg() == null ? "未注入" : "已注入 " + Const.runtimePkg())
                    .append('\n');
            meta.append("框架服务: ").append(ScopeManager.describe()).append('\n');
            meta.append("作用域(服务读取): ").append(ScopeManager.scopeSummary()).append('\n');
            meta.append("root: ").append(Diag.suAvailable() ? "可用" : "不可用").append('\n');
            meta.append("\n包里有什么：\n");
            meta.append("  report.txt              完整诊断文本（同设置页导出的那份）\n");
            meta.append("  props.txt               getprop 全量\n");
            meta.append("  packages.txt            全部包名 + HOME 解析结果\n");
            meta.append("  ps.txt                  进程列表（桌面进程是否在跑）\n");
            meta.append("  logcat_llb.txt          本模块与 LSPosed 的日志尾巴\n");
            meta.append("  lspd_modules_config.db  LSPosed 配置库原件（模块启用/作用域的铁证）\n");
            meta.append("  launcher_databases/     桌面 databases 目录里的原件（表结构从这儿看）\n");
            write(new File(work, "meta.txt"), meta.toString());

            // ---------- 3) 系统信息 ----------
            write(new File(work, "props.txt"), Diag.sh("getprop"));
            write(new File(work, "packages.txt"),
                    "== HOME 解析 ==\n"
                            + Diag.sh("cmd package resolve-activity --brief -a android.intent.action.MAIN"
                            + " -c android.intent.category.HOME")
                            + "\n== 全部包（含路径）==\n"
                            + Diag.su("pm list packages -f 2>/dev/null")
                            + "\n== 所有能当桌面的包 ==\n"
                            + Diag.sh("cmd package query-activities --brief -a android.intent.action.MAIN"
                            + " -c android.intent.category.HOME 2>/dev/null"));
            write(new File(work, "ps.txt"), Diag.su("ps -A 2>/dev/null | head -400"));
            write(new File(work, "logcat_llb.txt"),
                    Diag.su("logcat -d -t 800 -s LLB:V LSPosed:V AndroidRuntime:E 2>/dev/null | tail -400"));
            write(new File(work, "selinux.txt"),
                    "getenforce: " + Diag.sh("getenforce")
                            + "\nuname: " + Diag.sh("uname -a")
                            + "\nKernelSU: " + Diag.sh("cat /proc/version")
                            + "\n/deny-lists:\n" + Diag.su("ls -l /data/adb 2>&1"));

            // ---------- 4) LSPosed 配置库 ----------
            if (exists(ScopeManager.LSPD_DB)) {
                copyOut(ScopeManager.LSPD_DB, new File(work, "lspd_modules_config.db"));
            } else {
                write(new File(work, "lspd_modules_config.MISSING.txt"),
                        "没找到 " + ScopeManager.LSPD_DB + "\n" + Diag.su("ls -l /data/adb/lspd 2>&1"));
            }

            // ---------- 5) 桌面数据库（一次拷完 + chmod，别一个个来） ----------
            String dir = launcherDbDir(c);
            File dbOut = new File(work, "launcher_databases");
            dbOut.mkdirs();
            String abs = dbOut.getAbsolutePath();
            StringBuilder dbLog = new StringBuilder();
            if (dir != null) {
                // 只要排版库相关：launcher*.db / badge.db 等；跳过 app_icons.db（几十 MB 图标缓存，
                // 而且 1.4.0 就是被它拖到大文件拷贝失败，整个目录只剩一个 app-prediction.db）
                String cpOut = Diag.su("for f in '" + dir + "'/*.db; do "
                        + "echo \"$f\" | grep -qiE 'app_icons|icons_cache' && continue; "
                        + "cp -f \"$f\" '" + abs + "/' 2>/dev/null; done; "
                        + "chmod -R 666 '" + abs + "' 2>/dev/null; chmod 777 '" + abs + "' 2>/dev/null; "
                        + "ls -l '" + abs + "'").trim();
                dbLog.append("目录: ").append(dir).append('\n').append(cpOut);
            } else {
                dbLog.append("没找到桌面数据库目录");
            }
            write(new File(dbOut, "_ls.txt"), dbLog.toString());

            // ---------- 5.5 LSPosed 守护进程日志 / 版本 ----------
            write(new File(work, "lsposed.txt"),
                    "== LSPosed 版本 ==\n"
                            + Diag.su("cat /data/adb/modules/lsposed/module.prop 2>&1")
                            + "\n== /data/adb/lspd ==\n"
                            + Diag.su("ls -l /data/adb/lspd 2>&1")
                            + "\n== /data/adb/lspd/modules ==\n"
                            + Diag.su("ls -l /data/adb/lspd/modules 2>&1 | head -40")
                            + "\n== 守护进程日志 ==\n"
                            + Diag.su("L=$(ls -t /data/adb/lspd/log/* 2>/dev/null | head -3); "
                            + "for f in $L; do echo \"### $f\"; tail -80 \"$f\"; done 2>&1"));

            // ---------- 6) 打 zip ----------
            zip = new File(c.getFilesDir(), "llb_adapt_" + Build.MODEL + "_" + stamp + ".zip");
            zipDir(work, zip);

            // 6.1 一份给文件管理器（App 专属外部目录，免权限）
            String extCopy = null;
            try {
                File extDir = c.getExternalFilesDir(null);
                if (extDir != null) {
                    File dst = new File(extDir, zip.getName());
                    copyFile(zip, dst);
                    extCopy = dst.getAbsolutePath();
                }
            } catch (Throwable ignored) {
            }

            // 6.2 一份到 Download（root）
            String remote = "/storage/emulated/0/Download/" + zip.getName();
            String r = Diag.su("mkdir -p /storage/emulated/0/Download && cp -f '"
                    + zip.getAbsolutePath() + "' '" + remote + "' && chmod 644 '" + remote + "' && echo OK");
            if (!r.contains("OK")) {
                if (out != null) {
                    out[0] = "Download 写入失败，已放在：" + (extCopy != null ? extCopy : zip.getAbsolutePath());
                }
                return extCopy != null ? extCopy : zip.getAbsolutePath();
            }
            if (out != null) {
                if (out.length > 1) {
                    out[1] = extCopy == null ? "" : extCopy;
                }
                if (out.length > 2) {
                    out[2] = zip.getAbsolutePath();
                }
            }
            return remote;
        } catch (Throwable t) {
            if (out != null) {
                out[0] = "打包失败：" + t;
            }
            return zip == null ? null : zip.getAbsolutePath();
        } finally {
            deleteRec(work);
        }
    }

    // ------------------------------------------------------------------ 工具

    private static String launcherDbDir(Context c) {
        String tgt = Const.resolveTargetPkg(c);
        int user = android.os.Process.myUid() / 100000;
        String[] dirs = {
                "/data/user_de/" + user + "/" + tgt + "/databases",
                "/data/user/" + user + "/" + tgt + "/databases",
                "/data/data/" + tgt + "/databases",
        };
        for (String d : dirs) {
            if (exists(d)) {
                return d;
            }
        }
        return null;
    }

    private static boolean exists(String p) {
        String r = Diag.su("test -e '" + p + "' && echo Y || echo N").trim();
        return r.contains("Y");
    }

    private static void copyOut(String src, File dst) {
        String r = Diag.su("cp -f '" + src + "' '" + dst.getAbsolutePath() + "' && echo OK").trim();
        if (!r.contains("OK") || !dst.exists() || dst.length() == 0) {
            write(new File(dst.getAbsolutePath() + ".FAILED.txt"),
                    "拷贝失败: " + src + "\n输出: " + r);
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } finally {
            try {
                in.close();
            } catch (Throwable ignored) {
            }
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void write(File f, String text) {
        FileOutputStream fos = null;
        try {
            f.getParentFile().mkdirs();
            fos = new FileOutputStream(f);
            fos.write((text == null ? "" : text).getBytes("UTF-8"));
        } catch (Throwable ignored) {
        } finally {
            try {
                if (fos != null) {
                    fos.close();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void zipDir(File dir, File zip) throws Exception {
        ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zip));
        try {
            addToZip(dir, dir, zos);
        } finally {
            zos.close();
        }
    }

    private static void addToZip(File root, File f, ZipOutputStream zos) throws Exception {
        File[] kids = f.listFiles();
        if (kids == null) {
            return;
        }
        for (File k : kids) {
            if (k.isDirectory()) {
                addToZip(root, k, zos);
                continue;
            }
            String rel = k.getAbsolutePath().substring(root.getAbsolutePath().length() + 1)
                    .replace(File.separatorChar, '/');
            zos.putNextEntry(new ZipEntry(rel));
            FileInputStream in = new FileInputStream(k);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
            in.close();
            zos.closeEntry();
        }
    }

    private static void deleteRec(File f) {
        try {
            if (f == null || !f.exists()) {
                return;
            }
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) {
                    deleteRec(k);
                }
            }
            f.delete();
        } catch (Throwable ignored) {
        }
    }

    private static String versionOf(Context c) {
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager()
                    .getPackageInfo(Const.MODULE_PKG, 0);
            return pi.versionName + " (" + pi.versionCode + ")";
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 读一行文本（保留给以后的扩展）。 */
    private static List<String> readLines(File f) {
        List<String> out = new ArrayList<>();
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) {
                out.add(line);
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (r != null) {
                    r.close();
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }
}
