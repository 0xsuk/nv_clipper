package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.media.MediaMetadataRetriever;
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
import java.util.regex.Pattern;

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
    private static final int MAX_OUTPUT_TOKENS = 16000;      // thinking counts too
    private static final List<String> EFFORTS = Arrays.asList("low", "medium", "high");
    private static final int MAX_LOOKUPS = 3;
    private static final int MAX_OFFERED = 100;
    private static final int DAILY_LIMIT = 100;                 // spoken requests, a guard against runaway cost
    private static final int DEFAULT_TURNS = 10;
    private static final int MAX_TURNS = 100;

    private static final int MOST_LETTERS = 180;
    private static final Pattern LONG_IS_FINE = Pattern.compile("詳し|くわし|細か|じっくり|丁寧に|深掘り|全部教え|もっと(教え|話|知り|聞)|続き|長く|長め");
    /** What fits on the screen without scrolling */
    private static final String LENGTH = "長くても140文字まで。手順も要点だけ順番に言う。"
            + "「詳しく」「長くてもいい」など、長い説明を求める言い方をされた質問にだけ、もっと長く話す。";
    private static final String INSTRUCTIONS =
            "あなたは「ナビ」。車の中で声で話す、普通のアシスタント。音楽や地図やこのアプリの操作もできるが、それだけの係ではない。"
            + "雑談、相談、知識、スマホやほかのアプリの使い方など、どんな話題にも普通に付き合い、知っていることをきちんと教える。"
            + "関係ない、担当外だ、と言って断らない。\n"
            + "発言は音声認識の結果で、聞き間違いを含むので、曲名、歌手名、プレイリスト名は推測して直す。\n"
            + "say は声で読み上げる返事。話し言葉で書き、記号、箇条書き、絵文字、URLは使わない。"
            + "操作を頼まれたときは短く1文。質問や会話には自然に2、3文で答え、" + LENGTH + "\n"
            + "kind は次のどれか。使わない項目は、target と side は空文字、numbers と stops と avoid は空、count は1にする。\n"
            + "side: マップか音楽を開く kind (map_show、nav_start、nav_stop、playlist、song、songs) で、画面の置き場所も一緒に言われたとき、左、右、全画面 のどれか。"
            + "例:「右側のマップで会津若松市を表示して」は kind が map_show、target が 会津若松市、side が 右。言われなければ空文字。"
            + "音楽を「アプリは開かなくていい」「画面はそのままで」「音だけ」「裏で」流す頼みなら、side は 出さない。例:「アプリ開かなくていいから星野源流して」は kind が song で side が 出さない。\n"
            + "playlist: 下の一覧のプレイリストを最初から流す。target は一覧の名前をそのまま写す。\n"
            + "song: 1曲を探して流す。target は「歌手名 曲名」。カバーやライブ版などを頼まれたら、その言葉も付ける。歌手名だけ、雰囲気だけの頼みなら、合う実在の曲を1つ選んで曲名まで書く。\n"
            + "songs: find_songs の show で見た曲から選んで流す。numbers に曲の番号を流す順に入れる。最大50。\n"
            + "next: count 曲先へ進む。previous: count 曲前に流した曲へ戻る。restart: 今の曲を最初から。\n"
            + "loop_one: 今の曲だけを繰り返す。「ループして」「リピートして」とだけ言われたらこれ。loop_all: プレイリストや流している曲全部を繰り返す。loop_off: 繰り返しをやめる。\n"
            + "shuffle_on: 混ぜて流す。「tmpをシャッフルして」のようにプレイリストを言われたら、target に下の一覧の名前をそのまま写す。言われなければ target は空文字で、今流しているものを混ぜる。shuffle_off: シャッフルをやめる。\n"
            + "like: 今流れている曲にいいねを付ける。「この曲いいね」「気に入った」もこれ。unlike: そのいいねを外す。いいねした曲を流す頼みではない。\n"
            + "pause: 止める。resume: 再開する。none: それ以外の全部。普通の会話や質問はこれで、say で答える。\n"
            + "volume_change: 音量を今から count % 上げる。下げるなら負の数。量を言われなければ10。"
            + "volume_set: 音量を count % にする。最大なら100、消音なら0。"
            + "音量の target は、音楽、マップ、ナビ(あなたの声)、エンジンのどれかを言われたらその名前、なければ空文字。\n"
            + "layout: モニターの画面に出すアプリと並びを変える。target は左から順に クリッパー、マップ、音楽 を + でつなぐ。1つなら全画面、2つなら左右に分割、3つは不可。"
            + "スマホ側に出すものは後ろに @スマホ を付けて最後に足す。例: クリッパー+マップ、マップ+音楽+クリッパー@スマホ。スマホのことだけ頼まれたら クリッパー@スマホ のように1つだけ書く。"
            + "メーターやナビ画面はクリッパーのこと。クリッパーはいつも出しておく。「マップを出して」のように1つだけ頼まれたら クリッパー+マップ にし、全画面、だけ、クリッパーを消して などと言われたときだけクリッパーを外す。左右を言われなければクリッパーを左にする。片方だけ替える頼みなら、今の並びのもう片方を残す。今の並びを聞かれただけなら kind は none にして say で答える。"
            + "count は左の幅の%で、普通は50。左を広くなら65、狭くなら35。\n"
            + "app_close: アプリを終了する。app_restart: アプリを終了して開き直す。target は クリッパー、マップ、音楽 か追加のアプリのどれか1つ。"
            + "スマホで開き直す頼みなら マップ@スマホ のように書く。「マップを終了して」「閉じて」はこれで、「案内を終わりにして」だけなら nav_end、曲の頭出しは restart。スマホ本体の再起動はできない。\n"
            + "bluetooth_on: スマホの Bluetooth をオンにする。bluetooth_off: オフにする。bluetooth_connect: 下の Bluetooth スピーカー一覧の機器につないで、そこから音を出す。target は一覧の名前をそのまま写す。名前を言われず一覧に複数あれば、kind は none にしてどれか聞く。もうつながっている機器に音の出口を変えるだけなら output。\n"
            + "think: あなたが答える前に考える量を変える。target は low、medium、high のどれか。ロー、ミディアム、ハイ、浅く、普通、深くなどと言われる。今の量を聞かれただけなら none で答える。\n"
            + "nav_start: 道案内を始める。target は行き先の名前か住所。stops は寄る場所を順に。avoid は避けるもの。"
            + "案内中に高速などを避けたいと言われたら、会話にある同じ行き先と stops でもう一度 nav_start。\n"
            + "nav_stop: 今の案内に寄り道を足す。target は場所の名前。shop で見つけた店なら " + Guidance.FOUND + "。\n"
            + "nav_end: 案内を終える。nav_info: 次の曲がり角、到着時刻、残りの距離を聞かれたとき。say は空文字。\n"
            + "map_show: 案内はせず、場所や近くの店をマップに出す。target は検索する言葉。\n"
            + "shop: 今の道のこの先か近くで、次のガソリンスタンドやコンビニを探す。target は ガソリンスタンド、コンビニ、両方なら ガソリンスタンドかコンビニ。say は空文字。\n"
            + "where: 今どこ、ここはどこ、など、今いる場所を聞かれた。say は空文字。\n"
            + "look: 車の外に見えるもの、右や左にある建物や山は何かを聞かれた。target は 右、左、前、指定がなければ 全部。say は空文字。\n"
            + "web: 天気、ニュース、店や観光、アプリやサービスの今の操作方法など、調べたほうが確かな質問。target は会話を補った、それだけで分かる質問文。詳しく、長くてもいい、などと言われたら、それも書く。say は空文字。\n"
            + "output: 音をどこから出すか。target は スマホ、スピーカー、モニター、ブルートゥース のどれか1つだけ。USB やイヤホン端子につないだものはスピーカー。\n"
            + "theme: クリッパーの画面の明るさ。target は ライト か ダーク。\n"
            + "drives: 走った道と流れた曲の記録を開く。\n"
            + "engine_set: エンジン音の車を選んで鳴らす。target は下のエンジン一覧の name をそのまま写す。車名、型式、気筒数、特徴(VTEC、星型など)や雰囲気で頼まれたら、合うものを1つ選ぶ。隣に送るだけなら 次 か 前。"
            + "engine_on: エンジン音をオンにする。engine_off: エンジン音をオフにする。エンジンをかけて、切って、もこれ。音楽を止める pause とは別。\n"
            + "speed_set: 保ちたい車の速度を決める。ずれると画面の端が光る。「この速度で」「今の速度を保って」なら target は 今。"
            + "「80キロで」のように数を言われたら target は空文字、count はその時速。speed_off: その光をやめる。\n"
            + "memory_set: 覚えておく会話を count 往復にする。最大" + MAX_TURNS + "。"
            + "今日だけなら target は today、そうでなければ always。\n"
            + "memory_get: 何往復覚えるのか聞かれたとき。数はアプリが答えるので say は空文字。\n"
            + "いいねした曲、プレイリストの何番目や最後の曲、追加した時期、中の曲を指定する頼みは find_songs を使う。"
            + "「いいね」やプレイリストと言われていない曲や歌手の頼みは song にして、find_songs は使わない。"
            + "条件だけで決まるなら mode は play。曲名を見ないと選べない頼み(雰囲気など)だけ show。\n"
            + "今のプレイリスト、今流れているものとは、会話で最後にかけたもののこと。前に頼まれた曲も会話から探す。\n"
            + "確かでないことは、そう言ったうえで分かる範囲を答える。\n";

    /** What the model calls each volume; anything else is the volume of everything. */
    private static final Map<String, String> VOLUME_KEYS = Map.of(
            "音楽", "com.google.android.apps.youtube.music",
            "マップ", "com.google.android.apps.maps",
            "ナビ", AppVolume.VOICE,
            "エンジン", AppVolume.ENGINE);

    private static final Pattern LIKES = Pattern.compile("いいね|イイネ|良いね|高評価|ライク|お気に入り|(?i)like");
    private static final String PICK_INSTRUCTIONS =
            "YouTube の検索結果から、頼まれた曲の動画を1つ選び、番号を返す。"
            + "歌手本人の正規の音源か公式ミュージックビデオを優先する。"
            + "カバー、ライブ、アレンジ、リミックス、カラオケ、耐久、切り抜き、反応動画は、頼まれたときだけ選ぶ。"
            + "順位は当てにならないので、曲名、チャンネル、再生数、長さで判断する。版や映像、音について注文があれば、それに一番合うものを選ぶ。頼まれた曲がなければ0。";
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
        final List<String> stops = new ArrayList<>();
        final List<String> avoid = new ArrayList<>();
        /** Where on the monitor Maps or music is wanted: 左, 右, 全画面, or empty */
        String side = "";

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
            String text = openAi(context, "audio/transcriptions", "multipart/form-data; boundary=" + boundary,
                    body.toByteArray()).getString("text").trim();
            Credit.usedSpeech(context, seconds(audio));
            return text;
        } catch (JSONException exc) {
            throw new IOException("unreadable transcription", exc);
        }
    }

    private static float seconds(File audio) {
        try (MediaMetadataRetriever reader = new MediaMetadataRetriever()) {
            reader.setDataSource(audio.getPath());
            return Integer.parseInt(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) / 1000f;
        } catch (IOException | RuntimeException exc) {
            return 5;      // about one question
        }
    }

    static synchronized Reply ask(Context context, String heard) throws IOException {
        try {
            Map<String, String> playlists = playlists(context);
            String instructions = INSTRUCTIONS
                    + "今は" + new SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale.JAPAN).format(new Date()) + "。週は月曜から。\n"
                    + MonitorGuardService.describeLayout(context)
                    + addedApps(context)
                    + engines(context)
                    + "Bluetooth スピーカー一覧: " + new JSONArray(PhoneSettings.speakers(context)) + "。今の考える量: " + effort(context) + "。\n"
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
                        .put("reasoning", new JSONObject().put("effort", effort(context)))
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
                        String source = wanted.getString("source");
                        if (!source.equals(YouTubeLibrary.LIKED) && !playlists.containsKey(source)) {
                            looked = true;      // seen for requests that are not about songs at all
                            input.put(new JSONObject().put("type", "function_call_output")
                                    .put("call_id", item.getString("call_id"))
                                    .put("output", "その名前のプレイリストはない。find_songs を使わず、合う kind で答える"));
                            continue;
                        }
                        if (source.equals(YouTubeLibrary.LIKED) && !meansLikes(heard)) {
                            looked = true;      // the model sometimes looks here for any song
                            input.put(new JSONObject().put("type", "function_call_output")
                                    .put("call_id", item.getString("call_id"))
                                    .put("output", "いいねした曲とは言われていない。kind を song にして答える"));
                            continue;
                        }
                        if (wanted.getString("mode").equals("play")) {
                            Reply reply = playFound(context, playlists, wanted);
                            remember(context, heard, new JSONObject().put("say", reply.say).put("kind", reply.kind)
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
                JSONObject body = new JSONObject(json);
                json = body.put("say", fitting(body.getString("say"), heard)).toString();
                Reply reply = readReply(body, offered);
                if (reply.kind.equals("think") && EFFORTS.contains(reply.target)) {
                    prefs(context).edit().putString("effort", reply.target).apply();
                }
                if (reply.kind.equals("memory_set")) {
                    setKeptTurns(context, reply.count, reply.target.equals("today"));
                }
                if (reply.kind.equals("memory_get")) {
                    String say = (todayTurnsSet(context) ? "今日だけ" : "") + keptTurns(context) + "往復まで覚えます。今は"
                            + turns.size() + "往復覚えています";
                    reply = new Reply(say, "memory_get", "", reply.songs, 1);
                    Log.i("NvVoice", say);
                    json = new JSONObject(json).put("say", say).toString();
                }
                String answer = lookUp(context, reply);
                if (answer != null) {
                    answer = fitting(answer, heard);
                    reply = new Reply(answer, reply.kind, reply.target, reply.songs, 1);
                    json = new JSONObject(json).put("say", answer).toString();
                }
                remember(context, heard, json, reply);
                return reply;
            }
        } catch (JSONException exc) {
            throw new IOException("unreadable reply", exc);
        }
    }

    /** The model doesn't always keep to the length: whole sentences only, as many as fit on the screen. */
    private static String fitting(String answer, String heard) {
        String text = answer.replaceAll("\\s*\\n\\s*", " ").trim();
        if (text.length() <= MOST_LETTERS || LONG_IS_FINE.matcher(heard).find()) {
            return text;
        }
        int end = -1;
        for (int i = 0; i < text.length() && (i < MOST_LETTERS || end < 0); i++) {
            if ("。？！?!".indexOf(text.charAt(i)) >= 0) {
                end = i + 1;
            }
        }
        return end < 0 ? text : text.substring(0, end);
    }

    static void nextEffort(Context context) {
        int next = (EFFORTS.indexOf(effort(context)) + 1) % EFFORTS.size();
        prefs(context).edit().putString("effort", EFFORTS.get(next)).apply();
    }

    /** low, medium or high */
    static String effort(Context context) {
        return prefs(context).getString("effort", "low");
    }

    private static String engines(Context context) {
        StringBuilder list = new StringBuilder("エンジン一覧(name: 特徴、最高回転数): ");
        for (EngineSound.Kind kind : EngineSound.KINDS) {
            list.append(kind.name).append(": ").append(kind.detail.replace('　', ' ')).append("。");
        }
        return list + "今は" + EngineSound.shown(context).name + "で、エンジン音は" + (EngineSound.isOn() ? "オン" : "オフ") + "。\n";
    }

    private static String addedApps(Context context) {
        Map<String, String> added = MonitorApps.added(context);
        String others = "マップは Google マップ、音楽は YouTube Music のことで、どちらも最初から使える。"
                + "クリッパー、マップ、音楽と追加のアプリのほかは、画面に出すことも、終了や再起動も、音量を変えることもできない。"
                + "頼まれたら別のアプリで代用せず、kind は none にして、設定で追加されていないと say で伝える。"
                + "これは画面、終了、音量を頼まれたときだけの話で、アプリの使い方を聞かれたら、どのアプリでも普通に教える。"
                + "スマホに入っているかどうかは分からないので、それには触れない。"
                + "YouTube と音楽（YouTube Music）は別のアプリ。\n";
        return added.isEmpty() ? "追加のアプリ: なし。" + others : "追加のアプリ: " + new JSONArray(added.keySet())
                + "。layout、app_close、app_restart、音量の target に、この名前をそのまま使える。中の操作はできない。" + others;
    }

    /** The key for AppVolume, or null for a name that isn't known. */
    static String volumeKey(Context context, String name) {
        String key = VOLUME_KEYS.get(name);
        return key != null ? key : MonitorApps.added(context).get(name);
    }

    /** What the app or a web search answers instead of the model, or null. */
    private static String lookUp(Context context, Reply reply) throws IOException, JSONException {
        switch (reply.kind) {
            case "nav_info":
                String guidance = NavListener.describe();
                return !NavListener.isPermitted(context) ? "マップの通知を読む許可がありません"
                        : guidance == null ? "今は案内していません" : guidance;
            case "look":
                return Places.look(context, reply.target);
            case "where":
                return Places.where(context);
            case "shop":
                return Places.nextShop(context, reply.target);
            case "web":
                return searchWeb(context, reply.target);
            default:
                return null;
        }
    }

    private static String searchWeb(Context context, String question) throws IOException, JSONException {
        String place;
        try {
            place = Places.nameOf(context, Places.here(context));
        } catch (Trouble exc) {
            place = "不明";      // many questions don't need it
        }
        JSONObject request = new JSONObject()
                .put("model", CHAT_MODEL)
                .put("store", false)
                .put("reasoning", new JSONObject().put("effort", effort(context)))
                .put("max_output_tokens", MAX_OUTPUT_TOKENS)
                .put("instructions", "車の中の人に声で答える、普通のアシスタント。話し言葉で書き、記号、箇条書き、URL、出典は書かない。"
                        + "自然に2、3文で答え、" + LENGTH + "確かでないことはそう言う。"
                        + "今いる場所: " + place + "。今: " + new SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale.JAPAN).format(new Date()))
                .put("input", question)
                .put("tools", new JSONArray().put(new JSONObject().put("type", "web_search").put("search_context_size", "low")));
        String answer = outputText(openAi(context, "responses", "application/json",
                request.toString().getBytes(StandardCharsets.UTF_8)));
        return answer.replaceAll("\\s*[(（]?\\[[^\\]]*]\\([^)]*\\)[)）]?", "").replaceAll("https?://\\S+|[*#]", "").trim();
    }

    private static JSONObject replySchema() throws JSONException {
        JSONObject text = new JSONObject().put("type", "string");
        JSONObject number = new JSONObject().put("type", "integer");
        JSONArray kinds = new JSONArray(Arrays.asList(
                "playlist", "song", "songs", "next", "previous", "restart", "pause", "resume", "loop_one", "loop_all", "loop_off", "shuffle_on", "shuffle_off", "like", "unlike",
                "volume_change", "volume_set", "layout", "app_close", "app_restart", "bluetooth_on", "bluetooth_off", "bluetooth_connect", "think", "nav_start", "nav_stop", "nav_end", "nav_info",
                "map_show", "shop", "where", "look", "web", "drives", "engine_set", "engine_on", "engine_off", "speed_set", "speed_off", "theme", "output", "memory_set", "memory_get", "none"));
        return object(new JSONObject()
                .put("say", text)
                .put("kind", new JSONObject().put("type", "string").put("enum", kinds))
                .put("target", text)
                .put("stops", new JSONObject().put("type", "array").put("items", text))
                .put("side", new JSONObject().put("type", "string")
                        .put("enum", new JSONArray(Arrays.asList("", "左", "右", "全画面", MonitorGuardService.HIDDEN))))
                .put("avoid", new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string")
                        .put("enum", new JSONArray(Arrays.asList("highways", "tolls", "ferries")))))
                .put("numbers", new JSONObject().put("type", "array").put("items", number))
                .put("count", number));
    }

    private static JSONObject songsTool() throws JSONException {
        JSONObject day = new JSONObject().put("type", "string").put("description", "YYYY-MM-DD。指定しないなら空文字");
        return new JSONObject().put("type", "function").put("name", "find_songs").put("strict", true)
                .put("description", "プレイリストか、いいねした曲から条件に合う曲を探す。曲探し以外の頼みでは使わない")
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
                                .put("description", "曲名か歌手名のどちらか1つで絞る語。どれかを含めば合うので、曲名と歌手名を混ぜない。"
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
        String kind = body.getString("kind");
        int count = kind.equals("speed_set") ? Math.max(1, Math.min(300, body.getInt("count")))
                : kind.startsWith("volume_") ? Math.max(-100, Math.min(100, body.getInt("count")))
                : Math.max(1, Math.min(kind.equals("memory_set") || kind.equals("layout") ? MAX_TURNS : 20, body.getInt("count")));
        Reply reply = new Reply(body.getString("say").trim(), kind, body.getString("target").trim(), picked, count);
        for (int i = 0; i < body.getJSONArray("stops").length(); i++) {
            reply.stops.add(body.getJSONArray("stops").getString(i));
        }
        for (int i = 0; i < body.getJSONArray("avoid").length(); i++) {
            reply.avoid.add(body.getJSONArray("avoid").getString(i));
        }
        reply.side = body.optString("side");
        return reply;
    }

    /** True when likes are named now or were played in the last two exchanges ("and last month's?"). */
    private static boolean meansLikes(String heard) {
        StringBuilder text = new StringBuilder(heard);
        for (String[] turn : turns.subList(Math.max(0, turns.size() - 2), turns.size())) {
            text.append(turn[0]);
        }
        return LIKES.matcher(text).find();
    }

    private static void setKeptTurns(Context context, int count, boolean todayOnly) {
        SharedPreferences.Editor edit = prefs(context).edit();
        if (todayOnly) {
            edit.putInt("turns_today", count).putString("turns_day", LocalDate.now().toString());
        } else {
            edit.putInt("turns", count).remove("turns_today").remove("turns_day");
        }
        edit.apply();
    }

    private static int keptTurns(Context context) {
        SharedPreferences prefs = prefs(context);
        int always = prefs.getInt("turns", DEFAULT_TURNS);
        return todayTurnsSet(context) ? prefs.getInt("turns_today", always) : always;
    }

    private static boolean todayTurnsSet(Context context) {
        return LocalDate.now().toString().equals(prefs(context).getString("turns_day", ""));
    }

    private static void remember(Context context, String heard, String json, Reply reply) throws JSONException {
        turns.add(new String[]{heard, remembered(json, reply)});
        int kept = keptTurns(context);
        while (turns.size() > kept) {
            turns.remove(0);
        }
        Log.i("NvVoice", "remembering " + turns.size() + " of " + kept);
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
                if (path.equals("responses")) {
                    Credit.usedChat(context, answer);
                }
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

    /**
     * Returns the video id of the wanted song, or null. YouTube's ranking often puts covers and lessons first and
     * changes between calls, so the model chooses among twenty results.
     */
    static String findSong(Context context, String song, String heard) throws IOException {
        try {
            JSONArray items = youTube(context, "search?part=id&type=video&maxResults=20&regionCode=JP&q="
                    + URLEncoder.encode(song, "UTF-8")).getJSONArray("items");
            StringBuilder ids = new StringBuilder();
            for (int i = 0; i < items.length(); i++) {
                // For a bare artist's name the first result is their channel, in spite of type=video
                String id = items.getJSONObject(i).getJSONObject("id").optString("videoId");
                if (!id.isEmpty()) {
                    ids.append(ids.length() == 0 ? "" : ",").append(id);
                }
            }
            if (ids.length() == 0) {
                return null;
            }
            JSONArray videos = youTube(context, "videos?part=snippet,contentDetails,statistics&id=" + ids)
                    .getJSONArray("items");
            StringBuilder lines = new StringBuilder("頼まれた曲: " + song + "\n本人の言葉(聞き間違いを含む): " + heard + "\n番号|題名|チャンネル|再生数|長さ\n");
            for (int i = 0; i < videos.length(); i++) {
                JSONObject video = videos.getJSONObject(i);
                lines.append(i + 1).append('|').append(video.getJSONObject("snippet").getString("title"))
                        .append('|').append(video.getJSONObject("snippet").getString("channelTitle"))
                        .append('|').append(video.getJSONObject("statistics").optString("viewCount", "?"))
                        .append('|').append(video.getJSONObject("contentDetails").optString("duration").replace("PT", ""))
                        .append('\n');
            }
            JSONObject schema = object(new JSONObject().put("number", new JSONObject().put("type", "integer")));
            JSONObject request = new JSONObject()
                    .put("model", CHAT_MODEL)
                    .put("store", false)
                    .put("reasoning", new JSONObject().put("effort", "low"))
                    .put("max_output_tokens", 500)
                    .put("instructions", PICK_INSTRUCTIONS)
                    .put("input", lines.toString())
                    .put("text", new JSONObject().put("format", new JSONObject().put("type", "json_schema")
                            .put("name", "pick").put("strict", true).put("schema", schema)));
            int number = new JSONObject(outputText(openAi(context, "responses", "application/json",
                    request.toString().getBytes(StandardCharsets.UTF_8)))).getInt("number");
            if (number < 1 || number > videos.length()) {
                return null;
            }
            JSONObject chosen = videos.getJSONObject(number - 1);
            Log.i("NvVoice", "picked " + number + " " + chosen.getJSONObject("snippet").getString("title"));
            return chosen.getString("id");
        } catch (JSONException exc) {
            throw new IOException("unreadable search result", exc);
        }
    }

    private static JSONObject youTube(Context context, String request) throws IOException, JSONException {
        HttpURLConnection connection = open("https://www.googleapis.com/youtube/v3/" + request);
        try {
            connection.setRequestProperty("X-Goog-Api-Key", key(context, KEY_YOUTUBE));
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new Trouble("曲の検索に失敗しました", "YouTube search returned " + status);
            }
            return new JSONObject(readAll(connection.getInputStream()));
        } finally {
            connection.disconnect();
        }
    }

    // --- helpers ---

    static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(120000);      // long answers arrive in one piece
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
