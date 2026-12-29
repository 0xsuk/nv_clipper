package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Speech to text and song choice by OpenAI, song lookup by YouTube.
 * Network calls block: use a worker thread.
 */
final class MusicAssistant {
    static final String KEY_OPENAI = "openai";
    static final String KEY_YOUTUBE = "youtube";
    private static final String PLAYLISTS = "playlists";
    private static final String SYNCED = "synced_playlists";
    private static final String SYNCED_AT = "synced_at";
    private static final int MAX_HINTS = 200;
    private static final String PREFS = "assistant";
    private static final String OPENAI = "https://api.openai.com/v1/";
    private static final String SPEECH_MODEL = "gpt-transcribe";
    private static final String CHAT_MODEL = "gpt-6-luna";      // the cheapest one; enough for this
    private static final int MAX_OUTPUT_TOKENS = 1500;
    private static final int MAX_LOOKUPS = 3;
    private static final int MAX_OFFERED = 100;
    private static final int DAILY_LIMIT = 100;                 // spoken requests, a guard against runaway cost
    private static final int KEPT_TURNS = 10;

    private static final String INSTRUCTIONS =
            "運転中の人の音楽係。発言は音声認識の結果で、聞き間違いを含むので、曲名、歌手名、プレイリスト名は推測して直す。\n"
            + "say は声で読み上げる返事。話し言葉で1文、60文字以内。記号、絵文字、URLは使わない。\n"
            + "kind は次のどれか。使わない項目は、target は空文字、numbers は空、count は1にする。\n"
            + "playlist: 下の一覧のプレイリストを最初から流す。target は一覧の名前をそのまま写す。\n"
            + "song: 1曲を探して流す。target は「歌手名 曲名」。雰囲気だけの頼みなら、合う実在の曲を1つ選ぶ。\n"
            + "songs: find_songs の show で見た曲から選んで流す。numbers に曲の番号を流す順に入れる。最大50。\n"
            + "next: count 曲先へ進む。previous: count 曲前に流した曲へ戻る。restart: 今の曲を最初から。\n"
            + "pause: 止める。resume: 再開する。none: それ以外。\n"
            + "いいねした曲、プレイリストの何番目や最後の曲、追加した時期、中の曲を指定する頼みは find_songs を使う。"
            + "条件だけで決まるなら mode は play。曲名を見ないと選べない頼み(雰囲気など)だけ show。\n"
            + "今のプレイリスト、今流れているものとは、会話で最後にかけたもののこと。前に頼まれた曲も会話から探す。\n"
            + "知らないことは知らないと言う。\n";

    private static final List<String[]> turns = new ArrayList<>();

    /** A failure with a sentence that can be read aloud. */
    static final class Trouble extends IOException {
        final String spoken;

        Trouble(String spoken, String detail) {
            super(detail);
            this.spoken = spoken;
        }
    }

    static final class Reply {
        final String say;
        final String kind;
        final String target;
        final List<YouTubeLibrary.Song> songs;
        final int count;

        Reply(String say, String kind, String target, List<YouTubeLibrary.Song> songs, int count) {
            this.say = say;
            this.kind = kind;
            this.target = target;
            this.songs = songs;
            this.count = count;
        }
    }

    private MusicAssistant() {
    }

    // --- settings ---

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String key(Context context, String name) {
        return prefs(context).getString(name, "");
    }

    static void saveKey(Context context, String name, String value) {
        prefs(context).edit().putString(name, value).apply();
    }

    static String playlistText(Context context) {
        return prefs(context).getString(PLAYLISTS, "");
    }

    static void savePlaylistText(Context context, String text) {
        prefs(context).edit().putString(PLAYLISTS, text).apply();
    }

