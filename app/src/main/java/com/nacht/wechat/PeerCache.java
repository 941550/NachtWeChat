package com.nacht.wechat;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.TextUtils;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 微信会话标识（talker）提取、多会话折叠通知还原与防发错重名隔离缓存。
 *
 * 1. 从微信通知 contentIntent（Main_User / Chat_User）及车载扩展 car_conversation（on_reply -> key_username）
 *    精确提取会话 talker（wxid_xxx / xxx@chatroom / xxx@openim），并对 gh_* 公众号及系统通知盒透传 blacklistedTarget；
 * 2. 当微信存在 2+ 个未读联系人、外层通知坍缩为「微信：2个联系人发来3条消息」时，
 *    自动从 car_conversation 还原当前最新发信人的真实备注名与消息正文；
 * 3. 内存 LRU 容量（640）对齐并覆盖磁盘阈值（600），持久化时若磁盘旧值含不同有效 talker 自动升级写入
 *    __AMBIGUOUS__ 同名熔断哨兵，群聊去人数后缀基名同步落盘与加载重建，防止重启后同名群人数变化串群。
 */
public final class PeerCache {
    private PeerCache() {}

    private static final int MAX_MEM_ENTRIES = 640;
    private static final String AMBIGUOUS_SENTINEL = "__AMBIGUOUS__";
    private static final String PERSIST_PREFIX = "title_v1_";
    private static final String OA_PERSIST_PREFIX = "oa_v1_";

    private static final Pattern TRAILING_COUNT_PATTERN =
            Pattern.compile("\\s*[\\(（\\[](?:共)?\\d+\\+?\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]\\s*$");
    private static final Pattern LEADING_COUNT_OR_TAG_PATTERN =
            Pattern.compile("^(?:\\s*\\[\\d+\\+?\\s*条(?:新消息|未读消息|未读|消息)?\\])+\\s*");
    private static final Pattern GROUP_MEMBER_COUNT_SUFFIX_PATTERN =
            Pattern.compile("\\s*[\\(（][1-9]\\d{0,3}[\\)）]\\s*$");

    private static final String[] EXPLICIT_TALKER_KEYS = {
            "Main_User",
            "Chat_User",
            "key_username",
            "talker",
            "Talker",
            "Select_Conv_User",
            "nofification_user"
    };

    private static final String[] BLACKLISTED_UI_CLASS_FRAGMENTS = {
            "BrandServiceIndexUI",
            "BizTimeLineUI",
            "ReaderAppUI",
            "ServiceNotifySettingsUI"
    };

    public static final class CachedPeer {
        public final int chatType;
        public final String peerUid; // WeChat talker
        public final String title;
        public final long timestampMs;

        public CachedPeer(int chatType, String talker, String title) {
            this.chatType = chatType;
            this.peerUid = talker == null ? "" : talker.trim();
            this.title = title == null ? "" : title.trim();
            this.timestampMs = System.currentTimeMillis();
        }
    }

    public static final class TitleLookupResult {
        public final CachedPeer peer;
        public final boolean ambiguous;

        public TitleLookupResult(CachedPeer peer, boolean ambiguous) {
            this.peer = peer;
            this.ambiguous = ambiguous;
        }
    }

