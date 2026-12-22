package dev.loopmenu.music;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Turns the hub's answers into plain values. Every answer is treated as if someone wanted to do harm with it. */
final class HubModels {
    private static final Logger LOG = LoggerFactory.getLogger("loopmenumusic");
    static final long MAX_WALLPAPER = 25L << 20;
    static final long MAX_SONG = 15L << 20;
    static final int MAX_TITLE = 60;
    static final int MAX_ITEMS = 100;
    private static final int MAX_PAGES = 100_000;
    private static final double MAX_SECONDS = 24 * 3600;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern WHOLE = Pattern.compile("[0-9]{1,15}");
    private static final Set<String> TYPES = Set.of(HubItem.WALLPAPER, HubItem.SONG, HubItem.PRESET);

    private HubModels() {}

    static HubException bad(Throwable cause) {
        return new HubException("The hub sent an answer that makes no sense. Try again later.", cause);
    }

    /** One JSON object and nothing else, by the letter of the standard. */
    static JsonObject object(byte[] body) throws HubException {
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            JsonReader reader = new JsonReader(new StringReader(text));
            reader.setStrictness(Strictness.STRICT);
            JsonElement e = JsonParser.parseReader(reader);
            if (e instanceof JsonObject o && reader.peek() == JsonToken.END_DOCUMENT) return o;
            throw bad(null);
        } catch (HubException e) {
            throw e;
        } catch (CharacterCodingException e) {
            throw bad(e);
        } catch (IOException | RuntimeException | StackOverflowError e) {
            throw bad(e);
        }
    }

    static HubPage page(JsonObject o, URI base) throws HubException {
        int pages = (int) Math.min(MAX_PAGES, Math.max(1, whole(o, "pages", 1)));
        return new HubPage(items(o, base, false), Math.clamp(whole(o, "page", 1), 1, pages), pages);
    }

    /** Leaves out items that make no sense, so that one of them cannot hide the others. {@code own}: see item(). */
    static List<HubItem> items(JsonObject o, URI base, boolean own) throws HubException {
        if (!(o.get("items") instanceof JsonArray a)) throw bad(null);
        List<HubItem> items = new ArrayList<>();
        for (JsonElement e : a) {
            if (items.size() == MAX_ITEMS) break;
            try {
                if (e instanceof JsonObject i) items.add(item(i, base, own));
            } catch (HubException x) {
                LOG.debug("Skipped a hub item", x);
            }
        }
        return List.copyOf(items);
    }

    /** {@code own}: from the player's own list, where items have a status, and rejected ones no files any more. */
    static HubItem item(JsonObject o, URI base, boolean own) throws HubException {
        String type = text(o, "type");
        if (type == null || !TYPES.contains(type)) throw bad(null);
        HubItem.Picture picture = null;
        if (o.get("wallpaper") instanceof JsonObject w) {
            picture = new HubItem.Picture(url(text(w, "url"), base), size(w, MAX_WALLPAPER), sha(w),
                ext(w, Set.of("gif", "png", "jpg", "jpeg")), side(w, "width"), side(w, "height"));
        }
        HubItem.Sound sound = null;
        if (o.get("song") instanceof JsonObject s) {
            sound = new HubItem.Sound(url(text(s, "url"), base), size(s, MAX_SONG), sha(s), ext(s, Set.of("mp3", "ogg")),
                seconds(s), clean(text(s, "title"), 100), clean(text(s, "artist"), 100));
        }
        HubItem.Setup setup = null;
        if (o.get("preset") instanceof JsonObject p) {
            setup = new HubItem.Setup(MusicSettings.cleanSpeed(number(p, "speed", 1)), MusicSettings.cleanFit(text(p, "fit")),
                p.get("songHint") instanceof JsonObject h ? hint(h) : null);
        }
        boolean complete = switch (type) {
            case HubItem.WALLPAPER -> picture != null;
            case HubItem.SONG -> sound != null;
            default -> setup != null && (picture != null || sound != null);
        };
        if (!complete && !own) throw bad(null);
        String title = clean(text(o, "title"), MAX_TITLE);
        String author = clean(text(o, "author"), 32);
        String thumb = text(o, "thumb");
        return new HubItem(id(text(o, "id")), type, title.isEmpty() ? "Untitled" : title,
            author.isEmpty() ? "Unknown player" : author, uuid(text(o, "authorUuid")), time(o.get("createdAt")),
            (int) Math.min(Integer.MAX_VALUE, whole(o, "downloads", 0)), own ? clean(text(o, "status"), 20).toLowerCase(Locale.ROOT) : "",
            own ? clean(text(o, "reason"), 200) : "", thumb == null ? null : url(thumb, base), picture, sound, setup);
    }

    /** Null if it has no title or no length, because it could never be matched with a song. */
    static SongHint hint(JsonObject h) {
        String title = clean(text(h, "title"), 100);
        double seconds = seconds(h);
        return title.isEmpty() || seconds <= 0 ? null : new SongHint(title, clean(text(h, "artist"), 100), seconds);
    }

    static HubInfo info(JsonObject o) {
        JsonElement terms = o.get("termsVersion");
        return new HubInfo(clean(text(o, "name"), 40), Math.clamp(whole(o, "maxWallpaperBytes", MAX_WALLPAPER), 1, MAX_WALLPAPER),
            Math.clamp(whole(o, "maxSongBytes", MAX_SONG), 1, MAX_SONG),
            o.get("uploadsOpen") instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean(),
            terms instanceof JsonPrimitive p ? clean(p.getAsString(), 40) : "");
    }

    static String id(String id) throws HubException {
        if (id == null || !ID.matcher(id).matches()) throw bad(null);
        return id;
    }

    /** An address on the hub itself, nowhere else. */
    static URI url(String text, URI base) throws HubException {
        if (text == null || text.length() > 500) throw bad(null);
        URI u;
        try {
            u = base.resolve("/").resolve(text);
        } catch (IllegalArgumentException e) {
            throw bad(e);
        }
        if (!sameOrigin(u, base)) throw new HubException("The hub pointed to another website, so this was stopped.");
        return u;
    }

    static boolean sameOrigin(URI u, URI base) {
        return u.getHost() != null && u.getRawUserInfo() == null && u.getRawFragment() == null && origin(u).equals(origin(base));
    }

    /** Written as browsers and the hub do: lower case, and the port only if it is not the usual one. */
    static String origin(URI u) {
        String scheme = String.valueOf(u.getScheme()).toLowerCase(Locale.ROOT);
        int port = u.getPort();
        boolean usual = port == -1 || port == (scheme.equals("https") ? 443 : 80);
        return scheme + "://" + String.valueOf(u.getHost()).toLowerCase(Locale.ROOT) + (usual ? "" : ":" + port);
    }

    private static long size(JsonObject o, long max) throws HubException {
        long n = whole(o, "size", 0);
        if (n < 1 || n > max) throw bad(null);
        return n;
    }

    private static String sha(JsonObject o) throws HubException {
        String s = text(o, "sha256");
        if (s == null || !SHA.matcher(s).matches()) throw bad(null);
        return s;
    }

    private static String ext(JsonObject o, Set<String> allowed) throws HubException {
        String s = text(o, "ext");
        if (s == null || !allowed.contains(s)) throw bad(null);
        return s;
    }

    /** 0 if unknown. */
    private static int side(JsonObject o, String key) {
        long n = whole(o, key, 0);
        return n > WallpaperSources.MAX_SIDE ? 0 : (int) n;
    }

    private static double seconds(JsonObject o) { return Math.clamp(number(o, "seconds", 0), 0, MAX_SECONDS); }

    private static UUID uuid(String s) {
        try {
            return s == null || s.length() != 36 ? null : UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Milliseconds since 1970 or an ISO date. */
    private static Instant time(JsonElement e) {
        if (!(e instanceof JsonPrimitive p)) return null;
        String s = p.getAsString();
        if (s.length() > 40) return null;
        try {
            Instant t = p.isNumber() && WHOLE.matcher(s).matches() ? Instant.ofEpochMilli(Long.parseLong(s)) : Instant.parse(s);
            return t.isBefore(Instant.EPOCH) || t.isAfter(Instant.parse("2200-01-01T00:00:00Z")) ? null : t;
        } catch (DateTimeException e2) {
            return null;
        }
    }

    static long whole(JsonObject o, String key, long fallback) {
        return o.get(key) instanceof JsonPrimitive p && p.isNumber() && WHOLE.matcher(p.getAsString()).matches()
            ? Long.parseLong(p.getAsString()) : fallback;
    }

    static double number(JsonObject o, String key, double fallback) {
        // The length limit comes first: reading a number of a million digits takes a while.
        if (!(o.get(key) instanceof JsonPrimitive p) || !p.isNumber() || p.getAsString().length() > 40) return fallback;
        double d = p.getAsDouble();
        return Double.isFinite(d) ? d : fallback;
    }

    static String text(JsonObject o, String key) { return Preset.text(o, key); }

    /** One line without formatting codes, invisible characters or towers of accents; "" if nothing visible is left. */
    static String clean(String s, int max) {
        if (s == null) return "";
        if (s.length() > max * 8) s = s.substring(0, max * 8);
        StringBuilder b = new StringBuilder();
        boolean visible = false;
        boolean space = false;
        int marks = 0;
        for (int c : Normalizer.normalize(s, Normalizer.Form.NFC).codePoints().toArray()) {
            int type = Character.getType(c);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                space = true;
                continue;
            }
            boolean joiner = c == 0x200c || c == 0x200d; // part of ordinary emoji and of Persian and Indic words
            if (c == '\u00a7' || type == Character.CONTROL || type == Character.SURROGATE || type == Character.PRIVATE_USE
                || type == Character.UNASSIGNED || type == Character.FORMAT && !joiner) continue;
            boolean mark = type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK;
            marks = mark ? marks + 1 : 0;
            if (marks > 3) continue;
            if (space && !b.isEmpty()) b.append(' ');
            space = false;
            visible |= !mark && !joiner;
            b.appendCodePoint(c);
        }
        return visible ? Preset.cut(b.toString(), max) : "";
    }
}
