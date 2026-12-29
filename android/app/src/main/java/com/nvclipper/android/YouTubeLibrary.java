package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Reads the songs in the user's playlists and likes. All calls block. */
final class YouTubeLibrary {
    static final String LIKED = "liked";
    private static final String API = "https://www.googleapis.com/youtube/v3/";
    private static final int PAGE = 50;
    private static final int MAX_PAGES = 100;
    private static final long REBUILD_AFTER_MS = 24 * 60 * 60 * 1000;
    private static final int MAX_QUEUE = 50;      // watch_videos accepts no more

    static final class Song {
        final String id;
        final String title;
        final String artist;
        final LocalDate added;

        Song(String id, String title, String artist, LocalDate added) {
            this.id = id;
            this.title = title;
            this.artist = artist;
            this.added = added;
        }
    }

    private YouTubeLibrary() {
    }

    /**
     * @param listId playlist id, or LIKED
     * @param order list_start, list_end (both keep the playlist's order), newest_added, oldest_added or shuffle
     * @param words keep songs whose title or artist contains any of these; empty keeps all
     * @param since first day to include, or null; until: last day to include, or null
     */
    static List<Song> songs(Context context, String listId, String order, LocalDate since, LocalDate until,
            List<String> words, int limit)
            throws IOException {
        boolean liked = listId.equals(LIKED);
        String token = PlaylistSync.tokenBlocking(context);
        List<Song> all = liked ? likes(context, token)
                : fetch(listId, token, null, order.equals("list_start") && since == null && until == null
                        && words.isEmpty() ? limit : Integer.MAX_VALUE);
        List<Song> found = new ArrayList<>();
        for (Song song : all) {
            if ((since == null || !song.added.isBefore(since)) && (until == null || !song.added.isAfter(until))
                    && matches(song, words)) {
                found.add(song);
            }
        }
        if (order.equals("newest_added")) {
            Collections.sort(found, (a, b) -> b.added.compareTo(a.added));
        } else if (order.equals("oldest_added")) {
            Collections.sort(found, (a, b) -> a.added.compareTo(b.added));
        } else if (order.equals("shuffle")) {
            Collections.shuffle(found);
        } else if (order.equals("list_end")) {
            Collections.reverse(found);      // so that the limit keeps the end
        }
        List<Song> kept = new ArrayList<>();
        for (int i = 0; i < found.size() && kept.size() < limit; i += PAGE) {
            List<Song> batch = found.subList(i, Math.min(found.size(), i + PAGE));
            kept.addAll(liked ? musicOnly(batch, token) : batch);
        }
        kept = new ArrayList<>(kept.subList(0, Math.min(limit, kept.size())));
        if (order.equals("list_end")) {
            Collections.reverse(kept);
        }
        return kept;
    }

    /** Reads a list from its start, up to a known song or until there are enough. */
    private static List<Song> fetch(String listId, String token, Set<String> known, int enough) throws IOException {
        long started = SystemClock.elapsedRealtime();
        List<Song> songs = new ArrayList<>();
        String page = "";
        for (int i = 0; i < MAX_PAGES; i++) {
            JSONObject body = get(API + "playlistItems?part=snippet,contentDetails&maxResults=" + PAGE
                    + "&playlistId=" + Uri.encode(listId)
                    + (page.isEmpty() ? "" : "&pageToken=" + Uri.encode(page)), token);
            boolean met = false;
            try {
                JSONArray items = body.getJSONArray("items");
                for (int j = 0; j < items.length() && !met; j++) {
                    JSONObject details = items.getJSONObject(j).getJSONObject("contentDetails");
                    JSONObject snippet = items.getJSONObject(j).getJSONObject("snippet");
                    String id = details.getString("videoId");
                    met = known != null && known.contains(id);
                    if (!met && details.has("videoPublishedAt")) {      // absent when deleted or private
                        songs.add(new Song(id, snippet.getString("title"),
                                snippet.optString("videoOwnerChannelTitle").replace(" - Topic", ""),
                                Instant.parse(snippet.getString("publishedAt"))
                                        .atZone(ZoneId.systemDefault()).toLocalDate()));
                    }
                }
            } catch (JSONException exc) {
                throw new IOException("unreadable song list", exc);
            }
            page = body.optString("nextPageToken");
            if (met || page.isEmpty() || songs.size() >= enough) {
                break;
            }
        }
        Log.i("NvVoice", "read " + songs.size() + " songs in " + (SystemClock.elapsedRealtime() - started) + " ms");
        return songs;
    }

    // --- likes: there can be thousands, so a copy is kept and only new ones are read ---

    private static synchronized List<Song> likes(Context context, String token) throws IOException {
        List<Song> stored = loadLikes(context);
        Set<String> known = new HashSet<>();
        for (Song song : stored) {
            known.add(song.id);
        }
        List<Song> all = fetch("LL", token, known.isEmpty() ? null : known, Integer.MAX_VALUE);
        boolean changed = !all.isEmpty();
        all.addAll(stored);
        if (changed) {
            saveLikes(context, all);
        }
        return all;
    }

