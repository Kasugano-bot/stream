package io.github.kasuganobot.stream.ui.webview

import io.github.kasuganobot.stream.core.model.DanmakuSendResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Locale

/**
 * Pure Kotlin IPC constants, resource blocker, JS injection scripts, and response classifier
 * for [DouyinSilentChatService] (`android:process=":login"`) and [DouyinSilentChatClient].
 *
 * Kept free of `android.webkit.*` runtime dependencies so every rule and state transition is
 * covered by fast JVM unit tests.
 */
internal object DouyinSilentChatProtocol {
    const val MSG_SEND_DANMAKU = 1
    const val MSG_CLOSE_SESSION = 2
    const val MSG_WARM_ROOM = 3
    const val MSG_SEND_RESULT = 101

    const val KEY_REQUEST_ID = "req_id"
    const val KEY_WEB_RID = "web_rid"
    const val KEY_COOKIE = "cookie"
    const val KEY_DANMAKU_TEXT = "danmaku_text"

    const val KEY_RESULT_STATUS = "result_status"
    const val KEY_RESULT_MESSAGE = "result_message"
    const val KEY_RESULT_MSG_ID = "result_msg_id"
    const val KEY_UPDATED_COOKIE = "updated_cookie"

    const val STATUS_SENT = "sent"
    const val STATUS_AUTH_EXPIRED = "auth_expired"
    const val STATUS_RATE_LIMITED = "rate_limited"
    const val STATUS_CAPTCHA_REQUIRED = "captcha_required"
    const val STATUS_REJECTED = "rejected"
    const val STATUS_UNCONFIRMED = "unconfirmed"
    const val STATUS_ERROR = "error"

    const val JS_BRIDGE_NAME = "PureStreamSilentDouyinBridge"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val BLOCKED_EXTENSIONS = listOf(
        // Video / audio streams
        ".flv", ".m3u8", ".ts", ".m4s", ".mp4", ".aac", ".m4a", ".webm", ".mp3", ".ogg", ".wav",
        // Images & heavy gift animations (zero visual output in silent headless mode)
        ".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".ico", ".avif", ".heic", ".heif",
        ".svga", ".pag", ".lottie",
        // Web fonts
        ".woff", ".woff2", ".ttf", ".otf", ".eot"
    )

    private val ESSENTIAL_PATH_TOKENS = listOf(
        "/webcast/",
        "/aweme/",
        "/passport/",
        "/user/",
        "secsdk",
        "mssdk",
        "webmssdk",
        "bdms",
        "ttwid",
        "frontier",
        "verify",
        "captcha"
    )

    private val AUTH_EXPIRED_CODES = setOf(8, 10008, 10011, 20003)
    private val RATE_LIMIT_CODES = setOf(20016, 4000010, 4000011)

    private val LOGIN_WALL_REGEX =
        Regex("需先登录|请先登录|登录后(?:才能|即可)|未登录|登录状态已失效|登录已失效")
    private val CAPTCHA_REGEX =
        Regex("完成验证|安全验证|验证码|滑块|人机验证")
    private val RATE_LIMIT_REGEX =
        Regex("频繁|太快|稍后再试|冷却|刷屏")

    data class ClassifiedJsOutcome(
        val status: String,
        val message: String,
        val msgId: String = ""
    )

    data class SilentChatReply(
        val status: String,
        val message: String,
        val msgId: String = "",
        val updatedCookie: String = ""
    ) {
        fun toDanmakuSendResult(): DanmakuSendResult = when (status) {
            STATUS_SENT -> DanmakuSendResult.Success(serverMessageId = msgId)
            STATUS_AUTH_EXPIRED -> DanmakuSendResult.AuthExpired(
                message.ifBlank { "抖音登录状态已失效，请重新登录" }
            )
            STATUS_RATE_LIMITED -> DanmakuSendResult.RateLimited(
                message = message.ifBlank { "发言过于频繁，请稍后再试" },
                retryAfterMs = 5_000L
            )
            STATUS_CAPTCHA_REQUIRED -> DanmakuSendResult.Rejected(
                message = message.ifBlank { "抖音需要完成安全验证后才能发言" },
                requiresManualVerification = true
            )
            STATUS_REJECTED -> DanmakuSendResult.Rejected(
                message = message.ifBlank { "抖音弹幕发送被拒绝" }
            )
            STATUS_UNCONFIRMED -> DanmakuSendResult.NetworkError(
                message.ifBlank { "未收到抖音服务端确认，请先查看聊天区，勿连续重发" }
            )
            else -> DanmakuSendResult.NetworkError(
                message.ifBlank { "抖音后台发送通道异常，请稍后重试" }
            )
        }
    }

