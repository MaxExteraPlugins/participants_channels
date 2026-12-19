# -*- coding: utf-8 -*-
import base64
import json
import threading
import zlib
from typing import Any, List

from base_plugin import BasePlugin
from java import jclass
from java.util import Locale
from ui.settings import Header, Switch, Selector, Text, Divider, Input

__id__ = "participants_channels"
__name__ = "Participants Channels"
__description__ = "Adds a native Channels tab to group and channel profiles showing participants' personal channels.\n\nTap a channel = open channel.\nLong press = open owner profile."
__author__ = "@itNotMax - @MaxExteraPlugins"
__version__ = "5.10.1"
__icon__ = "MaxExteraPluginsStickers/19"
__min_version__ = "12.10.6"
__app_version__ = ">=12.1.1"
__sdk_version__ = ">=1.4.3.3"

ENTRY_CLASS = "com.exteraplugins.participants_channels.Main"
DEX_BEGIN = "__DEX_BEGIN__"
DEX_END = "__DEX_END__"

DEFAULT_HISTORY_LIMIT = 300
MAX_HISTORY_LIMIT = 2000

STRINGS = {
    "en": {
        "tab_label": "Channels",
        "channels_count_one": "channel",
        "channels_count_many": "channels",
        "localization": "Localization",
        "language": "Language",
        "info": "Information",
        "author_channel": "Author's channel",
        "documentation": "Documentation",
        "settings": "Settings",
        "load_from_history": "Search channels in chat history",
        "load_from_history_sub": "Checks message authors for personal channels (useful when members list is hidden by admins)",
        "only_if_hidden": "Only if members list is hidden",
        "only_if_hidden_sub": "History search will only run in chats where members list is hidden",
        "history_limit": "History scan limit",
        "history_limit_sub": "Maximum number of recent messages to inspect for sender personal channels (recommended: 300-2000).",
        "channel_owners": "Channel owners",
        "close": "Close",
    },
    "ru": {
        "tab_label": "Каналы",
        "channels_count_one": "канал",
        "channels_count_few": "канала",
        "channels_count_many": "каналов",
        "localization": "Локализация",
        "language": "Язык",
        "info": "Информация",
        "author_channel": "Канал автора",
        "documentation": "Документация",
        "settings": "Настройки",
        "load_from_history": "Искать каналы в истории чата",
        "load_from_history_sub": "Проверяет авторов сообщений на наличие персональных каналов (полезно, если список участников скрыт администраторами)",
        "only_if_hidden": "Только если скрыт список участников",
        "only_if_hidden_sub": "Поиск в истории будет запускаться только в чатах, где скрыт список участников",
        "history_limit": "Лимит сообщений из истории",
        "history_limit_sub": "Сколько последних сообщений проверять на наличие персональных каналов у их авторов (рекомендуется: 300-2000).",
        "channel_owners": "Владельцы канала",
        "close": "Закрыть",
    },
}

LANG_ITEMS = ["Русский", "English"]
LANG_CODES = ["ru", "en"]


def _read_dex_payload():
    _dex_b64 = globals().get("_DEX_PAYLOAD")
    if _dex_b64:
        import base64, zlib
        return zlib.decompress(base64.b64decode(_dex_b64))
    with open(__file__, "r", encoding="utf-8") as f:
        text = f.read()
    if ("# " + DEX_BEGIN) not in text or ("# " + DEX_END) not in text:
        return None
    body = text.split("# " + DEX_BEGIN, 1)[1].split("# " + DEX_END, 1)[0]
    payload = "".join(
        line.strip()[1:].strip()
        for line in body.splitlines()
        if line.strip().startswith("#")
    )
    if not payload:
        return None
    return zlib.decompress(base64.b64decode(payload))


class DexBridge:
    def __init__(self):
        self.clazz = None
        self.methods = {}
        self.loaded = False

    def load(self):
        if self.loaded:
            return
        payload = _read_dex_payload()
        if not payload:
            return
        ctx = jclass("org.telegram.messenger.ApplicationLoader").applicationContext
        if not ctx:
            return
        byte_buffer = jclass("java.nio.ByteBuffer")
        loader = jclass("dalvik.system.InMemoryDexClassLoader")(
            byte_buffer.wrap(payload),
            ctx.getClassLoader(),
        )
        self.clazz = loader.loadClass(ENTRY_CLASS)
        for m in self.clazz.getDeclaredMethods():
            m.setAccessible(True)
            self.methods[str(m.getName())] = m
        if "load" in self.methods:
            self.methods["load"].invoke(None)
        self.loaded = True

    def call(self, name, *args):
        try:
            if self.loaded and name in self.methods:
                return self.methods[name].invoke(None, *args)
        except Exception as e:
            pass
        return None

    def unload(self):
        try:
            if self.loaded and "unload" in self.methods:
                self.methods["unload"].invoke(None)
        except Exception:
            pass
        self.loaded = False



