package com.nacht.wechat;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Discovers enabled, unpermissioned static <receiver> components declared in WeChat's
 * AndroidManifest.xml that run inside the main WeChat process.
 *
 * v1.0.3 ~ v1.0.4 hardening:
 *   - Multi-user / App Cloner (User 666 / 999) aware caching keyed by package + userId.
 *   - 60-second TTL + WeChat versionCode / lastUpdateTime validation so in-session WeChat
 *     uninstall/reinstall or version upgrades automatically invalidate stale receiver entries.
 */
public final class ReceiverResolver {
    private ReceiverResolver() {}

    private static final int PER_USER_RANGE = 100000;
    private static final long CACHE_TTL_MS = 60_000L;

    private static final class CachedReceiverList {
        final List<ActivityInfo> receivers;
        final ComponentName primary;
        final long pkgVersionCode;
        final long pkgLastUpdateTime;
        final long resolvedAtElapsed;

        CachedReceiverList(List<ActivityInfo> receivers,
                           ComponentName primary,
                           long pkgVersionCode,
                           long pkgLastUpdateTime,
                           long resolvedAtElapsed) {
            this.receivers = receivers;
            this.primary = primary;
            this.pkgVersionCode = pkgVersionCode;
            this.pkgLastUpdateTime = pkgLastUpdateTime;
            this.resolvedAtElapsed = resolvedAtElapsed;
        }

        boolean isFresh(long nowElapsed) {
            return (nowElapsed - resolvedAtElapsed) >= 0L && (nowElapsed - resolvedAtElapsed) < CACHE_TTL_MS;
        }
    }

    private static final ConcurrentHashMap<String, CachedReceiverList> RECEIVER_CACHE = new ConcurrentHashMap<>();

    public static int getContextUserId(Context context) {
        return resolveUserId(context);
    }

