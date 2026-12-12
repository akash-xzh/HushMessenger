package app.hushmessenger.extension;

import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Native in-Messenger viewer for shared Facebook Reels, videos, and image/text posts.
 *
 * <ul>
 *   <li>Reels &amp; videos stream directly via {@link VideoView}/{@link MediaPlayer} with native seek,
 *       play/pause, mute, and fullscreen controls, plus the video's author and title/caption shown
 *       as an attachment bar.</li>
 *   <li>Image &amp; text posts display the full caption together with all post images in an inline
 *       gallery with thumbnail strip and counter.</li>
 *   <li>Private or unsupported links automatically fall back to the WebView embed (for videos) or
 *       hand off to the Facebook app so a tap is never swallowed.</li>
 * </ul>
 */
final class FacebookMediaSheet {
    interface Fetcher {
        FacebookMedia.Result fetch(Uri link);
    }

    interface ImageLoader {
        Bitmap load(String url, int maxDim);
    }

    static volatile Fetcher fetcher = FacebookMedia::fetch;
    static volatile ImageLoader imageLoader = FacebookMediaSheet::downloadBitmap;
    static volatile Executor worker = Executors.newCachedThreadPool();
    static volatile FacebookMediaSheet showing;

    private static final long PROGRESS_MS = 250L;
    private static final long HIDE_CONTROLS_MS = 3200L;

    private final Context context;
    private final Uri originalLink;
    private final FacebookMedia.Kind initialKind;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Dialog dialog;
    private LinearLayout root;
    private TextView headerAuthor;
    private TextView headerKind;
    private FrameLayout contentHost;
    private ProgressBar loadingSpinner;
    private LinearLayout captionBox;
    private TextView captionView;

    // Video state
    private VideoView videoView;
    private MediaPlayer activePlayer;
    private FrameLayout videoStage;
    private View videoControls;
    private TextView playPauseBtn;
    private TextView muteBtn;
    private TextView fullscreenBtn;
    private SeekBar seekBar;
    private TextView timeLabel;
    private boolean muted;
    private boolean paused;
    private boolean fullScreen;
    private boolean draggingSeek;
    private boolean triedSdFallback;
    private int videoWidth;
    private int videoHeight;
    private FacebookMedia.Result result;

    // Gallery state
    private final List<Bitmap> loadedBitmaps = new ArrayList<>();
    private ImageView galleryMainImage;
    private TextView galleryCounter;
    private LinearLayout galleryThumbs;
    private int galleryIndex;

