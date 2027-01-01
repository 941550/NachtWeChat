package com.nacht.wechat;

import android.text.TextUtils;

/**
 * 跨进程常量、星河岛宿主协议标识及微信会话路由模型（Nacht·微 v1.0.4）。
 */
public final class ReplyProtocol {
    private ReplyProtocol() {}

    public static final String MODULE_PKG = "com.nacht.wechat";
    public static final String PKG_WECHAT = "com.tencent.mm";
    public static final String PKG_ANDROID = "android";

    public static final String ASTRAFLOW_PKG = "com.astraflow.tool";
    public static final String META_HOST_PROTOCOL = "com.astraisland.HOST_PROTOCOL";
    public static final String PERM_PUBLISH_ACTIVITY = "com.astraflow.tool.island.permission.PUBLISH_ACTIVITY";

    public static final String LOCAL_UI_PREF = "nacht_wx_local_ui";
    public static final String HOST_PEER_CACHE_PREF = "nacht_wx_peer_cache";
    public static final String HOST_DEX_BRIDGE_PREF = "nacht_wx_dex_bridge";
    public static final String KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted_wx_v1";

    public static final long COLD_WAKE_TIMEOUT_MS = 14_500L;
    public static final String HEARTBEAT_CHANNEL_ID = "__nachtwx_sys_ping__";
    public static final String RELEASE_HOLD_CHANNEL_ID = "__nachtwx_release_hold__";
    public static final String IPC_KEY_CHANNEL_ID = "__nachtwx_ipc_key__";
    public static final String HOST_PROTO_CHANNEL_ID = "__nachtwx_host_proto__";

    // Notification & Intent markers (strictly isolated namespace)
    public static final String REMOTE_INPUT_KEY = "wx_island_remote_input_text";
    public static final String EXTRA_ISLAND_ENHANCED = "com.nacht.wechat.ENHANCED";
    public static final String EXTRA_SYS_UPGRADED = "com.nacht.wechat.SYS_UPGRADED";
    public static final String EXTRA_SYS_UPGRADED_V6 = "com.nacht.wechat.SYS_UPGRADED_V6";

    public static final String ACTION_DIRECT_DISPATCH = "com.nacht.wechat.ACTION_DIRECT_DISPATCH";
    public static final String EXTRA_OP = "com.nacht.wechat.OP";
    public static final String OP_REPLY = "OP_DIRECT_REPLY";
    public static final String OP_MARK_READ = "OP_MARK_READ";

    public static final String EXTRA_AUTH_TOKEN = "com.nacht.wechat.AUTH_PI";
    public static final String ACTION_AUTH_TOKEN = "com.nacht.wechat.ACTION_AUTH_TOKEN";

    public static final String EXTRA_CHAT_TYPE = "com.nacht.wechat.CHAT_TYPE";
    public static final String EXTRA_PEER_UID = "com.nacht.wechat.TALKER";
    public static final String EXTRA_PEER_UIN = "com.nacht.wechat.PEER_ALIAS";
    public static final String EXTRA_GUILD_ID = "com.nacht.wechat.EXTRA_RESERVED";
    public static final String EXTRA_TITLE = "com.nacht.wechat.TITLE";
    public static final String EXTRA_NOTIF_TAG = "com.nacht.wechat.NOTIF_TAG";
    public static final String EXTRA_NOTIF_ID = "com.nacht.wechat.NOTIF_ID";
    public static final String EXTRA_HOST_PKG = "com.nacht.wechat.HOST_PKG";
    public static final String EXTRA_TARGET_USER_ID = "com.nacht.wechat.TARGET_USER_ID";
    public static final String EXTRA_DIRECT_VERIFIED = "com.nacht.wechat.DIRECT_VERIFIED";
    public static final String EXTRA_CARD_SEQ = "com.nacht.wechat.CARD_SEQ";
    public static final String EXTRA_ISSUED_AT = "com.nacht.wechat.ISSUED_AT";
    public static final String EXTRA_IPC_MAC = "com.nacht.wechat.IPC_MAC";

    public static final String ERR_AMBIGUOUS_TITLE = "ambiguous_title";
    public static final String ERR_INVALID_TALKER = "invalid_talker";

    // WeChat conversation type constants
    public static final int WX_CHAT_UNKNOWN = 0;
    public static final int WX_CHAT_C2C = 1;
    public static final int WX_CHAT_GROUP = 2;