    private static int resolveUserId(Context context) {
        if (context == null) {
            return Process.myUid() / PER_USER_RANGE;
        }
        try {
            Method getUserId = Context.class.getMethod("getUserId");
            Object res = getUserId.invoke(context);
            if (res instanceof Integer) {
                return (Integer) res;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (context.getApplicationInfo() != null && context.getApplicationInfo().uid > 0) {
                return context.getApplicationInfo().uid / PER_USER_RANGE;
            }
        } catch (Throwable ignored) {
        }
        return Process.myUid() / PER_USER_RANGE;
    }

    @SuppressWarnings("deprecation")
    private static long extractVersionCode(PackageInfo pi) {
        if (pi == null) return -1L;
        return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static boolean matchesInstalledPackageStamp(Context context,
                                                        String targetPkg,
                                                        CachedReceiverList entry) {
        if (context == null || entry == null) return false;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return false;
            PackageInfo metaPi;
            int flags = PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
            if (Build.VERSION.SDK_INT >= 33) {
                metaPi = pm.getPackageInfo(targetPkg, PackageManager.PackageInfoFlags.of(flags));
            } else {
                metaPi = pm.getPackageInfo(targetPkg, flags);
            }
            if (metaPi == null) return false;
            return extractVersionCode(metaPi) == entry.pkgVersionCode
                    && metaPi.lastUpdateTime == entry.pkgLastUpdateTime;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static List<ActivityInfo> findMainProcessStaticReceivers(Context context, String targetPkg) {
        CachedReceiverList resolved = resolveCachedOrQuery(context, targetPkg);
        return resolved != null ? resolved.receivers : Collections.<ActivityInfo>emptyList();
    }

    public static ComponentName pickPrimaryReceiver(Context context, String targetPkg) {
        CachedReceiverList resolved = resolveCachedOrQuery(context, targetPkg);
        return resolved != null ? resolved.primary : null;
    }

    private static CachedReceiverList resolveCachedOrQuery(Context context, String targetPkg) {
        if (context == null || TextUtils.isEmpty(targetPkg)) {
            return null;
        }
        String cacheKey = targetPkg + "#" + resolveUserId(context);
        long nowElapsed = SystemClock.elapsedRealtime();
        CachedReceiverList cached = RECEIVER_CACHE.get(cacheKey);
        if (cached != null) {
            if (cached.isFresh(nowElapsed)) {
                return cached;
            }
            if (matchesInstalledPackageStamp(context, targetPkg, cached)) {
                CachedReceiverList refreshed = new CachedReceiverList(
                        cached.receivers,
                        cached.primary,
                        cached.pkgVersionCode,
                        cached.pkgLastUpdateTime,
                        nowElapsed
                );
                RECEIVER_CACHE.put(cacheKey, refreshed);
                return refreshed;
            }
            RECEIVER_CACHE.remove(cacheKey, cached);
        }

        List<ActivityInfo> matches = new ArrayList<>();
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) return null;
            int rxFlags = PackageManager.GET_RECEIVERS
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE
                    | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
            PackageInfo pkgInfo = null;
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    pkgInfo = pm.getPackageInfo(
                            targetPkg,
                            PackageManager.PackageInfoFlags.of(rxFlags)
                    );
                } else {
                    @SuppressWarnings("deprecation")
                    PackageInfo legacy = pm.getPackageInfo(targetPkg, rxFlags);
                    pkgInfo = legacy;
                }
            } catch (Throwable ignored) {
            }
            if (pkgInfo == null || pkgInfo.receivers == null) {
                if (Build.VERSION.SDK_INT >= 33) {
                    pkgInfo = pm.getPackageInfo(
                            targetPkg,
                            PackageManager.PackageInfoFlags.of(PackageManager.GET_RECEIVERS)
                    );
                } else {
                    @SuppressWarnings("deprecation")
                    PackageInfo legacy = pm.getPackageInfo(targetPkg, PackageManager.GET_RECEIVERS);
                    pkgInfo = legacy;
                }
            }
            if (pkgInfo == null || pkgInfo.receivers == null) {
                return null;
            }

            List<ActivityInfo> fallbackWithHostPerm = new ArrayList<>();

            for (ActivityInfo info : pkgInfo.receivers) {
                if (info == null || !info.enabled || TextUtils.isEmpty(info.name)) {
                    continue;
                }
                String proc = TextUtils.isEmpty(info.processName) ? targetPkg : info.processName;
                if (!targetPkg.equals(proc)) {
                    continue;
                }
                try {
                    ComponentName cn = new ComponentName(targetPkg, info.name);
                    int state = pm.getComponentEnabledSetting(cn);
                    if (state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                            || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                            || state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED) {
                        continue;
                    }
                } catch (Throwable ignored) {
                }

                if (TextUtils.isEmpty(info.permission)) {
                    matches.add(info);
                } else if (pm.checkPermission(info.permission, targetPkg) == PackageManager.PERMISSION_GRANTED) {
                    fallbackWithHostPerm.add(info);
                }
            }

            if (matches.isEmpty() && !fallbackWithHostPerm.isEmpty()) {
                matches.addAll(fallbackWithHostPerm);
            }

            Collections.sort(matches, new Comparator<ActivityInfo>() {
                @Override
                public int compare(ActivityInfo a, ActivityInfo b) {
                    int scoreA = score(a);
                    int scoreB = score(b);
                    if (scoreA != scoreB) {
                        return Integer.compare(scoreB, scoreA);
                    }
                    return a.name.compareTo(b.name);
                }

                private int score(ActivityInfo info) {
                    int s = 0;
                    if (info.exported && TextUtils.isEmpty(info.permission)) s += 200;
                    else if (info.exported) s += 120;
                    if (TextUtils.isEmpty(info.permission)) s += 30;
                    if (info.name.contains("MMAutoMessage")) {
                        s -= 40;
                    } else if (info.name.startsWith("com.tencent.mm.booter.")
                            || info.name.startsWith("com.tencent.mm.app.")
                            || info.name.startsWith("com.tencent.mm.ui.")) {
                        s += 6;
                    } else if (info.name.contains("push") || info.name.contains("Push")
                            || info.name.contains("appbrand")) {
                        s -= 6;
                    }
                    return s;
                }
            });

            if (!matches.isEmpty()) {
                List<ActivityInfo> immutable = Collections.unmodifiableList(new ArrayList<>(matches));
                ComponentName primary = new ComponentName(targetPkg, immutable.get(0).name);
                CachedReceiverList built = new CachedReceiverList(
                        immutable,
                        primary,
                        extractVersionCode(pkgInfo),
                        pkgInfo.lastUpdateTime,
                        nowElapsed
                );
                RECEIVER_CACHE.put(cacheKey, built);
                return built;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
