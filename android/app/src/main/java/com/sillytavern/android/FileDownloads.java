package com.sillytavern.android;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.URLUtil;
import android.webkit.WebView;
import android.widget.Toast;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Saves files the page downloads into the public Downloads folder.
 *
 * Android's WebView does nothing with a download unless the app handles it, and
 * SillyTavern's exports are blob: URLs that it revokes right after clicking the
 * link, so a DownloadListener alone can't fetch them. HOOK_JS therefore catches
 * those clicks inside the page, reads the Blob before it's revoked and streams it
 * here in base64 chunks. Plain http(s) downloads go to the system DownloadManager.
 */
final class FileDownloads {
    private static final int STORAGE_PERMISSION_REQUEST_CODE = 3;

    // Chunk size is a multiple of 3 so each chunk base64-encodes without padding
    // in the middle and can be decoded on its own.
    static final String HOOK_JS =
            "(function(){" +
            "if(window.__stDownloadHook)return;window.__stDownloadHook=true;" +
            "var D=function(){return window.DownloadBridge;};" +
            "var blobs=new Map(),oc=URL.createObjectURL,orv=URL.revokeObjectURL;" +
            "URL.createObjectURL=function(o){var u=oc.apply(URL,arguments);try{if(o instanceof Blob)blobs.set(u,o);}catch(e){}return u;};" +
            "URL.revokeObjectURL=function(u){blobs.delete(u);return orv.apply(URL,arguments);};" +
            "function save(blob,name){" +
            "var id=D().begin(String(name||'download'),String(blob.type||''));if(!id)return;" +
            "var CH=786432,off=0;" +
            "(function next(){" +
            "if(off>=blob.size){D().finish(id);return;}" +
            "var r=new FileReader();" +
            "r.onload=function(){var s=String(r.result);if(!D().append(id,s.substring(s.indexOf(',')+1)))return;off+=CH;next();};" +
            "r.onerror=function(){D().abort(id,String(r.error));};" +
            "r.readAsDataURL(blob.slice(off,off+CH));" +
            "})();" +
            "}" +
            "function saveUrl(href,name){" +
            "var b=blobs.get(href);if(b){save(b,name);return;}" +
            "fetch(href).then(function(r){return r.blob();}).then(function(bl){save(bl,name);})" +
            ".catch(function(e){D().failed(String(name||'download'),String(e));});" +
            "}" +
            "window.__stSaveUrl=saveUrl;" +
            "function handle(a){" +
            "if(!D()||!a||!a.hasAttribute||!a.hasAttribute('download'))return false;" +
            "var href=String(a.href||'');if(!/^(blob|data):/i.test(href))return false;" +
            "var name=a.getAttribute('download')||'download';" +
            "saveUrl(href,name);return true;" +
            "}" +
            "var ocl=HTMLAnchorElement.prototype.click;" +
            "HTMLAnchorElement.prototype.click=function(){if(handle(this))return;return ocl.apply(this,arguments);};" +
            "var ode=EventTarget.prototype.dispatchEvent;" +
            "HTMLAnchorElement.prototype.dispatchEvent=function(ev){if(ev&&ev.type==='click'&&handle(this))return false;return ode.apply(this,arguments);};" +
            "document.addEventListener('click',function(e){var a=e.target&&e.target.closest?e.target.closest('a[download]'):null;if(a&&handle(a))e.preventDefault();},true);" +
            "})();";

    private FileDownloads() {
    }

