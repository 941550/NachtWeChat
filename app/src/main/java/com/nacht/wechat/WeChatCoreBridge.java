package com.nacht.wechat;

import android.app.RemoteInput;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.Configuration;
import android.hardware.usb.UsbConfiguration;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.SystemClock;
import android.text.TextUtils;
import io.github.libxposed.api.XposedInterface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 零硬编码混淆的微信原生车载回复（MMAutoMessageReplyReceiver / MMAutoMessageHeardReceiver）
 * 字节码锚点解析与会话发包桥接引擎（兼容微信 8.0.x / 8.1.x 及 Tinker 热补丁，Nacht·微 v1.0.5）。
 *
 * v1.0.3 ~ v1.0.4 稳定性与真车机兼容修复：
 * 1. 严格延后至拿到有效 Application Context 后在后台线程执行 DEX 锚点扫描，确保 SharedPreferences 缓存与
 *    Tinker 热补丁完整生效；并按 (ClassLoader, buildFingerprint) 记录成功与失败负缓存，彻底杜绝通知线程重复重扫 APK；
 * 2. getPackageInfo 拦截与 AstraIslandBridge 合并至 WeChatProcessHook 单一分发入口，消除双 Hook 互相覆盖；
 * 3. isRealCarProjectionActive() 在车机 UI 模式下通过 BYPASS_GEARHEAD_SPOOF 主动实证本机真实 Android Auto 安装态，
 *    解决首次尚未触发 sRealGearheadInstalled 缓存时的真车机交还原生逻辑问题。
 */
public final class WeChatCoreBridge {
    private WeChatCoreBridge() {}

    private static final String TAG = "[NachtWeChat-Core] ";
    public static final String CLS_AUTO_REPLY_RCV = "com.tencent.mm.plugin.auto.service.MMAutoMessageReplyReceiver";
    public static final String CLS_AUTO_HEARD_RCV = "com.tencent.mm.plugin.auto.service.MMAutoMessageHeardReceiver";
    public static final String GEARHEAD_PKG = "com.google.android.projection.gearhead";

    private static final String DESC_AUTO_REPLY_RCV = "Lcom/tencent/mm/plugin/auto/service/MMAutoMessageReplyReceiver;";
    private static final String DESC_AUTO_HEARD_RCV = "Lcom/tencent/mm/plugin/auto/service/MMAutoMessageHeardReceiver;";
    private static final String ACTION_WX_AUTO_REPLY = "com.tencent.mm.permission.MM_AUTO_REPLY_MESSAGE";
    private static final String ACTION_WX_AUTO_HEARD = "com.tencent.mm.permission.MM_AUTO_HEARD_MESSAGE";
    private static final String EXTRA_WX_USERNAME = "key_username";
    private static final String EXTRA_WX_VOICE_REPLY_TEXT = "key_voice_reply_text";
    private static final String VIRTUAL_USB_DEV_NAME = "/dev/bus/usb/009/099";
    private static final String PREF_KEY_FP_V2 = "fp_v2";
    private static final String PREF_KEY_SCAN_FAILED = "scan_failed_v2";

    private static final String GEARHEAD_CERT_HEX =
            "308203bd308202a5a003020102020900c78f9e4b93413006300d06092a864886f70d01010505003075310b3009060355" +
            "0406130255533113301106035504080c0a43616c69666f726e69613116301406035504070c0d4d6f756e7461696e2056" +
            "69657731143012060355040a0c0b476f6f676c6520496e632e3110300e060355040b0c07416e64726f69643111300f06" +
            "035504030c086765617268656164301e170d3134303532373233303533345a170d3431313031323233303533345a3075" +
            "310b30090603550406130255533113301106035504080c0a43616c69666f726e69613116301406035504070c0d4d6f75" +
            "6e7461696e205669657731143012060355040a0c0b476f6f676c6520496e632e3110300e060355040b0c07416e64726f" +
            "69643111300f06035504030c08676561726865616430820122300d06092a864886f70d01010105000382010f00308201" +
            "0a0282010100d39d170e4348b1544c5f6c13bd5a65a42bb83ad9f234adafe41ecf4be0e08261f6cae662c294eeadd283" +
            "43d47d533c47f54e25b02fa62315e488160a21635580cb624e0c64132edc816bdd60780d62916ef08c592980f25deb3e" +
            "d36a5fbe9bbadcc2010ff3e7bd5162a68d6852b6df7ad8fe9aba04a639c0ef58144b43a4f87e97596b266fcc451d054c" +
            "a19584233b142769e19bc11c9cf9003df359006fbe5cb3d13a845009ab30c98b1de3626e6003f70b066e8437146cc5a6" +
            "93bac18bd05543c82692b6f0aa8f7803ba92b4b529dcdc829a5292587699d394aca443f0b1f72d91ad285c6e5b8604fa" +
            "ebb10c0b343e62c14dd682512fb42afa63108c526cdf0203010001a350304e301d0603551d0e041604141af05f60d7ae" +
            "e894895272590a26811ac9d7cedb301f0603551d230418301680141af05f60d7aee894895272590a26811ac9d7cedb30" +
            "0c0603551d13040530030101ff300d06092a864886f70d01010505000382010100946b0363410fbb7341487e64ea2c3f" +
            "c0987d7b7c4cc12d7b12b286961c96a20c493332e300dea0d1a08f1f1078d08402fbca8097e44bed5431ea8c6db5fd26" +
            "df5c941903dc3586edd82c414c202bf3ce682cae6dd93022e6d43385de991188a159251651dfd7f01411a2ec5ba2cb3d" +
            "41b040fe2231d0ea436b188072aec26faed385e5d90f11ae43c7e61d86cbc7ce2912f9b70d0381fcb20c924a5049f102" +
            "d5ffa83f5cc1deeacf53f752bc40ff2c280e76ba71679762ed2c12cae7be56afd3650cb7e2d3f2804cc3d9df2116587f" +
            "c9f85690c8b339e21771ac9501074d9f9ce9064b9acb5b2418e8d04399136c3703ce280ed91dabaa7e8709df65e59d16" +
            "21";

    public static final class ResolveResult {
        public final String talker;
        public final int chatType;
        public final String diag;

        public ResolveResult(String talker, int chatType, String diag) {
            this.talker = talker;
            this.chatType = chatType;
            this.diag = diag;
        }
    }

    public static final class SendResult {
        public final boolean success;
        public final String detail;

        public SendResult(boolean success, String detail) {
            this.success = success;
            this.detail = detail;
        }

        public static SendResult ok() {
            return new SendResult(true, "ok");
        }

        public static SendResult fail(String detail) {
            return new SendResult(false, detail == null ? "unknown" : detail);
        }
    }

    private static final class AnchorSpec {
        String autoLogicClass = "";
        String autoGateMethodsCsv = "";
        String kernelClass = "";
        String kernelStaticGetter = "";
        String accountGetter = "";
        String accountReadyMethod = "";
        String convStorageClass = "";
        String markReadMethod = "";

        boolean hasAutoLogic() {
            return !TextUtils.isEmpty(autoLogicClass);
        }

        boolean hasAccountReadyChain() {
            return !TextUtils.isEmpty(kernelClass)
                    && !TextUtils.isEmpty(kernelStaticGetter)
                    && !TextUtils.isEmpty(accountGetter)
                    && !TextUtils.isEmpty(accountReadyMethod);
        }

        boolean hasMarkReadHook() {
            return !TextUtils.isEmpty(convStorageClass) && !TextUtils.isEmpty(markReadMethod);
        }
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final long PROCESS_BOOT_ELAPSED = SystemClock.elapsedRealtime();
    private static final ThreadLocal<Boolean> IN_AUTO_DISPATCH = new ThreadLocal<>();
    private static final ThreadLocal<Integer> IN_AUTOLOGIC_WINDOW = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> BYPASS_GEARHEAD_SPOOF = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_GEARHEAD_PKG_INTERCEPT = new ThreadLocal<>();