    /**
     * Blocks video/audio streams, images, gift animations, and fonts inside the headless
     * `:login` WebView so zero media bandwidth, zero audio focus, and minimal RAM are consumed,
     * while preserving HTML, JS, CSS, anti-bot SDKs, and `/webcast/...` chat APIs.
     */
    fun shouldBlockSilentResource(
        host: String,
        path: String,
        acceptHeader: String? = null
    ): Boolean {
        val lowerHost = host.lowercase(Locale.US)
        val lowerPath = path.lowercase(Locale.US)

        if (ESSENTIAL_PATH_TOKENS.any { lowerPath.contains(it) }) {
            return false
        }

        if (lowerHost.startsWith("pull-flv") ||
            lowerHost.startsWith("pull-hls") ||
            lowerHost.startsWith("pull-cmaf") ||
            lowerHost.startsWith("pull-rtmp") ||
            lowerHost.contains(".pull-flv") ||
            lowerHost.contains(".pull-hls") ||
            (lowerHost.startsWith("pull-") &&
                (lowerHost.contains("douyin") ||
                    lowerHost.contains("byte") ||
                    lowerHost.contains("snssdk") ||
                    lowerHost.contains("amemv")))
        ) {
            return true
        }

        if (BLOCKED_EXTENSIONS.any { lowerPath.endsWith(it) }) {
            return true
        }

        val lowerAccept = acceptHeader?.trim()?.lowercase(Locale.US).orEmpty()
        if (lowerAccept.isNotEmpty() &&
            !lowerAccept.contains("text/html") &&
            !lowerAccept.contains("application/json") &&
            !lowerAccept.contains("javascript") &&
            !lowerAccept.contains("text/css")
        ) {
            if (lowerAccept.startsWith("image/") ||
                lowerAccept.startsWith("font/") ||
                lowerAccept.startsWith("video/") ||
                lowerAccept.startsWith("audio/")
            ) {
                return true
            }
        }

        return false
    }

