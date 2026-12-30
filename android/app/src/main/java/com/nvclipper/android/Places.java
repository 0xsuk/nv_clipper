package com.nvclipper.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Where the car is, and the next shop on the road it is on (from OpenStreetMap). Call off the main thread. */
final class Places {
    private static final String[] SERVERS = {
            "https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter"};
    private static final int REACH_M = 12000;
    private static final long FRESH_MS = 20000;
    private static final String FOUND_NAME = "found_name";
    private static final String FOUND_AT = "found_at";

    /** The latest moving direction; a standing car has none of its own. */
    private static volatile Location moving;
    private static volatile Location latest;

    private Places() {
    }

    static boolean isPermitted(Context context) {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static void saw(Location location) {
        latest = location;
        if (location.hasBearing() && location.getSpeed() > 2) {
            moving = location;
        }
    }

    /** Answers "where am I": also with an older place, saying how old it is, because indoors there may be no new one. */
    static String where(Context context) throws MusicAssistant.Trouble {
        Location at = find(context, 12 * 60);
        String name = nameOf(context, at);
        if (name.matches("[-\\d., ]+")) {
            throw new MusicAssistant.Trouble("位置は取れましたが、住所を調べられませんでした", "no address");
        }
        long minutes = age(at) / 60000;
        return minutes < 10 ? "今は" + name + "のあたりです"
                : (minutes < 60 ? minutes + "分" : minutes / 60 + "時間") + "前は" + name + "のあたりでした。今の位置はまだ取れていません";
    }

    static Location here(Context context) throws MusicAssistant.Trouble {
        return find(context, 10);
    }

    @SuppressLint("MissingPermission")
    private static Location find(Context context, int oldestMinutes) throws MusicAssistant.Trouble {
        if (!isPermitted(context)) {
            throw new MusicAssistant.Trouble("位置情報が許可されていません", "no location permission");
        }
        Location known = latest;
        if (known != null && age(known) < FRESH_MS) {
            return known;
        }
        LocationManager manager = context.getSystemService(LocationManager.class);
        String provider = manager.getAllProviders().contains(LocationManager.FUSED_PROVIDER)
                ? LocationManager.FUSED_PROVIDER : LocationManager.GPS_PROVIDER;
        CountDownLatch done = new CountDownLatch(1);
        CancellationSignal stop = new CancellationSignal();
        manager.getCurrentLocation(provider, stop, Runnable::run, location -> {
            if (location != null) {
                saw(location);
            }
            done.countDown();
        });
        try {
            if (!done.await(6, TimeUnit.SECONDS)) {
                stop.cancel();
            }
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
        }
        known = latest;
        for (String name : manager.getProviders(true)) {
            Location last = manager.getLastKnownLocation(name);
            if (last != null && (known == null || age(last) < age(known))) {
                known = last;
            }
        }
        if (known == null || age(known) > oldestMinutes * 60000L) {
            throw new MusicAssistant.Trouble("今いる場所が分かりません", "no location");
        }
        return known;
    }

    private static long age(Location location) {
        return (SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1000000;
    }

    /** The name of the area, or the coordinates when the phone can't name it. */
    static String nameOf(Context context, Location location) {
        try {
            List<Address> found = new Geocoder(context, Locale.JAPAN)
                    .getFromLocation(location.getLatitude(), location.getLongitude(), 1);
            if (found != null && !found.isEmpty() && found.get(0).getAddressLine(0) != null) {
                return found.get(0).getAddressLine(0).replaceFirst("^日本、\\s*(〒[\\d-]+\\s*)?", "");
            }
        } catch (IOException exc) {
            Log.w("Places", "no address", exc);
        }
        return String.format(Locale.US, "%.3f, %.3f", location.getLatitude(), location.getLongitude());
    }

    /** Looks along the road first and around the car when that finds nothing. Returns a sentence to read out. */
    static String nextShop(Context context, String wanted) throws IOException {
        Location here = here(context);
        Location direction = moving != null && age(moving) < 5 * 60 * 1000 ? moving : null;
        boolean fuel = wanted.contains("ガソリン") || wanted.contains("給油");
        boolean store = wanted.contains("コンビニ") || !fuel;
        String at = String.format(Locale.US, "%.4f,%.4f", here.getLatitude(), here.getLongitude());
        try {
            String road = road(at);
            Shop shop = road == null ? null : nearest(here, direction, query(shops("way(around:" + REACH_M + "," + at
                    + ")[highway]" + road + "->.r;", "(around.r:60)", at, fuel, store)));
            boolean onRoad = shop != null;
            if (shop == null) {
                shop = nearest(here, direction, query(shops("", "", at, fuel, store)));
            }
            if (shop == null) {
                return (direction == null ? "近く" : "この先") + "12キロ以内には見つかりませんでした";
            }
            prefs(context).edit().putString(FOUND_NAME, shop.name)
                    .putString(FOUND_AT, String.format(Locale.US, "%.6f,%.6f", shop.latitude, shop.longitude)).apply();
            String distance = shop.meters < 950 ? Math.round(shop.meters / 50f) * 50 + "メートル"
                    : String.format(Locale.US, "%.1fキロ", shop.meters / 1000f).replace(".0", "");
            return (onRoad && direction != null ? "この道の" : "") + "約" + distance
                    + (direction == null ? "のところ" : "先") + "に、" + shop.name + "があります";
        } catch (JSONException exc) {
            throw new IOException("unreadable map answer", exc);
        }
    }

    /** What stands to the right, to the left or ahead of the car; side is 右, 左, 前 or anything else for all around. */
    static String look(Context context, String side) throws IOException {
        Location here = here(context);
        // The heading of the last drive still holds while the car stands where it stopped
        boolean driven = moving != null && (age(moving) < 60 * 1000 || moving.distanceTo(here) < 60);
        Float heading = driven ? (Float) moving.getBearing() : compass(context, here);
        String wanted = side.contains("右") ? "右" : side.contains("左") ? "左" : side.contains("前") || side.contains("正面") ? "前" : "";
        String at = String.format(Locale.US, "%.4f,%.4f", here.getLatitude(), here.getLongitude());
        String near = "[name](around:300," + at + ");";
        String far = "[name](around:3000," + at + ");";
        StringBuilder question = new StringBuilder("(");
        for (String key : new String[]{"shop", "amenity", "tourism", "leisure", "historic", "office", "building", "railway~\"station|halt\""}) {
            question.append("nwr[").append(key).append("]").append(near);
        }
        question.append("nwr[historic=castle]").append(far).append("nwr[tourism=attraction]").append(far)
                .append("node[natural~\"peak|volcano\"][name](around:15000,").append(at).append("););out center tags 400;");
        try {
            JSONArray found = query(question.toString());
            Map<String, Float> sights = new HashMap<>();      // name and how near it counts
            Map<String, String> told = new HashMap<>();
            float[] way = new float[2];
            for (int i = 0; i < found.length(); i++) {
                JSONObject item = found.getJSONObject(i);
                JSONObject point = item.has("center") ? item.getJSONObject("center") : item;
                JSONObject tags = item.getJSONObject("tags");
                if (tags.optString("amenity").matches("parking.*|bench|vending_machine|toilets|recycling|post_box|shelter")
                        || tags.optString("tourism").equals("information")) {
                    continue;
                }
                Location.distanceBetween(here.getLatitude(), here.getLongitude(), point.getDouble("lat"), point.getDouble("lon"), way);
                String where = "";
                if (heading != null) {
                    float turn = ((way[1] - heading) % 360 + 540) % 360 - 180;
                    where = Math.abs(turn) <= 25 ? "前" : Math.abs(turn) > 150 ? "後ろ" : turn > 0 ? "右" : "左";
                    if (where.equals("後ろ") || !wanted.isEmpty() && !where.equals(wanted)) {
                        continue;
                    }
                }
                boolean peak = tags.has("natural");
                boolean landmark = tags.optString("historic").equals("castle") || tags.optString("tourism").equals("attraction");
                float rank = way[0] / (peak ? 60 : landmark ? 10 : 1);
                String name = tags.getString("name");
                if (rank < sights.getOrDefault(name, Float.MAX_VALUE)) {
                    sights.put(name, rank);
                    told.put(name, (wanted.isEmpty() && !where.isEmpty() ? where + "に" : "") + name + "、" + rough(way[0]));
                }
            }
            String start = heading == null ? "車の向きが分からないので右か左かは言えませんが、近くには、"
                    : (driven ? "" : "スマホの向きで見ると、") + (wanted.isEmpty() ? "" : wanted + "側には、");
            if (sights.isEmpty()) {
                return (heading == null ? "近く" : wanted.isEmpty() ? "まわり" : wanted + "側") + "には、地図に名前の載っているものがありません";
            }
            List<String> names = new ArrayList<>(sights.keySet());
            names.sort((a, b) -> Float.compare(sights.get(a), sights.get(b)));
            StringBuilder answer = new StringBuilder(start);
            for (int i = 0; i < Math.min(3, names.size()); i++) {
                answer.append(i == 0 ? "" : "。").append(told.get(names.get(i)));
            }
            return answer.append("。地図で調べたので、見えないものもあるかもしれません").toString();
        } catch (JSONException exc) {
            throw new IOException("unreadable map answer", exc);
        }
    }

    /**
     * Where the phone points, for a car that stands still: the way its back looks when it is upright, as in a
     * holder, or its top edge when it lies flat. Null without a compass.
     */
    private static Float compass(Context context, Location here) {
        SensorManager sensors = context.getSystemService(SensorManager.class);
        Sensor sensor = sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        if (sensor == null) {
            return null;
        }
        float[] turned = new float[9];
        CountDownLatch done = new CountDownLatch(5);      // the first ones may be old
        SensorEventListener listener = new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
                synchronized (turned) {
                    SensorManager.getRotationMatrixFromVector(turned, event.values);
                }
                done.countDown();
            }

            @Override
            public void onAccuracyChanged(Sensor which, int accuracy) {
            }
        };
        sensors.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI, new Handler(Looper.getMainLooper()));
        try {
            if (!done.await(2, TimeUnit.SECONDS)) {
                return null;
            }
        } catch (InterruptedException exc) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            sensors.unregisterListener(listener);
        }
        synchronized (turned) {
            boolean upright = Math.hypot(turned[2], turned[5]) > Math.hypot(turned[1], turned[4]);
            double east = upright ? -turned[2] : turned[1];
            double north = upright ? -turned[5] : turned[4];
            float declination = new GeomagneticField((float) here.getLatitude(), (float) here.getLongitude(),
                    (float) here.getAltitude(), System.currentTimeMillis()).getDeclination();
            return (float) Math.toDegrees(Math.atan2(east, north)) + declination;
        }
    }

    private static String rough(float meters) {
        return "約" + (meters < 950 ? Math.max(1, Math.round(meters / 10f)) * 10 + "メートル"
                : String.format(Locale.US, "%.1fキロ", meters / 1000f).replace(".0", ""));
    }

    /** "lat,lon" of the shop found last, or null. */
    static String lastFound(Context context) {
        return prefs(context).getString(FOUND_AT, null);
    }

    private static final class Shop {
        String name;
        double latitude;
        double longitude;
        float meters;
    }

    private static String shops(String before, String along, String at, boolean fuel, boolean store) {
        String around = "(around:" + REACH_M + "," + at + ")";
        return before + "(" + (fuel ? "nwr" + along + "[amenity=fuel]" + around + ";" : "")
                + (store ? "nwr" + along + "[shop=convenience]" + around + ";" : "") + ");out center tags;";
    }

    /** A filter for the road under the car, by number or else by name. */
    private static String road(String at) throws IOException, JSONException {
        JSONArray ways = query("way(around:35," + at + ")[highway~\"^(motorway|trunk|primary|secondary|tertiary)$\"];out tags;");
        for (String key : new String[]{"ref", "name"}) {
            for (int i = 0; i < ways.length(); i++) {
                String value = ways.getJSONObject(i).getJSONObject("tags").optString(key).split(";")[0];
                if (value.matches("[\\p{L}\\p{N} -]+")) {
                    return "[" + key + "~\"(^|;)" + value + "(;|$)\"]";
                }
            }
        }
        return null;
    }

    private static Shop nearest(Location here, Location direction, JSONArray found) throws JSONException {
        Shop best = null;
        float[] way = new float[2];
        for (int i = 0; i < found.length(); i++) {
            JSONObject item = found.getJSONObject(i);
            JSONObject point = item.has("center") ? item.getJSONObject("center") : item;
            JSONObject tags = item.getJSONObject("tags");
            Location.distanceBetween(here.getLatitude(), here.getLongitude(),
                    point.getDouble("lat"), point.getDouble("lon"), way);
            float turn = direction == null ? 0 : ((way[1] - direction.getBearing()) % 360 + 540) % 360 - 180;
            if (Math.abs(turn) > 75 || direction != null && way[0] < 150 || best != null && way[0] >= best.meters) {
                continue;      // behind, too late to stop, or farther than another one
            }
            best = new Shop();
            String brand = tags.optString("name", tags.optString("brand",
                    tags.optString("amenity").equals("fuel") ? "ガソリンスタンド" : "コンビニ"));
            String branch = tags.optString("branch");
            best.name = branch.isEmpty() || brand.contains(branch) ? brand : brand + " " + branch;
            best.latitude = point.getDouble("lat");
            best.longitude = point.getDouble("lon");
            best.meters = way[0];
        }
        return best;
    }

    private static JSONArray query(String question) throws IOException, JSONException {
        IOException last = null;
        for (String server : SERVERS) {
            HttpURLConnection connection = (HttpURLConnection) new URL(server).openConnection();
            try {
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(12000);
                connection.setDoOutput(true);
                connection.setRequestProperty("User-Agent", "nv-clipper/1.0");
                connection.getOutputStream().write(("data=" + Uri.encode("[out:json][timeout:10];" + question))
                        .getBytes(StandardCharsets.UTF_8));
                if (connection.getResponseCode() != 200) {
                    throw new IOException(server + " returned " + connection.getResponseCode());
                }
                try (InputStream in = connection.getInputStream()) {
                    java.util.Scanner all = new java.util.Scanner(in, "UTF-8").useDelimiter("\\A");
                    return new JSONObject(all.hasNext() ? all.next() : "{}").getJSONArray("elements");
                }
            } catch (IOException exc) {
                Log.w("Places", "map data", exc);
                last = exc;
            } finally {
                connection.disconnect();
            }
        }
        throw last;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("places", Context.MODE_PRIVATE);
    }
}
