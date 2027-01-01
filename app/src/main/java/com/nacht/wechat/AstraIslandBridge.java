package com.nacht.wechat;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import com.astraisland.sdk.Capsule;
import com.astraisland.sdk.CapsuleTrailing;
import com.astraisland.sdk.EndReason;
import com.astraisland.sdk.IslandActivity;
import com.astraisland.sdk.IslandCallback;
import com.astraisland.sdk.IslandClient;
import com.astraisland.sdk.IslandImage;
import com.astraisland.sdk.IslandResult;
import com.astraisland.sdk.LockScreenVisibility;
import com.astraisland.sdk.MessageCard;
import com.astraisland.sdk.Outro;
import com.astraisland.sdk.TextButton;
import io.github.libxposed.api.XposedInterface;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 星河岛官方 SDK 0.2.0（协议 v8）消息卡片投送与交互桥接（Nacht·微 v1.0.5）。
 *
 * 运行在微信主进程内：
 * 1. 使用 MessageCard + Capsule + 单按钮「标为已读」渲染单行快捷回复卡片；
 * 2. 维护最多 3 个并发会话槽位的 LRU 淘汰，避免第 4 个会话触发 QUOTA_EXCEEDED；
 * 3. 通过 setOwnNotification 关联通知 ID，抑制同源重复通知上岛与系统弹出横幅；
 * 4. 内置单会话 260ms 节流（对齐宿主 250ms 合并窗口）+ 全局 115ms 来源限频（< 10 次/秒）、
 *    RATE_LIMITED 指数退避有限次重试及 SESSION_LOCK 临界区内 65ms 超时原子复检，彻底消除双弹竞态与丢消息；
 * 5. 宿主包可见性兜底统一经 WeChatProcessHook 单一分发入口，且严格校验 com.astraisland.sdk 调用栈。
 */
public final class AstraIslandBridge {
    private AstraIslandBridge() {}

    private static final String TAG = "[NachtWeChat-SDK] ";
    public static final String ACTION_MARK_READ = "mark_read";

    private static final int MAX_CONCURRENT_SLOTS = 3;
    private static final int MAX_AVATAR_EDGE_PX = 192;
    private static final int MAX_RATE_LIMIT_RETRIES = 3;
    private static final long RECONNECT_COOLDOWN_MS = 15_000L;
    private static final long SOURCE_REJECT_BACKOFF_MS = 10_000L;
    private static final long HOST_PROTO_CACHE_MS = 20_000L;
    private static final long MAIN_THREAD_WAIT_MS = 65L;
    private static final long BG_THREAD_WAIT_MS = 320L;
    private static final long MIN_SESSION_UPDATE_INTERVAL_MS = 260L;
    private static final long MIN_GLOBAL_IPC_INTERVAL_MS = 115L;
    private static final long RATE_LIMIT_BASE_RETRY_MS = 280L;

    public static final class SessionRecord {
        public final String activityId;
        public final String convKey;
        public volatile int notifId;
        public volatile ReplyProtocol.RouteHint hint;
        public volatile String sender;
        public volatile String text;
        public volatile Bitmap avatar;
        public volatile PendingIntent openIntent;
        public volatile LockScreenVisibility visibility;
        public volatile long postedAt;
        public volatile long lastSdkPublishElapsed;
        public volatile boolean trailingFlushScheduled;
        public volatile int rateLimitRetryCount;

        SessionRecord(String activityId, String convKey, int notifId) {
            this.activityId = activityId;
            this.convKey = convKey;
            this.notifId = notifId;
        }
    }

    private static final AtomicBoolean CLIENT_INIT_STARTED = new AtomicBoolean(false);
    private static final ThreadLocal<Boolean> IN_SDK_OP = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> IN_HOST_PKG_INTERCEPT = new ThreadLocal<>();

    private static final Object CLIENT_LOCK = new Object();
    private static volatile Context sAppCtx;
    private static volatile IslandClient sClient;
    private static volatile long sLastConnectAttemptElapsed = 0L;
    private static volatile long sSourceRejectedUntilElapsed = 0L;
    private static volatile long sLastGlobalSdkIpcElapsed = 0L;

    private static volatile int sVerifiedHostProto = -1;
    private static volatile long sHostProtoCheckedElapsed = 0L;

    private static final Object SESSION_LOCK = new Object();
    private static final LinkedHashMap<String, SessionRecord> ACTIVE_SESSIONS =
            new LinkedHashMap<>(8, 0.75f, true);
    private static final ConcurrentHashMap<String, Integer> CONV_NOTIF_IDS =
            new ConcurrentHashMap<>(16);

    private static final Handler MAIN_TIMER_HANDLER = new Handler(Looper.getMainLooper());
    private static final ThreadPoolExecutor SDK_WORKER = createSdkWorker();

