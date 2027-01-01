package com.nacht.wechat;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.text.TextUtils;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 为微信会话通知补充标准 Android RemoteInput 直接回复与「标为已读」动作，
 * 支持将「2个联系人发来3条消息」折叠通知还原为真实发信人与最新消息内容。
 */
public final class NotificationEnhancer {
    private NotificationEnhancer() {}

    private static final int FLAG_AUTOGROUP_SUMMARY_COMPAT = 0x00000400;

    private static final String[] MASKED_PLACEHOLDERS = {
            "你收到了一条消息",
            "你收到了一条微信消息",
            "你收到一条新消息",
            "您收到一条新消息",
            "收到一条新消息",
            "You have received a message",
            "You have a new message"
    };

    private static final Pattern MULTI_CONV_SUMMARY_TEXT_PATTERN =
            Pattern.compile("^\\[?\\d+\\s*个(?:联系人|好友|群|群聊|会话).*发来\\s*\\d+\\+?\\s*条.*");

    private static final Pattern PREFIX_CHAIN_COUNT_BADGE_PATTERN =
            Pattern.compile("^(\\s*)[\\(（\\[](?:共)?(\\d+\\+?)\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]\\s*");

    private static final Pattern ANY_INLINE_COUNT_BADGE_PATTERN =
            Pattern.compile("\\s*[\\(（\\[](?:共)?\\d+\\+?\\s*(?:条新消息|条未读消息|条未读|条消息|新消息|未读|条)[\\)）\\]]");

    private static final int PROCESS_BIRTH_SEED =
            (int) (((System.currentTimeMillis() / 17L) ^ (android.os.Process.myPid() * 313L)) & 0x007FFFF0);
    private static final AtomicInteger ACTION_PI_SEQ = new AtomicInteger(0x1000 + PROCESS_BIRTH_SEED);
    private static final AtomicInteger CHAT_PI_SEQ = new AtomicInteger(1 + (PROCESS_BIRTH_SEED & 0x000FFFFF));
    private static final ConcurrentHashMap<String, Integer> CHAT_PI_CODES = new ConcurrentHashMap<>();
    private static volatile boolean sNotifFieldsResolved;
    private static volatile Field sGroupAlertBehaviorField;
    private static volatile Field sGroupKeyField;
    private static volatile Field sSortKeyField;

