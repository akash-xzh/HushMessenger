package app.hushmessenger.extension;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Looper;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 36})
@LooperMode(LooperMode.Mode.PAUSED)
public class FacebookMediaTest {
    private Activity activity;
    private final FacebookMediaSheet.Fetcher realFetcher = FacebookMediaSheet.fetcher;
    private final FacebookMediaSheet.ImageLoader realLoader = FacebookMediaSheet.imageLoader;
    private final java.util.concurrent.Executor realWorker = FacebookMediaSheet.worker;

    @Before public void setup() {
        LinkPlayer.nativeFacebookMedia = true;
        FacebookMediaSheet.worker = Runnable::run;
        Context context = RuntimeEnvironment.getApplication();
        Settings.initialize(context);
        Settings.preferences.edit().clear().putBoolean(LinkPlayer.KEY, true).commit();
        Settings.activeAt.clear();
        Settings.hookErrors.clear();
        CrashGuard.resetForTests();
        CrashGuard.onProcessStart(context);
        activity = Robolectric.buildActivity(Activity.class).setup().get();
    }

    @After public void teardown() {
        if (FacebookMediaSheet.showing != null) FacebookMediaSheet.showing.close();
        if (LinkPlayerSheet.showing != null) LinkPlayerSheet.showing.close();
        FacebookMediaSheet.fetcher = realFetcher;
        FacebookMediaSheet.imageLoader = realLoader;
        FacebookMediaSheet.worker = realWorker;
        LinkPlayer.nativeFacebookMedia = true;
    }

    @Test public void unwrapsFbNativeSchemesAndFallbacks() {
        Uri reel = FacebookMedia.normalize(Uri.parse("fb://reel/10153231379946729"), null);
        assertEquals("https://www.facebook.com/reel/10153231379946729/", reel.toString());
        assertEquals(FacebookMedia.Kind.VIDEO, FacebookMedia.classify(reel));

        Uri video = FacebookMedia.normalize(Uri.parse("fb://video/10153231379946729"), null);
        assertEquals("https://www.facebook.com/watch/?v=10153231379946729", video.toString());
        assertEquals(FacebookMedia.Kind.VIDEO, FacebookMedia.classify(video));

        Uri faceweb = FacebookMedia.normalize(
            Uri.parse("fb://faceweb/f?href=%2Fshare%2Fp%2F1AbCdEfGh%2F"), null);
        assertEquals("https://www.facebook.com/share/p/1AbCdEfGh/", faceweb.toString());
        assertEquals(FacebookMedia.Kind.POST, FacebookMedia.classify(faceweb));

        Uri photo = FacebookMedia.normalize(Uri.parse("fb://photo/9876543210"), null);
        assertEquals("https://www.facebook.com/photo/?fbid=9876543210", photo.toString());
        assertEquals(FacebookMedia.Kind.POST, FacebookMedia.classify(photo));

        // When primary is an opaque fb:// XMA CTA URI, fallback actionUrl is picked up cleanly
        Uri viaFallback = FacebookMedia.normalize(
            Uri.parse("fb://native_post/unknown"),
            Uri.parse("https://www.facebook.com/share/r/1AbCdEfGh/"));
        assertEquals("https://www.facebook.com/share/r/1AbCdEfGh/", viaFallback.toString());
        assertEquals(FacebookMedia.Kind.VIDEO, FacebookMedia.classify(viaFallback));
    }

    @Test public void classifiesVideosPostsAndIgnoresProfiles() {
        for (String v : new String[] {
            "https://www.facebook.com/reel/10153231379946729/",
            "https://m.facebook.com/watch/?v=10153231379946729",
            "https://www.facebook.com/Meta/videos/10153231379946729/",
            "https://www.facebook.com/Meta/videos/my-title/10153231379946729/",
            "https://www.facebook.com/share/r/1AbCdEfGh/",
            "https://www.facebook.com/share/v/aBcDeFg123/",
            "https://fb.watch/aBcDeFg123/",
        }) {
            assertEquals(v, FacebookMedia.Kind.VIDEO, FacebookMedia.classify(Uri.parse(v)));
        }

        for (String p : new String[] {
            "https://www.facebook.com/share/p/1AbCdEfGh/",
            "https://www.facebook.com/photo/?fbid=1234567890",
            "https://www.facebook.com/NASA/posts/pfbid0V5t7kQJKcAbAyyt5A227hz2f56bwYWepywSxPUhKXctp2mNsmaHAF5yAs44NvSEql",
            "https://www.facebook.com/NASA/photos/a.123/456/",
            "https://www.facebook.com/groups/123456/posts/987654321/",
            "https://www.facebook.com/permalink.php?story_fbid=123456789&id=987654",
        }) {
            assertEquals(p, FacebookMedia.Kind.POST, FacebookMedia.classify(Uri.parse(p)));
        }

        for (String ignored : new String[] {
            "https://www.facebook.com/zuck",
            "https://www.facebook.com/stories/1234567890/",
            "https://www.facebook.com/marketplace/item/1234567890/",
            "https://example.com/reel/1234567890/",
        }) {
            assertEquals(ignored, FacebookMedia.Kind.NONE, FacebookMedia.classify(Uri.parse(ignored)));
        }
    }