# ============================================================
# MaxExteraPlugins Shared Author & Channel Subscription Module
# ============================================================

# ============================================================
# MaxExteraPlugins Shared Author & Channel Subscription Module
# ============================================================

# ============================================================
# MaxExteraPlugins Shared Author & Channel Subscription Module
# ============================================================
class AuthorChannelHelper:
    CONFIG_URL = "https://raw.githubusercontent.com/MaxExteraPlugins/config/main/links.json"

    DEFAULT_LINKS = {
        "channel_username": "MaxExteraPlugins",
        "channel_url": "https://t.me/MaxExteraPlugins",
        "header": {"ru": "MaxExteraPlugins", "en": "MaxExteraPlugins"},
        "buttons": [
            {"title": {"ru": "Канал автора", "en": "Author's Channel"}, "icon": "msg_channel", "url": "https://t.me/MaxExteraPlugins"},
            {"title": {"ru": "Поддержать автора", "en": "Support author"}, "icon": "msg_share", "url": "https://t.me/itNotMax"},
            {"title": {"ru": "Сообщить о баге", "en": "Report a bug"}, "icon": "msg_help", "url": "https://t.me/itNotMax"}
        ]
    }

    _TEXTS = {
        "install_card_title": {"ru": "Подпишитесь на канал", "en": "Subscribe to channel"},
        "install_card_msg": {
            "ru": (
                "Мы делаем плагины бесплатными и доступными для всех: пожалуйста, "
                "поддержите нас подпиской на официальный канал @MaxExteraPlugins.\n\n"
                "Там публикуются обновления, важные новости и анонсы новых плагинов."
            ),
            "en": (
                "We keep our plugins free and accessible for everyone: please "
                "support us by subscribing to our official channel @MaxExteraPlugins.\n\n"
                "Updates, news, and new plugin announcements are published there."
            )
        },
        "open_channel_btn": {"ru": "Перейти на канал", "en": "Open channel"},
        "remind_later_btn": {"ru": "Напомнить позже", "en": "Remind later"},
        "never_show_btn": {"ru": "Больше не показывать", "en": "Don't show again"},
        "sub_thank_you": {"ru": "Спасибо за подписку на наш канал!", "en": "Thank you for subscribing to our channel!"},
        "settings_channel": {"ru": "Канал автора", "en": "Author's Channel"},
        "settings_donate": {"ru": "Поддержать автора", "en": "Support author"},
        "settings_bug_report": {"ru": "Сообщить о баге", "en": "Report a bug"}
    }

    @classmethod
    def is_ru(cls) -> bool:
        try:
            from org.telegram.messenger import LocaleController
            lang = str(LocaleController.getInstance().getCurrentLocale().getLanguage() or "").lower()
            return lang in ("ru", "be", "uk", "kk")
        except Exception:
            return True

    @classmethod
    def tr(cls, key: str) -> str:
        entry = cls._TEXTS.get(key, {})
        return entry.get("ru" if cls.is_ru() else "en", entry.get("en", key))

    def __init__(self, plugin, icon_sticker=None):
        self.plugin = plugin
        self.icon_sticker = icon_sticker or getattr(plugin, "__icon__", "MaxExteraPluginsStickers/1")
        self._stopped = False
        self._active_dialog = None

    def on_load(self):
        self._stopped = False
        self._active_dialog = None
        self._load_remote_links_async()
        self._check_initial_subscription_flow()

    def on_event(self, event_type):
        try:
            if self._stopped or self.plugin.get_setting("was_subscribed", False):
                return
            name = str(event_type).upper()
            if name.endswith("START") or name.endswith("RESUME"):
                def _bg_check():
                    try:
                        if self._stopped or self.plugin.get_setting("was_subscribed", False):
                            return
                        if self.is_subscribed():
                            def _ui_done():
                                if self._stopped:
                                    return
                                self.plugin.set_setting("was_subscribed", True)
                                self._dismiss_active_dialog()
                                self._notify_subscribed()
                            from android_utils import run_on_ui_thread
                            run_on_ui_thread(_ui_done)
                    except Exception:
                        pass
                from client_utils import run_on_queue, EXTERNAL_NETWORK_QUEUE
                run_on_queue(_bg_check, EXTERNAL_NETWORK_QUEUE)
        except Exception:
            pass

    def on_unload(self):
        self._stopped = True
        self._dismiss_active_dialog()

    def is_allowed(self) -> bool:
        return True

    def _get_links(self) -> dict:
        raw = self.plugin.get_setting("remote_links_cache", None)
        if raw:
            try:
                import json
                data = json.loads(raw)
                if isinstance(data, dict): return data
            except Exception:
                pass
        return self.DEFAULT_LINKS

    def _load_remote_links_async(self):
        def worker():
            try:
                if self._stopped:
                    return
                import time, urllib.request, json
                now = int(time.time())
                last_ts = int(self.plugin.get_setting("remote_links_cache_ts", 0) or 0)
                if now - last_ts < 21600 and self.plugin.get_setting("remote_links_cache", None):
                    if not int(self.plugin.get_setting("resolved_channel_id", 0) or 0):
                        links = self._get_links()
                        self._resolve_channel_in_telegram(links.get("channel_username", "MaxExteraPlugins"))
                    return
                req = urllib.request.Request(self.CONFIG_URL, headers={"User-Agent": "MaxExteraPlugins"})
                with urllib.request.urlopen(req, timeout=4) as resp:
                    if resp.status == 200 and not self._stopped:
                        data = json.loads(resp.read().decode("utf-8"))
                        if isinstance(data, dict):
                            self.plugin.set_setting("remote_links_cache", json.dumps(data))
                            self.plugin.set_setting("remote_links_cache_ts", now)
                            self._resolve_channel_in_telegram(data.get("channel_username", "MaxExteraPlugins"))
            except Exception:
                pass
        from client_utils import run_on_queue, EXTERNAL_NETWORK_QUEUE
        run_on_queue(worker, EXTERNAL_NETWORK_QUEUE)

    def _open_url(self, url: str, view=None):
        try:
            from org.telegram.messenger.browser import Browser
            from org.telegram.messenger import ApplicationLoader
            from client_utils import get_last_fragment
            ctx = None
            if view is not None:
                ctx = view.getContext()
            if ctx is None:
                frag = get_last_fragment()
                if frag is not None:
                    ctx = frag.getParentActivity()
            if ctx is None:
                ctx = ApplicationLoader.applicationContext
            Browser.openUrl(ctx, url)
        except Exception:
            pass

    def _resolve_channel_in_telegram(self, username: str):
        try:
            from org.telegram.messenger import UserConfig, MessagesController
            from org.telegram.tgnet import TLRPC, ConnectionsManager
            from client_utils import RequestCallback
            clean_user = str(username or "").lstrip("@")
            if not clean_user:
                return
            acc = int(UserConfig.selectedAccount)
            mc = MessagesController.getInstance(acc)
            if not mc: return
            req = TLRPC.TL_contacts_resolveUsername()
            req.username = clean_user
            helper_ref = self
            def _on_resolved(response, error):
                try:
                    if helper_ref._stopped or error is not None or response is None:
                        return
                    chats = getattr(response, "chats", None)
                    if chats is not None and chats.size() > 0:
                        try:
                            MessagesController.getInstance(acc).putChats(chats, False)
                        except Exception:
                            pass
                        c = chats.get(0)
                        cid = getattr(c, "id", 0)
                        if cid > 0:
                            helper_ref.plugin.set_setting("resolved_channel_id", int(cid))
                except Exception:
                    pass
            ConnectionsManager.getInstance(acc).sendRequest(req, RequestCallback(_on_resolved, acc))
        except Exception:
            pass

    def is_subscribed(self) -> bool:
        try:
            from org.telegram.messenger import UserConfig, MessagesController, MessagesStorage
            from java.lang import Long as JLong
            links = self._get_links()
            target = str(links.get("channel_username", "MaxExteraPlugins") or "MaxExteraPlugins").lower().lstrip("@")
            saved_cid = int(self.plugin.get_setting("resolved_channel_id", 0) or 0)

            for acc in range(UserConfig.MAX_ACCOUNT_COUNT):
                try:
                    uconf = UserConfig.getInstance(acc)
                    if not uconf.isClientActivated():
                        continue

                    mc = MessagesController.getInstance(acc)
                    storage = MessagesStorage.getInstance(acc)

                    # 1. In-memory check by resolved_channel_id
                    if saved_cid and mc is not None:
                        try:
                            c = mc.getChat(JLong(saved_cid))
                            if c is not None:
                                left = bool(getattr(c, "left", True))
                                kicked = bool(getattr(c, "kicked", False))
                                if not left and not kicked:
                                    return True
                        except Exception:
                            pass

                    # 2. In-memory check by username
                    if mc is not None:
                        try:
                            chat = mc.getUserOrChat(target)
                            if chat is not None:
                                cid = int(getattr(chat, "id", 0) or 0)
                                if cid and not saved_cid:
                                    saved_cid = cid
                                    self.plugin.set_setting("resolved_channel_id", cid)
                                left = bool(getattr(chat, "left", True))
                                kicked = bool(getattr(chat, "kicked", False))
                                if not left and not kicked:
                                    return True
                        except Exception:
                            pass

                    # 3. In-memory dialogs check
                    if mc is not None:
                        try:
                            dialog_lists = []
                            d_chan = getattr(mc, "dialogsChannelsOnly", None)
                            if d_chan is not None and d_chan.size() > 0:
                                dialog_lists.append(d_chan)
                            d_all = mc.getAllDialogs() if hasattr(mc, "getAllDialogs") else getattr(mc, "allDialogs", None)
                            if d_all is not None and d_all.size() > 0:
                                dialog_lists.append(d_all)

                            for d_list in dialog_lists:
                                limit = min(d_list.size(), 300)
                                for i in range(limit):
                                    d = d_list.get(i)
                                    did = getattr(d, "id", 0)
                                    if did < 0:
                                        cid = -did
                                        if saved_cid and cid == saved_cid:
                                            c = mc.getChat(JLong(cid))
                                            if c is not None:
                                                left = bool(getattr(c, "left", True))
                                                kicked = bool(getattr(c, "kicked", False))
                                                if not left and not kicked:
                                                    return True
                                        else:
                                            c = mc.getChat(JLong(cid))
                                            if c is not None:
                                                uname = str(getattr(c, "username", "") or "").lower()
                                                if uname == target:
                                                    if not saved_cid:
                                                        saved_cid = cid
                                                        self.plugin.set_setting("resolved_channel_id", cid)
                                                    left = bool(getattr(c, "left", True))
                                                    kicked = bool(getattr(c, "kicked", False))
                                                    if not left and not kicked:
                                                        return True
                        except Exception:
                            pass

                    # 4. Storage check (SQLite on disk)
                    if storage is not None:
                        if saved_cid:
                            try:
                                if storage.containsLocalDialog(JLong(-saved_cid)):
                                    c_sync = storage.getChatSync(JLong(saved_cid))
                                    if c_sync is not None:
                                        left = bool(getattr(c_sync, "left", True))
                                        kicked = bool(getattr(c_sync, "kicked", False))
                                        if not left and not kicked:
                                            return True
                                    else:
                                        return True
                            except Exception:
                                pass

                        try:
                            db = storage.getDatabase()
                            if db is not None:
                                if saved_cid:
                                    try:
                                        cur = db.queryFinalized("SELECT did FROM dialogs WHERE did = ?", [JLong(-saved_cid)])
                                        if cur is not None:
                                            has_row = bool(cur.next())
                                            cur.dispose()
                                            if has_row:
                                                return True
                                    except Exception:
                                        pass

                                pass
                        except Exception:
                            pass
                except Exception:
                    pass
        except Exception:
            pass
        return False

    def prepend_settings(self, original_items=None) -> list:
        from ui.settings import Header, Text, Divider

        if original_items and any(getattr(x, "text", "") == "MaxExteraPlugins" for x in original_items if type(x).__name__ == "Header"):
            return original_items

        links = self._get_links()
        buttons_config = links.get("buttons")

        author_items = []
        if isinstance(buttons_config, list):
            for btn in buttons_config:
                if not isinstance(btn, dict): continue
                raw_url = btn.get("url")
                if isinstance(raw_url, dict):
                    keys = [
                        getattr(self.plugin, "id", None),
                        globals().get("__id__", None),
                        globals().get("__name__", None),
                        self.plugin.__class__.__name__
                    ]
                    keys += [k.lower() for k in keys if isinstance(k, str)]
                    resolved_url = ""
                    for k in keys:
                        if k and k in raw_url:
                            resolved_url = str(raw_url[k] or "").strip()
                            if resolved_url:
                                break
                    url = resolved_url
                elif isinstance(raw_url, str):
                    url = raw_url.strip()
                else:
                    url = ""

                if not url: continue

                title_data = btn.get("title")
                if isinstance(title_data, dict):
                    title = title_data.get("ru" if self.is_ru() else "en") or title_data.get("en") or title_data.get("ru") or ""
                elif isinstance(title_data, str) and title_data:
                    title = title_data
                else:
                    title = btn.get("title_ru" if self.is_ru() else "title_en") or btn.get("title_ru") or btn.get("title_en") or ""

                if not title: continue
                icon = str(btn.get("icon") or "msg_channel").strip()

                def make_click(u):
                    return lambda v=None: self._open_url(u, v)

                author_items.append(Text(text=title, icon=icon, on_click=make_click(url)))
        else:
            for k, text_key, icon_name in [
                ("channel_url", "settings_channel", "msg_channel"),
                ("donate_url", "settings_donate", "msg_share"),
                ("bug_report_url", "settings_bug_report", "msg_help")
            ]:
                u = str(links.get(k) or "").strip()
                if u:
                    author_items.append(Text(text=self.tr(text_key), icon=icon_name, on_click=lambda v=None, target_u=u: self._open_url(target_u, v)))

        res = []
        if author_items:
            hdr = links.get("header") or "MaxExteraPlugins"
            if isinstance(hdr, dict):
                hdr_text = hdr.get("ru" if self.is_ru() else "en") or hdr.get("ru") or hdr.get("en") or "MaxExteraPlugins"
            else:
                hdr_text = str(hdr)
            res.append(Header(text=hdr_text))
            res.extend(author_items)
            res.append(Divider())

        if original_items:
            res.extend(original_items)
        return res

    def _dismiss_active_dialog(self):
        try:
            if self._active_dialog is not None:
                self._active_dialog.dismiss()
        except Exception:
            pass
        self._active_dialog = None

    def _is_dialog_active(self) -> bool:
        try:
            if self._active_dialog is not None:
                dlg = self._active_dialog.get_dialog() if hasattr(self._active_dialog, "get_dialog") else self._active_dialog
                return bool(dlg is not None and dlg.isShowing())
        except Exception:
            pass
        return False

    def _notify_subscribed(self):
        try:
            from ui.bulletin import BulletinHelper
            BulletinHelper.show_success(self.tr("sub_thank_you"))
        except Exception:
            pass

    def _check_initial_subscription_flow(self):
        def flow():
            try:
                if self._stopped or self.plugin.get_setting("never_show_sub_prompt", False):
                    return

                current_ver = str(getattr(self.plugin, "__version__", globals().get("__version__", "1.0.0")) or "1.0.0")
                last_prompted_ver = self.plugin.get_setting("last_prompted_version", None)

                # Only show on install (last_prompted_ver is None) or update (last_prompted_ver != current_ver)
                if last_prompted_ver is not None and str(last_prompted_ver) == current_ver:
                    return

                if self.is_subscribed():
                    self.plugin.set_setting("last_prompted_version", current_ver)
                    self.plugin.set_setting("was_subscribed", True)
                    return

                if not self._stopped:
                    self._show_subscription_prompt(current_ver)
            except Exception:
                pass
        from client_utils import run_on_queue, EXTERNAL_NETWORK_QUEUE
        run_on_queue(flow, EXTERNAL_NETWORK_QUEUE, 1500)

    @staticmethod
    def _to_jint(color: int) -> int:
        c = int(color) & 0xFFFFFFFF
        return c - 0x100000000 if c >= 0x80000000 else c

    @classmethod
    def _blend_argb(cls, c1: int, c2: int, ratio: float) -> int:
        u1 = int(c1) & 0xFFFFFFFF
        u2 = int(c2) & 0xFFFFFFFF
        inv = 1.0 - ratio
        r = int(((u1 >> 16) & 0xFF) * inv + ((u2 >> 16) & 0xFF) * ratio)
        g = int(((u1 >> 8) & 0xFF) * inv + ((u2 >> 8) & 0xFF) * ratio)
        b = int((u1 & 0xFF) * inv + (u2 & 0xFF) * ratio)
        r = max(0, min(255, r))
        g = max(0, min(255, g))
        b = max(0, min(255, b))
        return cls._to_jint(0xFF000000 | (r << 16) | (g << 8) | b)

    @classmethod
    def _with_alpha(cls, color: int, alpha: int) -> int:
        u = int(color) & 0x00FFFFFF
        a = max(0, min(255, int(alpha)))
        return cls._to_jint((a << 24) | u)

    @classmethod
    def _resolve_m3_palette(cls, ctx) -> dict:
        from android.os import Build
        from org.telegram.ui.ActionBar import Theme

        is_dark = False
        try:
            is_dark = bool(Theme.isCurrentThemeDark())
        except Exception:
            pass

        def sys_color(name: str, fallback: int) -> int:
            if ctx is not None and Build.VERSION.SDK_INT >= 31:
                try:
                    rid = ctx.getResources().getIdentifier(name, "color", "android")
                    if rid != 0:
                        return cls._to_jint(int(ctx.getColor(rid)))
                except Exception:
                    pass
            return cls._to_jint(fallback)

        if is_dark:
            n900 = sys_color("system_neutral1_900", 0xFF191C20)
            n800 = sys_color("system_neutral1_800", 0xFF2E3135)
            n1000 = sys_color("system_neutral1_1000", 0xFF0C0E12)
            n100 = sys_color("system_neutral1_100", 0xFFE2E2E9)
            nv200 = sys_color("system_neutral2_200", 0xFFC4C6D0)
            return {
                "surface": cls._blend_argb(n900, n1000, 0.55),
                "surfaceContainer": n900,
                "surfaceContainerHigh": cls._blend_argb(n900, n800, 0.45),
                "primary": sys_color("system_accent1_200", 0xFFB0C6FF),
                "onPrimary": sys_color("system_accent1_800", 0xFF002D6E),
                "primaryContainer": sys_color("system_accent1_700", 0xFF28437F),
                "onPrimaryContainer": sys_color("system_accent1_100", 0xFFD9E2FF),
                "secondaryContainer": sys_color("system_accent2_700", 0xFF3E4759),
                "onSecondaryContainer": sys_color("system_accent2_100", 0xFFDAE2F9),
                "onSurface": n100,
                "onSurfaceVariant": nv200,
            }
        else:
            n10 = sys_color("system_neutral1_10", 0xFFFBFBFF)
            n50 = sys_color("system_neutral1_50", 0xFFF0F1F8)
            n100 = sys_color("system_neutral1_100", 0xFFE3E5EE)
            n900 = sys_color("system_neutral1_900", 0xFF1A1B20)
            nv700 = sys_color("system_neutral2_700", 0xFF45464F)
            return {
                "surface": cls._blend_argb(n10, n50, 0.25),
                "surfaceContainer": n50,
                "surfaceContainerHigh": cls._blend_argb(n50, n100, 0.50),
                "primary": sys_color("system_accent1_600", 0xFF3E5AA9),
                "onPrimary": cls._to_jint(0xFFFFFFFF),
                "primaryContainer": sys_color("system_accent1_100", 0xFFD9E2FF),
                "onPrimaryContainer": sys_color("system_accent1_900", 0xFF001945),
                "secondaryContainer": sys_color("system_accent2_100", 0xFFDAE2F9),
                "onSecondaryContainer": sys_color("system_accent2_900", 0xFF131C2B),
                "onSurface": n900,
                "onSurfaceVariant": nv700,
            }

    @classmethod
    def _m3_shape(cls, bg_color: int, radius_dp: float):
        from android.graphics.drawable import GradientDrawable
        from org.telegram.messenger import AndroidUtilities
        gd = GradientDrawable()
        gd.setColor(cls._to_jint(bg_color))
        gd.setCornerRadius(float(AndroidUtilities.dp(radius_dp)))
        return gd

    @classmethod
    def _m3_ripple(cls, bg_color: int, ripple_color: int, radius_dp: float):
        from android.content.res import ColorStateList
        from android.graphics.drawable import GradientDrawable, RippleDrawable
        from org.telegram.messenger import AndroidUtilities
        r = float(AndroidUtilities.dp(radius_dp))
        content = GradientDrawable()
        content.setColor(cls._to_jint(bg_color))
        content.setCornerRadius(r)
        mask = GradientDrawable()
        mask.setColor(cls._to_jint(0xFFFFFFFF))
        mask.setCornerRadius(r)
        return RippleDrawable(ColorStateList.valueOf(cls._to_jint(ripple_color)), content, mask)

    def _create_card_content(self, act, title_text, message_text, pal=None):
        try:
            from android.widget import LinearLayout, TextView, ImageView, FrameLayout
            from android.view import Gravity
            from org.telegram.messenger import AndroidUtilities

            dp = AndroidUtilities.dp
            if pal is None:
                pal = self._resolve_m3_palette(act)

            layout = LinearLayout(act)
            layout.setOrientation(LinearLayout.VERTICAL)
            layout.setGravity(Gravity.CENTER_HORIZONTAL)
            layout.setPadding(dp(22), dp(22), dp(22), dp(10))

            sticker_drawable = None
            if self.icon_sticker:
                try:
                    import client_utils as _cu
                    _csd_fn = getattr(_cu, "create_sticker_drawable", None)
                    if callable(_csd_fn):
                        sticker_drawable = _csd_fn(self.icon_sticker, dp(108), dp(108))
                except Exception:
                    pass

            if sticker_drawable is not None:
                holder = FrameLayout(act)
                holder.setBackground(self._m3_shape(pal["surfaceContainerHigh"], 24))
                holder.setPadding(dp(14), dp(14), dp(14), dp(14))
                iv = ImageView(act)
                iv.setImageDrawable(sticker_drawable)
                holder.addView(iv, FrameLayout.LayoutParams(dp(108), dp(108), Gravity.CENTER))
                lp_h = LinearLayout.LayoutParams(-2, -2)
                lp_h.gravity = Gravity.CENTER_HORIZONTAL
                lp_h.bottomMargin = dp(16)
                layout.addView(holder, lp_h)

            if title_text:
                tt = TextView(act)
                tt.setText(title_text)
                tt.setTextSize(19.0)
                tt.setTypeface(AndroidUtilities.bold())
                tt.setTextColor(pal["onSurface"])
                tt.setGravity(Gravity.CENTER_HORIZONTAL)
                lp_t = LinearLayout.LayoutParams(-1, -2)
                lp_t.bottomMargin = dp(8)
                layout.addView(tt, lp_t)

            if message_text:
                mt = TextView(act)
                mt.setText(message_text)
                mt.setTextSize(14.5)
                mt.setTextColor(pal["onSurfaceVariant"])
                mt.setLineSpacing(float(dp(3)), 1.0)
                mt.setGravity(Gravity.CENTER_HORIZONTAL)
                lp_m = LinearLayout.LayoutParams(-1, -2)
                mt.setLayoutParams(lp_m)
                layout.addView(mt)

            return layout
        except Exception:
            return None

    def _show_subscription_prompt(self, current_ver: str):
        def show():
            try:
                if self._stopped or self._is_dialog_active(): return
                from client_utils import get_last_fragment
                frag = get_last_fragment()
                if not frag: return
                act = frag.getParentActivity()
                if not act: return

                links = self._get_links()
                url = links.get("channel_url", "https://t.me/MaxExteraPlugins")
                pal = self._resolve_m3_palette(act)

                from android.app import Dialog
                from android.graphics.drawable import ColorDrawable
                from android.view import Gravity, HapticFeedbackConstants, ViewGroup, Window
                from android.widget import FrameLayout, LinearLayout, TextView
                from org.telegram.messenger import AndroidUtilities

                dp = AndroidUtilities.dp
                dialog = Dialog(act)
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

                card = LinearLayout(act)
                card.setOrientation(LinearLayout.VERTICAL)
                card.setElevation(0.0)
                card.setBackground(self._m3_shape(pal["surfaceContainer"], 28))

                content = self._create_card_content(act, self.tr("install_card_title"), self.tr("install_card_msg"), pal)
                if content is not None:
                    card.addView(content, LinearLayout.LayoutParams(-1, -2))

                btns = LinearLayout(act)
                btns.setOrientation(LinearLayout.VERTICAL)
                btns.setPadding(dp(20), dp(12), dp(20), dp(20))

                def make_pill(label, bg_color, fg_color, on_tap, bottom_dp=8):
                    btn = TextView(act)
                    btn.setText(label)
                    btn.setAllCaps(False)
                    btn.setTextSize(14.0)
                    btn.setTypeface(AndroidUtilities.bold())
                    btn.setTextColor(fg_color)
                    btn.setGravity(Gravity.CENTER)
                    btn.setBackground(self._m3_ripple(bg_color, self._with_alpha(fg_color, 0x26), 999))
                    btn.setPadding(dp(20), dp(12), dp(20), dp(12))
                    btn.setClickable(True)
                    btn.setFocusable(True)
                    def _click(v):
                        try:
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        except Exception:
                            pass
                        on_tap()
                    try:
                        from android_utils import OnClickListener as _OCL
                        btn.setOnClickListener(_OCL(_click))
                    except Exception:
                        from java import dynamic_proxy
                        _ViewOCL = jclass("android.view.View$OnClickListener")
                        class _FallbackOCL(dynamic_proxy(_ViewOCL)):
                            def __init__(self, fn):
                                super().__init__()
                                self._fn = fn
                            def onClick(self, v):
                                self._fn(v)
                        btn.setOnClickListener(_FallbackOCL(_click))
                    lp = LinearLayout.LayoutParams(-1, -2)
                    lp.bottomMargin = dp(bottom_dp)
                    btns.addView(btn, lp)

                def on_open_channel():
                    self._dismiss_active_dialog()
                    self.plugin.set_setting("last_prompted_version", current_ver)
                    self._open_url(url)

                def on_remind_later():
                    self._dismiss_active_dialog()
                    self.plugin.set_setting("last_prompted_version", current_ver)

                def on_never_show():
                    self._dismiss_active_dialog()
                    self.plugin.set_setting("never_show_sub_prompt", True)
                    self.plugin.set_setting("last_prompted_version", current_ver)

                make_pill(self.tr("open_channel_btn"), pal["primary"], pal["onPrimary"], on_open_channel, 8)
                make_pill(self.tr("remind_later_btn"), pal["secondaryContainer"], pal["onSecondaryContainer"], on_remind_later, 8)
                make_pill(self.tr("never_show_btn"), pal["surfaceContainerHigh"], pal["onSurfaceVariant"], on_never_show, 0)

                card.addView(btns, LinearLayout.LayoutParams(-1, -2))

                wrapper = FrameLayout(act)
                wrapper.setPadding(dp(20), dp(20), dp(20), dp(20))
                wrapper.addView(card, FrameLayout.LayoutParams(-1, -2))

                dialog.setContentView(wrapper)
                dialog.setCanceledOnTouchOutside(True)
                win = dialog.getWindow()
                if win is not None:
                    win.setBackgroundDrawable(ColorDrawable(0))
                    win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

                self._active_dialog = dialog
                dialog.show()
                self.plugin.set_setting("last_prompted_version", current_ver)
            except Exception:
                pass
        from android_utils import run_on_ui_thread
        run_on_ui_thread(show)

