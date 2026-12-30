package com.nvclipper.android;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * About how much OpenAI credit is left. OpenAI has no way for an app to ask, so the user enters the balance once
 * and what this app uses is taken off. Prices of 2026-12-31, in billionths of a dollar.
 */
final class Credit {
    static final String PAGE = "https://platform.openai.com/settings/organization/billing/overview";
    private static final long INPUT = 100;
    private static final long CACHED = 10;
    private static final long CACHE_WRITE = 125;
    private static final long OUTPUT = 500;
    private static final long SEARCH = 10_000_000;
    private static final long SPEECH_SECOND = 75_000;

    private Credit() {
    }

    static void usedChat(Context context, JSONObject answer) {
        JSONObject usage = answer.optJSONObject("usage");
        if (usage == null) {
            return;
        }
        JSONObject details = usage.optJSONObject("input_tokens_details");
        long cached = details == null ? 0 : details.optLong("cached_tokens");
        long written = details == null ? 0 : details.optLong("cache_write_tokens");
        long searches = 0;
        JSONArray output = answer.optJSONArray("output");
        for (int i = 0; output != null && i < output.length(); i++) {
            JSONObject item = output.optJSONObject(i);
            searches += item != null && "web_search_call".equals(item.optString("type")) ? 1 : 0;
        }
        add(context, Math.max(0, usage.optLong("input_tokens") - cached - written) * INPUT + cached * CACHED
                + written * CACHE_WRITE + usage.optLong("output_tokens") * OUTPUT + searches * SEARCH);
    }

    static void usedSpeech(Context context, float seconds) {
        add(context, (long) (seconds * SPEECH_SECOND));
    }

    private static synchronized void add(Context context, long cost) {
        prefs(context).edit().putLong("used", prefs(context).getLong("used", 0) + cost).apply();
    }

    static synchronized void set(Context context, double dollars) {
        prefs(context).edit().putLong("balance", Math.round(dollars * 1e9)).putLong("used", 0).apply();
    }

    static boolean isSet(Context context) {
        return prefs(context).contains("balance");
    }

    static String left(Context context) {
        return dollars(Math.max(0, prefs(context).getLong("balance", 0) - prefs(context).getLong("used", 0)));
    }

    static String used(Context context) {
        return dollars(prefs(context).getLong("used", 0));
    }

    private static String dollars(long billionths) {
        return String.format(Locale.US, billionths < 100_000_000 ? "$%.4f" : "$%.2f", billionths / 1e9);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("credit", Context.MODE_PRIVATE);
    }
}
