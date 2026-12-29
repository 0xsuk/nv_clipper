package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final int MAX_OUTPUT_TOKENS = 600;
    private static final int DAILY_LIMIT = 100;                 // spoken requests, a guard against runaway cost
    private static final int KEPT_TURNS = 6;
    private static final long FORGET_AFTER_MS = 15 * 60 * 1000;

    private static final String INSTRUCTIONS =
            "運転中の人の音楽係。発言は音声認識の結果で、聞き間違いを含むので、曲名、歌手名、プレイリスト名は推測して直す。\n"
            + "say は声で読み上げる返事。話し言葉で1文、60文字以内。記号、絵文字、URLは使わない。\n"
            + "kind は playlist、song、none のどれか。\n"
            + "playlist: 下の一覧のどれかを頼まれたとき。target は一覧の名前をそのまま写す。\n"
            + "song: それ以外の音楽を頼まれたとき。target は「歌手名 曲名」。雰囲気だけの頼みなら、合う実在の曲を1つ選ぶ。\n"
            + "none: 音楽をかける頼みではないとき。target は空文字。\n"
            + "知らないことは知らないと言う。\n"
            + "プレイリスト一覧: ";

    private static final List<String[]> turns = new ArrayList<>();
    private static long lastTurnMs;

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

        Reply(String say, String kind, String target) {
            this.say = say;
            this.kind = kind;
            this.target = target;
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
        if (SystemClock.elapsedRealtime() - lastTurnMs > FORGET_AFTER_MS) {
            turns.clear();
        }
        try {
            JSONObject text = new JSONObject().put("type", "string");
            JSONObject schema = new JSONObject()
                    .put("type", "object")
                    .put("properties", new JSONObject()
                            .put("say", text)
                            .put("kind", new JSONObject().put("type", "string")
                                    .put("enum", new JSONArray().put("playlist").put("song").put("none")))
                            .put("target", text))
                    .put("required", new JSONArray().put("say").put("kind").put("target"))
                    .put("additionalProperties", false);
            JSONArray input = new JSONArray();
            for (String[] turn : turns) {
                input.put(new JSONObject().put("role", "user").put("content", turn[0]));
                input.put(new JSONObject().put("role", "assistant").put("content", turn[1]));
            }
            input.put(new JSONObject().put("role", "user").put("content", heard));
            JSONObject request = new JSONObject()
                    .put("model", CHAT_MODEL)
                    .put("store", false)
                    .put("reasoning", new JSONObject().put("effort", "low"))
                    .put("max_output_tokens", MAX_OUTPUT_TOKENS)
                    .put("instructions", INSTRUCTIONS + new JSONArray(playlists(context).keySet()))
                    .put("input", input)
                    .put("text", new JSONObject().put("format", new JSONObject()
                            .put("type", "json_schema").put("name", "reply").put("strict", true).put("schema", schema)));
            JSONObject response = openAi(context, "responses", "application/json",
                    request.toString().getBytes(StandardCharsets.UTF_8));
            String json = outputText(response);
            JSONObject body = new JSONObject(json);
            Reply reply = new Reply(body.getString("say").trim(), body.getString("kind"), body.getString("target").trim());
            turns.add(new String[]{heard, json});
            if (turns.size() > KEPT_TURNS) {
                turns.remove(0);
            }
            lastTurnMs = SystemClock.elapsedRealtime();
            return reply;
        } catch (JSONException exc) {
            throw new IOException("unreadable reply", exc);
        }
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
                return new JSONObject(readAll(connection.getInputStream()));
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

    private static HttpURLConnection open(String url) throws IOException {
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

    private static String readAll(InputStream input) throws IOException {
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
