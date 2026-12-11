package io.github.richyrach.cameradetector;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.RouteInfo;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.webkit.WebViewAssetLoader;

import io.github.richyrach.cameradetector.net.NetworkScanner;

import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hosts the Camera Detector web app (bundled in assets/www) in a WebView.
 *
 * The page is served from https://appassets.androidplatform.net so it counts
 * as a secure origin, which the browser camera API requires. Camera access the
 * page asks for is passed on to Android's own camera permission prompt.
 */
public class MainActivity extends Activity {

    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/assets/www/index.html";
    private static final int CAMERA_REQUEST = 1;
    private static final int BG = 0xFF07090C;

    private WebView webView;
    private PermissionRequest pendingCameraRequest;
    /** Set while a Wi-Fi scan runs; setting it to true stops the scan. */
    private volatile AtomicBoolean scanCancel;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        drawBehindSystemBars();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        webView = new WebView(this);
        webView.setBackgroundColor(BG);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Keep the page clear of the status bar, navigation bar and camera cutout.
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout())
                    : insets.getSystemWindowInsets();
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(root);

        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);

        final WebViewAssetLoader assets = new WebViewAssetLoader.Builder()
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return assets.shouldInterceptRequest(request.getUrl());
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if (HOST.equals(url.getHost())) return false;
                // Links to anywhere else open in the phone's browser.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, url));
                } catch (ActivityNotFoundException ignored) {
                    // nothing can open it
                }
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> handlePermissionRequest(request));
            }

            @Override
            public void onPermissionRequestCanceled(PermissionRequest request) {
                if (pendingCameraRequest == request) pendingCameraRequest = null;
            }
        });

        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.loadUrl(START_URL);
    }

    /** Lets the page paint the whole screen; the insets listener pads it. */
    @SuppressWarnings("deprecation")
    private void drawBehindSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        } else {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    private void handlePermissionRequest(PermissionRequest request) {
        boolean wantsCamera = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) wantsCamera = true;
        }
        if (!wantsCamera || !HOST.equals(request.getOrigin().getHost())) {
            request.deny();
            return;
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            return;
        }
        if (pendingCameraRequest != null) pendingCameraRequest.deny();
        pendingCameraRequest = request;
        requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA_REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != CAMERA_REQUEST || pendingCameraRequest == null) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
            pendingCameraRequest.grant(new String[] {PermissionRequest.RESOURCE_VIDEO_CAPTURE});
        } else {
            pendingCameraRequest.deny();
        }
        pendingCameraRequest = null;
    }

    /** Back closes the help sheet first, then leaves the app. */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        webView.evaluateJavascript(
                "window.cameraDetectorBack ? window.cameraDetectorBack() : false",
                handled -> {
                    if (!"true".equals(handled)) MainActivity.super.onBackPressed();
                });
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
    }

    @Override
    protected void onPause() {
        webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        AtomicBoolean cancel = scanCancel;
        if (cancel != null) cancel.set(true);
        webView.destroy();
        super.onDestroy();
    }

    /** Sends an event to the page: window.cameraDetectorNet(event). */
    private void sendToPage(String json) {
        webView.post(() -> webView.evaluateJavascript(
                "window.cameraDetectorNet && window.cameraDetectorNet(" + json + ")", null));
    }

    /** The Wi-Fi network the phone is on, with its address and size. */
    private static final class WifiInfo {
        Network network;
        Inet4Address address;
        int prefix;
        InetAddress gateway;
        NetworkInterface iface;
    }

    @SuppressWarnings("deprecation")
    private WifiInfo findWifi() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (caps == null || lp == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
            WifiInfo info = new WifiInfo();
            info.network = n;
            for (LinkAddress la : lp.getLinkAddresses()) {
                if (la.getAddress() instanceof Inet4Address) {
                    info.address = (Inet4Address) la.getAddress();
                    info.prefix = la.getPrefixLength();
                }
            }
            for (RouteInfo r : lp.getRoutes()) {
                if (r.isDefaultRoute() && r.getGateway() instanceof Inet4Address) info.gateway = r.getGateway();
            }
            try {
                if (lp.getInterfaceName() != null) info.iface = NetworkInterface.getByName(lp.getInterfaceName());
            } catch (Exception ignored) {
                // multicast will use the default interface
            }
            if (info.address != null) return info;
        }
        return null;
    }

    private void runScan(WifiInfo wifi, List<InetAddress> hosts, AtomicBoolean cancel) {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
        WifiManager.MulticastLock lock = wm == null ? null : wm.createMulticastLock("camera-detector-scan");
        try {
            // Keep all scan traffic on the Wi-Fi, even if mobile data is the default.
            if (cm != null) cm.bindProcessToNetwork(wifi.network);
            if (lock != null) {
                lock.setReferenceCounted(false);
                lock.acquire();
            }
            NetworkScanner.Config config = NetworkScanner.Config.defaults();
            config.iface = wifi.iface;
            config.gateway = wifi.gateway;
            new NetworkScanner(config).scan(hosts, new NetworkScanner.Listener() {
                private long lastProgress;

                @Override
                public void progress(double fraction, String phase) {
                    long now = System.currentTimeMillis();
                    if (now - lastProgress < 150 && fraction < 0.99) return;
                    lastProgress = now;
                    sendToPage("{\"type\":\"progress\",\"fraction\":" + String.format(java.util.Locale.ROOT, "%.3f", fraction)
                            + ",\"phase\":" + NetworkScanner.jsonString(phase) + "}");
                }

                @Override
                public void devices(List<NetworkScanner.Device> devices) {
                    sendToPage("{\"type\":\"devices\",\"devices\":" + NetworkScanner.toJson(devices) + "}");
                }

                @Override
                public void done(List<NetworkScanner.Device> devices, String error) {
                    sendToPage("{\"type\":\"done\",\"cancelled\":" + cancel.get() + ",\"error\":"
                            + (error == null ? "null" : NetworkScanner.jsonString(error))
                            + ",\"devices\":" + NetworkScanner.toJson(devices) + "}");
                }
            }, cancel);
        } catch (RuntimeException e) {
            sendToPage("{\"type\":\"done\",\"cancelled\":false,\"error\":\"The scan couldn't run on this network.\",\"devices\":[]}");
        } finally {
            if (lock != null && lock.isHeld()) lock.release();
            if (cm != null) cm.bindProcessToNetwork(null);
            if (scanCancel == cancel) scanCancel = null;
        }
    }

    /** Things the web page can ask the app to do (window.AndroidBridge). */
    private final class Bridge {

        /**
         * Starts a Wi-Fi scan. Returns JSON: {ok, hosts, address} or
         * {ok: false, reason: "no-wifi" | "busy" | "too-big"}. Progress and
         * results arrive through window.cameraDetectorNet(event).
         */
        @JavascriptInterface
        public String startNetworkScan() {
            if (scanCancel != null) return "{\"ok\":false,\"reason\":\"busy\"}";
            WifiInfo wifi = findWifi();
            if (wifi == null) return "{\"ok\":false,\"reason\":\"no-wifi\"}";
            List<InetAddress> hosts = NetworkScanner.hostsAround(wifi.address, wifi.prefix);
            if (hosts.isEmpty()) return "{\"ok\":false,\"reason\":\"too-big\"}";
            AtomicBoolean cancel = new AtomicBoolean();
            scanCancel = cancel;
            Thread t = new Thread(() -> runScan(wifi, hosts, cancel), "wifi-scan");
            t.setDaemon(true);
            t.start();
            return "{\"ok\":true,\"hosts\":" + hosts.size() + ",\"address\":"
                    + NetworkScanner.jsonString(wifi.address.getHostAddress()) + "}";
        }

        @JavascriptInterface
        public void stopNetworkScan() {
            AtomicBoolean cancel = scanCancel;
            if (cancel != null) cancel.set(true);
        }

        /** Saves a JPEG snapshot to Pictures/Camera Detector. */
        @JavascriptInterface
        public boolean saveImage(String base64Jpeg, String fileName) {
            return saveFile(base64Jpeg, fileName, "image/jpeg");
        }

        /** Saves a JPEG or PNG image to Pictures/Camera Detector. */
        @JavascriptInterface
        public boolean saveFile(String base64, String fileName, String mimeType) {
            String mime = "image/png".equals(mimeType) ? "image/png" : "image/jpeg";
            String ext = mime.equals("image/png") ? ".png" : ".jpg";
            String name = fileName == null ? "" : fileName.replaceAll("[^A-Za-z0-9._-]", "_");
            if (name.isEmpty()) name = "camera-scan";
            if (!name.endsWith(ext)) name += ext;

            ContentResolver resolver = getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, mime);
            values.put(MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/Camera Detector");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);

            Uri uri = null;
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return false;
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null) throw new IllegalStateException("no output stream");
                    out.write(bytes);
                }
                values.clear();
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
                resolver.update(uri, values, null, null);
                return true;
            } catch (Exception e) {
                if (uri != null) resolver.delete(uri, null, null);
                return false;
            }
        }
    }
}