    /** Native fallback for downloads the page hook didn't catch. */
    static void onDownloadStart(Activity activity, WebView webView, String url, String userAgent,
            String contentDisposition, String mimeType, String authUser, String authPass) {
        String name = URLUtil.guessFileName(url, contentDisposition, mimeType);
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            // Only the page can read these.
            webView.evaluateJavascript("window.__stSaveUrl&&window.__stSaveUrl("
                    + JSONObject.quote(url) + "," + JSONObject.quote(name) + ")", null);
            return;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            toast(activity, "Can't download this kind of link");
            return;
        }
        if (!ensureLegacyStoragePermission(activity)) return;
        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(url));
            request.setMimeType(mimeType);
            String cookies = CookieManager.getInstance().getCookie(url);
            if (cookies != null) request.addRequestHeader("Cookie", cookies);
            if (userAgent != null) request.addRequestHeader("User-Agent", userAgent);
            // Only send the saved login to the server the page came from, never to a third-party host.
            if (authUser != null && !authUser.isEmpty() && authPass != null
                    && sameOrigin(url, webView.getUrl())) {
                String token = Base64.encodeToString(
                        (authUser + ":" + authPass).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
                request.addRequestHeader("Authorization", "Basic " + token);
            }
            request.setTitle(name);
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
            DownloadManager dm = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
            dm.enqueue(request);
            toast(activity, "Downloading " + name);
        } catch (Exception e) {
            toast(activity, "Download failed: " + e.getMessage());
        }
    }

    static boolean sameOrigin(String a, String b) {
        if (a == null || b == null) return false;
        Uri x = Uri.parse(a), y = Uri.parse(b);
        if (x.getScheme() == null || x.getHost() == null || y.getHost() == null) return false;
        return x.getScheme().equalsIgnoreCase(y.getScheme())
                && x.getHost().equalsIgnoreCase(y.getHost())
                && effectivePort(x) == effectivePort(y);
    }

    private static int effectivePort(Uri u) {
        if (u.getPort() != -1) return u.getPort();
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    /** Before Android 10, writing to the shared Downloads folder needs the storage permission. */
    static boolean ensureLegacyStoragePermission(Activity activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true;
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) return true;
        activity.runOnUiThread(() -> ActivityCompat.requestPermissions(activity,
                new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, STORAGE_PERMISSION_REQUEST_CODE));
        toast(activity, "Allow storage access, then download again");
        return false;
    }

    static void toast(Activity activity, String text) {
        activity.runOnUiThread(() -> Toast.makeText(activity, text, Toast.LENGTH_SHORT).show());
    }

    /** Pick a MIME type from the file's extension, so Android doesn't append its own. */
    static String mimeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0 && dot < name.length() - 1) {
            String fromExt = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase());
            if (fromExt != null) return fromExt;
        }
        return "application/octet-stream";
    }

    static String sanitize(String name) {
        String clean = name.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) clean = "download";
        if (clean.length() > 120) clean = clean.substring(clean.length() - 120);
        return clean;
    }

    /** Called from the page; JavaBridge calls arrive one at a time on a background thread. */
    static class Bridge {
        private final Activity activity;
        private final Map<String, Pending> pending = new HashMap<>();

        private static class Pending {
            final String name;
            final OutputStream out;
            final Uri mediaUri; // set on Android 10+
            final File file; // set before Android 10

            Pending(String name, OutputStream out, Uri mediaUri, File file) {
                this.name = name;
                this.out = out;
                this.mediaUri = mediaUri;
                this.file = file;
            }
        }

        Bridge(Activity activity) {
            this.activity = activity;
        }

        @JavascriptInterface
        public synchronized String begin(String rawName, String blobType) {
            String name = sanitize(rawName);
            if (!ensureLegacyStoragePermission(activity)) return null;
            try {
                Pending p;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentResolver resolver = activity.getContentResolver();
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(name));
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) throw new IOException("couldn't create the file");
                    OutputStream out = resolver.openOutputStream(uri);
                    if (out == null) throw new IOException("couldn't open the file");
                    p = new Pending(name, out, uri, null);
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!dir.exists() && !dir.mkdirs()) throw new IOException("no Downloads folder");
                    File file = uniqueFile(dir, name);
                    p = new Pending(file.getName(), new FileOutputStream(file), null, file);
                }
                String id = UUID.randomUUID().toString();
                pending.put(id, p);
                return id;
            } catch (Exception e) {
                toast(activity, "Couldn't save " + name + ": " + e.getMessage());
                return null;
            }
        }

        @JavascriptInterface
        public synchronized boolean append(String id, String base64) {
            Pending p = pending.get(id);
            if (p == null) return false;
            try {
                p.out.write(Base64.decode(base64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                discard(id, p);
                toast(activity, "Couldn't save " + p.name + ": " + e.getMessage());
                return false;
            }
        }

        @JavascriptInterface
        public synchronized void finish(String id) {
            Pending p = pending.remove(id);
            if (p == null) return;
            try {
                p.out.close();
                if (p.mediaUri != null) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    activity.getContentResolver().update(p.mediaUri, values, null, null);
                }
                toast(activity, "Saved " + p.name + " to Downloads");
            } catch (Exception e) {
                cleanup(p);
                toast(activity, "Couldn't save " + p.name + ": " + e.getMessage());
            }
        }

        @JavascriptInterface
        public synchronized void abort(String id, String reason) {
            Pending p = pending.get(id);
            if (p == null) return;
            discard(id, p);
            toast(activity, "Download failed: " + reason);
        }

        @JavascriptInterface
        public void failed(String name, String reason) {
            toast(activity, "Couldn't download " + name + ": " + reason);
        }

        private void discard(String id, Pending p) {
            pending.remove(id);
            try {
                p.out.close();
            } catch (IOException ignored) {
            }
            cleanup(p);
        }

        private void cleanup(Pending p) {
            try {
                if (p.mediaUri != null) activity.getContentResolver().delete(p.mediaUri, null, null);
                if (p.file != null) //noinspection ResultOfMethodCallIgnored
                    p.file.delete();
            } catch (Exception ignored) {
            }
        }

        private static File uniqueFile(File dir, String name) {
            File file = new File(dir, name);
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : "";
            for (int i = 1; file.exists(); i++) {
                file = new File(dir, base + " (" + i + ")" + ext);
            }
            return file;
        }
    }
}
