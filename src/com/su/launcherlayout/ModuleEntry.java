package com.su.launcherlayout;

import android.app.Application;
import android.content.Context;
import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 模块入口。
 *
 * <p>严格按 libxposed API 102：
 * <ul>
 *   <li>继承 {@link XposedModule}，必须有 public 无参构造函数；</li>
 *   <li>通过 {@code META-INF/xposed/java_init.list} 注册；</li>
 *   <li>框架自动调用 {@code attachFramework}，模块不得自行调用，也不得在
 *       {@link #onModuleLoaded} 之前做初始化；</li>
 *   <li>不使用任何 legacy {@code de.robv.android.xposed} API（targetApiVersion&gt;=102 会被
 *       classloader 层直接禁止）。</li>
 * </ul>
 */
public final class ModuleEntry extends XposedModule {

    private String mProcessName = "";
    private boolean mHooked = false;
    private boolean mWatching = false;

    public ModuleEntry() {
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        mProcessName = param.getProcessName();
        log(Log.INFO, Const.TAG, "onModuleLoaded: process=" + mProcessName
                + ", isSystemServer=" + param.isSystemServer()
                + ", apiVersion=" + getApiVersion()
                + ", framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + " (" + getFrameworkVersionCode() + ")");
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        final String pkg = param.getPackageName();
        Log.i(Const.TAG, "onPackageReady: " + pkg + " first=" + param.isFirstPackage());

        // 只在「桌面的主进程」里干活。包名不再写死：OPPO / realme / 一加各代可能不同，
        // 按候选表 + 「名字像桌面」兜底判断；冒号子进程也允许。
        if (!Const.isTargetLauncher(pkg)) {
            detach();
            return;
        }
        if (mProcessName != null && !mProcessName.isEmpty()
                && !mProcessName.equals(pkg)
                && !mProcessName.startsWith(pkg + ":")) {
            detach();
            return;
        }
        Const.setRuntimePkg(pkg);
        log(Log.INFO, Const.TAG, "命中桌面进程，开始装钩子（process=" + mProcessName + "）");
        try {
            installEarlyHook();
        } catch (Throwable t) {
            log(Log.ERROR, Const.TAG, "installEarlyHook 失败", t);
        }
        try {
            installHook();
        } catch (Throwable t) {
            log(Log.ERROR, Const.TAG, "installHook 失败", t);
        }

        // 立刻试一次：注入时机如果在 Application 创建之后，钩子永远等不到回调。
        // 这条路径不依赖任何钩子，直接问 ActivityThread 要 Application。
        tryInstallNow("onPackageReady");

        // 轮询兜底：0~30 秒内每 250ms 试一次，直到桥装上为止。
        startInstallWatchdog();
    }

    /** 直接问 ActivityThread 要当前 Application；拿不到就返回 null（不抛）。 */
    private Context currentApp() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            Object app = m.invoke(null);
            if (app instanceof Context) {
                return (Context) app;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void tryInstallNow(String from) {
        if (Bridge.isInstalled()) {
            return;
        }
        Context app = currentApp();
        if (app == null) {
            return;
        }
        try {
            Bridge.install(app, this);
            log(Log.INFO, Const.TAG, "桥已安装（来源：" + from + "）");
        } catch (Throwable t) {
            log(Log.ERROR, Const.TAG, "Bridge.install 失败（来源：" + from + "）", t);
        }
    }

    /**
     * 注入时机看运气 —— 桌面进程可能在我们挂上 onCreate 之前就把 Application 建好了。
     * 所以再开一个短命线程轮询，直到桥装上（或超时）。
     */
    private void startInstallWatchdog() {
        if (mWatching) {
            return;
        }
        mWatching = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < 120; i++) {          // 120 × 250ms = 30s
                    if (Bridge.isInstalled()) {
                        return;
                    }
                    tryInstallNow("watchdog#" + i);
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                if (!Bridge.isInstalled()) {
                    log(Log.WARN, Const.TAG, "30 秒内没拿到 Application，桥未安装"
                            + "（若桌面包已启动，重启桌面进程即可）");
                }
            }
        }, "llb-install-watchdog");
        t.setDaemon(true);
        t.start();
    }

    /**
     * hook {@code ActivityThread#handleBindApplication}，在它 proceed() **之前**
     * 应用"待恢复的桌面数据库"。
     *
     * <p>必须选这个点，因为 Android 的启动顺序是：
     * <pre>
     * handleBindApplication
     *   ├─ installContentProviders()   ← LauncherProvider 在这里初始化、可能已打开数据库
     *   └─ Application.onCreate()      ← 太晚了
     * </pre>
     * 只有在 Provider 之前换库，才能保证恢复不被运行中的桌面覆盖。
     */
    private void installEarlyHook() throws Exception {
        final Class<?> at = Class.forName("android.app.ActivityThread");
        Method target = null;
        for (Method m : at.getDeclaredMethods()) {
            if ("handleBindApplication".equals(m.getName())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log(Log.ERROR, Const.TAG, "没找到 ActivityThread.handleBindApplication");
            return;
        }
        hook(target)
                .setId("llb-handlebind")
                .setPriority(PRIORITY_DEFAULT)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        BackupEngine.applyPendingRestore();
                    } catch (Throwable t) {
                        log(Log.ERROR, Const.TAG, "applyPendingRestore 失败", t);
                    }
                    return chain.proceed();
                });
        log(Log.INFO, Const.TAG, "已 hook handleBindApplication（启动时接管已就绪）");
    }

    /**
     * hook {@code Application#onCreate()}，拿到 Context 后注册动态广播接收器。
     * （新版 API 的 onPackageReady 只给 ClassLoader，不给 Context，所以必须从
     * Application 生命周期里取。）
     */
    private void installHook() throws Exception {
        if (mHooked) {
            return;
        }
        mHooked = true;

        // 1. Hook Application.onCreate
        try {
            final Method onCreate = Application.class.getMethod("onCreate");
            hook(onCreate)
                    .setId("llb-application-oncreate")
                    .setPriority(PRIORITY_DEFAULT)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof Context) {
                                Bridge.install((Context) self, ModuleEntry.this);
                            }
                        } catch (Throwable t) {
                            log(Log.ERROR, Const.TAG, "Bridge.install on Application.onCreate 失败", t);
                        }
                        return result;
                    });
            log(Log.INFO, Const.TAG, "已 hook Application.onCreate in "
                    + (Const.runtimePkg() == null ? "?" : Const.runtimePkg()));
        } catch (Throwable t) {
            log(Log.WARN, Const.TAG, "hook Application.onCreate 异常: " + t);
        }

        // 2. 双保险 A：Instrumentation#callApplicationOnCreate(Application)
        //    这个回调在 Application.onCreate 之前，参数直接就是 Application 实例。
        try {
            Class<?> ins = Class.forName("android.app.Instrumentation");
            Method call = null;
            for (Method m : ins.getDeclaredMethods()) {
                if ("callApplicationOnCreate".equals(m.getName())) {
                    call = m;
                    break;
                }
            }
            if (call != null) {
                final Method fcall = call;
                hook(fcall)
                        .setId("llb-call-app-oncreate")
                        .setPriority(PRIORITY_DEFAULT)
                        .setExceptionMode(ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                Object[] args = chain.getArgs().toArray();
                                if (args.length > 0 && args[0] instanceof Context) {
                                    Bridge.install((Context) args[0], ModuleEntry.this);
                                }
                            } catch (Throwable t) {
                                log(Log.ERROR, Const.TAG, "Bridge.install on callApplicationOnCreate 失败", t);
                            }
                            return chain.proceed();
                        });
                log(Log.INFO, Const.TAG, "已 hook Instrumentation.callApplicationOnCreate");
            }
        } catch (Throwable t) {
            log(Log.WARN, Const.TAG, "hook callApplicationOnCreate 跳过: " + t);
        }

        // 2. 双保险 B：ContextWrapper#attachBaseContext —— 更早，直接拿到 Context
        try {
            Method attach = Class.forName("android.content.ContextWrapper")
                    .getDeclaredMethod("attachBaseContext", Context.class);
            hook(attach)
                    .setId("llb-attach-base-context")
                    .setPriority(PRIORITY_DEFAULT)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            Object[] args = chain.getArgs().toArray();
                            Object self = chain.getThisObject();
                            // 只认 Application 自身，避免给 Activity/Service 装桥
                            if (self instanceof Application && args.length > 0
                                    && args[0] instanceof Context) {
                                Bridge.install((Context) args[0], ModuleEntry.this);
                            }
                        } catch (Throwable t) {
                            log(Log.ERROR, Const.TAG, "Bridge.install on attachBaseContext 失败", t);
                        }
                        return r;
                    });
            log(Log.INFO, Const.TAG, "已 hook ContextWrapper.attachBaseContext");
        } catch (Throwable t) {
            log(Log.WARN, Const.TAG, "hook attachBaseContext 跳过: " + t);
        }

        // 2. 双保险 C：若存在特定 LauncherApplication 子类，尝试 hook 它的 onCreate
        try {
            Class<?> customApp = Class.forName("com.android.common.LauncherApplication", false,
                    Thread.currentThread().getContextClassLoader());
            Method customOnCreate = customApp.getDeclaredMethod("onCreate");
            hook(customOnCreate)
                    .setId("llb-custom-app-oncreate")
                    .setPriority(PRIORITY_DEFAULT)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            if (self instanceof Context) {
                                Bridge.install((Context) self, ModuleEntry.this);
                            }
                        } catch (Throwable t) {
                            log(Log.ERROR, Const.TAG, "Bridge.install on LauncherApplication 失败", t);
                        }
                        return result;
                    });
            log(Log.INFO, Const.TAG, "已 hook LauncherApplication.onCreate");
        } catch (Throwable ignored) {
        }
    }
}
