package com.nacht.wechat;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Multi-user & App-Cloner safe kernel PendingIntent token + 256-bit SecureRandom HMAC-SHA256 verification.
 *
 * Security model (v1.0.5):
 *   1. Kernel PendingIntent token check: broadcast must carry a live PendingIntent whose kernel-verified
 *      getCreatorUid() belongs to either system_server (UID 1000) or the same-user WeChat UID.
 *   2. Cryptographic secret-key MAC check: system_server mints a 256-bit SecureRandom boot master key in RAM
 *      and derives per-(userId, hostPkg) 256-bit subkeys via HMAC-SHA256, exposed exclusively to verified
 *      WeChat UIDs via Binder.getCallingUid()-gated getNotificationChannel(IPC_KEY_CHANNEL_ID).
 *   3. Injective length-prefixed HMAC + monotonic boot timestamp TTL (24h) + immutable Data Uri binding
 *      ("nachtwx://dispatch/<op>/u<userId>/c<chatType>/n<notifId>/t<issuedAtElapsed>/m<32-hex-hmac>"):
 *      covers op, userId, chatType, notifId, notifTag, directVerified, cardSeq, issuedAtElapsed, peerUid,
 *      peerUin, guildId, and title so FLAG_MUTABLE RemoteInput fillIn Intents cannot forge, replay after
 *      expiry, collide delimiters, or tamper with any routing field.
 */
public final class IpcAuth {
    private IpcAuth() {}

    public interface SystemKeyProvider {
        byte[] deriveKey(int userId, String hostPkg);
    }

    private static final int PER_USER_RANGE = 100000;
    private static final int HMAC_TAG_BYTES = 16; // 128-bit truncated HMAC-SHA256 tag (32 hex chars)
    private static final long KEY_SYNC_RETRY_COOLDOWN_MS = 2500L;
    private static final long MAX_DISPATCH_AGE_MS = 24L * 60L * 60L * 1000L;
    private static final long MAX_CLOCK_SKEW_MS = 5_000L;
    private static final char[] HEX_ARRAY = "0123456789abcdef".toCharArray();

    private static final ConcurrentHashMap<String, PendingIntent> TOKEN_CACHE = new ConcurrentHashMap<>(8);
    private static final ConcurrentHashMap<String, KeyEntry> LOCAL_KEY_CACHE = new ConcurrentHashMap<>(4);
    private static final ConcurrentHashMap<String, Long> KEY_PROBE_AT_ELAPSED = new ConcurrentHashMap<>(4);
    private static final Object RANDOM_LOCK = new Object();

    private static volatile SystemKeyProvider sSystemKeyProvider;
    private static volatile String sBootAuthNonceHex;
    private static volatile byte[] sProcessFallbackKey;

    private static final class KeyEntry {
        final byte[] keyBytes;
        final boolean fromSystem;

        KeyEntry(byte[] keyBytes, boolean fromSystem) {
            this.keyBytes = keyBytes;
            this.fromSystem = fromSystem;
        }
    }

    public static void registerSystemKeyProvider(SystemKeyProvider provider) {
        if (provider != null) {
            sSystemKeyProvider = provider;
        }
    }

    private static String obtainBootAuthNonceHex() {
        String nonce = sBootAuthNonceHex;
        if (nonce != null) return nonce;
        synchronized (RANDOM_LOCK) {
            if (sBootAuthNonceHex == null) {
                byte[] buf = new byte[16];
                new SecureRandom().nextBytes(buf);
                sBootAuthNonceHex = bytesToHex(buf);
            }
            return sBootAuthNonceHex;
        }
    }

    private static byte[] obtainProcessFallbackKey() {
        byte[] key = sProcessFallbackKey;
        if (key != null) return key;
        synchronized (RANDOM_LOCK) {
            if (sProcessFallbackKey == null) {
                byte[] generated = new byte[32];
                new SecureRandom().nextBytes(generated);
                sProcessFallbackKey = generated;
            }
            return sProcessFallbackKey;
        }
    }

