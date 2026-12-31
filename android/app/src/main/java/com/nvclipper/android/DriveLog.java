package com.nvclipper.android;

import android.content.Context;
import android.location.Location;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** One tab-separated file per drive: P time lat lon speed, or S time lat lon title artist. */
final class DriveLog {
    private static final long SAME_DRIVE_MS = 10 * 60 * 1000;

    static final class Point {
        long time;
        double latitude;
        double longitude;
        /** m/s */
        float speed;
    }

    static final class Song {
        /** Index of the point after which it began */
        int from;
        long time;
        String title;
        String artist;
    }

    static final class Drive {
        File file;
        final List<Point> points = new ArrayList<>();
        final List<Song> songs = new ArrayList<>();
        float meters;
        /** m/s */
        float fastest;
    }

    static final class Writer {
        private final File file;

        Writer(Context context) {
            File last = null;
            File[] files = folder(context).listFiles();
            for (File one : files == null ? new File[0] : files) {
                if (last == null || one.lastModified() > last.lastModified()) {
                    last = one;
                }
            }
            boolean goesOn = last != null && System.currentTimeMillis() - last.lastModified() < SAME_DRIVE_MS;
            file = goesOn ? last : new File(folder(context), System.currentTimeMillis() + ".tsv");
        }

        void point(Location at) throws IOException {
            add(String.format(Locale.US, "P\t%d\t%.6f\t%.6f\t%.1f\n", at.getTime(), at.getLatitude(), at.getLongitude(),
                    at.getSpeed()));
        }

        void song(Location at, String titleAndArtist) throws IOException {
            add(String.format(Locale.US, "S\t%d\t%.6f\t%.6f\t", at.getTime(), at.getLatitude(), at.getLongitude())
                    + titleAndArtist + "\n");
        }

        /** Closed every time: the car can be switched off at any moment. */
        private void add(String line) throws IOException {
            try (FileWriter out = new FileWriter(file, true)) {
                out.write(line);
            }
        }
    }

    private DriveLog() {
    }

    static String plain(String text) {
        return text.replaceAll("[\\t\\r\\n]", " ");
    }

    private static File folder(Context context) {
        File folder = new File(context.getFilesDir(), "drives");
        folder.mkdirs();
        return folder;
    }

    /** Newest first, without the ones that never really left. */
    static List<Drive> all(Context context) {
        List<Drive> drives = new ArrayList<>();
        File[] files = folder(context).listFiles();
        for (File file : files == null ? new File[0] : files) {
            Drive drive = read(file);
            if (drive != null && drive.meters > 300) {
                drives.add(drive);
            }
        }
        Collections.sort(drives, (a, b) -> Long.compare(b.points.get(0).time, a.points.get(0).time));
        return drives;
    }

    private static Drive read(File file) {
        Drive drive = new Drive();
        drive.file = file;
        float[] step = new float[1];
        try (BufferedReader lines = new BufferedReader(new FileReader(file))) {
            for (String line = lines.readLine(); line != null; line = lines.readLine()) {
                String[] part = line.split("\t", -1);
                if (part.length < 5) {
                    continue;      // the last line of a drive that ended abruptly
                }
                if (part[0].equals("P")) {
                    Point point = new Point();
                    point.time = Long.parseLong(part[1]);
                    point.latitude = Double.parseDouble(part[2]);
                    point.longitude = Double.parseDouble(part[3]);
                    point.speed = Float.parseFloat(part[4]);
                    drive.fastest = Math.max(drive.fastest, point.speed);
                    if (!drive.points.isEmpty()) {
                        Point last = drive.points.get(drive.points.size() - 1);
                        Location.distanceBetween(last.latitude, last.longitude, point.latitude, point.longitude, step);
                        drive.meters += step[0];
                    }
                    drive.points.add(point);
                } else if (part[0].equals("S") && !drive.points.isEmpty()) {
                    Song song = new Song();
                    song.from = drive.points.size() - 1;
                    song.time = Long.parseLong(part[1]);
                    song.title = part[4];
                    song.artist = part.length > 5 ? part[5] : "";
                    drive.songs.add(song);
                }
            }
        } catch (IOException | NumberFormatException exc) {
            return drive.points.isEmpty() ? null : drive;
        }
        return drive.points.isEmpty() ? null : drive;
    }
}