class GroupChannelsTabPlugin(BasePlugin):

    def on_app_event(self, event_type):
        if hasattr(self, "_author_helper"):
            self._author_helper.on_event(event_type)

    def __init__(self):
        super().__init__()
        self._bridge = None

    def _lang(self):
        try:
            idx = int(self.get_setting("language", 0))
        except (ValueError, TypeError):
            idx = 0
        if idx < 0 or idx >= len(LANG_CODES):
            idx = 0
        return LANG_CODES[idx]

    def _t(self, key, **kwargs):
        lang = self._lang()
        text = STRINGS.get(lang, STRINGS["ru"]).get(key)
        if text is None:
            text = STRINGS["en"].get(key, key)
        if kwargs:
            try:
                return text.format(**kwargs)
            except Exception:
                return text
        return text

    def _get_history_limit(self):
        raw = self.get_setting("history_limit", str(DEFAULT_HISTORY_LIMIT))
        try:
            val = int(str(raw).strip())
        except (ValueError, TypeError):
            return DEFAULT_HISTORY_LIMIT
        if val < 1:
            return DEFAULT_HISTORY_LIMIT
        if val > MAX_HISTORY_LIMIT:
            return MAX_HISTORY_LIMIT
        return val

    def _push_settings(self):
        if not self._bridge:
            return
        try:
            payload = json.dumps({
                "lang": self._lang(),
                "load_from_history": bool(self.get_setting("load_from_history", True)),
                "only_if_hidden": bool(self.get_setting("only_if_hidden", False)),
                "history_limit": int(self._get_history_limit()),
            })
            self._bridge.call("applySettings", payload)
        except Exception:
            pass

    def on_plugin_load(self):
        self._unloaded = False
        self._author_helper = AuthorChannelHelper(self, icon_sticker=globals().get("__icon__", "MaxExteraPluginsStickers/1"))
        self._author_helper.on_load()

        def _bg_load():
            if getattr(self, "_unloaded", False):
                return
            try:
                bridge = DexBridge()
                bridge.load()
                if getattr(self, "_unloaded", False):
                    bridge.unload()
                    return
                self._bridge = bridge
                self._push_settings()
            except Exception as e:
                self.log("participants_channels load error: " + str(e))

        threading.Thread(target=_bg_load, daemon=True, name="PC-init").start()

    def on_plugin_unload(self):
        self._unloaded = True
        if hasattr(self, "_author_helper"):
            self._author_helper.on_unload()
        try:
            if self._bridge:
                self._bridge.unload()
                self._bridge = None
        except Exception:
            pass

    def _open_url_internal(self, url):
        def handler(view):
            try:
                Browser = jclass("org.telegram.messenger.browser.Browser")
                ctx = view.getContext()
                uri = jclass("android.net.Uri").parse(url)
                Browser.openUrl(ctx, uri, True, False, None)
            except Exception:
                pass
        return handler

    def _on_setting_changed(self, val=None):
        self._push_settings()

    def _on_language_change(self, new_index):
        try:
            self.set_setting("language", int(new_index), reload_settings=True)
            self._push_settings()
        except Exception:
            pass

    def create_settings(self):
        try:
            items = self._inner_create_settings()
        except Exception:
            items = []
        if hasattr(self, '_author_helper'):
            return self._author_helper.prepend_settings(items)
        return items

    def _inner_create_settings(self):
        return [
            Header(text=self._t("localization")),
            Selector(
                key="language",
                text=self._t("language"),
                default=0,
                items=LANG_ITEMS,
                icon="msg_translate",
                on_change=self._on_language_change,
            ),
            Divider(),
            Header(text=self._t("info")),
            Text(
                text=self._t("author_channel"),
                icon="msg_channel",
                on_click=self._open_url_internal("https://t.me/MaxExteraPlugins"),
            ),
            Text(
                text=self._t("documentation"),
                icon="msg_link",
                on_click=self._open_url_internal("https://telegra.ph/Dokumentaciya-k-plaginu-Kanaly-uchastnikov-chata-07-01"),
            ),
            Divider(),
            Header(text=self._t("settings")),
            Switch(
                key="load_from_history",
                text=self._t("load_from_history"),
                subtext=self._t("load_from_history_sub"),
                default=True,
                on_change=self._on_setting_changed,
            ),
            Switch(
                key="only_if_hidden",
                text=self._t("only_if_hidden"),
                subtext=self._t("only_if_hidden_sub"),
                default=False,
                on_change=self._on_setting_changed,
            ),
            Input(
                key="history_limit",
                text=self._t("history_limit"),
                subtext=self._t("history_limit_sub"),
                default=str(DEFAULT_HISTORY_LIMIT),
                icon="msg_edit",
                on_change=self._on_setting_changed,
            ),
        ]

# __DEX_BEGIN__
# PLACEHOLDER
# __DEX_END__
