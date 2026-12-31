package com.nvclipper.android;

import android.content.Context;
import android.graphics.Path;
import android.util.JsonReader;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Roads, water and names around a drive, from OpenStreetMap. Only the corners of the area are sent, rounded to about
 * a kilometre, once for each drive; the answer is kept beside it. Call load off the main thread.
 */
final class DriveMap {
    private static final String TAG = "DriveMap";
    private static final int SMALL_ROAD = 0;
    static final int ROAD_KINDS = 5;
    static final int RAIL = 5;
    static final int RIVER = 6;
    static final int WATER = 7;
    private static final int KINDS = 8;
    /** Larger answers would take too long on the road and to draw */
    private static final int MOST_BYTES = 40_000_000;

    static final class Name {
        double latitude;
        double longitude;
        String text;
        boolean peak;
        int rank;
    }

    /** Lines by kind, each as latitude, longitude, latitude, ... */
    final List<List<double[]>> lines = new ArrayList<>();
    final List<Name> names = new ArrayList<>();

    private DriveMap() {
        for (int i = 0; i < KINDS; i++) {
            lines.add(new ArrayList<>());
        }
    }

    private static File file(Context context, DriveLog.Drive drive) {
        File folder = new File(context.getFilesDir(), "drive_maps");
        folder.mkdirs();
        return new File(folder, drive.file.getName() + ".json.gz");
    }

    static void delete(Context context, DriveLog.Drive drive) {
        file(context, drive).delete();
    }

    /** Null when there is none and it can't be fetched. */
    static DriveMap load(Context context, DriveLog.Drive drive) {
        double[] area = area(drive);
        File kept = file(context, drive);
        // A drive that went on after a stop may have left the area
        String key = String.format(Locale.US, "%.2f,%.2f,%.2f,%.2f", area[0], area[1], area[2], area[3]);
        try {
            if (!kept.exists() || !key.equals(context.getSharedPreferences("drive_maps", Context.MODE_PRIVATE)
                    .getString(kept.getName(), ""))) {
                fetch(query(key, Math.max(area[2] - area[0], area[3] - area[1])), kept);
                context.getSharedPreferences("drive_maps", Context.MODE_PRIVATE).edit().putString(kept.getName(), key).apply();
            }
            return read(kept);
        } catch (IOException | IllegalStateException | NumberFormatException exc) {
            Log.w(TAG, "no map", exc);
            return null;
        }
    }

    /** South, west, north, east: the drive and as much again around it, since the screen is wider than most drives. */
    private static double[] area(DriveLog.Drive drive) {
        double south = 90;
        double west = 180;
        double north = -90;
        double east = -180;
        for (DriveLog.Point point : drive.points) {
            south = Math.min(south, point.latitude);
            north = Math.max(north, point.latitude);
            west = Math.min(west, point.longitude);
            east = Math.max(east, point.longitude);
        }
        double narrow = Math.cos(Math.toRadians((south + north) / 2));
        double size = Math.max(0.02, Math.max(north - south, (east - west) * narrow));
        double up = (size * 1.7 - (north - south)) / 2;
        double side = (size * 1.9 / narrow - (east - west)) / 2;
        return new double[]{Math.floor((south - up) * 100) / 100, Math.floor((west - side) * 100) / 100,
                Math.ceil((north + up) * 100) / 100, Math.ceil((east + side) * 100) / 100};
    }

    private static String query(String box, double degrees) {
        String at = "(" + box + ");";
        String roads = "motorway|trunk|primary" + (degrees < 1.2 ? "|secondary" : "") + (degrees < 0.5 ? "|tertiary" : "")
                + (degrees < 0.16 ? "|unclassified|residential" : "");
        String places = degrees < 0.16 ? "city|town|village|suburb|quarter|neighbourhood|hamlet"
                : degrees < 0.5 ? "city|town|village|suburb" : "city|town";
        return "[out:json][timeout:40];("
                + "way[highway~\"^(" + roads + ")(_link)?$\"]" + at
                + (degrees < 1.2 ? "way[natural=water]" + (degrees < 0.3 ? "" : "[name]") + at : "")
                + "relation[natural=water][name]" + at
                + (degrees < 0.5 ? "way[waterway=river]" + at : "")
                + (degrees < 0.5 ? "way[railway~\"^(rail|narrow_gauge|light_rail|funicular)$\"][!service]" + at : "")
                + "node[place~\"^(" + places + ")$\"][name]" + at
                + (degrees < 0.5 ? "node[natural=peak][name]" + at : "")
                + ");out geom;";
    }