    /** Reads everything again once a day, which also drops likes that were taken back. */
    static void rebuildLikesIfOld(Context context) throws IOException {
        File file = likesFile(context);
        SharedPreferences prefs = context.getSharedPreferences("likes", Context.MODE_PRIVATE);
        if (file.exists() && Math.abs(System.currentTimeMillis() - prefs.getLong("built", 0)) < REBUILD_AFTER_MS) {
            return;
        }
        List<Song> all = fetch("LL", PlaylistSync.tokenBlocking(context), null, Integer.MAX_VALUE);
        synchronized (YouTubeLibrary.class) {
            saveLikes(context, all);
        }
        prefs.edit().putLong("built", System.currentTimeMillis()).apply();
    }

    private static File likesFile(Context context) {
        return new File(context.getFilesDir(), "likes.json");
    }

    private static List<Song> loadLikes(Context context) {
        List<Song> songs = new ArrayList<>();
        File file = likesFile(context);
        if (!file.exists()) {
            return songs;
        }
        try {
            JSONArray rows = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            for (int i = 0; i < rows.length(); i++) {
                JSONArray row = rows.getJSONArray(i);
                songs.add(new Song(row.getString(0), row.getString(1), row.getString(2), LocalDate.parse(row.getString(3))));
            }
        } catch (IOException | JSONException | RuntimeException exc) {
            Log.w("NvVoice", "stored likes are unreadable", exc);
            songs.clear();
        }
        return songs;
    }

    private static void saveLikes(Context context, List<Song> songs) throws IOException {
        JSONArray rows = new JSONArray();
        for (Song song : songs) {
            rows.put(new JSONArray().put(song.id).put(song.title).put(song.artist).put(song.added.toString()));
        }
        File fresh = new File(context.getFilesDir(), "likes.new");
        Files.write(fresh.toPath(), rows.toString().getBytes(StandardCharsets.UTF_8));
        if (!fresh.renameTo(likesFile(context))) {
            throw new IOException("likes could not be stored");
        }
    }

    private static boolean matches(Song song, List<String> words) {
        String text = (song.title + " " + song.artist).toLowerCase(Locale.ROOT);
        for (String word : words) {
            if (text.contains(word.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return words.isEmpty();
    }

    /** Likes include every kind of video. */
    private static List<Song> musicOnly(List<Song> songs, String token) throws IOException {
        if (songs.isEmpty()) {
            return songs;
        }
        StringBuilder ids = new StringBuilder();
        for (Song song : songs) {
            ids.append(ids.length() == 0 ? "" : ",").append(song.id);
        }
        Set<String> music = new HashSet<>();
        try {
            JSONArray items = get(API + "videos?part=snippet&maxResults=" + PAGE + "&id=" + ids, token)
                    .getJSONArray("items");
            for (int i = 0; i < items.length(); i++) {
                if ("10".equals(items.getJSONObject(i).getJSONObject("snippet").optString("categoryId"))) {
                    music.add(items.getJSONObject(i).getString("id"));
                }
            }
        } catch (JSONException exc) {
            throw new IOException("unreadable video list", exc);
        }
        List<Song> kept = new ArrayList<>();
        for (Song song : songs) {
            if (music.contains(song.id)) {
                kept.add(song);
            }
        }
        return kept;
    }

    /**
     * Turns songs into the query of a watch link. YouTube makes a temporary playlist for them. This address is not
     * documented, but YouTube Music ignores the position in a normal playlist link, so there is no direct way.
     */
    static String queue(List<String> ids) throws IOException {
        List<String> kept = ids.subList(0, Math.min(ids.size(), MAX_QUEUE));
        if (kept.size() == 1) {
            return "v=" + kept.get(0);
        }
        StringBuilder joined = new StringBuilder();
        for (String id : kept) {
            joined.append(joined.length() == 0 ? "" : ",").append(id);
        }
        HttpURLConnection connection = MusicAssistant.open("https://www.youtube.com/watch_videos?video_ids=" + joined);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("User-Agent", "Mozilla/5.0");
            int status = connection.getResponseCode();
            String target = connection.getHeaderField("Location");
            String list = target == null ? null : Uri.parse(target).getQueryParameter("list");
            if (list == null) {
                throw new IOException("no temporary playlist, status " + status);
            }
            return "v=" + kept.get(0) + "&list=" + Uri.encode(list);
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject get(String url, String token) throws IOException {
        HttpURLConnection connection = MusicAssistant.open(url);
        try {
            connection.setRequestProperty("Authorization", "Bearer " + token);
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new IOException("YouTube returned " + status + " "
                        + MusicAssistant.readAll(connection.getErrorStream()));
            }
            return new JSONObject(MusicAssistant.readAll(connection.getInputStream()));
        } catch (JSONException exc) {
            throw new IOException("unreadable YouTube answer", exc);
        } finally {
            connection.disconnect();
        }
    }
}