    /** One playlist per line: name, a space, link. Lines without a playlist link are skipped. */
    static Map<String, String> playlists(Context context) {
        Map<String, String> found = new LinkedHashMap<>();
        for (String raw : playlistText(context).split("\n")) {
            String line = raw.trim();
            int start = line.indexOf("https://");
            if (start <= 0) {
                continue;
            }
            String name = line.substring(0, start).trim();
            String id = Uri.parse(line.substring(start)).getQueryParameter("list");
            if (!name.isEmpty() && id != null && !id.isEmpty()) {
                found.put(name, id);
            }
        }
        try {
            JSONArray synced = new JSONArray(prefs(context).getString(SYNCED, "[]"));
            for (int i = 0; i < synced.length(); i++) {
                JSONArray entry = synced.getJSONArray(i);
                if (!found.containsKey(entry.getString(0))) {
                    found.put(entry.getString(0), entry.getString(1));
                }
            }
        } catch (JSONException exc) {
            Log.w("NvVoice", "stored playlists are unreadable", exc);
        }
        return found;
    }

    static long lastSyncMs(Context context) {
        return prefs(context).getLong(SYNCED_AT, 0);
    }

    /** Replaces the stored copy only after every page has arrived. */
    static int downloadPlaylists(Context context, String token) throws IOException {
        JSONArray all = new JSONArray();
        String page = "";
        try {
            do {
                HttpURLConnection connection = open("https://www.googleapis.com/youtube/v3/playlists?part=snippet"
                        + "&mine=true&maxResults=50" + (page.isEmpty() ? "" : "&pageToken=" + Uri.encode(page)));
                try {
                    connection.setRequestProperty("Authorization", "Bearer " + token);
                    int status = connection.getResponseCode();
                    if (status != 200) {
                        throw new IOException("YouTube playlists returned " + status + " "
                                + readAll(connection.getErrorStream()));
                    }
                    JSONObject body = new JSONObject(readAll(connection.getInputStream()));
                    JSONArray items = body.getJSONArray("items");
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject item = items.getJSONObject(i);
                        all.put(new JSONArray()
                                .put(item.getJSONObject("snippet").getString("title").trim()).put(item.getString("id")));
                    }
                    page = body.optString("nextPageToken");
                } finally {
                    connection.disconnect();
                }
            } while (!page.isEmpty());
        } catch (JSONException exc) {
            throw new IOException("unreadable playlist answer", exc);
        }
        prefs(context).edit().putString(SYNCED, all.toString())
                .putLong(SYNCED_AT, System.currentTimeMillis()).apply();
        return all.length();
    }

    // --- OpenAI ---

    static String transcribe(Context context, File audio) throws IOException {
        countRequest(context);
        String boundary = UUID.randomUUID().toString();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        addField(body, boundary, "model", SPEECH_MODEL);
        addField(body, boundary, "languages[]", "ja");
        int hints = 0;
        for (String name : playlists(context).keySet()) {
            if (hints++ == MAX_HINTS) {
                break;
            }
            addField(body, boundary, "keywords[]", name.replaceAll("[<>\\r\\n]", " "));
        }
        write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.m4a\"\r\n"
                + "Content-Type: audio/mp4\r\n\r\n");
        try (InputStream input = new FileInputStream(audio)) {
            copy(input, body);
        }
        write(body, "\r\n--" + boundary + "--\r\n");
        try {
            return openAi(context, "audio/transcriptions", "multipart/form-data; boundary=" + boundary,
                    body.toByteArray()).getString("text").trim();
        } catch (JSONException exc) {
            throw new IOException("unreadable transcription", exc);
        }
    }

    static synchronized Reply ask(Context context, String heard) throws IOException {
        try {
            Map<String, String> playlists = playlists(context);
            String instructions = INSTRUCTIONS
                    + "今は" + new SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale.JAPAN).format(new Date()) + "。週は月曜から。\n"
                    + "プレイリスト一覧: " + new JSONArray(playlists.keySet());
            JSONArray input = new JSONArray();
            for (String[] turn : turns) {
                input.put(new JSONObject().put("role", "user").put("content", turn[0]));
                input.put(new JSONObject().put("role", "assistant").put("content", turn[1]));
            }
            input.put(new JSONObject().put("role", "user").put("content", heard));
            List<YouTubeLibrary.Song> offered = new ArrayList<>();
            for (int round = 0; ; round++) {
                JSONObject request = new JSONObject()
                        .put("model", CHAT_MODEL)
                        .put("store", false)
                        .put("include", new JSONArray().put("reasoning.encrypted_content"))
                        .put("reasoning", new JSONObject().put("effort", "low"))
                        .put("max_output_tokens", MAX_OUTPUT_TOKENS)
                        .put("instructions", instructions)
                        .put("input", input)
                        .put("tools", new JSONArray().put(songsTool()))
                        .put("tool_choice", round < MAX_LOOKUPS ? "auto" : "none")
                        .put("text", new JSONObject().put("format", new JSONObject().put("type", "json_schema")
                                .put("name", "reply").put("strict", true).put("schema", replySchema())));
                JSONObject response = openAi(context, "responses", "application/json",
                        request.toString().getBytes(StandardCharsets.UTF_8));
                JSONArray output = response.getJSONArray("output");
                boolean looked = false;
                for (int i = 0; i < output.length(); i++) {
                    JSONObject item = output.getJSONObject(i);
                    input.put(item);
                    if ("function_call".equals(item.optString("type"))) {
                        JSONObject wanted = new JSONObject(item.getString("arguments"));
                        if (wanted.getString("mode").equals("play")) {
                            Reply reply = playFound(context, playlists, wanted);
                            remember(heard, new JSONObject().put("say", reply.say).put("kind", reply.kind)
                                    .put("target", wanted.getString("source")).put("numbers", new JSONArray())
                                    .put("count", 1).toString(), reply);
                            return reply;
                        }
                        looked = true;
                        input.put(new JSONObject().put("type", "function_call_output")
                                .put("call_id", item.getString("call_id"))
                                .put("output", show(context, playlists, wanted, offered)));
                    }
                }
                if (looked) {
                    continue;
                }
                String json = outputText(response);
                Reply reply = readReply(new JSONObject(json), offered);
                remember(heard, json, reply);
                return reply;
            }
        } catch (JSONException exc) {
            throw new IOException("unreadable reply", exc);
        }
    }

    private static JSONObject replySchema() throws JSONException {
        JSONObject text = new JSONObject().put("type", "string");
        JSONObject number = new JSONObject().put("type", "integer");
        JSONArray kinds = new JSONArray(Arrays.asList(
                "playlist", "song", "songs", "next", "previous", "restart", "pause", "resume", "none"));
        return object(new JSONObject()
                .put("say", text)
                .put("kind", new JSONObject().put("type", "string").put("enum", kinds))
                .put("target", text)
                .put("numbers", new JSONObject().put("type", "array").put("items", number))
                .put("count", number));
    }

    private static JSONObject songsTool() throws JSONException {
        JSONObject day = new JSONObject().put("type", "string").put("description", "YYYY-MM-DD。指定しないなら空文字");
        return new JSONObject().put("type", "function").put("name", "find_songs").put("strict", true)
                .put("description", "プレイリストか、いいねした曲から条件に合う曲を探す")
                .put("parameters", object(new JSONObject()
                        .put("mode", new JSONObject().put("type", "string")
                                .put("enum", new JSONArray(Arrays.asList("play", "show")))
                                .put("description", "play はすぐ流して終わる。show は「番号|曲名|歌手」を返す"))
                        .put("say", new JSONObject().put("type", "string").put("description", "play のときの返事"))
                        .put("start", new JSONObject().put("type", "integer")
                                .put("description", "合う曲の何番目から流すか。普通は1"))
                        .put("source", new JSONObject().put("type", "string")
                                .put("description", "プレイリスト名。いいねした曲なら " + YouTubeLibrary.LIKED))
                        .put("order", new JSONObject().put("type", "string")
                                .put("enum", new JSONArray(Arrays.asList(
                                        "list_start", "list_end", "newest_added", "oldest_added", "shuffle")))
                                .put("description", "list_start は先頭から、list_end は末尾の limit 曲。どちらも並びは元のまま"))
                        .put("added_since", day)
                        .put("added_until", day)
                        .put("words", new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string"))
                                .put("description", "曲名か歌手名で絞る語。どれかを含めば合う。"
                                        + "英語とカタカナなど表記の違いを全部入れる。絞らないなら空"))
                        .put("limit", new JSONObject().put("type", "integer")
                                .put("description", "1から" + MAX_OFFERED + "。続けて流すなら50、1曲だけなら1"))));
    }

    /** A strict schema has to list every property as required. */
    private static JSONObject object(JSONObject properties) throws JSONException {
        return new JSONObject().put("type", "object").put("properties", properties)
                .put("required", properties.names()).put("additionalProperties", false);
    }

    /** Plays by the conditions alone: the song names never go to OpenAI, apart from three kept as memory. */
    private static Reply playFound(Context context, Map<String, String> playlists, JSONObject wanted)
            throws JSONException, IOException {
        List<YouTubeLibrary.Song> songs = new ArrayList<>();
        try {
            int start = Math.max(1, wanted.getInt("start"));
            songs = find(context, playlists, wanted, start - 1);
            songs = songs.subList(Math.min(start - 1, songs.size()), songs.size());
        } catch (IllegalArgumentException | DateTimeParseException exc) {
            Log.w("NvVoice", "unusable conditions: " + exc.getMessage());
        }
        if (songs.isEmpty()) {
            return new Reply("合う曲が見つかりませんでした", "none", "", songs, 1);
        }
        return new Reply(wanted.getString("say").trim(), "songs", "", songs, 1);
    }

    private static String show(Context context, Map<String, String> playlists, JSONObject wanted,
            List<YouTubeLibrary.Song> offered) throws JSONException, IOException {
        List<YouTubeLibrary.Song> songs;
        try {
            songs = find(context, playlists, wanted, 0);
        } catch (IllegalArgumentException | DateTimeParseException exc) {
            return exc.getMessage();
        }
        StringBuilder lines = new StringBuilder(songs.isEmpty() ? "合う曲はない" : "");
        for (YouTubeLibrary.Song song : songs) {
            offered.add(song);
            lines.append(offered.size()).append('|').append(song.title).append('|').append(song.artist).append('\n');
        }
        return lines.toString();
    }

    private static List<YouTubeLibrary.Song> find(Context context, Map<String, String> playlists, JSONObject wanted,
            int extra) throws JSONException, IOException {
        String source = wanted.getString("source");
        String id = playlists.containsKey(source) ? playlists.get(source)
                : source.equals(YouTubeLibrary.LIKED) ? YouTubeLibrary.LIKED : null;
        if (id == null) {
            throw new IllegalArgumentException("その名前のプレイリストはない");
        }
        List<String> words = new ArrayList<>();
        for (int i = 0; i < wanted.getJSONArray("words").length(); i++) {
            String word = wanted.getJSONArray("words").getString(i).trim();
            if (!word.isEmpty()) {
                words.add(word);
            }
        }
        int limit = Math.max(1, Math.min(MAX_OFFERED, wanted.getInt("limit"))) + extra;
        return YouTubeLibrary.songs(context, id, wanted.getString("order"), day(wanted.getString("added_since")),
                day(wanted.getString("added_until")), words, limit);
    }

    private static LocalDate day(String text) {
        return text.trim().isEmpty() ? null : LocalDate.parse(text.trim());
    }

    private static Reply readReply(JSONObject body, List<YouTubeLibrary.Song> offered) throws JSONException {
        List<YouTubeLibrary.Song> picked = new ArrayList<>();
        JSONArray numbers = body.getJSONArray("numbers");
        for (int i = 0; i < numbers.length(); i++) {
            int number = numbers.getInt(i);
            if (number >= 1 && number <= offered.size()) {
                picked.add(offered.get(number - 1));
            }
        }
        return new Reply(body.getString("say").trim(), body.getString("kind"), body.getString("target").trim(),
                picked, Math.max(1, Math.min(20, body.getInt("count"))));
    }

    private static void remember(String heard, String json, Reply reply) throws JSONException {
        turns.add(new String[]{heard, remembered(json, reply)});
        if (turns.size() > KEPT_TURNS) {
            turns.remove(0);
        }
    }

    /** The numbers mean nothing in later requests, so the first titles are kept instead. */
    private static String remembered(String json, Reply reply) throws JSONException {
        JSONObject body = new JSONObject(json);
        if (!reply.songs.isEmpty()) {
            List<String> titles = new ArrayList<>();
            for (YouTubeLibrary.Song song : reply.songs.subList(0, Math.min(3, reply.songs.size()))) {
                titles.add(song.artist + " " + song.title);
            }
            body.put("numbers", new JSONArray()).put("target", body.getString("target") + " " + titles + " など" + reply.songs.size() + "曲");
        }
        return body.toString();
    }

    private static String outputText(JSONObject response) throws JSONException, IOException {
        JSONArray output = response.getJSONArray("output");
        for (int i = 0; i < output.length(); i++) {
            JSONArray content = output.getJSONObject(i).optJSONArray("content");
            for (int j = 0; content != null && j < content.length(); j++) {
                if ("output_text".equals(content.getJSONObject(j).optString("type"))) {
                    return content.getJSONObject(j).getString("text");
                }
            }
        }
        throw new IOException("no reply text, status " + response.optString("status"));
    }

    private static JSONObject openAi(Context context, String path, String type, byte[] body) throws IOException {
        HttpURLConnection connection = open(OPENAI + path);
        try {
            connection.setRequestProperty("Authorization", "Bearer " + key(context, KEY_OPENAI));
            connection.setRequestProperty("Content-Type", type);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            if (status == 200) {
                JSONObject answer = new JSONObject(readAll(connection.getInputStream()));
                JSONObject usage = answer.optJSONObject("usage");
                if (usage != null && usage.has("input_tokens")) {
                    Log.i("NvVoice", "tokens in " + usage.optInt("input_tokens") + " out " + usage.optInt("output_tokens"));
                }
                return answer;
            }
            String code = "";
            try {
                code = new JSONObject(readAll(connection.getErrorStream())).getJSONObject("error").optString("code");
            } catch (JSONException ignored) {
                // The status alone is enough.
            }
            String detail = "OpenAI " + path + " returned " + status + " " + code;
            if (status == 401 || status == 403) {
                throw new Trouble("オープンエーアイのキーが使えません", detail);
            }
            if (status == 429) {
                boolean money = code.contains("credit") || code.contains("spend") || code.contains("quota");
                throw new Trouble(money ? "オープンエーアイの残高か上限に達しました" : "混み合っています。少し待ってください", detail);
            }
            throw new IOException(detail);
        } catch (JSONException exc) {
            throw new IOException("unreadable response from " + path, exc);
        } finally {
            connection.disconnect();
        }
    }

    private static synchronized void countRequest(Context context) throws Trouble {
        long today = System.currentTimeMillis() / (24 * 60 * 60 * 1000L);
        SharedPreferences prefs = prefs(context);
        int used = prefs.getLong("day", 0) == today ? prefs.getInt("used", 0) : 0;
        if (used >= DAILY_LIMIT) {
            throw new Trouble("今日の回数の上限に達しました", "daily limit");
        }
        prefs.edit().putLong("day", today).putInt("used", used + 1).apply();
    }

    // --- YouTube ---

    /** Returns the video id of the best match in YouTube's music category, or null. */
    static String findSong(Context context, String song) throws IOException {
        HttpURLConnection connection = open("https://www.googleapis.com/youtube/v3/search?part=id&type=video"
                + "&videoCategoryId=10&maxResults=1&regionCode=JP&q=" + URLEncoder.encode(song, "UTF-8"));
        try {
            connection.setRequestProperty("X-Goog-Api-Key", key(context, KEY_YOUTUBE));
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new Trouble("曲の検索に失敗しました", "YouTube search returned " + status);
            }
            JSONArray items = new JSONObject(readAll(connection.getInputStream())).getJSONArray("items");
            return items.length() == 0 ? null : items.getJSONObject(0).getJSONObject("id").getString("videoId");
        } catch (JSONException exc) {
            throw new IOException("unreadable search result", exc);
        } finally {
            connection.disconnect();
        }
    }

    // --- helpers ---

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(15000);
        return connection;
    }

    private static void addField(ByteArrayOutputStream body, String boundary, String name, String value) throws IOException {
        write(body, "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n");
    }

    private static void write(ByteArrayOutputStream body, String text) throws IOException {
        body.write(text.getBytes(StandardCharsets.UTF_8));
    }

    static String readAll(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        if (input != null) {
            copy(input, output);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[8192];
        for (int count = input.read(buffer); count >= 0; count = input.read(buffer)) {
            output.write(buffer, 0, count);
        }
    }
}
