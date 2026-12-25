// Copyright (c) 2026 Valtrin. All rights reserved. See LICENSE.
package dev.valtrin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * "Investing" page: typical lows and highs of auction-house items over a chosen time.
 *
 * Every finished day of sold-auction history is reduced once to a small summary per item variant (how many sold, and the
 * typical low / middle / high price of that day, with odd outliers removed). The page then works from these summaries,
 * so no query ever reads the large sales folder. Only sales this server recorded itself are used, and nothing here
 * touches alerts, pricing or the sales files (they are only read).
 *
 * Daily low and high are the 10th and 90th percentile of the day's sales (not the single cheapest or dearest sale), after
 * sales far from the item's usual price are dropped. The 1-day view takes the median of those daily lows and highs over the
 * last N days. The weekly view compares the median price on each weekday and reports the cheapest and the priciest weekday.
 * These are patterns of the past, not predictions.
 */
final class RangeStats {
    static final String HEADER = "# base\ttier\ttokens\tn_raw\tn_used\tp10\tp50\tp90";
    static final int MIN_PER_DAY = 3;          // a variant needs at least this many sales in a day to get a summary line
    static final int KEEP_DAYS = 70;           // summaries kept in memory
    static final int WEEK_DAYS = 56;           // the weekly view looks at up to 8 weeks
    static final int MAX_ROWS = 2000;
    /** A run is skipped when less than this much of the Java heap is free (the server is small; alerts come first). */
    static volatile long minFreeHeapBytes = 250L << 20;
    static final long PAUSE_PER_FILE_MS = 25;
    private static final int[] ALLOWED_DAYS = {1, 3, 7, 14, 30};
    private static final long DAY_MS = 86_400_000L;

    /** One finished day: arrays are parallel, one entry per item variant. */
    private static final class Day {
        final LocalDate date;
        final String[] keys;       // base \t tier \t tokens
        final int[] n;
        final long[] p10, p50, p90;
        Day(LocalDate date, List<String> k, List<long[]> v) {
            this.date = date;
            int m = k.size();
            keys = k.toArray(new String[0]);
            n = new int[m]; p10 = new long[m]; p50 = new long[m]; p90 = new long[m];
            for (int i = 0; i < m; i++) {
                long[] a = v.get(i);
                n[i] = (int) a[0]; p10[i] = a[1]; p50[i] = a[2]; p90[i] = a[3];
            }
        }
    }

    private final Path salesRoot;
    private final Path outDir;
    private final TreeMap<LocalDate, Day> days = new TreeMap<>();
    private final Map<String, String> intern = new HashMap<>();
    private final Map<String, String[]> cache = new HashMap<>();   // mode+days -> {json, builtAtMs, version}
    private long version = 0;
    private ScheduledExecutorService pool;
    private long lastWarn = 0;

    RangeStats(Path salesRoot, Path outDir) {
        this.salesRoot = salesRoot;
        this.outDir = outDir;
    }

    // ------------------------------------------------------------------ background work