    /**
     * Classifies the JSON payload returned by [buildSendScript] into a strongly typed outcome.
     */
    fun classifyJsSendPayload(rawJson: String): ClassifiedJsOutcome {
        val obj = runCatching {
            json.parseToJsonElement(rawJson) as? JsonObject
        }.getOrNull()
            ?: return ClassifiedJsOutcome(
                status = STATUS_UNCONFIRMED,
                message = "未收到抖音服务端确认，请先查看聊天区，勿连续重发"
            )

        val state = (obj["state"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val code = (obj["code"] as? JsonPrimitive)?.intOrNull
        val message = (obj["message"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val hint = (obj["hint"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val msgId = (obj["messageID"] as? JsonPrimitive)?.contentOrNull.orEmpty().trim()
        val combinedText = listOf(message, hint).filter { it.isNotEmpty() }.joinToString(" ")

        return when (state) {
            "sent" -> ClassifiedJsOutcome(
                status = STATUS_SENT,
                message = "",
                msgId = msgId
            )

            "auth_expired" -> ClassifiedJsOutcome(
                status = STATUS_AUTH_EXPIRED,
                message = message.ifBlank { "抖音登录状态已失效，请重新登录" }
            )

            "captcha_required" -> ClassifiedJsOutcome(
                status = STATUS_CAPTCHA_REQUIRED,
                message = message.ifBlank { hint.ifBlank { "抖音需要完成安全验证后才能发言" } }
            )

            "rate_limited" -> ClassifiedJsOutcome(
                status = STATUS_RATE_LIMITED,
                message = message.ifBlank { "发言过于频繁，请稍后再试" }
            )

            "rejected" -> when {
                (code != null && code in AUTH_EXPIRED_CODES) ||
                    LOGIN_WALL_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_AUTH_EXPIRED,
                        message = message.ifBlank { "抖音登录状态已失效，请重新登录" }
                    )

                CAPTCHA_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_CAPTCHA_REQUIRED,
                        message = message.ifBlank { hint.ifBlank { "抖音需要完成安全验证后才能发言" } }
                    )

                (code != null && code in RATE_LIMIT_CODES) ||
                    RATE_LIMIT_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_RATE_LIMITED,
                        message = message.ifBlank { "发言过于频繁，请稍后再试" }
                    )

                else -> ClassifiedJsOutcome(
                    status = STATUS_REJECTED,
                    message = message.ifBlank {
                        hint.ifBlank {
                            if (code != null) "抖音弹幕发送被拒绝 ($code)" else "抖音弹幕发送被拒绝"
                        }
                    }
                )
            }

            "disabled", "limited" -> when {
                LOGIN_WALL_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_AUTH_EXPIRED,
                        message = "抖音登录状态已失效，请重新登录"
                    )

                CAPTCHA_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_CAPTCHA_REQUIRED,
                        message = hint.ifBlank { "抖音需要完成安全验证后才能发言" }
                    )

                else -> ClassifiedJsOutcome(
                    status = STATUS_REJECTED,
                    message = hint.ifBlank { message.ifBlank { "当前直播间暂不能发言" } }
                )
            }

            "unconfirmed" -> when {
                LOGIN_WALL_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_AUTH_EXPIRED,
                        message = "抖音登录状态已失效，请重新登录"
                    )

                CAPTCHA_REGEX.containsMatchIn(combinedText) ->
                    ClassifiedJsOutcome(
                        status = STATUS_CAPTCHA_REQUIRED,
                        message = hint.ifBlank { "抖音需要完成安全验证后才能发言" }
                    )

                else -> ClassifiedJsOutcome(
                    status = STATUS_UNCONFIRMED,
                    message = message.ifBlank { "未收到抖音服务端确认，请先查看聊天区，勿连续重发" }
                )
            }

            else -> ClassifiedJsOutcome(
                status = STATUS_ERROR,
                message = message.ifBlank { hint.ifBlank { "抖音弹幕未能提交，请稍后重试" } }
            )
        }
    }

    /**
     * Neutralizes HTML5 `<video>` / `<audio>` playback inside the headless WebView so it
     * never competes for AudioFocus, hardware video decoders, or media bandwidth.
     */
    val NO_MEDIA_JS: String = """
        (function() {
          try {
            if (window.__psNoMediaInstalled) return;
            window.__psNoMediaInstalled = true;
            var P = HTMLMediaElement && HTMLMediaElement.prototype;
            if (P) {
              P.play = function() {
                try { this.muted = true; this.pause(); } catch (e) {}
                return Promise.resolve();
              };
            }
            var kill = function() {
              try {
                var nodes = document.querySelectorAll('video,audio');
                for (var i = 0; i < nodes.length; i++) {
                  var v = nodes[i];
                  try {
                    v.muted = true;
                    v.pause();
                    v.removeAttribute('src');
                    if (typeof v.load === 'function') v.load();
                  } catch (e) {}
                }
              } catch (e) {}
            };
            if (document.readyState === 'loading') {
              document.addEventListener('DOMContentLoaded', kill, { once: true });
            } else {
              kill();
            }
            if (typeof MutationObserver === 'function' && document.documentElement) {
              new MutationObserver(kill).observe(document.documentElement, { childList: true, subtree: true });
            }
            var triggerHydration = function() {
              try {
                if (document.querySelectorAll('deferred-script').length > 0 &&
                    typeof window.__pace_load_deferred_scripts === 'function') {
                  window.__pace_load_deferred_scripts();
                }
                if (typeof window.startHydration === 'function') {
                  window.startHydration();
                }
              } catch (e) {}
            };
            if (document.readyState === 'loading') {
              document.addEventListener('DOMContentLoaded', triggerHydration, { once: true });
            } else {
              triggerHydration();
            }
          } catch (e) {}
        })();
    """.trimIndent()

