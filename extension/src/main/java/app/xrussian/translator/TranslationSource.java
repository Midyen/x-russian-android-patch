package app.xrussian.translator;

import org.json.JSONArray;
import org.json.JSONObject;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads original public post bodies. Never removes handles or ordinary links by guesswork. */
public final class TranslationSource {
    public static final int MAX_TEXT = 100000;
    private static final int MAX_MODELS = 2500;
    private static final LinkedHashMap<String, Range> ranges = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Post> posts = new LinkedHashMap<>();
    private static final Pattern TRAILING_TOKEN = Pattern.compile("[^\\s()\\[\\]{}<>\"'«»“”‘’]*$");
    private static final Pattern URL_PREFIX = Pattern.compile("(?:[a-z][a-z\\d+.-]*://|www\\.|(?:mailto|tel|urn|data):)|(?:[\\p{L}\\p{N}-]+\\.)+[\\p{L}\\p{N}-]+(?:[/?#:]|$)|[\\p{L}\\p{N}][\\p{L}\\p{N}.-]*\\.$", Pattern.CASE_INSENSITIVE);

    private TranslationSource() {}
    public static final class Post {
        public final String id, text, language;
        public final boolean isLong;
        public final List<String> mediaUrls;
        public Post(String id, String text, String language, boolean isLong, List<String> mediaUrls) {
            if (text == null || text.length() > MAX_TEXT) throw new IllegalArgumentException("Invalid original length");
            this.id = id == null ? "" : id;
            this.text = text;
            this.language = language == null ? "" : language;
            this.isLong = isLong;
            this.mediaUrls = Collections.unmodifiableList(validUrls(mediaUrls));
        }
    }
    private static final class Range {
        final String text; final int start, end;
        Range(String text, int start, int end) { this.text = text; this.start = start; this.end = end; }
    }
    private static JSONObject object(JSONObject value, String key) { return value == null ? null : value.optJSONObject(key); }
    private static String string(JSONObject value, String key) {
        Object raw = value == null ? null : value.opt(key);
        return raw instanceof String ? (String) raw : "";
    }
    private static int[] range(JSONObject source) {
        JSONArray value = source == null ? null : source.optJSONArray("display_text_range");
        if (value == null || value.length() != 2) return null;
        Object first = value.opt(0), last = value.opt(1);
        if (!(first instanceof Number) || !(last instanceof Number)) return null;
        double start = ((Number) first).doubleValue(), end = ((Number) last).doubleValue();
        if (!Double.isFinite(start) || !Double.isFinite(end) || start != Math.floor(start) || end != Math.floor(end) || start < 0 || end < start || end > MAX_TEXT) return null;
        return new int[]{(int) start, (int) end};
    }
    public static synchronized Post read(JSONObject tweet) {
        JSONObject legacy = object(tweet, "legacy");
        if (legacy == null || !(legacy.opt("full_text") instanceof String)) return null;
        String id = string(tweet, "rest_id");
        if (id.isEmpty()) id = string(legacy, "id_str");
        if (!id.matches("\\d{1,30}")) return null;
        JSONObject note = object(object(object(tweet, "note_tweet"), "note_tweet_results"), "result");
        String noteText = string(note, "text"), legacyText = string(legacy, "full_text");
        boolean isLong = !noteText.isEmpty();
        String raw = isLong ? noteText : legacyText;
        if (raw.length() > MAX_TEXT) return null;
        List<String> media = attachedMediaUrls(legacy, note, id);
        return fromFields(id, raw, string(legacy, "lang"), isLong, range(isLong ? note : legacy), media);
    }
    public static synchronized Post fromFields(String id, String rawText, String language, boolean isLong, int[] displayRange, List<String> mediaUrls) {
        if (rawText == null || rawText.length() > MAX_TEXT) return null;
        String sourceKey = (isLong ? "note:" : "legacy:") + (id == null ? "" : id);
        String body = displayText(sourceKey, rawText, displayRange);
        List<String> media = validUrls(mediaUrls);
        Post previous = id == null || id.isEmpty() ? null : posts.get(id);
        if (previous != null) {
            List<String> joined = new ArrayList<>(previous.mediaUrls); joined.addAll(media); media = validUrls(joined);
            if (language == null || language.isEmpty() || "und".equals(language)) language = previous.language;
            if (previous.isLong && !isLong) {
                body = previous.text; isLong = true;
                if (!previous.language.isEmpty() && !"und".equals(previous.language)) language = previous.language;
            }
        }
        Post result = new Post(id, cleanMediaText(body, media), language, isLong, media);
        if (id != null && !id.isEmpty()) { posts.remove(id); posts.put(id, result); trim(posts); }
        return result;
    }
    private static String displayText(String key, String text, int[] supplied) {
        Range range = null;
        int count = text.codePointCount(0, text.length());
        if (supplied != null && supplied.length == 2 && supplied[0] >= 0 && supplied[1] >= supplied[0] && supplied[1] <= count) {
            range = new Range(text, supplied[0], supplied[1]); ranges.remove(key); ranges.put(key, range); trim(ranges);
        } else {
            Range old = ranges.get(key);
            if (old != null && old.text.equals(text)) range = old;
        }
        return range == null ? text : text.substring(text.offsetByCodePoints(0, range.start), text.offsetByCodePoints(0, range.end));
    }
    private static <T> void trim(LinkedHashMap<String, T> map) { while (map.size() > MAX_MODELS) map.remove(map.keySet().iterator().next()); }
    private static List<String> validUrls(List<String> raw) {
        TreeSet<String> result = new TreeSet<>();
        if (raw != null) for (String value : raw) {
            if (result.size() >= 128) break;
            if (value == null || value.isEmpty() || value.length() > 4096 || Pattern.compile("\\s").matcher(value).find()) continue;
            try {
                URI uri = new URI(value.matches("(?i)^https?://.*") ? value : "https://" + value);
                if (("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme())) && uri.getHost() != null && uri.getHost().contains(".")) result.add(value);
            } catch (Exception ignored) {}
        }
        return new ArrayList<>(result);
    }
    public static String cleanMediaText(String text, List<String> mediaUrls) {
        String result = text == null ? "" : text;
        for (String url : validUrls(mediaUrls)) {
            Pattern pattern = Pattern.compile("(^|[\\s(\\[<{\"'«“‘]|[.,!?;:])" + Pattern.quote(url) + "(?=$|[\\s)\\]}>\"'»”’]|[.,!?;:]+(?=$|[\\s)\\]}>\"'»”’]))");
            Matcher match = pattern.matcher(result); StringBuffer replaced = new StringBuffer();
            while (match.find()) {
                String prefix = match.group(1), before = result.substring(0, match.start() + prefix.length());
                Matcher token = TRAILING_TOKEN.matcher(before);
                boolean contained = token.find() && URL_PREFIX.matcher(token.group()).find();
                match.appendReplacement(replaced, Matcher.quoteReplacement(contained ? match.group() : prefix));
            }
            match.appendTail(replaced); result = replaced.toString();
        }
        return result.replaceAll("(?m)[ \\t]+(?=\\r?$)", "").trim();
    }
    private static List<String> attachedMediaUrls(JSONObject legacy, JSONObject note, String id) {
        List<String> values = new ArrayList<>();
        JSONObject entities = object(legacy, "entities"), noteEntities = object(note, "entity_set"), noteMedia = object(note, "media");
        JSONArray[] groups = { entities == null ? null : entities.optJSONArray("media"),
            object(legacy, "extended_entities") == null ? null : object(legacy, "extended_entities").optJSONArray("media"),
            noteEntities == null ? null : noteEntities.optJSONArray("media"),
            object(note, "extended_entities") == null ? null : object(note, "extended_entities").optJSONArray("media"),
            note == null ? null : note.optJSONArray("media"), noteMedia == null ? null : noteMedia.optJSONArray("media"), noteMedia == null ? null : noteMedia.optJSONArray("inline_media") };
        for (JSONArray group : groups) if (group != null) for (int index = 0; index < Math.min(128, group.length()); index++) {
            JSONObject entity = group.optJSONObject(index); if (entity == null) continue;
            String type = string(entity, "type"), key = string(entity, "media_key"), raw = string(entity, "media_url_https");
            if (raw.isEmpty()) raw = string(entity, "media_url");
            boolean attachment = "photo".equals(type) || "video".equals(type) || "animated_gif".equals(type) || key.matches("(?:3|7|13)_\\d+");
            try { attachment |= new URI(raw).getHost() != null && new URI(raw).getHost().matches("(?i)(?:pbs|video)\\.twimg\\.com"); } catch (Exception ignored) {}
            if (attachment) addLinks(values, entity);
        }
        JSONObject[] owners = {entities, noteEntities};
        for (JSONObject owner : owners) {
            JSONArray urls = owner == null ? null : owner.optJSONArray("urls");
            if (urls == null) continue;
            for (int index = 0; index < Math.min(128, urls.length()); index++) {
                JSONObject entity = urls.optJSONObject(index); if (entity == null) continue;
                try {
                    URI uri = new URI(string(entity, "expanded_url"));
                    if (uri.getHost() != null && uri.getHost().matches("(?i)(?:(?:www|mobile|m)\\.)?(?:x|twitter)\\.com") && uri.getPath().matches("/[^/]+/status/" + Pattern.quote(id) + "/(?:photo|video)/\\d+/?")) addLinks(values, entity);
                } catch (Exception ignored) {}
            }
        }
        return validUrls(values);
    }
    private static void addLinks(List<String> values, JSONObject entity) {
        for (String key : new String[]{"url", "expanded_url", "display_url"}) { String value = string(entity, key); if (!value.isEmpty() && values.size() < 384) values.add(value); }
    }
}
