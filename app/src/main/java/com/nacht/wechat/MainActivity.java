package com.nacht.wechat;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Pure-Native Hardware-Accelerated Apple iOS 26 "Monochrome Obsidian Clear Water-Droplet"
 * Nacht·微 控制面板 (v1.0.5 · 星河岛 SDK 0.2.0)。
 */
public final class MainActivity extends Activity implements ModuleStatus.StatusListener {

    private static final int[] CLAUSE_DURATIONS_SEC = {10, 4, 4};

    private static final String[] CLAUSE_SHORT_TAGS = {
            "① 封号风险",
            "② 权限与系统",
            "③ 免责与停用"
    };

    private static final String[] CLAUSE_TITLES = {
            "Hook 注入与账号封禁风险",
            "权限范围、系统框架与重启说明",
            "责任自负与停用卸载方式"
    };

    private static final String[] CLAUSE_AGREE_LABELS = {
            "已知悉封号风险 · 下一项 (2/3)",
            "已知悉系统风险 · 下一项 (3/3)",
            "自愿承担风险 · 同意进入"
    };

    private static final String[] CLAUSE_BODIES = {
            "本模块通过 LSPosed 注入微信主进程，调用客户端原有车载回复接口完成后台回消息与清未读；杀后台离线回复时，系统框架钩子会按需唤醒微信与 :push 进程发包。\n\n"
                    + "• 封号风险：微信对 Xposed 注入、后台唤醒发包及客户端环境均有风控检测。若使用改包版微信或同时启用其他微信模块，触发风控的概率会明显增加，可能导致限制登录、短期冻结甚至永久封号。\n\n"
                    + "• 账号建议：请勿在主力大号、工作号或绑定重要资产的账号（含系统分身账号）上使用，仅限测试小号体验。",
            "本模块仅作 Android 通知交互研究，与腾讯及星流（AstraFlow）官方无关，请勿用于群发或违规用途。\n\n"
                    + "• 权限说明：安装包仅声明星河岛投送权限（PUBLISH_ACTIVITY），无联网权限，也不申请任何安卓系统隐私权限；但纯本地运行不等于防封，只要对微信启用 Hook 即存在风控风险。\n\n"
                    + "• 系统与重启说明：勾选「系统框架」（system）会向 system_server 挂载通知与唤醒钩子，极少数定制固件若出现兼容异常可进救砖模式禁用模块。仅「快捷重启」功能需要 Root；软重启或重启手机会关闭全部运行中应用，免解临时 Root 设备请勿点「完整重启手机」，否则会丢失临时 Root。",
            "只要在 LSPosed 管理器中启用本模块，钩子即按所选作用域生效，视为您已阅读并同意上述说明。\n\n"
                    + "• 后果自负：因使用本模块产生的账号受限、冻结、封号、离线唤醒超时漏发、未保存数据丢失或系统异常等后果均由使用者自行承担，开发者不提供任何防封承诺或赔偿责任。\n\n"
                    + "• 停用方式：在面板内点退出不会关闭模块。如需停用，请前往 LSPosed 取消勾选本模块，重启手机（或强行停止微信）后卸载。"
    };

    private LiquidGlassUi.SceneController mScene;
    private LocalUiPrefs mUiPrefs;
    private FrameLayout mBlurTargetStage;
    private FrameLayout mDisclaimerOverlay;
    private LinearLayout mDisclaimerModalCard;
    private TextView[] mStepIndicatorPills;
    private LiquidGlassUi.SpecularGlassDrawable[] mStepIndicatorGlass;
    private TextView mModalHeaderTitle;
    private TextView mModalHeaderSub;
    private TextView mModalClauseHeading;
    private TextView mModalClauseBody;
    private ScrollView mClauseScroll;
    private ScrollView mMainScroll;
    private TextView mModalExitOrCancelBtn;
    private int mActiveClauseIndex = 0;
    private boolean mSequentialFlow = true;

    private FrameLayout mQuickRebootOverlay;
    private boolean mFullRebootConfirmArmed = false;
    private TextView mFullRebootTitleTv;
    private boolean mSoftRebootConfirmArmed = false;
    private TextView mSoftRebootTitleTv;
    private TextView mTimerBadge;
    private LiquidGlassUi.SpecularGlassDrawable mTimerBadgeGlass;
    private TextView mAgreeBtn;
    private LiquidGlassUi.SpecularGlassDrawable mAgreeBtnGlass;
    private CountDownTimer mCountdownTimer;
    private volatile boolean mModalLocked = false;
    private Object mApi33BackCookie;

    // Live reactive status widgets
    private LinearLayout mHeroStatusBox;
    private LiquidGlassUi.SpecularGlassDrawable mHeroStatusGlass;
    private TextView mHeroStatusHead;
    private TextView mHeroStatusDesc;
    private TextView mHeroScopeActionBtn;

    // Collapsible「本机环境」widgets
    private boolean mEnvExpanded = true;
    private TextView mEnvHeaderSummary;
    private LiquidGlassUi.ChevronIconView mEnvChevron;
    private LinearLayout mEnvBodyContainer;
    private TextView mEnvFrameworkPill;
    private TextView mEnvLspCheckBanner;
    private LiquidGlassUi.SpecularGlassDrawable mEnvCheckGlass;

    // Morphing Clear Water-Droplet Segmented Tab Bar
    private FrameLayout mSegTrackFrame;
    private View mSegDropletView;
    private TextView[] mSegButtons;
    private static final String STATE_SELECTED_TAB = "state_selected_tab";
    private static final String STATE_ENV_EXPANDED = "state_env_expanded";

    private int mSelectedTabIndex = 0;
    private boolean mSegDropletAnimating = false;
    private int mSegAnimToken = 0;
    private View mPaneGuide;
    private View mPaneDisclaimer;

