package com.su.launcherlayout;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;

/**
 * 打开 LSPosed 管理器去授予作用域。
 *
 * <p>LSPosed **没有对外公开的 API** 让模块自己加作用域（这是框架的安全边界），
 * 所以这里只能「尽量一步跳到本模块的详情页」，实在跳不过去就退化为打开管理器首页，
 * 并把操作步骤说清楚。
 */
final class LsposedHelper {

    private LsposedHelper() {
    }

    /** 常见的管理器包名（不同分支/调试版不一样）。 */
    static final String[] MANAGER_PKGS = {
            "org.lsposed.manager",
            "com.lsposed.manager",
            "org.lsposed.manager.debug",
            "me.weishu.kernelsu",
            "com.rifsxd.ksunext",
            "me.bmax.apatch",
            "com.topjohnwu.magisk",
    };

    static String managerPkg(Context c) {
        for (String p : MANAGER_PKGS) {
            try {
                c.getPackageManager().getPackageInfo(p, 0);
                return p;
            } catch (Throwable ignored) {
            }
        }
        return "(未检测到管理器)";
    }

    /**
     * 尝试打开 LSPosed 里本模块的页面。返回是否成功打开了某个界面。
     *
     * <p>依次尝试：管理器里已知的 Activity 组件（带 module 参数）→ 自定义 scheme →
     * 管理器启动图标。
     */
    static boolean openModulePage(Context c) {
        final String self = Const.MODULE_PKG;
        final String[] pkgs = {"org.lsposed.manager", "com.lsposed.manager",
                "org.lsposed.manager.debug"};

        // 1) 直接点名管理器里的 ModuleActivity（LSPosed 各分支类名基本一致）
        String[] activities = {
                "org.lsposed.manager.ui.activity.ModuleActivity",
                "org.lsposed.manager.ui.activity.ModulesActivity",
        };
        String[] keyExtra = {"module_package_name", "module_pkg_name", "module_package"};
        for (String pkg : pkgs) {
            if (!installed(c, pkg)) {
                continue;
            }
            for (String act : activities) {
                for (String key : keyExtra) {
                    try {
                        Intent i = new Intent();
                        i.setComponent(new ComponentName(pkg, act));
                        i.putExtra(key, self);
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        c.startActivity(i);
                        Log.i(Const.TAG, "已打开 LSPosed 页面: " + act + " (" + key + ")");
                        return true;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }

        // 2) 自定义 scheme
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("lsposed://module/" + self));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Throwable ignored) {
        }

        // 3) 退化为打开管理器首页
        String mgr = managerPkg(c);
        try {
            Intent i = c.getPackageManager().getLaunchIntentForPackage(mgr);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
                return true;
            }
        } catch (Throwable ignored) {
        }

        // 4) root 兜底：直接用 am 起（有些 ROM 上 App 侧被限制）
        String out = Diag.su("am start -n " + mgr + "/.MainActivity 2>&1");
        return !out.contains("Error");
    }

    private static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
