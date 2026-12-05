package com.su.launcherlayout;

import android.app.Application;

/**
 * 只为做一件事：在进程启动时把 libxposed 的 Service API 监听注册上。
 *
 * <p>LSPosed 会通过本 App 的 {@code com.su.launcherlayout.XposedService}
 * ContentProvider 把框架服务的 binder 塞进来，{@link ScopeManager} 收到后
 * 就能读 / 申请作用域了。注册必须在 Application 里做一次，
 * 放在 Activity 里会因为「只能注册一次」而互相抢。
 */
public final class LlbApp extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        ScopeManager.ensure();
    }
}