    private static ThreadPoolExecutor createSdkWorker() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "NachtWeChat-IslandSdk");
                        t.setDaemon(true);
                        return t;
                    }
                }
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    public static void initIfNeeded(Context ctx) {
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        sAppCtx = appCtx;
        WeChatProcessHook.ensureUnifiedPackageInfoHookInstalled(appCtx);

        if (CLIENT_INIT_STARTED.compareAndSet(false, true)) {
            synchronized (CLIENT_LOCK) {
                IN_SDK_OP.set(Boolean.TRUE);
                try {
                    sLastConnectAttemptElapsed = SystemClock.elapsedRealtime();
                    IslandClient client = new IslandClient(appCtx);
                    client.setCallback(new SdkCallback());
                    sClient = client;
                    client.connect();
                    HookCompat.log(TAG + "IslandClient initialized sdk=" + IslandClient.SDK_VERSION
                            + " proto=" + IslandClient.PROTOCOL_VERSION);
                } catch (Throwable t) {
                    HookCompat.log(TAG + "IslandClient init error: " + t.getMessage(), t);
                } finally {
                    IN_SDK_OP.remove();
                }
            }
            return;
        }

        IslandClient existing = sClient;
        if (existing != null && !existing.isReady()) {
            IslandClient.State st = existing.getState();
            if (st == IslandClient.State.NOT_INSTALLED || st == IslandClient.State.REJECTED) {
                long now = SystemClock.elapsedRealtime();
                if ((now - sLastConnectAttemptElapsed) >= RECONNECT_COOLDOWN_MS) {
                    sLastConnectAttemptElapsed = now;
                    sHostProtoCheckedElapsed = 0L;
                    IN_SDK_OP.set(Boolean.TRUE);
                    try {
                        existing.connect();
                    } catch (Throwable ignored) {
                    } finally {
                        IN_SDK_OP.remove();
                    }
                }
            }
        }
    }

    public static boolean canAttemptSdkPublish(Context ctx) {
        initIfNeeded(ctx);
        IslandClient client = sClient;
        if (client == null || !client.isReady()) {
            return false;
        }
        return SystemClock.elapsedRealtime() >= sSourceRejectedUntilElapsed;
    }

    public static Integer getActiveConversationNotifId(String convKey) {
        if (TextUtils.isEmpty(convKey)) return null;
        synchronized (SESSION_LOCK) {
            for (SessionRecord rec : ACTIVE_SESSIONS.values()) {
                if (rec != null && convKey.equals(rec.convKey) && rec.notifId > 0) {
                    return rec.notifId;
                }
            }
        }
        return CONV_NOTIF_IDS.get(convKey);
    }

    public static void rememberConversationNotifId(String convKey, int notifId) {
        if (TextUtils.isEmpty(convKey) || notifId <= 0) return;
        if (CONV_NOTIF_IDS.size() > 128) {
            CONV_NOTIF_IDS.clear();
        }
        CONV_NOTIF_IDS.put(convKey, notifId);
    }

    public static boolean tryPublishMessage(final Context ctx,
                                            final String convKey,
                                            final int ownNotifId,
                                            final String displayTarget,
                                            final String cleanBodyText,
                                            final Notification notification,
                                            final ReplyProtocol.RouteHint hint) {
        if (ctx == null || TextUtils.isEmpty(convKey) || notification == null || hint == null) {
            return false;
        }
        if (hint.blacklistedTarget || !canAttemptSdkPublish(ctx)) {
            return false;
        }

        final String activityId = buildActivityId(convKey);
        final String safeSender = safeNonBlank(displayTarget, "微信消息", 96);
        final String safeText = safeNonBlank(cleanBodyText, "[新消息]", 1200);
        final Bitmap safeAvatar = extractSafeAvatarBitmap(ctx, notification);
        final PendingIntent openIntent = notification.contentIntent;
        final LockScreenVisibility lockVis = mapLockScreenVisibility(notification.visibility);
        final ReplyProtocol.RouteHint hintSnapshot = hint.copy();
        hintSnapshot.notifTag = null;
        hintSnapshot.notifId = ownNotifId;

        final AtomicBoolean timedOut = new AtomicBoolean(false);

        Callable<Boolean> task = new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return publishOnSdkWorker(
                        activityId,
                        convKey,
                        ownNotifId,
                        safeSender,
                        safeText,
                        safeAvatar,
                        openIntent,
                        lockVis,
                        hintSnapshot,
                        timedOut
                );
            }
        };

        long waitMs = (Looper.myLooper() == Looper.getMainLooper())
                ? MAIN_THREAD_WAIT_MS
                : BG_THREAD_WAIT_MS;
        Future<Boolean> future = null;
        try {
            future = SDK_WORKER.submit(task);
            Boolean ok = future.get(waitMs, TimeUnit.MILLISECONDS);
            return Boolean.TRUE.equals(ok);
        } catch (Throwable t) {
            if (future != null) {
                future.cancel(false);
            }
            // Atomically flip timedOut and remove ACTIVE_SESSIONS under SESSION_LOCK so zero TOCTOU exists
            cleanupSessionOnCallerTimeoutFallback(activityId, convKey, timedOut);
            HookCompat.log(TAG + "tryPublishMessage fallback to notification path: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private static void cleanupSessionOnCallerTimeoutFallback(final String activityId,
                                                              final String convKey,
                                                              final AtomicBoolean timedOut) {
        boolean hadActive;
        synchronized (SESSION_LOCK) {
            timedOut.set(true);
            hadActive = (ACTIVE_SESSIONS.remove(activityId) != null);
        }
        if (!TextUtils.isEmpty(convKey)) {
            CONV_NOTIF_IDS.remove(convKey);
        }
        if (hadActive) {
            SDK_WORKER.execute(new Runnable() {
                @Override
                public void run() {
                    IslandClient client = sClient;
                    if (client != null && client.isReady()) {
                        try {
                            client.end(activityId);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }
    }

    private static void scheduleTrailingUpdate(final String activityId, long delayMs) {
        if (TextUtils.isEmpty(activityId)) return;
        MAIN_TIMER_HANDLER.postDelayed(new Runnable() {
            @Override
            public void run() {
                SDK_WORKER.execute(new Runnable() {
                    @Override
                    public void run() {
                        flushDeferredUpdateOnWorker(activityId);
                    }
                });
            }
        }, Math.max(50L, delayMs));
    }

    private static long computeGlobalThrottleDelayMs(long nowElapsed) {
        long lastGlobal = sLastGlobalSdkIpcElapsed;
        if (lastGlobal <= 0L) return 0L;
        long sinceGlobal = nowElapsed - lastGlobal;
        if (sinceGlobal >= 0L && sinceGlobal < MIN_GLOBAL_IPC_INTERVAL_MS) {
            return MIN_GLOBAL_IPC_INTERVAL_MS - sinceGlobal;
        }
        return 0L;
    }

    private static void flushDeferredUpdateOnWorker(String activityId) {
        IslandClient client = sClient;
        if (client == null || !client.isReady()) {
            synchronized (SESSION_LOCK) {
                SessionRecord pending = ACTIVE_SESSIONS.get(activityId);
                if (pending != null) {
                    pending.trailingFlushScheduled = false;
                }
            }
            return;
        }

        SessionRecord rec;
        long nowElapsed = SystemClock.elapsedRealtime();
        synchronized (SESSION_LOCK) {
            rec = ACTIVE_SESSIONS.get(activityId);
            if (rec == null) return;
            long globalWait = computeGlobalThrottleDelayMs(nowElapsed);
            if (globalWait > 0L) {
                rec.trailingFlushScheduled = true;
                scheduleTrailingUpdate(activityId, globalWait);
                return;
            }
            rec.trailingFlushScheduled = false;
        }

        IslandActivity activity = buildIslandActivity(rec, false, true);
        if (activity == null) return;

        sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
        IslandResult res = client.update(activity);
        if (res == IslandResult.IMAGE_REJECTED && rec.avatar != null) {
            rec.avatar = null;
            IslandActivity noAvatarAct = buildIslandActivity(rec, false, true);
            if (noAvatarAct != null) {
                sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
                res = client.update(noAvatarAct);
            }
        }
        if (res != null && res.getAccepted()) {
            rec.lastSdkPublishElapsed = SystemClock.elapsedRealtime();
            rec.rateLimitRetryCount = 0;
            return;
        }
        if (res == IslandResult.RATE_LIMITED || res == IslandResult.BUSY) {
            // 保留 ACTIVE_SESSIONS 并做有限次指数退避补偿刷新（最多 3 次），防止静默丢失最新一条消息正文
            boolean retry = false;
            long retryDelay = RATE_LIMIT_BASE_RETRY_MS;
            synchronized (SESSION_LOCK) {
                if (ACTIVE_SESSIONS.get(activityId) == rec && rec.rateLimitRetryCount < MAX_RATE_LIMIT_RETRIES) {
                    int attempt = rec.rateLimitRetryCount;
                    rec.rateLimitRetryCount = attempt + 1;
                    retryDelay = RATE_LIMIT_BASE_RETRY_MS * (1L << attempt);
                    if (!rec.trailingFlushScheduled) {
                        rec.trailingFlushScheduled = true;
                        retry = true;
                    }
                }
            }
            if (retry) {
                scheduleTrailingUpdate(activityId, retryDelay);
            }
            return;
        }
        if (res == IslandResult.SOURCE_DISABLED
                || res == IslandResult.KIND_DISABLED
                || res == IslandResult.NO_PERMISSION) {
            synchronized (SESSION_LOCK) {
                SessionRecord cur = ACTIVE_SESSIONS.remove(activityId);
                if (cur != null && !TextUtils.isEmpty(cur.convKey)) {
                    CONV_NOTIF_IDS.remove(cur.convKey);
                }
            }
        }
    }

    private static boolean publishOnSdkWorker(String activityId,
                                              String convKey,
                                              int ownNotifId,
                                              String sender,
                                              String text,
                                              Bitmap avatar,
                                              PendingIntent openIntent,
                                              LockScreenVisibility lockVis,
                                              ReplyProtocol.RouteHint hintSnapshot,
                                              AtomicBoolean timedOut) {
        IslandClient client = sClient;
        if (client == null || !client.isReady()) {
            return false;
        }

        SessionRecord record;
        boolean existed;
        String evictActivityId = null;
        long nowWall = System.currentTimeMillis();
        long nowElapsed = SystemClock.elapsedRealtime();

        synchronized (SESSION_LOCK) {
            if (timedOut != null && timedOut.get()) {
                return false;
            }
            record = ACTIVE_SESSIONS.get(activityId);
            existed = (record != null);
            long throttleDelayMs = 0L;

            if (!existed) {
                if (ACTIVE_SESSIONS.size() >= MAX_CONCURRENT_SLOTS) {
                    Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
                    if (it.hasNext()) {
                        Map.Entry<String, SessionRecord> oldest = it.next();
                        evictActivityId = oldest.getKey();
                        SessionRecord evictedRec = oldest.getValue();
                        if (evictedRec != null && !TextUtils.isEmpty(evictedRec.convKey)) {
                            CONV_NOTIF_IDS.remove(evictedRec.convKey);
                        }
                        it.remove();
                    }
                }
                record = new SessionRecord(activityId, convKey, ownNotifId);
            } else {
                if (nowWall <= record.postedAt) {
                    nowWall = record.postedAt + 1L;
                }
                long sessionWait = 0L;
                long sinceLast = nowElapsed - record.lastSdkPublishElapsed;
                if (record.lastSdkPublishElapsed > 0L && sinceLast >= 0L && sinceLast < MIN_SESSION_UPDATE_INTERVAL_MS) {
                    sessionWait = MIN_SESSION_UPDATE_INTERVAL_MS - sinceLast;
                }
                long globalWait = computeGlobalThrottleDelayMs(nowElapsed);
                throttleDelayMs = Math.max(sessionWait, globalWait);
            }

            record.notifId = ownNotifId;
            record.hint = hintSnapshot;
            record.sender = sender;
            record.text = text;
            if (avatar != null || record.avatar == null) {
                record.avatar = avatar;
            }
            record.openIntent = openIntent;
            record.visibility = lockVis;
            record.postedAt = nowWall;
            record.rateLimitRetryCount = 0;

            if (existed && throttleDelayMs > 0L) {
                ACTIVE_SESSIONS.put(activityId, record);
                boolean scheduleNow = !record.trailingFlushScheduled;
                record.trailingFlushScheduled = true;
                rememberConversationNotifId(convKey, ownNotifId);
                if (scheduleNow) {
                    scheduleTrailingUpdate(activityId, throttleDelayMs);
                }
                return true;
            }
        }

        if (!TextUtils.isEmpty(evictActivityId) && !evictActivityId.equals(activityId)) {
            try {
                sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
                client.end(evictActivityId);
            } catch (Throwable ignored) {
            }
        }

        // For a brand-new start(), respect global 115ms source-wide spacing briefly if still within caller wait budget
        if (!existed) {
            long globalWait = computeGlobalThrottleDelayMs(SystemClock.elapsedRealtime());
            if (globalWait > 0L && globalWait <= 35L) {
                try {
                    Thread.sleep(globalWait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        boolean abortBeforeIpc = false;
        synchronized (SESSION_LOCK) {
            if (timedOut != null && timedOut.get()) {
                ACTIVE_SESSIONS.remove(activityId);
                abortBeforeIpc = true;
            }
        }
        if (abortBeforeIpc) {
            CONV_NOTIF_IDS.remove(convKey);
            if (existed) {
                try {
                    client.end(activityId);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }

        IslandActivity activity = buildIslandActivity(record, true, true);
        if (activity == null) {
            return false;
        }

        sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
        IslandResult res = existed ? client.update(activity) : client.start(activity);
        if (res == IslandResult.IMAGE_REJECTED && record.avatar != null) {
            record.avatar = null;
            IslandActivity noAvatarAct = buildIslandActivity(record, true, true);
            if (noAvatarAct != null) {
                sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
                res = existed ? client.update(noAvatarAct) : client.start(noAvatarAct);
            }
        }
        if (res == IslandResult.QUOTA_EXCEEDED) {
            evictOneHostSessionOnOverflow(client, activityId);
            sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
            res = client.start(activity);
        }

        // CRITICAL ATOMIC COMMIT (Audit #6): re-verify timedOut INSIDE SESSION_LOCK right before ACTIVE_SESSIONS.put
        boolean accepted = (res != null && res.getAccepted());
        boolean rateLimitedExisting = (!accepted && existed && (res == IslandResult.RATE_LIMITED || res == IslandResult.BUSY));
        boolean cancelledInLock = false;
        boolean scheduleRateLimitRetry = false;

        synchronized (SESSION_LOCK) {
            if (timedOut != null && timedOut.get()) {
                ACTIVE_SESSIONS.remove(activityId);
                cancelledInLock = true;
            } else if (accepted) {
                record.lastSdkPublishElapsed = SystemClock.elapsedRealtime();
                record.rateLimitRetryCount = 0;
                ACTIVE_SESSIONS.put(activityId, record);
            } else if (rateLimitedExisting) {
                ACTIVE_SESSIONS.put(activityId, record);
                record.rateLimitRetryCount = 1;
                if (!record.trailingFlushScheduled) {
                    record.trailingFlushScheduled = true;
                    scheduleRateLimitRetry = true;
                }
            } else {
                ACTIVE_SESSIONS.remove(activityId);
            }
        }

        if (cancelledInLock) {
            CONV_NOTIF_IDS.remove(convKey);
            if (existed || accepted) {
                try {
                    client.end(activityId);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }

        if (accepted) {
            rememberConversationNotifId(convKey, ownNotifId);
            return true;
        }

        if (rateLimitedExisting) {
            rememberConversationNotifId(convKey, ownNotifId);
            if (scheduleRateLimitRetry) {
                scheduleTrailingUpdate(activityId, RATE_LIMIT_BASE_RETRY_MS);
            }
            return true;
        }

        CONV_NOTIF_IDS.remove(convKey);
        if (existed) {
            try {
                client.end(activityId);
            } catch (Throwable ignored) {
            }
        }
        if (res == IslandResult.SOURCE_DISABLED
                || res == IslandResult.KIND_DISABLED
                || res == IslandResult.NO_PERMISSION) {
            sSourceRejectedUntilElapsed = SystemClock.elapsedRealtime() + SOURCE_REJECT_BACKOFF_MS;
        }
        HookCompat.log(TAG + "SDK publish not accepted: result=" + res + " id=" + activityId);
        return false;
    }

    private static void evictOneHostSessionOnOverflow(IslandClient client, String keepActivityId) {
        try {
            List<String> mine = client.listMine();
            if (mine == null || mine.isEmpty()) return;
            String victim = null;
            synchronized (SESSION_LOCK) {
                for (String trackedId : ACTIVE_SESSIONS.keySet()) {
                    if (!keepActivityId.equals(trackedId) && mine.contains(trackedId)) {
                        victim = trackedId;
                        break;
                    }
                }
            }
            if (victim == null) {
                for (String liveId : mine) {
                    if (liveId != null && !liveId.equals(keepActivityId)) {
                        victim = liveId;
                        break;
                    }
                }
            }
            if (!TextUtils.isEmpty(victim)) {
                synchronized (SESSION_LOCK) {
                    SessionRecord removed = ACTIVE_SESSIONS.remove(victim);
                    if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
                        CONV_NOTIF_IDS.remove(removed.convKey);
                    }
                }
                client.end(victim);
            }
        } catch (Throwable ignored) {
        }
    }

    private static IslandActivity buildIslandActivity(SessionRecord rec,
                                                      boolean alertOnStart,
                                                      boolean alertOnUpdate) {
        if (rec == null) return null;
        try {
            IslandImage avatarImg = null;
            Bitmap bmp = rec.avatar;
            if (bmp != null && !bmp.isRecycled()) {
                try {
                    avatarImg = IslandImage.picture(bmp);
                } catch (Throwable ignored) {
                    avatarImg = null;
                }
            }

            String capsuleLabel = safeNonBlank(rec.sender, "微信", 24);
            String singleLinePreview = collapseSingleLine(rec.text);
            String capsulePreview = safeNonBlank(singleLinePreview, "[新消息]", 64);
            String cardSender = safeNonBlank(rec.sender, "微信消息", 96);
            String cardBody = safeNonBlank(rec.text, "[新消息]", 1200);

            Capsule capsule = new Capsule.Builder(avatarImg != null ? avatarImg : IslandImage.appIcon())
                    .setLabel(capsuleLabel)
                    .setTrailing(CapsuleTrailing.text(capsulePreview))
                    .build();

            MessageCard.Builder cardBuilder = new MessageCard.Builder(cardSender, cardBody)
                    .setReplyEnabled(true)
                    .addButton(new TextButton(ACTION_MARK_READ, "标为已读"));
            if (avatarImg != null) {
                cardBuilder.setAvatar(avatarImg);
            }
            MessageCard card = cardBuilder.build();

            IslandActivity.Builder actBuilder = new IslandActivity.Builder(rec.activityId, capsule, card)
                    .setPostedAt(rec.postedAt > 0L ? rec.postedAt : System.currentTimeMillis())
                    .setAlertOnStart(alertOnStart)
                    .setAlertOnUpdate(alertOnUpdate)
                    .setLockScreenVisibility(rec.visibility != null ? rec.visibility : LockScreenVisibility.PUBLIC);

            if (rec.notifId > 0) {
                actBuilder.setOwnNotification(rec.notifId, null);
            }
            if (rec.openIntent != null) {
                actBuilder.setOpenIntent(rec.openIntent);
            }
            return actBuilder.build();
        } catch (Throwable t) {
            HookCompat.log(TAG + "buildIslandActivity error: " + t.getMessage(), t);
            return null;
        }
    }

    public static void finishSessionWithOutro(final String activityId,
                                              final boolean success,
                                              final String outroText) {
        if (TextUtils.isEmpty(activityId)) return;
        SessionRecord removed;
        synchronized (SESSION_LOCK) {
            removed = ACTIVE_SESSIONS.remove(activityId);
        }
        if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
            CONV_NOTIF_IDS.remove(removed.convKey);
        }
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                try {
                    sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
                    if (!TextUtils.isEmpty(outroText)) {
                        client.end(activityId, new Outro(success, safeNonBlank(outroText, "已完成", 24)));
                    } else {
                        client.end(activityId);
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static void restoreCardAfterFailedReply(final SessionRecord rec) {
        if (rec == null || TextUtils.isEmpty(rec.activityId)) return;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                try {
                    IslandActivity restored = buildIslandActivity(rec, false, false);
                    if (restored != null) {
                        sLastGlobalSdkIpcElapsed = SystemClock.elapsedRealtime();
                        IslandResult r = client.update(restored);
                        if (r != null && (r.getAccepted() || r == IslandResult.RATE_LIMITED || r == IslandResult.BUSY)) {
                            synchronized (SESSION_LOCK) {
                                if (ACTIVE_SESSIONS.size() < MAX_CONCURRENT_SLOTS
                                        || ACTIVE_SESSIONS.containsKey(rec.activityId)) {
                                    ACTIVE_SESSIONS.put(rec.activityId, rec);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    public static void endByConversation(final String convKey,
                                         final String peerUid,
                                         final String normTitle) {
        final List<String> toEnd = new ArrayList<>(2);
        synchronized (SESSION_LOCK) {
            Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, SessionRecord> entry = it.next();
                SessionRecord rec = entry.getValue();
                if (rec == null) continue;
                boolean match = false;
                if (!TextUtils.isEmpty(convKey) && convKey.equals(rec.convKey)) {
                    match = true;
                } else if (rec.hint != null) {
                    if (!TextUtils.isEmpty(peerUid) && peerUid.equals(rec.hint.peerUid)) {
                        match = true;
                    } else if (TextUtils.isEmpty(peerUid) && TextUtils.isEmpty(rec.hint.peerUid)
                            && !TextUtils.isEmpty(normTitle)
                            && normTitle.equals(PeerCache.normalizeTitle(rec.sender))) {
                        match = true;
                    }
                }
                if (match) {
                    toEnd.add(rec.activityId);
                    if (!TextUtils.isEmpty(rec.convKey)) {
                        CONV_NOTIF_IDS.remove(rec.convKey);
                    }
                    it.remove();
                }
            }
        }
        if (!TextUtils.isEmpty(convKey)) {
            CONV_NOTIF_IDS.remove(convKey);
        }
        if (toEnd.isEmpty()) return;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                for (String actId : toEnd) {
                    try {
                        client.end(actId);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void endByZeroUnreadBatch(final Set<String> zeroUids,
                                            final Map<String, Integer> unambiguousZeroTitles) {
        final boolean hasUids = zeroUids != null && !zeroUids.isEmpty();
        final boolean hasTitles = unambiguousZeroTitles != null && !unambiguousZeroTitles.isEmpty();
        if (!hasUids && !hasTitles) return;

        final List<String> toEnd = new ArrayList<>();
        synchronized (SESSION_LOCK) {
            if (ACTIVE_SESSIONS.isEmpty()) return;
            long nowWall = System.currentTimeMillis();
            Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, SessionRecord> entry = it.next();
                SessionRecord rec = entry.getValue();
                if (rec == null || (nowWall - rec.postedAt) < 850L) continue;
                String recUid = rec.hint != null ? rec.hint.peerUid : "";
                boolean matched = false;
                if (!TextUtils.isEmpty(recUid)) {
                    matched = hasUids && zeroUids.contains(recUid);
                } else if (hasTitles) {
                    String normSender = PeerCache.normalizeTitle(rec.sender);
                    if (!TextUtils.isEmpty(normSender)) {
                        int recType = rec.hint != null ? rec.hint.chatType : ReplyProtocol.WX_CHAT_UNKNOWN;
                        Integer exactType = unambiguousZeroTitles.get(normSender);
                        if (exactType != null && (recType == ReplyProtocol.WX_CHAT_UNKNOWN || recType == exactType)) {
                            matched = true;
                        }
                    }
                }
                if (matched) {
                    toEnd.add(rec.activityId);
                    if (!TextUtils.isEmpty(rec.convKey)) {
                        CONV_NOTIF_IDS.remove(rec.convKey);
                    }
                    it.remove();
                }
            }
        }
        if (toEnd.isEmpty()) return;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                for (String actId : toEnd) {
                    try {
                        client.end(actId);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void endByNotificationId(int notifId) {
        if (notifId <= 0) return;
        String matchedActId = null;
        synchronized (SESSION_LOCK) {
            Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, SessionRecord> entry = it.next();
                SessionRecord rec = entry.getValue();
                if (rec != null && rec.notifId == notifId) {
                    matchedActId = rec.activityId;
                    if (!TextUtils.isEmpty(rec.convKey)) {
                        CONV_NOTIF_IDS.remove(rec.convKey);
                    }
                    it.remove();
                    break;
                }
            }
        }
        if (matchedActId == null) return;
        final String actIdToEnd = matchedActId;
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client != null && client.isReady()) {
                    try {
                        client.end(actIdToEnd);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    public static void endAllActive() {
        synchronized (SESSION_LOCK) {
            ACTIVE_SESSIONS.clear();
        }
        CONV_NOTIF_IDS.clear();
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client != null && client.isReady()) {
                    try {
                        client.endAll();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private static void reconcileSessionsOnReady() {
        SDK_WORKER.execute(new Runnable() {
            @Override
            public void run() {
                IslandClient client = sClient;
                if (client == null || !client.isReady()) return;
                try {
                    List<String> liveOnHost = client.listMine();
                    Set<String> hostSet = new HashSet<>();
                    if (liveOnHost != null) {
                        for (String id : liveOnHost) {
                            if (!TextUtils.isEmpty(id)) hostSet.add(id);
                        }
                    }
                    List<String> orphanOnHost = new ArrayList<>();
                    synchronized (SESSION_LOCK) {
                        Iterator<Map.Entry<String, SessionRecord>> it = ACTIVE_SESSIONS.entrySet().iterator();
                        while (it.hasNext()) {
                            Map.Entry<String, SessionRecord> entry = it.next();
                            if (!hostSet.contains(entry.getKey())) {
                                SessionRecord rec = entry.getValue();
                                if (rec != null && !TextUtils.isEmpty(rec.convKey)) {
                                    CONV_NOTIF_IDS.remove(rec.convKey);
                                }
                                it.remove();
                            }
                        }
                        for (String hostId : hostSet) {
                            if (!ACTIVE_SESSIONS.containsKey(hostId)) {
                                orphanOnHost.add(hostId);
                            }
                        }
                    }
                    for (String orphanId : orphanOnHost) {
                        try {
                            client.end(orphanId);
                        } catch (Throwable ignored) {
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static final class SdkCallback extends IslandCallback {
        @Override
        public void onStateChanged(IslandClient.State state) {
            HookCompat.log(TAG + "IslandClient state -> " + state);
            if (state == IslandClient.State.READY) {
                sSourceRejectedUntilElapsed = 0L;
                reconcileSessionsOnReady();
            } else if (state == IslandClient.State.NOT_INSTALLED || state == IslandClient.State.REJECTED) {
                synchronized (SESSION_LOCK) {
                    ACTIVE_SESSIONS.clear();
                }
                CONV_NOTIF_IDS.clear();
            }
        }

        @Override
        public void onReply(String activityId, String text) {
            SessionRecord rec;
            synchronized (SESSION_LOCK) {
                rec = ACTIVE_SESSIONS.get(activityId);
            }
            if (rec == null) {
                finishSessionWithOutro(activityId, false, "会话已过期");
                return;
            }
            WeChatProcessHook.handleSdkReplyFromIsland(sAppCtx, rec, text);
        }

        @Override
        public void onAction(String activityId, String actionId) {
            if (!ACTION_MARK_READ.equals(actionId)) {
                return;
            }
            SessionRecord rec;
            synchronized (SESSION_LOCK) {
                rec = ACTIVE_SESSIONS.get(activityId);
            }
            if (rec == null) {
                finishSessionWithOutro(activityId, true, "已标为已读");
                return;
            }
            WeChatProcessHook.handleSdkMarkReadFromIsland(sAppCtx, rec);
        }

        @Override
        public void onDismissed(String activityId) {
            SessionRecord removed;
            synchronized (SESSION_LOCK) {
                removed = ACTIVE_SESSIONS.remove(activityId);
            }
            if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
                CONV_NOTIF_IDS.remove(removed.convKey);
            }
            final String idToEnd = activityId;
            SDK_WORKER.execute(new Runnable() {
                @Override
                public void run() {
                    IslandClient client = sClient;
                    if (client != null && client.isReady() && !TextUtils.isEmpty(idToEnd)) {
                        try {
                            client.end(idToEnd);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }

        @Override
        public void onEnded(String activityId, EndReason reason) {
            SessionRecord removed;
            synchronized (SESSION_LOCK) {
                removed = ACTIVE_SESSIONS.remove(activityId);
            }
            if (removed != null && !TextUtils.isEmpty(removed.convKey)) {
                CONV_NOTIF_IDS.remove(removed.convKey);
            }
        }
    }

    /**
     * Strictly matches com.astraisland.sdk.* frames (or explicit IN_SDK_OP connect guard) ONLY —
     * never matches com.nacht.wechat.* so AstraIslandBridge's own hook frames never self-trigger!
     */
    private static boolean isSdkCallerOnStack() {
        if (Boolean.TRUE.equals(IN_SDK_OP.get())) {
            return true;
        }
        StackTraceElement[] frames = Thread.currentThread().getStackTrace();
        if (frames == null) return false;
        int limit = Math.min(frames.length, 32);
        for (int i = 2; i < limit; i++) {
            StackTraceElement el = frames[i];
            if (el == null) continue;
            String cn = el.getClassName();
            if (cn != null && cn.startsWith("com.astraisland.sdk.")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Invoked from WeChatProcessHook's single unified getPackageInfo router when pkg == com.astraflow.tool.
     */
    public static Object interceptHostPackageInfo(Context fallbackCtx, XposedInterface.Chain chain) throws Throwable {
        if (Boolean.TRUE.equals(IN_HOST_PKG_INTERCEPT.get())) {
            return chain.proceed();
        }
        IN_HOST_PKG_INTERCEPT.set(Boolean.TRUE);
        try {
            Context activeCtx = sAppCtx != null ? sAppCtx : fallbackCtx;
            try {
                Object real = chain.proceed();
                if (real instanceof PackageInfo) {
                    PackageInfo pi = (PackageInfo) real;
                    if (pi.applicationInfo != null && pi.applicationInfo.metaData != null) {
                        int proto = pi.applicationInfo.metaData.getInt(ReplyProtocol.META_HOST_PROTOCOL, 0);
                        if (proto > 0) {
                            sVerifiedHostProto = proto;
                            sHostProtoCheckedElapsed = SystemClock.elapsedRealtime();
                            return pi;
                        }
                    }
                }
                if (!isSdkCallerOnStack()) {
                    return real;
                }
                PackageInfo fallback = buildVerifiedHostPackageInfo(activeCtx);
                return fallback != null ? fallback : real;
            } catch (Throwable t) {
                if (isSdkCallerOnStack()) {
                    PackageInfo fallback = buildVerifiedHostPackageInfo(activeCtx);
                    if (fallback != null) {
                        return fallback;
                    }
                }
                throw t;
            }
        } finally {
            IN_HOST_PKG_INTERCEPT.remove();
        }
    }

    private static PackageInfo buildVerifiedHostPackageInfo(Context ctx) {
        int proto = resolveVerifiedHostProtocol(ctx);
        if (proto <= 0) {
            return null;
        }
        PackageInfo pi = new PackageInfo();
        pi.packageName = ReplyProtocol.ASTRAFLOW_PKG;
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = ReplyProtocol.ASTRAFLOW_PKG;
        Bundle meta = new Bundle();
        meta.putInt(ReplyProtocol.META_HOST_PROTOCOL, proto);
        ai.metaData = meta;
        pi.applicationInfo = ai;
        return pi;
    }

    private static int resolveVerifiedHostProtocol(Context ctx) {
        long now = SystemClock.elapsedRealtime();
        if (sVerifiedHostProto >= 0 && (now - sHostProtoCheckedElapsed) < HOST_PROTO_CACHE_MS) {
            return sVerifiedHostProto;
        }
        sHostProtoCheckedElapsed = now;
        if (ctx == null || Build.VERSION.SDK_INT < 26) {
            return Math.max(0, sVerifiedHostProto);
        }
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = nm.getNotificationChannel(ReplyProtocol.HOST_PROTO_CHANNEL_ID);
                if (ch != null && ch.getName() != null) {
                    String raw = ch.getName().toString();
                    if (raw.startsWith("PROTO|")) {
                        String[] parts = raw.split("\\|");
                        if (parts.length >= 2) {
                            int parsed = Integer.parseInt(parts[1].trim());
                            sVerifiedHostProto = Math.max(0, parsed);
                            return sVerifiedHostProto;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return Math.max(0, sVerifiedHostProto);
    }

    private static String buildActivityId(String convKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(("nachtwx:v1:" + convKey).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("nwx_");
            for (int i = 0; i < 12 && i < digest.length; i++) {
                int v = digest[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return "nwx_" + Math.abs(convKey.hashCode());
        }
    }

    private static LockScreenVisibility mapLockScreenVisibility(int notifVis) {
        if (notifVis == Notification.VISIBILITY_SECRET) {
            return LockScreenVisibility.HIDDEN;
        }
        if (notifVis == Notification.VISIBILITY_PRIVATE) {
            return LockScreenVisibility.TITLE_ONLY;
        }
        return LockScreenVisibility.PUBLIC;
    }

    private static boolean isUnicodeSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c);
    }

    private static String trimUnicodeWhitespace(String raw) {
        if (raw == null) return "";
        int len = raw.length();
        int start = 0;
        while (start < len && isUnicodeSpace(raw.charAt(start))) {
            start++;
        }
        int end = len;
        while (end > start && isUnicodeSpace(raw.charAt(end - 1))) {
            end--;
        }
        return (start == 0 && end == len) ? raw : raw.substring(start, end);
    }

    private static boolean isUnicodeBlank(String s) {
        if (s == null || s.isEmpty()) return true;
        for (int i = 0; i < s.length(); i++) {
            if (!isUnicodeSpace(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String collapseSingleLine(String text) {
        if (TextUtils.isEmpty(text)) return "";
        String replaced = text.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').replace('\u3000', ' ');
        return trimUnicodeWhitespace(replaced);
    }

    /**
     * Aligns strictly with AstraIsland SDK Checks.requireText:
     * - Strips & rejects Unicode/full-width whitespace (matching Kotlin CharSequence.isBlank()).
     * - Caps BOTH codePointCount and UTF-16 String.length() <= maxUtf16Len without splitting surrogates.
     */
    private static String safeNonBlank(String raw, String fallback, int maxUtf16Len) {
        int safeLimit = Math.max(2, maxUtf16Len);
        String fb = trimUnicodeWhitespace(fallback);
        if (isUnicodeBlank(fb)) {
            fb = "微信";
        }
        String s = trimUnicodeWhitespace(raw);
        if (isUnicodeBlank(s)) {
            s = fb;
        }
        if (s.length() > safeLimit) {
            int cut = safeLimit - 1;
            if (cut > 0 && Character.isHighSurrogate(s.charAt(cut - 1))) {
                cut--;
            }
            if (cut <= 0) {
                s = fb;
            } else {
                String prefix = trimUnicodeWhitespace(s.substring(0, cut));
                s = isUnicodeBlank(prefix) ? fb : (prefix + "…");
            }
        }
        int cpCount = s.codePointCount(0, s.length());
        if (cpCount > safeLimit) {
            int endIdx = s.offsetByCodePoints(0, Math.max(1, safeLimit - 1));
            String prefix = trimUnicodeWhitespace(s.substring(0, endIdx));
            s = isUnicodeBlank(prefix) ? fb : (prefix + "…");
        }
        if (s.length() > safeLimit) {
            int hardCut = safeLimit;
            if (hardCut > 0 && Character.isHighSurrogate(s.charAt(hardCut - 1))) {
                hardCut--;
            }
            s = hardCut > 0 ? trimUnicodeWhitespace(s.substring(0, hardCut)) : "…";
        }
        return isUnicodeBlank(s) ? "…" : s;
    }

    @SuppressWarnings("deprecation")
    private static Bitmap extractSafeAvatarBitmap(Context ctx, Notification notification) {
        if (notification == null) return null;
        try {
            Icon largeIcon = notification.getLargeIcon();
            if (largeIcon != null && ctx != null) {
                Drawable d = largeIcon.loadDrawable(ctx);
                Bitmap converted = drawableToSafeBitmap(d);
                if (converted != null) return converted;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (notification.largeIcon != null && !notification.largeIcon.isRecycled()) {
                return clampSoftwareBitmap(notification.largeIcon);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (notification.extras != null) {
                Object extraLarge = notification.extras.get(Notification.EXTRA_LARGE_ICON);
                if (extraLarge instanceof Bitmap) {
                    Bitmap b = (Bitmap) extraLarge;
                    if (!b.isRecycled()) return clampSoftwareBitmap(b);
                } else if (extraLarge instanceof Icon && ctx != null) {
                    Drawable d = ((Icon) extraLarge).loadDrawable(ctx);
                    Bitmap converted = drawableToSafeBitmap(d);
                    if (converted != null) return converted;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Bitmap drawableToSafeBitmap(Drawable d) {
        if (d == null) return null;
        if (d instanceof BitmapDrawable) {
            Bitmap b = ((BitmapDrawable) d).getBitmap();
            if (b != null && !b.isRecycled()) {
                return clampSoftwareBitmap(b);
            }
        }
        int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 128;
        int h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 128;
        w = Math.min(w, MAX_AVATAR_EDGE_PX);
        h = Math.min(h, MAX_AVATAR_EDGE_PX);
        try {
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, w, h);
            d.draw(canvas);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Bitmap clampSoftwareBitmap(Bitmap src) {
        if (src == null || src.isRecycled()) return null;
        try {
            Bitmap working = src;
            if (Build.VERSION.SDK_INT >= 26 && working.getConfig() == Bitmap.Config.HARDWARE) {
                Bitmap sw = working.copy(Bitmap.Config.ARGB_8888, false);
                if (sw == null) return null;
                working = sw;
            }
            int w = working.getWidth();
            int h = working.getHeight();
            if (w <= 0 || h <= 0) return null;
            if (w <= MAX_AVATAR_EDGE_PX && h <= MAX_AVATAR_EDGE_PX) {
                if (working.getConfig() == null) {
                    return working.copy(Bitmap.Config.ARGB_8888, false);
                }
                return working;
            }
            float scale = Math.min((float) MAX_AVATAR_EDGE_PX / w, (float) MAX_AVATAR_EDGE_PX / h);
            int nw = Math.max(1, Math.round(w * scale));
            int nh = Math.max(1, Math.round(h * scale));
            return Bitmap.createScaledBitmap(working, nw, nh, true);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean hasInFlightRemoteInput(StatusBarNotification sbn) {
        if (sbn == null) return false;
        Notification n = sbn.getNotification();
        if (n == null || n.extras == null) return false;
        try {
            CharSequence[] hist = n.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY);
            return hist != null && hist.length > 0;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
