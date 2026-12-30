package com.exteraplugins.participants_channels;

import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

import org.json.JSONArray;
import org.json.JSONObject;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.ManageChatUserCell;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.AudioPlayerAlert;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.ScrollSlidingTextTabStrip;
import org.telegram.ui.Components.SharedMediaLayout;
import org.telegram.ui.Components.StickerEmptyView;
import org.telegram.ui.ProfileActivity;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class Main {

    private static final String TAG = "ParticipantsChannels";
    public static final int TAB_ID = 1077;
    private static final String PREFS_NAME = "participants_channels_prefs";
    private static final int MAX_HISTORY_LIMIT = 2000;

    private static final List<XC_MethodHook.Unhook> unhooks = new ArrayList<>();
    private static volatile boolean loaded = false;

    // Config settings
    private static volatile boolean loadFromHistory = true;
    private static volatile boolean onlyIfHidden = false;
    private static volatile int historyLimit = 300;
    private static volatile String lang = "ru";

    // Discovered channels per (account, chat)
    private static final Map<String, List<ChannelEntry>> chatChannels = new ConcurrentHashMap<>();
    // Global (account, user) -> personal channel mapping cache
    private static final Map<String, Long> userChannelCache = new ConcurrentHashMap<>();
    // In-memory negative cache with TTL (account:uid -> expireTimeMs)
    private static final Map<String, Long> noChannelUntil = new ConcurrentHashMap<>();
    // Chats currently undergoing active scan (account:dialogId)
    private static final Set<String> scanningChats = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    // Scan timestamps to avoid scanning too frequently (account:dialogId)
    private static final Map<String, Long> lastScanTime = new ConcurrentHashMap<>();
    // Channels already retried via TL_users_getFullUser (prevents infinite RPC recursion)
    private static final Set<String> retriedFullUserChannels = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    // Debounced cache save runnables (account:dialogId)
    private static final Map<String, Runnable> pendingCacheSaves = new ConcurrentHashMap<>();
    // Chats whose disk cache has already been scheduled/loaded (account:dialogId)
    private static final Set<String> loadedChatCaches = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());

    private static String chatKey(int account, long dialogId) {
        return account + ":" + dialogId;
    }

    private static String userKey(int account, long uid) {
        return account + ":" + uid;
    }

    // Weak map of attached custom views for each SharedMediaLayout
    private static final WeakHashMap<SharedMediaLayout, ChannelsLayout> layouts = new WeakHashMap<>();
    private static final WeakHashMap<SharedMediaLayout, ProfileActivity> smlToProfile = new WeakHashMap<>();
    private static final ExecutorService scanExecutor = Executors.newSingleThreadExecutor();

    // Reflection caches
    private static Field smlDialogIdField;
    private static Field smlProfileActivityField;
    private static Field paMediaCounterField;
    private static boolean paMediaCounterFieldChecked = false;
    private static Method paSetMediaCounterTextMethod;
    private static boolean paSetMediaCounterTextChecked = false;
    private static Field tabStripDelegateField;
    private static Field smlMediaPagesField;
    private static Field mediaPageSelectedTypeField;

    private static final Set<Class<?>> hookedDelegateClasses = Collections.newSetFromMap(new ConcurrentHashMap<Class<?>, Boolean>());

    public static class ChannelEntry {
        public long channelId;
        public TLRPC.Chat chat;
        public final List<Long> ownerUids = new CopyOnWriteArrayList<>();
        public int subscribersCount;
    }

    // ============================================================
    // Lifecycle
    // ============================================================

    public static void load() {
        if (loaded) return;
        loaded = true;
        loadGlobalCache();
        try {
            unhooks.addAll(XposedBridge.hookAllMethods(SharedMediaLayout.class, "updateTabs", updateTabsHook));
            unhooks.addAll(XposedBridge.hookAllMethods(SharedMediaLayout.class, "switchToCurrentSelectedMode", switchToCurrentSelectedModeHook));
            unhooks.addAll(XposedBridge.hookAllMethods(SharedMediaLayout.class, "getCurrentListView", getCurrentListViewHook));
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook SharedMediaLayout methods", t);
        }
        try {
            unhooks.addAll(XposedBridge.hookAllMethods(ScrollSlidingTextTabStrip.class, "getNextPageId", getNextPageIdHook));
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook ScrollSlidingTextTabStrip methods", t);
        }
        try {
            unhooks.addAll(XposedBridge.hookAllMethods(ProfileActivity.class, "updateSelectedMediaTabText", updateCounterHook));
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook ProfileActivity methods", t);
        }
        Log.d(TAG, "Loaded successfully");
    }

    public static void unload() {
        loaded = false;
        for (XC_MethodHook.Unhook unhook : unhooks) {
            try {
                unhook.unhook();
            } catch (Throwable ignored) {}
        }
        unhooks.clear();
        hookedDelegateClasses.clear();
        for (Runnable r : pendingCacheSaves.values()) {
            try {
                AndroidUtilities.cancelRunOnUIThread(r);
            } catch (Throwable ignored) {}
        }
        pendingCacheSaves.clear();
        retriedFullUserChannels.clear();
        loadedChatCaches.clear();
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                for (Map.Entry<SharedMediaLayout, ChannelsLayout> entry : layouts.entrySet()) {
                    SharedMediaLayout sml = entry.getKey();
                    ChannelsLayout layout = entry.getValue();
                    if (layout != null && layout.getParent() instanceof ViewGroup) {
                        ((ViewGroup) layout.getParent()).removeView(layout);
                    }
                    if (sml != null) {
                        sml.disableScroll(false);
                        if (sml.scrollSlidingTextTabStrip != null) {
                            unwrapDelegate(sml.scrollSlidingTextTabStrip);
                        }
                        showMediaPages(sml);
                        try {
                            sml.updateTabs(false);
                        } catch (Throwable ignored) {}
                    }
                }
                layouts.clear();
                smlToProfile.clear();
            }
        });
        saveGlobalCache();
        Log.d(TAG, "Unloaded successfully");
    }

    public static void applySettings(String jsonStr) {
        if (TextUtils.isEmpty(jsonStr)) return;
        try {
            JSONObject obj = new JSONObject(jsonStr);
            if (obj.has("lang")) lang = obj.getString("lang");
            if (obj.has("load_from_history")) loadFromHistory = obj.getBoolean("load_from_history");
            if (obj.has("only_if_hidden")) onlyIfHidden = obj.getBoolean("only_if_hidden");
            if (obj.has("history_limit")) historyLimit = obj.getInt("history_limit");
            notifyAllTabsUpdated();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to apply settings", t);
        }
    }

    // ============================================================
    // Xposed Hooks & Tab Delegate Interception
    // ============================================================

    private static final XC_MethodHook updateTabsHook = new XC_MethodHook() {
        @Override
        public void afterHookedMethod(MethodHookParam param) {
            try {
                SharedMediaLayout sml = (SharedMediaLayout) param.thisObject;
                long dialogId = getDialogId(sml);
                if (dialogId >= 0) return; // Ignore private chats

                int account = getAccount(sml);
                MessagesController mc = MessagesController.getInstance(account);
                TLRPC.Chat chat = mc.getChat(-dialogId);
                if (chat == null) return;

                boolean isChannel = ChatObject.isChannel(chat) && !chat.megagroup;
                boolean hasAdminInChannel = chat.creator || ChatObject.hasAdminRights(chat) || chat.admin_rights != null;

                if (isChannel && !hasAdminInChannel) {
                    return;
                }

                ScrollSlidingTextTabStrip tabStrip = sml.scrollSlidingTextTabStrip;
                if (tabStrip != null) {
                    wrapDelegateIfNeeded(tabStrip, sml);
                    if (!tabStrip.hasTab(TAB_ID)) {
                        tabStrip.addTextTab(TAB_ID, getTabTitle(dialogId));
                        tabStrip.finishAddingTabs();
                    }
                    if (isOurTabActive(sml)) {
                        tabStrip.selectTabWithId(TAB_ID, 1.0f);
                        BaseFragment pa = getProfileActivity(sml);
                        if (pa instanceof ProfileActivity && isOurTabActive(sml)) {
                            updateProfileCounter((ProfileActivity) pa, sml, dialogId);
                        }
                    }
                }

                ensureScanStarted(dialogId, account);
            } catch (Throwable t) {
                Log.e(TAG, "Error in updateTabs hook", t);
            }
        }
    };

    private static boolean isOurTabActive(SharedMediaLayout sml) {
        if (sml == null) return false;
        ChannelsLayout layout = layouts.get(sml);
        if (layout != null && layout.getVisibility() == View.VISIBLE) {
            return true;
        }
        return sml.scrollSlidingTextTabStrip != null && sml.scrollSlidingTextTabStrip.getCurrentTabId() == TAB_ID;
    }

    private static final XC_MethodHook switchToCurrentSelectedModeHook = new XC_MethodHook() {
        @Override
        public void beforeHookedMethod(MethodHookParam param) {
            try {
                SharedMediaLayout sml = (SharedMediaLayout) param.thisObject;
                View[] pages = getMediaPages(sml);
                if (pages == null || pages.length == 0) {
                    return;
                }
                if (mediaPageSelectedTypeField == null) {
                    mediaPageSelectedTypeField = SharedMediaLayout.MediaPage.class.getDeclaredField("selectedType");
                    mediaPageSelectedTypeField.setAccessible(true);
                }
                boolean animated = param.args != null && param.args.length > 0 && Boolean.TRUE.equals(param.args[0]);
                int a = animated ? 1 : 0;
                if (a < pages.length && pages[a] != null) {
                    int st = mediaPageSelectedTypeField.getInt(pages[a]);
                    if (st == TAB_ID || st < 0) {
                        param.setResult(null);
                        return;
                    }
                }
                for (int i = 0; i < pages.length; i++) {
                    if (pages[i] != null && mediaPageSelectedTypeField.getInt(pages[i]) == TAB_ID) {
                        if (i == a || isOurTabActive(sml)) {
                            param.setResult(null);
                            return;
                        }
                        int safeType = (a < pages.length && pages[a] != null)
                                ? mediaPageSelectedTypeField.getInt(pages[a]) : 0;
                        if (safeType == TAB_ID || safeType < 0) safeType = 0;
                        mediaPageSelectedTypeField.setInt(pages[i], safeType);
                    }
                }
            } catch (Throwable ignored) {}
        }
    };

    private static final XC_MethodHook getCurrentListViewHook = new XC_MethodHook() {
        @Override
        public void beforeHookedMethod(MethodHookParam param) {
            try {
                SharedMediaLayout sml = (SharedMediaLayout) param.thisObject;
                if (isOurTabActive(sml)) {
                    ChannelsLayout layout = layouts.get(sml);
                    if (layout != null) {
                        param.setResult(layout.listView);
                    }
                }
            } catch (Throwable ignored) {}
        }
    };

    private static final XC_MethodHook getNextPageIdHook = new XC_MethodHook() {
        @Override
        public void afterHookedMethod(MethodHookParam param) {
            try {
                ScrollSlidingTextTabStrip strip = (ScrollSlidingTextTabStrip) param.thisObject;
                if (strip.getCurrentTabId() == TAB_ID) {
                    param.setResult(-1);
                } else {
                    Object res = param.getResult();
                    if (res instanceof Integer && ((Integer) res) == TAB_ID) {
                        param.setResult(-1);
                    }
                }
            } catch (Throwable ignored) {}
        }
    };

    private static final XC_MethodHook updateCounterHook = new XC_MethodHook() {
        @Override
        public void beforeHookedMethod(MethodHookParam param) {
            try {
                ProfileActivity pa = (ProfileActivity) param.thisObject;
                SharedMediaLayout sml = pa.sharedMediaLayout;
                if (sml != null) {
                    smlToProfile.put(sml, pa);
                }
                if (isOurTabActive(sml)) {
                    long dialogId = getDialogId(sml);
                    updateProfileCounter(pa, sml, dialogId);
                    param.setResult(null);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Error in updateCounterHook before", t);
            }
        }

        @Override
        public void afterHookedMethod(MethodHookParam param) {
            try {
                ProfileActivity pa = (ProfileActivity) param.thisObject;
                SharedMediaLayout sml = pa.sharedMediaLayout;
                if (sml != null) {
                    smlToProfile.put(sml, pa);
                }
                if (isOurTabActive(sml)) {
                    long dialogId = getDialogId(sml);
                    updateProfileCounter(pa, sml, dialogId);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Error in updateCounterHook after", t);
            }
        }
    };

    public static class DelegateWrapper implements ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate {
        private final ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate original;
        private final WeakReference<SharedMediaLayout> smlRef;

        public DelegateWrapper(ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate original, SharedMediaLayout sml) {
            this.original = original;
            this.smlRef = new WeakReference<>(sml);
        }

        public ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate getOriginal() {
            return original;
        }

        @Override
        public void onPageSelected(int id, boolean forward) {
            SharedMediaLayout sml = smlRef.get();
            if (sml == null) {
                if (original != null) original.onPageSelected(id, forward);
                return;
            }

            if (id == TAB_ID) {
                if (sml.scrollSlidingTextTabStrip != null) {
                    sml.scrollSlidingTextTabStrip.selectTabWithId(TAB_ID, 1.0f);
                }
                onOurTabSelected(sml);
            } else {
                onOtherTabSelected(sml, id);
                if (original != null) {
                    original.onPageSelected(id, forward);
                }
            }
        }

        @Override
        public void onPageScrolled(float progress) {
            if (original != null) {
                original.onPageScrolled(progress);
            }
        }

        @Override
        public void onSamePageSelected() {
            SharedMediaLayout sml = smlRef.get();
            if (sml != null && sml.scrollSlidingTextTabStrip != null && sml.scrollSlidingTextTabStrip.getCurrentTabId() == TAB_ID) {
                ChannelsLayout layout = layouts.get(sml);
                if (layout != null && layout.listView != null) {
                    layout.listView.smoothScrollToPosition(0);
                }
                BaseFragment pa = getProfileActivity(sml);
                if (pa instanceof ProfileActivity) {
                    ((ProfileActivity) pa).scrollToSharedMedia(true);
                }
                return;
            }
            if (original != null) {
                original.onSamePageSelected();
            }
        }

        @Override
        public boolean canReorder(int id) {
            if (id == TAB_ID) return false;
            return original != null && original.canReorder(id);
        }

        @Override
        public boolean showOptions(int id, View view) {
            if (id == TAB_ID) return false;
            return original != null && original.showOptions(id, view);
        }
    }

    private static void wrapDelegateIfNeeded(ScrollSlidingTextTabStrip tabStrip, SharedMediaLayout sml) {
        try {
            if (tabStripDelegateField == null) {
                tabStripDelegateField = ScrollSlidingTextTabStrip.class.getDeclaredField("delegate");
                tabStripDelegateField.setAccessible(true);
            }
            ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate current =
                (ScrollSlidingTextTabStrip.ScrollSlidingTabStripDelegate) tabStripDelegateField.get(tabStrip);
            if (current != null && !(current instanceof DelegateWrapper)) {
                DelegateWrapper wrapper = new DelegateWrapper(current, sml);
                tabStrip.setDelegate(wrapper);
                hookDelegateClass(current.getClass());
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to wrap tabStrip delegate", t);
        }
    }

    private static void unwrapDelegate(ScrollSlidingTextTabStrip tabStrip) {
        try {
            if (tabStripDelegateField == null) {
                tabStripDelegateField = ScrollSlidingTextTabStrip.class.getDeclaredField("delegate");
                tabStripDelegateField.setAccessible(true);
            }
            Object current = tabStripDelegateField.get(tabStrip);
            if (current instanceof DelegateWrapper) {
                tabStrip.setDelegate(((DelegateWrapper) current).getOriginal());
            }
        } catch (Throwable ignored) {}
    }

    private static void hookDelegateClass(Class<?> cls) {
        if (!hookedDelegateClasses.add(cls)) return;
        try {
            unhooks.addAll(XposedBridge.hookAllMethods(cls, "onPageSelected", new XC_MethodHook() {
                @Override
                public void beforeHookedMethod(MethodHookParam param) {
                    if (param.args != null && param.args.length > 0 && param.args[0] instanceof Integer) {
                        if (((Integer) param.args[0]) == TAB_ID) {
                            param.setResult(null);
                        }
                    }
                }
            }));
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook delegate class onPageSelected", t);
        }
    }

    private static void onOurTabSelected(final SharedMediaLayout sml) {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                try {
                    sml.disableScroll(true);

                    long dialogId = getDialogId(sml);
                    int account = getAccount(sml);
                    BaseFragment pa = getProfileActivity(sml);

                    ChannelsLayout layout = layouts.get(sml);
                    if (layout == null) {
                        layout = new ChannelsLayout(sml.getContext(), dialogId, account, pa);
                        layouts.put(sml, layout);
                        sml.addView(layout, LayoutHelper.createFrameMatchParent());
                    }

                    hideMediaPages(sml);

                    layout.setVisibility(View.VISIBLE);
                    layout.bringToFront();
                    if (sml.scrollSlidingTextTabStrip != null) {
                        sml.scrollSlidingTextTabStrip.selectTabWithId(TAB_ID, 1.0f);
                        sml.scrollSlidingTextTabStrip.bringToFront();
                    }
                    layout.updateData();

                    if (pa instanceof ProfileActivity) {
                        final ProfileActivity profile = (ProfileActivity) pa;
                        profile.scrollToSharedMedia(true);
                        updateProfileCounter(profile, sml, dialogId);
                        AndroidUtilities.runOnUIThread(new Runnable() {
                            @Override
                            public void run() {
                                if (isOurTabActive(sml)) {
                                    if (sml.scrollSlidingTextTabStrip != null) {
                                        sml.scrollSlidingTextTabStrip.selectTabWithId(TAB_ID, 1.0f);
                                    }
                                    updateProfileCounter(profile, sml, dialogId);
                                }
                            }
                        }, 150);
                    }

                    ensureScanStarted(dialogId, account);
                } catch (Throwable t) {
                    Log.e(TAG, "Error in onOurTabSelected", t);
                }
            }
        });
    }

    private static void onOtherTabSelected(final SharedMediaLayout sml, final int newTabId) {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                try {
                    sml.disableScroll(false);

                    ChannelsLayout layout = layouts.get(sml);
                    if (layout != null) {
                        layout.setVisibility(View.GONE);
                    }
                    showMediaPages(sml);

                    BaseFragment pa = getProfileActivity(sml);
                    if (pa instanceof ProfileActivity) {
                        ((ProfileActivity) pa).updateSelectedMediaTabText();
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "Error in onOtherTabSelected", t);
                }
            }
        });
    }

    private static View[] getMediaPages(SharedMediaLayout sml) {
        try {
            if (smlMediaPagesField == null) {
                smlMediaPagesField = SharedMediaLayout.class.getDeclaredField("mediaPages");
                smlMediaPagesField.setAccessible(true);
            }
            return (View[]) smlMediaPagesField.get(sml);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void hideMediaPages(SharedMediaLayout sml) {
        View[] pages = getMediaPages(sml);
        if (pages != null) {
            for (View p : pages) {
                if (p != null) {
                    p.setVisibility(View.INVISIBLE);
                }
            }
        }
    }

    private static void showMediaPages(SharedMediaLayout sml) {
        View[] pages = getMediaPages(sml);
        if (pages != null && pages.length > 0 && pages[0] != null) {
            pages[0].setVisibility(View.VISIBLE);
        }
    }

    // ============================================================
    // Material Design 3 (M3 / Material You) Semantic Color Tokens
    // Supports Android 12+ Dynamic Color with tonal M3 fallback
    // ============================================================

    public static class M3Palette {
        public final boolean dark;
        public final int surface;
        public final int surfaceContainerLow;
        public final int surfaceContainer;
        public final int surfaceContainerHigh;
        public final int surfaceContainerHighest;

        public final int primary;
        public final int onPrimary;
        public final int primaryContainer;
        public final int onPrimaryContainer;

        public final int secondaryContainer;
        public final int onSecondaryContainer;

        public final int onSurface;
        public final int onSurfaceVariant;
        public final int outline;
        public final int outlineVariant;

        private static int getSysColor(Context ctx, String name, int fallback) {
            if (ctx != null && Build.VERSION.SDK_INT >= 31) {
                try {
                    int id = ctx.getResources().getIdentifier(name, "color", "android");
                    if (id != 0) {
                        return ctx.getColor(id);
                    }
                } catch (Throwable ignored) {}
            }
            return fallback;
        }

        private static int blend(int color1, int color2, float ratio) {
            float inv = 1.0f - ratio;
            int r = (int) (Color.red(color1) * inv + Color.red(color2) * ratio);
            int g = (int) (Color.green(color1) * inv + Color.green(color2) * ratio);
            int b = (int) (Color.blue(color1) * inv + Color.blue(color2) * ratio);
            return Color.rgb(Math.min(255, Math.max(0, r)), Math.min(255, Math.max(0, g)), Math.min(255, Math.max(0, b)));
        }

        public static M3Palette resolve(Context ctx) {
            boolean isDark = Theme.isCurrentThemeDark();
            return new M3Palette(ctx, isDark);
        }

        private M3Palette(Context ctx, boolean isDark) {
            this.dark = isDark;
            if (isDark) {
                int n900 = getSysColor(ctx, "system_neutral1_900", 0xFF191C20);
                int n800 = getSysColor(ctx, "system_neutral1_800", 0xFF2E3135);
                int n1000 = getSysColor(ctx, "system_neutral1_1000", 0xFF0C0E12);
                int n100 = getSysColor(ctx, "system_neutral1_100", 0xFFE2E2E9);
                int nv200 = getSysColor(ctx, "system_neutral2_200", 0xFFC4C6D0);
                int nv400 = getSysColor(ctx, "system_neutral2_400", 0xFF8E9099);
                int nv700 = getSysColor(ctx, "system_neutral2_700", 0xFF44474F);

                this.surface = blend(n900, n1000, 0.55f);
                this.surfaceContainerLow = blend(n900, n1000, 0.25f);
                this.surfaceContainer = n900;
                this.surfaceContainerHigh = blend(n900, n800, 0.45f);
                this.surfaceContainerHighest = blend(n900, n800, 0.85f);

                this.primary = getSysColor(ctx, "system_accent1_200", 0xFFB0C6FF);
                this.onPrimary = getSysColor(ctx, "system_accent1_800", 0xFF002D6E);
                this.primaryContainer = getSysColor(ctx, "system_accent1_700", 0xFF28437F);
                this.onPrimaryContainer = getSysColor(ctx, "system_accent1_100", 0xFFD9E2FF);

                this.secondaryContainer = getSysColor(ctx, "system_accent2_700", 0xFF3E4759);
                this.onSecondaryContainer = getSysColor(ctx, "system_accent2_100", 0xFFDAE2F9);

                this.onSurface = n100;
                this.onSurfaceVariant = nv200;
                this.outline = nv400;
                this.outlineVariant = nv700;
            } else {
                int n10 = getSysColor(ctx, "system_neutral1_10", 0xFFFBFBFF);
                int n50 = getSysColor(ctx, "system_neutral1_50", 0xFFF0F1F8);
                int n100 = getSysColor(ctx, "system_neutral1_100", 0xFFE3E5EE);
                int n900 = getSysColor(ctx, "system_neutral1_900", 0xFF1A1B20);
                int nv700 = getSysColor(ctx, "system_neutral2_700", 0xFF45464F);
                int nv500 = getSysColor(ctx, "system_neutral2_500", 0xFF757780);
                int nv200 = getSysColor(ctx, "system_neutral2_200", 0xFFC5C6D0);

                this.surface = blend(n10, n50, 0.25f);
                this.surfaceContainerLow = blend(n10, n50, 0.55f);
                this.surfaceContainer = n50;
                this.surfaceContainerHigh = blend(n50, n100, 0.50f);
                this.surfaceContainerHighest = n100;

                this.primary = getSysColor(ctx, "system_accent1_600", 0xFF3E5AA9);
                this.onPrimary = 0xFFFFFFFF;
                this.primaryContainer = getSysColor(ctx, "system_accent1_100", 0xFFD9E2FF);
                this.onPrimaryContainer = getSysColor(ctx, "system_accent1_900", 0xFF001945);

                this.secondaryContainer = getSysColor(ctx, "system_accent2_100", 0xFFDAE2F9);
                this.onSecondaryContainer = getSysColor(ctx, "system_accent2_900", 0xFF131C2B);

                this.onSurface = n900;
                this.onSurfaceVariant = nv700;
                this.outline = nv500;
                this.outlineVariant = nv200;
            }
        }
    }

    public static Drawable createM3Ripple(int bgColor, int rippleColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = AndroidUtilities.dp(topRadiusDp);
        float bR = AndroidUtilities.dp(bottomRadiusDp);
        float[] radii = new float[] { tR, tR, tR, tR, bR, bR, bR, bR };

        GradientDrawable content = new GradientDrawable();
        content.setColor(bgColor);
        content.setCornerRadii(radii);
        if (strokeColor != 0) {
            content.setStroke(AndroidUtilities.dp(1), strokeColor);
        }

        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadii(radii);

        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
    }

    public static GradientDrawable createM3Shape(int bgColor, float topRadiusDp, float bottomRadiusDp, int strokeColor) {
        float tR = AndroidUtilities.dp(topRadiusDp);
        float bR = AndroidUtilities.dp(bottomRadiusDp);
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(bgColor);
        gd.setCornerRadii(new float[] { tR, tR, tR, tR, bR, bR, bR, bR });
        if (strokeColor != 0) {
            gd.setStroke(AndroidUtilities.dp(1), strokeColor);
        }
        return gd;
    }

    // ============================================================
    // UI: ChannelsLayout (Material Design 3)
    // ============================================================

    public static class ChannelsLayout extends FrameLayout {
        public final long dialogId;
        public final int account;
        public final BaseFragment parentFragment;
        public final RecyclerListView listView;
        public final FrameLayout emptyContainer;
        public final ChannelsAdapter adapter;

        private final LinearLayout emptyCard;
        private final FrameLayout emptyIconHolder;
        private final ProgressBar emptyProgress;
        private final TextView emptyGlyph;
        private final TextView emptyTitle;
        private final TextView emptySubtitle;
        private final TextView emptyActionBtn;

        public ChannelsLayout(Context context, long dialogId, int account, BaseFragment parentFragment) {
            super(context);
            this.dialogId = dialogId;
            this.account = account;
            this.parentFragment = parentFragment;

            M3Palette pal = M3Palette.resolve(context);
            setBackgroundColor(pal.surface);

            int bottomInset = AndroidUtilities.navigationBarHeight + AndroidUtilities.dp(48);

            listView = new RecyclerListView(context);
            listView.setLayoutManager(new LinearLayoutManager(context));
            listView.setPadding(0, AndroidUtilities.dp(58), 0, bottomInset);
            listView.setClipToPadding(false);
            listView.setNestedScrollingEnabled(true);

            // M3 Empty / Scanning state container
            emptyContainer = new FrameLayout(context);
            emptyContainer.setPadding(AndroidUtilities.dp(16), AndroidUtilities.dp(66), AndroidUtilities.dp(16), bottomInset);

            emptyCard = new LinearLayout(context);
            emptyCard.setOrientation(LinearLayout.VERTICAL);
            emptyCard.setGravity(Gravity.CENTER_HORIZONTAL);
            emptyCard.setElevation(0f);
            emptyCard.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(28), AndroidUtilities.dp(24), AndroidUtilities.dp(24));

            emptyIconHolder = new FrameLayout(context);
            emptyProgress = new ProgressBar(context);
            emptyProgress.setIndeterminate(true);
            emptyIconHolder.addView(emptyProgress, LayoutHelper.createFrame(28, 28, Gravity.CENTER));

            emptyGlyph = new TextView(context);
            emptyGlyph.setText("#");
            emptyGlyph.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22);
            emptyGlyph.setTypeface(Typeface.DEFAULT_BOLD);
            emptyGlyph.setGravity(Gravity.CENTER);
            emptyIconHolder.addView(emptyGlyph, LayoutHelper.createFrame(-1, -1, Gravity.CENTER));
            emptyCard.addView(emptyIconHolder, LayoutHelper.createLinear(56, 56, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 16));

            emptyTitle = new TextView(context);
            emptyTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
            emptyTitle.setTypeface(Typeface.DEFAULT_BOLD);
            emptyTitle.setGravity(Gravity.CENTER);
            emptyCard.addView(emptyTitle, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 8));

            emptySubtitle = new TextView(context);
            emptySubtitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            emptySubtitle.setGravity(Gravity.CENTER);
            emptySubtitle.setLineSpacing(AndroidUtilities.dp(2), 1.0f);
            emptyCard.addView(emptySubtitle, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 18));

            emptyActionBtn = new TextView(context);
            emptyActionBtn.setAllCaps(false);
            emptyActionBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            emptyActionBtn.setTypeface(Typeface.DEFAULT_BOLD);
            emptyActionBtn.setGravity(Gravity.CENTER);
            emptyActionBtn.setPadding(AndroidUtilities.dp(22), AndroidUtilities.dp(11), AndroidUtilities.dp(22), AndroidUtilities.dp(11));
            emptyActionBtn.setClickable(true);
            emptyActionBtn.setFocusable(true);
            emptyActionBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    forceRescan(ChannelsLayout.this.dialogId, ChannelsLayout.this.account);
                }
            });
            emptyCard.addView(emptyActionBtn, LayoutHelper.createLinear(-2, -2, Gravity.CENTER_HORIZONTAL));

            FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(-1, -2);
            cardLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            cardLp.topMargin = AndroidUtilities.dp(12);
            emptyContainer.addView(emptyCard, cardLp);

            addView(emptyContainer, LayoutHelper.createFrameMatchParent());

            listView.setEmptyView(emptyContainer);

            adapter = new ChannelsAdapter(this);
            listView.setAdapter(adapter);

            addView(listView, LayoutHelper.createFrameMatchParent());
            updateData();
        }

        public void openChannel(ChannelEntry entry) {
            if (entry == null || entry.chat == null || parentFragment == null) return;
            Bundle args = new Bundle();
            args.putLong("chat_id", entry.channelId);
            parentFragment.presentFragment(new ChatActivity(args));
        }

        public void openOwners(ChannelEntry entry) {
            if (entry == null || entry.ownerUids.isEmpty() || parentFragment == null) return;
            if (entry.ownerUids.size() == 1) {
                Bundle args = new Bundle();
                args.putLong("user_id", entry.ownerUids.get(0));
                parentFragment.presentFragment(new ProfileActivity(args));
                return;
            }
            showOwnersDialog(entry);
        }

        private void showOwnersDialog(final ChannelEntry entry) {
            if (parentFragment == null || parentFragment.getParentActivity() == null) return;
            final Context ctx = parentFragment.getParentActivity();
            final M3Palette pal = M3Palette.resolve(ctx);

            final Dialog dialog = new Dialog(ctx);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

            LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setElevation(0f);
            root.setBackground(createM3Shape(pal.surfaceContainer, 28, 28, 0));
            root.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(22), AndroidUtilities.dp(20), AndroidUtilities.dp(18));

            // Header row with title + count pill
            LinearLayout headerRow = new LinearLayout(ctx);
            headerRow.setOrientation(LinearLayout.HORIZONTAL);
            headerRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView titleTv = new TextView(ctx);
            titleTv.setText(get("channel_owners", "Channel owners"));
            titleTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
            titleTv.setTypeface(Typeface.DEFAULT_BOLD);
            titleTv.setTextColor(pal.onSurface);
            headerRow.addView(titleTv, new LinearLayout.LayoutParams(0, -2, 1.0f));

            TextView countBadge = new TextView(ctx);
            countBadge.setText(String.valueOf(entry.ownerUids.size()));
            countBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
            countBadge.setTypeface(Typeface.DEFAULT_BOLD);
            countBadge.setTextColor(pal.onPrimaryContainer);
            countBadge.setBackground(createM3Shape(pal.primaryContainer, 999, 999, 0));
            countBadge.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(4), AndroidUtilities.dp(10), AndroidUtilities.dp(4));
            headerRow.addView(countBadge, LayoutHelper.createLinear(-2, -2));
            root.addView(headerRow, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 4));

            if (entry.chat != null && !TextUtils.isEmpty(entry.chat.title)) {
                TextView subTv = new TextView(ctx);
                subTv.setText(entry.chat.title);
                subTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                subTv.setTextColor(pal.onSurfaceVariant);
                subTv.setSingleLine(true);
                subTv.setEllipsize(TextUtils.TruncateAt.END);
                root.addView(subTv, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 14));
            } else {
                View sp = new View(ctx);
                root.addView(sp, LayoutHelper.createLinear(-1, 10));
            }

            ScrollView sv = new ScrollView(ctx);
            sv.setVerticalScrollBarEnabled(false);
            LinearLayout listContainer = new LinearLayout(ctx);
            listContainer.setOrientation(LinearLayout.VERTICAL);
            sv.addView(listContainer, LayoutHelper.createFrame(-1, -2));

            MessagesController mc = MessagesController.getInstance(account);
            int total = entry.ownerUids.size();
            int rowRipple = (pal.onSurface & 0x00FFFFFF) | 0x1A000000;
            int pillRipple = (pal.onSecondaryContainer & 0x00FFFFFF) | 0x22000000;

            for (int i = 0; i < total; i++) {
                final long uid = entry.ownerUids.get(i);
                TLRPC.User u = mc.getUser(uid);
                String name = u != null ? UserObject.getUserName(u) : String.valueOf(uid);
                String username = (u != null && !TextUtils.isEmpty(u.username)) ? ("@" + u.username) : null;

                float topR = (i == 0) ? 20f : 6f;
                float botR = (i == total - 1) ? 20f : 6f;

                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setElevation(0f);
                row.setMinimumHeight(AndroidUtilities.dp(56));
                row.setBackground(createM3Ripple(pal.surfaceContainerHigh, rowRipple, topR, botR, 0));
                row.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));
                row.setClickable(true);
                row.setFocusable(true);

                BackupImageView avatar = new BackupImageView(ctx);
                avatar.setRoundRadius(AndroidUtilities.dp(20));
                AvatarDrawable ad = new AvatarDrawable();
                if (u != null) {
                    ad.setInfo(account, u);
                    avatar.setImage(ImageLocation.getForUser(u, ImageLocation.TYPE_SMALL), "50_50", ad, u);
                } else {
                    ad.setInfo(uid, name, null);
                    avatar.setImageDrawable(ad);
                }
                row.addView(avatar, LayoutHelper.createLinear(40, 40, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                LinearLayout textCol = new LinearLayout(ctx);
                textCol.setOrientation(LinearLayout.VERTICAL);

                TextView nameTv = new TextView(ctx);
                nameTv.setText(name);
                nameTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                nameTv.setTypeface(Typeface.DEFAULT_BOLD);
                nameTv.setTextColor(pal.onSurface);
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                textCol.addView(nameTv);

                if (username != null) {
                    TextView uTv = new TextView(ctx);
                    uTv.setText(username);
                    uTv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                    uTv.setTextColor(pal.onSurfaceVariant);
                    uTv.setSingleLine(true);
                    uTv.setEllipsize(TextUtils.TruncateAt.END);
                    textCol.addView(uTv);
                }

                LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
                textLp.rightMargin = AndroidUtilities.dp(8);
                row.addView(textCol, textLp);

                TextView openChip = new TextView(ctx);
                openChip.setText(get("open_profile", "Profile"));
                openChip.setAllCaps(false);
                openChip.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                openChip.setTypeface(Typeface.DEFAULT_BOLD);
                openChip.setTextColor(pal.onSecondaryContainer);
                openChip.setBackground(createM3Shape(pal.secondaryContainer, 999, 999, 0));
                openChip.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(12), AndroidUtilities.dp(6));
                row.addView(openChip, LayoutHelper.createLinear(-2, -2));

                row.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        dialog.dismiss();
                        Bundle args = new Bundle();
                        args.putLong("user_id", uid);
                        parentFragment.presentFragment(new ProfileActivity(args));
                    }
                });

                listContainer.addView(row, LayoutHelper.createLinear(-1, -2, 0, 0, 0, (i == total - 1) ? 0 : 3));
            }

            LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(-1, -2);
            svLp.bottomMargin = AndroidUtilities.dp(16);
            root.addView(sv, svLp);

            // Bottom M3 pill Close button
            TextView closeBtn = new TextView(ctx);
            closeBtn.setText(get("close", "Close"));
            closeBtn.setAllCaps(false);
            closeBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            closeBtn.setTypeface(Typeface.DEFAULT_BOLD);
            closeBtn.setTextColor(pal.onSecondaryContainer);
            closeBtn.setGravity(Gravity.CENTER);
            closeBtn.setBackground(createM3Ripple(pal.secondaryContainer, pillRipple, 999, 999, 0));
            closeBtn.setPadding(AndroidUtilities.dp(24), AndroidUtilities.dp(12), AndroidUtilities.dp(24), AndroidUtilities.dp(12));
            closeBtn.setClickable(true);
            closeBtn.setFocusable(true);
            closeBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    dialog.dismiss();
                }
            });
            root.addView(closeBtn, LayoutHelper.createLinear(-1, -2));

            FrameLayout wrapper = new FrameLayout(ctx);
            wrapper.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(20), AndroidUtilities.dp(20), AndroidUtilities.dp(20));
            wrapper.addView(root, LayoutHelper.createFrame(-1, -2));

            dialog.setContentView(wrapper);
            dialog.setCanceledOnTouchOutside(true);
            Window win = dialog.getWindow();
            if (win != null) {
                win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
                win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            dialog.show();
        }

        public void updateData() {
            M3Palette pal = M3Palette.resolve(getContext());
            setBackgroundColor(pal.surface);

            String key = chatKey(account, dialogId);
            boolean scanning = scanningChats.contains(key);

            emptyCard.setBackground(createM3Shape(pal.surfaceContainer, 24, 24, 0));
            emptyTitle.setTextColor(pal.onSurface);
            emptySubtitle.setTextColor(pal.onSurfaceVariant);

            if (scanning) {
                emptyIconHolder.setBackground(createM3Shape(pal.primaryContainer, 999, 999, 0));
                if (emptyProgress.getIndeterminateDrawable() != null) {
                    emptyProgress.getIndeterminateDrawable().setColorFilter(pal.primary, PorterDuff.Mode.SRC_IN);
                }
                emptyProgress.setVisibility(View.VISIBLE);
                emptyGlyph.setVisibility(View.GONE);
                emptyTitle.setText(get("scanning_title", "Scanning chat members..."));
                emptySubtitle.setText(get("scanning_sub", "Personal channels will appear here automatically"));
                emptyActionBtn.setVisibility(View.GONE);
            } else {
                emptyIconHolder.setBackground(createM3Shape(pal.secondaryContainer, 999, 999, 0));
                emptyProgress.setVisibility(View.GONE);
                emptyGlyph.setVisibility(View.VISIBLE);
                emptyGlyph.setTextColor(pal.onSecondaryContainer);
                emptyTitle.setText(get("no_channels", "No channels found"));
                emptySubtitle.setText(get("no_channels_sub", "Chat participants have not attached personal channels to their profiles"));
                emptyActionBtn.setVisibility(View.VISIBLE);
                emptyActionBtn.setText(get("refresh", "Refresh"));
                emptyActionBtn.setTextColor(pal.onPrimary);
                emptyActionBtn.setBackground(createM3Ripple(pal.primary, (pal.onPrimary & 0x00FFFFFF) | 0x33000000, 999, 999, 0));
            }

            adapter.notifyDataSetChanged();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int parentHeight = 0;
            if (getParent() instanceof View) {
                parentHeight = ((View) getParent()).getMeasuredHeight();
            }
            if (parentHeight > 0) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(parentHeight, MeasureSpec.EXACTLY));
            } else {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        }
    }

    public static class ChannelsAdapter extends RecyclerListView.SelectionAdapter {
        private static final int VIEW_TYPE_HEADER = 0;
        private static final int VIEW_TYPE_CHANNEL = 1;

        private final ChannelsLayout layout;
        private final Set<Long> loadingOwners = Collections.newSetFromMap(new ConcurrentHashMap<Long, Boolean>());

        public ChannelsAdapter(ChannelsLayout layout) {
            this.layout = layout;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        @Override
        public int getItemViewType(int position) {
            return position == 0 ? VIEW_TYPE_HEADER : VIEW_TYPE_CHANNEL;
        }

        @Override
        public int getItemCount() {
            List<ChannelEntry> list = chatChannels.get(chatKey(layout.account, layout.dialogId));
            if (list == null || list.isEmpty()) return 0;
            return list.size() + 1;
        }

        private static class HeaderViewHolder extends RecyclerView.ViewHolder {
            final LinearLayout card;
            final TextView countPill;
            final ProgressBar scanSpinner;
            final TextView statusText;
            final TextView refreshBtn;

            HeaderViewHolder(Context context) {
                super(new FrameLayout(context));
                FrameLayout root = (FrameLayout) itemView;
                root.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                root.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(4), AndroidUtilities.dp(12), AndroidUtilities.dp(10));

                card = new LinearLayout(context);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setElevation(0f);
                card.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(10), AndroidUtilities.dp(12), AndroidUtilities.dp(10));

                countPill = new TextView(context);
                countPill.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                countPill.setTypeface(Typeface.DEFAULT_BOLD);
                countPill.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(5), AndroidUtilities.dp(12), AndroidUtilities.dp(5));
                card.addView(countPill, LayoutHelper.createLinear(-2, -2, 0, 0, 10, 0));

                scanSpinner = new ProgressBar(context);
                scanSpinner.setIndeterminate(true);
                card.addView(scanSpinner, LayoutHelper.createLinear(16, 16, Gravity.CENTER_VERTICAL, 0, 0, 6, 0));

                statusText = new TextView(context);
                statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                statusText.setSingleLine(true);
                statusText.setEllipsize(TextUtils.TruncateAt.END);
                card.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1.0f));

                refreshBtn = new TextView(context);
                refreshBtn.setAllCaps(false);
                refreshBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                refreshBtn.setTypeface(Typeface.DEFAULT_BOLD);
                refreshBtn.setGravity(Gravity.CENTER);
                refreshBtn.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(7), AndroidUtilities.dp(14), AndroidUtilities.dp(7));
                refreshBtn.setClickable(true);
                refreshBtn.setFocusable(true);
                card.addView(refreshBtn, LayoutHelper.createLinear(-2, -2, 8, 0, 0, 0));

                root.addView(card, LayoutHelper.createFrame(-1, -2));
            }
        }

        private static class ChannelViewHolder extends RecyclerView.ViewHolder {
            final FrameLayout outer;
            final LinearLayout card;
            final BackupImageView avatarView;
            final TextView titleView;
            final TextView subsBadge;
            final TextView ownerText;
            final TextView ownerBtn;

            ChannelViewHolder(Context context) {
                super(new FrameLayout(context));
                outer = (FrameLayout) itemView;
                outer.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                card = new LinearLayout(context);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setElevation(0f);
                card.setMinimumHeight(AndroidUtilities.dp(68));
                card.setPadding(AndroidUtilities.dp(14), AndroidUtilities.dp(11), AndroidUtilities.dp(12), AndroidUtilities.dp(11));
                card.setClickable(true);
                card.setFocusable(true);

                avatarView = new BackupImageView(context);
                avatarView.setRoundRadius(AndroidUtilities.dp(23));
                card.addView(avatarView, LayoutHelper.createLinear(46, 46, Gravity.CENTER_VERTICAL, 0, 0, 12, 0));

                LinearLayout centerCol = new LinearLayout(context);
                centerCol.setOrientation(LinearLayout.VERTICAL);

                titleView = new TextView(context);
                titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
                titleView.setTypeface(Typeface.DEFAULT_BOLD);
                titleView.setSingleLine(true);
                titleView.setEllipsize(TextUtils.TruncateAt.END);
                centerCol.addView(titleView, LayoutHelper.createLinear(-1, -2, 0, 0, 0, 5));

                LinearLayout metaRow = new LinearLayout(context);
                metaRow.setOrientation(LinearLayout.HORIZONTAL);
                metaRow.setGravity(Gravity.CENTER_VERTICAL);

                subsBadge = new TextView(context);
                subsBadge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
                subsBadge.setTypeface(Typeface.DEFAULT_BOLD);
                subsBadge.setSingleLine(true);
                subsBadge.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(2), AndroidUtilities.dp(8), AndroidUtilities.dp(2));
                metaRow.addView(subsBadge, LayoutHelper.createLinear(-2, -2, 0, 0, 6, 0));

                ownerText = new TextView(context);
                ownerText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                ownerText.setSingleLine(true);
                ownerText.setEllipsize(TextUtils.TruncateAt.END);
                metaRow.addView(ownerText, new LinearLayout.LayoutParams(0, -2, 1.0f));

                centerCol.addView(metaRow, LayoutHelper.createLinear(-1, -2));

                LinearLayout.LayoutParams centerLp = new LinearLayout.LayoutParams(0, -2, 1.0f);
                centerLp.rightMargin = AndroidUtilities.dp(8);
                card.addView(centerCol, centerLp);

                ownerBtn = new TextView(context);
                ownerBtn.setAllCaps(false);
                ownerBtn.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
                ownerBtn.setTypeface(Typeface.DEFAULT_BOLD);
                ownerBtn.setGravity(Gravity.CENTER);
                ownerBtn.setSingleLine(true);
                ownerBtn.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(7), AndroidUtilities.dp(12), AndroidUtilities.dp(7));
                ownerBtn.setClickable(true);
                ownerBtn.setFocusable(true);
                card.addView(ownerBtn, LayoutHelper.createLinear(-2, -2));

                outer.addView(card, LayoutHelper.createFrame(-1, -2));
            }
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            if (viewType == VIEW_TYPE_HEADER) {
                return new HeaderViewHolder(parent.getContext());
            }
            return new ChannelViewHolder(parent.getContext());
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            String key = chatKey(layout.account, layout.dialogId);
            List<ChannelEntry> list = chatChannels.get(key);
            if (list == null || list.isEmpty()) return;

            M3Palette pal = M3Palette.resolve(holder.itemView.getContext());

            if (holder instanceof HeaderViewHolder) {
                HeaderViewHolder vh = (HeaderViewHolder) holder;
                boolean scanning = scanningChats.contains(key);

                vh.card.setBackground(createM3Shape(pal.surfaceContainerHigh, 20, 20, 0));
                vh.countPill.setText(formatChannelsCount(list.size()));
                vh.countPill.setTextColor(pal.onPrimaryContainer);
                vh.countPill.setBackground(createM3Shape(pal.primaryContainer, 999, 999, 0));

                vh.statusText.setTextColor(pal.onSurfaceVariant);
                if (scanning) {
                    if (vh.scanSpinner.getIndeterminateDrawable() != null) {
                        vh.scanSpinner.getIndeterminateDrawable().setColorFilter(pal.primary, PorterDuff.Mode.SRC_IN);
                    }
                    vh.scanSpinner.setVisibility(View.VISIBLE);
                    vh.statusText.setText(get("scanning", "scanning..."));
                    vh.refreshBtn.setVisibility(View.GONE);
                } else {
                    vh.scanSpinner.setVisibility(View.GONE);
                    vh.statusText.setText(get("tap_hint", "Tap to open"));
                    vh.refreshBtn.setVisibility(View.VISIBLE);
                    vh.refreshBtn.setText(get("refresh", "Refresh"));
                    vh.refreshBtn.setTextColor(pal.onSecondaryContainer);
                    vh.refreshBtn.setBackground(createM3Ripple(pal.secondaryContainer, (pal.onSecondaryContainer & 0x00FFFFFF) | 0x22000000, 999, 999, 0));
                    vh.refreshBtn.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                            forceRescan(layout.dialogId, layout.account);
                        }
                    });
                }
                return;
            }

            int idx = position - 1;
            if (idx < 0 || idx >= list.size()) return;
            final ChannelEntry entry = list.get(idx);
            if (entry == null || entry.chat == null) return;

            ChannelViewHolder vh = (ChannelViewHolder) holder;
            int total = list.size();
            float topR = (idx == 0) ? 20f : 6f;
            float botR = (idx == total - 1) ? 20f : 6f;
            int bottomMargin = (idx == total - 1) ? AndroidUtilities.dp(12) : AndroidUtilities.dp(3);
            vh.outer.setPadding(AndroidUtilities.dp(12), 0, AndroidUtilities.dp(12), bottomMargin);

            int rowRipple = (pal.onSurface & 0x00FFFFFF) | 0x1A000000;
            vh.card.setBackground(createM3Ripple(pal.surfaceContainer, rowRipple, topR, botR, 0));

            AvatarDrawable avatarDrawable = new AvatarDrawable();
            avatarDrawable.setInfo(layout.account, entry.chat);
            vh.avatarView.setImage(ImageLocation.getForChat(entry.chat, ImageLocation.TYPE_SMALL), "50_50", avatarDrawable, entry.chat);

            vh.titleView.setText(entry.chat.title != null ? entry.chat.title : "");
            vh.titleView.setTextColor(pal.onSurface);

            String subsText = entry.subscribersCount > 0
                ? LocaleController.formatPluralString("Subscribers", entry.subscribersCount)
                : get("channel", "Channel");
            vh.subsBadge.setText(subsText);
            vh.subsBadge.setTextColor(pal.onPrimaryContainer);
            vh.subsBadge.setBackground(createM3Shape(pal.primaryContainer, 999, 999, 0));

            vh.ownerText.setTextColor(pal.onSurfaceVariant);
            String ownerLabel = "";
            if (!entry.ownerUids.isEmpty()) {
                final MessagesController mc = MessagesController.getInstance(layout.account);
                if (entry.ownerUids.size() == 1) {
                    final long ownerUid = entry.ownerUids.get(0);
                    TLRPC.User owner = mc.getUser(ownerUid);
                    if (owner == null && loadingOwners.add(ownerUid)) {
                        final int bindPos = position;
                        final int acc = layout.account;
                        scanExecutor.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    TLRPC.User u = MessagesStorage.getInstance(acc).getUser(ownerUid);
                                    if (u != null) {
                                        mc.putUser(u, true);
                                        AndroidUtilities.runOnUIThread(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (!loaded) return;
                                                if (bindPos >= 0 && bindPos < getItemCount()) {
                                                    notifyItemChanged(bindPos);
                                                } else {
                                                    notifyDataSetChanged();
                                                }
                                            }
                                        });
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                    String name = owner != null ? UserObject.getUserName(owner) : null;
                    if (!TextUtils.isEmpty(name)) {
                        ownerLabel = name;
                    }
                } else {
                    ownerLabel = entry.ownerUids.size() + " " + get("owners", "owners");
                }
            }
            vh.ownerText.setText(ownerLabel);
            vh.ownerText.setVisibility(TextUtils.isEmpty(ownerLabel) ? View.GONE : View.VISIBLE);

            if (!entry.ownerUids.isEmpty()) {
                vh.ownerBtn.setVisibility(View.VISIBLE);
                if (entry.ownerUids.size() == 1) {
                    vh.ownerBtn.setText(get("open_profile", "Profile"));
                } else {
                    vh.ownerBtn.setText(entry.ownerUids.size() + " " + get("owners_short", "owners"));
                }
                vh.ownerBtn.setTextColor(pal.onSecondaryContainer);
                vh.ownerBtn.setBackground(createM3Ripple(pal.secondaryContainer, (pal.onSecondaryContainer & 0x00FFFFFF) | 0x22000000, 999, 999, 0));
                vh.ownerBtn.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                        layout.openOwners(entry);
                    }
                });
            } else {
                vh.ownerBtn.setVisibility(View.GONE);
                vh.ownerBtn.setOnClickListener(null);
            }

            vh.card.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    layout.openChannel(entry);
                }
            });

            vh.card.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    if (entry.ownerUids.isEmpty()) return false;
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    layout.openOwners(entry);
                    return true;
                }
            });
        }
    }

    private static void forceRescan(final long dialogId, final int account) {
        final String key = chatKey(account, dialogId);
        if (scanningChats.contains(key)) return;
        lastScanTime.remove(key);
        startScan(dialogId, account);
    }

    // ============================================================
    // Fast Scanner Logic
    // ============================================================

    private static void ensureScanStarted(final long dialogId, final int account) {
        final String key = chatKey(account, dialogId);
        loadChatCacheAsync(dialogId, account);
        Long lastTime = lastScanTime.get(key);
        long now = SystemClock.elapsedRealtime();
        if (lastTime != null && (now - lastTime) < 180000) { // 3 minutes cache
            List<ChannelEntry> list = chatChannels.get(key);
            if (list != null && !list.isEmpty()) {
                boolean needsRefresh = false;
                for (ChannelEntry e : list) {
                    if (e.chat == null || e.chat.photo == null || e.subscribersCount <= 0) {
                        needsRefresh = true;
                        break;
                    }
                }
                if (needsRefresh) {
                    scanExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            refreshChannelsMetadata(dialogId, account);
                        }
                    });
                }
            }
            return;
        }
        if (scanningChats.contains(key)) {
            return;
        }
        startScan(dialogId, account);
    }

    private static void startScan(final long dialogId, final int account) {
        final String key = chatKey(account, dialogId);
        if (!scanningChats.add(key)) return;
        lastScanTime.put(key, SystemClock.elapsedRealtime());
        notifyChannelsUpdated(dialogId, account);

        scanExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    loadChatCacheSync(dialogId, account);
                    doScan(dialogId, account);
                } catch (Throwable t) {
                    Log.e(TAG, "Error in doScan for dialog " + dialogId, t);
                } finally {
                    scanningChats.remove(key);
                    notifyChannelsUpdated(dialogId, account);
                    saveChatCache(dialogId, account);
                }
            }
        });
    }

    private static void doScan(final long dialogId, final int account) {
        final MessagesController mc = MessagesController.getInstance(account);
        long chatId = -dialogId;
        TLRPC.Chat chat = mc.getChat(chatId);
        if (chat == null) return;

        long scanTargetId = chatId;
        boolean isChannel = ChatObject.isChannel(chat);

        if (isChannel && !chat.megagroup) {
            // Broadcast channel
            boolean hasAdmin = chat.creator || ChatObject.hasAdminRights(chat) || chat.admin_rights != null;
            if (!hasAdmin) {
                return;
            }
        }

        TLRPC.Chat targetChat = mc.getChat(scanTargetId);
        if (targetChat == null) return;
        boolean targetIsChannel = ChatObject.isChannel(targetChat);

        final Set<Long> processedUids = new HashSet<>();

        // Phase 1: Admins first!
        if (targetIsChannel) {
            final List<Long> adminUids = new ArrayList<>();
            final Object lock = new Object();
            TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
            req.channel = mc.getInputChannel(scanTargetId);
            req.filter = new TLRPC.TL_channelParticipantsAdmins();
            req.limit = 100;
            req.offset = 0;

            ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                @Override
                public void run(TLObject response, TLRPC.TL_error error) {
                    if (response instanceof TLRPC.TL_channels_channelParticipants) {
                        TLRPC.TL_channels_channelParticipants cp = (TLRPC.TL_channels_channelParticipants) response;
                        for (int i = 0; i < cp.users.size(); i++) {
                            TLRPC.User u = cp.users.get(i);
                            mc.putUser(u, false);
                            adminUids.add(u.id);
                        }
                    }
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                }
            });

            synchronized (lock) {
                try {
                    lock.wait(5000);
                } catch (InterruptedException ignored) {}
            }

            if (!adminUids.isEmpty()) {
                processedUids.addAll(adminUids);
                checkUserIds(dialogId, account, adminUids);
            }
        } else {
            // Regular chat participants
            TLRPC.ChatFull cf = mc.getChatFull(scanTargetId);
            if (cf != null && cf.participants != null && cf.participants.participants != null) {
                List<Long> regularUids = new ArrayList<>();
                for (int i = 0; i < cf.participants.participants.size(); i++) {
                    regularUids.add(cf.participants.participants.get(i).user_id);
                }
                processedUids.addAll(regularUids);
                checkUserIds(dialogId, account, regularUids);
                return;
            }
        }

        // Phase 2: History Search (active chatters first, if enabled)
        if (loadFromHistory) {
            boolean shouldSearchHistory = true;
            if (onlyIfHidden) {
                TLRPC.ChatFull cf = mc.getChatFull(scanTargetId);
                shouldSearchHistory = cf != null && cf.participants_hidden;
            }
            if (shouldSearchHistory) {
                scanHistory(dialogId, scanTargetId, account, processedUids);
            }
        }

        // Phase 3: Recent Members (pages of 200, up to 1000 members)
        int offset = 0;
        int maxPages = 5;
        for (int page = 0; page < maxPages; page++) {
            if (!loaded) break;
            final List<Long> pageUids = new ArrayList<>();
            final Object pageLock = new Object();
            final boolean[] endReached = new boolean[]{false};

            TLRPC.TL_channels_getParticipants req = new TLRPC.TL_channels_getParticipants();
            req.channel = mc.getInputChannel(scanTargetId);
            try {
                req.filter = (TLRPC.ChannelParticipantsFilter) Class.forName("org.telegram.tgnet.TLRPC$TL_channelParticipantsRecent").getDeclaredConstructor().newInstance();
            } catch (Throwable t) {
                req.filter = null;
            }
            req.limit = 200;
            req.offset = offset;

            ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                @Override
                public void run(TLObject response, TLRPC.TL_error error) {
                    if (response instanceof TLRPC.TL_channels_channelParticipants) {
                        TLRPC.TL_channels_channelParticipants cp = (TLRPC.TL_channels_channelParticipants) response;
                        for (int i = 0; i < cp.users.size(); i++) {
                            TLRPC.User u = cp.users.get(i);
                            mc.putUser(u, false);
                            pageUids.add(u.id);
                        }
                        if (cp.users.size() < 200) {
                            endReached[0] = true;
                        }
                    } else {
                        endReached[0] = true;
                    }
                    synchronized (pageLock) {
                        pageLock.notifyAll();
                    }
                }
            });

            synchronized (pageLock) {
                try {
                    pageLock.wait(6000);
                } catch (InterruptedException ignored) {}
            }

            if (pageUids.isEmpty() || endReached[0]) {
                if (!pageUids.isEmpty()) {
                    List<Long> toCheck = new ArrayList<>();
                    for (Long uid : pageUids) {
                        if (processedUids.add(uid)) toCheck.add(uid);
                    }
                    checkUserIds(dialogId, account, toCheck);
                }
                break;
            }

            List<Long> toCheck = new ArrayList<>();
            for (Long uid : pageUids) {
                if (processedUids.add(uid)) toCheck.add(uid);
            }
            checkUserIds(dialogId, account, toCheck);
            offset += 200;
        }

        refreshChannelsMetadata(dialogId, account);
    }

    private static void refreshChannelsMetadata(final long dialogId, final int account) {
        List<ChannelEntry> list = chatChannels.get(chatKey(account, dialogId));
        if (list == null || list.isEmpty() || !loaded) return;

        final MessagesController mc = MessagesController.getInstance(account);
        List<ChannelEntry> needChatRefresh = new ArrayList<>();
        for (ChannelEntry e : list) {
            if (e.chat == null || e.chat.photo == null || e.subscribersCount <= 0) {
                if (e.chat != null && e.chat.access_hash != 0) {
                    needChatRefresh.add(e);
                }
            }
        }
        if (needChatRefresh.isEmpty()) return;

        // Step 1: Batch refresh via channels.getChannels (50 per request)
        for (int start = 0; start < needChatRefresh.size() && loaded; start += 50) {
            int end = Math.min(start + 50, needChatRefresh.size());
            List<ChannelEntry> batch = needChatRefresh.subList(start, end);
            org.telegram.tgnet.TLObject req;
            try {
                Class<?> cls = Class.forName("org.telegram.tgnet.TLRPC$TL_channels_getChannels");
                req = (org.telegram.tgnet.TLObject) cls.getDeclaredConstructor().newInstance();
                @SuppressWarnings("unchecked")
                java.util.ArrayList<TLRPC.InputChannel> idList = (java.util.ArrayList<TLRPC.InputChannel>) cls.getField("id").get(req);
                for (ChannelEntry e : batch) {
                    TLRPC.TL_inputChannel inp = new TLRPC.TL_inputChannel();
                    inp.channel_id = e.channelId;
                    inp.access_hash = e.chat.access_hash;
                    idList.add(inp);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Failed to build TL_channels_getChannels", t);
                break;
            }

            final Object lock = new Object();
            final boolean[] changed = new boolean[]{false};
            ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                @Override
                public void run(TLObject response, TLRPC.TL_error error) {
                    if (response instanceof TLRPC.messages_Chats) {
                        TLRPC.messages_Chats res = (TLRPC.messages_Chats) response;
                        if (res.chats != null) {
                            for (int i = 0; i < res.chats.size(); i++) {
                                TLRPC.Chat c = res.chats.get(i);
                                mc.putChat(c, false);
                                for (ChannelEntry entry : list) {
                                    if (entry.channelId == c.id) {
                                        entry.chat = c;
                                        if (c.participants_count > entry.subscribersCount) {
                                            entry.subscribersCount = c.participants_count;
                                        }
                                        changed[0] = true;
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                }
            });

            synchronized (lock) {
                try {
                    lock.wait(5000);
                } catch (InterruptedException ignored) {}
            }

            if (changed[0]) {
                Collections.sort(list, (a, b) -> Integer.compare(b.subscribersCount, a.subscribersCount));
                notifyChannelsUpdated(dialogId, account);
                scheduleSaveChatCache(dialogId, account);
            }
        }

        // Step 2: For the few channels that still have subscribersCount <= 0, fetch FullChannel
        int fullChecked = 0;
        for (final ChannelEntry e : list) {
            if (!loaded || fullChecked >= 25) break;
            if (e.subscribersCount > 0 || e.chat == null || e.chat.access_hash == 0) continue;
            fullChecked++;

            TLRPC.TL_channels_getFullChannel req = new TLRPC.TL_channels_getFullChannel();
            TLRPC.TL_inputChannel inp = new TLRPC.TL_inputChannel();
            inp.channel_id = e.channelId;
            inp.access_hash = e.chat.access_hash;
            req.channel = inp;

            final Object lock = new Object();
            final boolean[] changed = new boolean[]{false};
            ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                @Override
                public void run(TLObject response, TLRPC.TL_error error) {
                    if (response instanceof TLRPC.TL_messages_chatFull) {
                        TLRPC.TL_messages_chatFull mcf = (TLRPC.TL_messages_chatFull) response;
                        if (mcf.chats != null) {
                            for (int i = 0; i < mcf.chats.size(); i++) {
                                TLRPC.Chat c = mcf.chats.get(i);
                                mc.putChat(c, false);
                                if (c.id == e.channelId) {
                                    e.chat = c;
                                }
                            }
                        }
                        if (mcf.full_chat != null && mcf.full_chat.participants_count > 0) {
                            e.subscribersCount = mcf.full_chat.participants_count;
                            changed[0] = true;
                        }
                    }
                    synchronized (lock) {
                        lock.notifyAll();
                    }
                }
            });

            synchronized (lock) {
                try {
                    lock.wait(4000);
                } catch (InterruptedException ignored) {}
            }

            if (changed[0]) {
                Collections.sort(list, (a, b) -> Integer.compare(b.subscribersCount, a.subscribersCount));
                notifyChannelsUpdated(dialogId, account);
                scheduleSaveChatCache(dialogId, account);
            }

            try {
                Thread.sleep(150);
            } catch (InterruptedException ignored) {}
        }
    }

    private static void scanHistory(final long dialogId, final long chatId, final int account, final Set<Long> processedUids) {
        final MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat chat = mc.getChat(chatId);
        if (chat == null) return;

        int remaining = Math.min(historyLimit, MAX_HISTORY_LIMIT);
        int offsetId = 0;

        while (remaining > 0 && loaded) {
            int batch = Math.min(remaining, 100);
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            if (ChatObject.isChannel(chat)) {
                TLRPC.TL_inputPeerChannel inp = new TLRPC.TL_inputPeerChannel();
                inp.channel_id = chatId;
                inp.access_hash = chat.access_hash;
                req.peer = inp;
            } else {
                TLRPC.TL_inputPeerChat inp = new TLRPC.TL_inputPeerChat();
                inp.chat_id = chatId;
                req.peer = inp;
            }
            req.limit = batch;
            req.offset_id = offsetId;

            final Object histLock = new Object();
            final List<Long> histUids = new ArrayList<>();
            final int[] lastId = new int[]{0};
            final int[] msgCount = new int[]{0};

            ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                @Override
                public void run(TLObject response, TLRPC.TL_error error) {
                    if (response instanceof TLRPC.messages_Messages) {
                        TLRPC.messages_Messages msgs = (TLRPC.messages_Messages) response;
                        for (int i = 0; i < msgs.users.size(); i++) {
                            TLRPC.User u = msgs.users.get(i);
                            mc.putUser(u, false);
                        }
                        for (int i = 0; i < msgs.messages.size(); i++) {
                            TLRPC.Message m = msgs.messages.get(i);
                            lastId[0] = m.id;
                            if (m.from_id instanceof TLRPC.TL_peerUser) {
                                histUids.add(((TLRPC.TL_peerUser) m.from_id).user_id);
                            }
                        }
                        msgCount[0] = msgs.messages.size();
                    }
                    synchronized (histLock) {
                        histLock.notifyAll();
                    }
                }
            });

            synchronized (histLock) {
                try {
                    histLock.wait(6000);
                } catch (InterruptedException ignored) {}
            }

            if (!histUids.isEmpty()) {
                List<Long> toCheck = new ArrayList<>();
                for (Long uid : histUids) {
                    if (processedUids.add(uid)) toCheck.add(uid);
                }
                checkUserIds(dialogId, account, toCheck);
            }

            if (msgCount[0] < batch || lastId[0] == 0) {
                break;
            }
            offsetId = lastId[0];
            remaining -= batch;
        }
    }

    private static void checkUserIds(final long dialogId, final int account, List<Long> uids) {
        if (uids == null || uids.isEmpty()) return;
        final MessagesController mc = MessagesController.getInstance(account);
        final MessagesStorage storage = MessagesStorage.getInstance(account);
        List<Long> needFetch = new ArrayList<>();
        long now = SystemClock.elapsedRealtime();

        for (Long uid : uids) {
            if (uid == null || uid <= 0) continue;
            String uKey = userKey(account, uid);
            Long until = noChannelUntil.get(uKey);
            if (until != null && now < until) continue;

            // In-memory check: bot, deleted, support
            TLRPC.User user = mc.getUser(uid);
            if (user != null && (user.bot || user.deleted || user.support)) {
                noChannelUntil.put(uKey, now + 86400_000L); // 24h for bots
                continue;
            }

            // In-memory userChannelCache
            Long cachedChannelId = userChannelCache.get(uKey);
            if (cachedChannelId != null) {
                addDiscoveredChannel(dialogId, uid, cachedChannelId, account);
                continue;
            }

            // In-memory MessagesController UserFull
            TLRPC.UserFull uf = mc.getUserFull(uid);
            if (uf != null) {
                if (uf.personal_channel_id > 0) {
                    userChannelCache.put(uKey, uf.personal_channel_id);
                    addDiscoveredChannel(dialogId, uid, uf.personal_channel_id, account);
                } else {
                    noChannelUntil.put(uKey, now + 1800_000L); // 30m
                }
                continue;
            }

            needFetch.add(uid);
        }

        if (needFetch.isEmpty()) return;

        // Controlled concurrency: 2 concurrent requests with adaptive spacing
        final int concurrency = 2;
        final List<Long> queue = Collections.synchronizedList(new ArrayList<>(needFetch));
        final Object doneLock = new Object();
        final AtomicInteger inflight = new AtomicInteger(0);
        final AtomicLong floodWaitUntil = new AtomicLong(0);
        final AtomicInteger dispatchDelayMs = new AtomicInteger(150);

        while ((!queue.isEmpty() || inflight.get() > 0) && loaded) {
            long currentNow = SystemClock.elapsedRealtime();
            long waitFlood = floodWaitUntil.get() - currentNow;
            if (waitFlood > 0) {
                if (waitFlood > 45_000L) {
                    Log.w(TAG, "FLOOD_WAIT too long (" + waitFlood + "ms), stopping member check");
                    break;
                }
                try {
                    Thread.sleep(Math.min(waitFlood, 35_000L));
                } catch (InterruptedException ignored) {}
                continue;
            }

            while (inflight.get() < concurrency && !queue.isEmpty() && loaded) {
                if (floodWaitUntil.get() > SystemClock.elapsedRealtime()) {
                    break;
                }
                final long uid = queue.remove(0);

                TLRPC.InputUser inputUser = mc.getInputUser(uid);
                if (inputUser == null || inputUser.user_id == 0) {
                    TLRPC.User u = mc.getUser(uid);
                    if (u == null) {
                        u = storage.getUser(uid);
                        if (u != null) {
                            mc.putUser(u, true);
                            inputUser = mc.getInputUser(u);
                        }
                    }
                }
                if (inputUser == null || inputUser.user_id == 0) {
                    // Cannot query without access hash, skip without poisoning cache
                    continue;
                }

                inflight.incrementAndGet();

                TLRPC.TL_users_getFullUser req = new TLRPC.TL_users_getFullUser();
                req.id = inputUser;

                ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                    @Override
                    public void run(TLObject response, TLRPC.TL_error error) {
                        try {
                            if (response instanceof TLRPC.TL_users_userFull) {
                                TLRPC.TL_users_userFull ufull = (TLRPC.TL_users_userFull) response;
                                if (ufull.chats != null) {
                                    for (int i = 0; i < ufull.chats.size(); i++) {
                                        mc.putChat(ufull.chats.get(i), false);
                                    }
                                }
                                long pcid = ufull.full_user != null ? ufull.full_user.personal_channel_id : 0;
                                if (pcid > 0) {
                                    userChannelCache.put(userKey(account, uid), pcid);
                                    addDiscoveredChannel(dialogId, uid, pcid, account);
                                } else {
                                    noChannelUntil.put(userKey(account, uid), SystemClock.elapsedRealtime() + 1800_000L);
                                }
                            } else if (error != null) {
                                String text = error.text != null ? error.text : "";
                                if (text.startsWith("FLOOD_WAIT_")) {
                                    try {
                                        int sec = Integer.parseInt(text.replace("FLOOD_WAIT_", ""));
                                        floodWaitUntil.set(SystemClock.elapsedRealtime() + (sec + 1) * 1000L);
                                        dispatchDelayMs.set(Math.min(dispatchDelayMs.get() + 150, 600));
                                        queue.add(uid);
                                    } catch (Throwable ignored) {}
                                }
                            }
                        } catch (Throwable t) {
                            Log.e(TAG, "Error processing user " + uid, t);
                        } finally {
                            inflight.decrementAndGet();
                            synchronized (doneLock) {
                                doneLock.notifyAll();
                            }
                        }
                    }
                });

                // Gentle adaptive spacing between request dispatches
                try {
                    Thread.sleep(dispatchDelayMs.get());
                } catch (InterruptedException ignored) {}
            }

            synchronized (doneLock) {
                try {
                    doneLock.wait(200);
                } catch (InterruptedException ignored) {}
            }
        }
    }

    private static synchronized void addDiscoveredChannel(final long dialogId, final long uid, final long channelId, final int account) {
        if (channelId == 0) return;
        String key = chatKey(account, dialogId);
        List<ChannelEntry> list = chatChannels.get(key);
        if (list == null) {
            list = new CopyOnWriteArrayList<>();
            chatChannels.put(key, list);
        }

        final MessagesController mc = MessagesController.getInstance(account);
        TLRPC.Chat freshChat = mc.getChat(channelId);
        if (freshChat == null) {
            freshChat = MessagesStorage.getInstance(account).getChat(channelId);
            if (freshChat != null) {
                mc.putChat(freshChat, true);
            }
        }

        for (ChannelEntry entry : list) {
            if (entry.channelId == channelId) {
                boolean updated = false;
                if (!entry.ownerUids.contains(uid)) {
                    entry.ownerUids.add(uid);
                    updated = true;
                }
                if (freshChat != null) {
                    if (entry.chat == null || (entry.chat.photo == null && freshChat.photo != null)) {
                        entry.chat = freshChat;
                        updated = true;
                    }
                    if (freshChat.participants_count > entry.subscribersCount) {
                        entry.subscribersCount = freshChat.participants_count;
                        Collections.sort(list, (a, b) -> Integer.compare(b.subscribersCount, a.subscribersCount));
                        updated = true;
                    }
                }
                if (updated) {
                    notifyChannelsUpdated(dialogId, account);
                    scheduleSaveChatCache(dialogId, account);
                }
                return;
            }
        }

        TLRPC.Chat chat = freshChat;

        if (chat == null) {
            if (!loaded || !retriedFullUserChannels.add(account + ":" + channelId)) {
                return;
            }
            // Channel not in memory or storage, request UserFull for uid to get channel object with access_hash (at most once)
            TLRPC.InputUser inputUser = mc.getInputUser(uid);
            if (inputUser != null && inputUser.user_id != 0) {
                TLRPC.TL_users_getFullUser req = new TLRPC.TL_users_getFullUser();
                req.id = inputUser;
                ConnectionsManager.getInstance(account).sendRequest(req, new RequestDelegate() {
                    @Override
                    public void run(TLObject response, TLRPC.TL_error error) {
                        if (response instanceof TLRPC.TL_users_userFull) {
                            TLRPC.TL_users_userFull ufull = (TLRPC.TL_users_userFull) response;
                            if (ufull.chats != null) {
                                for (int i = 0; i < ufull.chats.size(); i++) {
                                    mc.putChat(ufull.chats.get(i), false);
                                }
                            }
                            addDiscoveredChannel(dialogId, uid, channelId, account);
                        }
                    }
                });
            }
            return;
        }

        ChannelEntry entry = new ChannelEntry();
        entry.channelId = channelId;
        entry.chat = chat;
        entry.ownerUids.add(uid);
        entry.subscribersCount = chat.participants_count;
        list.add(entry);

        // Sort descending by subscribers
        Collections.sort(list, (a, b) -> Integer.compare(b.subscribersCount, a.subscribersCount));

        notifyChannelsUpdated(dialogId, account);
        scheduleSaveChatCache(dialogId, account);
    }

    public static void notifyChannelsUpdated(final long dialogId) {
        notifyChannelsUpdated(dialogId, UserConfig.selectedAccount);
    }

    public static void notifyChannelsUpdated(final long dialogId, final int account) {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                for (Map.Entry<SharedMediaLayout, ChannelsLayout> entry : layouts.entrySet()) {
                    SharedMediaLayout sml = entry.getKey();
                    ChannelsLayout layout = entry.getValue();
                    if (sml != null && layout != null && layout.dialogId == dialogId && layout.account == account) {
                        layout.updateData();
                        updateTabText(sml, dialogId);
                        BaseFragment pa = getProfileActivity(sml);
                        if (pa instanceof ProfileActivity && isOurTabActive(sml)) {
                            updateProfileCounter((ProfileActivity) pa, sml, dialogId);
                        }
                    }
                }
            }
        });
    }

    private static void notifyAllTabsUpdated() {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                for (Map.Entry<SharedMediaLayout, ChannelsLayout> entry : layouts.entrySet()) {
                    SharedMediaLayout sml = entry.getKey();
                    ChannelsLayout layout = entry.getValue();
                    if (sml != null && layout != null) {
                        layout.updateData();
                        updateTabText(sml, layout.dialogId);
                    }
                }
            }
        });
    }

    // ============================================================
    // Helpers & Cache
    // ============================================================

    private static void updateTabText(SharedMediaLayout sml, long dialogId) {
        if (sml == null || sml.scrollSlidingTextTabStrip == null) return;
        ScrollSlidingTextTabStrip tabStrip = sml.scrollSlidingTextTabStrip;
        ArrayList<Integer> ids = tabStrip.getTabIds();
        if (ids == null) return;
        int idx = ids.indexOf(TAB_ID);
        if (idx >= 0 && idx < tabStrip.getTabsContainer().getChildCount()) {
            View child = tabStrip.getTabsContainer().getChildAt(idx);
            if (child instanceof TextView) {
                ((TextView) child).setText(getTabTitle(dialogId));
            }
        }
    }

    public static String formatChannelsCount(int count) {
        String l = lang;
        if (l == null) l = "ru";
        boolean isRu = "ru".equalsIgnoreCase(l);
        if (isRu) {
            int rem100 = count % 100;
            int rem10 = count % 10;
            String word;
            if (rem100 >= 11 && rem100 <= 19) {
                word = get("channels_count_many", "каналов");
            } else if (rem10 == 1) {
                word = get("channels_count_one", "канал");
            } else if (rem10 >= 2 && rem10 <= 4) {
                word = get("channels_count_few", "канала");
            } else {
                word = get("channels_count_many", "каналов");
            }
            return count + " " + word;
        } else {
            String word = count == 1 ? get("channels_count_one", "channel") : get("channels_count_many", "channels");
            return count + " " + word;
        }
    }

    private static void updateProfileCounter(ProfileActivity pa, SharedMediaLayout sml, long dialogId) {
        if (pa == null) return;

        int account = pa.getCurrentAccount();
        String key = chatKey(account, dialogId);
        boolean scanning = scanningChats.contains(key);
        List<ChannelEntry> list = chatChannels.get(key);
        int count = list != null ? list.size() : 0;

        String counterText;
        if (scanning) {
            if (count > 0) {
                counterText = formatChannelsCount(count) + " (" + get("scanning", "Scanning...") + ")";
            } else {
                counterText = get("tab_label", "Channels") + " (" + get("scanning", "Scanning...") + ")";
            }
        } else if (count > 0) {
            counterText = formatChannelsCount(count);
        } else {
            counterText = get("tab_label", "Channels");
        }

        if (!paSetMediaCounterTextChecked) {
            paSetMediaCounterTextChecked = true;
            try {
                paSetMediaCounterTextMethod = ProfileActivity.class.getDeclaredMethod("setMediaCounterText", CharSequence.class);
                paSetMediaCounterTextMethod.setAccessible(true);
            } catch (Throwable ignored) {
                paSetMediaCounterTextMethod = null;
            }
        }

        if (paSetMediaCounterTextMethod != null) {
            try {
                paSetMediaCounterTextMethod.invoke(pa, counterText);
                return;
            } catch (Throwable t) {
                Log.e(TAG, "Failed to invoke setMediaCounterText", t);
            }
        }

        AudioPlayerAlert.ClippingTextViewSwitcher counterView = getMediaCounterTextView(pa);
        if (counterView != null) {
            counterView.setText(counterText, false);
        }
    }

    private static String getTabTitle(long dialogId) {
        return get("tab_label", "Channels");
    }

    private static long getDialogId(SharedMediaLayout sml) {
        try {
            if (smlDialogIdField == null) {
                smlDialogIdField = SharedMediaLayout.class.getDeclaredField("dialog_id");
                smlDialogIdField.setAccessible(true);
            }
            return smlDialogIdField.getLong(sml);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int getAccount(SharedMediaLayout sml) {
        BaseFragment pa = getProfileActivity(sml);
        if (pa != null) return pa.getCurrentAccount();
        return UserConfig.selectedAccount;
    }

    private static BaseFragment getProfileActivity(SharedMediaLayout sml) {
        if (sml == null) return null;
        ProfileActivity mapped = smlToProfile.get(sml);
        if (mapped != null) return mapped;
        try {
            if (smlProfileActivityField == null) {
                smlProfileActivityField = SharedMediaLayout.class.getDeclaredField("profileActivity");
                smlProfileActivityField.setAccessible(true);
            }
            return (BaseFragment) smlProfileActivityField.get(sml);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to get profileActivity", t);
            return null;
        }
    }

    private static AudioPlayerAlert.ClippingTextViewSwitcher getMediaCounterTextView(ProfileActivity pa) {
        if (pa == null) return null;
        if (!paMediaCounterFieldChecked) {
            paMediaCounterFieldChecked = true;
            try {
                paMediaCounterField = ProfileActivity.class.getDeclaredField("mediaCounterTextView");
                paMediaCounterField.setAccessible(true);
            } catch (Throwable ignored) {
                paMediaCounterField = null;
            }
        }
        if (paMediaCounterField == null) return null;
        try {
            return (AudioPlayerAlert.ClippingTextViewSwitcher) paMediaCounterField.get(pa);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static SharedPreferences getPrefs() {
        Context ctx = ApplicationLoader.applicationContext;
        return ctx != null ? ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) : null;
    }

    private static void loadGlobalCache() {
        SharedPreferences prefs = getPrefs();
        if (prefs == null) return;
        try {
            // Clean up old poisonous no_channels from disk
            if (prefs.contains("no_channels")) {
                prefs.edit().remove("no_channels").apply();
            }
            String ucStr = prefs.getString("user_channels", null);
            if (ucStr != null) {
                JSONObject obj = new JSONObject(ucStr);
                JSONArray names = obj.names();
                if (names != null) {
                    int defaultAcc = UserConfig.selectedAccount;
                    for (int i = 0; i < names.length(); i++) {
                        String k = names.getString(i);
                        String scoped = k.indexOf(':') >= 0 ? k : userKey(defaultAcc, Long.parseLong(k));
                        userChannelCache.put(scoped, obj.getLong(k));
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load global cache", t);
        }
    }

    private static void saveGlobalCache() {
        SharedPreferences prefs = getPrefs();
        if (prefs == null) return;
        try {
            JSONObject ucObj = new JSONObject();
            int count = 0;
            for (Map.Entry<String, Long> entry : userChannelCache.entrySet()) {
                ucObj.put(entry.getKey(), entry.getValue());
                if (++count > 5000) break;
            }
            prefs.edit()
                .putString("user_channels", ucObj.toString())
                .remove("no_channels")
                .apply();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to save global cache", t);
        }
    }

    private static void loadChatCacheAsync(final long dialogId, final int account) {
        final String key = chatKey(account, dialogId);
        if (chatChannels.containsKey(key) || !loadedChatCaches.add(key)) return;
        scanExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (loadChatCacheSync(dialogId, account)) {
                    notifyChannelsUpdated(dialogId, account);
                }
            }
        });
    }

    private static boolean loadChatCacheSync(long dialogId, int account) {
        String key = chatKey(account, dialogId);
        if (chatChannels.containsKey(key)) return false;
        SharedPreferences prefs = getPrefs();
        if (prefs == null) return false;
        try {
            String prefKey = "chat_" + account + "_" + dialogId;
            String json = prefs.getString(prefKey, null);
            if (json == null) {
                json = prefs.getString("chat_" + dialogId, null);
            }
            if (json == null) return false;

            JSONArray arr = new JSONArray(json);
            List<ChannelEntry> entries = new CopyOnWriteArrayList<>();
            MessagesController mc = MessagesController.getInstance(account);
            MessagesStorage storage = MessagesStorage.getInstance(account);

            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                long cid = obj.getLong("cid");
                TLRPC.Chat chat = mc.getChat(cid);
                if (chat == null) {
                    chat = storage.getChat(cid);
                    if (chat != null) {
                        mc.putChat(chat, true);
                    }
                }
                if (chat == null && obj.has("title")) {
                    TLRPC.TL_channel fallbackChat = new TLRPC.TL_channel();
                    fallbackChat.id = cid;
                    fallbackChat.access_hash = obj.optLong("access_hash", 0);
                    fallbackChat.title = obj.optString("title", "");
                    fallbackChat.username = obj.optString("username", "");
                    fallbackChat.participants_count = obj.optInt("subs", 0);
                    chat = fallbackChat;
                }
                if (chat != null) {
                    ChannelEntry e = new ChannelEntry();
                    e.channelId = cid;
                    e.chat = chat;
                    e.subscribersCount = obj.optInt("subs", chat.participants_count);
                    JSONArray owners = obj.optJSONArray("owners");
                    if (owners != null) {
                        for (int j = 0; j < owners.length(); j++) {
                            e.ownerUids.add(owners.getLong(j));
                        }
                    }
                    entries.add(e);
                }
            }
            if (!entries.isEmpty()) {
                return chatChannels.putIfAbsent(key, entries) == null;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to load chat cache for " + key, t);
        }
        return false;
    }

    private static void scheduleSaveChatCache(final long dialogId, final int account) {
        final String key = chatKey(account, dialogId);
        Runnable prev = pendingCacheSaves.remove(key);
        if (prev != null) {
            AndroidUtilities.cancelRunOnUIThread(prev);
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                pendingCacheSaves.remove(key);
                if (!loaded) return;
                scanExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        saveChatCache(dialogId, account);
                    }
                });
            }
        };
        pendingCacheSaves.put(key, task);
        AndroidUtilities.runOnUIThread(task, 1200);
    }

    private static void saveChatCache(long dialogId, int account) {
        String key = chatKey(account, dialogId);
        String prefKey = "chat_" + account + "_" + dialogId;
        List<ChannelEntry> list = chatChannels.get(key);
        SharedPreferences prefs = getPrefs();
        if (prefs == null) return;
        try {
            if (list == null || list.isEmpty()) {
                if (!scanningChats.contains(key)) {
                    prefs.edit().remove(prefKey).apply();
                }
                return;
            }
            JSONArray arr = new JSONArray();
            for (ChannelEntry e : list) {
                if (e.chat == null) continue;
                JSONObject obj = new JSONObject();
                obj.put("cid", e.channelId);
                obj.put("subs", e.subscribersCount);
                obj.put("title", e.chat.title != null ? e.chat.title : "");
                obj.put("username", e.chat.username != null ? e.chat.username : "");
                obj.put("access_hash", e.chat.access_hash);
                JSONArray owners = new JSONArray();
                for (Long uid : e.ownerUids) {
                    owners.put(uid);
                }
                obj.put("owners", owners);
                arr.put(obj);
            }
            prefs.edit().putString(prefKey, arr.toString()).apply();
        } catch (Throwable t) {
            Log.e(TAG, "Failed to save chat cache for " + key, t);
        }
    }

    public static String get(String key, String fallback) {
        if ("ru".equals(lang)) {
            if ("tab_label".equals(key)) return "Каналы";
            if ("channels_count_one".equals(key)) return "канал";
            if ("channels_count_few".equals(key)) return "канала";
            if ("channels_count_many".equals(key)) return "каналов";
            if ("channel_owners".equals(key)) return "Владельцы канала";
            if ("close".equals(key)) return "Закрыть";
            if ("scanning".equals(key)) return "поиск...";
            if ("scanning_title".equals(key)) return "Идет поиск каналов участников...";
            if ("scanning_sub".equals(key)) return "Персональные каналы появятся здесь автоматически";
            if ("no_channels".equals(key)) return "Каналы участников не найдены";
            if ("no_channels_sub".equals(key)) return "У участников этого чата не привязаны персональные каналы в профиле";
            if ("owner_prefix".equals(key)) return "Владелец: ";
            if ("owners".equals(key)) return "владельцев";
            if ("owners_short".equals(key)) return "влад.";
            if ("channel".equals(key)) return "Канал";
            if ("refresh".equals(key)) return "Обновить";
            if ("open_profile".equals(key)) return "Профиль";
            if ("tap_hint".equals(key)) return "Нажмите для перехода";
        } else {
            if ("tab_label".equals(key)) return "Channels";
            if ("channels_count_one".equals(key)) return "channel";
            if ("channels_count_many".equals(key)) return "channels";
            if ("channel_owners".equals(key)) return "Channel owners";
            if ("close".equals(key)) return "Close";
            if ("scanning".equals(key)) return "scanning...";
            if ("scanning_title".equals(key)) return "Scanning chat members...";
            if ("scanning_sub".equals(key)) return "Personal channels will appear here automatically";
            if ("no_channels".equals(key)) return "No channels found";
            if ("no_channels_sub".equals(key)) return "Chat participants have not attached personal channels to their profiles";
            if ("owner_prefix".equals(key)) return "Owner: ";
            if ("owners".equals(key)) return "owners";
            if ("owners_short".equals(key)) return "owners";
            if ("channel".equals(key)) return "Channel";
            if ("refresh".equals(key)) return "Refresh";
            if ("open_profile".equals(key)) return "Profile";
            if ("tap_hint".equals(key)) return "Tap to open";
        }
        return fallback;
    }
}