    private static final Object BRIDGE_LOCK = new Object();
    private static final Set<Method> HOOKED_METHODS = Collections.synchronizedSet(new HashSet<Method>());
    private static final Set<Integer> COMPLETED_CL_IDS = Collections.synchronizedSet(new HashSet<Integer>());
    private static final Set<String> ATTEMPTED_CL_FP_KEYS = Collections.synchronizedSet(new HashSet<String>());
    private static final AtomicBoolean FALLBACK_ENV_HOOKED = new AtomicBoolean(false);
    private static final ThreadPoolExecutor BRIDGE_INIT_WORKER = createBridgeInitWorker();

    private static volatile Context sHostAppCtx;
    private static volatile ClassLoader sBoundCl;
    private static volatile AnchorSpec sActiveSpec;
    private static volatile Method sKernelGetterMethod;
    private static volatile Method sAccountGetterMethod;
    private static volatile Method sAccountReadyMethod;
    private static volatile boolean sAccountChainResolved;

    private static volatile Boolean sRealGearheadInstalled;
    private static volatile byte[] sGearheadCertBytes;
    private static volatile UsbDevice sCachedVirtualUsbDevice;

    private static ThreadPoolExecutor createBridgeInitWorker() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 10L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "NachtWeChat-DexAnchor");
                        t.setDaemon(true);
                        return t;
                    }
                }
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static void enterAutoLogicWindow() {
        Integer cur = IN_AUTOLOGIC_WINDOW.get();
        IN_AUTOLOGIC_WINDOW.set(cur == null ? 1 : (cur + 1));
    }

    private static void exitAutoLogicWindow() {
        Integer cur = IN_AUTOLOGIC_WINDOW.get();
        if (cur == null || cur <= 1) {
            IN_AUTOLOGIC_WINDOW.remove();
        } else {
            IN_AUTOLOGIC_WINDOW.set(cur - 1);
        }
    }

    private static boolean isInAutoLogicWindow() {
        if (Boolean.TRUE.equals(IN_AUTO_DISPATCH.get())) {
            return true;
        }
        Integer depth = IN_AUTOLOGIC_WINDOW.get();
        return depth != null && depth > 0;
    }

    private static boolean isAutoOrNotificationCallStack() {
        if (isInAutoLogicWindow()) {
            return true;
        }
        AnchorSpec spec = sActiveSpec;
        String autoClsName = (spec != null && !TextUtils.isEmpty(spec.autoLogicClass))
                ? spec.autoLogicClass
                : null;
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        if (frames == null) return false;
        int limit = Math.min(frames.length, 28);
        for (int i = 2; i < limit; i++) {
            StackTraceElement el = frames[i];
            if (el == null) continue;
            String cn = el.getClassName();
            if (cn == null) continue;
            if (autoClsName != null && autoClsName.equals(cn)) {
                return true;
            }
            if (cn.startsWith("com.tencent.mm.plugin.auto.")
                    || cn.startsWith("com.tencent.mm.booter.notification.")
                    || cn.startsWith("com.tencent.mm.plugin.notification.")) {
                return true;
            }
        }
        return false;
    }

    private static boolean probeRealGearheadInstalledOnce() {
        Boolean cached = sRealGearheadInstalled;
        if (cached != null) {
            return cached;
        }
        Context ctx = sHostAppCtx;
        if (ctx == null) {
            return false;
        }
        BYPASS_GEARHEAD_SPOOF.set(Boolean.TRUE);
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return false;
            PackageInfo pi = pm.getPackageInfo(GEARHEAD_PKG, 0);
            boolean installed = (pi != null);
            sRealGearheadInstalled = installed;
            return installed;
        } catch (PackageManager.NameNotFoundException notFound) {
            sRealGearheadInstalled = Boolean.FALSE;
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            BYPASS_GEARHEAD_SPOOF.remove();
        }
    }

    /**
     * 若本机正在真实车机投屏（UI_MODE_TYPE_CAR）且实证安装了真实 Android Auto，
     * 在非模块主动派发回复时完全交还微信原生车载逻辑（无需等待此前触发过 getPackageInfo 缓存）。
     */
    private static boolean isRealCarProjectionActive() {
        if (Boolean.TRUE.equals(IN_AUTO_DISPATCH.get())) {
            return false;
        }
        Context ctx = sHostAppCtx;
        if (ctx == null) return false;
        boolean inCarUiMode = false;
        try {
            UiModeManager umm = (UiModeManager) ctx.getSystemService(Context.UI_MODE_SERVICE);
            if (umm != null && umm.getCurrentModeType() == Configuration.UI_MODE_TYPE_CAR) {
                inCarUiMode = true;
            }
        } catch (Throwable ignored) {
        }
        if (!inCarUiMode) {
            try {
                Configuration cfg = ctx.getResources().getConfiguration();
                if (cfg != null && (cfg.uiMode & Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_CAR) {
                    inCarUiMode = true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!inCarUiMode) {
            return false;
        }
        return probeRealGearheadInstalledOnce();
    }

    /**
     * 非阻塞挂载入口：当 Context 尚未就绪（如早期 onPackageLoaded）时直接跳过，
     * 等 Application.attach / onCreate 拿到有效 Context 后移交后台线程扫描并建立正/负缓存，绝不阻塞主线程或通知线程。
     */
    public static void attachClassLoaderAsync(final Context ctx, final ClassLoader cl) {
        if (ctx != null && sHostAppCtx == null) {
            sHostAppCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        }
        final Context effectiveCtx = sHostAppCtx;
        if (effectiveCtx == null || cl == null) {
            return;
        }
        installFallbackAutoEnvHooks(effectiveCtx);
        final int clId = System.identityHashCode(cl);
        if (COMPLETED_CL_IDS.contains(clId)) {
            return;
        }
        if (HookCompat.findClassIfExists(CLS_AUTO_REPLY_RCV, cl) == null) {
            return;
        }
        BRIDGE_INIT_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                ensureAnchorsReadySync(effectiveCtx, cl);
            }
        });
    }

    /**
     * 供后台 REPLY_WORKER 在执行冷启动回复/清未读前同步确保锚点初始化完成。
     */
    public static void ensureAnchorsReadySync(Context ctx, ClassLoader cl) {
        if (ctx != null && sHostAppCtx == null) {
            sHostAppCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        }
        Context effectiveCtx = (ctx != null)
                ? (ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx)
                : sHostAppCtx;
        if (effectiveCtx == null || cl == null) {
            return;
        }
        installFallbackAutoEnvHooks(effectiveCtx);
        final int clId = System.identityHashCode(cl);
        if (COMPLETED_CL_IDS.contains(clId)) {
            return;
        }
        if (HookCompat.findClassIfExists(CLS_AUTO_REPLY_RCV, cl) == null) {
            return;
        }
        synchronized (BRIDGE_LOCK) {
            if (COMPLETED_CL_IDS.contains(clId)) {
                return;
            }
            String buildFp = computeWeChatBuildFingerprint(effectiveCtx, cl);
            String attemptKey = clId + "#" + buildFp;
            if (!ATTEMPTED_CL_FP_KEYS.add(attemptKey)) {
                COMPLETED_CL_IDS.add(clId);
                return;
            }
            sBoundCl = cl;
            AnchorSpec spec = loadOrResolveAnchors(effectiveCtx, cl, buildFp);
            sActiveSpec = spec;
            sAccountChainResolved = false;
            installResolvedWeChatHooks(cl, spec);
            COMPLETED_CL_IDS.add(clId);
        }
    }

    public static void kickstartPushServiceQuietly(Context ctx) {
        if (ctx == null) return;
        try {
            Intent pushIntent = new Intent();
            pushIntent.setComponent(new ComponentName(ReplyProtocol.PKG_WECHAT, "com.tencent.mm.booter.CoreService"));
            pushIntent.setPackage(ReplyProtocol.PKG_WECHAT);
            ctx.startService(pushIntent);
        } catch (Throwable ignored) {
        }
    }

    public static boolean awaitKernelReady(Context ctx, ClassLoader cl, long timeoutMs) {
        ensureAnchorsReadySync(ctx, cl);
        kickstartPushServiceQuietly(ctx);
        long deadline = SystemClock.elapsedRealtime() + Math.max(1500L, timeoutMs);
        while (SystemClock.elapsedRealtime() < deadline) {
            Boolean ready = evaluateKernelAccountReady(cl);
            if (Boolean.TRUE.equals(ready)) {
                return true;
            }
            if (ready == null) {
                long upMs = SystemClock.elapsedRealtime() - PROCESS_BOOT_ELAPSED;
                if (upMs >= 2600L) {
                    return true;
                }
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Boolean finalCheck = evaluateKernelAccountReady(cl);
        return finalCheck == null || Boolean.TRUE.equals(finalCheck);
    }

    private static Boolean evaluateKernelAccountReady(ClassLoader cl) {
        if (cl == null) return null;
        AnchorSpec spec = sActiveSpec;
        if (spec == null || !spec.hasAccountReadyChain()) {
            return null;
        }
        try {
            if (!sAccountChainResolved) {
                Class<?> kCls = cl.loadClass(spec.kernelClass);
                Method mGetK = kCls.getDeclaredMethod(spec.kernelStaticGetter);
                mGetK.setAccessible(true);
                Method mGetA = kCls.getDeclaredMethod(spec.accountGetter);
                mGetA.setAccessible(true);
                Class<?> aCls = mGetA.getReturnType();
                Method mReady = aCls.getDeclaredMethod(spec.accountReadyMethod);
                mReady.setAccessible(true);
                sKernelGetterMethod = mGetK;
                sAccountGetterMethod = mGetA;
                sAccountReadyMethod = mReady;
                sAccountChainResolved = true;
            }
            if (sKernelGetterMethod == null || sAccountGetterMethod == null || sAccountReadyMethod == null) {
                return null;
            }
            Object kernelObj = sKernelGetterMethod.invoke(null);
            if (kernelObj == null) return Boolean.FALSE;
            Object accountObj = sAccountGetterMethod.invoke(kernelObj);
            if (accountObj == null) return Boolean.FALSE;
            Object res = sAccountReadyMethod.invoke(accountObj);
            if (res instanceof Boolean) {
                return (Boolean) res;
            }
        } catch (Throwable ignored) {
            return null;
        }
        return null;
    }

    public static ResolveResult resolveTargetTalker(Context ctx, ReplyProtocol.RouteHint hint) {
        if (hint == null || hint.blacklistedTarget) {
            return new ResolveResult(null, ReplyProtocol.WX_CHAT_UNKNOWN, ReplyProtocol.ERR_INVALID_TALKER);
        }
        if (ReplyProtocol.isValidWeChatTalker(hint.peerUid)) {
            String clean = hint.peerUid.trim();
            if (!hint.directVerified && !TextUtils.isEmpty(hint.title)) {
                PeerCache.TitleLookupResult recheck = PeerCache.lookupUnambiguousByTitle(
                        ctx, hint.title, hint.chatType, 30L * 24L * 3600L * 1000L
                );
                if (recheck != null && (recheck.ambiguous
                        || (recheck.peer != null && !clean.equals(recheck.peer.peerUid)))) {
                    return new ResolveResult(null, ReplyProtocol.WX_CHAT_UNKNOWN, ReplyProtocol.ERR_AMBIGUOUS_TITLE);
                }
            }
            int ct = hint.chatType != ReplyProtocol.WX_CHAT_UNKNOWN
                    ? hint.chatType
                    : ReplyProtocol.inferChatType(clean);
            if (!ReplyProtocol.isCompatibleChatTypeAndTalker(ct, clean)) {
                ct = ReplyProtocol.inferChatType(clean);
            }
            return new ResolveResult(clean, ct, hint.directVerified ? "direct" : "title_verified");
        }
        if (!TextUtils.isEmpty(hint.title)) {
            if (PeerCache.isKnownBlacklistedOnlyTitle(ctx, hint.title)) {
                return new ResolveResult(null, ReplyProtocol.WX_CHAT_UNKNOWN, ReplyProtocol.ERR_INVALID_TALKER);
            }
            PeerCache.TitleLookupResult lookup = PeerCache.lookupUnambiguousByTitle(
                    ctx, hint.title, hint.chatType, 30L * 24L * 3600L * 1000L
            );
            if (lookup != null) {
                if (lookup.ambiguous) {
                    return new ResolveResult(null, ReplyProtocol.WX_CHAT_UNKNOWN, ReplyProtocol.ERR_AMBIGUOUS_TITLE);
                }
                if (lookup.peer != null && ReplyProtocol.isValidWeChatTalker(lookup.peer.peerUid)) {
                    String clean = lookup.peer.peerUid.trim();
                    return new ResolveResult(clean, ReplyProtocol.inferChatType(clean), "title_cache");
                }
            }
        }
        return new ResolveResult(null, ReplyProtocol.WX_CHAT_UNKNOWN, "missing_talker");
    }

    public static SendResult sendTextReply(final Context ctx,
                                           final ClassLoader cl,
                                           final String talker,
                                           final String text) {
        if (ctx == null || cl == null) {
            return SendResult.fail("context_null");
        }
        if (!ReplyProtocol.isValidWeChatTalker(talker)) {
            return SendResult.fail("invalid_talker");
        }
        if (text == null || text.trim().isEmpty()) {
            return SendResult.fail("empty_text");
        }
        ensureAnchorsReadySync(ctx, cl);
        kickstartPushServiceQuietly(ctx);

        final SendResult[] box = new SendResult[1];
        Runnable action = new Runnable() {
            @Override
            public void run() {
                IN_AUTO_DISPATCH.set(Boolean.TRUE);
                try {
                    Class<?> rcvCls = cl.loadClass(CLS_AUTO_REPLY_RCV);
                    Constructor<?> ctor = rcvCls.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    BroadcastReceiver rcv = (BroadcastReceiver) ctor.newInstance();

                    Intent replyIntent = new Intent(ACTION_WX_AUTO_REPLY);
                    replyIntent.setPackage(ReplyProtocol.PKG_WECHAT);
                    replyIntent.putExtra(EXTRA_WX_USERNAME, talker.trim());

                    RemoteInput ri = new RemoteInput.Builder(EXTRA_WX_VOICE_REPLY_TEXT).build();
                    Bundle results = new Bundle();
                    results.putCharSequence(EXTRA_WX_VOICE_REPLY_TEXT, text);
                    RemoteInput.addResultsToIntent(new RemoteInput[]{ri}, replyIntent, results);

                    rcv.onReceive(ctx, replyIntent);
                    box[0] = SendResult.ok();
                } catch (Throwable t) {
                    HookCompat.log(TAG + "MMAutoMessageReplyReceiver invoke failed: " + t, t);
                    box[0] = SendResult.fail(t.getClass().getSimpleName());
                } finally {
                    IN_AUTO_DISPATCH.remove();
                }
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            MAIN_HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        action.run();
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try {
                if (!latch.await(6500L, TimeUnit.MILLISECONDS)) {
                    return SendResult.fail("main_thread_timeout");
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return SendResult.fail("interrupted");
            }
        }
        return box[0] != null ? box[0] : SendResult.fail("no_result");
    }

    public static void markConversationRead(final Context ctx,
                                            final ClassLoader cl,
                                            final String talker) {
        if (ctx == null || cl == null || !ReplyProtocol.isValidWeChatTalker(talker)) {
            return;
        }
        ensureAnchorsReadySync(ctx, cl);
        Runnable action = new Runnable() {
            @Override
            public void run() {
                IN_AUTO_DISPATCH.set(Boolean.TRUE);
                try {
                    Class<?> rcvCls = cl.loadClass(CLS_AUTO_HEARD_RCV);
                    Constructor<?> ctor = rcvCls.getDeclaredConstructor();
                    ctor.setAccessible(true);
                    BroadcastReceiver rcv = (BroadcastReceiver) ctor.newInstance();

                    Intent heardIntent = new Intent(ACTION_WX_AUTO_HEARD);
                    heardIntent.setPackage(ReplyProtocol.PKG_WECHAT);
                    heardIntent.putExtra(EXTRA_WX_USERNAME, talker.trim());
                    rcv.onReceive(ctx, heardIntent);
                } catch (Throwable t) {
                    HookCompat.log(TAG + "MMAutoMessageHeardReceiver invoke failed: " + t.getMessage());
                } finally {
                    IN_AUTO_DISPATCH.remove();
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            MAIN_HANDLER.post(action);
        }
    }

    private static void installResolvedWeChatHooks(final ClassLoader cl, final AnchorSpec spec) {
        if (cl == null || spec == null) return;

        if (spec.hasAutoLogic()) {
            try {
                Class<?> autoCls = cl.loadClass(spec.autoLogicClass);
                Set<String> targetGates = new HashSet<>();
                if (!TextUtils.isEmpty(spec.autoGateMethodsCsv)) {
                    for (String part : spec.autoGateMethodsCsv.split(",")) {
                        if (!TextUtils.isEmpty(part)) targetGates.add(part.trim());
                    }
                }
                int hookedGates = 0;
                for (Method m : autoCls.getDeclaredMethods()) {
                    int mod = m.getModifiers();
                    if (Modifier.isAbstract(mod) || m.isBridge()) continue;
                    if (Modifier.isStatic(mod)
                            && m.getParameterCount() == 0
                            && m.getReturnType() == boolean.class) {
                        if (!targetGates.isEmpty() && targetGates.contains(m.getName())) {
                            m.setAccessible(true);
                            if (HOOKED_METHODS.add(m)) {
                                HookCompat.hookIntercept(m, "AutoLogicGate", new XposedInterface.Hooker() {
                                    @Override
                                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                        try {
                                            if (isRealCarProjectionActive()) {
                                                return chain.proceed();
                                            }
                                            if (isAutoOrNotificationCallStack()) {
                                                return Boolean.TRUE;
                                            }
                                        } catch (Throwable ignored) {
                                        }
                                        return chain.proceed();
                                    }
                                });
                                hookedGates++;
                            }
                        }
                    } else if (m.getParameterCount() >= 1 && !m.isSynthetic()) {
                        m.setAccessible(true);
                        if (HOOKED_METHODS.add(m)) {
                            HookCompat.hookIntercept(m, "AutoLogicWindow", new XposedInterface.Hooker() {
                                @Override
                                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                    enterAutoLogicWindow();
                                    try {
                                        return chain.proceed();
                                    } finally {
                                        exitAutoLogicWindow();
                                    }
                                }
                            });
                        }
                    }
                }
                HookCompat.log(TAG + "Mounted scoped AutoLogic hooks on " + spec.autoLogicClass + " (gates=" + hookedGates + ")");
            } catch (Throwable t) {
                HookCompat.log(TAG + "AutoLogic hook error: " + t.getMessage());
            }
        }

        if (spec.hasMarkReadHook()) {
            try {
                Class<?> storageCls = cl.loadClass(spec.convStorageClass);
                for (Method m : storageCls.getDeclaredMethods()) {
                    if (spec.markReadMethod.equals(m.getName())
                            && m.getParameterCount() == 1
                            && m.getParameterTypes()[0] == String.class) {
                        m.setAccessible(true);
                        if (HOOKED_METHODS.add(m)) {
                            HookCompat.hookAfter(m, new HookCompat.AfterObserver() {
                                @Override
                                public void onAfter(XposedInterface.Chain chain, Object result) {
                                    List<Object> args = chain.getArgs();
                                    if (args != null && !args.isEmpty() && args.get(0) instanceof String) {
                                        String talker = ((String) args.get(0)).trim();
                                        if (ReplyProtocol.isValidWeChatTalker(talker)) {
                                            WeChatProcessHook.onConversationMarkedRead(talker);
                                        }
                                    }
                                }
                            });
                            HookCompat.log(TAG + "Mounted multi-device read sync hook on "
                                    + spec.convStorageClass + "." + spec.markReadMethod);
                        }
                    }
                }
            } catch (Throwable t) {
                HookCompat.log(TAG + "ConversationStorage hook skipped: " + t.getMessage());
            }
        }
    }

    /**
     * Invoked from WeChatProcessHook's single unified getPackageInfo router when pkg == gearhead.
     */
    public static Object interceptGearheadPackageInfo(XposedInterface.Chain chain) throws Throwable {
        if (Boolean.TRUE.equals(BYPASS_GEARHEAD_SPOOF.get())
                || Boolean.TRUE.equals(IN_GEARHEAD_PKG_INTERCEPT.get())) {
            return chain.proceed();
        }
        IN_GEARHEAD_PKG_INTERCEPT.set(Boolean.TRUE);
        try {
            try {
                Object real = chain.proceed();
                if (real instanceof PackageInfo) {
                    sRealGearheadInstalled = Boolean.TRUE;
                    return real;
                }
            } catch (Throwable realErr) {
                sRealGearheadInstalled = Boolean.FALSE;
                if (isAutoOrNotificationCallStack()) {
                    return buildFakeGearheadPackageInfo();
                }
                throw realErr;
            }
            if (isAutoOrNotificationCallStack()) {
                return buildFakeGearheadPackageInfo();
            }
            return null;
        } finally {
            IN_GEARHEAD_PKG_INTERCEPT.remove();
        }
    }

    private static void installFallbackAutoEnvHooks(Context ctx) {
        if (ctx == null) {
            return;
        }
        WeChatProcessHook.ensureUnifiedPackageInfoHookInstalled(ctx);
        if (!FALLBACK_ENV_HOOKED.compareAndSet(false, true)) {
            return;
        }
        try {
            HookCompat.hookAllMethodsIntercept(UiModeManager.class, "getCurrentModeType", "WxAutoUiMode", new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (Boolean.TRUE.equals(IN_AUTO_DISPATCH.get())) {
                        return Configuration.UI_MODE_TYPE_CAR;
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable ignored) {
        }
        try {
            HookCompat.hookAllMethodsIntercept(UsbManager.class, "getDeviceList", "WxAutoUsb", new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object raw = chain.proceed();
                    if (!Boolean.TRUE.equals(IN_AUTO_DISPATCH.get())) {
                        return raw;
                    }
                    HashMap<String, UsbDevice> map = new HashMap<>();
                    if (raw instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, UsbDevice> cast = (Map<String, UsbDevice>) raw;
                        map.putAll(cast);
                    }
                    UsbDevice vDev = obtainVirtualUsbAudioDevice();
                    if (vDev != null) {
                        map.put(VIRTUAL_USB_DEV_NAME, vDev);
                    }
                    return map;
                }
            });
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo buildFakeGearheadPackageInfo() {
        byte[] cert = sGearheadCertBytes;
        if (cert == null) {
            cert = IpcAuth.hexToBytes(GEARHEAD_CERT_HEX);
            sGearheadCertBytes = cert;
        }
        PackageInfo pi = new PackageInfo();
        pi.packageName = GEARHEAD_PKG;
        pi.versionName = "13.4.645054-release";
        pi.versionCode = 134645054;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = GEARHEAD_PKG;
        ai.enabled = true;
        ai.flags = ApplicationInfo.FLAG_INSTALLED;
        pi.applicationInfo = ai;
        if (cert != null) {
            Signature sig = new Signature(cert);
            pi.signatures = new Signature[]{sig};
            if (Build.VERSION.SDK_INT >= 28) {
                try {
                    Class<?> sdCls = Class.forName("android.content.pm.SigningDetails");
                    SigningInfo si = null;
                    for (Constructor<?> c : sdCls.getDeclaredConstructors()) {
                        Class<?>[] pts = c.getParameterTypes();
                        if (pts.length >= 2 && pts[0] == Signature[].class && pts[1] == int.class) {
                            c.setAccessible(true);
                            Object[] args = new Object[pts.length];
                            args[0] = new Signature[]{sig};
                            args[1] = 3;
                            Object sd = c.newInstance(args);
                            Constructor<SigningInfo> siCtor = SigningInfo.class.getDeclaredConstructor(sdCls);
                            siCtor.setAccessible(true);
                            si = siCtor.newInstance(sd);
                            break;
                        }
                    }
                    if (si != null) pi.signingInfo = si;
                } catch (Throwable ignored) {
                }
            }
        }
        return pi;
    }

    private static UsbDevice obtainVirtualUsbAudioDevice() {
        if (sCachedVirtualUsbDevice != null) return sCachedVirtualUsbDevice;
        Parcel pIface = Parcel.obtain();
        Parcel pCfg = Parcel.obtain();
        Parcel pDev = Parcel.obtain();
        try {
            pIface.writeInt(0);
            pIface.writeInt(0);
            pIface.writeString("Android Auto Audio");
            pIface.writeInt(1);
            pIface.writeInt(1);
            pIface.writeInt(0);
            pIface.writeParcelableArray(new Parcelable[0], 0);
            pIface.setDataPosition(0);
            UsbInterface usbIface = UsbInterface.CREATOR.createFromParcel(pIface);

            pCfg.writeInt(1);
            pCfg.writeString("AOAP Config");
            pCfg.writeInt(0x80);
            pCfg.writeInt(100);
            pCfg.writeParcelableArray(new Parcelable[]{usbIface}, 0);
            pCfg.setDataPosition(0);
            UsbConfiguration usbCfg = UsbConfiguration.CREATOR.createFromParcel(pCfg);

            pDev.writeString(VIRTUAL_USB_DEV_NAME);
            pDev.writeInt(0x18D1);
            pDev.writeInt(0x2D01);
            pDev.writeInt(0);
            pDev.writeInt(0);
            pDev.writeInt(0);
            pDev.writeString("Google");
            pDev.writeString("Android Auto");
            pDev.writeString("1.0");
            pDev.writeString("AA001");
            pDev.writeParcelableArray(new Parcelable[]{usbCfg}, 0);
            pDev.setDataPosition(0);
            sCachedVirtualUsbDevice = UsbDevice.CREATOR.createFromParcel(pDev);
            return sCachedVirtualUsbDevice;
        } catch (Throwable ignored) {
            return null;
        } finally {
            pIface.recycle();
            pCfg.recycle();
            pDev.recycle();
        }
    }

    // =========================================================================
    // Pure-Java Fast DEX Bytecode Anchor Scanner (Cached per WeChat build + Negative Cache)
    // =========================================================================

    private static AnchorSpec loadOrResolveAnchors(Context ctx, ClassLoader cl, String buildFingerprint) {
        SharedPreferences sp = null;
        if (ctx != null && ReplyProtocol.PKG_WECHAT.equals(ctx.getPackageName())) {
            try {
                sp = ctx.getSharedPreferences(ReplyProtocol.HOST_DEX_BRIDGE_PREF, Context.MODE_PRIVATE);
                if (!TextUtils.isEmpty(buildFingerprint)
                        && buildFingerprint.equals(sp.getString(PREF_KEY_FP_V2, null))) {
                    if (sp.getBoolean(PREF_KEY_SCAN_FAILED, false)) {
                        HookCompat.log(TAG + "Skipped DEX scan due to negative cache for build=" + buildFingerprint);
                        return new AnchorSpec();
                    }
                    AnchorSpec cached = new AnchorSpec();
                    cached.autoLogicClass = sp.getString("auto_cls", "");
                    cached.autoGateMethodsCsv = sp.getString("auto_gates", "");
                    cached.kernelClass = sp.getString("k_cls", "");
                    cached.kernelStaticGetter = sp.getString("k_get", "");
                    cached.accountGetter = sp.getString("a_get", "");
                    cached.accountReadyMethod = sp.getString("a_rdy", "");
                    cached.convStorageClass = sp.getString("cs_cls", "");
                    cached.markReadMethod = sp.getString("cs_mr", "");
                    if (cached.hasAutoLogic() && HookCompat.findClassIfExists(cached.autoLogicClass, cl) != null) {
                        return cached;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        long t0 = SystemClock.elapsedRealtime();
        AnchorSpec resolved = scanAnchorsFromClassLoaderAndApk(ctx, cl);
        long dt = SystemClock.elapsedRealtime() - t0;
        HookCompat.log(TAG + "DEX anchor scan finished in " + dt + "ms -> auto="
                + resolved.autoLogicClass + "[" + resolved.autoGateMethodsCsv + "] storage="
                + resolved.convStorageClass + "." + resolved.markReadMethod);

        if (sp != null && !TextUtils.isEmpty(buildFingerprint)) {
            try {
                SharedPreferences.Editor ed = sp.edit()
                        .putString(PREF_KEY_FP_V2, buildFingerprint)
                        .putBoolean(PREF_KEY_SCAN_FAILED, !resolved.hasAutoLogic());
                if (resolved.hasAutoLogic()) {
                    ed.putString("auto_cls", resolved.autoLogicClass)
                            .putString("auto_gates", resolved.autoGateMethodsCsv)
                            .putString("k_cls", resolved.kernelClass)
                            .putString("k_get", resolved.kernelStaticGetter)
                            .putString("a_get", resolved.accountGetter)
                            .putString("a_rdy", resolved.accountReadyMethod)
                            .putString("cs_cls", resolved.convStorageClass)
                            .putString("cs_mr", resolved.markReadMethod);
                }
                ed.apply();
            } catch (Throwable ignored) {
            }
        }
        return resolved;
    }

    @SuppressWarnings("deprecation")
    private static String computeWeChatBuildFingerprint(Context ctx, ClassLoader cl) {
        if (ctx == null) return "no_ctx";
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(ReplyProtocol.PKG_WECHAT, 0);
            ApplicationInfo ai = ctx.getApplicationInfo();
            long apkMtime = (ai != null && ai.sourceDir != null) ? new File(ai.sourceDir).lastModified() : 0L;
            int clHash = cl != null ? cl.getClass().getName().hashCode() : 0;
            List<File> containers = collectDexContainerFiles(ctx, cl);
            long patchSum = 0L;
            for (File f : containers) {
                patchSum = (patchSum * 31L) ^ f.lastModified() ^ f.length();
            }
            long vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            return "s2_" + vc + "_" + pi.lastUpdateTime + "_" + apkMtime + "_" + patchSum + "_" + clHash;
        } catch (Throwable ignored) {
            return "fallback_" + (cl != null ? cl.getClass().getName().hashCode() : 0);
        }
    }

    private static List<File> collectDexContainerFiles(Context ctx, ClassLoader cl) {
        LinkedHashSet<File> files = new LinkedHashSet<>();
        ClassLoader cur = cl;
        while (cur != null && cur != Object.class.getClassLoader()) {
            try {
                Field pathListField = findFieldRecursive(cur.getClass(), "pathList");
                if (pathListField != null) {
                    Object pathList = pathListField.get(cur);
                    if (pathList != null) {
                        Field elemsField = findFieldRecursive(pathList.getClass(), "dexElements");
                        Object rawElems = elemsField != null ? elemsField.get(pathList) : null;
                        if (rawElems instanceof Object[]) {
                            for (Object el : (Object[]) rawElems) {
                                if (el == null) continue;
                                for (String fn : new String[]{"path", "zip", "file"}) {
                                    Field f = findFieldRecursive(el.getClass(), fn);
                                    if (f != null) {
                                        Object v = f.get(el);
                                        if (v instanceof File && ((File) v).isFile() && ((File) v).canRead()) {
                                            files.add((File) v);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cur = cur.getParent();
        }
        if (ctx != null && ctx.getApplicationInfo() != null && ctx.getApplicationInfo().sourceDir != null) {
            File baseApk = new File(ctx.getApplicationInfo().sourceDir);
            if (baseApk.isFile() && baseApk.canRead()) {
                files.add(baseApk);
            }
        }
        return new ArrayList<>(files);
    }

    private static Field findFieldRecursive(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static AnchorSpec scanAnchorsFromClassLoaderAndApk(Context ctx, ClassLoader cl) {
        AnchorSpec spec = new AnchorSpec();
        List<File> containers = collectDexContainerFiles(ctx, cl);
        for (File container : containers) {
            String lower = container.getName().toLowerCase();
            try {
                if (lower.endsWith(".dex")) {
                    byte[] dexBytes = readFileBytes(container, 32 * 1024 * 1024);
                    inspectSingleDexBytes(dexBytes, spec);
                } else if (lower.endsWith(".apk") || lower.endsWith(".jar") || lower.endsWith(".zip")) {
                    inspectZipDexEntries(container, spec);
                }
            } catch (Throwable ignored) {
            }
            if (spec.hasAutoLogic() && spec.hasAccountReadyChain() && spec.hasMarkReadHook()) {
                break;
            }
        }
        return spec;
    }

    private static void inspectZipDexEntries(File zipPath, AnchorSpec spec) {
        try (ZipFile zf = new ZipFile(zipPath)) {
            List<String> orderedNames = new ArrayList<>();
            for (int n : new int[]{10, 11, 12, 9, 13, 14, 15, 8, 7, 6}) {
                String cand = "classes" + n + ".dex";
                if (zf.getEntry(cand) != null) {
                    orderedNames.add(cand);
                }
            }
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                String name = ze.getName();
                if (name != null && name.startsWith("classes") && name.endsWith(".dex") && !orderedNames.contains(name)) {
                    orderedNames.add(name);
                }
            }
            for (String entryName : orderedNames) {
                ZipEntry ze = zf.getEntry(entryName);
                if (ze == null || ze.getSize() > 36L * 1024L * 1024L) continue;
                byte[] dexBytes;
                try (InputStream is = zf.getInputStream(ze)) {
                    dexBytes = readStreamBytes(is, 36 * 1024 * 1024);
                }
                inspectSingleDexBytes(dexBytes, spec);
                if (spec.hasAutoLogic() && spec.hasAccountReadyChain() && spec.hasMarkReadHook()) {
                    return;
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static byte[] readFileBytes(File f, int maxBytes) throws Exception {
        if (f.length() <= 0 || f.length() > maxBytes) return null;
        try (FileInputStream fis = new FileInputStream(f)) {
            return readStreamBytes(fis, maxBytes);
        }
    }

    private static byte[] readStreamBytes(InputStream is, int maxBytes) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(65536);
        byte[] buf = new byte[32768];
        int n;
        int total = 0;
        while ((n = is.read(buf)) >= 0) {
            total += n;
            if (total > maxBytes) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static final class DexCall {
        final int opcode;
        final String classDesc;
        final String methodName;
        final String protoDesc;

        DexCall(int opcode, String classDesc, String methodName, String protoDesc) {
            this.opcode = opcode;
            this.classDesc = classDesc;
            this.methodName = methodName;
            this.protoDesc = protoDesc;
        }
    }

    private static void inspectSingleDexBytes(byte[] dex, AnchorSpec spec) {
        if (dex == null || dex.length < 112) return;
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x' || dex[3] != '\n') return;

        int replyTypeIdx = findDexTypeIndexAscii(dex, DESC_AUTO_REPLY_RCV);
        int heardTypeIdx = findDexTypeIndexAscii(dex, DESC_AUTO_HEARD_RCV);
        if (replyTypeIdx < 0 && heardTypeIdx < 0) {
            return;
        }

        if (replyTypeIdx >= 0 && !spec.hasAutoLogic()) {
            List<DexCall> calls = extractOnReceiveCalls(dex, replyTypeIdx);
            populateAutoLogicFromCalls(calls, spec);
        }
        if (heardTypeIdx >= 0) {
            List<DexCall> calls = extractOnReceiveCalls(dex, heardTypeIdx);
            if (!spec.hasAutoLogic()) {
                populateAutoLogicFromCalls(calls, spec);
            }
            populateHeardAnchorsFromCalls(calls, spec);
        }
    }

    private static void populateAutoLogicFromCalls(List<DexCall> calls, AnchorSpec spec) {
        if (calls == null || calls.isEmpty()) return;
        Map<String, LinkedHashSet<String>> staticBoolByCls = new LinkedHashMap<>();
        for (DexCall c : calls) {
            boolean isInvokeStatic = (c.opcode == 0x71 || c.opcode == 0x77);
            if (!isInvokeStatic || !"()Z".equals(c.protoDesc)) continue;
            if (c.classDesc.startsWith("Landroid/")
                    || c.classDesc.startsWith("Ljava/")
                    || c.classDesc.startsWith("Lcom/tencent/mars/")) {
                continue;
            }
            LinkedHashSet<String> set = staticBoolByCls.get(c.classDesc);
            if (set == null) {
                set = new LinkedHashSet<>();
                staticBoolByCls.put(c.classDesc, set);
            }
            set.add(c.methodName);
        }
        String bestDesc = null;
        LinkedHashSet<String> bestSet = null;
        for (Map.Entry<String, LinkedHashSet<String>> e : staticBoolByCls.entrySet()) {
            if (e.getValue().size() >= 2 && (bestSet == null || e.getValue().size() > bestSet.size())) {
                bestDesc = e.getKey();
                bestSet = e.getValue();
            }
        }
        if (bestDesc != null && bestSet != null) {
            spec.autoLogicClass = descToDotName(bestDesc);
            StringBuilder sb = new StringBuilder();
            for (String mn : bestSet) {
                if (sb.length() > 0) sb.append(',');
                sb.append(mn);
            }
            spec.autoGateMethodsCsv = sb.toString();
        }
    }

    private static void populateHeardAnchorsFromCalls(List<DexCall> calls, AnchorSpec spec) {
        if (calls == null || calls.isEmpty()) return;
        String autoDesc = !TextUtils.isEmpty(spec.autoLogicClass)
                ? ("L" + spec.autoLogicClass.replace('.', '/') + ";")
                : "";
        boolean seenAuto = TextUtils.isEmpty(autoDesc);

        for (int i = 0; i < calls.size(); i++) {
            DexCall c = calls.get(i);
            if (!TextUtils.isEmpty(autoDesc) && autoDesc.equals(c.classDesc)) {
                seenAuto = true;
                continue;
            }
            if (!seenAuto && !spec.hasAccountReadyChain()) {
                if ((c.opcode == 0x71 || c.opcode == 0x77)
                        && c.protoDesc.equals("()" + c.classDesc)
                        && i + 2 < calls.size()) {
                    DexCall c1 = calls.get(i + 1);
                    DexCall c2 = calls.get(i + 2);
                    if (c1.classDesc.equals(c.classDesc)
                            && c1.protoDesc.startsWith("()L")
                            && c1.protoDesc.endsWith(";")) {
                        String aDesc = c1.protoDesc.substring(2);
                        if (c2.classDesc.equals(aDesc) && "()Z".equals(c2.protoDesc)) {
                            spec.kernelClass = descToDotName(c.classDesc);
                            spec.kernelStaticGetter = c.methodName;
                            spec.accountGetter = c1.methodName;
                            spec.accountReadyMethod = c2.methodName;
                        }
                    }
                }
            } else if (seenAuto && !spec.hasMarkReadHook()) {
                if (c.classDesc.startsWith("Lcom/tencent/mm/storage/")
                        && "(Ljava/lang/String;)Z".equals(c.protoDesc)) {
                    spec.convStorageClass = descToDotName(c.classDesc);
                    spec.markReadMethod = c.methodName;
                }
            }
        }
    }

    private static String descToDotName(String desc) {
        if (desc == null || desc.length() < 3 || desc.charAt(0) != 'L' || desc.charAt(desc.length() - 1) != ';') {
            return "";
        }
        return desc.substring(1, desc.length() - 1).replace('/', '.');
    }

    private static int u16(byte[] b, int off) {
        if (b == null || off < 0 || off > b.length - 2) return 0;
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int u32(byte[] b, int off) {
        if (b == null || off < 0 || off > b.length - 4) return 0;
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static int[] readUleb128(byte[] b, int off) {
        if (b == null || off < 0 || off >= b.length) {
            return new int[]{-1, -1};
        }
        int res = 0;
        int shift = 0;
        int p = off;
        int count = 0;
        while (p < b.length && count < 5) {
            int v = b[p++] & 0xFF;
            res |= (v & 0x7F) << shift;
            count++;
            if ((v & 0x80) == 0) {
                return new int[]{res, p};
            }
            shift += 7;
        }
        return new int[]{-1, -1};
    }

    private static String readDexString(byte[] dex, int strIdx) {
        if (dex == null || dex.length < 112 || strIdx < 0) return "";
        int strSize = u32(dex, 56);
        int strOff = u32(dex, 60);
        if (strSize <= 0 || strOff <= 0 || strIdx >= strSize) return "";
        long entryOff = (long) strOff + (long) strIdx * 4L;
        if (entryOff < 0L || entryOff + 4L > dex.length) return "";
        int dataOff = u32(dex, (int) entryOff);
        if (dataOff <= 0 || dataOff >= dex.length) return "";
        int[] uleb = readUleb128(dex, dataOff);
        int p = uleb[1];
        if (p < 0 || p > dex.length) return "";
        int end = p;
        while (end < dex.length && dex[end] != 0) {
            end++;
        }
        return new String(dex, p, end - p, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static int compareDexStringWithAscii(byte[] dex, int strIdx, byte[] asciiTarget) {
        if (dex == null || dex.length < 112 || strIdx < 0) return -1;
        int strSize = u32(dex, 56);
        int strOff = u32(dex, 60);
        if (strSize <= 0 || strOff <= 0 || strIdx >= strSize) return -1;
        long entryOff = (long) strOff + (long) strIdx * 4L;
        if (entryOff < 0L || entryOff + 4L > dex.length) return -1;
        int dataOff = u32(dex, (int) entryOff);
        if (dataOff <= 0 || dataOff >= dex.length) return -1;
        int[] uleb = readUleb128(dex, dataOff);
        int p = uleb[1];
        if (p < 0 || p >= dex.length) return -1;
        for (int i = 0; i < asciiTarget.length; i++) {
            if (p >= dex.length) return -1;
            int db = dex[p] & 0xFF;
            if (db == 0) return -1;
            int codeUnit;
            if (db < 0x80) {
                codeUnit = db;
                p++;
            } else if (db == 0xC0 && p + 1 < dex.length && (dex[p + 1] & 0xFF) == 0x80) {
                codeUnit = 0;
                p += 2;
            } else {
                return 1;
            }
            int tb = asciiTarget[i] & 0xFF;
            if (codeUnit != tb) {
                return codeUnit - tb;
            }
        }
        return (p < dex.length && dex[p] == 0) ? 0 : 1;
    }

    private static int findDexStringIndexAscii(byte[] dex, String ascii) {
        if (dex == null || dex.length < 112 || ascii == null) return -1;
        int strSize = u32(dex, 56);
        int strOff = u32(dex, 60);
        if (strSize <= 0 || strOff <= 0 || (long) strOff + (long) strSize * 4L > dex.length) return -1;
        byte[] target = ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int lo = 0;
        int hi = strSize - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int cmp = compareDexStringWithAscii(dex, mid, target);
            if (cmp == 0) return mid;
            if (cmp < 0) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    private static int findDexTypeIndexAscii(byte[] dex, String typeDescAscii) {
        int strIdx = findDexStringIndexAscii(dex, typeDescAscii);
        if (strIdx < 0) return -1;
        int typeSize = u32(dex, 64);
        int typeOff = u32(dex, 68);
        if (typeSize <= 0 || typeOff <= 0 || (long) typeOff + (long) typeSize * 4L > dex.length) return -1;
        int lo = 0;
        int hi = typeSize - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            int descIdx = u32(dex, typeOff + mid * 4);
            if (descIdx == strIdx) return mid;
            if (descIdx < strIdx) lo = mid + 1;
            else hi = mid - 1;
        }
        return -1;
    }

    private static String getDexType(byte[] dex, int typeIdx) {
        if (dex == null || dex.length < 112 || typeIdx < 0) return "";
        int typeSize = u32(dex, 64);
        int typeOff = u32(dex, 68);
        if (typeSize <= 0 || typeOff <= 0 || typeIdx >= typeSize) return "";
        long entryOff = (long) typeOff + (long) typeIdx * 4L;
        if (entryOff < 0L || entryOff + 4L > dex.length) return "";
        int sIdx = u32(dex, (int) entryOff);
        return readDexString(dex, sIdx);
    }

    private static String getDexProto(byte[] dex, int protoIdx) {
        if (dex == null || dex.length < 112 || protoIdx < 0) return "";
        int protoSize = u32(dex, 72);
        int protoOff = u32(dex, 76);
        if (protoSize <= 0 || protoOff <= 0 || protoIdx >= protoSize) return "";
        long baseL = (long) protoOff + (long) protoIdx * 12L;
        if (baseL < 0L || baseL + 12L > dex.length) return "";
        int base = (int) baseL;
        int retTypeIdx = u32(dex, base + 4);
        int paramsOff = u32(dex, base + 8);
        StringBuilder sb = new StringBuilder("(");
        if (paramsOff > 0 && paramsOff <= dex.length - 4) {
            int cnt = u32(dex, paramsOff);
            if (cnt < 0 || cnt > 256) return "";
            for (int i = 0; i < cnt; i++) {
                long itemOff = (long) paramsOff + 4L + (long) i * 2L;
                if (itemOff < 0L || itemOff + 2L > dex.length) return "";
                int tIdx = u16(dex, (int) itemOff);
                sb.append(getDexType(dex, tIdx));
            }
        } else if (paramsOff < 0) {
            return "";
        }
        sb.append(')').append(getDexType(dex, retTypeIdx));
        return sb.toString();
    }

    private static List<DexCall> extractOnReceiveCalls(byte[] dex, int targetClassTypeIdx) {
        if (dex == null || dex.length < 112 || targetClassTypeIdx < 0) return Collections.emptyList();
        int clsSize = u32(dex, 96);
        int clsOff = u32(dex, 100);
        int methSize = u32(dex, 88);
        int methOff = u32(dex, 92);
        if (clsSize <= 0 || clsOff <= 0 || methSize <= 0 || methOff <= 0) return Collections.emptyList();
        if ((long) clsOff + (long) clsSize * 32L > dex.length) return Collections.emptyList();
        if ((long) methOff + (long) methSize * 8L > dex.length) return Collections.emptyList();

        for (int i = 0; i < clsSize; i++) {
            int base = clsOff + i * 32;
            int cIdx = u32(dex, base);
            if (cIdx != targetClassTypeIdx) continue;
            int classDataOff = u32(dex, base + 24);
            if (classDataOff <= 0 || classDataOff >= dex.length) return Collections.emptyList();

            int[] sf = readUleb128(dex, classDataOff);
            if (sf[0] < 0 || sf[1] <= 0) return Collections.emptyList();
            int[] inf = readUleb128(dex, sf[1]);
            if (inf[0] < 0 || inf[1] <= 0) return Collections.emptyList();
            int[] dm = readUleb128(dex, inf[1]);
            if (dm[0] < 0 || dm[1] <= 0) return Collections.emptyList();
            int[] vm = readUleb128(dex, dm[1]);
            if (vm[0] < 0 || vm[1] <= 0) return Collections.emptyList();
            long totalFields = (long) sf[0] + (long) inf[0];
            if (totalFields < 0L || totalFields > 65536L || dm[0] > 65536 || vm[0] > 65536) {
                return Collections.emptyList();
            }
            int p = vm[1];

            for (int k = 0; k < (int) totalFields; k++) {
                int[] fDiff = readUleb128(dex, p);
                if (fDiff[0] < 0 || fDiff[1] <= 0) return Collections.emptyList();
                int[] fAcc = readUleb128(dex, fDiff[1]);
                if (fAcc[0] < 0 || fAcc[1] <= 0) return Collections.emptyList();
                p = fAcc[1];
            }
            for (int pass = 0; pass < 2; pass++) {
                int count = (pass == 0) ? dm[0] : vm[0];
                int mIdx = 0;
                for (int k = 0; k < count; k++) {
                    int[] d = readUleb128(dex, p);
                    if (d[0] < 0 || d[1] <= 0) return Collections.emptyList();
                    int[] acc = readUleb128(dex, d[1]);
                    if (acc[0] < 0 || acc[1] <= 0) return Collections.emptyList();
                    int[] code = readUleb128(dex, acc[1]);
                    if (code[0] < 0 || code[1] <= 0) return Collections.emptyList();
                    p = code[1];
                    mIdx += d[0];
                    if (mIdx < 0 || mIdx >= methSize) return Collections.emptyList();
                    int mBase = methOff + mIdx * 8;
                    int protoIdx = u16(dex, mBase + 2);
                    int nameIdx = u32(dex, mBase + 4);
                    String mName = readDexString(dex, nameIdx);
                    if ("onReceive".equals(mName)
                            && "(Landroid/content/Context;Landroid/content/Intent;)V".equals(getDexProto(dex, protoIdx))
                            && code[0] > 0 && code[0] <= dex.length - 16) {
                        return decodeMethodCallsFromCodeItem(dex, code[0]);
                    }
                }
            }
            break;
        }
        return Collections.emptyList();
    }

    private static List<DexCall> decodeMethodCallsFromCodeItem(byte[] dex, int codeOff) {
        List<DexCall> out = new ArrayList<>();
        if (dex == null || codeOff <= 0 || codeOff > dex.length - 16) return out;
        int insnsUnits = u32(dex, codeOff + 12);
        int insnsByteStart = codeOff + 16;
        if (insnsUnits <= 0 || (long) insnsByteStart + (long) insnsUnits * 2L > dex.length) return out;
        int methSize = u32(dex, 88);
        int methOff = u32(dex, 92);
        if (methSize <= 0 || methOff <= 0 || (long) methOff + (long) methSize * 8L > dex.length) return out;

        int ip = 0;
        while (ip < insnsUnits && ((long) insnsByteStart + (long) ip * 2L + 2L) <= dex.length) {
            int unit0 = u16(dex, insnsByteStart + ip * 2);
            int op = unit0 & 0xFF;
            if (((op >= 0x6E && op <= 0x72) || (op >= 0x74 && op <= 0x78)) && ip + 2 < insnsUnits) {
                int mIdx = u16(dex, insnsByteStart + (ip + 1) * 2);
                if (mIdx >= 0 && mIdx < methSize) {
                    int mBase = methOff + mIdx * 8;
                    int cIdx = u16(dex, mBase);
                    int pIdx = u16(dex, mBase + 2);
                    int nIdx = u32(dex, mBase + 4);
                    out.add(new DexCall(op, getDexType(dex, cIdx), readDexString(dex, nIdx), getDexProto(dex, pIdx)));
                }
                ip += 3;
                continue;
            }
            if (op == 0x00) {
                int hi = unit0 >>> 8;
                long step = 1L;
                if (hi == 1 && ip + 1 < insnsUnits) {
                    step = (long) u16(dex, insnsByteStart + (ip + 1) * 2) * 2L + 4L;
                } else if (hi == 2 && ip + 1 < insnsUnits) {
                    step = (long) u16(dex, insnsByteStart + (ip + 1) * 2) * 4L + 2L;
                } else if (hi == 3 && ip + 3 < insnsUnits) {
                    long ew = u16(dex, insnsByteStart + (ip + 1) * 2) & 0xFFFFL;
                    long sz = (u16(dex, insnsByteStart + (ip + 2) * 2) & 0xFFFFL)
                            | ((u16(dex, insnsByteStart + (ip + 3) * 2) & 0xFFFFL) << 16);
                    step = (sz * ew + 1L) / 2L + 4L;
                }
                if (step <= 0L || (long) ip + step > (long) insnsUnits) {
                    break;
                }
                ip += (int) step;
            } else if (op == 0x01 || op == 0x04 || op == 0x07
                    || (op >= 0x0A && op <= 0x12)
                    || op == 0x1D || op == 0x1E || op == 0x21 || op == 0x27 || op == 0x28
                    || (op >= 0x7B && op <= 0x8F)
                    || (op >= 0xB0 && op <= 0xCF)) {
                ip += 1;
            } else if (op == 0x02 || op == 0x05 || op == 0x08
                    || op == 0x13 || op == 0x15 || op == 0x16 || op == 0x19 || op == 0x1A || op == 0x1C
                    || op == 0x1F || op == 0x20 || op == 0x22 || op == 0x23 || op == 0x29
                    || (op >= 0x2D && op <= 0x3D)
                    || (op >= 0x44 && op <= 0x6D)
                    || (op >= 0x90 && op <= 0xAF)
                    || (op >= 0xD0 && op <= 0xE2)) {
                ip += 2;
            } else if (op == 0x03 || op == 0x06 || op == 0x09
                    || op == 0x14 || op == 0x17 || op == 0x1B
                    || (op >= 0x24 && op <= 0x26)
                    || (op >= 0x2A && op <= 0x2C)
                    || (op >= 0xFA && op <= 0xFF)) {
                ip += (op >= 0xFA) ? 4 : 3;
            } else if (op == 0x18) {
                ip += 5;
            } else {
                ip += 1;
            }
        }
        return out;
    }
}