    private void applyCrispShadow(TextView tv, boolean heading) {
        if (tv == null) return;
        float rad = LiquidGlassUi.dpF(this, heading ? 3.0f : 2.4f);
        float dy = LiquidGlassUi.dpF(this, 0.95f);
        tv.setShadowLayer(rad, 0f, dy, heading ? 0xCC000000 : 0xB8000000);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setupEdgeToEdgeBars();
        ModuleStatus.ensureInitialized();

        final LocalUiPrefs prefs = new LocalUiPrefs(this);
        mUiPrefs = prefs;

        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(0xFF0B0D10);
        mScene = new LiquidGlassUi.SceneController(rootFrame);

        mBlurTargetStage = new FrameLayout(this);
        mBlurTargetStage.addView(new LiquidGlassUi.AuroraBackdropView(this, mScene), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        ScrollView scroll = new ScrollView(this);
        mMainScroll = scroll;
        scroll.setFillViewport(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            @Override
            public void onScrollChange(View v, int scrollX, int scrollY, int oldScrollX, int oldScrollY) {
                if (mScene != null) {
                    mScene.setScrollY(scrollY);
                }
            }
        });

        LinearLayout contentCol = new LinearLayout(this);
        contentCol.setOrientation(LinearLayout.VERTICAL);
        contentCol.setClipChildren(false);
        contentCol.setClipToPadding(false);
        final int baseHorizPad = dp(16);
        final int minStatusTop = Math.max(dp(34), getSystemDimenPx("status_bar_height"));
        int topInset = minStatusTop + dp(14);
        int botInset = Math.max(dp(24), getSystemDimenPx("navigation_bar_height") + dp(16));
        contentCol.setPadding(baseHorizPad, topInset, baseHorizPad, botInset);
        if (Build.VERSION.SDK_INT >= 30) {
            final LinearLayout insetTarget = contentCol;
            insetTarget.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    if (insets != null) {
                        Insets sys = insets.getInsets(
                                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        );
                        int padLeft = baseHorizPad + Math.max(0, sys.left);
                        int padRight = baseHorizPad + Math.max(0, sys.right);
                        int padTop = Math.max(minStatusTop, sys.top) + dp(14);
                        int padBot = Math.max(dp(20), sys.bottom + dp(16));
                        v.setPadding(padLeft, padTop, padRight, padBot);
                    }
                    return insets;
                }
            });
        }

        contentCol.addView(buildHeroCard(), cardLayoutParams(dp(13)));
        contentCol.addView(buildPermanentBanRiskBanner(), cardLayoutParams(dp(13)));
        contentCol.addView(buildDeviceEnvironmentCard(), cardLayoutParams(dp(13)));
        contentCol.addView(buildQuickRebootEntryCard(), cardLayoutParams(dp(13)));
        contentCol.addView(buildSegmentedBar(), cardLayoutParams(dp(13)));

        mPaneGuide = buildGuidePane();
        mPaneDisclaimer = buildDisclaimerPane();

        contentCol.addView(mPaneGuide);
        contentCol.addView(mPaneDisclaimer);

        int initialTab = 0;
        if (savedInstanceState != null) {
            initialTab = savedInstanceState.getInt(STATE_SELECTED_TAB, 0) == 1 ? 1 : 0;
            mEnvExpanded = savedInstanceState.getBoolean(STATE_ENV_EXPANDED, true);
            if (!mEnvExpanded) {
                if (mEnvBodyContainer != null) {
                    mEnvBodyContainer.setVisibility(View.GONE);
                }
                if (mEnvChevron != null) {
                    mEnvChevron.setRotation(180f);
                }
            }
        }
        selectTab(initialTab, false);

        scroll.addView(contentCol, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        mBlurTargetStage.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootFrame.addView(mBlurTargetStage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mQuickRebootOverlay = buildQuickRebootOverlay();
        rootFrame.addView(mQuickRebootOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        mDisclaimerOverlay = buildDisclaimerOverlay(prefs);
        rootFrame.addView(mDisclaimerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        setContentView(rootFrame);

        applySnapshotToUi(ModuleStatus.getLatestSnapshot());

        if (!prefs.isDisclaimerAccepted()) {
            openSequentialDisclaimerFlow();
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (mScene != null) {
            mScene.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onStart() {
        super.onStart();
        ModuleStatus.addListener(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        enforceDarkBarAppearance();
        if (mScene != null) {
            mScene.start();
        }
        ModuleStatus.refreshSnapshot();
    }

    @Override
    protected void onPause() {
        if (mScene != null) {
            mScene.stop();
        }
        super.onPause();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        enforceDarkBarAppearance();
        if (mScene != null) {
            mScene.notifyInteraction(800L);
        }
        Window w = getWindow();
        if (w != null && w.getDecorView() != null) {
            w.getDecorView().post(new Runnable() {
                @Override
                public void run() {
                    enforceDarkBarAppearance();
                    if (mScene != null) {
                        mScene.notifyInteraction(600L);
                    }
                }
            });
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enforceDarkBarAppearance();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (outState != null) {
            outState.putInt(STATE_SELECTED_TAB, mSelectedTabIndex);
            outState.putBoolean(STATE_ENV_EXPANDED, mEnvExpanded);
        }
    }

    @Override
    protected void onStop() {
        ModuleStatus.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        cancelTimer();
        if (mScene != null) {
            mScene.stop();
        }
        if (Build.VERSION.SDK_INT >= 33 && mApi33BackCookie != null) {
            Api33BackHelper.unregister(this, mApi33BackCookie);
            mApi33BackCookie = null;
        }
        super.onDestroy();
    }

    private void syncPredictiveBackCallback() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        boolean disclaimerReviewOpen = !mModalLocked
                && mDisclaimerOverlay != null && mDisclaimerOverlay.getVisibility() == View.VISIBLE;
        boolean interceptBack = mModalLocked
                || disclaimerReviewOpen
                || (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE);
        if (interceptBack && mApi33BackCookie == null) {
            mApi33BackCookie = Api33BackHelper.register(this, new Runnable() {
                @Override
                public void run() {
                    if (mModalLocked) {
                        return;
                    }
                    if (mDisclaimerOverlay != null && mDisclaimerOverlay.getVisibility() == View.VISIBLE) {
                        closeMandatoryDisclaimerModal();
                        return;
                    }
                    if (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE) {
                        closeQuickRebootModal();
                    }
                }
            });
        } else if (!interceptBack && mApi33BackCookie != null) {
            Api33BackHelper.unregister(this, mApi33BackCookie);
            mApi33BackCookie = null;
        }
    }

    private static final class Api33BackHelper {
        static Object register(Activity activity, final Runnable action) {
            try {
                android.window.OnBackInvokedCallback cb = new android.window.OnBackInvokedCallback() {
                    @Override
                    public void onBackInvoked() {
                        action.run();
                    }
                };
                activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
                );
                return cb;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static void unregister(Activity activity, Object cookie) {
            try {
                if (cookie instanceof android.window.OnBackInvokedCallback) {
                    activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                            (android.window.OnBackInvokedCallback) cookie
                    );
                }
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onStatusUpdated(ModuleStatus.Snapshot snapshot) {
        applySnapshotToUi(snapshot);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getKeyCode() == KeyEvent.KEYCODE_BACK && mModalLocked) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        if (mModalLocked) {
            return;
        }
        if (!mModalLocked && mDisclaimerOverlay != null && mDisclaimerOverlay.getVisibility() == View.VISIBLE) {
            closeMandatoryDisclaimerModal();
            return;
        }
        if (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE) {
            closeQuickRebootModal();
            return;
        }
        super.onBackPressed();
    }

    private View buildHeroCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 28f), 10f);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        Bitmap avatarBmp = null;
        try {
            int targetPx = Math.max(64, dp(50));
            BitmapFactory.Options boundsOpts = new BitmapFactory.Options();
            boundsOpts.inJustDecodeBounds = true;
            BitmapFactory.decodeResource(getResources(), R.drawable.app_avatar, boundsOpts);
            BitmapFactory.Options decodeOpts = new BitmapFactory.Options();
            int sample = 1;
            while ((boundsOpts.outWidth / (sample * 2)) >= targetPx
                    && (boundsOpts.outHeight / (sample * 2)) >= targetPx) {
                sample *= 2;
            }
            decodeOpts.inSampleSize = sample;
            avatarBmp = BitmapFactory.decodeResource(getResources(), R.drawable.app_avatar, decodeOpts);
        } catch (Throwable ignored) {
        }
        LiquidGlassUi.RoundedAvatarView avatarView = new LiquidGlassUi.RoundedAvatarView(this, avatarBmp, 15f);
        LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(dp(50), dp(50));
        avLp.setMarginEnd(dp(13));
        topRow.addView(avatarView, avLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titleColLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);

        TextView titleTv = new TextView(this);
        titleTv.setText("Nacht·微");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        applyCrispShadow(titleTv, true);
        titleCol.addView(titleTv);

        TextView subTv = new TextView(this);
        subTv.setText("星河岛 SDK " + ModuleStatus.ASTRA_SDK_VERSION + " · 微信消息上岛");
        subTv.setTextColor(0xF0F1F5F9);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.6f);
        subTv.setPadding(0, dp(2), 0, 0);
        applyCrispShadow(subTv, false);
        titleCol.addView(subTv);
        topRow.addView(titleCol, titleColLp);

        TextView verPill = new TextView(this);
        verPill.setText("v" + resolveModuleVersionName());
        verPill.setTextColor(Color.WHITE);
        verPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        verPill.setTypeface(Typeface.DEFAULT_BOLD);
        verPill.setPadding(dp(12), dp(5), dp(12), dp(5));
        applyCrispShadow(verPill, true);
        LiquidGlassUi.bindGlass(verPill, mScene, LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f), 3f);
        topRow.addView(verPill);
        card.addView(topRow);

        mHeroStatusBox = new LinearLayout(this);
        mHeroStatusBox.setOrientation(LinearLayout.VERTICAL);
        mHeroStatusBox.setPadding(dp(14), dp(12), dp(14), dp(12));
        mHeroStatusGlass = LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 19f, 0.08f, 0.76f, 0.50f, 0.10f);
        LiquidGlassUi.bindGlass(mHeroStatusBox, mScene, mHeroStatusGlass, 3f);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        sbLp.topMargin = dp(14);

        mHeroStatusHead = new TextView(this);
        mHeroStatusHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f);
        mHeroStatusHead.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mHeroStatusHead, true);
        mHeroStatusBox.addView(mHeroStatusHead);

        mHeroStatusDesc = new TextView(this);
        mHeroStatusDesc.setTextColor(0xFAF8FAFC);
        mHeroStatusDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.4f);
        mHeroStatusDesc.setLineSpacing(dp(3.2f), 1f);
        mHeroStatusDesc.setPadding(0, dp(5), 0, 0);
        applyCrispShadow(mHeroStatusDesc, false);
        mHeroStatusBox.addView(mHeroStatusDesc);

        mHeroScopeActionBtn = new TextView(this);
        mHeroScopeActionBtn.setText("一键授权微信与系统框架作用域");
        mHeroScopeActionBtn.setGravity(Gravity.CENTER);
        mHeroScopeActionBtn.setTextColor(Color.WHITE);
        mHeroScopeActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.4f);
        mHeroScopeActionBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mHeroScopeActionBtn.setPadding(dp(12), dp(8.5f), dp(12), dp(8.5f));
        applyCrispShadow(mHeroScopeActionBtn, true);
        LiquidGlassUi.bindGlass(
                mHeroScopeActionBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 13f, 1f, 1f, 1f, 0.14f), 3f
        );
        mHeroScopeActionBtn.setVisibility(View.GONE);
        mHeroScopeActionBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ModuleStatus.requestRecommendedScope(MainActivity.this);
            }
        });
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        actLp.topMargin = dp(9);
        mHeroStatusBox.addView(mHeroScopeActionBtn, actLp);

        card.addView(mHeroStatusBox, sbLp);
        return card;
    }

    private View buildPermanentBanRiskBanner() {
        LinearLayout banner = new LinearLayout(this);
        banner.setOrientation(LinearLayout.VERTICAL);
        banner.setPadding(dp(16), dp(13), dp(16), dp(13));
        LiquidGlassUi.bindGlass(
                banner, mScene,
                LiquidGlassUi.SpecularGlassDrawable.tintedCard(this, 24f, 0.92f, 0.15f, 0.32f, 0.12f), 8f
        );

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView head = new TextView(this);
        head.setText("风控提示 · 请勿用于主力大号");
        head.setTextColor(0xFFFFE4E6);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(head, true);
        top.addView(head, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView action = new TextView(this);
        action.setText("风险声明 ›");
        action.setTextColor(0xFFFFCCD5);
        action.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.8f);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(action, true);
        top.addView(action);
        banner.addView(top);

        TextView desc = new TextView(this);
        desc.setText("Hook 微信后台发消息可能触发风控导致限制登录、冻结或封号（搭配改包或其他微信模块风险更高），仅限小号测试。");
        desc.setTextColor(0xFAFFF1F2);
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.1f);
        desc.setLineSpacing(dp(2.8f), 1f);
        desc.setPadding(0, dp(5), 0, 0);
        applyCrispShadow(desc, false);
        banner.addView(desc);

        attachPressFeedback(banner);
        banner.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectTab(1, true);
                if (mMainScroll != null) {
                    mMainScroll.post(new Runnable() {
                        @Override
                        public void run() {
                            View anchor = mSegTrackFrame != null ? mSegTrackFrame : mPaneDisclaimer;
                            if (anchor != null) {
                                int topClearance = Math.max(dp(52), getSystemDimenPx("status_bar_height") + dp(14));
                                mMainScroll.smoothScrollTo(0, Math.max(0, anchor.getTop() - topClearance));
                            }
                        }
                    });
                }
            }
        });
        return banner;
    }

    private View buildDeviceEnvironmentCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(16), dp(15), dp(16), dp(15));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 26f), 9f);

        String rawModel = safeStr(Build.MODEL, "Android");
        String rawBrand = formatBrand(safeStr(Build.BRAND, safeStr(Build.MANUFACTURER, "")));
        String fullModel = (!TextUtils.isEmpty(rawBrand) && !rawModel.toLowerCase().startsWith(rawBrand.toLowerCase()))
                ? (rawBrand + " " + rawModel)
                : rawModel;
        String release = safeStr(Build.VERSION.RELEASE, "15");
        int sdkInt = Build.VERSION.SDK_INT;
        String firmware = safeStr(Build.DISPLAY, safeStr(Build.ID, "Unknown"));

        LinearLayout headerRow = new LinearLayout(this);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(this);
        titleTv.setText("本机环境");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        applyCrispShadow(titleTv, true);
        headerRow.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mEnvHeaderSummary = new TextView(this);
        mEnvHeaderSummary.setText(rawModel + " · Android " + release);
        mEnvHeaderSummary.setTextColor(0xF0F1F5F9);
        mEnvHeaderSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        applyCrispShadow(mEnvHeaderSummary, false);
        headerRow.addView(mEnvHeaderSummary);

        mEnvChevron = new LiquidGlassUi.ChevronIconView(this);
        LinearLayout.LayoutParams chevLp = new LinearLayout.LayoutParams(dp(18), dp(18));
        chevLp.setMarginStart(dp(5));
        headerRow.addView(mEnvChevron, chevLp);

        headerRow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                mEnvExpanded = !mEnvExpanded;
                if (mEnvBodyContainer != null) {
                    mEnvBodyContainer.setVisibility(mEnvExpanded ? View.VISIBLE : View.GONE);
                }
                syncClampedScrollToScene(650L);
                if (mEnvChevron != null) {
                    mEnvChevron.animate()
                            .rotation(mEnvExpanded ? 0f : 180f)
                            .setDuration(220L)
                            .setInterpolator(new DecelerateInterpolator())
                            .start();
                }
            }
        });
        card.addView(headerRow);

        mEnvBodyContainer = new LinearLayout(this);
        mEnvBodyContainer.setOrientation(LinearLayout.VERTICAL);
        mEnvBodyContainer.setClipChildren(false);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        bodyLp.topMargin = dp(12);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        TextView pillModel = createEnvCapsulePill("机型：" + fullModel, false);
        TextView pillSys = createEnvCapsulePill("安卓：" + release + " (API " + sdkInt + ")", false);
        LinearLayout.LayoutParams leftColLp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftColLp1.setMarginEnd(dp(8));
        row1.addView(pillModel, leftColLp1);
        row1.addView(pillSys, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mEnvBodyContainer.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        row2Lp.topMargin = dp(8);

        TextView pillFw = createEnvCapsulePill("固件：" + firmware, true);
        mEnvFrameworkPill = createEnvCapsulePill("框架：检测中...", false);
        LinearLayout.LayoutParams leftColLp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        leftColLp2.setMarginEnd(dp(8));
        row2.addView(pillFw, leftColLp2);
        row2.addView(mEnvFrameworkPill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mEnvBodyContainer.addView(row2, row2Lp);

        mEnvLspCheckBanner = new TextView(this);
        mEnvLspCheckBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.9f);
        mEnvLspCheckBanner.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mEnvLspCheckBanner.setLineSpacing(dp(2.2f), 1f);
        mEnvLspCheckBanner.setPadding(dp(12), dp(9), dp(12), dp(9));
        applyCrispShadow(mEnvLspCheckBanner, false);
        mEnvCheckGlass = LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 14f, 0.08f, 0.76f, 0.50f, 0.09f);
        LiquidGlassUi.bindGlass(mEnvLspCheckBanner, mScene, mEnvCheckGlass, 2f);
        LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        chkLp.topMargin = dp(9);
        mEnvBodyContainer.addView(mEnvLspCheckBanner, chkLp);

        card.addView(mEnvBodyContainer, bodyLp);
        return card;
    }

    private TextView createEnvCapsulePill(String text, boolean middleEllipsize) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setSingleLine(true);
        tv.setEllipsize(middleEllipsize ? TextUtils.TruncateAt.MIDDLE : TextUtils.TruncateAt.END);
        tv.setPadding(dp(11), dp(9.5f), dp(11), dp(9.5f));
        applyCrispShadow(tv, false);
        LiquidGlassUi.bindGlass(
                tv, mScene,
                LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 15f, 0f, 0f, 0f, 0f), 2f
        );
        return tv;
    }

    private void applySnapshotToUi(ModuleStatus.Snapshot snap) {
        if (snap == null) {
            snap = ModuleStatus.Snapshot.disconnected();
        }
        String fwName = TextUtils.isEmpty(snap.frameworkName) ? "LSPosed" : snap.frameworkName;
        String fwVerSuffix = TextUtils.isEmpty(snap.frameworkVersion) ? "" : (" " + snap.frameworkVersion);

        if (!snap.serviceConnected) {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.92f, 0.16f, 0.32f, 0.14f);
            }
            mHeroStatusHead.setText("○ 模块未激活或框架不支持");
            mHeroStatusHead.setTextColor(0xFFFFCCD5);
            mHeroStatusDesc.setText("未连接到 libxposed API 102 服务，请确认已安装支持 API 102 的 LSPosed 并在管理器中启用本模块。");
            mHeroScopeActionBtn.setVisibility(View.GONE);

            mEnvFrameworkPill.setText("框架：未激活");
            mEnvFrameworkPill.setTextColor(0xFFFFCCD5);
            mEnvLspCheckBanner.setText("✕ 未连接框架服务：需 LSPosed API ≥ 102");
            mEnvLspCheckBanner.setTextColor(0xFFFFE4E6);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.92f, 0.16f, 0.32f, 0.12f);
            }
            return;
        }

        if (!snap.isApiVersionSupported()) {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.95f, 0.62f, 0.10f, 0.14f);
            }
            mHeroStatusHead.setText("LSPosed 版本过低 (API " + snap.apiVersion + " < 102)");
            mHeroStatusHead.setTextColor(0xFFFDE68A);
            mHeroStatusDesc.setText("当前 " + fwName + fwVerSuffix + " 为 API " + snap.apiVersion
                    + "，请升级至支持 API 102 的版本。");
            mHeroScopeActionBtn.setVisibility(View.GONE);

            mEnvFrameworkPill.setText("框架：" + fwName + " · " + snap.apiVersion);
            mEnvFrameworkPill.setTextColor(0xFFFDE68A);
            mEnvLspCheckBanner.setText("⚠ 框架版本过低：当前 API " + snap.apiVersion + "，需升级至 API 102+");
            mEnvLspCheckBanner.setTextColor(0xFFFEF3C7);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.95f, 0.62f, 0.10f, 0.12f);
            }
            return;
        }

        mEnvFrameworkPill.setText("框架：" + fwName + " · " + snap.apiVersion);
        mEnvFrameworkPill.setTextColor(Color.WHITE);

        boolean hasWx = snap.hasWeChatScope();
        boolean hasSys = snap.hasSystemFrameworkScope();

        if (!hasWx) {
            if (mHeroStatusGlass != null) {
                mHeroStatusGlass.setTint(0.95f, 0.62f, 0.10f, 0.13f);
            }
            mHeroStatusHead.setText("● " + fwName + " API " + snap.apiVersion + " · 待勾选微信");
            mHeroStatusHead.setTextColor(0xFFFDE68A);
            mHeroStatusDesc.setText("尚未勾选微信作用域，点击下方按钮或前往 LSPosed 管理器勾选。");
            mHeroScopeActionBtn.setVisibility(View.VISIBLE);

            mEnvLspCheckBanner.setText("✓ 框架正常：" + fwName + fwVerSuffix
                    + " (API " + snap.apiVersion + ") · 待勾选微信");
            mEnvLspCheckBanner.setTextColor(0xFFFEF3C7);
            if (mEnvCheckGlass != null) {
                mEnvCheckGlass.setTint(0.95f, 0.62f, 0.10f, 0.12f);
            }
        } else {
            String liveSysBeat = ModuleStatus.queryLiveSystemServerHeartbeat(this);
            boolean sysAlive = !TextUtils.isEmpty(liveSysBeat);
            boolean effectiveSysScope = hasSys || sysAlive;

            if (mHeroStatusGlass != null) {
                if (sysAlive) {
                    mHeroStatusGlass.setTint(0.08f, 0.78f, 0.52f, 0.10f);
                } else {
                    mHeroStatusGlass.setTint(0.95f, 0.62f, 0.10f, 0.13f);
                }
            }
            mHeroStatusHead.setText(sysAlive
                    ? ("● " + fwName + " API " + snap.apiVersion + " · 双作用域已就绪")
                    : ("● " + fwName + " API " + snap.apiVersion + " · 待激活系统框架"));
            mHeroStatusHead.setTextColor(sysAlive ? 0xFF86EFAC : 0xFFFDE68A);

            ModuleStatus.AstraHostInfo hostInfo = ModuleStatus.queryAstraHostInfo(this);
            if (sysAlive) {
                if (hostInfo.isSdkProtocolMatched()) {
                    mHeroStatusDesc.setText("星河岛 SDK 0.2.0（协议 v8）卡片回复、多会话消息展开、离线回复与已读消通知已生效。");
                } else if (hostInfo.installed && hostInfo.hostProtocol > 0) {
                    mHeroStatusDesc.setText("当前星流版本为协议 v" + hostInfo.hostProtocol + "（SDK 0.2.0 需 v8），已自动切换为通知上岛兼容模式。");
                } else {
                    mHeroStatusDesc.setText("私聊与群聊通知上岛回复、多会话展开、离线回复与已读消通知已生效。");
                }
            } else if (snap.hasOnlyAndroidWithoutSystem()) {
                mHeroStatusDesc.setText("当前勾选的是「Android 系统」（android）而非系统服务，请补勾「系统框架」（system）后重启手机或软重启用户空间。");
            } else if (hasSys) {
                mHeroStatusDesc.setText("已勾选「系统框架」，需重启后生效；临时 Root 设备请用下方「快捷重启 → 软重启用户空间」。");
            } else {
                mHeroStatusDesc.setText("微信作用域已生效；补勾「系统框架」（system）并重启后可支持 SDK 卡片权限与杀后台离线回复。");
            }

            mHeroScopeActionBtn.setVisibility(effectiveSysScope ? View.GONE : View.VISIBLE);
            if (!effectiveSysScope) {
                mHeroScopeActionBtn.setText("补勾「系统框架」作用域");
            }

            if (sysAlive) {
                String hostSuffix = hostInfo.isSdkProtocolMatched()
                        ? (" · 星河岛协议 v" + hostInfo.hostProtocol)
                        : (hostInfo.installed && hostInfo.hostProtocol > 0
                                ? (" · 星流协议 v" + hostInfo.hostProtocol)
                                : "");
                mEnvLspCheckBanner.setText("✓ 运行正常：" + fwName + fwVerSuffix
                        + " (API " + snap.apiVersion + ") · 作用域已就绪" + hostSuffix);
                mEnvLspCheckBanner.setTextColor(0xFFBBF7D0);
                if (mEnvCheckGlass != null) {
                    mEnvCheckGlass.setTint(0.08f, 0.78f, 0.52f, 0.09f);
                }
            } else {
                mEnvLspCheckBanner.setText("⚠ 系统框架未生效：请勾选「系统框架」并重启手机或软重启用户空间");
                mEnvLspCheckBanner.setTextColor(0xFFFEF3C7);
                if (mEnvCheckGlass != null) {
                    mEnvCheckGlass.setTint(0.95f, 0.62f, 0.10f, 0.12f);
                }
            }
        }
    }

    private String resolveModuleVersionName() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && !TextUtils.isEmpty(pi.versionName)) {
                return pi.versionName.trim();
            }
        } catch (Throwable ignored) {
        }
        return "1.0.5";
    }

    private static String safeStr(String val, String fallback) {
        return TextUtils.isEmpty(val) ? fallback : val.trim();
    }

    private static String formatBrand(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        String t = raw.trim();
        if ("oneplus".equalsIgnoreCase(t)) return "OnePlus";
        if ("oppo".equalsIgnoreCase(t)) return "OPPO";
        if ("realme".equalsIgnoreCase(t)) return "realme";
        if ("vivo".equalsIgnoreCase(t)) return "vivo";
        if ("iqoo".equalsIgnoreCase(t)) return "iQOO";
        if ("xiaomi".equalsIgnoreCase(t)) return "Xiaomi";
        if ("redmi".equalsIgnoreCase(t)) return "Redmi";
        if (t.length() > 1) {
            return Character.toUpperCase(t.charAt(0)) + t.substring(1);
        }
        return t.toUpperCase();
    }

    private View buildQuickRebootEntryCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 25f), 9f);

        LiquidGlassUi.RefreshIconView iconView = new LiquidGlassUi.RefreshIconView(this, mScene);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(42), dp(42));
        ilp.setMarginEnd(dp(13));
        card.addView(iconView, ilp);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = new TextView(this);
        titleTv.setText("快捷重启");
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        titleTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        applyCrispShadow(titleTv, true);
        textCol.addView(titleTv);

        TextView subTv = new TextView(this);
        subTv.setText("重启微信、系统界面或软重启系统框架（需 Root）");
        subTv.setTextColor(0xF0F1F5F9);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.3f);
        subTv.setPadding(0, dp(3), 0, 0);
        applyCrispShadow(subTv, false);
        textCol.addView(subTv);

        card.addView(textCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrowTv = new TextView(this);
        arrowTv.setText("›");
        arrowTv.setTextColor(Color.WHITE);
        arrowTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        arrowTv.setPadding(dp(8), 0, dp(2), 0);
        applyCrispShadow(arrowTv, true);
        card.addView(arrowTv);

        attachPressFeedback(card);
        card.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openQuickRebootModal();
            }
        });
        return card;
    }

    private FrameLayout buildQuickRebootOverlay() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xB8040507);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setVisibility(View.GONE);
        overlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeQuickRebootModal();
            }
        });

        LinearLayout sheet = new LinearLayout(this);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        sheet.setClipChildren(false);
        sheet.setPadding(dp(20), dp(22), dp(20), dp(20));
        LiquidGlassUi.bindGlass(
                sheet, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalSheet(this, 30f, 0f, 0f, 0f, 0f), 18f
        );

        TextView titleTv = new TextView(this);
        titleTv.setText("快捷重启");
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setTextColor(Color.WHITE);
        titleTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(titleTv, true);
        sheet.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView subTv = new TextView(this);
        subTv.setText("需 Root 权限 · 软重启或重启手机前请先保存其他应用数据");
        subTv.setGravity(Gravity.CENTER);
        subTv.setTextColor(0xEBF1F5F9);
        subTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.3f);
        subTv.setPadding(0, dp(4), 0, dp(16));
        applyCrispShadow(subTv, false);
        sheet.addView(subTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        ScrollView optionsScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int screenH = getResources().getDisplayMetrics().heightPixels;
                int maxH = Math.max(dp(240), (int) (screenH * 0.62f));
                int cappedSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
                super.onMeasure(widthMeasureSpec, cappedSpec);
            }
        };
        optionsScroll.setVerticalScrollBarEnabled(false);

        LinearLayout optionsCol = new LinearLayout(this);
        optionsCol.setOrientation(LinearLayout.VERTICAL);
        optionsCol.setClipChildren(false);

        optionsCol.addView(createRebootOptionCard(
                "同时重启系统界面与微信",
                "更新模块后一键刷新微信与系统通知栏",
                "推荐",
                true,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_BOTH_SYSUI_AND_WX);
                    }
                }
        ), cardLayoutParams(dp(10)));

        optionsCol.addView(createRebootOptionCard(
                "仅重启系统界面",
                "重启 SystemUI，刷新状态栏与星河岛显示",
                null,
                false,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_ONLY_SYSUI);
                    }
                }
        ), cardLayoutParams(dp(10)));

        optionsCol.addView(createRebootOptionCard(
                "仅重启微信",
                "强行停止微信（含应用分身），重新打开即可加载模块",
                null,
                false,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_ONLY_WX);
                    }
                }
        ), cardLayoutParams(dp(10)));

        View softRebootCard = createRebootOptionCard(
                "软重启用户空间",
                "不重启内核重载系统框架，免解临时 Root 设备请用此项",
                "免解推荐",
                false,
                false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!mSoftRebootConfirmArmed) {
                            mSoftRebootConfirmArmed = true;
                            if (mSoftRebootTitleTv != null) {
                                mSoftRebootTitleTv.setText("再次点击确认软重启用户空间");
                                mSoftRebootTitleTv.setTextColor(0xFFFDE68A);
                            }
                            return;
                        }
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_SOFT_REBOOT_USERSPACE);
                    }
                }
        );
        if (softRebootCard instanceof ViewGroup && ((ViewGroup) softRebootCard).getChildCount() > 0) {
            View topRow = ((ViewGroup) softRebootCard).getChildAt(0);
            if (topRow instanceof ViewGroup && ((ViewGroup) topRow).getChildCount() > 0
                    && ((ViewGroup) topRow).getChildAt(0) instanceof TextView) {
                mSoftRebootTitleTv = (TextView) ((ViewGroup) topRow).getChildAt(0);
            }
        }
        optionsCol.addView(softRebootCard, cardLayoutParams(dp(10)));

        optionsCol.addView(createRebootOptionCard(
                "完整重启手机",
                "常规 Root 设备重载系统框架；临时 Root 设备点此会掉 Root",
                "免解勿点",
                false,
                true,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (!mFullRebootConfirmArmed) {
                            mFullRebootConfirmArmed = true;
                            if (mFullRebootTitleTv != null) {
                                mFullRebootTitleTv.setText("再次点击确认重启手机");
                                mFullRebootTitleTv.setTextColor(0xFFFFCCD5);
                            }
                            return;
                        }
                        closeQuickRebootModal();
                        RootRebootHelper.execute(MainActivity.this, RootRebootHelper.ACTION_FULL_REBOOT);
                    }
                }
        ), cardLayoutParams(0));

        optionsScroll.addView(optionsCol, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        LinearLayout.LayoutParams oslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        oslp.bottomMargin = dp(14);
        sheet.addView(optionsScroll, oslp);

        TextView cancelBtn = new TextView(this);
        cancelBtn.setText("取消");
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setTextColor(Color.WHITE);
        cancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setPadding(0, dp(11), 0, dp(11));
        applyCrispShadow(cancelBtn, true);
        LiquidGlassUi.bindGlass(
                cancelBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 16f, 1f, 1f, 1f, 0.06f), 2f
        );
        attachPressFeedback(cancelBtn);
        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeQuickRebootModal();
            }
        });
        sheet.addView(cancelBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );
        slp.leftMargin = dp(20);
        slp.rightMargin = dp(20);
        overlay.addView(sheet, slp);
        return overlay;
    }

    private View createRebootOptionCard(String title,
                                        String sub,
                                        String badgeText,
                                        boolean highlighted,
                                        boolean isFullReboot,
                                        View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(15), dp(13), dp(15), dp(13));
        if (highlighted) {
            LiquidGlassUi.bindGlass(
                    box, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 1f, 1f, 1f, 0.10f), 3f
            );
        } else if (isFullReboot) {
            LiquidGlassUi.bindGlass(
                    box, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 0.92f, 0.16f, 0.32f, 0.12f), 3f
            );
        } else {
            LiquidGlassUi.bindGlass(
                    box, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 0f, 0f, 0f, 0f), 2f
            );
        }

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.8f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(t, true);
        topRow.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (isFullReboot) {
            mFullRebootTitleTv = t;
        }

        if (!TextUtils.isEmpty(badgeText)) {
            TextView badge = new TextView(this);
            badge.setText(badgeText);
            badge.setTextColor(Color.WHITE);
            badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
            badge.setTypeface(Typeface.DEFAULT_BOLD);
            badge.setPadding(dp(10), dp(3), dp(10), dp(3));
            applyCrispShadow(badge, true);
            LiquidGlassUi.bindGlass(
                    badge, mScene,
                    LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 1f, 1f, 1f, 0.14f), 2f
            );
            topRow.addView(badge);
        }
        box.addView(topRow);

        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextColor(0xF0F1F5F9);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.1f);
        s.setPadding(0, dp(4), 0, 0);
        applyCrispShadow(s, false);
        box.addView(s);

        attachPressFeedback(box);
        box.setOnClickListener(onClick);
        return box;
    }

    private void openQuickRebootModal() {
        if (mQuickRebootOverlay == null || mModalLocked) return;
        mFullRebootConfirmArmed = false;
        if (mFullRebootTitleTv != null) {
            mFullRebootTitleTv.setText("完整重启手机");
            mFullRebootTitleTv.setTextColor(Color.WHITE);
        }
        mSoftRebootConfirmArmed = false;
        if (mSoftRebootTitleTv != null) {
            mSoftRebootTitleTv.setText("软重启用户空间");
            mSoftRebootTitleTv.setTextColor(Color.WHITE);
        }
        if (mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(RenderEffect.createBlurEffect(dp(16), dp(16), Shader.TileMode.CLAMP));
            } catch (Throwable ignored) {
            }
        }
        mQuickRebootOverlay.setVisibility(View.VISIBLE);
        if (mScene != null) mScene.setModalActive(true);
        syncPredictiveBackCallback();
    }

    private void closeQuickRebootModal() {
        mFullRebootConfirmArmed = false;
        mSoftRebootConfirmArmed = false;
        if (mQuickRebootOverlay != null) {
            mQuickRebootOverlay.setVisibility(View.GONE);
        }
        if (mScene != null) {
            mScene.setModalActive(mModalLocked);
        }
        if (!mModalLocked && mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
        syncPredictiveBackCallback();
    }

    private View buildSegmentedBar() {
        final int trackPad = dp(4);
        final LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setElevation(LiquidGlassUi.dpF(this, 2f));

        mSegDropletView = new View(this);
        LiquidGlassUi.bindGlass(
                mSegDropletView, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 1f, 1f, 1f, 0.14f), 0f
        );

        FrameLayout track = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int totalW = MeasureSpec.getSize(widthMeasureSpec);
                int innerW = Math.max(0, totalW - trackPad * 2);
                btnRow.measure(
                        MeasureSpec.makeMeasureSpec(innerW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                );
                int innerH = btnRow.getMeasuredHeight();
                int pillW = innerW / 2;
                mSegDropletView.measure(
                        MeasureSpec.makeMeasureSpec(pillW, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(innerH, MeasureSpec.EXACTLY)
                );
                setMeasuredDimension(totalW, innerH + trackPad * 2);
            }

            @Override
            protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                int innerW = Math.max(0, (right - left) - trackPad * 2);
                int innerH = Math.max(0, (bottom - top) - trackPad * 2);
                int pillW = innerW / 2;
                mSegDropletView.layout(trackPad, trackPad, trackPad + pillW, trackPad + innerH);
                btnRow.layout(trackPad, trackPad, trackPad + innerW, trackPad + innerH);
                if (!mSegDropletAnimating) {
                    mSegDropletView.setTranslationX(mSelectedTabIndex == 1 ? pillW : 0f);
                }
            }
        };
        mSegTrackFrame = track;
        track.setClipChildren(false);
        LiquidGlassUi.bindGlass(track, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 999f), 8f);

        track.addView(mSegDropletView);

        String[] labels = {"使用说明", "风险声明"};
        mSegButtons = new TextView[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView btn = new TextView(this);
            btn.setText(labels[i]);
            btn.setGravity(Gravity.CENTER);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f);
            btn.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            btn.setPadding(0, dp(10), 0, dp(10));
            applyCrispShadow(btn, true);
            btn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectTab(idx, true);
                }
            });
            mSegButtons[i] = btn;
            btnRow.addView(btn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        track.addView(btnRow);
        return track;
    }

    private void syncClampedScrollToScene(final long wakeMs) {
        if (mScene != null) {
            mScene.notifyInteraction(wakeMs);
        }
        if (mMainScroll != null) {
            mMainScroll.post(new Runnable() {
                @Override
                public void run() {
                    if (mMainScroll != null && mScene != null) {
                        mScene.setScrollY(mMainScroll.getScrollY());
                        mScene.notifyInteraction(wakeMs);
                    }
                }
            });
        }
    }

    private void selectTab(int index, boolean animate) {
        boolean changed = (mSelectedTabIndex != index);
        mSelectedTabIndex = index;
        if (mSegButtons != null) {
            for (int i = 0; i < mSegButtons.length; i++) {
                boolean active = (i == index);
                mSegButtons[i].setTextColor(active ? Color.WHITE : 0xCCCBD5E1);
            }
        }
        if (mPaneGuide != null) mPaneGuide.setVisibility(index == 0 ? View.VISIBLE : View.GONE);
        if (mPaneDisclaimer != null) mPaneDisclaimer.setVisibility(index == 1 ? View.VISIBLE : View.GONE);
        if (changed) {
            syncClampedScrollToScene(700L);
        }

        if (mSegDropletView != null && mSegTrackFrame != null && mSegTrackFrame.getWidth() > dp(8)) {
            final int token = ++mSegAnimToken;
            final int pillW = (mSegTrackFrame.getWidth() - dp(8)) / 2;
            final float targetX = index == 1 ? pillW : 0f;
            mSegDropletView.animate().cancel();
            if (animate && changed) {
                mSegDropletAnimating = true;
                mSegDropletView.animate()
                        .translationX(targetX)
                        .scaleX(1.05f)
                        .scaleY(0.95f)
                        .setDuration(180L)
                        .setInterpolator(new DecelerateInterpolator())
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                if (token != mSegAnimToken) {
                                    return;
                                }
                                mSegDropletView.animate()
                                        .scaleX(1f)
                                        .scaleY(1f)
                                        .setDuration(200L)
                                        .setInterpolator(new OvershootInterpolator(1.2f))
                                        .withEndAction(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (token != mSegAnimToken) {
                                                    return;
                                                }
                                                mSegDropletAnimating = false;
                                                mSegDropletView.setTranslationX(targetX);
                                            }
                                        })
                                        .start();
                            }
                        })
                        .start();
            } else {
                mSegDropletAnimating = false;
                mSegDropletView.setScaleX(1f);
                mSegDropletView.setScaleY(1f);
                mSegDropletView.setTranslationX(targetX);
            }
        }
    }

    private View buildGuidePane() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        LiquidGlassUi.bindGlass(card, mScene, LiquidGlassUi.SpecularGlassDrawable.standardCard(this, 28f), 9f);
        addGroupHeader(card, "配置与使用说明", 0xF2F1F5F9);

        addGuideStep(card, "1", "勾选微信与系统框架",
                "在 LSPosed 中勾选「微信」（双开需一并勾选分身）与「系统框架」。首次勾选「系统框架」需重启生效，临时 Root 设备请用「快捷重启 → 软重启用户空间」。", true);
        addGuideStep(card, "2", "开启微信通知详情与星河岛接入",
                "在微信「我 → 设置 → 新消息通知」中开启「接收新消息通知」与「通知显示消息详情」（电脑登录微信时请关闭「手机静音」）；再打开星流 App →「星河岛」，为微信开启外部应用接入与「通知上岛」（双开需同步开启分身开关）。", true);
        addGuideStep(card, "3", "支持范围、离线回复与已读同步",
                "支持私聊、群聊与企业微信联系人直接回复，服务通知与订阅号折叠盒会自动跳过；有多个未读会话时也会展开显示最新消息。杀后台状态下首次离线回复约需 3～8 秒唤醒发包，手机或电脑端已读后残留通知会自动清除。", false);
        return card;
    }

    private View buildDisclaimerPane() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setClipChildren(false);
        card.setPadding(dp(18), dp(16), dp(18), dp(18));
        LiquidGlassUi.bindGlass(
                card, mScene,
                LiquidGlassUi.SpecularGlassDrawable.tintedCard(this, 28f, 0.92f, 0.16f, 0.32f, 0.08f), 9f
        );
        addGroupHeader(card, "风险与免责声明（点击可查看全文）", 0xFFFFCCD5);

        for (int i = 0; i < CLAUSE_TITLES.length; i++) {
            final int idx = i;
            addInteractiveClauseCard(card, i, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openDisclaimerBlockPopup(idx, false);
                }
            });
        }

        TextView reopenAllBtn = new TextView(this);
        reopenAllBtn.setText("重新阅读全部声明");
        reopenAllBtn.setGravity(Gravity.CENTER);
        reopenAllBtn.setTextColor(Color.WHITE);
        reopenAllBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.3f);
        reopenAllBtn.setTypeface(Typeface.DEFAULT_BOLD);
        reopenAllBtn.setPadding(dp(14), dp(11.5f), dp(14), dp(11.5f));
        applyCrispShadow(reopenAllBtn, true);
        LiquidGlassUi.bindGlass(
                reopenAllBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 16f, 0.92f, 0.14f, 0.32f, 0.18f), 3f
        );
        attachPressFeedback(reopenAllBtn);
        reopenAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openSequentialDisclaimerFlow();
            }
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        blp.topMargin = dp(4);
        card.addView(reopenAllBtn, blp);
        return card;
    }

    private FrameLayout buildDisclaimerOverlay(final LocalUiPrefs prefs) {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0xBD040507);
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setVisibility(View.GONE);

        mDisclaimerModalCard = new LinearLayout(this);
        mDisclaimerModalCard.setOrientation(LinearLayout.VERTICAL);
        mDisclaimerModalCard.setClipChildren(false);
        mDisclaimerModalCard.setPadding(dp(20), dp(20), dp(20), dp(20));
        LiquidGlassUi.bindGlass(
                mDisclaimerModalCard, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalSheet(this, 30f, 0.92f, 0.15f, 0.32f, 0.06f), 18f
        );

        LinearLayout stepRow = new LinearLayout(this);
        stepRow.setOrientation(LinearLayout.HORIZONTAL);
        mStepIndicatorPills = new TextView[CLAUSE_TITLES.length];
        mStepIndicatorGlass = new LiquidGlassUi.SpecularGlassDrawable[CLAUSE_TITLES.length];
        for (int i = 0; i < CLAUSE_TITLES.length; i++) {
            TextView pill = new TextView(this);
            pill.setText(CLAUSE_SHORT_TAGS[i]);
            pill.setGravity(Gravity.CENTER);
            pill.setSingleLine(true);
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            pill.setTypeface(Typeface.DEFAULT_BOLD);
            pill.setPadding(dp(6), dp(5), dp(6), dp(5));
            applyCrispShadow(pill, true);
            LiquidGlassUi.SpecularGlassDrawable g = LiquidGlassUi.SpecularGlassDrawable.modalInner(
                    this, 999f, 0f, 0f, 0f, 0f
            );
            LiquidGlassUi.bindGlass(pill, mScene, g, 2f);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < CLAUSE_TITLES.length - 1) {
                plp.setMarginEnd(dp(6));
            }
            mStepIndicatorPills[i] = pill;
            mStepIndicatorGlass[i] = g;
            stepRow.addView(pill, plp);
        }
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        srlp.bottomMargin = dp(14);
        mDisclaimerModalCard.addView(stepRow, srlp);

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout headTextCol = new LinearLayout(this);
        headTextCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        hlp.setMarginEnd(dp(10));

        mModalHeaderTitle = new TextView(this);
        mModalHeaderTitle.setText("风险声明 (1/3)");
        mModalHeaderTitle.setTextColor(0xFFFFE4E6);
        mModalHeaderTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        mModalHeaderTitle.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mModalHeaderTitle, true);
        headTextCol.addView(mModalHeaderTitle);

        mModalHeaderSub = new TextView(this);
        mModalHeaderSub.setText("首次使用请按顺序阅读并确认");
        mModalHeaderSub.setTextColor(0xF0F1F5F9);
        mModalHeaderSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.6f);
        mModalHeaderSub.setPadding(0, dp(2), 0, 0);
        applyCrispShadow(mModalHeaderSub, false);
        headTextCol.addView(mModalHeaderSub);
        headRow.addView(headTextCol, hlp);

        mTimerBadge = new TextView(this);
        mTimerBadge.setText("10s");
        mTimerBadge.setTextColor(Color.WHITE);
        mTimerBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.2f);
        mTimerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        mTimerBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
        applyCrispShadow(mTimerBadge, true);
        mTimerBadgeGlass = LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 0.92f, 0.16f, 0.32f, 0.22f);
        LiquidGlassUi.bindGlass(mTimerBadge, mScene, mTimerBadgeGlass, 2f);
        headRow.addView(mTimerBadge);
        mDisclaimerModalCard.addView(headRow);

        TextView redAlertStrip = new TextView(this);
        redAlertStrip.setText("提示：Hook 微信存在限制登录、冻结或封号风险，请勿用于主力大号。");
        redAlertStrip.setTextColor(Color.WHITE);
        redAlertStrip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.1f);
        redAlertStrip.setTypeface(Typeface.DEFAULT_BOLD);
        redAlertStrip.setLineSpacing(dp(2.2f), 1f);
        redAlertStrip.setPadding(dp(12), dp(8.5f), dp(12), dp(8.5f));
        applyCrispShadow(redAlertStrip, true);
        LiquidGlassUi.bindGlass(
                redAlertStrip, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 13f, 0.92f, 0.14f, 0.30f, 0.24f), 2f
        );
        LinearLayout.LayoutParams ralp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        ralp.topMargin = dp(11);
        mDisclaimerModalCard.addView(redAlertStrip, ralp);

        ScrollView clauseScroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int screenH = getResources().getDisplayMetrics().heightPixels;
                int maxH = Math.max(dp(180), (int) (screenH * 0.42f));
                int cappedSpec = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
                super.onMeasure(widthMeasureSpec, cappedSpec);
            }
        };
        mClauseScroll = clauseScroll;
        clauseScroll.setVerticalScrollBarEnabled(true);

        LinearLayout singleClauseBox = new LinearLayout(this);
        singleClauseBox.setOrientation(LinearLayout.VERTICAL);
        singleClauseBox.setPadding(dp(16), dp(15), dp(16), dp(16));
        LiquidGlassUi.bindGlass(
                singleClauseBox, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 18f, 0f, 0f, 0f, 0f), 2f
        );

        mModalClauseHeading = new TextView(this);
        mModalClauseHeading.setTextColor(0xFFFFCCD5);
        mModalClauseHeading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.2f);
        mModalClauseHeading.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mModalClauseHeading, true);
        singleClauseBox.addView(mModalClauseHeading);

        mModalClauseBody = new TextView(this);
        mModalClauseBody.setTextColor(Color.WHITE);
        mModalClauseBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.7f);
        mModalClauseBody.setLineSpacing(dp(4.6f), 1f);
        mModalClauseBody.setPadding(0, dp(9), 0, 0);
        applyCrispShadow(mModalClauseBody, false);
        singleClauseBox.addView(mModalClauseBody);

        clauseScroll.addView(singleClauseBox);

        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        slp.topMargin = dp(14);
        slp.bottomMargin = dp(16);
        mDisclaimerModalCard.addView(clauseScroll, slp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        mModalExitOrCancelBtn = new TextView(this);
        mModalExitOrCancelBtn.setText("不同意并退出");
        mModalExitOrCancelBtn.setGravity(Gravity.CENTER);
        mModalExitOrCancelBtn.setTextColor(Color.WHITE);
        mModalExitOrCancelBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f);
        mModalExitOrCancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(mModalExitOrCancelBtn, true);
        LiquidGlassUi.bindGlass(
                mModalExitOrCancelBtn, mScene,
                LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 15f, 1f, 1f, 1f, 0.05f), 2f
        );
        attachPressFeedback(mModalExitOrCancelBtn);
        mModalExitOrCancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelTimer();
                prefs.setDisclaimerAccepted(false);
                if (Build.VERSION.SDK_INT >= 21) {
                    finishAndRemoveTask();
                } else {
                    finish();
                }
            }
        });
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(0, dp(45), 1f);
        elp.setMarginEnd(dp(10));
        btnRow.addView(mModalExitOrCancelBtn, elp);

        mAgreeBtn = new TextView(this);
        mAgreeBtn.setGravity(Gravity.CENTER);
        mAgreeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.2f);
        mAgreeBtn.setTypeface(Typeface.DEFAULT_BOLD);
        mAgreeBtn.setEnabled(false);
        applyCrispShadow(mAgreeBtn, true);
        mAgreeBtnGlass = LiquidGlassUi.SpecularGlassDrawable.modalInner(this, 15f, 0f, 0f, 0f, 0f);
        LiquidGlassUi.bindGlass(mAgreeBtn, mScene, mAgreeBtnGlass, 3f);
        attachPressFeedback(mAgreeBtn);
        mAgreeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!mAgreeBtn.isEnabled()) return;
                cancelTimer();
                if (mSequentialFlow && mActiveClauseIndex < CLAUSE_TITLES.length - 1) {
                    openDisclaimerBlockPopup(mActiveClauseIndex + 1, true);
                } else {
                    if (mSequentialFlow && mUiPrefs != null) {
                        mUiPrefs.setDisclaimerAccepted(true);
                    }
                    closeMandatoryDisclaimerModal();
                }
            }
        });
        btnRow.addView(mAgreeBtn, new LinearLayout.LayoutParams(0, dp(45), 1.42f));
        mDisclaimerModalCard.addView(btnRow);

        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );
        mlp.leftMargin = dp(20);
        mlp.rightMargin = dp(20);
        overlay.addView(mDisclaimerModalCard, mlp);
        return overlay;
    }

    private void openSequentialDisclaimerFlow() {
        openDisclaimerBlockPopup(0, true);
    }

    private void openDisclaimerBlockPopup(final int blockIndex, final boolean sequentialMode) {
        if (blockIndex < 0 || blockIndex >= CLAUSE_TITLES.length) return;
        cancelTimer();
        if (mQuickRebootOverlay != null && mQuickRebootOverlay.getVisibility() == View.VISIBLE) {
            mQuickRebootOverlay.setVisibility(View.GONE);
        }

        final boolean isReviewAfterAccept = !sequentialMode && mUiPrefs != null && mUiPrefs.isDisclaimerAccepted();
        mModalLocked = !isReviewAfterAccept;
        mActiveClauseIndex = blockIndex;
        mSequentialFlow = sequentialMode;

        if (mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(RenderEffect.createBlurEffect(dp(18), dp(18), Shader.TileMode.CLAMP));
            } catch (Throwable ignored) {
            }
        }

        final int humanNum = blockIndex + 1;
        final int total = CLAUSE_TITLES.length;
        final int reqSec = CLAUSE_DURATIONS_SEC[blockIndex];
        final long durationMs = reqSec * 1000L;

        if (mStepIndicatorPills != null) {
            for (int i = 0; i < mStepIndicatorPills.length; i++) {
                TextView p = mStepIndicatorPills[i];
                LiquidGlassUi.SpecularGlassDrawable g = mStepIndicatorGlass != null ? mStepIndicatorGlass[i] : null;
                if (sequentialMode && i < blockIndex) {
                    p.setText("✓ " + CLAUSE_SHORT_TAGS[i].substring(2));
                    p.setTextColor(0xFF86EFAC);
                    if (g != null) g.setTint(0.08f, 0.78f, 0.52f, 0.18f);
                } else if (i == blockIndex) {
                    p.setText(CLAUSE_SHORT_TAGS[i]);
                    p.setTextColor(Color.WHITE);
                    if (g != null) g.setTint(0.92f, 0.16f, 0.32f, 0.26f);
                } else {
                    p.setText(CLAUSE_SHORT_TAGS[i]);
                    p.setTextColor(0xC8F1F5F9);
                    if (g != null) g.setTint(0f, 0f, 0f, 0f);
                }
            }
        }

        mModalHeaderTitle.setText("风险声明 (" + humanNum + "/" + total + ")");
        mModalHeaderSub.setText(sequentialMode
                ? ("首次使用请按顺序阅读（本项 " + reqSec + " 秒）")
                : (isReviewAfterAccept
                        ? ("第 " + humanNum + " 项声明（已确认）")
                        : ("请阅读本项声明（" + reqSec + " 秒）")));

        mModalClauseHeading.setText(humanNum + ". " + CLAUSE_TITLES[blockIndex]);
        mModalClauseBody.setText(CLAUSE_BODIES[blockIndex]);
        if (mClauseScroll != null) {
            mClauseScroll.scrollTo(0, 0);
        }

        if (mModalExitOrCancelBtn != null) {
            mModalExitOrCancelBtn.setText(isReviewAfterAccept ? "撤销同意并退出" : "不同意并退出");
        }
        mDisclaimerOverlay.setVisibility(View.VISIBLE);
        if (mScene != null) mScene.setModalActive(true);
        syncPredictiveBackCallback();

        if (mDisclaimerModalCard != null) {
            mDisclaimerModalCard.animate().cancel();
            mDisclaimerModalCard.setAlpha(0f);
            mDisclaimerModalCard.setScaleX(0.91f);
            mDisclaimerModalCard.setScaleY(0.91f);
            mDisclaimerModalCard.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(230L)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }

        if (isReviewAfterAccept) {
            mAgreeBtn.setEnabled(true);
            mAgreeBtn.setText("关闭");
            mAgreeBtn.setTextColor(Color.WHITE);
            if (mAgreeBtnGlass != null) {
                mAgreeBtnGlass.setTint(1f, 1f, 1f, 0.18f);
            }
            mTimerBadge.setText("已确认");
            mTimerBadge.setTextColor(0xFF86EFAC);
            if (mTimerBadgeGlass != null) {
                mTimerBadgeGlass.setTint(0.08f, 0.78f, 0.52f, 0.20f);
            }
            return;
        }

        mAgreeBtn.setEnabled(false);
        mAgreeBtn.setText("请阅读第 " + humanNum + "/" + total + " 项 (" + reqSec + "s)");
        mAgreeBtn.setTextColor(0xB8F1F5F9);
        if (mAgreeBtnGlass != null) {
            mAgreeBtnGlass.setTint(0f, 0f, 0f, 0f);
        }
        mTimerBadge.setText(reqSec + "s");
        mTimerBadge.setTextColor(Color.WHITE);
        if (mTimerBadgeGlass != null) {
            mTimerBadgeGlass.setTint(0.92f, 0.16f, 0.32f, 0.22f);
        }

        mCountdownTimer = new CountDownTimer(durationMs, 200L) {
            @Override
            public void onTick(long millisUntilFinished) {
                int sec = Math.max(1, (int) Math.ceil(millisUntilFinished / 1000.0));
                mAgreeBtn.setText("请阅读第 " + humanNum + "/" + total + " 项 (" + sec + "s)");
                mTimerBadge.setText(sec + "s");
            }

            @Override
            public void onFinish() {
                mAgreeBtn.setEnabled(true);
                if (sequentialMode && blockIndex >= 0 && blockIndex < CLAUSE_AGREE_LABELS.length) {
                    mAgreeBtn.setText(CLAUSE_AGREE_LABELS[blockIndex]);
                } else {
                    mAgreeBtn.setText("同意本项");
                }
                mAgreeBtn.setTextColor(Color.WHITE);
                if (mAgreeBtnGlass != null) {
                    mAgreeBtnGlass.setTint(1f, 1f, 1f, 0.18f);
                }
                mTimerBadge.setText("可继续");
                mTimerBadge.setTextColor(0xFF86EFAC);
                if (mTimerBadgeGlass != null) {
                    mTimerBadgeGlass.setTint(0.08f, 0.78f, 0.52f, 0.20f);
                }
            }
        }.start();
    }

    private void closeMandatoryDisclaimerModal() {
        mModalLocked = false;
        if (mBlurTargetStage != null && Build.VERSION.SDK_INT >= 31) {
            try {
                mBlurTargetStage.setRenderEffect(null);
            } catch (Throwable ignored) {
            }
        }
        if (mDisclaimerOverlay != null) {
            mDisclaimerOverlay.setVisibility(View.GONE);
        }
        if (mScene != null) {
            mScene.setModalActive(false);
        }
        syncPredictiveBackCallback();
    }

    private void cancelTimer() {
        if (mCountdownTimer != null) {
            mCountdownTimer.cancel();
            mCountdownTimer = null;
        }
    }

    private void addGroupHeader(LinearLayout parent, String title, int color) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextColor(color);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.4f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(7));
        applyCrispShadow(tv, true);
        parent.addView(tv);
    }

    private void addGuideStep(LinearLayout parent, String num, String title, String desc, boolean showDivider) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setClipChildren(false);
        row.setPadding(0, dp(11), 0, dp(11));

        TextView badge = new TextView(this);
        badge.setText(num);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.8f);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(badge, true);
        LiquidGlassUi.bindGlass(
                badge, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 10f), 3f
        );
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(27), dp(27));
        blp.topMargin = dp(2);
        blp.setMarginEnd(dp(12));
        row.addView(badge, blp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(t, true);
        col.addView(t);

        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextColor(0xFAF8FAFC);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        d.setLineSpacing(dp(3.4f), 1f);
        d.setPadding(0, dp(4), 0, 0);
        applyCrispShadow(d, false);
        col.addView(d);

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);

        if (showDivider) {
            View div = new View(this);
            div.setBackgroundColor(0x22FFFFFF);
            parent.addView(div, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.8f))));
        }
    }

    private void addInteractiveClauseCard(LinearLayout parent, int index, View.OnClickListener onClick) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(13), dp(14), dp(13));
        LiquidGlassUi.bindGlass(
                box, mScene,
                LiquidGlassUi.SpecularGlassDrawable.innerCapsule(this, 18f, 0.92f, 0.16f, 0.32f, 0.08f), 3f
        );
        attachPressFeedback(box);
        box.setOnClickListener(onClick);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText((index + 1) + ". " + CLAUSE_TITLES[index]);
        title.setTextColor(0xFFFFCCD5);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.8f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        applyCrispShadow(title, true);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tag = new TextView(this);
        tag.setText("查看");
        tag.setTextColor(Color.WHITE);
        tag.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
        tag.setTypeface(Typeface.DEFAULT_BOLD);
        tag.setPadding(dp(9), dp(2.5f), dp(9), dp(2.5f));
        applyCrispShadow(tag, true);
        LiquidGlassUi.bindGlass(
                tag, mScene,
                LiquidGlassUi.SpecularGlassDrawable.clearDroplet(this, 999f, 0.92f, 0.14f, 0.30f, 0.24f), 2f
        );
        head.addView(tag);
        box.addView(head);

        TextView body = new TextView(this);
        body.setText(CLAUSE_BODIES[index]);
        body.setTextColor(0xFCF8FAFC);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        body.setLineSpacing(dp(3.5f), 1f);
        body.setPadding(0, dp(7), 0, 0);
        applyCrispShadow(body, false);
        box.addView(body);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = dp(10);
        parent.addView(box, lp);
    }

    private static void attachPressFeedback(final View view) {
        if (view == null) return;
        view.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                int act = event.getActionMasked();
                if (act == MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.98f).scaleY(0.98f).setDuration(110L).start();
                } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(200L)
                            .setInterpolator(new OvershootInterpolator(1.3f)).start();
                }
                return false;
            }
        });
    }

    private LinearLayout.LayoutParams cardLayoutParams(int bottomMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = bottomMarginPx;
        return lp;
    }

    private static final class LocalUiPrefs {
        private final SharedPreferences mSp;

        LocalUiPrefs(Context ctx) {
            SharedPreferences sp = null;
            try {
                sp = ctx.getSharedPreferences(ReplyProtocol.LOCAL_UI_PREF, Context.MODE_PRIVATE);
            } catch (Throwable ignored) {
            }
            mSp = sp;
        }

        boolean isDisclaimerAccepted() {
            try {
                return mSp != null && mSp.getBoolean(ReplyProtocol.KEY_DISCLAIMER_ACCEPTED, false);
            } catch (Throwable ignored) {
                return false;
            }
        }

        void setDisclaimerAccepted(boolean val) {
            try {
                if (mSp != null) {
                    mSp.edit().putBoolean(ReplyProtocol.KEY_DISCLAIMER_ACCEPTED, val).apply();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private int getSystemDimenPx(String name) {
        try {
            int resId = getResources().getIdentifier(name, "dimen", "android");
            return resId > 0 ? getResources().getDimensionPixelSize(resId) : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private int dp(float v) {
        return LiquidGlassUi.dp(this, v);
    }

    @SuppressWarnings("deprecation")
    private void setupEdgeToEdgeBars() {
        try {
            Window w = getWindow();
            if (w == null) return;
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
            } else {
                w.getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                );
            }
            enforceDarkBarAppearance();
        } catch (Throwable ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void enforceDarkBarAppearance() {
        try {
            Window w = getWindow();
            if (w == null) return;
            View decor = w.getDecorView();
            if (Build.VERSION.SDK_INT >= 30) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                WindowInsetsController winCtrl = w.getInsetsController();
                if (winCtrl != null) {
                    winCtrl.setSystemBarsAppearance(0, mask);
                }
                if (decor != null) {
                    WindowInsetsController decorCtrl = decor.getWindowInsetsController();
                    if (decorCtrl != null) {
                        decorCtrl.setSystemBarsAppearance(0, mask);
                    }
                }
            }
            if (decor != null) {
                int vis = decor.getSystemUiVisibility();
                vis &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= 26) {
                    vis &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
                decor.setSystemUiVisibility(vis);
            }
        } catch (Throwable ignored) {
        }
    }
}