    private static final String[] SYSTEM_BOX_BLACKLIST = {
            "notifymessage",
            "officialaccounts",
            "service_officialaccounts",
            "brandservicesessionholder",
            "opencustomerservicemsg",
            "fmessage",
            "newsapp",
            "qmessage",
            "tmessage",
            "floatbottle",
            "medianote",
            "voipapp",
            "lbsapp",
            "shakeapp",
            "feedsapp",
            "blogapp",
            "helper_entry",
            "weixin"
    };

    public static boolean isTargetWeChatPackage(String pkg) {
        return PKG_WECHAT.equals(pkg);
    }

    /**
     * 仅在微信主进程内挂载进程钩子，:push / :tools / :appbrand 子进程与离线推送完全不注入或交由 system_server 处理。
     */
    public static boolean shouldHookWeChatProcess(String hostPkg, String procName) {
        if (!PKG_WECHAT.equals(hostPkg)) return false;
        return TextUtils.isEmpty(procName) || hostPkg.equals(procName);
    }

    public static boolean isSupportedOp(String op) {
        return OP_REPLY.equals(op) || OP_MARK_READ.equals(op);
    }

    public static boolean isGroupTalker(String talker) {
        if (TextUtils.isEmpty(talker)) return false;
        String t = talker.trim();
        return t.endsWith("@chatroom") || t.endsWith("@im.chatroom");
    }

    public static boolean isBlacklistedSystemTalker(String talker) {
        if (TextUtils.isEmpty(talker)) return true;
        String lower = talker.trim().toLowerCase();
        if (lower.startsWith("gh_")) {
            return true;
        }
        for (String b : SYSTEM_BOX_BLACKLIST) {
            if (b.equals(lower)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断非空候选账号标识符是否明确命中 gh_* 公众号或微信系统通知盒黑名单，
     * 用于向通知管线透传 blacklistedTarget 标记，防止退化为按标题挂回复框或上岛。
     */
    public static boolean isExplicitlyBlacklistedTalkerCandidate(String raw) {
        if (TextUtils.isEmpty(raw)) return false;
        String t = raw.trim();
        if (t.length() < 2 || t.length() > 128) return false;
        if ("0".equals(t) || "null".equalsIgnoreCase(t)) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == ':' || c == '|') {
                return false;
            }
        }
        return isBlacklistedSystemTalker(t);
    }

    public static boolean isValidWeChatTalker(String talker) {
        if (TextUtils.isEmpty(talker)) return false;
        String t = talker.trim();
        if (t.length() < 2 || t.length() > 128) return false;
        if ("0".equals(t) || "null".equalsIgnoreCase(t)) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == ':' || c == '|') {
                return false;
            }
        }
        return !isBlacklistedSystemTalker(t);
    }

    public static int inferChatType(String talker) {
        if (!isValidWeChatTalker(talker)) return WX_CHAT_UNKNOWN;
        return isGroupTalker(talker) ? WX_CHAT_GROUP : WX_CHAT_C2C;
    }

    public static boolean isCompatibleChatTypeAndTalker(int chatType, String talker) {
        if (!isValidWeChatTalker(talker)) return false;
        if (chatType == WX_CHAT_GROUP) {
            return isGroupTalker(talker);
        }
        if (chatType == WX_CHAT_C2C) {
            return !isGroupTalker(talker);
        }
        return true;
    }

    public static final class RouteHint {
        public int chatType;
        public String peerUid; // WeChat talker (wxid_xxx / xxx@chatroom / xxx@openim)
        public String peerUin = "";
        public String guildId = "";
        public String title;
        public String uncollapsedText;
        public String notifTag;
        public int notifId;
        public boolean directVerified;
        public boolean blacklistedTarget;

        public boolean hasDirectTarget() {
            return !blacklistedTarget && isValidWeChatTalker(peerUid);
        }

        public RouteHint copy() {
            RouteHint c = new RouteHint();
            c.chatType = this.chatType;
            c.peerUid = this.peerUid;
            c.peerUin = this.peerUin;
            c.guildId = this.guildId;
            c.title = this.title;
            c.uncollapsedText = this.uncollapsedText;
            c.notifTag = this.notifTag;
            c.notifId = this.notifId;
            c.directVerified = this.directVerified;
            c.blacklistedTarget = this.blacklistedTarget;
            return c;
        }
    }
}
