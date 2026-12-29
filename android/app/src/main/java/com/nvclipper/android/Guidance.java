package com.nvclipper.android;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Orders for Google Maps. Maps can't add a stop to a running guidance from outside, so the last
 * order is kept and given again with the stop.
 */
final class Guidance {
    /** What the assistant calls the shop that was found last */
    static final String FOUND = "見つけた店";

    private Guidance() {
    }

    static final class Order {
        private final String destination;
        private final List<String> stops;
        private final List<String> avoid;

        Order(String destination, List<String> stops, List<String> avoid) {
            this.destination = destination;
            this.stops = stops;
            this.avoid = avoid;
        }

        /** Call when it is really sent: the end of the guidance before it clears what was kept. */
        Intent send(Context context) {
            prefs(context).edit().putString("destination", destination)
                    .putString("stops", TextUtils.join("\n", stops)).putString("avoid", TextUtils.join("\n", avoid)).apply();
            if (stops.isEmpty()) {
                StringBuilder letters = new StringBuilder();
                for (String thing : avoid) {
                    letters.append(thing.charAt(0));      // highways, tolls, ferries
                }
                return intent("google.navigation:q=" + Uri.encode(destination) + "&mode=d"
                        + (avoid.isEmpty() ? "" : "&avoid=" + letters));
            }
            return intent("https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(destination) + "&waypoints="
                    + Uri.encode(TextUtils.join("|", stops)) + "&travelmode=driving&dir_action=navigate"
                    + (avoid.isEmpty() ? "" : "&avoid=" + TextUtils.join(",", avoid)));
        }
    }

    /** The name of a found shop stands for the newest one only, so its position is used from here on. */
    static Order to(Context context, String destination, List<String> stops, List<String> avoid) {
        List<String> places = new ArrayList<>();
        for (String stop : stops) {
            places.add(resolve(context, stop));
        }
        return new Order(resolve(context, destination), places, avoid);
    }

    /** The running guidance with one more stop first, or null when it was not started from here. */
    static Order withStop(Context context, String stop) {
        String destination = prefs(context).getString("destination", "");
        if (destination.isEmpty()) {
            return null;
        }
        List<String> stops = new ArrayList<>();
        stops.add(resolve(context, stop));
        stops.addAll(Arrays.asList(split(prefs(context).getString("stops", ""))));
        return new Order(destination, stops, Arrays.asList(split(prefs(context).getString("avoid", ""))));
    }

    static void forget(Context context) {
        prefs(context).edit().clear().apply();
    }

    static Intent show(String wanted) {
        return intent("geo:0,0?q=" + Uri.encode(wanted));
    }

    private static String resolve(Context context, String place) {
        String found = place.equals(FOUND) ? Places.lastFound(context) : null;
        return found == null ? place : found;
    }

    private static String[] split(String lines) {
        return lines.isEmpty() ? new String[0] : lines.split("\n");
    }

    private static Intent intent(String link) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(link)).setPackage(NavListener.MAPS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("guidance", Context.MODE_PRIVATE);
    }
}