    public static boolean shouldSkipNotification(Notification n) {
        if (n == null) return true;
        if ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0) return true;
        if ((n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) return true;
        if ((n.flags & FLAG_AUTOGROUP_SUMMARY_COMPAT) != 0) return true;
        if (Notification.CATEGORY_CALL.equals(n.category)
                || Notification.CATEGORY_PROGRESS.equals(n.category)) {
            return true;
        }
        Bundle extras = n.extras;
        if (extras != null) {
            if (extras.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false)) {
                return true;
            }
            if (extras.containsKey(Notification.EXTRA_PROGRESS_MAX)
                    && extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0) > 0) {
                return true;
            }
            if (extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)) {
                return true;
            }
        }
        return false;
    }

    public static ReplyProtocol.RouteHint stripStaleInjectedExtras(Notification n) {
        if (n == null || n.extras == null) return null;
        Bundle ex = n.extras;
        ReplyProtocol.RouteHint prior = null;
        if (ex.getBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, false)) {
            prior = new ReplyProtocol.RouteHint();
            prior.chatType = ex.getInt(ReplyProtocol.EXTRA_CHAT_TYPE, ReplyProtocol.WX_CHAT_UNKNOWN);
            prior.peerUid = ex.getString(ReplyProtocol.EXTRA_PEER_UID, "");
            prior.peerUin = ex.getString(ReplyProtocol.EXTRA_PEER_UIN, "");
            prior.guildId = ex.getString(ReplyProtocol.EXTRA_GUILD_ID, "");
            prior.title = ex.getString(ReplyProtocol.EXTRA_TITLE, "");
            prior.directVerified = ex.getBoolean(ReplyProtocol.EXTRA_DIRECT_VERIFIED, false);
        }
        ex.remove(ReplyProtocol.EXTRA_ISLAND_ENHANCED);
        ex.remove(ReplyProtocol.EXTRA_SYS_UPGRADED);
        ex.remove(ReplyProtocol.EXTRA_SYS_UPGRADED_V6);
        ex.remove(ReplyProtocol.EXTRA_CHAT_TYPE);
        ex.remove(ReplyProtocol.EXTRA_PEER_UID);
        ex.remove(ReplyProtocol.EXTRA_PEER_UIN);
        ex.remove(ReplyProtocol.EXTRA_GUILD_ID);
        ex.remove(ReplyProtocol.EXTRA_TITLE);
        ex.remove(ReplyProtocol.EXTRA_DIRECT_VERIFIED);
        ex.remove(ReplyProtocol.EXTRA_CARD_SEQ);
        ex.remove(ReplyProtocol.EXTRA_ISSUED_AT);
        ex.remove(ReplyProtocol.EXTRA_IPC_MAC);
        return prior;
    }

    public static boolean hasExistingRemoteInput(Notification n) {
        if (n != null && n.actions != null) {
            for (Notification.Action act : n.actions) {
                if (act != null && act.getRemoteInputs() != null && act.getRemoteInputs().length > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    public static String extractNotificationTitle(Notification n) {
        if (n == null || n.extras == null) return "";
        CharSequence convTitle = n.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
        if (!TextUtils.isEmpty(convTitle) && !isGenericAppTitle(convTitle.toString())) {
            return convTitle.toString().trim();
        }
        CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
        if (!TextUtils.isEmpty(title)) {
            return title.toString().trim();
        }
        CharSequence bigTitle = n.extras.getCharSequence(Notification.EXTRA_TITLE_BIG);
        if (!TextUtils.isEmpty(bigTitle)) {
            return bigTitle.toString().trim();
        }
        CharSequence subText = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        if (!TextUtils.isEmpty(subText)) {
            return subText.toString().trim();
        }
        return "";
    }

    public static String extractNotificationText(Notification n) {
        if (n == null || n.extras == null) return "";
        CharSequence text = n.extras.getCharSequence(Notification.EXTRA_TEXT);
        if (!TextUtils.isEmpty(text)) {
            return text.toString().trim();
        }
        CharSequence bigText = n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (!TextUtils.isEmpty(bigText)) {
            return bigText.toString().trim();
        }
        CharSequence[] lines = n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null && lines.length > 0) {
            for (int i = lines.length - 1; i >= 0; i--) {
                if (!TextUtils.isEmpty(lines[i])) {
                    return lines[i].toString().trim();
                }
            }
        }
        return "";
    }

    public static boolean isGenericAppTitle(String rawOrNormTitle) {
        if (TextUtils.isEmpty(rawOrNormTitle)) return true;
        String norm = PeerCache.normalizeTitle(rawOrNormTitle);
        return TextUtils.isEmpty(norm)
                || "微信".equalsIgnoreCase(norm)
                || "WeChat".equalsIgnoreCase(norm)
                || "Weixin".equalsIgnoreCase(norm)
                || "微信支付".equalsIgnoreCase(norm)
                || "微信团队".equalsIgnoreCase(norm)
                || "服务通知".equalsIgnoreCase(norm)
                || "服务号".equalsIgnoreCase(norm)
                || "服务号消息".equalsIgnoreCase(norm)
                || "订阅号".equalsIgnoreCase(norm)
                || "订阅号消息".equalsIgnoreCase(norm);
    }

    public static boolean isGenericAppOrMultiConvSummary(Notification n) {
        String title = extractNotificationTitle(n);
        if (isGenericAppTitle(title)) {
            return true;
        }
        String text = extractNotificationText(n);
        return !TextUtils.isEmpty(text) && MULTI_CONV_SUMMARY_TEXT_PATTERN.matcher(text).matches();
    }

    public static boolean isPrivacyMaskedWithoutTarget(Notification n, ReplyProtocol.RouteHint hint) {
        if (hint != null && hint.blacklistedTarget) {
            return true;
        }
        String text = extractNotificationText(n);
        for (String masked : MASKED_PLACEHOLDERS) {
            if (masked.equals(text)) {
                return true;
            }
        }
        boolean isMultiSummary = !TextUtils.isEmpty(text) && MULTI_CONV_SUMMARY_TEXT_PATTERN.matcher(text).matches();
        if (isMultiSummary) {
            if (hint != null && hint.hasDirectTarget()
                    && !TextUtils.isEmpty(hint.title) && !isGenericAppTitle(hint.title)
                    && !TextUtils.isEmpty(hint.uncollapsedText)) {
                return false;
            }
            return true;
        }
        if (hint != null && hint.hasDirectTarget()) {
            return false;
        }
        String title = extractNotificationTitle(n);
        return isGenericAppTitle(title);
    }

    private static void ensureNotificationFieldsResolved() {
        if (sNotifFieldsResolved) return;
        sNotifFieldsResolved = true;
        try {
            Field fAlert = Notification.class.getDeclaredField("mGroupAlertBehavior");
            fAlert.setAccessible(true);
            sGroupAlertBehaviorField = fAlert;
        } catch (Throwable ignored) {
        }
        try {
            Field fGroup = Notification.class.getDeclaredField("mGroupKey");
            fGroup.setAccessible(true);
            sGroupKeyField = fGroup;
        } catch (Throwable ignored) {
        }
        try {
            Field fSort = Notification.class.getDeclaredField("mSortKey");
            fSort.setAccessible(true);
            sSortKeyField = fSort;
        } catch (Throwable ignored) {
        }
    }

    public static void demoteSingleChatSummaryAndGrouping(Notification notification) {
        if (notification == null) return;
        ensureNotificationFieldsResolved();
        notification.flags &= ~Notification.FLAG_GROUP_SUMMARY;
        notification.flags &= ~Notification.FLAG_ONLY_ALERT_ONCE;
        notification.number = 0;
        if (Build.VERSION.SDK_INT >= 26 && sGroupAlertBehaviorField != null) {
            try {
                sGroupAlertBehaviorField.setInt(notification, Notification.GROUP_ALERT_ALL);
            } catch (Throwable ignored) {
            }
        }
        if (sGroupKeyField != null) {
            try {
                sGroupKeyField.set(notification, null);
            } catch (Throwable ignored) {
            }
        }
        if (sSortKeyField != null) {
            try {
                sSortKeyField.set(notification, null);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void sanitizeMultiCountMarkers(Notification notification, String cleanDisplayTarget) {
        if (notification == null || notification.extras == null) return;
        Bundle extras = notification.extras;

        if (!TextUtils.isEmpty(cleanDisplayTarget)) {
            extras.putCharSequence(Notification.EXTRA_TITLE, cleanDisplayTarget);
            if (extras.containsKey(Notification.EXTRA_TITLE_BIG)) {
                extras.putCharSequence(Notification.EXTRA_TITLE_BIG, cleanDisplayTarget);
            }
            if (extras.containsKey(Notification.EXTRA_CONVERSATION_TITLE)) {
                extras.putCharSequence(Notification.EXTRA_CONVERSATION_TITLE, cleanDisplayTarget);
            }
        }

        String curText = extractNotificationText(notification);
        if (!TextUtils.isEmpty(curText)) {
            String working = curText;
            for (int pass = 0; pass < 4; pass++) {
                Matcher m = PREFIX_CHAIN_COUNT_BADGE_PATTERN.matcher(working);
                if (!m.find()) {
                    break;
                }
                String tail = working.substring(m.end()).trim();
                if (TextUtils.isEmpty(tail)) {
                    break;
                }
                working = tail;
            }
            curText = working;
            extras.putCharSequence(Notification.EXTRA_TEXT, curText);
            if (extras.containsKey(Notification.EXTRA_BIG_TEXT)) {
                extras.putCharSequence(Notification.EXTRA_BIG_TEXT, curText);
            }
        }

        if (notification.tickerText != null) {
            notification.tickerText = ANY_INLINE_COUNT_BADGE_PATTERN
                    .matcher(notification.tickerText.toString())
                    .replaceAll("");
        }

        notification.number = 0;
        extras.remove("android.number");
        extras.remove(Notification.EXTRA_INFO_TEXT);
        extras.remove(Notification.EXTRA_SUMMARY_TEXT);
        extras.remove(Notification.EXTRA_SUB_TEXT);
        String template = extras.getString(Notification.EXTRA_TEMPLATE);
        if ("android.app.Notification$InboxStyle".equals(template)) {
            extras.remove(Notification.EXTRA_TEMPLATE);
            extras.remove(Notification.EXTRA_TEXT_LINES);
        }
    }

    public static boolean attachDirectReplyActions(Context creatorContext,
                                                   String hostPkg,
                                                   ComponentName staticReceiver,
                                                   Notification notification,
                                                   ReplyProtocol.RouteHint hint) {
        if (creatorContext == null || staticReceiver == null || notification == null || hint == null) {
            return false;
        }
        if (hint.blacklistedTarget || isPrivacyMaskedWithoutTarget(notification, hint)) {
            return false;
        }

        if (notification.extras == null) {
            notification.extras = new Bundle();
        }

        String currentNotifTitle = extractNotificationTitle(notification);
        String rawTitle = !TextUtils.isEmpty(currentNotifTitle) ? currentNotifTitle : hint.title;
        if (isGenericAppTitle(currentNotifTitle) && !TextUtils.isEmpty(hint.title) && !isGenericAppTitle(hint.title)) {
            rawTitle = hint.title;
        }
        String displayTarget = PeerCache.normalizeTitle(rawTitle);
        if (TextUtils.isEmpty(displayTarget)) {
            displayTarget = PeerCache.normalizeTitle(hint.title);
        }
        if (TextUtils.isEmpty(displayTarget)) {
            displayTarget = rawTitle;
        }

        if (!TextUtils.isEmpty(hint.uncollapsedText)) {
            String curBody = extractNotificationText(notification);
            if (TextUtils.isEmpty(curBody) || MULTI_CONV_SUMMARY_TEXT_PATTERN.matcher(curBody).matches()) {
                notification.extras.putCharSequence(Notification.EXTRA_TEXT, hint.uncollapsedText);
                if (notification.extras.containsKey(Notification.EXTRA_BIG_TEXT)) {
                    notification.extras.putCharSequence(Notification.EXTRA_BIG_TEXT, hint.uncollapsedText);
                }
            }
        }

        sanitizeMultiCountMarkers(notification, displayTarget);
        demoteSingleChatSummaryAndGrouping(notification);

        if (!ReplyProtocol.PKG_ANDROID.equals(creatorContext.getPackageName())) {
            Intent directChatIntent = PeerCache.lookupDirectChatIntent(hint.peerUid, displayTarget);
            if (directChatIntent != null && (notification.contentIntent == null || isGenericAppTitle(currentNotifTitle))) {
                try {
                    String peerKey = hostPkg + "|chat|" + (TextUtils.isEmpty(hint.peerUid) ? ("t:" + displayTarget) : ("u:" + hint.peerUid));
                    Integer assigned = CHAT_PI_CODES.get(peerKey);
                    if (assigned == null) {
                        if (CHAT_PI_CODES.size() > 512) {
                            CHAT_PI_CODES.clear();
                        }
                        int nextCode = 0x2A000000 | (CHAT_PI_SEQ.incrementAndGet() & 0x00FFFFFF);
                        Integer prev = CHAT_PI_CODES.putIfAbsent(peerKey, nextCode);
                        assigned = prev != null ? prev : nextCode;
                    }
                    PendingIntent dedicatedChatPi = PendingIntent.getActivity(
                            creatorContext,
                            assigned,
                            directChatIntent,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                    );
                    if (dedicatedChatPi != null) {
                        notification.contentIntent = dedicatedChatPi;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        String replyHintLabel = TextUtils.isEmpty(displayTarget) ? "回复消息" : ("回复 " + displayTarget);
        int targetUserId = ReceiverResolver.getContextUserId(creatorContext);
        int stableSeed = 0x30000000 | (ACTION_PI_SEQ.addAndGet(4) & 0x0FFFFFFF);
        long issuedAtElapsed = Math.max(1L, SystemClock.elapsedRealtime());
        PendingIntent authToken = IpcAuth.createAuthToken(creatorContext, hostPkg);

        Intent replyIntent = buildBaseActionIntent(
                creatorContext, staticReceiver, hostPkg, targetUserId, ReplyProtocol.OP_REPLY,
                hint, displayTarget, authToken, stableSeed, issuedAtElapsed
        );
        int replyPiFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            replyPiFlags |= PendingIntent.FLAG_MUTABLE;
        }
        PendingIntent replyPi = getBroadcastSafe(creatorContext, stableSeed + 1, replyIntent, replyPiFlags);

        RemoteInput remoteInput = new RemoteInput.Builder(ReplyProtocol.REMOTE_INPUT_KEY)
                .setLabel(replyHintLabel)
                .setAllowFreeFormInput(true)
                .build();

        Icon replyIcon = Icon.createWithResource("android", android.R.drawable.ic_menu_send);
        Notification.Action.Builder replyActionBuilder = new Notification.Action.Builder(replyIcon, "回复", replyPi)
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(false);
        if (Build.VERSION.SDK_INT >= 28) {
            replyActionBuilder.setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            replyActionBuilder.setContextual(false);
        }
        Bundle replyExtras = new Bundle();
        replyExtras.putBoolean("android.support.action.showsUserInterface", false);
        replyActionBuilder.addExtras(replyExtras);
        Notification.Action replyAction = replyActionBuilder.build();

        Intent readIntent = buildBaseActionIntent(
                creatorContext, staticReceiver, hostPkg, targetUserId, ReplyProtocol.OP_MARK_READ,
                hint, displayTarget, authToken, stableSeed, issuedAtElapsed
        );
        int readPiFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent readPi = getBroadcastSafe(creatorContext, stableSeed + 2, readIntent, readPiFlags);

        Icon readIcon = Icon.createWithResource("android", android.R.drawable.ic_menu_view);
        Notification.Action.Builder readBuilder = new Notification.Action.Builder(readIcon, "标为已读", readPi);
        if (Build.VERSION.SDK_INT >= 28) {
            readBuilder.setSemanticAction(Notification.Action.SEMANTIC_ACTION_MARK_AS_READ);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            readBuilder.setContextual(false);
        }
        Bundle readExtras = new Bundle();
        readExtras.putBoolean("android.support.action.showsUserInterface", false);
        readBuilder.addExtras(readExtras);
        Notification.Action markReadAction = readBuilder.build();

        notification.actions = new Notification.Action[]{replyAction, markReadAction};

        try {
            ArrayList<Notification.Action> wearableActions = new ArrayList<>(2);
            wearableActions.add(replyAction);
            wearableActions.add(markReadAction);
            Bundle wearableBundle = notification.extras.getBundle("android.wearable.EXTENSIONS");
            if (wearableBundle == null) {
                wearableBundle = new Bundle();
            }
            wearableBundle.putParcelableArrayList("actions", wearableActions);
            notification.extras.putBundle("android.wearable.EXTENSIONS", wearableBundle);
        } catch (Throwable ignored) {
        }

        notification.category = Notification.CATEGORY_MESSAGE;
        notification.extras.putInt(ReplyProtocol.EXTRA_CHAT_TYPE, hint.chatType);
        notification.extras.putString(ReplyProtocol.EXTRA_PEER_UID, hint.peerUid == null ? "" : hint.peerUid);
        notification.extras.putString(ReplyProtocol.EXTRA_PEER_UIN, hint.peerUin == null ? "" : hint.peerUin);
        notification.extras.putString(ReplyProtocol.EXTRA_GUILD_ID, hint.guildId == null ? "" : hint.guildId);
        notification.extras.putString(ReplyProtocol.EXTRA_TITLE, displayTarget == null ? "" : displayTarget);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_DIRECT_VERIFIED, hint.directVerified);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_ISLAND_ENHANCED, true);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED, true);
        notification.extras.putBoolean(ReplyProtocol.EXTRA_SYS_UPGRADED_V6, true);
        return true;
    }

    private static PendingIntent getBroadcastSafe(Context ctx, int reqCode, Intent intent, int flags) {
        if (Process.myUid() == Process.SYSTEM_UID) {
            final long ident = Binder.clearCallingIdentity();
            try {
                return PendingIntent.getBroadcast(ctx, reqCode, intent, flags);
            } finally {
                Binder.restoreCallingIdentity(ident);
            }
        }
        return PendingIntent.getBroadcast(ctx, reqCode, intent, flags);
    }

    private static Intent buildBaseActionIntent(Context creatorContext,
                                                ComponentName staticReceiver,
                                                String hostPkg,
                                                int targetUserId,
                                                String op,
                                                ReplyProtocol.RouteHint hint,
                                                String displayTarget,
                                                PendingIntent authToken,
                                                int cardSeq,
                                                long issuedAtElapsed) {
        Intent intent = new Intent(ReplyProtocol.ACTION_DIRECT_DISPATCH + "." + op);
        String macHex = IpcAuth.computeDispatchMacHex(
                creatorContext,
                hostPkg,
                targetUserId,
                op,
                hint.chatType,
                hint.notifId,
                hint.notifTag,
                hint.directVerified,
                cardSeq,
                issuedAtElapsed,
                hint.peerUid,
                hint.peerUin,
                hint.guildId,
                displayTarget
        );
        intent.setData(Uri.parse("nachtwx://dispatch/" + op
                + "/u" + targetUserId
                + "/c" + hint.chatType
                + "/n" + hint.notifId
                + "/t" + issuedAtElapsed
                + "/m" + macHex));
        intent.setComponent(staticReceiver);
        intent.setPackage(hostPkg);
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES | Intent.FLAG_RECEIVER_FOREGROUND);
        intent.putExtra(ReplyProtocol.EXTRA_OP, op);
        intent.putExtra(ReplyProtocol.EXTRA_HOST_PKG, hostPkg);
        intent.putExtra(ReplyProtocol.EXTRA_TARGET_USER_ID, targetUserId);
        intent.putExtra(ReplyProtocol.EXTRA_DIRECT_VERIFIED, hint.directVerified);
        intent.putExtra(ReplyProtocol.EXTRA_CARD_SEQ, cardSeq);
        intent.putExtra(ReplyProtocol.EXTRA_ISSUED_AT, issuedAtElapsed);
        intent.putExtra(ReplyProtocol.EXTRA_IPC_MAC, macHex);
        intent.putExtra(ReplyProtocol.EXTRA_AUTH_TOKEN, authToken);
        intent.putExtra(ReplyProtocol.EXTRA_CHAT_TYPE, hint.chatType);
        intent.putExtra(ReplyProtocol.EXTRA_PEER_UID, hint.peerUid == null ? "" : hint.peerUid);
        intent.putExtra(ReplyProtocol.EXTRA_PEER_UIN, hint.peerUin == null ? "" : hint.peerUin);
        intent.putExtra(ReplyProtocol.EXTRA_GUILD_ID, hint.guildId == null ? "" : hint.guildId);
        intent.putExtra(ReplyProtocol.EXTRA_TITLE, displayTarget == null ? "" : displayTarget);
        if (hint.notifTag != null) {
            intent.putExtra(ReplyProtocol.EXTRA_NOTIF_TAG, hint.notifTag);
        }
        intent.putExtra(ReplyProtocol.EXTRA_NOTIF_ID, hint.notifId);
        return intent;
    }
}