    @Test public void parsesVideoStreamAndUnicodeCaptionFromHtml() {
        String html = "<html><head>"
            + "<link rel=\"canonical\" href=\"https://www.facebook.com/reel/10153231379946729/\" />"
            + "<meta property=\"og:title\" content=\"2.8M views &#xb7; 1.3K reactions | Saving $5 | GameZone | Facebook\" />"
            + "<meta property=\"og:description\" content=\"How to share with just friends.\" />"
            + "<meta property=\"og:image\" content=\"https://scontent.xx.fbcdn.net/v/t15/thumb.jpg?a=1&amp;b=2\" />"
            + "</head><body>"
            + "\"owning_profile\":{\"name\":\"Sofiqul Islam\"},"
            + "\"message\":{\"text\":\"\\u098f\\u0987\\u099f\\u09be\\u0987 \\u09ac\\u09c1\\u099d\\u09bf \\u0986\\u09ae\\u09be\\u09b0 \\u09aa\\u09be\\u0993\\u09df\\u09be \\u099b\\u09bf\\u09b2 \\ud83d\\ude05\"},"
            + "\"browser_native_hd_url\":\"https:\\/\\/video-del2-3.xx.fbcdn.net\\/hd.mp4?oe=1\","
            + "\"browser_native_sd_url\":\"https:\\/\\/video-del2-1.xx.fbcdn.net\\/sd.mp4?oe=1\""
            + "</body></html>";

        FacebookMedia.Result res = FacebookMedia.parseHtml(
            html, "https://www.facebook.com/reel/10153231379946729/", FacebookMedia.Kind.VIDEO);
        assertNotNull(res);
        assertEquals(FacebookMedia.Kind.VIDEO, res.kind);
        assertEquals("Sofiqul Islam", res.author);
        assertTrue(res.caption.contains("এইটাই বুঝি আমার পাওয়া ছিল"));
        assertTrue(res.caption.contains("😅"));
        assertEquals("https://video-del2-3.xx.fbcdn.net/hd.mp4?oe=1", res.bestVideoUrl());
        assertEquals("https://video-del2-1.xx.fbcdn.net/sd.mp4?oe=1", res.videoSdUrl);
    }

    @Test public void parsesMultiPhotoPostAndFiltersTinyAvatarsAndLoginWall() {
        String html = "<html><head>"
            + "<meta property=\"og:title\" content=\"TRUCK USTAD\" />"
            + "<meta property=\"og:description\" content=\"Full post caption here\" />"
            + "</head><body>"
            + "\"viewer_image\":{\"uri\":\"https:\\/\\/scontent.xx.fbcdn.net\\/v\\/t39\\/photo_1.jpg?stp=dst-jpg\"},"
            + "\"viewer_image\":{\"uri\":\"https:\\/\\/scontent.xx.fbcdn.net\\/v\\/t39\\/photo_2.jpg?stp=dst-jpg\"},"
            + "\"photo_image\":{\"uri\":\"https:\\/\\/scontent.xx.fbcdn.net\\/v\\/t39\\/photo_2.jpg?stp=other\"},"
            + "\"photo_image\":{\"uri\":\"https:\\/\\/scontent.xx.fbcdn.net\\/v\\/t39\\/avatar.jpg?stp=p40x40\"},"
            + "\"photo_image\":{\"uri\":\"https:\\/\\/scontent.xx.fbcdn.net\\/v\\/t39\\/photo_3.jpg?stp=dst-jpg\"}"
            + "</body></html>";

        FacebookMedia.Result res = FacebookMedia.parseHtml(
            html, "https://www.facebook.com/TRUCKUSTAD/posts/123456789", FacebookMedia.Kind.POST);
        assertNotNull(res);
        assertEquals(FacebookMedia.Kind.POST, res.kind);
        assertEquals("TRUCK USTAD", res.author);
        assertEquals("Full post caption here", res.caption);
        assertEquals(3, res.imageUrls.size());

        String loginHtml = "<html><head>"
            + "<meta property=\"og:title\" content=\"Facebook &#x2013; log in or sign up\" />"
            + "<meta property=\"og:description\" content=\"Create an account or log in to Facebook.\" />"
            + "</head></html>";
        assertNull(FacebookMedia.parseHtml(loginHtml, "https://www.facebook.com/share/p/abc/", FacebookMedia.Kind.POST));
    }

    @Test public void chatLinkOpensNativeMediaSheetForFacebookPostAndReel() {
        List<String> images = Arrays.asList(
            "https://scontent.xx.fbcdn.net/v/t39/img1.jpg",
            "https://scontent.xx.fbcdn.net/v/t39/img2.jpg");
        FacebookMediaSheet.fetcher = link -> new FacebookMedia.Result(
            FacebookMedia.Kind.POST, link.toString(), "TRUCK USTAD",
            "Post caption with all images", null, null, null, images);
        FacebookMediaSheet.imageLoader = (url, maxDim) -> Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888);

        assertTrue(Settings.playChatLink(
            activity,
            Uri.parse("fb://faceweb/f?href=%2Fshare%2Fp%2F1AbCdEfGh%2F"),
            Uri.parse("https://www.facebook.com/share/p/1AbCdEfGh/")));
        shadowOf(Looper.getMainLooper()).idle();
        assertNotNull(FacebookMediaSheet.showing);
        assertNull("Should not have jumped to external Facebook app", shadowOf(activity).getNextStartedActivity());

        FacebookMediaSheet.showing.close();
        assertNull(FacebookMediaSheet.showing);

        // Video share link via native fb:// CTA
        FacebookMediaSheet.fetcher = link -> new FacebookMedia.Result(
            FacebookMedia.Kind.VIDEO, link.toString(), "GameZone",
            "SAVING $5 IN THIS ECONOMY",
            "https://video.xx.fbcdn.net/hd.mp4",
            "https://video.xx.fbcdn.net/sd.mp4",
            null, Collections.emptyList());
        assertTrue(Settings.playChatLink(
            activity,
            Uri.parse("fb://reel/10153231379946729"),
            Uri.parse("https://www.facebook.com/reel/10153231379946729/")));
        shadowOf(Looper.getMainLooper()).idle();
        assertNotNull(FacebookMediaSheet.showing);
    }
}
