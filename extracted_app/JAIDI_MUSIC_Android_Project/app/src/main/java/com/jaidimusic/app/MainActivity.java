package com.jaidimusic.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import java.io.ByteArrayOutputStream;
import android.graphics.BitmapFactory;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.media.AudioManager;
import android.net.Uri;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaMetadataRetriever;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaPlayer;
import java.nio.ByteBuffer;
import android.media.RingtoneManager;
import android.provider.Settings;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.LruCache;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.jaidimusic.app.data.MediaScannerHelper;
import com.jaidimusic.app.model.SongItem;
import com.jaidimusic.app.service.MusicPlaybackService;

import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.jaudiotagger.tag.images.Artwork;
import org.jaudiotagger.tag.images.ArtworkFactory;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    private static final String HOME_COVER_FILE = "user_cover.png";
    private static final String PROFILE_AVATAR_FILE = "avatar_saved.png";
    private static final String KEY_HOME_COVER_PATH = "home_cover_path";
    private static final String KEY_PROFILE_AVATAR_PATH = "profile_avatar_path";
    private static final String KEY_SEEKBAR_STYLE = "seekbar_style";
    private static final String KEY_APP_THEME = "app_theme";
    private static final String KEY_HIDDEN_FOLDERS = "hidden_folders";

    private WebView webView;
    private View splashOverlay;
    private boolean splashDismissed = false;
    private long splashShownAtMs = 0L;
    private final Runnable splashTimeoutRunnable = this::dismissSplashOverlay;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(3);

    private List<SongItem> scannedSongs = new ArrayList<>();
    private MusicPlaybackService playbackService;
    private boolean serviceBound = false;
    private boolean pendingScanAfterPermission = false;
    private ValueCallback<Uri[]> fileChooserCallback;

    // Separate fast thumbnail cache (10MB ~ 1000 covers) + full-res cache (6MB)
    private final LruCache<String, byte[]> thumbCache = new LruCache<String, byte[]>(16 * 1024 * 1024) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull byte[] value) {
            return value.length;
        }
    };
    private final LruCache<String, byte[]> fullArtCache = new LruCache<String, byte[]>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull byte[] value) {
            return value.length;
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (playbackService != null && playbackService.isPlaying()) {
                pushPlaybackState();
                mainHandler.postDelayed(this, 500);
            }
        }
    };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            MusicPlaybackService.LocalBinder binder = (MusicPlaybackService.LocalBinder) service;
            playbackService = binder.getService();
            serviceBound = true;
            playbackService.setListener(() -> mainHandler.post(() -> {
                pushPlaybackState();
                mainHandler.removeCallbacks(progressTicker);
                if (playbackService != null && playbackService.isPlaying()) {
                    mainHandler.postDelayed(progressTicker, 500);
                }
            }));
            playbackService.setVisualizerListener(bands -> {
                if (bands == null || bands.length == 0 || webView == null) return;
                StringBuilder sb = new StringBuilder(bands.length * 6 + 2);
                sb.append('[');
                for (int i = 0; i < bands.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(String.format(java.util.Locale.US, "%.2f", bands[i]));
                }
                sb.append(']');
                final String payload = sb.toString();
                mainHandler.post(() -> evalJs("window.__jaidiOnVisualizerData && window.__jaidiOnVisualizerData(" + payload + ");"));
            });
            playbackService.startVisualizerIfPermitted();
            pushPlaybackState();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            if (playbackService != null) {
                playbackService.setVisualizerListener(null);
            }
            serviceBound = false;
            playbackService = null;
        }
    };

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (playbackService != null && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    playbackService.startVisualizerIfPermitted();
                }
                boolean audioGranted = hasAudioPermission();
                if (audioGranted) {
                    if (pendingScanAfterPermission) {
                        pendingScanAfterPermission = false;
                        runMediaScan();
                    }
                } else {
                    pendingScanAfterPermission = false;
                    showNativeToast("Storage/Audio permission required to scan songs.");
                    evalJs("window.__jaidiOnSongsLoaded && window.__jaidiOnSongsLoaded([]);");
                }
            });

    private final ActivityResultLauncher<Intent> homeImageLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (res.getResultCode() == RESULT_OK && res.getData() != null && res.getData().getData() != null) {
                    Uri uri = res.getData().getData();
                    ioExecutor.execute(() -> saveHomeCoverFromUri(uri));
                }
            });

    private final ActivityResultLauncher<Intent> webFileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (fileChooserCallback == null) return;
                Uri[] results = null;
                if (res.getResultCode() == RESULT_OK && res.getData() != null) {
                    if (res.getData().getData() != null) {
                        Uri picked = res.getData().getData();
                        try {
                            int flags = res.getData().getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
                            if (flags != 0) getContentResolver().takePersistableUriPermission(picked, flags);
                        } catch (Exception ignored) {}
                        results = new Uri[]{picked};
                    } else if (res.getData().getClipData() != null && res.getData().getClipData().getItemCount() > 0) {
                        Uri clipUri = res.getData().getClipData().getItemAt(0).getUri();
                        if (clipUri != null) results = new Uri[]{clipUri};
                    }
                }
                fileChooserCallback.onReceiveValue(results);
                fileChooserCallback = null;
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.BLACK);
        getWindow().setNavigationBarColor(Color.BLACK);
        WindowInsetsControllerCompat insetsCtrl =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (insetsCtrl != null) {
            insetsCtrl.setAppearanceLightStatusBars(false);
            insetsCtrl.setAppearanceLightNavigationBars(false);
        }

        setContentView(R.layout.activity_main);

        View root = findViewById(R.id.rootContainer);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        splashOverlay = findViewById(R.id.splashOverlay);
        splashShownAtMs = System.currentTimeMillis();
        mainHandler.postDelayed(splashTimeoutRunnable, 2400);

        webView = findViewById(R.id.webView);
        configureWebView();

        // Start + bind foreground playback service so audio keeps playing in background
        Intent svcIntent = new Intent(this, MusicPlaybackService.class);
        startService(svcIntent);
        bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE);

        // Request notification permission politely on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            // Will request alongside audio permission when scan starts
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView != null) {
                    webView.evaluateJavascript(
                        "(function(){ return window.__jaidiHandleBackPress ? window.__jaidiHandleBackPress() : false; })()",
                        value -> {
                            if (!"true".equals(value)) {
                                moveTaskToBack(true);
                            }
                        }
                    );
                } else {
                    moveTaskToBack(true);
                }
            }
        });

        webView.loadUrl(APP_URL);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        webView.setBackgroundColor(Color.parseColor("#0B1026"));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new JaidiBridge(), "JaidiNative");

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null || !APP_HOST.equals(uri.getHost())) {
                    return null;
                }
                String path = uri.getPath();
                if (path == null) path = "/";

                if ("/jaidi-art".equals(path)) {
                    return handleArtworkRequest(uri);
                }
                if ("/home-cover".equals(path)) {
                    return handleHomeCoverRequest();
                }
                if ("/profile-avatar".equals(path)) {
                    return handleProfileAvatarRequest();
                }
                return handleLocalAssetRequest(path);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                long elapsed = System.currentTimeMillis() - splashShownAtMs;
                long waitMs = Math.max(0L, 1100L - elapsed);
                mainHandler.postDelayed(splashTimeoutRunnable, waitMs);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                return uri == null || !APP_HOST.equals(uri.getHost());
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView wv, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = callback;
                try {
                    Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("image/*");
                    pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                    webFileChooserLauncher.launch(Intent.createChooser(pick, "Choose Cover Image"));
                    return true;
                } catch (Exception e) {
                    fileChooserCallback = null;
                    return false;
                }
            }
        });
    }

    private WebResourceResponse handleArtworkRequest(Uri uri) {
        String filePath = uri.getQueryParameter("path");
        String version = uri.getQueryParameter("v");
        boolean wantThumb = "1".equals(uri.getQueryParameter("thumb"));
        if (filePath == null || filePath.isEmpty()) {
            return notFoundResponse();
        }
        String cacheKey = filePath + ":" + (version != null ? version : "1");
        if (wantThumb) {
            byte[] thumb = thumbCache.get(cacheKey);
            if (thumb == null) {
                byte[] raw = MediaScannerHelper.extractEmbeddedArtwork(this, filePath);
                if (raw != null && raw.length > 0) {
                    thumb = makeThumbnailBytes(raw, 512);
                    if (thumb != null && thumb.length > 0) {
                        thumbCache.put(cacheKey, thumb);
                    }
                }
            }
            if (thumb == null || thumb.length == 0) {
                return notFoundResponse();
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "public, max-age=604800");
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            return new WebResourceResponse("image/jpeg", null, 200, "OK", headers, new ByteArrayInputStream(thumb));
        }

        byte[] bytes = fullArtCache.get(cacheKey);
        if (bytes == null) {
            bytes = MediaScannerHelper.extractEmbeddedArtwork(this, filePath);
            if (bytes != null && bytes.length > 0 && bytes.length <= 1536 * 1024) {
                fullArtCache.put(cacheKey, bytes);
            }
        }
        if (bytes == null || bytes.length == 0) {
            return notFoundResponse();
        }
        String mime = MediaScannerHelper.detectImageMime(bytes);
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "public, max-age=604800");
        headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
        return new WebResourceResponse(mime, null, 200, "OK", headers, new ByteArrayInputStream(bytes));
    }

    private byte[] makeThumbnailBytes(byte[] raw, int targetPx) {
        Bitmap bmp = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            int sample = 1;
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxDim / sample > targetPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) return raw;
            if (bmp.getWidth() > targetPx || bmp.getHeight() > targetPx) {
                float scale = (float) targetPx / Math.max(bmp.getWidth(), bmp.getHeight());
                int nw = Math.max(1, Math.round(bmp.getWidth() * scale));
                int nh = Math.max(1, Math.round(bmp.getHeight() * scale));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                if (scaled != bmp) {
                    bmp.recycle();
                    bmp = scaled;
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    private WebResourceResponse handleHomeCoverRequest() {
        SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
        String savedPath = sp.getString(KEY_HOME_COVER_PATH, "");
        File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), HOME_COVER_FILE);
        if (!file.exists()) {
            return notFoundResponse();
        }
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            String mime = file.getName().toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg";
            try (FileInputStream fis = new FileInputStream(file);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                }
                return new WebResourceResponse(mime, null, 200, "OK", headers, new java.io.ByteArrayInputStream(bos.toByteArray()));
            }
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse handleProfileAvatarRequest() {
        SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
        String savedPath = sp.getString(KEY_PROFILE_AVATAR_PATH, "");
        File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), PROFILE_AVATAR_FILE);
        if (!file.exists()) {
            return notFoundResponse();
        }
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            headers.put("Pragma", "no-cache");
            headers.put("Expires", "0");
            String mime = file.getName().toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg";
            return new WebResourceResponse(mime, null, 200, "OK", headers, new FileInputStream(file));
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse handleLocalAssetRequest(String rawPath) {
        String rel = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        if (rel.isEmpty()) rel = "index.html";
        if (rel.contains("..") || rel.contains("\\")) {
            return notFoundResponse();
        }
        try {
            InputStream is = getAssets().open("www/" + rel);
            String mime = guessMime(rel);
            String encoding = isTextMime(mime) ? "UTF-8" : null;
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            return new WebResourceResponse(mime, encoding, 200, "OK", headers, is);
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse notFoundResponse() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers,
                new ByteArrayInputStream(new byte[0]));
    }

    private String guessMime(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        return "application/octet-stream";
    }

    private boolean isTextMime(String mime) {
        return mime.startsWith("text/") || "application/json".equals(mime) || "image/svg+xml".equals(mime);
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRequiredPermissionsAndScan() {
        pendingScanAfterPermission = true;
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_AUDIO);
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
        }
        permissionLauncher.launch(perms.toArray(new String[0]));
    }

    
    private MediaPlayer ringtonePreviewPlayer = null;
    private Runnable ringtonePreviewTicker = null;

    private void releaseRingtonePreview() {
        if (ringtonePreviewTicker != null) {
            mainHandler.removeCallbacks(ringtonePreviewTicker);
            ringtonePreviewTicker = null;
        }
        if (ringtonePreviewPlayer != null) {
            try {
                if (ringtonePreviewPlayer.isPlaying()) ringtonePreviewPlayer.stop();
            } catch (Exception ignored) {}
            try {
                ringtonePreviewPlayer.release();
            } catch (Exception ignored) {}
            ringtonePreviewPlayer = null;
        }
    }

    private File trimAudioFile(String filePath, long startMs, long endMs) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        try {
            if (filePath != null && filePath.startsWith("content://")) {
                extractor.setDataSource(this, Uri.parse(filePath), null);
            } else {
                File src = new File(filePath);
                if (src.exists() && src.canRead()) {
                    extractor.setDataSource(src.getAbsolutePath());
                } else {
                    String uriStr = MediaScannerHelper.lookupContentUri(filePath);
                    if (uriStr == null) throw new Exception("Source audio URI not found");
                    extractor.setDataSource(this, Uri.parse(uriStr), null);
                }
            }

            int audioTrack = -1;
            MediaFormat format = null;
            String mime = "";
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String m = f.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("audio/")) {
                    audioTrack = i;
                    format = f;
                    mime = m.toLowerCase();
                    break;
                }
            }
            if (audioTrack < 0 || format == null) {
                throw new Exception("No audio track found");
            }

            extractor.selectTrack(audioTrack);
            long startUs = Math.max(0L, startMs * 1000L);
            long endUs = Math.max(startUs + 500_000L, endMs * 1000L);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);

            int maxBuf = 256 * 1024;
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                maxBuf = Math.max(maxBuf, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE));
            }
            ByteBuffer buffer = ByteBuffer.allocate(maxBuf);

            if (mime.contains("mpeg")) {
                // MP3 frames are self-contained: copy exact frame bytes between startUs and endUs
                File outFile = new File(getCacheDir(), "jaidi_trim_" + System.currentTimeMillis() + ".mp3");
                byte[] chunk = new byte[maxBuf];
                try (OutputStream out = new FileOutputStream(outFile)) {
                    while (true) {
                        buffer.clear();
                        int sampleSize = extractor.readSampleData(buffer, 0);
                        if (sampleSize < 0) break;
                        long sampleTimeUs = extractor.getSampleTime();
                        if (sampleTimeUs > endUs) break;
                        if (sampleTimeUs >= startUs) {
                            buffer.position(0);
                            buffer.get(chunk, 0, sampleSize);
                            out.write(chunk, 0, sampleSize);
                        }
                        extractor.advance();
                    }
                    out.flush();
                }
                if (outFile.length() == 0) {
                    outFile.delete();
                    throw new Exception("Trimmed MP3 segment was empty");
                }
                return outFile;
            } else {
                // AAC / M4A / MP4 muxing via native MediaMuxer
                File outFile = new File(getCacheDir(), "jaidi_trim_" + System.currentTimeMillis() + ".m4a");
                MediaMuxer muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                try {
                    int muxTrack = muxer.addTrack(format);
                    muxer.start();
                    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                    long baseTimeUs = -1L;
                    while (true) {
                        buffer.clear();
                        int sampleSize = extractor.readSampleData(buffer, 0);
                        if (sampleSize < 0) break;
                        long sampleTimeUs = extractor.getSampleTime();
                        if (sampleTimeUs > endUs) break;
                        if (sampleTimeUs >= startUs) {
                            if (baseTimeUs < 0L) baseTimeUs = sampleTimeUs;
                            info.offset = 0;
                            info.size = sampleSize;
                            info.presentationTimeUs = Math.max(0L, sampleTimeUs - baseTimeUs);
                            info.flags = extractor.getSampleFlags();
                            muxer.writeSampleData(muxTrack, buffer, info);
                        }
                        extractor.advance();
                    }
                    muxer.stop();
                } finally {
                    try { muxer.release(); } catch (Exception ignored) {}
                }
                if (outFile.length() == 0) {
                    outFile.delete();
                    throw new Exception("Trimmed audio segment was empty");
                }
                return outFile;
            }
        } finally {
            try { extractor.release(); } catch (Exception ignored) {}
        }
    }

    private void applyThemeSystemBars(String theme) {
        try {
            int barColor = Color.parseColor("#0B1026");
            boolean lightIcons = false;
            if ("amoled".equals(theme)) {
                barColor = Color.BLACK;
                lightIcons = false;
            } else if ("white".equals(theme)) {
                barColor = Color.WHITE;
                lightIcons = true;
            }
            getWindow().setStatusBarColor(barColor);
            getWindow().setNavigationBarColor(barColor);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                View decor = getWindow().getDecorView();
                int flags = decor.getSystemUiVisibility();
                if (lightIcons) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                decor.setSystemUiVisibility(flags);
            }
        } catch (Exception ignored) {}
    }

    private void runMediaScan() {
        ioExecutor.execute(() -> {
            List<SongItem> items = MediaScannerHelper.scanAllAudio(MainActivity.this);
            scannedSongs = items;
            String json = MediaScannerHelper.toJsonArray(items).toString();
            mainHandler.post(() -> {
                evalJs("window.__jaidiOnSongsLoaded && window.__jaidiOnSongsLoaded(" + json + ");");
                if (items.isEmpty()) {
                    showNativeToast("No audio files found on device.");
                }
            });
        });
    }

    private void pushPlaybackState() {
        if (playbackService == null || webView == null) return;
        String stateJson = playbackService.buildStateJson().toString();
        evalJs("window.__jaidiOnPlaybackUpdate && window.__jaidiOnPlaybackUpdate(" + stateJson + ");");
    }

    private void saveHomeCoverFromUri(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return;
            ByteArrayOutputStream rawBuf = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) rawBuf.write(buf, 0, n);
            byte[] rawBytes = rawBuf.toByteArray();
            byte[] optimized = makeThumbnailBytes(rawBytes, 1080);
            byte[] toWrite = (optimized != null && optimized.length > 0) ? optimized : rawBytes;
            File outFile = new File(getFilesDir(), HOME_COVER_FILE);
            try (OutputStream out = new FileOutputStream(outFile)) {
                out.write(toWrite);
            }
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString(KEY_HOME_COVER_PATH, outFile.getAbsolutePath()).apply();
            String url = "https://" + APP_HOST + "/home-cover?v=" + System.currentTimeMillis();
            mainHandler.post(() -> {
                evalJs("window.__jaidiOnHomeImageChanged && window.__jaidiOnHomeImageChanged(" + JSONObject.quote(url) + ");");
                showNativeToast("Home cover image updated.");
            });
        } catch (Exception e) {
            showNativeToast("Could not save selected image.");
        }
    }

    private void saveArtworkToGalleryInternal(String filePath, String title) {
        ioExecutor.execute(() -> {
            byte[] bytes = MediaScannerHelper.extractEmbeddedArtwork(this, filePath);
            if (bytes == null || bytes.length == 0) {
                showNativeToast("No embedded artwork in this song.");
                return;
            }
            String mime = MediaScannerHelper.detectImageMime(bytes);
            String ext = "image/png".equals(mime) ? ".png" : ".jpg";
            String safeTitle = (title == null ? "cover" : title).replaceAll("[^a-zA-Z0-9\u0980-\u09FF_-]+", "_");
            String fileName = "JAIDI_" + safeTitle + "_" + System.currentTimeMillis() + ext;

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                    values.put(MediaStore.Images.Media.MIME_TYPE, mime);
                    values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/JaidiMusic");
                    Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) throw new IllegalStateException("Insert failed");
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new IllegalStateException("Stream null");
                        out.write(bytes);
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "JaidiMusic");
                    if (!dir.exists()) dir.mkdirs();
                    File outFile = new File(dir, fileName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                    }
                    MediaScannerConnection.scanFile(this, new String[]{outFile.getAbsolutePath()}, new String[]{mime}, null);
                }
                showNativeToast("Saved to Pictures/JaidiMusic");
            } catch (Exception e) {
                showNativeToast("Could not save image to gallery.");
            }
        });
    }

    private void savePermanentTagInternal(String filePath, String title, String artist, String album, String newCoverBase64) {
        ioExecutor.execute(() -> {
            if (filePath == null || filePath.startsWith("content://")) {
                showNativeToast("Cannot edit read-only URI directly on this Android version.");
                notifyTagSaved(filePath, false, title, artist, album, System.currentTimeMillis());
                return;
            }
            File audioFileRef = new File(filePath);
            if (!audioFileRef.exists() || !audioFileRef.canWrite()) {
                showNativeToast("Android storage blocked writing to this file location.");
                notifyTagSaved(filePath, false, title, artist, album, System.currentTimeMillis());
                return;
            }

            File tempArt = null;
            try {
                AudioFile f = AudioFileIO.read(audioFileRef);
                Tag tag = f.getTagOrCreateAndSetDefault();
                if (title != null && !title.isEmpty()) tag.setField(FieldKey.TITLE, title);
                if (artist != null && !artist.isEmpty()) tag.setField(FieldKey.ARTIST, artist);
                if (album != null && !album.isEmpty()) tag.setField(FieldKey.ALBUM, album);

                if (newCoverBase64 != null && !newCoverBase64.isEmpty()) {
                    String pure = newCoverBase64.contains(",")
                            ? newCoverBase64.substring(newCoverBase64.indexOf(",") + 1)
                            : newCoverBase64;
                    byte[] imgBytes = Base64.decode(pure, Base64.DEFAULT);
                    String mime = MediaScannerHelper.detectImageMime(imgBytes);
                    String ext = "image/png".equals(mime) ? ".png" : ".jpg";
                    tempArt = new File(getCacheDir(), "jaidi_temp_cover_" + System.currentTimeMillis() + ext);
                    try (FileOutputStream fos = new FileOutputStream(tempArt)) {
                        fos.write(imgBytes);
                    }
                    Artwork artwork = ArtworkFactory.createArtworkFromFile(tempArt);
                    tag.deleteArtworkField();
                    tag.setField(artwork);
                }

                f.commit();

                long newMod = System.currentTimeMillis();
                MediaScannerConnection.scanFile(this, new String[]{filePath}, null, null);

                // Invalidate cached art entry and update in-memory lists
                thumbCache.evictAll();
                fullArtCache.evictAll();
                for (SongItem s : scannedSongs) {
                    if (filePath.equals(s.filePath)) {
                        s.title = title;
                        s.artist = artist;
                        s.album = album;
                        s.lastModified = newMod;
                    }
                }
                if (playbackService != null) {
                    playbackService.updateSongMetadata(filePath, title, artist, album, newMod);
                }

                showNativeToast("Artwork & tags saved permanently!");
                notifyTagSaved(filePath, true, title, artist, album, newMod);
            } catch (Throwable t) {
                showNativeToast("Could not write tags into this audio file.");
                notifyTagSaved(filePath, false, title, artist, album, System.currentTimeMillis());
            } finally {
                if (tempArt != null && tempArt.exists()) {
                    tempArt.delete();
                }
            }
        });
    }

    private void notifyTagSaved(String filePath, boolean ok, String title, String artist, String album, long lastMod) {
        String js = "window.__jaidiOnTagSaved && window.__jaidiOnTagSaved("
                + JSONObject.quote(filePath != null ? filePath : "") + ","
                + ok + ","
                + JSONObject.quote(title != null ? title : "") + ","
                + JSONObject.quote(artist != null ? artist : "") + ","
                + JSONObject.quote(album != null ? album : "") + ","
                + lastMod + ");";
        evalJs(js);
    }

    private void dismissSplashOverlay() {
        if (splashDismissed) return;
        splashDismissed = true;
        mainHandler.removeCallbacks(splashTimeoutRunnable);
        try {
            String theme = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .getString(KEY_APP_THEME, "default");
            applyThemeSystemBars(theme);
        } catch (Throwable ignored) {}
        if (splashOverlay == null) return;
        final View overlay = splashOverlay;
        overlay.animate()
                .alpha(0f)
                .setDuration(320L)
                .withEndAction(() -> {
                    try {
                        overlay.setVisibility(View.GONE);
                        overlay.setAlpha(1f);
                    } catch (Throwable ignored) {}
                })
                .start();
    }

    private void evalJs(String js) {
        mainHandler.post(() -> {
            try {
                if (webView != null && !isFinishing() && !isDestroyed()) {
                    webView.evaluateJavascript(js, null);
                }
            } catch (Throwable ignored) {}
        });
    }

    private void showNativeToast(String msg) {
        mainHandler.post(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    // Native JavaScript bridge matching src/utils/nativeBridge.ts
    public class JaidiBridge {
        @JavascriptInterface
        public boolean isNativeApp() {
            return true;
        }

        @JavascriptInterface
        public void scanMedia() {
            mainHandler.post(() -> {
                if (hasAudioPermission()) {
                    runMediaScan();
                } else {
                    requestRequiredPermissionsAndScan();
                }
            });
        }

        @JavascriptInterface
        public String getCachedSongsJson() {
            return MediaScannerHelper.getCachedSongsJson(MainActivity.this);
        }

        @JavascriptInterface
        public void playSong(String filePath, String queueJson, int index) {
            mainHandler.post(() -> {
                if (playbackService == null) return;
                List<SongItem> targetQueue = new ArrayList<>();
                if (queueJson != null && !queueJson.trim().isEmpty()) {
                    try {
                        JSONArray arr = new JSONArray(queueJson);
                        for (int i = 0; i < arr.length(); i++) {
                            SongItem item = SongItem.fromJson(arr.optJSONObject(i));
                            if (item != null) {
                                item.contentUri = MediaScannerHelper.lookupContentUri(item.filePath);
                                targetQueue.add(item);
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (targetQueue.isEmpty()) {
                    targetQueue.addAll(scannedSongs);
                }
                if (targetQueue.isEmpty()) {
                    try {
                        JSONArray cached = new JSONArray(MediaScannerHelper.getCachedSongsJson(MainActivity.this));
                        for (int i = 0; i < cached.length(); i++) {
                            SongItem item = SongItem.fromJson(cached.optJSONObject(i));
                            if (item != null) targetQueue.add(item);
                        }
                    } catch (Exception ignored) {}
                }
                int resolvedIndex = Math.max(0, Math.min(index, Math.max(0, targetQueue.size() - 1)));
                if (filePath != null && !filePath.isEmpty()) {
                    for (int i = 0; i < targetQueue.size(); i++) {
                        if (filePath.equals(targetQueue.get(i).filePath)) {
                            resolvedIndex = i;
                            break;
                        }
                    }
                }
                playbackService.setQueueAndPlay(targetQueue, resolvedIndex);
            });
        }

        @JavascriptInterface
        public void togglePlayPause() {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.togglePlayPause();
            });
        }

        @JavascriptInterface
        public void playNext() {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.playNext();
            });
        }

        @JavascriptInterface
        public void playPrevious() {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.playPrevious();
            });
        }

        @JavascriptInterface
        public void seekTo(double positionMs) {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.seekTo(Math.round(positionMs));
            });
        }

        @JavascriptInterface
        public void setShuffle(boolean enabled) {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.setShuffle(enabled);
            });
        }

        @JavascriptInterface
        public void setRepeatMode(String mode) {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.setRepeatMode(mode);
            });
        }

        @JavascriptInterface
        public void saveArtworkToGallery(String filePath, String title) {
            saveArtworkToGalleryInternal(filePath, title);
        }

        @JavascriptInterface
        public void pickHomeImage() {
            mainHandler.post(() -> {
                try {
                    Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("image/*");
                    homeImageLauncher.launch(Intent.createChooser(pick, "Choose Home Image"));
                } catch (Exception e) {
                    showNativeToast("Unable to open gallery.");
                }
            });
        }

        @JavascriptInterface
        public String getHomeImageUrl() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_HOME_COVER_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), HOME_COVER_FILE);
            if (!file.exists()) return "";
            return "https://" + APP_HOST + "/home-cover?v=" + file.lastModified();
        }

        @JavascriptInterface
        public void resetHomeImage() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_HOME_COVER_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), HOME_COVER_FILE);
            if (file.exists()) file.delete();
            sp.edit().remove(KEY_HOME_COVER_PATH).apply();
        }

        @JavascriptInterface
        public void saveProfileAvatarBase64(String base64Data) {
            ioExecutor.execute(() -> {
                if (base64Data == null || base64Data.isEmpty()) return;
                try {
                    String pure = base64Data.contains(",") ? base64Data.substring(base64Data.indexOf(",") + 1) : base64Data;
                    byte[] rawBytes = Base64.decode(pure, Base64.DEFAULT);
                    File outFile = new File(getFilesDir(), PROFILE_AVATAR_FILE);
                    android.graphics.Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length);
                    try (OutputStream out = new FileOutputStream(outFile)) {
                        if (decoded != null) {
                            decoded.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
                            decoded.recycle();
                        } else {
                            out.write(rawBytes);
                        }
                        out.flush();
                    }
                    getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_PROFILE_AVATAR_PATH, outFile.getAbsolutePath()).commit();
                    String url = "https://" + APP_HOST + "/profile-avatar?v=" + System.currentTimeMillis();
                    runOnUiThread(() -> { if (webView != null) webView.clearCache(false); });
                    evalJs("window.__jaidiOnProfileAvatarChanged && window.__jaidiOnProfileAvatarChanged(" + JSONObject.quote(url) + ");");
                    showNativeToast("Profile photo saved.");
                } catch (Exception e) {
                    showNativeToast("Could not save profile photo.");
                }
            });
        }

        @JavascriptInterface
        public String getProfileAvatarUrl() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_PROFILE_AVATAR_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), PROFILE_AVATAR_FILE);
            if (!file.exists()) return "";
            return "https://" + APP_HOST + "/profile-avatar?v=" + System.currentTimeMillis();
        }

        @JavascriptInterface
        public void resetProfileAvatar() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_PROFILE_AVATAR_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), PROFILE_AVATAR_FILE);
            if (file.exists()) file.delete();
            sp.edit().remove(KEY_PROFILE_AVATAR_PATH).apply();
        }

        @JavascriptInterface
        public void savePermanentTag(String filePath, String title, String artist, String album, String newCoverBase64) {
            savePermanentTagInternal(filePath, title, artist, album, newCoverBase64);
        }

        @JavascriptInterface
        public void showToast(String message) {
            showNativeToast(message);
        }

        @JavascriptInterface
        public void moveAudioFile(String filePath, String targetFolder) {
            ioExecutor.execute(() -> {
                if (filePath == null || targetFolder == null || targetFolder.trim().isEmpty()) return;
                try {
                    File src = new File(filePath);
                    if (!src.exists()) {
                        showNativeToast("Source file not found.");
                        return;
                    }
                    File musicRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC);
                    File destDir = new File(musicRoot, targetFolder.trim());
                    if (!destDir.exists()) destDir.mkdirs();
                    File dst = new File(destDir, src.getName());
                    if (src.renameTo(dst)) {
                        android.media.MediaScannerConnection.scanFile(
                            MainActivity.this,
                            new String[]{src.getAbsolutePath(), dst.getAbsolutePath()},
                            null,
                            (p, u) -> runMediaScan()
                        );
                        showNativeToast("Moved to " + targetFolder.trim());
                    } else {
                        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                        }
                        src.delete();
                        android.media.MediaScannerConnection.scanFile(
                            MainActivity.this,
                            new String[]{src.getAbsolutePath(), dst.getAbsolutePath()},
                            null,
                            (p, u) -> runMediaScan()
                        );
                        showNativeToast("Moved to " + targetFolder.trim());
                    }
                } catch (Exception e) {
                    showNativeToast("Could not move file (storage permission needed).");
                }
            });
        }

        @JavascriptInterface
        public void copyAudioFile(String filePath, String targetFolder) {
            ioExecutor.execute(() -> {
                if (filePath == null || targetFolder == null || targetFolder.trim().isEmpty()) return;
                try {
                    File src = new File(filePath);
                    if (!src.exists()) {
                        showNativeToast("Source file not found.");
                        return;
                    }
                    File musicRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC);
                    File destDir = new File(musicRoot, targetFolder.trim());
                    if (!destDir.exists()) destDir.mkdirs();
                    File dst = new File(destDir, src.getName());
                    try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                    }
                    android.media.MediaScannerConnection.scanFile(
                        MainActivity.this,
                        new String[]{dst.getAbsolutePath()},
                        null,
                        (p, u) -> runMediaScan()
                    );
                    showNativeToast("Copied to " + targetFolder.trim());
                } catch (Exception e) {
                    showNativeToast("Could not copy file.");
                }
            });
        }

        @JavascriptInterface
        public void deleteAudioFile(String filePath) {
            ioExecutor.execute(() -> {
                if (filePath == null || filePath.trim().isEmpty()) return;
                try {
                    File f = new File(filePath);
                    boolean deleted = !f.exists() || f.delete();
                    if (deleted) {
                        getContentResolver().delete(
                            android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            android.provider.MediaStore.Audio.Media.DATA + "=?",
                            new String[]{filePath}
                        );
                        showNativeToast("Song deleted.");
                        runMediaScan();
                    } else {
                        showNativeToast("Could not delete file from storage.");
                    }
                } catch (Exception e) {
                    showNativeToast("Delete requires storage access permission.");
                }
            });
        }

        @JavascriptInterface
        public String getSeekbarStyle() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            return sp.getString(KEY_SEEKBAR_STYLE, "waveform");
        }

        @JavascriptInterface
        public void setSeekbarStyle(String style) {
            if (style == null) return;
            String normalized = style.trim().toLowerCase();
            if (!"waveform".equals(normalized) && !"classic".equals(normalized) && !"welding".equals(normalized)) {
                return;
            }
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                .edit().putString(KEY_SEEKBAR_STYLE, normalized).apply();
        }

        @JavascriptInterface
        public int getVolumePercent() {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return 75;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            return Math.round((cur * 100f) / max);
        }

        @JavascriptInterface
        public void setVolumePercent(int percent) {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            int clamped = Math.max(0, Math.min(100, percent));
            int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            int target = Math.round((clamped * max) / 100f);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
        }

        @JavascriptInterface
        public String getAppTheme() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            return sp.getString(KEY_APP_THEME, "default");
        }

        @JavascriptInterface
        public void setAppTheme(String theme) {
            String normalized = ("amoled".equals(theme) || "white".equals(theme)) ? theme : "default";
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString(KEY_APP_THEME, normalized).apply();
            runOnUiThread(() -> applyThemeSystemBars(normalized));
        }

        @JavascriptInterface
        public String getHiddenFoldersJson() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            return sp.getString(KEY_HIDDEN_FOLDERS, "[]");
        }

        @JavascriptInterface
        public void setHiddenFoldersJson(String json) {
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString(KEY_HIDDEN_FOLDERS, json != null ? json : "[]").apply();
        }

        @JavascriptInterface
        public void setAudioParams(double speed, double pitch, int crossfadeSec, boolean gapless) {
            float s = (float) Math.max(0.5, Math.min(2.0, speed));
            float p = (float) Math.max(0.5, Math.min(2.0, pitch));
            int cf = Math.max(0, Math.min(6, crossfadeSec));
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putFloat(MusicPlaybackService.KEY_SPEED, s)
                    .putFloat(MusicPlaybackService.KEY_PITCH, p)
                    .putInt(MusicPlaybackService.KEY_CROSSFADE_SEC, cf)
                    .putBoolean(MusicPlaybackService.KEY_GAPLESS, gapless)
                    .apply();
            if (playbackService != null) {
                playbackService.updateAudioParams(s, p, cf, gapless);
            }
        }

        @JavascriptInterface
        public void setHeadsetOptions(boolean autoPause, boolean autoResume) {
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(MusicPlaybackService.KEY_HEADSET_AUTO_PAUSE, autoPause)
                    .putBoolean(MusicPlaybackService.KEY_HEADSET_AUTO_RESUME, autoResume)
                    .apply();
            if (playbackService != null) {
                playbackService.updateHeadsetOptions(autoPause, autoResume);
            }
        }

        @JavascriptInterface
        public void previewRingtoneSnippet(String filePath, long startMs, long endMs) {
            runOnUiThread(() -> {
                releaseRingtonePreview();
                if (filePath == null || filePath.trim().isEmpty()) {
                    showNativeToast("Audio file unavailable for preview.");
                    return;
                }
                if (playbackService != null && playbackService.isPlaying()) {
                    playbackService.pause();
                }
                try {
                    MediaPlayer mp = new MediaPlayer();
                    ringtonePreviewPlayer = mp;
                    if (filePath.startsWith("content://")) {
                        mp.setDataSource(MainActivity.this, Uri.parse(filePath));
                    } else {
                        File f = new File(filePath);
                        if (f.exists() && f.canRead()) {
                            mp.setDataSource(f.getAbsolutePath());
                        } else {
                            String uriStr = MediaScannerHelper.lookupContentUri(filePath);
                            if (uriStr == null) throw new Exception("Audio URI not found");
                            mp.setDataSource(MainActivity.this, Uri.parse(uriStr));
                        }
                    }
                    final long safeStart = Math.max(0L, startMs);
                    final long safeEnd = Math.max(safeStart + 500L, endMs);
                    mp.setOnPreparedListener(player -> {
                        try {
                            player.seekTo((int) safeStart);
                            player.start();
                            ringtonePreviewTicker = new Runnable() {
                                @Override
                                public void run() {
                                    if (ringtonePreviewPlayer != player) return;
                                    try {
                                        if (!player.isPlaying()) {
                                            evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + safeStart + ", false);");
                                            releaseRingtonePreview();
                                            return;
                                        }
                                        long cur = player.getCurrentPosition();
                                        if (cur >= safeEnd) {
                                            evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + safeStart + ", false);");
                                            releaseRingtonePreview();
                                            return;
                                        }
                                        evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + cur + ", true);");
                                        mainHandler.postDelayed(this, 120);
                                    } catch (Exception ignored) {
                                        releaseRingtonePreview();
                                    }
                                }
                            };
                            mainHandler.post(ringtonePreviewTicker);
                        } catch (Exception e) {
                            releaseRingtonePreview();
                            evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + safeStart + ", false);");
                        }
                    });
                    mp.setOnCompletionListener(player -> {
                        evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + safeStart + ", false);");
                        releaseRingtonePreview();
                    });
                    mp.setOnErrorListener((player, what, extra) -> {
                        evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + safeStart + ", false);");
                        releaseRingtonePreview();
                        showNativeToast("Preview failed for this audio format.");
                        return true;
                    });
                    mp.prepareAsync();
                } catch (Exception e) {
                    releaseRingtonePreview();
                    evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(" + Math.max(0L, startMs) + ", false);");
                    showNativeToast("Could not preview snippet: " + e.getMessage());
                }
            });
        }

        @JavascriptInterface
        public void stopRingtonePreview() {
            runOnUiThread(() -> {
                releaseRingtonePreview();
                evalJs("window.__jaidiOnRingtoneProgress && window.__jaidiOnRingtoneProgress(0, false);");
            });
        }

        @JavascriptInterface
        public void setRingtoneFromTrim(String filePath, long startMs, long endMs, String mode) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(MainActivity.this)) {
                runOnUiThread(() -> {
                    Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                    Toast.makeText(MainActivity.this, "Allow Modify System Settings to save ringtone", Toast.LENGTH_LONG).show();
                    evalJs("window.__jaidiOnRingtoneSaved && window.__jaidiOnRingtoneSaved(false, \"Allow Modify System Settings, then tap Set again.\");");
                });
                return;
            }
            ioExecutor.execute(() -> {
                File trimmed = null;
                try {
                    boolean isAlarm = "alarm".equalsIgnoreCase(mode);
                    trimmed = trimAudioFile(filePath, startMs, endMs);
                    boolean isMp3 = trimmed.getName().toLowerCase().endsWith(".mp3");
                    String displayName = "JAIDI_" + (isAlarm ? "Alarm_" : "Ringtone_") + System.currentTimeMillis() + (isMp3 ? ".mp3" : ".m4a");
                    String mimeType = isMp3 ? "audio/mpeg" : "audio/mp4";

                    ContentValues values = new ContentValues();
                    values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
                    values.put(MediaStore.MediaColumns.TITLE, displayName.replaceFirst("\\.[^.]+$", ""));
                    values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
                    values.put(MediaStore.Audio.Media.IS_RINGTONE, isAlarm ? 0 : 1);
                    values.put(MediaStore.Audio.Media.IS_ALARM, isAlarm ? 1 : 0);
                    values.put(MediaStore.Audio.Media.IS_MUSIC, 0);

                    Uri insertedUri;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        values.put(MediaStore.MediaColumns.RELATIVE_PATH, isAlarm ? Environment.DIRECTORY_ALARMS : Environment.DIRECTORY_RINGTONES);
                        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                        insertedUri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
                        if (insertedUri == null) throw new Exception("MediaStore insert returned null");
                        try (OutputStream out = getContentResolver().openOutputStream(insertedUri);
                             FileInputStream in = new FileInputStream(trimmed)) {
                            if (out == null) throw new Exception("Cannot open MediaStore output stream");
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
                            out.flush();
                        }
                        ContentValues done = new ContentValues();
                        done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                        getContentResolver().update(insertedUri, done, null, null);
                    } else {
                        File pubDir = Environment.getExternalStoragePublicDirectory(
                                isAlarm ? Environment.DIRECTORY_ALARMS : Environment.DIRECTORY_RINGTONES
                        );
                        if (!pubDir.exists()) pubDir.mkdirs();
                        File dest = new File(pubDir, displayName);
                        try (OutputStream out = new FileOutputStream(dest);
                             FileInputStream in = new FileInputStream(trimmed)) {
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) != -1) out.write(buf, 0, len);
                            out.flush();
                        }
                        values.put(MediaStore.MediaColumns.DATA, dest.getAbsolutePath());
                        insertedUri = getContentResolver().insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
                        if (insertedUri == null) throw new Exception("MediaStore insert failed");
                    }

                    int type = isAlarm ? RingtoneManager.TYPE_ALARM : RingtoneManager.TYPE_RINGTONE;
                    RingtoneManager.setActualDefaultRingtoneUri(MainActivity.this, type, insertedUri);
                    String okMsg = (isAlarm ? "Alarm" : "Ringtone") + " saved & applied (" + (startMs / 1000) + "s–" + (endMs / 1000) + "s).";
                    showNativeToast(okMsg);
                    evalJs("window.__jaidiOnRingtoneSaved && window.__jaidiOnRingtoneSaved(true, " + JSONObject.quote(okMsg) + ");");
                } catch (Exception e) {
                    String errMsg = "Could not trim/save: " + (e.getMessage() != null ? e.getMessage() : "Unsupported format");
                    showNativeToast(errMsg);
                    evalJs("window.__jaidiOnRingtoneSaved && window.__jaidiOnRingtoneSaved(false, " + JSONObject.quote(errMsg) + ");");
                } finally {
                    if (trimmed != null && trimmed.exists()) trimmed.delete();
                }
            });
        }

        @JavascriptInterface
        public String getAudioQualityInfo(String filePath) {
            if (filePath == null || filePath.trim().isEmpty()) return "{}";
            String formatLabel = "";
            int bitrateKbps = 0;
            int sampleRateHz = 0;

            String cleanPath = filePath.trim();
            int dotIdx = cleanPath.lastIndexOf('.');
            if (dotIdx >= 0 && dotIdx < cleanPath.length() - 1) {
                String ext = cleanPath.substring(dotIdx + 1).toUpperCase(java.util.Locale.US);
                if (ext.length() <= 5 && ext.matches("[A-Z0-9]+")) {
                    formatLabel = ext;
                }
            }

            MediaExtractor extractor = null;
            try {
                extractor = new MediaExtractor();
                if (cleanPath.startsWith("content://")) {
                    extractor.setDataSource(MainActivity.this, Uri.parse(cleanPath), null);
                } else {
                    File f = new File(cleanPath);
                    if (f.exists() && f.canRead()) {
                        extractor.setDataSource(cleanPath);
                    } else {
                        String mapped = MediaScannerHelper.lookupContentUri(cleanPath);
                        if (mapped != null) {
                            extractor.setDataSource(MainActivity.this, Uri.parse(mapped), null);
                        }
                    }
                }
                int trackCount = extractor.getTrackCount();
                for (int i = 0; i < trackCount; i++) {
                    MediaFormat fmt = extractor.getTrackFormat(i);
                    String mime = fmt.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRateHz = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                        }
                        if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            bitrateKbps = Math.round(fmt.getInteger(MediaFormat.KEY_BIT_RATE) / 1000f);
                        }
                        if (formatLabel.isEmpty()) {
                            if (mime.contains("flac")) formatLabel = "FLAC";
                            else if (mime.contains("mpeg")) formatLabel = "MP3";
                            else if (mime.contains("mp4a") || mime.contains("aac")) formatLabel = "AAC";
                            else if (mime.contains("opus")) formatLabel = "OPUS";
                            else if (mime.contains("vorbis")) formatLabel = "OGG";
                            else if (mime.contains("raw") || mime.contains("wav")) formatLabel = "WAV";
                        }
                        break;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (extractor != null) {
                    try { extractor.release(); } catch (Throwable ignored) {}
                }
            }

            if (bitrateKbps <= 0 || formatLabel.isEmpty()) {
                MediaMetadataRetriever mmr = null;
                try {
                    mmr = new MediaMetadataRetriever();
                    if (cleanPath.startsWith("content://")) {
                        mmr.setDataSource(MainActivity.this, Uri.parse(cleanPath));
                    } else {
                        File f = new File(cleanPath);
                        if (f.exists() && f.canRead()) {
                            mmr.setDataSource(cleanPath);
                        } else {
                            String mapped = MediaScannerHelper.lookupContentUri(cleanPath);
                            if (mapped != null) {
                                mmr.setDataSource(MainActivity.this, Uri.parse(mapped));
                            }
                        }
                    }
                    if (bitrateKbps <= 0) {
                        String brStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE);
                        if (brStr != null && !brStr.isEmpty()) {
                            bitrateKbps = Math.round(Long.parseLong(brStr) / 1000f);
                        }
                    }
                    if (bitrateKbps <= 0 && !cleanPath.startsWith("content://")) {
                        File f = new File(cleanPath);
                        String durStr = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                        if (f.exists() && durStr != null && !durStr.isEmpty()) {
                            long durMs = Long.parseLong(durStr);
                            if (durMs > 0) {
                                bitrateKbps = Math.round((f.length() * 8f) / (durMs / 1000f) / 1000f);
                            }
                        }
                    }
                    if (formatLabel.isEmpty()) {
                        String mime = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
                        if (mime != null) {
                            if (mime.contains("flac")) formatLabel = "FLAC";
                            else if (mime.contains("mpeg")) formatLabel = "MP3";
                            else if (mime.contains("mp4a") || mime.contains("aac")) formatLabel = "AAC";
                            else if (mime.contains("opus")) formatLabel = "OPUS";
                            else if (mime.contains("vorbis")) formatLabel = "OGG";
                            else if (mime.contains("wav")) formatLabel = "WAV";
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (mmr != null) {
                        try { mmr.release(); } catch (Throwable ignored) {}
                    }
                }
            }

            java.util.List<String> parts = new java.util.ArrayList<>();
            if (!formatLabel.isEmpty()) parts.add(formatLabel);
            if (bitrateKbps > 0 && bitrateKbps < 10000) parts.add(bitrateKbps + " kb/s");
            if (sampleRateHz > 0) {
                double khz = sampleRateHz / 1000.0;
                parts.add(String.format(java.util.Locale.US, "%.1f kHz", khz));
            }

            String label = android.text.TextUtils.join(" • ", parts);
            try {
                org.json.JSONObject out = new org.json.JSONObject();
                out.put("format", formatLabel);
                out.put("bitrateKbps", bitrateKbps);
                out.put("sampleRateHz", sampleRateHz);
                out.put("label", label);
                return out.toString();
            } catch (Exception ignored) {
                return "{}";
            }
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            if (url == null || url.trim().isEmpty()) return;
            final String target = url.trim();
            runOnUiThread(() -> {
                try {
                    Intent intent;
                    if (target.startsWith("mailto:")) {
                        intent = new Intent(Intent.ACTION_SENDTO, Uri.parse(target));
                    } else if (target.startsWith("https://") || target.startsWith("http://")) {
                        intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                    } else {
                        return;
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Exception e) {
                    showNativeToast("No app available to open link.");
                }
            });
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) {
                    int dir = (code == KeyEvent.KEYCODE_VOLUME_UP)
                        ? AudioManager.ADJUST_RAISE
                        : AudioManager.ADJUST_LOWER;
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
                    int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    int pct = Math.round((cur * 100f) / max);
                    evalJs("window.__jaidiOnVolumeChange && window.__jaidiOnVolumeChange(" + pct + ");");
                    return true;
                }
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (playbackService != null) {
            pushPlaybackState();
            if (playbackService.isPlaying()) {
                mainHandler.removeCallbacks(progressTicker);
                mainHandler.postDelayed(progressTicker, 500);
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(progressTicker);
        releaseRingtonePreview();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        releaseRingtonePreview();
        mainHandler.removeCallbacksAndMessages(null);
        if (playbackService != null) {
            playbackService.setVisualizerListener(null);
            playbackService.setListener(null);
        }
        if (serviceBound) {
            try {
                unbindService(serviceConnection);
            } catch (Throwable ignored) {}
            serviceBound = false;
        }
        ioExecutor.shutdownNow();
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
    }
}