    private boolean closed;

    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            updateProgress();
        }
    };

    private final Runnable hideControls = () -> {
        if (videoControls != null && !paused && !draggingSeek) {
            videoControls.setVisibility(View.GONE);
        }
    };

    private FacebookMediaSheet(Context context, Uri originalLink, FacebookMedia.Kind initialKind) {
        this.context = context;
        this.originalLink = originalLink;
        this.initialKind = initialKind;
    }

    static boolean show(Context context, Uri link, FacebookMedia.Kind kind) {
        if (context == null || link == null || kind == FacebookMedia.Kind.NONE) return false;
        FacebookMediaSheet previous = showing;
        if (previous != null) previous.close();
        FacebookMediaSheet sheet = new FacebookMediaSheet(context, link, kind);
        if (!sheet.open()) return false;
        showing = sheet;
        return true;
    }

    private boolean open() {
        try {
            Dialog built = new Dialog(context);
            built.requestWindowFeature(Window.FEATURE_NO_TITLE);
            if (built.getWindow() != null) {
                built.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            }
            built.setContentView(buildRoot());
            built.setOnDismissListener(d -> release());
            built.setOnKeyListener((d, code, event) -> {
                if (code != KeyEvent.KEYCODE_BACK || event.getAction() != KeyEvent.ACTION_UP) return false;
                if (fullScreen) {
                    setFullScreen(false);
                    return true;
                }
                return false;
            });
            dialog = built;
            Window window = built.getWindow();
            if (window != null) {
                window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT);
            }
            ChatJump.showOverChat(built, context);
            if (!built.isShowing()) {
                built.dismiss();
                return false;
            }
            fetchAsync();
            return true;
        } catch (RuntimeException | LinkageError error) {
            Settings.hookFailed(LinkPlayer.KEY, "Can't open the Facebook media viewer", error);
            release();
            return false;
        }
    }

    private void fetchAsync() {
        final Uri target = originalLink;
        final Fetcher currentFetcher = fetcher;
        worker.execute(() -> {
            FacebookMedia.Result fetched = null;
            try {
                fetched = currentFetcher.fetch(target);
            } catch (RuntimeException | LinkageError error) {
                android.util.Log.w("HushMessenger", LinkPlayer.KEY + ": Facebook media fetch threw "
                    + error.getClass().getSimpleName());
            }
            final FacebookMedia.Result done = fetched;
            handler.post(() -> onFetched(done));
        });
    }

    void onFetched(FacebookMedia.Result fetched) {
        if (closed) return;
        this.result = fetched;
        if (fetched == null) {
            fallbackOrHandOff(null);
            return;
        }
        if (loadingSpinner != null) loadingSpinner.setVisibility(View.GONE);

        if (!fetched.author.isEmpty()) {
            headerAuthor.setText(fetched.author);
        } else {
            headerAuthor.setText(fetched.kind == FacebookMedia.Kind.VIDEO ? "Facebook Video" : "Facebook Post");
        }
        headerKind.setText(fetched.kind == FacebookMedia.Kind.VIDEO ? "Facebook Reel / Video" : "Facebook Post");

        if (fetched.kind == FacebookMedia.Kind.VIDEO) {
            if (fetched.hasPlayableVideo()) {
                mountVideo(fetched);
                mountCaption(fetched.caption);
            } else {
                // No progressive MP4 stream found; fall back to WebView embed if available, else Facebook app
                fallbackOrHandOff(fetched.canonicalUrl);
            }
        } else {
            if (!fetched.hasPostContent()) {
                handOff(originalLink);
                return;
            }
            mountCaption(fetched.caption);
            if (!fetched.imageUrls.isEmpty()) {
                mountGallery(fetched.imageUrls);
            } else {
                contentHost.setVisibility(View.GONE);
            }
        }
    }

    private void fallbackOrHandOff(String canonicalUrl) {
        Uri target = (canonicalUrl != null && !canonicalUrl.isEmpty()) ? Uri.parse(canonicalUrl) : originalLink;
        close();
        if (initialKind == FacebookMedia.Kind.VIDEO) {
            LinkPlayer.Embed embed = LinkPlayer.embedFor(target);
            if (embed != null && LinkPlayerSheet.show(context, target, embed)) {
                return;
            }
        }
        handOffExternal(context, originalLink);
    }

    // ---- root layout ----

    private boolean isLight() {
        return MaterialYouTheme.chatIsLight();
    }

    private int cardBg() {
        return isLight() ? 0xFFF5F6F8 : 0xFF1C1E21;
    }

    private int textPrimary() {
        return isLight() ? 0xFF1C1E21 : 0xFFE4E6EB;
    }

    private int textSecondary() {
        return isLight() ? 0xFF65676B : 0xFFB0B3B8;
    }

    private int surfaceBg() {
        return isLight() ? 0xFFEAECEF : 0xFF242526;
    }

    private float density() {
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        return metrics.density <= 0 ? 1f : metrics.density;
    }

    private int dp(int value) {
        return Math.round(value * density());
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(radiusDp));
        bg.setColor(color);
        return bg;
    }

    private View buildRoot() {
        LinearLayout container = new LinearLayout(context);
        this.root = container;
        InvisibleButtons.ownView(container);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setBackground(rounded(cardBg(), 16));
        container.setPadding(dp(12), dp(12), dp(12), dp(12));

        // Header row: Author + Open in Facebook + Close
        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout titleCol = new LinearLayout(context);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        headerAuthor = new TextView(context);
        headerAuthor.setText(initialKind == FacebookMedia.Kind.VIDEO ? "Loading Facebook video…" : "Loading Facebook post…");
        headerAuthor.setTextColor(textPrimary());
        headerAuthor.setTextSize(15);
        headerAuthor.setTypeface(Typeface.DEFAULT_BOLD);
        headerAuthor.setMaxLines(1);
        headerAuthor.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(headerAuthor);

        headerKind = new TextView(context);
        headerKind.setText("Facebook");
        headerKind.setTextColor(textSecondary());
        headerKind.setTextSize(12);
        titleCol.addView(headerKind);

        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1f);
        header.addView(titleCol, titleParams);

        TextView openBtn = new TextView(context);
        openBtn.setText("Open");
        openBtn.setTextColor(Color.WHITE);
        openBtn.setTextSize(12);
        openBtn.setTypeface(Typeface.DEFAULT_BOLD);
        openBtn.setBackground(rounded(0xFF1877F2, 16));
        openBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        openBtn.setOnClickListener(v -> handOff(originalLink));
        LinearLayout.LayoutParams openParams = new LinearLayout.LayoutParams(-2, -2);
        openParams.rightMargin = dp(8);
        header.addView(openBtn, openParams);

        TextView closeBtn = new TextView(context);
        closeBtn.setText("✕");
        closeBtn.setTextColor(textPrimary());
        closeBtn.setTextSize(16);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setBackground(rounded(surfaceBg(), 16));
        closeBtn.setOnClickListener(v -> close());
        header.addView(closeBtn, new LinearLayout.LayoutParams(dp(32), dp(32)));

        container.addView(header, new LinearLayout.LayoutParams(-1, -2));

        // Media stage (Video or Image Gallery)
        contentHost = new FrameLayout(context);
        contentHost.setBackground(rounded(Color.BLACK, 12));
        LinearLayout.LayoutParams hostParams = new LinearLayout.LayoutParams(-1, dp(220));
        hostParams.topMargin = dp(10);
        container.addView(contentHost, hostParams);

        loadingSpinner = new ProgressBar(context);
        contentHost.addView(loadingSpinner, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));

        // Caption / Title attachment box (shown when text is present)
        captionBox = new LinearLayout(context);
        captionBox.setOrientation(LinearLayout.VERTICAL);
        captionBox.setBackground(rounded(surfaceBg(), 12));
        captionBox.setPadding(dp(12), dp(10), dp(12), dp(10));
        captionBox.setVisibility(View.GONE);

        ScrollView captionScroll = new ScrollView(context);
        captionView = new TextView(context);
        captionView.setTextColor(textPrimary());
        captionView.setTextSize(14);
        captionView.setLineSpacing(dp(2), 1f);
        captionView.setOnLongClickListener(v -> {
            copyText(captionView.getText().toString());
            return true;
        });
        captionScroll.addView(captionView, new ViewGroup.LayoutParams(-1, -2));
        captionBox.addView(captionScroll, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams capParams = new LinearLayout.LayoutParams(-1, -2);
        capParams.topMargin = dp(10);
        container.addView(captionBox, capParams);

        return container;
    }

    private void mountCaption(String caption) {
        if (caption == null || caption.trim().isEmpty()) {
            captionBox.setVisibility(View.GONE);
            return;
        }
        captionView.setText(caption.trim());
        captionBox.setVisibility(View.VISIBLE);
        // Cap caption scroll height so it never pushes the media off screen
        ViewGroup.LayoutParams lp = captionBox.getLayoutParams();
        int maxH = dp(140);
        if (caption.length() > 180) {
            lp.height = maxH;
        } else {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        captionBox.setLayoutParams(lp);
    }

    // ---- Native Video Streaming Player ----

    private void mountVideo(FacebookMedia.Result media) {
        contentHost.removeAllViews();
        videoStage = new FrameLayout(context);
        videoStage.setBackgroundColor(Color.BLACK);
        contentHost.addView(videoStage, new FrameLayout.LayoutParams(-1, -1));

        videoView = new VideoView(context);
        FrameLayout.LayoutParams vvParams = new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER);
        videoStage.addView(videoView, vvParams);

        ProgressBar buffering = new ProgressBar(context);
        videoStage.addView(buffering, new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER));

        videoControls = buildVideoControls();
        videoStage.addView(videoControls, new FrameLayout.LayoutParams(-1, -1));

        videoStage.setOnClickListener(v -> toggleControls());

        videoView.setOnPreparedListener(mp -> {
            if (closed) return;
            activePlayer = mp;
            buffering.setVisibility(View.GONE);
            mp.setLooping(true);
            videoWidth = mp.getVideoWidth();
            videoHeight = mp.getVideoHeight();
            sizeVideoStage();
            if (muted) mp.setVolume(0f, 0f);
            int duration = mp.getDuration();
            if (seekBar != null && duration > 0) seekBar.setMax(duration);
            videoView.start();
            paused = false;
            if (playPauseBtn != null) playPauseBtn.setText("❚❚");
            scheduleProgress();
            showControlsBriefly();
        });

        videoView.setOnErrorListener((mp, what, extra) -> {
            if (closed) return true;
            if (!triedSdFallback && media.videoSdUrl != null && !media.videoSdUrl.equals(media.bestVideoUrl())) {
                triedSdFallback = true;
                videoView.setVideoURI(Uri.parse(media.videoSdUrl));
                return true;
            }
            fallbackOrHandOff(media.canonicalUrl);
            return true;
        });

        sizeVideoStage();
        videoView.setVideoURI(Uri.parse(media.bestVideoUrl()));
    }

    private View buildVideoControls() {
        FrameLayout overlay = new FrameLayout(context);

        playPauseBtn = new TextView(context);
        playPauseBtn.setText("❚❚");
        playPauseBtn.setTextColor(Color.WHITE);
        playPauseBtn.setTextSize(22);
        playPauseBtn.setGravity(Gravity.CENTER);
        playPauseBtn.setBackground(rounded(0x99000000, 28));
        playPauseBtn.setOnClickListener(v -> togglePlayPause());
        overlay.addView(playPauseBtn, new FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER));

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(0x99000000);
        bar.setPadding(dp(10), dp(6), dp(10), dp(6));

        timeLabel = new TextView(context);
        timeLabel.setText("0:00");
        timeLabel.setTextColor(Color.WHITE);
        timeLabel.setTextSize(12);
        bar.addView(timeLabel, new LinearLayout.LayoutParams(-2, -2));

        seekBar = new SeekBar(context);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar barView, int progress, boolean fromUser) {
                if (fromUser && videoView != null) {
                    videoView.seekTo(progress);
                }
            }
            @Override public void onStartTrackingTouch(SeekBar barView) {
                draggingSeek = true;
                handler.removeCallbacks(hideControls);
            }
            @Override public void onStopTrackingTouch(SeekBar barView) {
                draggingSeek = false;
                showControlsBriefly();
            }
        });
        LinearLayout.LayoutParams seekParams = new LinearLayout.LayoutParams(0, -2, 1f);
        seekParams.leftMargin = dp(8);
        seekParams.rightMargin = dp(8);
        bar.addView(seekBar, seekParams);

        muteBtn = new TextView(context);
        muteBtn.setText("🔊");
        muteBtn.setTextColor(Color.WHITE);
        muteBtn.setTextSize(15);
        muteBtn.setPadding(dp(6), dp(4), dp(6), dp(4));
        muteBtn.setOnClickListener(v -> toggleMute());
        bar.addView(muteBtn, new LinearLayout.LayoutParams(-2, -2));

        fullscreenBtn = new TextView(context);
        fullscreenBtn.setText("⛶");
        fullscreenBtn.setTextColor(Color.WHITE);
        fullscreenBtn.setTextSize(16);
        fullscreenBtn.setPadding(dp(6), dp(4), dp(4), dp(4));
        fullscreenBtn.setOnClickListener(v -> setFullScreen(!fullScreen));
        bar.addView(fullscreenBtn, new LinearLayout.LayoutParams(-2, -2));

        overlay.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        return overlay;
    }

    private void sizeVideoStage() {
        if (contentHost == null) return;
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        ViewGroup.LayoutParams params = contentHost.getLayoutParams();
        if (fullScreen) {
            params.height = Math.round(metrics.heightPixels * 0.85f);
        } else {
            int width = Math.max(metrics.widthPixels - dp(48), dp(240));
            int maxH = Math.round(metrics.heightPixels * 0.58f);
            if (videoWidth > 0 && videoHeight > 0) {
                int target = Math.round(width * ((float) videoHeight / (float) videoWidth));
                params.height = Math.max(dp(180), Math.min(target, maxH));
            } else {
                // Default portrait Reel height until video metadata arrives
                params.height = Math.min(Math.round(width * 4f / 3f), maxH);
            }
        }
        contentHost.setLayoutParams(params);
    }

    private void toggleControls() {
        if (videoControls == null) return;
        if (videoControls.getVisibility() == View.VISIBLE) {
            videoControls.setVisibility(View.GONE);
            handler.removeCallbacks(hideControls);
        } else {
            showControlsBriefly();
        }
    }

    private void showControlsBriefly() {
        if (videoControls == null) return;
        videoControls.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideControls);
        if (!paused) handler.postDelayed(hideControls, HIDE_CONTROLS_MS);
    }

    private void togglePlayPause() {
        if (videoView == null) return;
        if (videoView.isPlaying()) {
            videoView.pause();
            paused = true;
            if (playPauseBtn != null) playPauseBtn.setText("▶");
            handler.removeCallbacks(hideControls);
            if (videoControls != null) videoControls.setVisibility(View.VISIBLE);
        } else {
            videoView.start();
            paused = false;
            if (playPauseBtn != null) playPauseBtn.setText("❚❚");
            scheduleProgress();
            showControlsBriefly();
        }
    }

    private void toggleMute() {
        muted = !muted;
        if (activePlayer != null) {
            try {
                float vol = muted ? 0f : 1f;
                activePlayer.setVolume(vol, vol);
            } catch (IllegalStateException ignored) {}
        }
        if (muteBtn != null) muteBtn.setText(muted ? "🔇" : "🔊");
        showControlsBriefly();
    }

    private void setFullScreen(boolean enabled) {
        fullScreen = enabled;
        if (captionBox != null && result != null && !result.caption.isEmpty()) {
            captionBox.setVisibility(enabled ? View.GONE : View.VISIBLE);
        }
        if (videoView != null) {
            sizeVideoStage();
        } else if (galleryMainImage != null) {
            sizeGalleryStage();
        }
        Window window = dialog == null ? null : dialog.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                enabled ? WindowManager.LayoutParams.MATCH_PARENT : WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    private void scheduleProgress() {
        handler.removeCallbacks(progressTick);
        if (!closed && videoView != null) {
            handler.postDelayed(progressTick, PROGRESS_MS);
        }
    }

    private void updateProgress() {
        if (closed || videoView == null) return;
        try {
            int pos = videoView.getCurrentPosition();
            int dur = videoView.getDuration();
            if (!draggingSeek && seekBar != null && dur > 0) {
                seekBar.setMax(dur);
                seekBar.setProgress(pos);
            }
            if (timeLabel != null) {
                timeLabel.setText(formatTime(pos) + (dur > 0 ? " / " + formatTime(dur) : ""));
            }
        } catch (RuntimeException ignored) {}
        if (!paused) scheduleProgress();
    }

    static String formatTime(int ms) {
        int totalSec = Math.max(0, ms / 1000);
        int min = totalSec / 60;
        int sec = totalSec % 60;
        return String.format(Locale.US, "%d:%02d", min, sec);
    }

    // ---- Native Multi-Image Post Gallery ----

    private void mountGallery(List<String> urls) {
        contentHost.removeAllViews();
        loadedBitmaps.clear();
        for (int i = 0; i < urls.size(); i++) loadedBitmaps.add(null);
        galleryIndex = 0;

        LinearLayout galleryWrap = new LinearLayout(context);
        galleryWrap.setOrientation(LinearLayout.VERTICAL);

        FrameLayout stage = new FrameLayout(context);
        stage.setBackgroundColor(Color.BLACK);

        galleryMainImage = new ImageView(context);
        galleryMainImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        galleryMainImage.setOnClickListener(v -> setFullScreen(!fullScreen));
        stage.addView(galleryMainImage, new FrameLayout.LayoutParams(-1, -1));

        ProgressBar imgSpinner = new ProgressBar(context);
        stage.addView(imgSpinner, new FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER));

        if (urls.size() > 1) {
            galleryCounter = new TextView(context);
            galleryCounter.setText("1 / " + urls.size());
            galleryCounter.setTextColor(Color.WHITE);
            galleryCounter.setTextSize(12);
            galleryCounter.setTypeface(Typeface.DEFAULT_BOLD);
            galleryCounter.setBackground(rounded(0xAA000000, 12));
            galleryCounter.setPadding(dp(10), dp(4), dp(10), dp(4));
            FrameLayout.LayoutParams cntParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
            cntParams.topMargin = dp(8);
            cntParams.rightMargin = dp(8);
            stage.addView(galleryCounter, cntParams);

            TextView prev = new TextView(context);
            prev.setText("‹");
            prev.setTextColor(Color.WHITE);
            prev.setTextSize(24);
            prev.setGravity(Gravity.CENTER);
            prev.setBackground(rounded(0x88000000, 20));
            prev.setOnClickListener(v -> selectGalleryImage((galleryIndex - 1 + urls.size()) % urls.size()));
            FrameLayout.LayoutParams prevParams = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER_VERTICAL | Gravity.START);
            prevParams.leftMargin = dp(8);
            stage.addView(prev, prevParams);

            TextView next = new TextView(context);
            next.setText("›");
            next.setTextColor(Color.WHITE);
            next.setTextSize(24);
            next.setGravity(Gravity.CENTER);
            next.setBackground(rounded(0x88000000, 20));
            next.setOnClickListener(v -> selectGalleryImage((galleryIndex + 1) % urls.size()));
            FrameLayout.LayoutParams nextParams = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER_VERTICAL | Gravity.END);
            nextParams.rightMargin = dp(8);
            stage.addView(next, nextParams);
        }

        galleryWrap.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1f));

        // Thumbnail strip for multi-image posts so all images are visible together as an attachment
        if (urls.size() > 1) {
            HorizontalScrollView thumbScroll = new HorizontalScrollView(context);
            thumbScroll.setHorizontalScrollBarEnabled(false);
            thumbScroll.setBackgroundColor(surfaceBg());
            thumbScroll.setPadding(dp(6), dp(6), dp(6), dp(6));

            galleryThumbs = new LinearLayout(context);
            galleryThumbs.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = 0; i < urls.size(); i++) {
                final int idx = i;
                ImageView thumb = new ImageView(context);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setBackgroundColor(0xFF3A3B3C);
                thumb.setOnClickListener(v -> selectGalleryImage(idx));
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(dp(56), dp(56));
                tp.rightMargin = dp(6);
                galleryThumbs.addView(thumb, tp);
            }
            thumbScroll.addView(galleryThumbs);
            galleryWrap.addView(thumbScroll, new LinearLayout.LayoutParams(-1, -2));
        }

        contentHost.addView(galleryWrap, new FrameLayout.LayoutParams(-1, -1));
        sizeGalleryStage();

        final int maxDim = Math.max(context.getResources().getDisplayMetrics().widthPixels, 1080);
        final ImageLoader loader = imageLoader;
        for (int i = 0; i < urls.size(); i++) {
            final int idx = i;
            final String imgUrl = urls.get(i);
            worker.execute(() -> {
                Bitmap bmp = loader.load(imgUrl, maxDim);
                handler.post(() -> {
                    if (closed || idx >= loadedBitmaps.size()) {
                        if (bmp != null) bmp.recycle();
                        return;
                    }
                    loadedBitmaps.set(idx, bmp);
                    if (idx == galleryIndex && galleryMainImage != null) {
                        imgSpinner.setVisibility(View.GONE);
                        if (bmp != null) galleryMainImage.setImageBitmap(bmp);
                    }
                    if (galleryThumbs != null && idx < galleryThumbs.getChildCount()) {
                        View child = galleryThumbs.getChildAt(idx);
                        if (child instanceof ImageView && bmp != null) {
                            ((ImageView) child).setImageBitmap(bmp);
                        }
                    }
                });
            });
        }
    }

    private void selectGalleryImage(int index) {
        if (index < 0 || index >= loadedBitmaps.size()) return;
        galleryIndex = index;
        if (galleryCounter != null) {
            galleryCounter.setText((index + 1) + " / " + loadedBitmaps.size());
        }
        Bitmap bmp = loadedBitmaps.get(index);
        if (galleryMainImage != null && bmp != null) {
            galleryMainImage.setImageBitmap(bmp);
        }
        if (galleryThumbs != null) {
            for (int i = 0; i < galleryThumbs.getChildCount(); i++) {
                View child = galleryThumbs.getChildAt(i);
                child.setAlpha(i == index ? 1f : 0.5f);
            }
        }
    }

    private void sizeGalleryStage() {
        if (contentHost == null) return;
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        ViewGroup.LayoutParams params = contentHost.getLayoutParams();
        params.height = fullScreen
            ? Math.round(metrics.heightPixels * 0.85f)
            : Math.round(metrics.heightPixels * 0.50f);
        contentHost.setLayoutParams(params);
    }

    static Bitmap downloadBitmap(String urlString, int maxDim) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(urlString);
            conn = FacebookMedia.opener.open(url);
            conn.setConnectTimeout(FacebookMedia.TIMEOUT_MS);
            conn.setReadTimeout(FacebookMedia.TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("User-Agent", FacebookMedia.DESKTOP_UA);
            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            byte[] bytes = readBytes(conn.getInputStream(), 8 * 1024 * 1024);
            if (bytes.length == 0) return null;

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);

            int sample = 1;
            int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxSide / sample > maxDim) sample *= 2;

            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readBytes(InputStream in, int maxBytes) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        try (InputStream stream = in) {
            while ((n = stream.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) break;
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private void copyText(String text) {
        try {
            ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Facebook caption", text));
                Toast.makeText(context, "Caption copied", Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException ignored) {}
    }

    private void handOff(Uri link) {
        close();
        handOffExternal(context, link);
    }

    private static void handOffExternal(Context context, Uri link) {
        try {
            Intent open = new Intent(Intent.ACTION_VIEW, link);
            Intent app = LinkPlayer.inApp(context.getPackageManager(), open);
            Intent target = app != null ? app : open;
            if (!(context instanceof android.app.Activity)) target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(target);
        } catch (RuntimeException ignored) {}
    }

    void close() {
        Dialog shown = dialog;
        release();
        if (shown != null && shown.isShowing()) {
            try {
                shown.dismiss();
            } catch (RuntimeException ignored) {}
        }
    }

    private void release() {
        if (closed) return;
        closed = true;
        if (showing == this) showing = null;
        handler.removeCallbacks(progressTick);
        handler.removeCallbacks(hideControls);
        if (videoView != null) {
            try {
                videoView.stopPlayback();
            } catch (RuntimeException ignored) {}
            videoView = null;
        }
        activePlayer = null;
        for (Bitmap bmp : loadedBitmaps) {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
        loadedBitmaps.clear();
        dialog = null;
    }
}