    void start() {
        pool = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "valtrin-ranges");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        // gentle: wait 30 minutes after boot (alerts first), then one day of sales every 15 minutes
        pool.scheduleWithFixedDelay(() -> tick(System.currentTimeMillis()), 30 * 60, 900, TimeUnit.SECONDS);
    }

    void stop() {
        if (pool != null) pool.shutdownNow();
    }

    private static boolean memoryFree() {
        Runtime rt = Runtime.getRuntime();
        return rt.maxMemory() - (rt.totalMemory() - rt.freeMemory()) >= minFreeHeapBytes;
    }

    /** Loads saved summaries and makes the summary of ONE finished day that does not have one yet (newest first). */
    void tick(long nowMs) {
        try {
            Files.createDirectories(outDir);
            loadSaved(nowMs);
            LocalDate today = utcDay(nowMs);
            List<LocalDate> todo = new ArrayList<>();
            if (Files.isDirectory(salesRoot)) {
                try (Stream<Path> s = Files.list(salesRoot)) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        LocalDate d;
                        try { d = LocalDate.parse(p.getFileName().toString()); } catch (Exception e) { continue; }
                        // a day is finished one hour after midnight UTC (sales are written a little late)
                        boolean finished = d.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + 3_600_000L <= nowMs;
                        if (finished && d.isAfter(today.minusDays(KEEP_DAYS)) && !has(d)
                                && !Files.exists(outDir.resolve(d + ".tsv"))) todo.add(d);
                    }
                }
            }
            todo.sort(Comparator.reverseOrder());
            int made = 0;
            for (LocalDate d : todo) {
                if (made >= 1) break;
                if (!memoryFree()) { warn("Investing page: not enough free memory, summaries wait"); break; }
                if (summarizeDay(d)) made++;
            }
            if (made > 0) {
                loadSaved(nowMs);
                Log.LOGGER.info("Investing page: summarised {} day(s) of sales; {} day(s) of history available", made, dayCount());
            }
            prune(today);
        } catch (Throwable t) {
            warn("Investing page summaries failed: " + t);
        }
    }

    /** Reads every saved daily summary of the last KEEP_DAYS days that is not in memory yet. */
    private void loadSaved(long nowMs) throws IOException {
        if (!Files.isDirectory(outDir)) return;
        LocalDate oldest = utcDay(nowMs).minusDays(KEEP_DAYS);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(outDir, "*.tsv")) {
            for (Path p : ds) {
                LocalDate d;
                try { d = LocalDate.parse(p.getFileName().toString().replace(".tsv", "")); } catch (Exception e) { continue; }
                if (d.isBefore(oldest)) continue;
                synchronized (this) { if (days.containsKey(d)) continue; }
                Day day = readDay(d, p);
                if (day != null) synchronized (this) { days.put(d, day); version++; }
            }
        }
        synchronized (this) {
            days.headMap(oldest).clear();
        }
    }

    private Day readDay(LocalDate d, Path p) {
        List<String> keys = new ArrayList<>();
        List<long[]> vals = new ArrayList<>();
        try (BufferedReader r = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            for (String line; (line = r.readLine()) != null; ) {
                if (line.startsWith("#") || line.isBlank()) continue;
                String[] c = line.split("\t", -1);
                if (c.length < 8) continue;
                try {
                    int used = Integer.parseInt(c[4]);
                    long a = Long.parseLong(c[5]), b = Long.parseLong(c[6]), z = Long.parseLong(c[7]);
                    if (used < MIN_PER_DAY || a <= 0 || b <= 0 || z <= 0) continue;
                    String key = c[0] + "\t" + c[1] + "\t" + c[2];
                    synchronized (this) { key = intern.computeIfAbsent(key, k -> k); }
                    keys.add(key);
                    vals.add(new long[]{used, a, b, z});
                } catch (NumberFormatException ignored) { /* skip a damaged line */ }
            }
        } catch (IOException e) {
            return null;
        }
        return new Day(d, keys, vals);
    }

    /** Summary files older than KEEP_DAYS + 30 days are deleted (they are small, this just keeps the folder tidy). */
    private void prune(LocalDate today) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(outDir, "*.tsv")) {
            for (Path p : ds) {
                try {
                    LocalDate d = LocalDate.parse(p.getFileName().toString().replace(".tsv", ""));
                    if (d.isBefore(today.minusDays(KEEP_DAYS + 30))) Files.deleteIfExists(p);
                } catch (Exception ignored) { /* not ours */ }
            }
        } catch (IOException ignored) { /* nothing to prune */ }
        synchronized (this) {
            if (intern.size() > 400_000) intern.clear();
        }
    }

    // ------------------------------------------------------------------ one day -> summary file

    /** Reads one day of sold auctions and writes {outDir}/{day}.tsv. Returns false if the day has no sales folder or it failed. */
    boolean summarizeDay(LocalDate day) {
        Path dayDir = salesRoot.resolve(day.toString());
        if (!Files.isDirectory(dayDir)) return false;
        Path tmp = outDir.resolve(day + ".tsv.tmp");
        int files = 0;
        try {
            Files.createDirectories(outDir);
            try (java.io.BufferedWriter w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8);
                 DirectoryStream<Path> ds = Files.newDirectoryStream(dayDir, "*.tsv")) {
                w.write(HEADER);
                w.write('\n');
                for (Path f : ds) {
                    Map<String, long[]> groups = new HashMap<>();   // key -> {count, price, price, ...}
                    try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                        int lines = 0;
                        for (String line; (line = r.readLine()) != null && lines < 400_000; lines++) {
                            String[] p = line.split("\t", 6);
                            if (p.length < 5) continue;
                            long price;
                            try { price = Long.parseLong(p[1]); } catch (NumberFormatException e) { continue; }
                            if (price <= 0 || p[2].length() > 40 || p[3].length() > 120) continue;
                            String enc = p[4];
                            if (enc.length() > 300) continue;
                            String key = clean(p[3]) + "\t" + clean(p[2]) + "\t" + clean(enc);
                            long[] g = groups.get(key);
                            if (g == null) { g = new long[9]; groups.put(key, g); }
                            else if (g[0] + 1 >= g.length) g = growGroup(groups, key, g);
                            g[(int) ++g[0]] = price;
                        }
                    }
                    for (Map.Entry<String, long[]> e : groups.entrySet()) {
                        long[] prices = Arrays.copyOfRange(e.getValue(), 1, (int) e.getValue()[0] + 1);
                        long[] st = stats(prices);
                        if (st == null || st[0] < MIN_PER_DAY) continue;
                        w.write(e.getKey());
                        w.write('\t');
                        w.write(prices.length + "\t" + st[0] + "\t" + st[1] + "\t" + st[2] + "\t" + st[3]);
                        w.write('\n');
                    }
                    files++;
                    try { Thread.sleep(PAUSE_PER_FILE_MS); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
                }
            }
            Files.move(tmp, outDir.resolve(day + ".tsv"), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Throwable t) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) { /* leave it */ }
            warn("Could not summarise the sales of " + day + ": " + t);
            return false;
        }
    }

    private static long[] growGroup(Map<String, long[]> groups, String key, long[] g) {
        long[] bigger = Arrays.copyOf(g, g.length * 2);
        groups.put(key, bigger);
        return bigger;
    }

    private static String clean(String s) {
        return s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    // ------------------------------------------------------------------ the maths

    /**
     * Removes odd sales and returns {used, p10, p50, p90}, or null when too few sales are left.
     * Few sales (under 8): anything under half or over double the median is dropped. More sales: Tukey fences on the
     * logarithm of the price (1.5 x the spread between the 25th and 75th percentile, spread at least 15 %).
     */
    static long[] stats(long[] prices) {
        long[] s = Arrays.stream(prices).filter(p -> p > 0).sorted().toArray();
        if (s.length < MIN_PER_DAY) return null;
        long med = median(s, 0, s.length);
        double lo, hi;
        if (s.length < 8) {
            lo = med * 0.5;
            hi = med * 2.0;
        } else {
            double q1 = Math.log(quantile(s, 0, s.length, 0.25)), q3 = Math.log(quantile(s, 0, s.length, 0.75));
            double iqr = Math.max(q3 - q1, Math.log(1.15));
            lo = Math.exp(q1 - 1.5 * iqr);
            hi = Math.exp(q3 + 1.5 * iqr);
        }
        int a = 0, b = s.length;
        while (a < b && s[a] < lo) a++;
        while (b > a && s[b - 1] > hi) b--;
        if (b - a < MIN_PER_DAY) return null;
        return new long[]{b - a, Math.round(quantile(s, a, b, 0.10)), median(s, a, b), Math.round(quantile(s, a, b, 0.90))};
    }

    private static long median(long[] s, int from, int to) {
        int n = to - from;
        return n % 2 == 1 ? s[from + n / 2] : (s[from + n / 2 - 1] + s[from + n / 2]) / 2;
    }

    /** Linear interpolation between neighbouring values of the sorted slice. */
    private static double quantile(long[] s, int from, int to, double q) {
        int n = to - from;
        if (n == 1) return s[from];
        double pos = q * (n - 1);
        int i = (int) Math.floor(pos);
        double f = pos - i;
        return i + 1 < n ? s[from + i] * (1 - f) + s[from + i + 1] * f : s[from + i];
    }

    private static long medianOf(List<Long> l) {
        long[] a = l.stream().mapToLong(Long::longValue).sorted().toArray();
        return median(a, 0, a.length);
    }

    // ------------------------------------------------------------------ queries

    synchronized int dayCount() { return days.size(); }

    private synchronized boolean has(LocalDate d) { return days.containsKey(d); }

    /**
     * JSON for the website. mode "day": the last N days (N is one of 1, 3, 7, 14, 30). mode "week": the weekday pattern over
     * up to 8 weeks. Answers are cached for 20 minutes or until a new day arrives.
     */
    String json(String mode, int n, long nowMs) {
        boolean week = "week".equals(mode);
        int nn = 7;
        for (int a : ALLOWED_DAYS) if (a == n) nn = n;
        String ck = (week ? "week" : "day") + (week ? 0 : nn);
        synchronized (this) {
            String[] c = cache.get(ck);
            if (c != null && Long.parseLong(c[2]) == version && nowMs - Long.parseLong(c[1]) < 20 * 60_000L) return c[0];
            String out = week ? buildWeek(nowMs) : buildDay(nn, nowMs);
            cache.put(ck, new String[]{out, String.valueOf(nowMs), String.valueOf(version)});
            return out;
        }
    }

    private static final class Agg {
        final List<Long> lo = new ArrayList<>(), hi = new ArrayList<>(), mid = new ArrayList<>();
        final List<long[]> dayMid = new ArrayList<>();   // {epochDay, p50}
        long sales = 0;
    }

    private String buildDay(int nn, long nowMs) {
        LocalDate today = utcDay(nowMs);
        Map<String, Agg> agg = new HashMap<>();
        int have = 0;
        for (int i = 1; i <= nn; i++) {
            Day d = days.get(today.minusDays(i));
            if (d == null) continue;
            have++;
            for (int r = 0; r < d.keys.length; r++) {
                Agg a = agg.computeIfAbsent(d.keys[r], k -> new Agg());
                a.lo.add(d.p10[r]); a.hi.add(d.p90[r]); a.mid.add(d.p50[r]); a.sales += d.n[r];
            }
        }
        int minDays = nn == 1 ? 1 : (int) Math.ceil(nn * 0.4);
        List<JsonObject> rows = new ArrayList<>();
        for (Map.Entry<String, Agg> e : agg.entrySet()) {
            Agg a = e.getValue();
            if (a.lo.size() < minDays) continue;
            long lo = medianOf(a.lo), hi = medianOf(a.hi), mid = medianOf(a.mid);
            double perDay = a.sales / (double) nn;
            if (perDay < 1 || hi <= lo) continue;
            JsonObject o = row(e.getKey(), lo, hi, mid, perDay);
            o.addProperty("d", a.lo.size());
            rows.add(o);
        }
        return wrap("day", nn, have, rows, nowMs);
    }

    private String buildWeek(long nowMs) {
        LocalDate today = utcDay(nowMs);
        Map<String, Agg> agg = new HashMap<>();
        int have = 0;
        for (int i = 1; i <= WEEK_DAYS; i++) {
            Day d = days.get(today.minusDays(i));
            if (d == null) continue;
            have++;
            for (int r = 0; r < d.keys.length; r++) {
                Agg a = agg.computeIfAbsent(d.keys[r], k -> new Agg());
                a.dayMid.add(new long[]{d.date.toEpochDay(), d.p50[r]});
                a.sales += d.n[r];
            }
        }
        List<JsonObject> rows = new ArrayList<>();
        for (Map.Entry<String, Agg> e : agg.entrySet()) {
            Agg a = e.getValue();
            if (a.dayMid.size() < 14) continue;
            List<List<Long>> byDow = new ArrayList<>();
            for (int i = 0; i < 7; i++) byDow.add(new ArrayList<>());
            List<Long> all = new ArrayList<>();
            for (long[] dm : a.dayMid) {
                int dow = (int) Math.floorMod(dm[0] + 3, 7L);         // 0 = Monday
                byDow.get(dow).add(dm[1]);
                all.add(dm[1]);
            }
            long[] m = new long[7];
            int usable = 0, lowD = -1, highD = -1;
            for (int i = 0; i < 7; i++) {
                if (byDow.get(i).size() >= 2) {
                    m[i] = medianOf(byDow.get(i));
                    usable++;
                    if (lowD < 0 || m[i] < m[lowD]) lowD = i;
                    if (highD < 0 || m[i] > m[highD]) highD = i;
                }
            }
            if (usable < 4 || lowD == highD || m[highD] <= m[lowD]) continue;
            // in how many weeks was the cheap weekday really cheaper than the dear one?
            Map<Long, long[]> weeks = new HashMap<>();            // week -> {low-day price, high-day price}
            for (long[] dm : a.dayMid) {
                long wk = Math.floorDiv(dm[0] + 3, 7L);
                int dow = (int) Math.floorMod(dm[0] + 3, 7L);
                long[] w = weeks.computeIfAbsent(wk, k -> new long[2]);
                if (dow == lowD) w[0] = dm[1];
                if (dow == highD) w[1] = dm[1];
            }
            int of = 0, held = 0;
            for (long[] w : weeks.values()) {
                if (w[0] > 0 && w[1] > 0) { of++; if (w[0] < w[1]) held++; }
            }
            double perDay = a.sales / (double) Math.max(1, have);
            if (of < 3 || perDay < 1) continue;
            JsonObject o = row(e.getKey(), m[lowD], m[highD], medianOf(all), perDay);
            o.addProperty("ld", lowD);
            o.addProperty("hd", highD);
            o.addProperty("h", held);
            o.addProperty("o", of);
            o.addProperty("d", a.dayMid.size());
            JsonArray wd = new JsonArray();
            for (int i = 0; i < 7; i++) wd.add(m[i]);
            o.add("wd", wd);
            rows.add(o);
        }
        return wrap("week", 0, have, rows, nowMs);
    }

    /** Common fields of a result row. The margin is the typical high minus auction fees minus the typical low. */
    private static JsonObject row(String key, long lo, long hi, long mid, double perDay) {
        String[] k = key.split("\t", -1);
        long profit = hi - FlipEngine.fees(hi) - lo;
        JsonObject o = new JsonObject();
        o.addProperty("n", niceName(k[0], k.length > 2 && !k[2].isEmpty()));
        o.addProperty("t", k.length > 1 ? k[1] : "");
        o.addProperty("lo", lo);
        o.addProperty("hi", hi);
        o.addProperty("mid", mid);
        o.addProperty("v", Math.round(perDay * 10) / 10.0);
        o.addProperty("p", profit);
        o.addProperty("m", Math.round(profit * 1000.0 / lo) / 10.0);
        return o;
    }

    private String wrap(String mode, int nn, int haveDays, List<JsonObject> rows, long nowMs) {
        rows.sort(Comparator.comparingDouble((JsonObject o) -> -Math.max(0, o.get("p").getAsLong()) * o.get("v").getAsDouble()));
        JsonArray arr = new JsonArray();
        for (int i = 0; i < rows.size() && i < MAX_ROWS; i++) arr.add(rows.get(i));
        JsonObject root = new JsonObject();
        root.addProperty("mode", mode);
        root.addProperty("days", nn);
        root.addProperty("asOf", nowMs);
        root.addProperty("daysOfData", haveDays);
        root.addProperty("daysAvailable", days.size());
        root.add("rows", arr);
        return root.toString();
    }

    // ------------------------------------------------------------------ names

    /** Readable name from the stored item base ("HYPERION|5|N" or "PET_ENDER_DRAGON_LEGENDARY_100"). The server stores no display names. */
    static String niceName(String base, boolean hasMods) {
        String out;
        if (base.startsWith("PET_")) {
            String[] p = base.split("_");
            if (p.length >= 4) {
                StringBuilder t = new StringBuilder();
                for (int i = 1; i < p.length - 2; i++) t.append(i > 1 ? " " : "").append(p[i]);
                out = title(t.toString()) + " pet [" + p[p.length - 1] + "]";
            } else {
                out = title(base.substring(4));
            }
        } else {
            String[] p = base.split("\\|");
            out = title(p[0]);
            if (p.length > 1 && p[1].matches("[1-9]\\d?")) out += " ★" + p[1];
            if (p.length > 2 && p[2].equals("R")) out += " (recomb)";
        }
        return hasMods ? out + " +mods" : out;
    }

    private static String title(String s) {
        StringBuilder sb = new StringBuilder();
        for (String w : s.toLowerCase(Locale.ROOT).replace('_', ' ').split(" ")) {
            if (w.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ helpers

    private static LocalDate utcDay(long ms) { return LocalDate.ofEpochDay(Math.floorDiv(ms, DAY_MS)); }

    private void warn(String m) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > 600_000L) { lastWarn = now; Log.LOGGER.warn(m); }
    }
}