    private static byte[] obtainHmacKey(Context ctx, String hostPkg, int userId, boolean forceRefresh) {
        String safePkg = ReplyProtocol.isTargetWeChatPackage(hostPkg)
                ? hostPkg
                : (ctx != null && ReplyProtocol.isTargetWeChatPackage(ctx.getPackageName())
                        ? ctx.getPackageName()
                        : ReplyProtocol.PKG_WECHAT);
        int safeUser = (userId >= 0 && userId <= 9999) ? userId : (Process.myUid() / PER_USER_RANGE);

        if (Process.myUid() == Process.SYSTEM_UID) {
            SystemKeyProvider provider = sSystemKeyProvider;
            if (provider != null) {
                byte[] sysKey = provider.deriveKey(safeUser, safePkg);
                if (sysKey != null && sysKey.length == 32) {
                    return sysKey;
                }
            }
        }

        String cacheKey = safeUser + "#" + safePkg;
        KeyEntry cached = LOCAL_KEY_CACHE.get(cacheKey);
        long nowElapsed = SystemClock.elapsedRealtime();
        Long lastProbeObj = KEY_PROBE_AT_ELAPSED.get(cacheKey);
        long lastProbe = lastProbeObj != null ? lastProbeObj : 0L;
        if (!forceRefresh && cached != null) {
            if (cached.fromSystem || (lastProbe > 0L && (nowElapsed - lastProbe) >= 0L && (nowElapsed - lastProbe) < KEY_SYNC_RETRY_COOLDOWN_MS)) {
                return cached.keyBytes;
            }
        }
        if (forceRefresh && cached != null && lastProbe > 0L && (nowElapsed - lastProbe) >= 0L && (nowElapsed - lastProbe) < 1200L) {
            return cached.keyBytes;
        }

        if (ctx != null && Build.VERSION.SDK_INT >= 26) {
            if (KEY_PROBE_AT_ELAPSED.size() > 16) {
                KEY_PROBE_AT_ELAPSED.clear();
            }
            KEY_PROBE_AT_ELAPSED.put(cacheKey, nowElapsed);
            try {
                NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    NotificationChannel ch = nm.getNotificationChannel(ReplyProtocol.IPC_KEY_CHANNEL_ID);
                    if (ch != null && ch.getName() != null) {
                        String raw = ch.getName().toString();
                        if (raw.startsWith("KEY|") && raw.length() == 68) {
                            byte[] decoded = hexToBytes(raw.substring(4));
                            if (decoded != null && decoded.length == 32) {
                                KeyEntry synced = new KeyEntry(decoded, true);
                                LOCAL_KEY_CACHE.put(cacheKey, synced);
                                return decoded;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (cached != null) {
            return cached.keyBytes;
        }
        byte[] fallback = obtainProcessFallbackKey();
        LOCAL_KEY_CACHE.putIfAbsent(cacheKey, new KeyEntry(fallback, false));
        KeyEntry stored = LOCAL_KEY_CACHE.get(cacheKey);
        return stored != null ? stored.keyBytes : fallback;
    }

    /**
     * Unambiguous length-prefixed field encoding ("N;" for null vs "S<len>:<value>;") eliminating
     * any possibility of delimiter collision across user-controlled strings (titles, tags, IDs).
     */
    private static void appendFramedField(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("N;");
        } else {
            sb.append('S').append(value.length()).append(':').append(value).append(';');
        }
    }

    private static byte[] computeMacTagBytes(byte[] keyBytes,
                                             String hostPkg,
                                             int userId,
                                             String op,
                                             int chatType,
                                             int notifId,
                                             String notifTag,
                                             boolean directVerified,
                                             int cardSeq,
                                             long issuedAtElapsed,
                                             String peerUid,
                                             String peerUin,
                                             String guildId,
                                             String title) {
        if (keyBytes == null || keyBytes.length == 0) return null;
        StringBuilder sb = new StringBuilder(256);
        sb.append("NWX-MAC-v2;");
        appendFramedField(sb, hostPkg == null ? "" : hostPkg.trim());
        appendFramedField(sb, Integer.toString(userId));
        appendFramedField(sb, op == null ? "" : op.trim());
        appendFramedField(sb, Integer.toString(chatType));
        appendFramedField(sb, Integer.toString(notifId));
        appendFramedField(sb, notifTag);
        appendFramedField(sb, directVerified ? "1" : "0");
        appendFramedField(sb, Integer.toString(cardSeq));
        appendFramedField(sb, Long.toString(issuedAtElapsed));
        appendFramedField(sb, peerUid == null ? "" : peerUid.trim());
        appendFramedField(sb, peerUin == null ? "" : peerUin.trim());
        appendFramedField(sb, guildId == null ? "" : guildId.trim());
        appendFramedField(sb, title == null ? "" : title.trim());

        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyBytes, "HmacSHA256"));
            byte[] full = mac.doFinal(sb.toString().getBytes(StandardCharsets.UTF_8));
            byte[] tag = new byte[HMAC_TAG_BYTES];
            System.arraycopy(full, 0, tag, 0, HMAC_TAG_BYTES);
            return tag;
        } catch (Throwable err) {
            return null;
        }
    }

    public static String computeDispatchMacHex(Context ctx,
                                               String hostPkg,
                                               int userId,
                                               String op,
                                               int chatType,
                                               int notifId,
                                               String notifTag,
                                               boolean directVerified,
                                               int cardSeq,
                                               long issuedAtElapsed,
                                               String peerUid,
                                               String peerUin,
                                               String guildId,
                                               String title) {
        byte[] key = obtainHmacKey(ctx, hostPkg, userId, false);
        byte[] tag = computeMacTagBytes(
                key, hostPkg, userId, op, chatType, notifId, notifTag, directVerified,
                cardSeq, issuedAtElapsed, peerUid, peerUin, guildId, title
        );
        return tag != null ? bytesToHex(tag) : "00000000000000000000000000000000";
    }

    public static PendingIntent createAuthToken(Context creatorContext, String targetPkg) {
        if (creatorContext == null) return null;
        int userId = ReceiverResolver.getContextUserId(creatorContext);
        String rawCreatorPkg = creatorContext.getPackageName();
        String safeCreatorPkg = TextUtils.isEmpty(rawCreatorPkg) ? ReplyProtocol.PKG_ANDROID : rawCreatorPkg;
        String nonceHex = obtainBootAuthNonceHex();
        String cacheKey = Process.myUid() + "#" + userId + "#" + safeCreatorPkg;
        PendingIntent cached = TOKEN_CACHE.get(cacheKey);
        if (cached != null) {
            try {
                if (cached.getCreatorUid() > 0) {
                    return cached;
                }
            } catch (Throwable ignored) {
            }
            TOKEN_CACHE.remove(cacheKey, cached);
        }
        Intent tokenIntent = new Intent(ReplyProtocol.ACTION_AUTH_TOKEN);
        tokenIntent.setPackage(safeCreatorPkg);
        tokenIntent.setData(Uri.parse("nachtwx://auth/u" + userId + "/" + nonceHex));
        int reqCode = 0x525200 ^ (userId & 0xFFFF);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent minted;
        if (Process.myUid() == Process.SYSTEM_UID) {
            final long ident = Binder.clearCallingIdentity();
            try {
                minted = PendingIntent.getBroadcast(creatorContext, reqCode, tokenIntent, flags);
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        } else {
            minted = PendingIntent.getBroadcast(creatorContext, reqCode, tokenIntent, flags);
        }
        if (minted != null && TOKEN_CACHE.size() < 16) {
            TOKEN_CACHE.put(cacheKey, minted);
        }
        return minted;
    }

    @SuppressWarnings("deprecation")
    private static int extractTrustedTokenCreatorUid(Intent intent) {
        if (intent == null) {
            return -1;
        }
        try {
            PendingIntent token = null;
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    token = intent.getParcelableExtra(ReplyProtocol.EXTRA_AUTH_TOKEN, PendingIntent.class);
                } catch (Throwable ignored) {
                }
            }
            if (token == null) {
                Parcelable p = intent.getParcelableExtra(ReplyProtocol.EXTRA_AUTH_TOKEN);
                if (p instanceof PendingIntent) {
                    token = (PendingIntent) p;
                }
            }
            if (token == null) {
                Bundle extras = intent.getExtras();
                if (extras != null) {
                    Object raw = extras.get(ReplyProtocol.EXTRA_AUTH_TOKEN);
                    if (raw instanceof PendingIntent) {
                        token = (PendingIntent) raw;
                    }
                }
            }
            if (token == null) {
                return -1;
            }
            int creatorUid = token.getCreatorUid();
            if (creatorUid <= 0) {
                return -1;
            }
            int myUid = Process.myUid();
            int creatorUserId = creatorUid / PER_USER_RANGE;
            int myUserId = myUid / PER_USER_RANGE;
            int creatorAppId = creatorUid % PER_USER_RANGE;
            String creatorPkg = token.getCreatorPackage();

            if (creatorUid == myUid) {
                return (TextUtils.isEmpty(creatorPkg) || ReplyProtocol.isTargetWeChatPackage(creatorPkg))
                        ? creatorUid : -1;
            }
            // Strictly bind system_server token to package "android" and either global UID 1000 or same-user system UID
            boolean isSameOrRootSystemUid = (creatorUid == Process.SYSTEM_UID)
                    || (creatorUserId == myUserId && creatorAppId == Process.SYSTEM_UID);
            if (isSameOrRootSystemUid && ReplyProtocol.PKG_ANDROID.equals(creatorPkg)) {
                return creatorUid;
            }
            return -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    public static boolean hasTrustedTokenOnly(Intent intent) {
        return extractTrustedTokenCreatorUid(intent) > 0;
    }

    public static boolean verifyIncomingBroadcast(Intent intent) {
        return verifyIncomingBroadcast(null, intent);
    }

    public static boolean verifyIncomingBroadcast(Context ctx, Intent intent) {
        int tokenCreatorUid = extractTrustedTokenCreatorUid(intent);
        if (tokenCreatorUid <= 0) {
            return false;
        }
        try {
            int myUserId = Process.myUid() / PER_USER_RANGE;
            return verifyImmutableUriAndMac(ctx, intent, myUserId, tokenCreatorUid);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean verifyImmutableUriAndMac(Context ctx, Intent intent, int myUserId, int tokenCreatorUid) {
        Uri data = intent.getData();
        if (data == null || !"nachtwx".equals(data.getScheme()) || !"dispatch".equals(data.getHost())) {
            return false;
        }
        List<String> segs = data.getPathSegments();
        if (segs == null || segs.size() < 6) {
            return false;
        }
        String op = intent.getStringExtra(ReplyProtocol.EXTRA_OP);
        int extraUser = intent.getIntExtra(ReplyProtocol.EXTRA_TARGET_USER_ID, -1);
        int extraChatType = intent.getIntExtra(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.WX_CHAT_UNKNOWN);
        int extraNotifId = intent.getIntExtra(ReplyProtocol.EXTRA_NOTIF_ID, 0);
        long extraIssuedAt = intent.getLongExtra(ReplyProtocol.EXTRA_ISSUED_AT, -1L);

        if (TextUtils.isEmpty(op) || !op.equals(segs.get(0))) return false;
        if (extraUser != myUserId || !("u" + extraUser).equals(segs.get(1))) return false;
        if (!("c" + extraChatType).equals(segs.get(2))) return false;
        if (!("n" + extraNotifId).equals(segs.get(3))) return false;

        String segTs = segs.get(4);
        if (segTs == null || segTs.length() < 2 || segTs.charAt(0) != 't') {
            return false;
        }
        long uriIssuedAt;
        try {
            uriIssuedAt = Long.parseLong(segTs.substring(1));
        } catch (NumberFormatException nfe) {
            return false;
        }
        if (uriIssuedAt <= 0L || uriIssuedAt != extraIssuedAt) {
            return false;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (uriIssuedAt > (nowElapsed + MAX_CLOCK_SKEW_MS)
                || (nowElapsed - uriIssuedAt) > MAX_DISPATCH_AGE_MS) {
            return false;
        }

        String segMac = segs.get(5);
        if (segMac == null || segMac.length() != (1 + HMAC_TAG_BYTES * 2) || segMac.charAt(0) != 'm') {
            return false;
        }
        String uriMacHex = segMac.substring(1);
        String extraMacHex = intent.getStringExtra(ReplyProtocol.EXTRA_IPC_MAC);
        if (!TextUtils.isEmpty(extraMacHex) && !uriMacHex.equalsIgnoreCase(extraMacHex)) {
            return false;
        }
        byte[] providedMac = hexToBytes(uriMacHex);
        if (providedMac == null || providedMac.length != HMAC_TAG_BYTES) {
            return false;
        }

        String hostPkg = intent.getStringExtra(ReplyProtocol.EXTRA_HOST_PKG);
        if (ctx != null && !TextUtils.isEmpty(ctx.getPackageName())) {
            if (TextUtils.isEmpty(hostPkg)) {
                hostPkg = ctx.getPackageName();
            } else if (!ctx.getPackageName().equals(hostPkg)) {
                return false;
            }
        }
        if (!ReplyProtocol.isTargetWeChatPackage(hostPkg)) {
            return false;
        }

        String notifTag = intent.hasExtra(ReplyProtocol.EXTRA_NOTIF_TAG)
                ? intent.getStringExtra(ReplyProtocol.EXTRA_NOTIF_TAG)
                : null;
        boolean directVerified = intent.getBooleanExtra(ReplyProtocol.EXTRA_DIRECT_VERIFIED, false);
        int cardSeq = intent.getIntExtra(ReplyProtocol.EXTRA_CARD_SEQ, 0);
        String peerUid = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UID);
        String peerUin = intent.getStringExtra(ReplyProtocol.EXTRA_PEER_UIN);
        String guildId = intent.getStringExtra(ReplyProtocol.EXTRA_GUILD_ID);
        String title = intent.getStringExtra(ReplyProtocol.EXTRA_TITLE);

        byte[] activeKey = obtainHmacKey(ctx, hostPkg, myUserId, false);
        byte[] expectedMac = computeMacTagBytes(
                activeKey, hostPkg, myUserId, op, extraChatType, extraNotifId, notifTag,
                directVerified, cardSeq, uriIssuedAt, peerUid, peerUin, guildId, title
        );
        if (expectedMac != null && MessageDigest.isEqual(expectedMac, providedMac)) {
            return true;
        }

        if (ctx != null) {
            byte[] refreshedKey = obtainHmacKey(ctx, hostPkg, myUserId, true);
            if (refreshedKey != activeKey) {
                byte[] refreshedMac = computeMacTagBytes(
                        refreshedKey, hostPkg, myUserId, op, extraChatType, extraNotifId, notifTag,
                        directVerified, cardSeq, uriIssuedAt, peerUid, peerUin, guildId, title
                );
                if (refreshedMac != null && MessageDigest.isEqual(refreshedMac, providedMac)) {
                    return true;
                }
            }
        }

        // In-process fallback key is ONLY valid for self-minted tokens when system_server hook is absent
        byte[] localFallback = (tokenCreatorUid == Process.myUid()) ? sProcessFallbackKey : null;
        if (localFallback != null && localFallback != activeKey) {
            byte[] fallbackMac = computeMacTagBytes(
                    localFallback, hostPkg, myUserId, op, extraChatType, extraNotifId, notifTag,
                    directVerified, cardSeq, uriIssuedAt, peerUid, peerUin, guildId, title
            );
            return fallbackMac != null && MessageDigest.isEqual(fallbackMac, providedMac);
        }
        return false;
    }

    public static String bytesToHex(byte[] bytes) {
        if (bytes == null) return "";
        char[] out = new char[bytes.length * 2];
        for (int j = 0; j < bytes.length; j++) {
            int v = bytes[j] & 0xFF;
            out[j * 2] = HEX_ARRAY[v >>> 4];
            out[j * 2 + 1] = HEX_ARRAY[v & 0x0F];
        }
        return new String(out);
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || (hex.length() & 1) != 0) return null;
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            data[i / 2] = (byte) ((hi << 4) + lo);
        }
        return data;
    }
}