    private static final Object PENDING_INTENT_LOCK = new Object();
    private static final LinkedHashMap<PendingIntent, Intent> PENDING_INTENTS =
            new LinkedHashMap<PendingIntent, Intent>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<PendingIntent, Intent> eldest) {
                    return size() > 320;
                }
            };

    private static final LinkedHashMap<String, Intent> DIRECT_CHAT_INTENTS_BY_UID =
            new LinkedHashMap<String, Intent>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Intent> eldest) {
                    return size() > 160;
                }
            };

    private static final LinkedHashMap<String, Intent> DIRECT_CHAT_INTENTS_BY_TITLE =
            new LinkedHashMap<String, Intent>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Intent> eldest) {
                    return size() > 160;
                }
            };

    private static final Map<String, String> DIRECT_CHAT_TITLE_OWNER = new HashMap<>();
    private static final Set<String> AMBIGUOUS_CHAT_TITLES = new HashSet<>();
    private static final LinkedHashMap<String, Boolean> BLACKLISTED_OA_TITLES =
            new LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 256;
                }
            };

    private static final LinkedHashMap<String, String> UID_TO_PRIMARY_TITLE =
            new LinkedHashMap<String, String>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_MEM_ENTRIES;
                }
            };

    private static final LinkedHashMap<String, LinkedHashMap<String, CachedPeer>> TITLE_TO_PEERS =
            new LinkedHashMap<String, LinkedHashMap<String, CachedPeer>>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, LinkedHashMap<String, CachedPeer>> eldest) {
                    return size() > MAX_MEM_ENTRIES;
                }
            };

    private static volatile boolean sDiskCacheLoaded = false;
    private static int sDiskWriteOps = 0;

    public static String normalizeTitle(String rawTitle) {
        if (TextUtils.isEmpty(rawTitle)) return "";
        String t = rawTitle.trim();
        String noLead = LEADING_COUNT_OR_TAG_PATTERN.matcher(t).replaceFirst("").trim();
        if (!TextUtils.isEmpty(noLead)) {
            t = noLead;
        }
        String noTrail = TRAILING_COUNT_PATTERN.matcher(t).replaceFirst("").trim();
        if (!TextUtils.isEmpty(noTrail)) {
            t = noTrail;
        }
        return t;
    }

    public static String stripGroupMemberCountSuffix(String normOrRawTitle) {
        String norm = normalizeTitle(normOrRawTitle);
        if (TextUtils.isEmpty(norm)) return "";
        String stripped = GROUP_MEMBER_COUNT_SUFFIX_PATTERN.matcher(norm).replaceFirst("").trim();
        return TextUtils.isEmpty(stripped) ? norm : stripped;
    }

    public static boolean exactNormalizedTitleMatch(String notifTitle, String candidateName) {
        if (TextUtils.isEmpty(notifTitle) || TextUtils.isEmpty(candidateName)) {
            return false;
        }
        String a = normalizeTitle(notifTitle);
        String b = normalizeTitle(candidateName);
        return !TextUtils.isEmpty(a) && a.equals(b);
    }

    public static boolean groupTitleMatches(String notifTitle, String candidateGroupName) {
        if (TextUtils.isEmpty(notifTitle) || TextUtils.isEmpty(candidateGroupName)) {
            return false;
        }
        String a = normalizeTitle(notifTitle);
        String b = normalizeTitle(candidateGroupName);
        if (TextUtils.isEmpty(a) || TextUtils.isEmpty(b)) {
            return false;
        }
        if (a.equals(b)) return true;
        String baseA = stripGroupMemberCountSuffix(a);
        String baseB = stripGroupMemberCountSuffix(b);
        return !TextUtils.isEmpty(baseA) && baseA.equals(baseB);
    }

    public static String extractGroupBaseCandidate(String rawOrNormTitle) {
        String norm = normalizeTitle(rawOrNormTitle);
        if (TextUtils.isEmpty(norm)) return "";
        String stripped = stripGroupMemberCountSuffix(norm);
        if (!stripped.equals(norm)) {
            return stripped;
        }
        return "";
    }

    public static boolean sameGroupNotificationTitles(String sbnTitle,
                                                      String targetTitle,
                                                      String canonicalGroupTitle) {
        if (!TextUtils.isEmpty(canonicalGroupTitle) && groupTitleMatches(sbnTitle, canonicalGroupTitle)) {
            return true;
        }
        return groupTitleMatches(sbnTitle, targetTitle);
    }

    public static synchronized String lookupPrimaryTitleByUid(String talker) {
        if (TextUtils.isEmpty(talker)) return "";
        String found = UID_TO_PRIMARY_TITLE.get(talker.trim());
        return found == null ? "" : found;
    }

    private static Intent deepCloneIntent(Intent src) {
        if (src == null) return null;
        Intent copy = new Intent(src);
        try {
            Bundle ex = src.getExtras();
            if (ex != null) {
                copy.replaceExtras(new Bundle(ex));
            }
        } catch (Throwable ignored) {
        }
        return copy;
    }

    public static void recordPendingIntent(PendingIntent pi, Intent intent) {
        if (pi == null || intent == null) return;
        String act = intent.getAction();
        if (ReplyProtocol.ACTION_AUTH_TOKEN.equals(act)
                || (act != null && act.startsWith(ReplyProtocol.ACTION_DIRECT_DISPATCH))) {
            return;
        }
        Uri data = intent.getData();
        Bundle rawExtras = null;
        try {
            rawExtras = intent.getExtras();
        } catch (Throwable ignored) {
        }
        if (data == null && (rawExtras == null || rawExtras.isEmpty()) && TextUtils.isEmpty(act)) {
            return;
        }
        Intent cloned = deepCloneIntent(intent);
        synchronized (PENDING_INTENT_LOCK) {
            PENDING_INTENTS.put(pi, cloned);
        }
    }

    public static Intent lookupPendingIntent(PendingIntent pi) {
        if (pi == null) return null;
        synchronized (PENDING_INTENT_LOCK) {
            Intent found = PENDING_INTENTS.get(pi);
            if (found != null) {
                return deepCloneIntent(found);
            }
        }
        try {
            Method m = PendingIntent.class.getDeclaredMethod("getIntent");
            m.setAccessible(true);
            Object res = m.invoke(pi);
            if (res instanceof Intent) {
                return deepCloneIntent((Intent) res);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static synchronized void recordDirectChatIntent(String talker, String title, Intent chatIntent) {
        if (chatIntent == null) return;
        String act = chatIntent.getAction();
        if (act != null && act.startsWith(ReplyProtocol.ACTION_DIRECT_DISPATCH)) {
            return;
        }
        Intent snap = deepCloneIntent(chatIntent);
        String cleanUid = talker == null ? "" : talker.trim();
        if (ReplyProtocol.isValidWeChatTalker(cleanUid)) {
            DIRECT_CHAT_INTENTS_BY_UID.put(cleanUid, snap);
        }
        String normTitle = normalizeTitle(title);
        if (!TextUtils.isEmpty(normTitle) && !NotificationEnhancer.isGenericAppTitle(normTitle)) {
            if (ReplyProtocol.isValidWeChatTalker(cleanUid)) {
                String prevOwner = DIRECT_CHAT_TITLE_OWNER.get(normTitle);
                if (prevOwner != null && !prevOwner.equals(cleanUid)) {
                    AMBIGUOUS_CHAT_TITLES.add(normTitle);
                    DIRECT_CHAT_INTENTS_BY_TITLE.remove(normTitle);
                    return;
                }
                if (!AMBIGUOUS_CHAT_TITLES.contains(normTitle)) {
                    DIRECT_CHAT_TITLE_OWNER.put(normTitle, cleanUid);
                    DIRECT_CHAT_INTENTS_BY_TITLE.put(normTitle, snap);
                }
            } else if (!AMBIGUOUS_CHAT_TITLES.contains(normTitle)
                    && !DIRECT_CHAT_TITLE_OWNER.containsKey(normTitle)) {
                DIRECT_CHAT_INTENTS_BY_TITLE.put(normTitle, snap);
            }
        }
    }

    public static synchronized Intent lookupDirectChatIntent(String talker, String title) {
        if (ReplyProtocol.isValidWeChatTalker(talker)) {
            Intent byUid = DIRECT_CHAT_INTENTS_BY_UID.get(talker.trim());
            if (byUid != null) return deepCloneIntent(byUid);

            Intent synth = new Intent();
            synth.setComponent(new ComponentName(ReplyProtocol.PKG_WECHAT, "com.tencent.mm.ui.LauncherUI"));
            synth.setPackage(ReplyProtocol.PKG_WECHAT);
            synth.putExtra("Main_User", talker.trim());
            synth.putExtra("Intro_Notify", true);
            synth.putExtra("nofification_type", "new_msg_nofification");
            synth.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            return synth;
        }
        String normTitle = normalizeTitle(title);
        if (!TextUtils.isEmpty(normTitle) && !AMBIGUOUS_CHAT_TITLES.contains(normTitle)) {
            Intent byTitle = DIRECT_CHAT_INTENTS_BY_TITLE.get(normTitle);
            if (byTitle != null) return deepCloneIntent(byTitle);
        }
        return null;
    }

    private static synchronized void ensureDiskCacheLoaded(Context hostCtx) {
        if (sDiskCacheLoaded || hostCtx == null) return;
        if (!ReplyProtocol.PKG_WECHAT.equals(hostCtx.getPackageName())) return;
        sDiskCacheLoaded = true;
        try {
            SharedPreferences sp = hostCtx.getSharedPreferences(ReplyProtocol.HOST_PEER_CACHE_PREF, Context.MODE_PRIVATE);
            Map<String, ?> all = sp.getAll();
            if (all == null || all.isEmpty()) return;
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String k = e.getKey();
                if (k != null && k.startsWith(OA_PERSIST_PREFIX)) {
                    String oaTitle = k.substring(OA_PERSIST_PREFIX.length());
                    if (!TextUtils.isEmpty(oaTitle)) {
                        BLACKLISTED_OA_TITLES.put(oaTitle, Boolean.TRUE);
                    }
                }
            }
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String k = e.getKey();
                if (k == null || !k.startsWith(PERSIST_PREFIX) || !(e.getValue() instanceof String)) continue;
                String normTitle = k.substring(PERSIST_PREFIX.length());
                String val = (String) e.getValue();
                if (TextUtils.isEmpty(normTitle) || TextUtils.isEmpty(val)) continue;
                if (AMBIGUOUS_SENTINEL.equals(val)) {
                    AMBIGUOUS_CHAT_TITLES.add(normTitle);
                    String strippedAmb = stripGroupMemberCountSuffix(normTitle);
                    if (!TextUtils.isEmpty(strippedAmb) && !strippedAmb.equals(normTitle)) {
                        AMBIGUOUS_CHAT_TITLES.add(strippedAmb);
                    }
                    continue;
                }
                String talker = extractTalkerFromStoredValue(val);
                int ct = extractChatTypeFromStoredValue(val);
                if (ReplyProtocol.isValidWeChatTalker(talker)) {
                    if (ct == ReplyProtocol.WX_CHAT_UNKNOWN) {
                        ct = ReplyProtocol.inferChatType(talker);
                    }
                    UID_TO_PRIMARY_TITLE.put(talker, normTitle);
                    putTitlePeerBucket(normTitle, talker, new CachedPeer(ct, talker, normTitle));
                    if (BLACKLISTED_OA_TITLES.containsKey(normTitle)) {
                        AMBIGUOUS_CHAT_TITLES.add(normTitle);
                    }
                    if (ct == ReplyProtocol.WX_CHAT_GROUP) {
                        String strippedGroup = stripGroupMemberCountSuffix(normTitle);
                        if (!TextUtils.isEmpty(strippedGroup)
                                && !strippedGroup.equals(normTitle)
                                && !NotificationEnhancer.isGenericAppTitle(strippedGroup)) {
                            putTitlePeerBucket(strippedGroup, talker, new CachedPeer(ct, talker, strippedGroup));
                            if (BLACKLISTED_OA_TITLES.containsKey(strippedGroup)) {
                                AMBIGUOUS_CHAT_TITLES.add(strippedGroup);
                            }
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static int extractChatTypeFromStoredValue(String val) {
        if (TextUtils.isEmpty(val)) return ReplyProtocol.WX_CHAT_UNKNOWN;
        int sep = val.indexOf('|');
        if (sep > 0) {
            try {
                return Integer.parseInt(val.substring(0, sep));
            } catch (NumberFormatException ignored) {
            }
        }
        return ReplyProtocol.WX_CHAT_UNKNOWN;
    }

    private static String extractTalkerFromStoredValue(String val) {
        if (TextUtils.isEmpty(val) || AMBIGUOUS_SENTINEL.equals(val)) return "";
        int sep = val.indexOf('|');
        if (sep > 0 && sep + 1 < val.length()) {
            return val.substring(sep + 1).trim();
        }
        return "";
    }

    /**
     * Records a non-generic display title seen on a gh_* Official Account or system box so that
     * if a real friend or group shares the exact same display name, offline title-only pushes
     * automatically trip __AMBIGUOUS__ instead of misrouting an Official Account push to that friend.
     */
    public static synchronized void recordBlacklistedTitle(Context hostCtx, String displayTitle) {
        if (TextUtils.isEmpty(displayTitle)) return;
        ensureDiskCacheLoaded(hostCtx);
        String norm = normalizeTitle(displayTitle);
        if (TextUtils.isEmpty(norm) || NotificationEnhancer.isGenericAppTitle(norm)) {
            return;
        }
        boolean existedInOa = BLACKLISTED_OA_TITLES.put(norm, Boolean.TRUE) != null;
        boolean collidesWithRealPeer = TITLE_TO_PEERS.containsKey(norm) || DIRECT_CHAT_TITLE_OWNER.containsKey(norm);
        if (collidesWithRealPeer) {
            AMBIGUOUS_CHAT_TITLES.add(norm);
            DIRECT_CHAT_INTENTS_BY_TITLE.remove(norm);
        }
        if (hostCtx == null || !ReplyProtocol.PKG_WECHAT.equals(hostCtx.getPackageName())) {
            return;
        }
        try {
            SharedPreferences sp = hostCtx.getSharedPreferences(ReplyProtocol.HOST_PEER_CACHE_PREF, Context.MODE_PRIVATE);
            String titleKey = PERSIST_PREFIX + norm;
            String existingPeerVal = sp.getString(titleKey, null);
            boolean diskHasRealPeer = !TextUtils.isEmpty(existingPeerVal) && !AMBIGUOUS_SENTINEL.equals(existingPeerVal);
            if (collidesWithRealPeer || diskHasRealPeer) {
                AMBIGUOUS_CHAT_TITLES.add(norm);
                sp.edit()
                        .putBoolean(OA_PERSIST_PREFIX + norm, true)
                        .putString(titleKey, AMBIGUOUS_SENTINEL)
                        .apply();
            } else if (!existedInOa && !sp.contains(OA_PERSIST_PREFIX + norm)) {
                sp.edit().putBoolean(OA_PERSIST_PREFIX + norm, true).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Returns true when a title has ONLY ever been observed on a blacklisted Official Account /
     * system box (and never on any valid C2C/group conversation or ambiguous collision),
     * allowing pure-title Official Account notifications to skip enhancement & Island cards.
     */
    public static synchronized boolean isKnownBlacklistedOnlyTitle(Context hostCtx, String displayTitle) {
        ensureDiskCacheLoaded(hostCtx);
        if (TextUtils.isEmpty(displayTitle)) return false;
        String norm = normalizeTitle(displayTitle);
        if (TextUtils.isEmpty(norm) || NotificationEnhancer.isGenericAppTitle(norm)) {
            return false;
        }
        return BLACKLISTED_OA_TITLES.containsKey(norm)
                && !TITLE_TO_PEERS.containsKey(norm)
                && !AMBIGUOUS_CHAT_TITLES.contains(norm)
                && !DIRECT_CHAT_TITLE_OWNER.containsKey(norm);
    }

    public static synchronized void recordPeer(Context hostCtx, String talker, String displayTitle) {
        if (!ReplyProtocol.isValidWeChatTalker(talker)) return;
        ensureDiskCacheLoaded(hostCtx);
        String cleanTalker = talker.trim();
        int chatType = ReplyProtocol.inferChatType(cleanTalker);
        if (TextUtils.isEmpty(displayTitle)) return;

        String norm = normalizeTitle(displayTitle);
        if (TextUtils.isEmpty(norm) || NotificationEnhancer.isGenericAppTitle(norm)) {
            return;
        }
        UID_TO_PRIMARY_TITLE.put(cleanTalker, norm);
        CachedPeer cp = new CachedPeer(chatType, cleanTalker, norm);
        putTitlePeerBucket(norm, cleanTalker, cp);
        persistTitleMapping(hostCtx, norm, chatType, cleanTalker);

        if (chatType == ReplyProtocol.WX_CHAT_GROUP) {
            String strippedGroup = stripGroupMemberCountSuffix(norm);
            if (!TextUtils.isEmpty(strippedGroup) && !strippedGroup.equals(norm)
                    && !NotificationEnhancer.isGenericAppTitle(strippedGroup)) {
                putTitlePeerBucket(strippedGroup, cleanTalker, new CachedPeer(chatType, cleanTalker, strippedGroup));
                persistTitleMapping(hostCtx, strippedGroup, chatType, cleanTalker);
            }
        }
    }

    private static void persistTitleMapping(Context hostCtx, String normTitle, int chatType, String cleanTalker) {
        if (hostCtx == null || !ReplyProtocol.PKG_WECHAT.equals(hostCtx.getPackageName())) return;
        try {
            LinkedHashMap<String, CachedPeer> bucket = TITLE_TO_PEERS.get(normTitle);
            boolean isAmbiguous = (bucket != null && bucket.size() > 1) || AMBIGUOUS_CHAT_TITLES.contains(normTitle);
            SharedPreferences sp = hostCtx.getSharedPreferences(ReplyProtocol.HOST_PEER_CACHE_PREF, Context.MODE_PRIVATE);
            String key = PERSIST_PREFIX + normTitle;
            String existingVal = sp.getString(key, null);

            if (AMBIGUOUS_SENTINEL.equals(existingVal)) {
                AMBIGUOUS_CHAT_TITLES.add(normTitle);
                return;
            }
            if (BLACKLISTED_OA_TITLES.containsKey(normTitle) || sp.contains(OA_PERSIST_PREFIX + normTitle)) {
                BLACKLISTED_OA_TITLES.put(normTitle, Boolean.TRUE);
                isAmbiguous = true;
                AMBIGUOUS_CHAT_TITLES.add(normTitle);
            }
            if (!isAmbiguous && !TextUtils.isEmpty(existingVal)) {
                String diskTalker = extractTalkerFromStoredValue(existingVal);
                if (ReplyProtocol.isValidWeChatTalker(diskTalker) && !diskTalker.equals(cleanTalker)) {
                    // Disk already holds a DIFFERENT valid talker for this normalized title -> upgrade to __AMBIGUOUS__!
                    isAmbiguous = true;
                    AMBIGUOUS_CHAT_TITLES.add(normTitle);
                }
            }

            String desired = isAmbiguous ? AMBIGUOUS_SENTINEL : (chatType + "|" + cleanTalker);
            if (desired.equals(existingVal)) {
                return;
            }
            sDiskWriteOps++;
            if (sDiskWriteOps > 500) {
                sDiskWriteOps = 0;
                Map<String, ?> all = sp.getAll();
                if (all != null && all.size() > 600) {
                    Set<String> activeDiskKeys = buildRecentRetainedDiskKeys(360, 80);
                    SharedPreferences.Editor pruneEd = sp.edit();
                    for (Map.Entry<String, ?> entry : all.entrySet()) {
                        String k = entry.getKey();
                        Object v = entry.getValue();
                        if (k != null && !AMBIGUOUS_SENTINEL.equals(v) && !activeDiskKeys.contains(k)) {
                            pruneEd.remove(k);
                        }
                    }
                    pruneEd.putString(key, desired).apply();
                    return;
                }
            }
            sp.edit().putString(key, desired).apply();
        } catch (Throwable ignored) {
        }
    }

    private static Set<String> buildRecentRetainedDiskKeys(int maxPeerTitles, int maxOaTitles) {
        Set<String> keep = new HashSet<>();
        int totalPeers = TITLE_TO_PEERS.size();
        int skipPeers = Math.max(0, totalPeers - maxPeerTitles);
        int idx = 0;
        for (String normTitle : TITLE_TO_PEERS.keySet()) {
            if (idx++ >= skipPeers && !TextUtils.isEmpty(normTitle)) {
                keep.add(PERSIST_PREFIX + normTitle);
            }
        }
        int totalOa = BLACKLISTED_OA_TITLES.size();
        int skipOa = Math.max(0, totalOa - maxOaTitles);
        int oaIdx = 0;
        for (String oaTitle : BLACKLISTED_OA_TITLES.keySet()) {
            if (oaIdx++ >= skipOa && !TextUtils.isEmpty(oaTitle)) {
                keep.add(OA_PERSIST_PREFIX + oaTitle);
            }
        }
        return keep;
    }

    private static void putTitlePeerBucket(String key, String talker, CachedPeer cp) {
        LinkedHashMap<String, CachedPeer> bucket = TITLE_TO_PEERS.get(key);
        if (bucket == null) {
            bucket = new LinkedHashMap<>();
            TITLE_TO_PEERS.put(key, bucket);
        }
        bucket.put(talker, cp);
        if (bucket.size() > 1) {
            AMBIGUOUS_CHAT_TITLES.add(key);
        }
        while (bucket.size() > 8) {
            String oldestKey = bucket.keySet().iterator().next();
            bucket.remove(oldestKey);
        }
    }

    public static synchronized TitleLookupResult lookupUnambiguousByTitle(Context hostCtx,
                                                                          String title,
                                                                          int expectedChatType,
                                                                          long maxAgeMs) {
        ensureDiskCacheLoaded(hostCtx);
        if (TextUtils.isEmpty(title)) {
            return new TitleLookupResult(null, false);
        }
        String norm = normalizeTitle(title);
        if (TextUtils.isEmpty(norm) || NotificationEnhancer.isGenericAppTitle(norm)) {
            return new TitleLookupResult(null, false);
        }
        if (AMBIGUOUS_CHAT_TITLES.contains(norm)) {
            return new TitleLookupResult(null, true);
        }
        // Check stripped group base-name ambiguity BEFORE querying exact member-count bucket:
        // e.g. if "群A(3)" and "群A(5)" collided on base "群A" and the 5-member group later shrank
        // to 3 members, "群A(3)" must trip __AMBIGUOUS__ rather than hitting the old 3-member bucket!
        String baseGroup = stripGroupMemberCountSuffix(norm);
        boolean hasGroupCountSuffix = !TextUtils.isEmpty(baseGroup) && !baseGroup.equals(norm);
        if (hasGroupCountSuffix && AMBIGUOUS_CHAT_TITLES.contains(baseGroup)) {
            return new TitleLookupResult(null, true);
        }
        long now = System.currentTimeMillis();
        Map<String, CachedPeer> candidates = new LinkedHashMap<>();
        collectBucketCandidates(TITLE_TO_PEERS.get(norm), expectedChatType, now, maxAgeMs, candidates);
        if (candidates.isEmpty() && hasGroupCountSuffix) {
            collectBucketCandidates(TITLE_TO_PEERS.get(baseGroup), ReplyProtocol.WX_CHAT_GROUP, now, maxAgeMs, candidates);
        }
        if (candidates.isEmpty()) {
            return new TitleLookupResult(null, false);
        }
        if (candidates.size() > 1) {
            return new TitleLookupResult(null, true);
        }
        return new TitleLookupResult(candidates.values().iterator().next(), false);
    }

    private static void collectBucketCandidates(Map<String, CachedPeer> bucket,
                                                int expectedChatType,
                                                long now,
                                                long maxAgeMs,
                                                Map<String, CachedPeer> out) {
        if (bucket == null || bucket.isEmpty()) return;
        for (CachedPeer cp : bucket.values()) {
            if (cp == null || !ReplyProtocol.isValidWeChatTalker(cp.peerUid)) continue;
            if ((now - cp.timestampMs) > maxAgeMs) continue;
            if (!ReplyProtocol.isCompatibleChatTypeAndTalker(expectedChatType, cp.peerUid)) continue;
            out.put(cp.peerUid, cp);
        }
    }

    public static void populateHintFromClickIntent(Intent clickIntent, ReplyProtocol.RouteHint hint) {
        if (clickIntent == null || hint == null) return;
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        populateHintFromIntentRecursive(clickIntent, hint, 0, visited);
    }

    private static void populateHintFromIntentRecursive(Intent intent,
                                                        ReplyProtocol.RouteHint hint,
                                                        int depth,
                                                        IdentityHashMap<Object, Boolean> visited) {
        if (intent == null || depth > 4 || visited.put(intent, Boolean.TRUE) != null) return;
        try {
            ComponentName cn = intent.getComponent();
            if (cn != null && cn.getClassName() != null) {
                String clsName = cn.getClassName();
                for (String frag : BLACKLISTED_UI_CLASS_FRAGMENTS) {
                    if (clsName.contains(frag)) {
                        hint.blacklistedTarget = true;
                        hint.peerUid = "";
                        return;
                    }
                }
            }
            Bundle extras = intent.getExtras();
            if (extras != null) {
                populateHintFromBundleRecursive(extras, hint, depth, visited);
            }
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    public static void populateHintFromNotificationMeta(Notification n, ReplyProtocol.RouteHint hint) {
        if (n == null || hint == null || hint.blacklistedTarget) return;
        try {
            if (n.extras != null) {
                Bundle carExt = n.extras.getBundle("android.car.EXTENSIONS");
                if (carExt != null) {
                    Bundle carConv = carExt.getBundle("car_conversation");
                    if (carConv != null) {
                        Object rawReplyObj = carConv.get("on_reply");
                        if (rawReplyObj instanceof PendingIntent) {
                            Intent replyTarget = lookupPendingIntent((PendingIntent) rawReplyObj);
                            if (replyTarget != null) {
                                populateHintFromClickIntent(replyTarget, hint);
                            }
                        }
                        if (!hint.blacklistedTarget && !hint.hasDirectTarget()) {
                            Object rawReadObj = carConv.get("on_read");
                            if (rawReadObj instanceof PendingIntent) {
                                Intent readTarget = lookupPendingIntent((PendingIntent) rawReadObj);
                                if (readTarget != null) {
                                    populateHintFromClickIntent(readTarget, hint);
                                }
                            }
                        }
                        if (hint.blacklistedTarget) {
                            hint.peerUid = "";
                            return;
                        }
                        String[] participants = carConv.getStringArray("participants");
                        if (participants != null && participants.length > 0 && !TextUtils.isEmpty(participants[0])) {
                            String carTitle = participants[0].trim();
                            if (!NotificationEnhancer.isGenericAppTitle(carTitle)
                                    && (TextUtils.isEmpty(hint.title) || NotificationEnhancer.isGenericAppTitle(hint.title))) {
                                hint.title = carTitle;
                            }
                        }
                        Parcelable[] msgs = carConv.getParcelableArray("messages");
                        if (msgs != null && msgs.length > 0) {
                            for (int i = msgs.length - 1; i >= 0; i--) {
                                if (msgs[i] instanceof Bundle) {
                                    String msgTxt = ((Bundle) msgs[i]).getString("text");
                                    if (!TextUtils.isEmpty(msgTxt)) {
                                        hint.uncollapsedText = msgTxt.trim();
                                        break;
                                    }
                                }
                            }
                        }
                    }
                }

                IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
                populateHintFromBundleRecursive(n.extras, hint, 0, visited);
                if (hint.blacklistedTarget) {
                    hint.peerUid = "";
                    return;
                }
            }
            if (!hint.blacklistedTarget && !hint.hasDirectTarget() && Build.VERSION.SDK_INT >= 26) {
                String shortcutId = n.getShortcutId();
                if (ReplyProtocol.isExplicitlyBlacklistedTalkerCandidate(shortcutId)) {
                    hint.blacklistedTarget = true;
                    hint.peerUid = "";
                    return;
                }
                if (ReplyProtocol.isValidWeChatTalker(shortcutId) && looksLikeExplicitWeChatId(shortcutId)) {
                    applyVerifiedTalker(shortcutId, hint);
                }
            }
            if (!hint.blacklistedTarget && !hint.hasDirectTarget()) {
                if (ReplyProtocol.isExplicitlyBlacklistedTalkerCandidate(hint.notifTag)) {
                    hint.blacklistedTarget = true;
                    hint.peerUid = "";
                    return;
                }
                if (ReplyProtocol.isValidWeChatTalker(hint.notifTag)
                        && looksLikeExplicitWeChatId(hint.notifTag)) {
                    applyVerifiedTalker(hint.notifTag, hint);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean looksLikeExplicitWeChatId(String s) {
        if (TextUtils.isEmpty(s)) return false;
        String t = s.trim();
        return t.startsWith("wxid_")
                || t.endsWith("@chatroom")
                || t.endsWith("@im.chatroom")
                || t.endsWith("@openim");
    }

    private static void applyVerifiedTalker(String rawTalker, ReplyProtocol.RouteHint hint) {
        if (hint == null || hint.blacklistedTarget || !ReplyProtocol.isValidWeChatTalker(rawTalker)) return;
        String clean = rawTalker.trim();
        hint.peerUid = clean;
        hint.chatType = ReplyProtocol.inferChatType(clean);
        hint.directVerified = true;
    }

    private static void populateHintFromBundleRecursive(Bundle extras,
                                                        ReplyProtocol.RouteHint hint,
                                                        int depth,
                                                        IdentityHashMap<Object, Boolean> visited) {
        if (extras == null || hint.blacklistedTarget || depth > 4 || visited.put(extras, Boolean.TRUE) != null) {
            return;
        }

        if (!hint.hasDirectTarget()) {
            for (String k : EXPLICIT_TALKER_KEYS) {
                Object val = safeBundleGet(extras, k);
                if (val instanceof String) {
                    String s = ((String) val).trim();
                    if (ReplyProtocol.isExplicitlyBlacklistedTalkerCandidate(s)) {
                        hint.blacklistedTarget = true;
                        hint.peerUid = "";
                        return;
                    }
                    if (ReplyProtocol.isValidWeChatTalker(s)) {
                        applyVerifiedTalker(s, hint);
                        break;
                    }
                }
            }
        }

        if (depth <= 3 && !hint.blacklistedTarget && !hint.hasDirectTarget()) {
            try {
                for (String key : extras.keySet()) {
                    if (key == null || key.startsWith("com.nacht.wechat.")
                            || key.startsWith("android.text") || key.startsWith("android.title")
                            || key.startsWith("android.bigText") || key.startsWith("android.messages")) {
                        continue;
                    }
                    Object child = safeBundleGet(extras, key);
                    if (child instanceof Bundle) {
                        populateHintFromBundleRecursive((Bundle) child, hint, depth + 1, visited);
                    } else if (child instanceof Intent) {
                        populateHintFromIntentRecursive((Intent) child, hint, depth + 1, visited);
                    } else if (child instanceof PendingIntent) {
                        Intent nested = lookupPendingIntent((PendingIntent) child);
                        if (nested != null) {
                            populateHintFromIntentRecursive(nested, hint, depth + 1, visited);
                        }
                    } else if (child instanceof String) {
                        String str = ((String) child).trim();
                        if (str.length() < 4096 && (str.startsWith("intent:") || str.contains("#Intent;"))) {
                            try {
                                Intent parsed = Intent.parseUri(str, Intent.URI_INTENT_SCHEME);
                                if (parsed != null) {
                                    populateHintFromIntentRecursive(parsed, hint, depth + 1, visited);
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                    if (hint.blacklistedTarget || hint.hasDirectTarget()) {
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static Object safeBundleGet(Bundle b, String key) {
        try {
            return b.get(key);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