    private static void fetch(String query, File kept) throws IOException {
        IOException last = null;
        for (String server : Places.SERVERS) {
            HttpURLConnection connection = (HttpURLConnection) new URL(server).openConnection();
            File part = new File(kept.getPath() + ".part");
            try {
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(45000);
                connection.setRequestProperty("User-Agent", "nv-clipper/1.0");
                connection.setDoOutput(true);
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(("data=" + URLEncoder.encode(query, "UTF-8")).getBytes(StandardCharsets.US_ASCII));
                }
                if (connection.getResponseCode() != 200) {
                    throw new IOException("map server " + connection.getResponseCode());
                }
                int size = 0;
                try (InputStream in = connection.getInputStream();
                        OutputStream out = new GZIPOutputStream(new FileOutputStream(part))) {
                    byte[] some = new byte[65536];
                    for (int count = in.read(some); count > 0; count = in.read(some)) {
                        size += count;
                        if (size > MOST_BYTES) {
                            throw new IOException("the map is too large");
                        }
                        out.write(some, 0, count);
                    }
                }
                read(part);      // an answer cut short must not be kept
                if (!part.renameTo(kept)) {
                    throw new IOException("could not keep the map");
                }
                Log.i(TAG, "fetched " + size / 1000 + " kB");
                return;
            } catch (IOException | IllegalStateException | NumberFormatException exc) {
                part.delete();
                last = new IOException(exc);
            } finally {
                connection.disconnect();
            }
        }
        throw last;
    }

    // --- reading ---

    private static final class Element {
        String type = "";
        double latitude;
        double longitude;
        double[] line;
        final List<double[]> outer = new ArrayList<>();
        String highway = "";
        String natural = "";
        String place = "";
        String name = "";
        boolean river;
        boolean rail;
    }

    private static DriveMap read(File file) throws IOException {
        DriveMap map = new DriveMap();
        boolean complete = false;
        try (JsonReader json = new JsonReader(new InputStreamReader(new GZIPInputStream(
                new BufferedInputStream(new FileInputStream(file))), StandardCharsets.UTF_8))) {
            json.beginObject();
            while (json.hasNext()) {
                String key = json.nextName();
                if (key.equals("elements")) {
                    json.beginArray();
                    while (json.hasNext()) {
                        map.add(element(json));
                    }
                    json.endArray();
                    complete = true;
                } else if (key.equals("remark")) {
                    throw new IOException("map server: " + json.nextString());      // it ran out of time
                } else {
                    json.skipValue();
                }
            }
            json.endObject();
        }
        if (!complete) {
            throw new IOException("no elements");
        }
        map.names.sort((a, b) -> Integer.compare(a.rank, b.rank));
        return map;
    }

    private static Element element(JsonReader json) throws IOException {
        Element element = new Element();
        json.beginObject();
        while (json.hasNext()) {
            switch (json.nextName()) {
                case "type":
                    element.type = json.nextString();
                    break;
                case "lat":
                    element.latitude = json.nextDouble();
                    break;
                case "lon":
                    element.longitude = json.nextDouble();
                    break;
                case "geometry":
                    element.line = line(json);
                    break;
                case "members":
                    members(json, element);
                    break;
                case "tags":
                    tags(json, element);
                    break;
                default:
                    json.skipValue();
            }
        }
        json.endObject();
        return element;
    }

    private static void tags(JsonReader json, Element element) throws IOException {
        json.beginObject();
        while (json.hasNext()) {
            String key = json.nextName();
            String value = json.nextString();
            switch (key) {
                case "highway":
                    element.highway = value.replace("_link", "");
                    break;
                case "natural":
                    element.natural = value;
                    break;
                case "place":
                    element.place = value;
                    break;
                case "name":
                    element.name = value;
                    break;
                case "waterway":
                    element.river = true;
                    break;
                case "railway":
                    element.rail = true;
                    break;
                default:
                    break;
            }
        }
        json.endObject();
    }

    private static void members(JsonReader json, Element element) throws IOException {
        json.beginArray();
        while (json.hasNext()) {
            double[] line = null;
            boolean outer = false;
            json.beginObject();
            while (json.hasNext()) {
                String key = json.nextName();
                if (key.equals("geometry")) {
                    line = line(json);
                } else if (key.equals("role")) {
                    outer = json.nextString().equals("outer");
                } else {
                    json.skipValue();
                }
            }
            json.endObject();
            if (outer && line != null) {
                element.outer.add(line);
            }
        }
        json.endArray();
    }

    private static double[] line(JsonReader json) throws IOException {
        double[] line = new double[32];
        int size = 0;
        json.beginArray();
        while (json.hasNext()) {
            if (json.peek() == android.util.JsonToken.NULL) {      // outside the area
                json.nextNull();
                continue;
            }
            if (size + 2 > line.length) {
                line = java.util.Arrays.copyOf(line, line.length * 2);
            }
            json.beginObject();
            while (json.hasNext()) {
                if (json.nextName().equals("lat")) {
                    line[size] = json.nextDouble();
                } else {
                    line[size + 1] = json.nextDouble();
                }
            }
            json.endObject();
            size += 2;
        }
        json.endArray();
        return java.util.Arrays.copyOf(line, size);
    }

    private void add(Element element) {
        if (element.type.equals("node")) {
            Name name = new Name();
            name.latitude = element.latitude;
            name.longitude = element.longitude;
            name.text = element.name;
            name.peak = element.natural.equals("peak");
            name.rank = java.util.Arrays.asList("city", "town", "village", "suburb").indexOf(element.place);
            name.rank = name.rank >= 0 ? name.rank : name.peak ? 5 : 4;
            names.add(name);
            return;
        }
        if (element.natural.equals("water")) {
            if (element.line != null) {
                lines.get(WATER).add(element.line);
            }
            lines.get(WATER).addAll(rings(element.outer));
            return;
        }
        if (element.line == null || element.line.length < 4) {
            return;
        }
        lines.get(element.river ? RIVER : element.rail ? RAIL : road(element.highway)).add(element.line);
    }

    private static int road(String highway) {
        switch (highway) {
            case "motorway":
                return 4;
            case "trunk":
            case "primary":
                return 3;
            case "secondary":
                return 2;
            case "tertiary":
                return 1;
            default:
                return SMALL_ROAD;
        }
    }

    /** The shore of a lake comes in pieces that have to be put together, some of them backwards. */
    private static List<double[]> rings(List<double[]> pieces) {
        List<double[]> left = new ArrayList<>(pieces);
        left.removeIf(piece -> piece.length < 4);
        List<double[]> rings = new ArrayList<>();
        while (!left.isEmpty()) {
            double[] ring = left.remove(0);
            boolean grew = true;
            while (grew && !meet(ring, ring.length - 2, ring, 0)) {
                grew = false;
                for (int i = 0; i < left.size() && !grew; i++) {
                    double[] piece = left.get(i);
                    boolean forward = meet(ring, ring.length - 2, piece, 0);
                    if (forward || meet(ring, ring.length - 2, piece, piece.length - 2)) {
                        ring = join(ring, piece, forward);
                        left.remove(i);
                        grew = true;
                    }
                }
            }
            rings.add(ring);
        }
        return rings;
    }

    private static boolean meet(double[] one, int at, double[] other, int there) {
        return one[at] == other[there] && one[at + 1] == other[there + 1];
    }

    private static double[] join(double[] ring, double[] piece, boolean forward) {
        double[] both = java.util.Arrays.copyOf(ring, ring.length + piece.length);
        for (int i = 0; i < piece.length; i += 2) {
            int from = forward ? i : piece.length - 2 - i;
            both[ring.length + i] = piece[from];
            both[ring.length + i + 1] = piece[from + 1];
        }
        return both;
    }

    /** Where a place is on the screen. */
    static final class View {
        private final double latitude;
        private final double longitude;
        private final double narrow;
        private final double scale;
        private final float x;
        private final float y;

        View(double latitude, double longitude, double scale, float x, float y) {
            this.latitude = latitude;
            this.longitude = longitude;
            this.narrow = Math.cos(Math.toRadians(latitude));      // a degree of longitude is shorter
            this.scale = scale;
            this.x = x;
            this.y = y;
        }

        float x(double longitude) {
            return (float) (x + (longitude - this.longitude) * narrow * scale);
        }

        float y(double latitude) {
            return (float) (y - (latitude - this.latitude) * scale);
        }

        Path path(List<double[]> lines) {
            Path path = new Path();
            path.setFillType(Path.FillType.EVEN_ODD);
            for (double[] line : lines) {
                for (int i = 0; i + 1 < line.length; i += 2) {
                    if (i == 0) {
                        path.moveTo(x(line[1]), y(line[0]));
                    } else {
                        path.lineTo(x(line[i + 1]), y(line[i]));
                    }
                }
            }
            return path;
        }
    }
}
