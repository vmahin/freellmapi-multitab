package com.freellmapi.multitab

import org.json.JSONObject

/**
 * Web Notifications polyfill injected into every `http(s)` page.
 *
 * Standard Android WebView has no `window.Notification`,
 * `ServiceWorkerRegistration.showNotification`, or FCM-backed `PushManager`, so
 * this script installs a spec-faithful surface backed by the `AndroidNotify`
 * `@JavascriptInterface` bridge. The script is idempotent
 * (`window.__freellmNotifyInstalled`).
 *
 * Security: `@JavascriptInterface` objects are reachable from every frame in a
 * WebView. Each tab's bridge requires a random per-tab token that is only
 * embedded in this main-frame script (via `evaluateJavascript`), so a
 * cross-origin iframe cannot read it (same-origin policy) and cannot call the
 * bridge. Without `androidx.webkit` there is no `sourceOrigin`, so the native
 * side attributes calls to the tab's main-frame origin; the token keeps
 * untrusted iframes out of that path.
 */
object NotificationScripts {

    private val SCRIPT = """
(function() {
  if (window.top !== window) return;
  if (window.__freellmNotifyInstalled) return;
  window.__freellmNotifyInstalled = true;

  var TOKEN = __FRELLM_NOTIFY_TOKEN__;

  function bridge() {
    try { return window.AndroidNotify || null; } catch (e) { return null; }
  }

  // JS session id sent with bridge calls; harmless page-load marker.
  var notifySession = (window.__freellmNotifySession = 'n' + Date.now().toString(36) + Math.random().toString(36).slice(2));

  function nativePermission() {
    var b = bridge();
    if (!b || typeof b.getPermissionState !== 'function') return 'default';
    try {
      var s = String(b.getPermissionState(TOKEN));
      return (s === 'granted' || s === 'denied') ? s : 'default';
    } catch (e) { return 'default'; }
  }

  // --- live permission state (re-read on every access) ---
  function syncPermission() {
    return nativePermission();
  }

  // --- requestPermission ---
  var pendingRequests = {};
  var requestSeq = 0;
  window.__freellmNotifyResolvePermission = function(requestId, state) {
    var entry = pendingRequests[requestId];
    if (!entry) {
      try { console.warn('[FreeLLMNotify] resolvePermission: unknown requestId', requestId, 'state', state); } catch (e) {}
      return;
    }
    delete pendingRequests[requestId];
    var result = (state === 'granted' || state === 'denied') ? state : 'default';
    try { console.info('[FreeLLMNotify] requestPermission resolved', requestId, result); } catch (e) {}
    try { if (typeof entry.callback === 'function') entry.callback(result); } catch (e) {}
    try { entry.resolve(result); } catch (e) {}
  };

  // --- notification instances ---
  var instances = {};
  var instanceSeq = 0;
  var MAX_EVENTS = 32;

  function notifyInstanceEvent(clientId, eventType) {
    var rec = instances[clientId];
    if (!rec) return;
    var ev;
    try {
      ev = new Event(eventType);
    } catch (e) {
      ev = { type: eventType };
    }
    var prop = 'on' + eventType;
    if (typeof rec[prop] === 'function') {
      try { rec[prop].call(rec, ev); } catch (e) {}
    }
    rec.dispatchEvent(ev);
    if (eventType === 'close' || eventType === 'error') {
      if (rec.__expireTimer) clearTimeout(rec.__expireTimer);
      rec.__expireTimer = setTimeout(function() { delete instances[clientId]; }, 30000);
    }
  }
  window.__freellmNotifyEvent = function(clientId, eventType) {
    notifyInstanceEvent(clientId, String(eventType || 'error'));
  };

  function NotificationCtor(title, options) {
    if (!(this instanceof NotificationCtor)) {
      throw new TypeError("Failed to construct 'Notification': Please use the 'new' operator");
    }
    options = options || {};
    this.title = String(title === undefined ? '' : title);
    this.body = options.body !== undefined ? String(options.body) : '';
    this.icon = options.icon !== undefined ? String(options.icon) : '';
    this.badge = options.badge !== undefined ? String(options.badge) : '';
    this.tag = options.tag !== undefined ? String(options.tag) : '';
    this.silent = !!options.silent;
    this.requireInteraction = !!options.requireInteraction;
    this.renotify = !!options.renotify;
    this.dir = options.dir !== undefined ? String(options.dir) : 'auto';
    this.lang = options.lang !== undefined ? String(options.lang) : '';
    this.data = options.data !== undefined ? options.data : null;
    this.onclick = null;
    this.onshow = null;
    this.onclose = null;
    this.onerror = null;
    this.__listeners = {};
    this.__closed = false;
    this.__clientId = 'c' + (++instanceSeq) + '-' + Date.now().toString(36) + Math.random().toString(36).slice(2);
    instances[this.__clientId] = this;

    var state = syncPermission();
    if (state !== 'granted') {
      var self = this;
      // Spec: still construct the object, but dispatch error asynchronously.
      setTimeout(function() {
        if (!self.__closed) notifyInstanceEvent(self.__clientId, 'error');
      }, 0);
      return;
    }
    var payload = {
      title: this.title,
      body: this.body,
      icon: this.icon,
      badge: this.badge,
      tag: this.tag,
      silent: this.silent,
      requireInteraction: this.requireInteraction,
      renotify: this.renotify,
      dir: this.dir,
      lang: this.lang,
      data: this.data,
      sessionId: notifySession
    };
    var ok = false;
    try {
      var b = bridge();
      ok = !!(b && typeof b.showNotification === 'function' &&
        b.showNotification(TOKEN, this.__clientId, JSON.stringify(payload), notifySession));
    } catch (e) { ok = false; }
    if (!ok) {
      var self2 = this;
      setTimeout(function() {
        if (!self2.__closed) notifyInstanceEvent(self2.__clientId, 'error');
      }, 0);
    }
  }

  NotificationCtor.prototype.addEventListener = function(type, listener) {
    if (typeof listener !== 'function') return;
    var arr = this.__listeners[type] || (this.__listeners[type] = []);
    if (arr.length < MAX_EVENTS && arr.indexOf(listener) === -1) arr.push(listener);
  };
  NotificationCtor.prototype.removeEventListener = function(type, listener) {
    var arr = this.__listeners[type];
    if (!arr) return;
    var i = arr.indexOf(listener);
    if (i !== -1) arr.splice(i, 1);
  };
  NotificationCtor.prototype.dispatchEvent = function(ev) {
    if (!ev) return true;
    var arr = this.__listeners[ev.type];
    if (arr) {
      arr = arr.slice();
      for (var i = 0; i < arr.length; i++) {
        try { arr[i].call(this, ev); } catch (e) {}
      }
    }
    return true;
  };
  NotificationCtor.prototype.close = function() {
    if (this.__closed) return;
    this.__closed = true;
    try {
      var b = bridge();
      if (b && typeof b.closeNotification === 'function') {
        b.closeNotification(TOKEN, this.__clientId, this.tag || null, notifySession);
      }
    } catch (e) {}
    delete instances[this.__clientId];
  };

  Object.defineProperty(NotificationCtor, 'permission', {
    get: function() { return syncPermission(); },
    enumerable: true,
    configurable: true
  });
  NotificationCtor.maxActions = 2;

  NotificationCtor.requestPermission = function(callback) {
    var current = syncPermission();
    if (current === 'granted') {
      try { console.info('[FreeLLMNotify] requestPermission fast-path: already granted'); } catch (e) {}
      try { if (typeof callback === 'function') callback('granted'); } catch (e) {}
      return Promise.resolve('granted');
    }
    var requestId = 'r' + (++requestSeq) + '-' + Date.now().toString(36) + Math.random().toString(36).slice(2);
    try { console.info('[FreeLLMNotify] requestPermission start', requestId, 'current', current); } catch (e) {}
    return new Promise(function(resolve, reject) {
      pendingRequests[requestId] = {
        resolve: resolve,
        reject: reject,
        callback: typeof callback === 'function' ? callback : null,
        time: Date.now()
      };
      var b = bridge();
      if (!b || typeof b.requestPermission !== 'function') {
        delete pendingRequests[requestId];
        try { console.warn('[FreeLLMNotify] requestPermission: bridge unavailable, resolving default'); } catch (e) {}
        resolve('default');
        try { if (typeof callback === 'function') callback('default'); } catch (e) {}
        return;
      }
      try {
        b.requestPermission(TOKEN, requestId);
      } catch (e) {
        delete pendingRequests[requestId];
        try { console.warn('[FreeLLMNotify] requestPermission: bridge threw', e && e.message ? e.message : e); } catch (err) {}
        resolve('default');
        try { if (typeof callback === 'function') callback('default'); } catch (err) {}
      }
    });
  };

  try {
    Object.defineProperty(window, 'Notification', {
      value: NotificationCtor,
      writable: true,
      configurable: true
    });
  } catch (e) {}
  window.Notification = NotificationCtor;

  // --- navigator.permissions.query hook ---
  function makePermissionStatus() {
    var status = {
      name: 'notifications',
      onchange: null,
      __listeners: [],
      addEventListener: function(type, listener) {
        if (type === 'change' && typeof listener === 'function') this.__listeners.push(listener);
      },
      removeEventListener: function(type, listener) {
        if (type !== 'change') return;
        var i = this.__listeners.indexOf(listener);
        if (i !== -1) this.__listeners.splice(i, 1);
      },
      dispatchEvent: function(ev) {
        var arr = this.__listeners.slice();
        for (var i = 0; i < arr.length; i++) {
          try { arr[i].call(this, ev); } catch (e) {}
        }
        if (typeof this.onchange === 'function') {
          try { this.onchange(ev); } catch (e) {}
        }
        return true;
      }
    };
    Object.defineProperty(status, 'state', {
      get: function() {
        var s = syncPermission();
        return s === 'granted' ? 'granted' : (s === 'denied' ? 'denied' : 'prompt');
      },
      enumerable: true,
      configurable: true
    });
    return status;
  }

  try {
    if (navigator.permissions && typeof navigator.permissions.query === 'function') {
      var realQuery = navigator.permissions.query.bind(navigator.permissions);
      navigator.permissions.query = function(desc) {
        try {
          if (desc && desc.name === 'notifications') {
            return Promise.resolve(makePermissionStatus());
          }
        } catch (e) {}
        return realQuery(desc);
      };
    } else if (typeof navigator !== 'undefined') {
      try {
        Object.defineProperty(navigator, 'permissions', {
          value: {
            query: function(desc) {
              if (desc && desc.name === 'notifications') return Promise.resolve(makePermissionStatus());
              return Promise.reject(new TypeError('Unsupported permission'));
            }
          },
          configurable: true
        });
      } catch (e) {}
    }
  } catch (e) {}

  // --- ServiceWorkerRegistration.showNotification / getNotifications ---
  function makeNotificationLike(title, options) {
    var obj = {
      title: String(title === undefined ? '' : title),
      body: options && options.body !== undefined ? String(options.body) : '',
      tag: options && options.tag !== undefined ? String(options.tag) : '',
      icon: options && options.icon !== undefined ? String(options.icon) : '',
      badge: options && options.badge !== undefined ? String(options.badge) : '',
      data: options ? options.data : null,
      dir: 'auto',
      lang: '',
      silent: !!(options && options.silent),
      requireInteraction: !!(options && options.requireInteraction),
      onclick: null,
      onshow: null,
      onclose: null,
      onerror: null
    };
    obj.addEventListener = function() {};
    obj.removeEventListener = function() {};
    obj.dispatchEvent = function() { return true; };
    obj.close = function() {};
    return obj;
  }

  try {
    if (typeof ServiceWorkerRegistration !== 'undefined' && ServiceWorkerRegistration.prototype) {
      ServiceWorkerRegistration.prototype.showNotification = function(title, options) {
        options = options || {};
        if (syncPermission() !== 'granted') {
          return Promise.reject(new DOMException('Permission denied', 'NotAllowedError'));
        }
        var clientId = 'sw' + Date.now().toString(36) + Math.random().toString(36).slice(2);
        var payload = {
          title: String(title === undefined ? '' : title),
          body: options.body !== undefined ? String(options.body) : '',
          icon: options.icon !== undefined ? String(options.icon) : '',
          badge: options.badge !== undefined ? String(options.badge) : '',
          tag: options.tag !== undefined ? String(options.tag) : '',
          silent: !!options.silent,
          requireInteraction: !!options.requireInteraction,
          renotify: !!options.renotify,
          data: options.data !== undefined ? options.data : null,
          sessionId: notifySession
        };
        var ok = false;
        try {
          var b = bridge();
          ok = !!(b && typeof b.showNotification === 'function' &&
            b.showNotification(TOKEN, clientId, JSON.stringify(payload), notifySession));
        } catch (e) { ok = false; }
        if (!ok) return Promise.reject(new DOMException('Notification failed', 'NotSupportedError'));
        return Promise.resolve();
      };

      ServiceWorkerRegistration.prototype.getNotifications = function(filter) {
        try {
          var b = bridge();
          if (!b || typeof b.getActiveNotifications !== 'function') return Promise.resolve([]);
          var tag = (filter && filter.tag !== undefined) ? String(filter.tag) : null;
          var raw = b.getActiveNotifications(TOKEN, tag, notifySession);
          var arr = JSON.parse(String(raw || '[]'));
          if (!Array.isArray(arr)) arr = [];
          var out = [];
          for (var i = 0; i < arr.length; i++) {
            var item = arr[i] || {};
            out.push(makeNotificationLike(item.title, item));
          }
          return Promise.resolve(out);
        } catch (e) {
          return Promise.resolve([]);
        }
      };
    }
  } catch (e) {}

  // --- local/private origin detection (for bounded serviceWorker.ready) ---
  function isLocalOrPrivateOrigin() {
    try {
      var host = String(location.hostname || '').toLowerCase();
      if (!host) return false;
      if (host === 'localhost' || host === '127.0.0.1' || host === '::1') return true;
      if (/^10\./.test(host)) return true;
      if (/^192\.168\./.test(host)) return true;
      var m = /^172\.(\d+)\./.exec(host);
      if (m) {
        var second = parseInt(m[1], 10);
        return second >= 16 && second <= 31;
      }
      return false;
    } catch (e) { return false; }
  }

  // --- Service Worker tracing + bounded ready on local/private origins ---
  try {
    var swContainer = (typeof navigator !== 'undefined') ? navigator.serviceWorker : null;
    if (swContainer) {
      if (typeof swContainer.register === 'function') {
        var realRegister = swContainer.register.bind(swContainer);
        swContainer.register = function(scriptURL, options) {
          try { console.info('[FreeLLMNotify] serviceWorker.register', String(scriptURL)); } catch (e) {}
          var p;
          try {
            p = realRegister(scriptURL, options);
          } catch (e) {
            try { console.warn('[FreeLLMNotify] serviceWorker.register threw', e && e.message ? e.message : e); } catch (err) {}
            throw e;
          }
          if (p && typeof p.then === 'function') {
            p.then(function(reg) {
              try { console.info('[FreeLLMNotify] serviceWorker.register resolved', String(scriptURL), reg && reg.scope ? reg.scope : ''); } catch (e) {}
              return reg;
            }, function(err) {
              try { console.warn('[FreeLLMNotify] serviceWorker.register rejected', String(scriptURL), err && (err.name || err.message) ? ((err.name || '') + ': ' + (err.message || '')) : err); } catch (e) {}
              throw err;
            });
          }
          return p;
        };
      }
      // Only local/private origins get the 8s bound; valid deployments on
      // properly trusted HTTPS origins keep the native promise untouched.
      if (isLocalOrPrivateOrigin()) {
        try {
          var swProto = (typeof ServiceWorkerContainer !== 'undefined' && ServiceWorkerContainer.prototype)
            ? ServiceWorkerContainer.prototype
            : Object.getPrototypeOf(swContainer);
          var readyDesc = swProto ? Object.getOwnPropertyDescriptor(swProto, 'ready') : null;
          if (readyDesc && typeof readyDesc.get === 'function') {
            Object.defineProperty(swContainer, 'ready', {
              configurable: true,
              enumerable: true,
              get: function() {
                var realReady;
                try {
                  realReady = readyDesc.get.call(this);
                } catch (e) {
                  try { console.warn('[FreeLLMNotify] serviceWorker.ready getter threw', e && e.message ? e.message : e); } catch (err) {}
                  return Promise.reject(new DOMException('Service Worker unavailable or TLS cert untrusted on this origin.', 'SecurityError'));
                }
                return new Promise(function(resolve, reject) {
                  var settled = false;
                  var timer = setTimeout(function() {
                    if (settled) return;
                    settled = true;
                    try { console.warn('[FreeLLMNotify] serviceWorker.ready timed out after 8000ms'); } catch (e) {}
                    reject(new DOMException('Service Worker unavailable or TLS cert untrusted on this origin.', 'SecurityError'));
                  }, 8000);
                  try {
                    realReady.then(function(reg) {
                      if (settled) return;
                      settled = true;
                      clearTimeout(timer);
                      try { console.info('[FreeLLMNotify] serviceWorker.ready resolved', reg && reg.scope ? reg.scope : ''); } catch (e) {}
                      resolve(reg);
                    }, function(err) {
                      if (settled) return;
                      settled = true;
                      clearTimeout(timer);
                      try { console.warn('[FreeLLMNotify] serviceWorker.ready rejected', err && (err.name || err.message) ? ((err.name || '') + ': ' + (err.message || '')) : err); } catch (e) {}
                      reject(err);
                    });
                  } catch (e) {
                    if (settled) return;
                    settled = true;
                    clearTimeout(timer);
                    reject(e);
                  }
                });
              }
            });
          } else {
            try { console.info('[FreeLLMNotify] serviceWorker.ready descriptor unavailable; leaving native getter'); } catch (e) {}
          }
        } catch (e) {
          try { console.warn('[FreeLLMNotify] serviceWorker.ready wrap failed', e && e.message ? e.message : e); } catch (err) {}
        }
      }
    }
  } catch (e) {}

  // --- PushManager honesty guard ---
  try {
    if (typeof PushManager !== 'undefined' && PushManager.prototype) {
      PushManager.prototype.subscribe = function() {
        try { console.info('[FreeLLMNotify] pushManager.subscribe rejected (unsupported)'); } catch (e) {}
        return Promise.reject(new DOMException(
          'Background Web Push (PushManager) is not supported in Android WebView.',
          'NotSupportedError'
        ));
      };
      PushManager.prototype.getSubscription = function() { return Promise.resolve(null); };
      PushManager.prototype.permissionState = function() {
        var s = syncPermission();
        return Promise.resolve(s === 'granted' ? 'granted' : (s === 'denied' ? 'denied' : 'prompt'));
      };
    }
  } catch (e) {}

  // --- observe (never swallow) notification/SW/Push rejections ---
  try {
    window.addEventListener('unhandledrejection', function(ev) {
      try {
        var r = ev ? ev.reason : null;
        var text = '';
        if (r) {
          text = String((r.name || '') + ' ' + (r.message || '') + ' ' + (r.code || '') + ' ' + String(r));
        }
        if (/notification|serviceworker|pushmanager|push manager/i.test(text)) {
          console.warn('[FreeLLMNotify] unhandledrejection:', text);
        }
      } catch (e) {}
      // Never call preventDefault: page error handlers keep working.
    });
  } catch (e) {}
})();
""".trimIndent()

    /** The idempotent polyfill script for one tab, carrying its bridge token. */
    fun injected(token: String): String =
        SCRIPT.replace("__FRELLM_NOTIFY_TOKEN__", JSONObject.quote(token))
}
