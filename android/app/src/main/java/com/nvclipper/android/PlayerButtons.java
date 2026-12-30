package com.nvclipper.android;

import android.content.Context;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.util.Log;

import java.util.function.Function;

/**
 * The repeat and like buttons of YouTube Music. There are no commands for a certain state, only the buttons,
 * and the name of each tells its present state. A button is pressed until the state is right.
 * Waits for the player, so not for the main thread.
 */
final class PlayerButtons {
    static final String LOOP_OFF = "loop_off";
    static final String LOOP_ALL = "loop_all";
    static final String LOOP_ONE = "loop_one";
    static final String LIKE = "like";
    static final String UNLIKE = "unlike";
    private static final String TAG = "PlayerButtons";
    private static final int MOST_PRESSES = 4;
    private static final int SETTLE_MS = 700;

    private PlayerButtons() {
    }

    static boolean knows(String kind) {
        return kind.startsWith("loop_") || kind.equals(LIKE) || kind.equals(UNLIKE);
    }

    /** Returns null when done, or what to say. */
    static String set(Context context, String wanted) {
        if (!NavListener.isPermitted(context)) {
            return "通知を読む許可がありません";
        }
        Function<String, String> stateOf = wanted.startsWith("loop_") ? PlayerButtons::loopState : PlayerButtons::likeState;
        String start = null;
        for (int i = 0; i <= MOST_PRESSES; i++) {
            MediaController player = player(context);
            PlaybackState.CustomAction button = button(player, stateOf);
            if (button == null) {
                return "音楽が流れていないので、できませんでした";
            }
            String state = stateOf.apply(String.valueOf(button.getName()));
            Log.i(TAG, button.getName() + " = " + state + ", wanted " + wanted);
            if (state.equals(wanted)) {
                return null;
            }
            if (state.equals(start)) {      // once around without finding it
                break;
            }
            start = start == null ? state : start;
            player.getTransportControls().sendCustomAction(button, button.getExtras());
            SystemClock.sleep(SETTLE_MS);
        }
        return wanted.equals(LOOP_ALL) ? "今の流し方だと、全部の繰り返しは選べません。1曲の繰り返しならできます" : "うまくできませんでした";
    }

    private static MediaController player(Context context) {
        try {
            for (MediaController player : context.getSystemService(MediaSessionManager.class)
                    .getActiveSessions(NavListener.component(context))) {
                if (player.getPackageName().equals("com.google.android.apps.youtube.music")
                        && button(player, PlayerButtons::loopState) != null) {
                    return player;
                }
            }
        } catch (SecurityException exc) {
            Log.w(TAG, "not permitted", exc);
        }
        return null;
    }

    private static PlaybackState.CustomAction button(MediaController player, Function<String, String> stateOf) {
        PlaybackState state = player == null ? null : player.getPlaybackState();
        if (state != null) {
            for (PlaybackState.CustomAction action : state.getCustomActions()) {
                if (stateOf.apply(String.valueOf(action.getName())) != null) {
                    return action;
                }
            }
        }
        return null;
    }

    private static String loopState(String name) {
        String text = name.toLowerCase();
        return !text.contains("リピート") && !text.contains("repeat") ? null
                : text.contains("オフ") || text.contains("off") ? LOOP_OFF
                : text.contains("1") || text.contains("１") || text.contains("one") ? LOOP_ONE : LOOP_ALL;
    }

    /** Before: "高く評価". Afterwards the name says that it is liked, or offers to take it back. */
    private static String likeState(String name) {
        String text = name.toLowerCase();
        return text.contains("低") || text.contains("dislike") || !text.contains("評価") && !text.contains("like") ? null
                : text.equals("高く評価") || text.equals("like") ? UNLIKE : LIKE;
    }
}
