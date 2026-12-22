package com.freellmapi.multitab

/**
 * JavaScript injected into every page to make downloads work for SPAs.
 *
 * Why it is needed:
 *  - Sites create a Blob, call `a.click()` and immediately
 *    `URL.revokeObjectURL()`; without delaying revocation the download is dead.
 *  - Sites hand the WebView a huge `blob:` URL; reading it whole through
 *    `readAsDataURL` blew past the old 50 MB cap (the 69 MB `.mp4` failure).
 *    This streams 256 KB slices instead, so memory stays flat.
 *  - `a.download` carries the real filename, which the `DownloadListener`
 *    signature cannot see.
 *
 * The script is idempotent (`window.__freellmDlHooked`) and talks to the Kotlin
 * bridge only through `AndroidSaver` methods that validate the tab host.
 */
object DownloadScripts {

    /** Default chunk size: 256 KB of raw bytes per bridge call. */
    const val CHUNK_BYTES = 256 * 1024

    private val SCRIPT = """
(function() {
  if (window.__freellmDlHooked) return;
  window.__freellmDlHooked = true;
  var CHUNK = $CHUNK_BYTES;
  var blobs = new Map();
  var handled = new Map();
  var revokeTimers = new Map();
  var MAX_ENTRIES = 24;

  function bridge(name) {
    try {
      var s = window.AndroidSaver;
      return (s && typeof s[name] === 'function') ? s[name].bind(s) : null;
    } catch (e) { return null; }
  }

  function reportError(message) {
    var fn = bridge('onDownloadError');
    if (fn) { try { fn(String(message || 'unknown error')); } catch (e) {} }
  }

  function rememberBlob(url, blob) {
    blobs.set(url, { blob: blob, createdAt: Date.now() });
    if (blobs.size > MAX_ENTRIES) {
      var oldest = null;
      blobs.forEach(function(v, k) { if (!oldest || v.createdAt < oldest.t) oldest = { k: k, t: v.createdAt }; });
      if (oldest) blobs.delete(oldest.k);
    }
  }

  function bytesToBase64(bytes) {
    var out = '';
    var step = 0x8000;
    for (var i = 0; i < bytes.length; i += step) {
      out += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
    }
    return btoa(out);
  }

  async function streamBlob(blob, name) {
    var begin = bridge('beginStreamDownload');
    var write = bridge('writeStreamChunk');
    var finish = bridge('finishStreamDownload');
    var abort = bridge('abortStreamDownload');
    if (!begin || !write || !finish) { reportError('Download bridge unavailable'); return; }
    var session;
    try {
      session = JSON.parse(begin(name || 'download', blob.type || '', blob.size || 0));
    } catch (e) { reportError('Could not start the download: ' + e); return; }
    if (!session || !session.ok) { reportError((session && session.error) || 'Could not start the download'); return; }
    var id = session.sessionId;
    try {
      for (var offset = 0; offset < blob.size; offset += CHUNK) {
        var slice = blob.slice(offset, Math.min(offset + CHUNK, blob.size));
        var buffer = await slice.arrayBuffer();
        var ok = write(id, bytesToBase64(new Uint8Array(buffer)));
        if (!ok) { if (abort) { try { abort(id, 'Cancelled'); } catch (e) {} } return; }
        // Yield so the page stays responsive during large transfers.
        if ((offset / CHUNK) % 4 === 0) { await new Promise(function(r) { setTimeout(r, 0); }); }
      }
      finish(id);
    } catch (e) {
      if (abort) { try { abort(id, String(e)); } catch (_) {} }
      reportError(String(e));
    }
  }

  // Keep blob URLs alive long enough for the streamer to read them.
  var realCreate = URL.createObjectURL;
  URL.createObjectURL = function(obj) {
    var url = realCreate.call(URL, obj);
    try { if (obj && typeof Blob !== 'undefined' && obj instanceof Blob) rememberBlob(url, obj); } catch (e) {}
    return url;
  };

  var realRevoke = URL.revokeObjectURL;
  URL.revokeObjectURL = function(url) {
    if (blobs.has(url)) {
      var existing = revokeTimers.get(url);
      if (existing) clearTimeout(existing);
      var timer = setTimeout(function() {
        blobs.delete(url);
        revokeTimers.delete(url);
        try { realRevoke.call(URL, url); } catch (e) {}
      }, 60000);
      revokeTimers.set(url, timer);
      return;
    }
    try { realRevoke.call(URL, url); } catch (e) {}
  };

  function filenameFor(anchor) {
    var name = anchor.getAttribute('download');
    if (!name) return null;
    try { return decodeURIComponent(name); } catch (e) { return name; }
  }

  function handleAnchor(anchor, event) {
    if (!anchor || !anchor.getAttribute || !anchor.hasAttribute('download')) return false;
    var href = anchor.href || '';
    var name = filenameFor(anchor);
    if (!href) return false;

    if (href.indexOf('blob:') === 0) {
      if (event) { event.preventDefault(); event.stopPropagation(); }
      handled.set(href, Date.now());
      var entry = blobs.get(href);
      if (entry && entry.blob) {
        streamBlob(entry.blob, name || 'download');
        return true;
      }
      fetch(href).then(function(r) { return r.blob(); }).then(function(b) {
        streamBlob(b, name || 'download');
      }).catch(function(e) { reportError(String(e)); });
      return true;
    }

    if (href.indexOf('http://') === 0 || href.indexOf('https://') === 0) {
      var hint = bridge('registerNextFilename');
      if (hint && name) { try { hint(href, name); } catch (e) {} }
      // Let the DownloadListener stream it; the hint supplies the exact filename.
      return false;
    }
    return false;
  }

  document.addEventListener('click', function(event) {
    var node = event.target;
    while (node && node !== document && !(node.tagName === 'A')) node = node.parentNode;
    if (node && node.tagName === 'A') handleAnchor(node, event);
  }, true);

  var realClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function() {
    var href = this.href || '';
    if (!handleAnchor(this, null)) {
      return realClick.apply(this, arguments);
    }
    if (href.indexOf('blob:') === 0) return undefined;
    return realClick.apply(this, arguments);
  };

  var realOpen = window.open;
  window.open = function(url) {
    if (typeof url === 'string' && url.indexOf('blob:') === 0 && blobs.has(url)) {
      streamBlob(blobs.get(url).blob, 'download');
      return null;
    }
    return realOpen.apply(window, arguments);
  };
})();
""".trimIndent()

