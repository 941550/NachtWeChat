package com.nacht.wechat;

import android.os.Process;
import io.github.libxposed.api.XposedModule;

/**
 * Pure Modern libxposed API 102 entry point (registered in META-INF/xposed/java_init.list).
 *
 * Multi-Stage Bootstrap Compatibility (Nacht·微 v1.0.5):
 *   1. system_server: Bootstraps idempotently across onModuleLoaded, onSystemServerStarting,
 *      onPackageLoaded, and onPackageReady to handle frameworks that skip early system callbacks.
 *   2. WeChat (com.tencent.mm): Bootstraps idempotently across onModuleLoaded, onPackageLoaded,
 *      and onPackageReady with top-level exception guards so custom AppComponentFactory or Tinker
 *      ClassLoader transitions promote cleanly without affecting host stability.
 */
public final class XposedInit extends XposedModule {

    private static final String TAG = "[NachtWeChat-Init] ";
    private volatile String mProcessName = "";

    public XposedInit() {
        super();
    }

    private static String resolveTargetWeChatPackageFromProcess(String procName) {
        if (procName == null || procName.isEmpty()) {
            return null;
        }
        if (procName.equals(ReplyProtocol.PKG_WECHAT) || procName.startsWith(ReplyProtocol.PKG_WECHAT + ":")) {
            return ReplyProtocol.PKG_WECHAT;
        }
        return null;
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        try {
            HookCompat.attach(this);
            boolean isSys = false;
            if (param != null) {
                if (param.getProcessName() != null) {
                    mProcessName = param.getProcessName();
                }
                try {
                    isSys = param.isSystemServer();
                } catch (Throwable ignored) {
                }
                if (!isSys) {
                    String pn = param.getProcessName();
                    isSys = "system".equals(pn) || "system_server".equals(pn);
                }
            }
            if (isSys) {
                SystemServerHook.bootstrapFromModuleLoaded();
                return;
            }
            String hostPkg = resolveTargetWeChatPackageFromProcess(mProcessName);
            if (ReplyProtocol.isTargetWeChatPackage(hostPkg) && ReplyProtocol.shouldHookWeChatProcess(hostPkg, mProcessName)) {
                WeChatProcessHook.bootstrap(hostPkg, mProcessName, null, null, null, "onModuleLoaded");
            }
        } catch (Throwable t) {
            HookCompat.log(TAG + "onModuleLoaded error: " + t.getMessage(), t);
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        try {
            HookCompat.attach(this);
            if (param != null && param.getClassLoader() != null) {
                SystemServerHook.init(param.getClassLoader(), "onSysStarting");
            } else {
                SystemServerHook.bootstrapFromModuleLoaded();
            }
        } catch (Throwable t) {
            HookCompat.log(TAG + "onSystemServerStarting error: " + t.getMessage(), t);
        }
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        try {
            HookCompat.attach(this);
            if (param == null) return;
            String pkg = param.getPackageName();
            if (("android".equals(pkg) || "system".equals(pkg)) && Process.myUid() == Process.SYSTEM_UID) {
                if (param.getDefaultClassLoader() != null
                        && SystemServerHook.canLoadNms(param.getDefaultClassLoader())) {
                    SystemServerHook.init(param.getDefaultClassLoader(), "onPkgLoaded");
                } else {
                    SystemServerHook.bootstrapFromModuleLoaded();
                }
                return;
            }
            if (!ReplyProtocol.isTargetWeChatPackage(pkg)) {
                return;
            }
            String proc = (mProcessName != null && !mProcessName.isEmpty()) ? mProcessName : pkg;
            if (!ReplyProtocol.shouldHookWeChatProcess(pkg, proc)) {
                return;
            }
            WeChatProcessHook.bootstrap(
                    pkg,
                    proc,
                    param.getDefaultClassLoader(),
                    param.getApplicationInfo(),
                    null,
                    "onPackageLoaded"
            );
        } catch (Throwable t) {
            HookCompat.log(TAG + "onPackageLoaded error: " + t.getMessage(), t);
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            HookCompat.attach(this);
            if (param == null) {
                return;
            }
            String pkg = param.getPackageName();
            if (("android".equals(pkg) || "system".equals(pkg)) && Process.myUid() == Process.SYSTEM_UID) {
                if (param.getClassLoader() != null && SystemServerHook.canLoadNms(param.getClassLoader())) {
                    SystemServerHook.init(param.getClassLoader(), "onPkgReady");
                } else {
                    SystemServerHook.bootstrapFromModuleLoaded();
                }
                return;
            }
            if (!ReplyProtocol.isTargetWeChatPackage(pkg)) {
                return;
            }
            String proc = (mProcessName != null && !mProcessName.isEmpty()) ? mProcessName : pkg;
            if (!ReplyProtocol.shouldHookWeChatProcess(pkg, proc)) {
                return;
            }
            WeChatProcessHook.bootstrap(
                    pkg,
                    proc,
                    param.getClassLoader(),
                    param.getApplicationInfo(),
                    param.getAppComponentFactory(),
                    "onPackageReady"
            );
        } catch (Throwable t) {
            HookCompat.log(TAG + "onPackageReady error: " + t.getMessage(), t);
        }
    }
}
