package com.nvclipper.android;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.ClearTokenRequest;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Tasks;

import java.io.IOException;
import java.util.Collections;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Copies the names and ids of the user's own YouTube playlists, private ones included. Read-only access. */
final class PlaylistSync {
    private static final String TAG = "NvPlaylists";
    private static final Scope READ_YOUTUBE = new Scope("https://www.googleapis.com/auth/youtube.readonly");
    private static final long REFRESH_AFTER_MS = 60 * 1000;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Called on the main thread. */
    interface Listener {
        void needsConsent(PendingIntent consent);

        void finished(int count);

        void failed(String detail);
    }

    private PlaylistSync() {
    }

    static void start(Context context, Listener listener) {
        Context app = context.getApplicationContext();
        AuthorizationRequest request = AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(READ_YOUTUBE)).build();
        Identity.getAuthorizationClient(app).authorize(request)
                .addOnSuccessListener(result -> {
                    if (result.hasResolution()) {
                        listener.needsConsent(result.getPendingIntent());
                    } else {
                        download(app, result.getAccessToken(), listener);
                    }
                })
                .addOnFailureListener(exc -> {
                    Log.w(TAG, "authorization failed", exc);
                    listener.failed(String.valueOf(exc.getMessage()));
                });
    }

    /** For worker threads. Fails if the user has not signed in. */
    static String tokenBlocking(Context context) throws IOException {
        AuthorizationRequest request = AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(READ_YOUTUBE)).build();
        try {
            AuthorizationResult result = Tasks.await(
                    Identity.getAuthorizationClient(context.getApplicationContext()).authorize(request),
                    10, TimeUnit.SECONDS);
            if (!result.hasResolution() && result.getAccessToken() != null) {
                return result.getAccessToken();
            }
        } catch (ExecutionException | TimeoutException exc) {
            throw new IOException("authorization failed", exc);
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", exc);
        }
        throw new MusicAssistant.Trouble("スマホの画面で、グーグルのログインをしてください", "sign-in needed");
    }

    static void consentReturned(Context context, Intent data, Listener listener) {
        Context app = context.getApplicationContext();
        try {
            AuthorizationResult result = Identity.getAuthorizationClient(app).getAuthorizationResultFromIntent(data);
            download(app, result.getAccessToken(), listener);
        } catch (ApiException exc) {
            Log.w(TAG, "consent failed", exc);
            listener.failed(String.valueOf(exc.getMessage()));
        }
    }

    /** Refreshes an earlier copy without ever showing a screen. Does nothing before the first sign-in. */
    static void refreshQuietly(Context context) {
        long last = MusicAssistant.lastSyncMs(context);
        if (last == 0 || Math.abs(System.currentTimeMillis() - last) < REFRESH_AFTER_MS) {
            return;
        }
        start(context, new Listener() {
            @Override
            public void needsConsent(PendingIntent consent) {
                Log.w(TAG, "sign-in needed again; keeping the old list");
            }

            @Override
            public void finished(int count) {
            }

            @Override
            public void failed(String detail) {
            }
        });
    }

    private static void download(Context app, String token, Listener listener) {
        if (token == null) {
            listener.failed("no access token");
            return;
        }
        WORKER.execute(() -> {
            try {
                int count = MusicAssistant.downloadPlaylists(app, token);
                MAIN.post(() -> listener.finished(count));
                try {
                    YouTubeLibrary.rebuildLikesIfOld(app);
                } catch (IOException exc) {
                    Log.w(TAG, "likes not refreshed", exc);      // the next use tries again
                }
            } catch (Exception exc) {
                Log.w(TAG, "download failed", exc);
                // Google may have handed out a cached token that no longer works.
                Identity.getAuthorizationClient(app)
                        .clearToken(ClearTokenRequest.builder().setToken(token).build());
                MAIN.post(() -> listener.failed(String.valueOf(exc.getMessage())));
            }
        });
    }
}
