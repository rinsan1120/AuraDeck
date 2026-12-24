package jp.rin.auratabpanel

import android.app.Activity
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

// Saves whatever a page offers for download. http(s) goes to DownloadManager.
// blob: and data: URLs exist only inside the page, so DownloadManager cannot
// fetch them: their bytes are written here (blob: ones are handed over by JS).
class FileDownloader(private val activity: Activity) {

    // One blob: transfer in progress. Only ids issued here are accepted, so a
    // page cannot write files through the bridge on its own.
    private class Pending(val onFinished: () -> Unit) {
        var target: Target? = null
    }

    private class Target(val out: OutputStream, val name: String, val finish: (Boolean) -> Unit)

    private val pending = ConcurrentHashMap<String, Pending>()

    fun attach(webView: WebView) {
        webView.addJavascriptInterface(Bridge(), BRIDGE)
    }

    // Remembers the Blob behind each blob: URL (sites often revoke the URL right
    // after clicking it) and the name given in <a download>. Safe to run twice.
    fun installHook(webView: WebView) {
        webView.evaluateJavascript(HOOK, null)
    }

    fun download(
        webView: WebView, url: String, userAgent: String?, contentDisposition: String?,
        mimetype: String?, onFinished: () -> Unit = {}
    ) {
        Log.i(TAG, "Download requested: scheme=${url.substringBefore(':')} mime=$mimetype")
        try {
            when {
                url.startsWith("blob:") -> saveBlob(webView, url, onFinished)
                url.startsWith("data:") -> saveData(webView, url, onFinished)
                else -> {
                    enqueue(webView, url, userAgent, contentDisposition, mimetype)
                    onFinished()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Download failed to start: ${e.message}", e)
            toast("ダウンロードを開始できませんでした")
            onFinished()
        }
    }

    private fun enqueue(
        webView: WebView, url: String, userAgent: String?, contentDisposition: String?, mimetype: String?
    ) {
        val mime = mimetype?.takeIf { it.isNotBlank() }
            ?: MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(MimeTypeMap.getFileExtensionFromUrl(url))
        var name = headerFileName(contentDisposition)
            ?: URLUtil.guessFileName(url, contentDisposition, mime)
        name = safeName(name, mime)
        val req = DownloadManager.Request(Uri.parse(url)).apply {
            if (mime != null) setMimeType(mime)
            CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
            addRequestHeader("User-Agent", userAgent ?: webView.settings.userAgentString)
            // Some file servers refuse requests that do not say which page asked.
            webView.url?.takeIf { URLUtil.isNetworkUrl(it) }?.let {
                val page = Uri.parse(it)
                addRequestHeader("Referer", "${page.scheme}://${page.encodedAuthority}/")
            }
            setTitle(name)
            setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
        }
        val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        Log.i(TAG, "Download enqueued id=${dm.enqueue(req)} file=$name")
        toast("ダウンロードを開始しました：$name")
    }

    private fun saveBlob(webView: WebView, url: String, onFinished: () -> Unit) {
        val id = UUID.randomUUID().toString()
        pending[id] = Pending(onFinished)
        installHook(webView)
        webView.evaluateJavascript(
            "($SEND_BLOB)(${JSONObject.quote(id)},${JSONObject.quote(url)})", null
        )
    }

    private fun saveData(webView: WebView, url: String, onFinished: () -> Unit) {
        val comma = url.indexOf(',')
        require(comma > 0) { "malformed data URL" }
        val meta = url.substring("data:".length, comma)
        val body = url.substring(comma + 1)
        val bytes = if (meta.endsWith(";base64")) {
            Base64.decode(Uri.decode(body), Base64.DEFAULT)
        } else {
            Uri.decode(body).toByteArray()
        }
        val mime = meta.substringBefore(';').ifBlank { "text/plain" }
        // Ask the page for the <a download> name before writing.
        webView.evaluateJavascript(
            "(window.__auraDl&&window.__auraDl.names.get(${JSONObject.quote(url)}))||''"
        ) { json ->
            val name = runCatching { JSONTokener(json).nextValue() as? String }.getOrNull()
            var target: Target? = null
            try {
                target = openTarget(safeName(name, mime), mime)
                target.out.write(bytes)
                target.finish(true)
                toast("保存しました：${target.name}")
            } catch (e: Exception) {
                Log.w(TAG, "data: save failed: ${e.message}", e)
                target?.finish?.invoke(false)
                toast("ファイルを保存できませんでした")
            }
            onFinished()
        }
    }

    // Called from page JS on a background thread.
    private inner class Bridge {
        @JavascriptInterface
        fun begin(id: String, name: String, mime: String) {
            val p = pending[id] ?: return
            try {
                val type = mime.substringBefore(';').ifBlank { "application/octet-stream" }
                p.target = openTarget(safeName(name, type), type)
            } catch (e: Exception) {
                Log.w(TAG, "Cannot create file: ${e.message}", e)
                end(id, false)
            }
        }

        @JavascriptInterface
        fun chunk(id: String, base64: String) {
            val target = pending[id]?.target ?: return
            try {
                target.out.write(Base64.decode(base64, Base64.DEFAULT))
            } catch (e: Exception) {
                Log.w(TAG, "Write failed: ${e.message}", e)
                end(id, false)
            }
        }

        @JavascriptInterface
        fun done(id: String) = end(id, true)

        @JavascriptInterface
        fun fail(id: String, message: String) {
            Log.w(TAG, "Page could not hand over the file: $message")
            end(id, false)
        }
    }

    private fun end(id: String, ok: Boolean) {
        val p = pending.remove(id) ?: return
        val target = p.target
        var saved = ok && target != null
        try {
            target?.finish?.invoke(saved)
        } catch (e: Exception) {
            Log.w(TAG, "Closing the file failed: ${e.message}", e)
            saved = false
        }
        activity.runOnUiThread {
            toast(if (saved) "保存しました：${target?.name}" else "ファイルを保存できませんでした")
            p.onFinished()
        }
    }

    // A new file in the Downloads folder (app-private folder on Android 9).
    private fun openTarget(name: String, mime: String): Target {
        if (Build.VERSION.SDK_INT >= 29) {
            val resolver = activity.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert failed")
            val out = resolver.openOutputStream(uri) ?: error("cannot open $uri")
            return Target(out, name) { ok ->
                out.close()
                if (ok) {
                    val ready = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    resolver.update(uri, ready, null, null)
                } else {
                    resolver.delete(uri, null, null)
                }
            }
        }
        val dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: error("no storage")
        var file = File(dir, name)
        var n = 1
        while (file.exists()) file = File(dir, "${n++}_$name")
        val out = file.outputStream()
        return Target(out, file.name) { ok ->
            out.close()
            if (!ok) file.delete()
        }
    }

    // filename*=UTF-8''... (used for Japanese names), which guessFileName misses.
    private fun headerFileName(contentDisposition: String?): String? {
        val m = Regex("filename\\*\\s*=\\s*UTF-8''([^;]+)", RegexOption.IGNORE_CASE)
            .find(contentDisposition ?: return null) ?: return null
        return Uri.decode(m.groupValues[1].trim()).takeIf { it.isNotBlank() }
    }

    // Strips path characters and adds an extension from the MIME type if missing.
    private fun safeName(raw: String?, mime: String?): String {
        var name = raw.orEmpty().replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimStart('.')
        if (name.isEmpty()) name = "download_${System.currentTimeMillis()}"
        val ext = mime?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
        if (ext != null) {
            if (!name.contains('.')) name = "$name.$ext"
            else if (name.endsWith(".bin") && ext != "bin") name = name.removeSuffix("bin") + ext
        }
        return name.takeLast(120)
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val TAG = PresetStore.TAG
        private const val BRIDGE = "AuraDeckDl"

        private val HOOK = """
            (function(){
              if (window.__auraDl) return;
              var blobs = new Map(), names = new Map();
              window.__auraDl = {blobs: blobs, names: names};
              var create = URL.createObjectURL, revoke = URL.revokeObjectURL;
              URL.createObjectURL = function(o) {
                var u = create.apply(URL, arguments);
                if (o instanceof Blob) blobs.set(u, o);
                return u;
              };
              URL.revokeObjectURL = function(u) {
                setTimeout(function(){ blobs.delete(u); }, 60000);
                return revoke.apply(URL, arguments);
              };
              function note(a) {
                if (a && a.hasAttribute && a.hasAttribute('download')) names.set(a.href, a.download);
              }
              document.addEventListener('click', function(e) {
                (e.composedPath ? e.composedPath() : [e.target]).forEach(note);
              }, true);
              // Links that are clicked without ever being added to the page.
              var proto = HTMLAnchorElement.prototype;
              var click = proto.click, dispatch = proto.dispatchEvent;
              proto.click = function() { note(this); return click.apply(this, arguments); };
              proto.dispatchEvent = function(e) {
                if (e && e.type === 'click') note(this);
                return dispatch.apply(this, arguments);
              };
            })();
        """.trimIndent()

        private val SEND_BLOB = """
            async function(id, url) {
              var io = window.AuraDeckDl;
              try {
                var store = window.__auraDl, blob = store && store.blobs.get(url), name = store && store.names.get(url);
                // A popup tab does not hold the blob itself: its opener does.
                try {
                  var o = window.opener && window.opener.__auraDl;
                  if (o) { blob = blob || o.blobs.get(url); name = name || o.names.get(url); }
                } catch (e) {}
                if (!blob) blob = await (await fetch(url)).blob();
                io.begin(id, name || '', blob.type || '');
                for (var at = 0; at < blob.size; at += 524288) {
                  var data = await new Promise(function(ok, ng) {
                    var r = new FileReader();
                    r.onload = function() { ok(String(r.result)); };
                    r.onerror = function() { ng(r.error); };
                    r.readAsDataURL(blob.slice(at, at + 524288));
                  });
                  io.chunk(id, data.substring(data.indexOf(',') + 1));
                }
                io.done(id);
              } catch (e) {
                io.fail(id, String(e));
              }
            }
        """.trimIndent()
    }
}
