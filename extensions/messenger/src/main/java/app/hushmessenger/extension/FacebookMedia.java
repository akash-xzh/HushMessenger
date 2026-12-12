package app.hushmessenger.extension;

import android.net.Uri;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Resolves shared Facebook Reels, videos, and image/text posts into direct playable stream URLs,
 * titles/captions, author names, and full post image galleries so they can be viewed natively
 * inside Messenger without jumping out to the Facebook app.
 *
 * <p>Uses a cookieless desktop-browser request to Facebook's own HTTPS hosts only, following at
 * most {@link #MAX_HOPS} redirects within Facebook's domains. Private/login-gated content returns
 * null so the caller can cleanly hand off to the Facebook app.
 */
final class FacebookMedia {
    enum Kind {
        NONE,
        VIDEO,
        POST
    }

    static final class Result {
        final Kind kind;
        final String canonicalUrl;
        final String author;
        final String caption;
        final String videoHdUrl;
        final String videoSdUrl;
        final String posterUrl;
        final List<String> imageUrls;

        Result(Kind kind, String canonicalUrl, String author, String caption,
               String videoHdUrl, String videoSdUrl, String posterUrl, List<String> imageUrls) {
            this.kind = kind;
            this.canonicalUrl = canonicalUrl == null ? "" : canonicalUrl;
            this.author = author == null ? "" : author;
            this.caption = caption == null ? "" : caption;
            this.videoHdUrl = videoHdUrl;
            this.videoSdUrl = videoSdUrl;
            this.posterUrl = posterUrl;
            this.imageUrls = imageUrls == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(imageUrls));
        }

        String bestVideoUrl() {
            return videoHdUrl != null && !videoHdUrl.isEmpty() ? videoHdUrl : videoSdUrl;
        }

        boolean hasPlayableVideo() {
            return bestVideoUrl() != null && !bestVideoUrl().isEmpty();
        }

        boolean hasPostContent() {
            return !imageUrls.isEmpty() || !caption.isEmpty();
        }
    }

    interface Opener {
        HttpURLConnection open(URL url) throws IOException;
    }

    static final int MAX_HOPS = 5;
    static final int MAX_CHARS = 1536 * 1024;
    static final int TIMEOUT_MS = 8000;
    static final int MAX_IMAGES = 20;

    static final String DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    static volatile Opener opener = url -> (HttpURLConnection) url.openConnection();

    private static final Pattern DIGITS = Pattern.compile("[0-9]{6,25}");
    private static final Pattern SHARE_CODE = Pattern.compile("[A-Za-z0-9_-]{5,40}");
    private static final Pattern POST_ID = Pattern.compile("(?:[0-9]{6,25}|pfbid[A-Za-z0-9]{8,})");

    private static final Pattern CANONICAL = Pattern.compile(
        "<link\\b[^>]*\\brel=\"canonical\"[^>]*\\bhref=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern OG_URL = Pattern.compile(
        "<meta\\b[^>]*\\bproperty=\"og:url\"[^>]*\\bcontent=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern OG_TITLE = Pattern.compile(
        "<meta\\b[^>]*\\bproperty=\"og:title\"[^>]*\\bcontent=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern OG_DESC = Pattern.compile(
        "<meta\\b[^>]*\\bproperty=\"og:description\"[^>]*\\bcontent=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern META_DESC = Pattern.compile(
        "<meta\\b[^>]*\\bname=\"description\"[^>]*\\bcontent=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern OG_IMAGE = Pattern.compile(
        "<meta\\b[^>]*\\bproperty=\"og:image\"[^>]*\\bcontent=\"([^\"]+)\"", Pattern.CASE_INSENSITIVE);

    private static final Pattern VIDEO_HD = Pattern.compile(
        "\"(?:browser_native_hd_url|playable_url_quality_hd)\"\\s*:\\s*\"(https:[^\"]+)\"");
    private static final Pattern VIDEO_SD = Pattern.compile(
        "\"(?:browser_native_sd_url|playable_url|progressive_url)\"\\s*:\\s*\"(https:[^\"]+)\"");

    private static final Pattern VIEWER_IMAGE = Pattern.compile(
        "\"viewer_image\"\\s*:\\s*\\{[^}]*\"uri\"\\s*:\\s*\"(https:\\\\/\\\\/scontent[^\"]+)\"");
    private static final Pattern PHOTO_IMAGE = Pattern.compile(
        "\"photo_image\"\\s*:\\s*\\{[^}]*\"uri\"\\s*:\\s*\"(https:\\\\/\\\\/scontent[^\"]+)\"");
    private static final Pattern GENERIC_IMAGE = Pattern.compile(
        "\"image\"\\s*:\\s*\\{\"uri\"\\s*:\\s*\"(https:\\\\/\\\\/scontent[^\"]+)\"");

    private static final Pattern RELAY_MESSAGE = Pattern.compile(
        "\"message\"\\s*:\\s*\\{\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)+)\"");
    private static final Pattern RELAY_AUTHOR = Pattern.compile(
        "\"(?:owning_profile|actors)\"\\s*:\\s*(?:\\[)?\\s*\\{[^}]*\"name\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)+)\"");

    private static final Pattern VIEWS_PREFIX = Pattern.compile(
        "^[0-9.,]+[KMB]?\\s+views(?:\\s*[·•|]\\s*[0-9.,]+[KMB]?\\s+(?:reactions|likes|comments|shares))*\\s*\\|\\s*",
        Pattern.CASE_INSENSITIVE);

    private FacebookMedia() {}

    /**
     * Picks the best Facebook media URI from Messenger's primary and fallback URIs, preferring an
     * explicit {@code http(s)://} Facebook URL (such as XMA's {@code actionUrl}) over synthesizing
     * one from a {@code fb://} native deep link. Returns null if neither URI is a supported
     * Facebook Reel, video, or image/text post.
     */
    static Uri normalize(Uri primary, Uri fallback) {
        if (isHttpFacebook(primary) && classify(primary) != Kind.NONE) return primary;
        if (isHttpFacebook(fallback) && classify(fallback) != Kind.NONE) return fallback;
        Uri unwrappedPrimary = unwrapFbScheme(primary);
        if (unwrappedPrimary != null && classify(unwrappedPrimary) != Kind.NONE) return unwrappedPrimary;
        Uri unwrappedFallback = unwrapFbScheme(fallback);
        if (unwrappedFallback != null && classify(unwrappedFallback) != Kind.NONE) return unwrappedFallback;
        return null;
    }

    private static boolean isHttpFacebook(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        return scheme != null && (scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http"))
            && isFacebookHost(uri);
    }

    static Uri normalizeSingle(Uri uri) {
        if (uri == null) return null;
        String scheme = uri.getScheme();
        if (scheme == null) return null;
        if (scheme.equalsIgnoreCase("https") || scheme.equalsIgnoreCase("http")) {
            return isFacebookHost(uri) ? uri : null;
        }
        if (scheme.equalsIgnoreCase("fb")) {
            return unwrapFbScheme(uri);
        }
        return null;
    }

    /** Converts native {@code fb://} URIs (used by Messenger XMA cards) into {@code https://www.facebook.com/...}. */
    static Uri unwrapFbScheme(Uri uri) {
        if (uri == null || !"fb".equalsIgnoreCase(uri.getScheme())) return null;
        String host = uri.getHost();
        if (host == null) return null;
        String lowerHost = host.toLowerCase(Locale.ROOT);
        List<String> segs = segments(uri);

        if ("faceweb".equals(lowerHost) || "facewebmodal".equals(lowerHost)) {
            String href = query(uri, "href");
            if (href == null || href.isEmpty()) return null;
            if (href.startsWith("https://") || href.startsWith("http://")) {
                Uri parsed = Uri.parse(href);
                return isFacebookHost(parsed) ? parsed : null;
            }
            if (href.startsWith("/")) {
                return Uri.parse("https://www.facebook.com" + href);
            }
            return null;
        }
        if ("reel".equals(lowerHost)) {
            String id = !segs.isEmpty() ? segs.get(0) : query(uri, "id");
            if (matches(DIGITS, id)) return Uri.parse("https://www.facebook.com/reel/" + id + "/");
            return null;
        }
        if ("video".equals(lowerHost) || "watch".equals(lowerHost)) {
            String id = query(uri, "v");
            if (id == null) id = query(uri, "id");
            if (id == null && !segs.isEmpty()) id = segs.get(0);
            if (matches(DIGITS, id)) return Uri.parse("https://www.facebook.com/watch/?v=" + id);
            return null;
        }
        if ("photo".equals(lowerHost)) {
            String id = query(uri, "fbid");
            if (id == null) id = query(uri, "id");
            if (id == null && !segs.isEmpty()) id = segs.get(0);
            if (matches(DIGITS, id)) return Uri.parse("https://www.facebook.com/photo/?fbid=" + id);
            return null;
        }
        if ("story".equals(lowerHost) || "native_post".equals(lowerHost)) {
            String fallbackUrl = query(uri, "fallback_url");
            if (fallbackUrl != null && (fallbackUrl.startsWith("https://") || fallbackUrl.startsWith("http://"))) {
                Uri parsed = Uri.parse(fallbackUrl);
                if (isFacebookHost(parsed)) return parsed;
            }
            String storyId = query(uri, "story_fbid");
            if (storyId == null && !segs.isEmpty()) storyId = segs.get(0);
            String ownerId = query(uri, "id");
            if (storyId != null && !storyId.isEmpty()) {
                String url = "https://www.facebook.com/permalink.php?story_fbid=" + Uri.encode(storyId);
                if (ownerId != null && !ownerId.isEmpty()) url += "&id=" + Uri.encode(ownerId);
                return Uri.parse(url);
            }
            return null;
        }
        return null;
    }

    static boolean isFacebookHost(Uri link) {
        String host = cleanHost(link);
        return host.equals("facebook.com") || host.equals("fb.com") || host.equals("fb.watch");
    }

    static String cleanHost(Uri link) {
        String host = link == null ? null : link.getHost();
        if (host == null) return "";
        host = host.toLowerCase(Locale.ROOT);
        for (String prefix : new String[] {"www.", "m.", "web.", "mobile.", "touch.", "mbasic."}) {
            if (host.startsWith(prefix)) {
                host = host.substring(prefix.length());
                break;
            }
        }
        return host;
    }

    /** Classifies a normalized Facebook HTTP(S) URI as VIDEO, POST, or NONE. */
    static Kind classify(Uri link) {
        if (link == null) return Kind.NONE;
        String scheme = link.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) return Kind.NONE;
        String host = cleanHost(link);
        List<String> path = segments(link);

        if (host.equals("fb.watch")) {
            return !path.isEmpty() && matches(SHARE_CODE, path.get(0)) ? Kind.VIDEO : Kind.NONE;
        }
        if (!host.equals("facebook.com") && !host.equals("fb.com")) return Kind.NONE;
        if (path.isEmpty()) return Kind.NONE;

        String first = path.get(0).toLowerCase(Locale.ROOT);

        // Video / Reel shapes
        if (first.equals("watch") && matches(DIGITS, query(link, "v"))) return Kind.VIDEO;
        if (first.equals("reel") && path.size() >= 2 && matches(DIGITS, path.get(1))) return Kind.VIDEO;
        if (first.equals("videos") && path.size() >= 2 && matches(DIGITS, path.get(1))) return Kind.VIDEO;
        if (path.size() >= 3 && path.get(1).equalsIgnoreCase("videos")
                && (matches(DIGITS, path.get(2)) || (path.size() >= 4 && matches(DIGITS, path.get(3))))) {
            return Kind.VIDEO;
        }
        if (first.equals("share") && path.size() >= 3
                && (path.get(1).equalsIgnoreCase("v") || path.get(1).equalsIgnoreCase("r"))
                && matches(SHARE_CODE, path.get(2))) {
            return Kind.VIDEO;
        }

        // Image / text post shapes
        if (first.equals("share") && path.size() >= 3 && path.get(1).equalsIgnoreCase("p")
                && matches(SHARE_CODE, path.get(2))) {
            return Kind.POST;
        }
        if (first.equals("share") && path.size() == 2 && matches(SHARE_CODE, path.get(1))) {
            return Kind.POST;
        }
        if ((first.equals("photo") || first.equals("photo.php"))
                && (matches(DIGITS, query(link, "fbid")) || (path.size() >= 2 && matches(DIGITS, path.get(1))))) {
            return Kind.POST;
        }
        if ((first.equals("permalink.php") || first.equals("story.php"))
                && query(link, "story_fbid") != null && !query(link, "story_fbid").isEmpty()) {
            return Kind.POST;
        }
        if (path.size() >= 3 && path.get(1).equalsIgnoreCase("posts")
                && (matches(POST_ID, path.get(2)) || (path.size() >= 4 && matches(POST_ID, path.get(3))))) {
            return Kind.POST;
        }
        if (path.size() >= 3 && path.get(1).equalsIgnoreCase("photos")) {
            return Kind.POST;
        }
        if (first.equals("groups") && path.size() >= 4
                && (path.get(2).equalsIgnoreCase("posts") || path.get(2).equalsIgnoreCase("permalink"))
                && matches(POST_ID, path.get(3))) {
            return Kind.POST;
        }

        return Kind.NONE;
    }

    /**
     * Fetches [link] off the main thread and extracts video streams, caption, author, and post images.
     * Returns null when the page cannot be read or is gated behind a login wall.
     */
    static Result fetch(Uri link) {
        Kind initialKind = classify(link);
        if (initialKind == Kind.NONE) return null;
        if (java.net.CookieHandler.getDefault() != null) {
            android.util.Log.w("HushMessenger", LinkPlayer.KEY
                + ": process has a default CookieHandler, skipping cookieless Facebook media fetch");
            return null;
        }

        String next = toDesktopFetchUrl(link);
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            HttpURLConnection connection = null;
            try {
                URL url = new URL(next);
                connection = opener.open(url);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestProperty("User-Agent", DESKTOP_UA);
                connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
                connection.setRequestProperty("Accept-Language", Locale.getDefault().toLanguageTag() + ",en-US;q=0.9,en;q=0.8");
                connection.setRequestProperty("Sec-Fetch-Dest", "document");
                connection.setRequestProperty("Sec-Fetch-Mode", "navigate");
                connection.setRequestProperty("Sec-Fetch-Site", "none");
                connection.setRequestProperty("Sec-Fetch-User", "?1");
                connection.setRequestProperty("Upgrade-Insecure-Requests", "1");

                int code = connection.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) return null;
                    String resolved = new URL(url, location).toString();
                    if (!isAllowedRedirect(resolved)) return null;
                    // Avoid mobile login-via-app redirect loops
                    if (resolved.contains("/login") || resolved.contains("/unified/login_via/")) return null;
                    next = rewriteToDesktopHost(resolved);
                    continue;
                }
                if (code != HttpURLConnection.HTTP_OK) return null;
                String html = readHtml(connection.getInputStream());
                return parseHtml(html, next, initialKind);
            } catch (IOException | RuntimeException failed) {
                android.util.Log.w("HushMessenger", LinkPlayer.KEY + ": Facebook media fetch failed ("
                    + failed.getClass().getSimpleName() + ")");
                return null;
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        return null;
    }

    /** Parses a Facebook desktop HTML page into a structured {@link Result}. Visible for unit tests. */
    static Result parseHtml(String html, String pageUrl, Kind initialKind) {
        if (html == null || html.isEmpty()) return null;

        String ogTitle = htmlUnescape(firstGroup(OG_TITLE, html));
        String ogDesc = htmlUnescape(firstGroup(OG_DESC, html));
        String metaDesc = htmlUnescape(firstGroup(META_DESC, html));
        String ogImage = htmlUnescape(firstGroup(OG_IMAGE, html));

        if (isLoginWall(ogTitle, ogDesc)) return null;

        String canonical = htmlUnescape(firstGroup(CANONICAL, html));
        if (canonical == null || !isAllowedRedirect(canonical)) {
            canonical = htmlUnescape(firstGroup(OG_URL, html));
        }
        if (canonical == null || !isAllowedRedirect(canonical)) {
            canonical = pageUrl;
        }

        String videoHd = extractStreamUrl(VIDEO_HD, html);
        String videoSd = extractStreamUrl(VIDEO_SD, html);

        String author = extractAuthor(html, ogTitle);
        String caption = extractCaption(html, ogDesc, metaDesc, ogTitle, author);

        Kind kind = (videoHd != null || videoSd != null) ? Kind.VIDEO : initialKind;
        List<String> images = kind == Kind.POST
            ? extractPostImages(html, ogImage)
            : Collections.emptyList();

        if (kind == Kind.POST && images.isEmpty() && caption.isEmpty()) {
            return null;
        }
        return new Result(kind, canonical, author, caption, videoHd, videoSd, ogImage, images);
    }

    private static boolean isLoginWall(String ogTitle, String ogDesc) {
        if (ogTitle != null) {
            String t = ogTitle.toLowerCase(Locale.ROOT);
            if (t.contains("log in or sign up") || t.equals("log into facebook") || t.equals("facebook")) {
                if (ogDesc == null || ogDesc.toLowerCase(Locale.ROOT).contains("create an account or log in")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String extractStreamUrl(Pattern pattern, String html) {
        Matcher m = pattern.matcher(html);
        if (!m.find()) return null;
        String url = jsonUnescape(m.group(1));
        if (url != null && url.startsWith("https://")) return url;
        return null;
    }

    private static String extractAuthor(String html, String ogTitle) {
        Matcher m = RELAY_AUTHOR.matcher(html);
        while (m.find()) {
            String name = cleanText(jsonUnescape(m.group(1)));
            if (!name.isEmpty() && !name.equalsIgnoreCase("Facebook") && name.length() <= 80) {
                return name;
            }
        }
        if (ogTitle != null && !ogTitle.isEmpty()) {
            String stripped = stripTrailingFacebook(ogTitle);
            // Format: "2.8M views · 1.3K reactions | Caption | Author" or "Author - Caption"
            int lastBar = stripped.lastIndexOf(" | ");
            if (lastBar > 0 && lastBar + 3 < stripped.length()) {
                String tail = stripped.substring(lastBar + 3).trim();
                if (!tail.isEmpty() && tail.length() <= 60) return tail;
            }
            if (!VIEWS_PREFIX.matcher(stripped).find() && stripped.length() <= 60) {
                return stripped;
            }
        }
        return "";
    }

    private static String extractCaption(String html, String ogDesc, String metaDesc, String ogTitle, String author) {
        // 1. Prefer full Relay JSON message text when present and non-generic
        Matcher m = RELAY_MESSAGE.matcher(html);
        String bestRelay = "";
        while (m.find()) {
            String text = cleanText(jsonUnescape(m.group(1)));
            if (isGenericUiText(text)) continue;
            if (text.length() > bestRelay.length()) {
                bestRelay = text;
                // Stop early once we have a substantial post/video caption
                if (bestRelay.length() >= 40) break;
            }
        }
        if (!bestRelay.isEmpty()) return bestRelay;

        // 2. og:description / meta description
        String desc = cleanText(ogDesc);
        if (!desc.isEmpty() && !isGenericUiText(desc)) return desc;

        String meta = cleanText(metaDesc);
        if (!meta.isEmpty() && !isGenericUiText(meta)) return meta;

        // 3. Cleaned og:title (stripped of view counts and "| Facebook")
        if (ogTitle != null && !ogTitle.isEmpty()) {
            String cleaned = stripTrailingFacebook(ogTitle);
            cleaned = VIEWS_PREFIX.matcher(cleaned).replaceFirst("").trim();
            if (!cleaned.isEmpty() && !cleaned.equals(author) && !isGenericUiText(cleaned)) {
                return cleaned;
            }
        }
        return "";
    }

    private static boolean isGenericUiText(String text) {
        if (text == null || text.isEmpty()) return true;
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.equals("popular videos")
            || lower.equals("watch")
            || lower.equals("reels")
            || lower.equals("facebook")
            || lower.equals("see more")
            || lower.startsWith("create an account or log in")
            || lower.startsWith("log into facebook");
    }

    private static String stripTrailingFacebook(String title) {
        String s = title.trim();
        for (String suffix : new String[] {" | Facebook", " - Facebook", " — Facebook"}) {
            if (s.endsWith(suffix)) {
                s = s.substring(0, s.length() - suffix.length()).trim();
            }
        }
        return s;
    }

    private static List<String> extractPostImages(String html, String ogImage) {
        // Deduplicate by asset path (before '?') while preserving order
        Map<String, String> byAsset = new LinkedHashMap<>();

        collectImages(VIEWER_IMAGE, html, byAsset);
        collectImages(PHOTO_IMAGE, html, byAsset);
        if (byAsset.isEmpty()) {
            collectImages(GENERIC_IMAGE, html, byAsset);
        }
        if (byAsset.isEmpty() && ogImage != null && ogImage.startsWith("https://") && !isTinyAvatar(ogImage)) {
            byAsset.put(assetKey(ogImage), ogImage);
        }
        return new ArrayList<>(byAsset.values());
    }

    private static void collectImages(Pattern pattern, String html, Map<String, String> out) {
        Matcher m = pattern.matcher(html);
        while (m.find() && out.size() < MAX_IMAGES) {
            String url = jsonUnescape(m.group(1));
            if (url == null || !url.startsWith("https://")) continue;
            if (isTinyAvatar(url)) continue;
            String key = assetKey(url);
            if (!out.containsKey(key)) {
                out.put(key, url);
            }
        }
    }

    private static boolean isTinyAvatar(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        // Skip tiny icons, profile avatars (t39.30808-1 with small resize), and static emoji assets
        if (lower.contains("emoji.php") || lower.contains("/rsrc.php/")) return true;
        if (lower.contains("p32x32") || lower.contains("p40x40") || lower.contains("p50x50")
                || lower.contains("s32x32") || lower.contains("s40x40") || lower.contains("s50x50")
                || lower.contains("s60x60") || lower.contains("s80x80")) {
            return true;
        }
        return false;
    }

    private static String assetKey(String url) {
        int q = url.indexOf('?');
        String base = q > 0 ? url.substring(0, q) : url;
        int slash = base.lastIndexOf('/');
        return slash >= 0 ? base.substring(slash + 1) : base;
    }

    private static String toDesktopFetchUrl(Uri link) {
        String host = cleanHost(link);
        if (host.equals("fb.watch")) {
            return "https://fb.watch" + (link.getEncodedPath() == null ? "" : link.getEncodedPath());
        }
        String path = link.getEncodedPath() == null ? "/" : link.getEncodedPath();
        String query = link.getEncodedQuery();
        StringBuilder sb = new StringBuilder("https://www.facebook.com").append(path);
        if (query != null && !query.isEmpty()) sb.append('?').append(query);
        return sb.toString();
    }

    private static String rewriteToDesktopHost(String url) {
        Uri parsed = Uri.parse(url);
        if (cleanHost(parsed).equals("facebook.com")) {
            String rawHost = parsed.getHost();
            if (rawHost != null && !rawHost.equalsIgnoreCase("www.facebook.com")) {
                return toDesktopFetchUrl(parsed);
            }
        }
        return url;
    }

    static boolean isAllowedRedirect(String address) {
        if (address == null) return false;
        Uri parsed = Uri.parse(address);
        if (!"https".equalsIgnoreCase(parsed.getScheme())) return false;
        return isFacebookHost(parsed);
    }

    private static String readHtml(InputStream stream) throws IOException {
        if (stream == null) return "";
        StringBuilder page = new StringBuilder();
        try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            char[] chunk = new char[8192];
            int read;
            while (page.length() < MAX_CHARS && (read = reader.read(chunk)) > 0) {
                page.append(chunk, 0, read);
            }
        }
        return page.toString();
    }

    private static String firstGroup(Pattern pattern, String input) {
        Matcher m = pattern.matcher(input);
        return m.find() ? m.group(1) : null;
    }

    private static List<String> segments(Uri link) {
        String path = link == null ? null : link.getPath();
        if (path == null || path.isEmpty()) return Collections.emptyList();
        String[] parts = path.split("/");
        List<String> kept = new ArrayList<>(parts.length);
        for (String part : parts) if (!part.isEmpty()) kept.add(part);
        return kept;
    }

    private static String query(Uri link, String name) {
        try {
            return link.getQueryParameter(name);
        } catch (RuntimeException notHierarchical) {
            return null;
        }
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).matches();
    }

    private static String cleanText(String text) {
        if (text == null) return "";
        return text.trim();
    }

    /** Unescapes JSON string escapes including \\/, \\n, \\", and \\uXXXX (including UTF-16 surrogate pairs). */
    static String jsonUnescape(String raw) {
        if (raw == null || raw.isEmpty()) return raw;
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch != '\\' || i + 1 >= raw.length()) {
                out.append(ch);
                continue;
            }
            char next = raw.charAt(++i);
            switch (next) {
                case '/': out.append('/'); break;
                case '"': out.append('"'); break;
                case '\\': out.append('\\'); break;
                case 'n': out.append('\n'); break;
                case 'r': out.append('\r'); break;
                case 't': out.append('\t'); break;
                case 'b': out.append('\b'); break;
                case 'f': out.append('\f'); break;
                case 'u':
                    if (i + 4 < raw.length()) {
                        String hex = raw.substring(i + 1, i + 5);
                        try {
                            out.append((char) Integer.parseInt(hex, 16));
                            i += 4;
                        } catch (NumberFormatException badHex) {
                            out.append("\\u");
                        }
                    } else {
                        out.append("\\u");
                    }
                    break;
                default:
                    out.append(next);
                    break;
            }
        }
        return out.toString();
    }

    static String htmlUnescape(String raw) {
        if (raw == null || raw.isEmpty()) return raw;
        String s = raw
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&#x2F;", "/")
            .replace("&#x3D;", "=")
            .replace("&#x3F;", "?");
        // Decode numeric HTML entities like &#xb7; or &#128517;
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (i < s.length()) {
            int amp = s.indexOf("&#", i);
            if (amp < 0) {
                out.append(s, i, s.length());
                break;
            }
            out.append(s, i, amp);
            int semi = s.indexOf(';', amp + 2);
            if (semi > amp + 2 && semi - amp <= 10) {
                String num = s.substring(amp + 2, semi);
                try {
                    int codePoint = (num.startsWith("x") || num.startsWith("X"))
                        ? Integer.parseInt(num.substring(1), 16)
                        : Integer.parseInt(num, 10);
                    out.appendCodePoint(codePoint);
                    i = semi + 1;
                    continue;
                } catch (IllegalArgumentException ignored) {
                    // Fall through and keep literal
                }
            }
            out.append("&#");
            i = amp + 2;
        }
        return out.toString();
    }
}