    private const val FIND_CHAT_BOX_FN_JS = """
        var findChatBox = function() {
          var selectors = [
            '[data-e2e="live-chatting"] [contenteditable="true"]',
            '[data-e2e="live-chatting"] textarea',
            '[data-e2e="chat-input"] [contenteditable="true"]',
            '[data-e2e="chat-input"] textarea',
            '.webcast-chatroom___textarea [contenteditable="true"]',
            '.webcast-chatroom___textarea textarea',
            '[class*="chatroom"] [contenteditable="true"]',
            '[class*="chatroom"] textarea',
            'div[contenteditable="true"][data-slate-editor="true"]',
            'div[contenteditable="true"][role="textbox"]',
            'textarea[placeholder*="聊"]',
            'textarea[placeholder*="弹幕"]',
            'textarea',
            '[contenteditable="true"]'
          ];
          for (var i = 0; i < selectors.length; i++) {
            var list = document.querySelectorAll(selectors[i]);
            for (var j = 0; j < list.length; j++) {
              var el = list[j];
              if (!el) continue;
              if (el.closest && (el.closest('header') || el.closest('nav'))) continue;
              var ph = (el.getAttribute && (el.getAttribute('placeholder') || el.getAttribute('aria-label'))) || '';
              if (/搜索/.test(ph)) continue;
              return el;
            }
          }
          return null;
        };
    """

    /**
     * Probes whether the live chat composer is mounted and editable, or whether Douyin is
     * showing a login wall, security verification challenge, or room mute/limit notice.
     */
    val COMPOSER_STATE_JS: String = """
        (function() {
          try {
            if (document.querySelectorAll('deferred-script').length > 0 &&
                typeof window.__pace_load_deferred_scripts === 'function') {
              window.__pace_load_deferred_scripts();
            }
            if (window.__pace_start_hydration && typeof window.startHydration === 'function') {
              window.startHydration();
            }
            $FIND_CHAT_BOX_FN_JS
            var text = (document.body && document.body.innerText) || '';
            var verifyMatch = text.match(/(?:完成验证|安全验证|验证码|滑块)[^\n]{0,12}/);
            if (verifyMatch) {
              return JSON.stringify({ ready: false, wall: 'captcha', note: verifyMatch[0] });
            }
            var box = findChatBox();
            if (box && !box.disabled && !box.readOnly && box.getAttribute('aria-disabled') !== 'true') {
              return JSON.stringify({ ready: true });
            }
            if (/需先登录|请先登录|登录后(?:才能|即可)/.test(text)) {
              return JSON.stringify({ ready: false, wall: 'login' });
            }
            var limit = text.match(/(?:已被?禁言|评论(?:已)?关闭|无法发言|发言已关闭)[^\n]{0,14}/);
            if (limit) {
              return JSON.stringify({ ready: false, wall: 'limited', note: limit[0] });
            }
            return JSON.stringify({ ready: false });
          } catch (e) {
            return JSON.stringify({ ready: false, err: String(e) });
          }
        })();
    """.trimIndent()