    /** The script to inject after each page load. */
    fun injected(): String = SCRIPT

    /**
     * Fallback used when the `DownloadListener` receives a `blob:` URL that the
     * click hook did not catch: stream the blob in slices, never read it whole.
     */
    fun blobFallbackScript(url: String, suggestedName: String): String = """
(function() {
  var href = ${org.json.JSONObject.quote(url)};
  var name = ${org.json.JSONObject.quote(suggestedName)};
  if (window.__freellmDlHooked && typeof AndroidSaver !== 'undefined') {
    // Re-run the same streaming path the click hook uses.
  }
  fetch(href).then(function(r) { return r.blob(); }).then(function(blob) {
    var CHUNK = $CHUNK_BYTES;
    var begin = AndroidSaver.beginStreamDownload;
    var write = AndroidSaver.writeStreamChunk;
    var finish = AndroidSaver.finishStreamDownload;
    var abort = AndroidSaver.abortStreamDownload;
    var session = JSON.parse(begin(name || 'download', blob.type || '', blob.size || 0));
    if (!session || !session.ok) { AndroidSaver.onDownloadError((session && session.error) || 'Could not start the download'); return; }
    var id = session.sessionId;
    function step(offset) {
      if (offset >= blob.size) { finish(id); return; }
      var slice = blob.slice(offset, Math.min(offset + CHUNK, blob.size));
      slice.arrayBuffer().then(function(buffer) {
        var bytes = new Uint8Array(buffer);
        var out = '';
        var s = 0x8000;
        for (var i = 0; i < bytes.length; i += s) out += String.fromCharCode.apply(null, bytes.subarray(i, i + s));
        var ok = write(id, btoa(out));
        if (!ok) { if (abort) { try { abort(id, 'Cancelled'); } catch (e) {} } return; }
        setTimeout(function() { step(offset + CHUNK); }, 0);
      }).catch(function(e) { if (abort) { try { abort(id, String(e)); } catch (_) {} } });
    }
    step(0);
  }).catch(function(e) { AndroidSaver.onDownloadError(String(e)); });
})();
""".trimIndent()
}