    /**
     * Builds the async JS snippet that hooks `/webcast/room/chat` (both XHR and fetch), inserts
     * [danmakuText] through the official editor transaction (verified before submitting), triggers
     * Douyin's own signed submit path, and reports the confirmed JSON result back through
     * `window.<bridgeName>.onSendResult(requestId, jsonStr)`.
     *
     * Never retries automatically if the result is `unconfirmed` (to avoid double-posting).
     */
    fun buildSendScript(
        requestId: Long,
        danmakuText: String,
        bridgeName: String = JS_BRIDGE_NAME
    ): String {
        val quotedText = JsonPrimitive(danmakuText).toString()
        return """
            (async function() {
              var reqId = $requestId;
              var report = function(payload) {
                try {
                  var bridge = window.$bridgeName;
                  if (bridge && typeof bridge.onSendResult === 'function') {
                    bridge.onSendResult(reqId, JSON.stringify(payload));
                  }
                } catch (e) {}
              };
              try {
                $FIND_CHAT_BOX_FN_JS
                var hint = function() {
                  try {
                    var t = (document.body && document.body.innerText) || '';
                    var m = t.match(/(?:需先登录|请先登录|登录后(?:才能|即可)发言|已被?禁言|评论(?:已)?关闭|完成验证|安全验证|验证码|滑块)[^\n]{0,12}/);
                    return m ? m[0] : null;
                  } catch (e) {
                    return null;
                  }
                };
                var fail = function(state, message) {
                  report({ state: state, message: message, hint: hint() });
                };
                var text = $quotedText;
                var box = findChatBox();
                if (!box) {
                  fail('loading', '抖音评论区尚未就绪，请稍后重试');
                  return;
                }
                if (box.disabled || box.readOnly || box.getAttribute('aria-disabled') === 'true') {
                  fail('disabled', '当前直播间暂不能发言');
                  return;
                }
                if (window.__psLiveSending) {
                  fail('busy', '上一条弹幕仍在确认中，请勿重复提交');
                  return;
                }
                window.__psLiveSending = true;

                var resolveAck;
                var finished = false;
                var ack = new Promise(function(resolve) { resolveAck = resolve; });
                var finish = function(result) {
                  if (!finished) {
                    finished = true;
                    resolveAck(result);
                  }
                };
                var isChat = function(url) {
                  try {
                    return new URL(String(url || ''), location.href).pathname.replace(/\/$/, '') === '/webcast/room/chat';
                  } catch (e) {
                    return String(url || '').indexOf('/webcast/room/chat') >= 0;
                  }
                };
                var capture = function(url, http, body) {
                  if (!isChat(url)) return;
                  if (http === 401 || http === 403) {
                    finish({ state: 'auth_expired', code: http, message: '抖音登录态已失效 (HTTP ' + http + ')' });
                    return;
                  }
                  var d;
                  try { d = JSON.parse(body || '{}'); } catch (e) { return; }
                  var data = d.data || {};
                  var messageID = data.msg_id_str || data.msg_id || data.id || '';
                  if (http === 200 && d.status_code === 0 && (messageID || Object.keys(data).length > 0)) {
                    finish({ state: 'sent', code: 0, messageID: String(messageID) });
                  } else if (typeof d.status_code === 'number' && d.status_code !== 0) {
                    finish({
                      state: 'rejected',
                      code: d.status_code,
                      message: data.prompts || data.message || d.status_msg || '抖音拒绝了本次发言',
                      hint: hint()
                    });
                  }
                };

                var oldOpen = XMLHttpRequest.prototype.open;
                var oldSend = XMLHttpRequest.prototype.send;
                var oldFetch = window.fetch;

                var observeOpen = function(method, url) {
                  this.__psUrl = String(url || '');
                  return oldOpen.apply(this, arguments);
                };
                var observeSend = function() {
                  var xhr = this;
                  xhr.addEventListener('load', function() {
                    try { capture(xhr.responseURL || xhr.__psUrl, xhr.status, xhr.responseText); } catch (e) {}
                  }, { once: true });
                  return oldSend.apply(this, arguments);
                };
                var observeFetch = async function(input, init) {
                  var reqUrl = typeof input === 'string' ? input : (input && input.url) || '';
                  var r = await oldFetch.apply(this, arguments);
                  var finalUrl = r.url || reqUrl;
                  if (isChat(finalUrl)) {
                    try { capture(finalUrl, r.status, await r.clone().text()); } catch (e) {}
                  }
                  return r;
                };

                XMLHttpRequest.prototype.open = observeOpen;
                XMLHttpRequest.prototype.send = observeSend;
                if (typeof oldFetch === 'function') {
                  window.fetch = observeFetch;
                }

                var timer = setTimeout(function() {
                  finish({
                    state: 'unconfirmed',
                    message: '未收到抖音服务端确认，请先查看聊天区，勿连续重发',
                    hint: hint()
                  });
                }, 10000);

                var plain = function(s) {
                  return String(s || '').replace(/\u200b/g, '').replace(/\[[^\[\]]{1,12}\]/g, '').replace(/\s+/g, '');
                };

                try {
                  box.focus();
                  if (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') {
                    var proto = box.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                    var desc = Object.getOwnPropertyDescriptor(proto, 'value');
                    if (desc && desc.set) {
                      desc.set.call(box, text);
                    } else {
                      box.value = text;
                    }
                    box.dispatchEvent(new InputEvent('input', { bubbles: true, data: text, inputType: 'insertText' }));
                    box.dispatchEvent(new Event('change', { bubbles: true }));
                  } else {
                    var range = document.createRange();
                    range.selectNodeContents(box);
                    var selection = window.getSelection();
                    if (selection) {
                      selection.removeAllRanges();
                      selection.addRange(range);
                    }
                    var inserted = false;
                    try { inserted = document.execCommand('insertText', false, text); } catch (e) { inserted = false; }
                    if (!inserted) {
                      try {
                        box.dispatchEvent(new InputEvent('beforeinput', {
                          bubbles: true,
                          cancelable: true,
                          composed: true,
                          inputType: 'insertText',
                          data: text
                        }));
                      } catch (e) {}
                    }
                  }

                  await new Promise(function(resolve) { setTimeout(resolve, 280); });
                  var actual = (box.tagName === 'TEXTAREA' || box.tagName === 'INPUT') ? (box.value || '') : (box.innerText || box.textContent || '');
                  if (plain(actual) !== plain(text)) {
                    // One clean fallback via beforeinput for headless Slate editors where execCommand is ignored
                    if (box.tagName !== 'TEXTAREA' && box.tagName !== 'INPUT') {
                      try {
                        box.focus();
                        var r2 = document.createRange();
                        r2.selectNodeContents(box);
                        var sel2 = window.getSelection();
                        if (sel2) { sel2.removeAllRanges(); sel2.addRange(r2); }
                        box.dispatchEvent(new InputEvent('beforeinput', {
                          bubbles: true,
                          cancelable: true,
                          composed: true,
                          inputType: 'insertText',
                          data: text
                        }));
                        await new Promise(function(resolve) { setTimeout(resolve, 220); });
                        actual = box.innerText || box.textContent || '';
                      } catch (e) {}
                    }
                  }
                  if (plain(actual) !== plain(text)) {
                    fail('compose-error', '抖音聊天输入框未接受内容，请重试');
                    return;
                  }

                  var candidates = Array.prototype.slice.call(
                    document.querySelectorAll('[data-e2e="chat-send-btn"], [class*="send"], button')
                  );
                  var button = null;
                  for (var k = 0; k < candidates.length; k++) {
                    var b = candidates[k];
                    var txt = (b.innerText || '').trim();
                    var cls = String(b.className || '');
                    if (/^发送$/.test(txt) || /send-btn|sendBtn|send_btn|chat-send/i.test(cls)) {
                      button = b;
                      break;
                    }
                  }

                  if (button && box.getAttribute('data-slate-editor') !== 'true') {
                    if (button.disabled || button.getAttribute('aria-disabled') === 'true') {
                      fail('disabled', '当前直播间暂不能发言');
                      return;
                    }
                    button.click();
                  } else {
                    var evTypes = ['keydown', 'keypress', 'keyup'];
                    for (var tIdx = 0; tIdx < evTypes.length; tIdx++) {
                      box.dispatchEvent(new KeyboardEvent(evTypes[tIdx], {
                        key: 'Enter',
                        code: 'Enter',
                        keyCode: 13,
                        which: 13,
                        charCode: 13,
                        bubbles: true,
                        cancelable: true,
                        composed: true
                      }));
                    }
                  }

                  var finalResult = await ack;
                  report(finalResult);
                } finally {
                  clearTimeout(timer);
                  if (XMLHttpRequest.prototype.open === observeOpen) XMLHttpRequest.prototype.open = oldOpen;
                  if (XMLHttpRequest.prototype.send === observeSend) XMLHttpRequest.prototype.send = oldSend;
                  if (window.fetch === observeFetch) window.fetch = oldFetch;
                  window.__psLiveSending = false;
                }
              } catch (err) {
                window.__psLiveSending = false;
                report({ state: 'error', message: '后台网页执行异常: ' + String(err) });
              }
            })();
        """.trimIndent()
    }
}
