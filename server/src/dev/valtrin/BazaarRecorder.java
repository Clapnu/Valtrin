// Copyright (c) 2026 Valtrin. All rights reserved. See LICENSE.
package dev.valtrin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

/**
 * Keeps a long history of the public Bazaar for EVERY product, for later analysis (weekly and event patterns).
 *
 * It uses the Bazaar data the engine already downloads (about every 5 minutes), so it makes no extra requests to Hypixel
 * and holds no personal data. For each product and each hour (UTC) it writes one line:
 * how many readings, and the lowest / highest / summed instant-buy and instant-sell price, plus the last volume,
 * weekly-moving volume and order counts seen in that hour. Averages are sum / count.
 *
 * Files: {folder}/yyyy-MM-dd.tsv for the current day, packed to yyyy-MM-dd.tsv.gz once the day is over. A day can hold
 * the same hour twice after a restart; the lines are mergeable (add counts and sums, take the lowest min and highest max).
 * When the folder grows past the size limit the oldest days are deleted first.
 * This class never changes prices or alerts: it only reads the data it is given and writes files.
 */
final class BazaarRecorder {
    static final String HEADER = "# hour_start_utc_s\tproduct\tn_buy\tbuy_min\tbuy_max\tbuy_sum\tn_sell\tsell_min\tsell_max\tsell_sum"
            + "\tbuy_volume\tsell_volume\tbuy_moving_week\tsell_moving_week\tbuy_orders\tsell_orders";
    private static final long HOUR_MS = 3_600_000L;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_:.\\-]{1,64}");
    private static final int MAX_PRODUCTS = 5000;

    private static final class Acc {
        int nBuy, nSell;
        double buyMin = Double.MAX_VALUE, buyMax, buySum, sellMin = Double.MAX_VALUE, sellMax, sellSum;
        double buyVol, sellVol, buyWeek, sellWeek, buyOrders, sellOrders;
    }

    private final Path dir;
    private final long maxBytes;
    private final Map<String, Acc> cur = new TreeMap<>();
    private long curHour = Long.MIN_VALUE;
    private long lastStamp = 0;
    private long lastWarn = 0;
    private boolean closed = false;
    private int readings = 0;

    BazaarRecorder(Path dir, long maxBytes) {
        this.dir = dir;
        this.maxBytes = Math.max(50L << 20, maxBytes);
    }

    /** Called with the Bazaar answer every time the engine loads it. Never throws. */
    synchronized void accept(JsonObject root, long now) {
        if (closed) return;
        try {
            if (root == null || !root.has("products") || !root.get("products").isJsonObject()) return;
            long stamp = 0;
            if (root.has("lastUpdated") && root.get("lastUpdated").isJsonPrimitive()) stamp = root.get("lastUpdated").getAsLong();
            if (stamp != 0 && stamp == lastStamp) return;      // the same snapshot again: don't count it twice
            long hour = Math.floorDiv(now, HOUR_MS);
            if (curHour != Long.MIN_VALUE && hour > curHour) writeHour(now);
            if (curHour == Long.MIN_VALUE || hour > curHour) { curHour = hour; readings = 0; }
            int taken = 0;
            for (Map.Entry<String, JsonElement> e : root.getAsJsonObject("products").entrySet()) {
                if (cur.size() >= MAX_PRODUCTS && !cur.containsKey(e.getKey())) break;
                if (!ID.matcher(e.getKey()).matches() || !e.getValue().isJsonObject()) continue;
                JsonElement q = e.getValue().getAsJsonObject().get("quick_status");
                if (q == null || !q.isJsonObject()) continue;
                JsonObject qs = q.getAsJsonObject();
                double buy = num(qs, "buyPrice"), sell = num(qs, "sellPrice");
                if (buy <= 0 && sell <= 0) continue;
                Acc a = cur.computeIfAbsent(e.getKey(), k -> new Acc());
                if (buy > 0) { a.nBuy++; a.buyMin = Math.min(a.buyMin, buy); a.buyMax = Math.max(a.buyMax, buy); a.buySum += buy; }
                if (sell > 0) { a.nSell++; a.sellMin = Math.min(a.sellMin, sell); a.sellMax = Math.max(a.sellMax, sell); a.sellSum += sell; }
                a.buyVol = num(qs, "buyVolume");
                a.sellVol = num(qs, "sellVolume");
                a.buyWeek = num(qs, "buyMovingWeek");
                a.sellWeek = num(qs, "sellMovingWeek");
                a.buyOrders = num(qs, "buyOrders");
                a.sellOrders = num(qs, "sellOrders");
                taken++;
            }
            if (taken > 0) { lastStamp = stamp; readings++; }
            writeStatus(now, taken);
        } catch (Throwable t) {
            warn("Bazaar history reading failed: " + t);
        }
    }

    /** Writes what is held (also a partly finished hour) and stops. Called when the server shuts down. */
    synchronized void close() {
        if (closed) return;
        try {
            if (!cur.isEmpty()) writeHour(System.currentTimeMillis());
        } catch (Throwable t) {
            warn("Bazaar history could not be saved on shutdown: " + t);
        }
        closed = true;
    }

    // ------------------------------------------------------------------ writing

    private void writeHour(long now) {
        long hourStartS = curHour * 3600L;
        try {
            if (!cur.isEmpty()) {
                Files.createDirectories(dir);
                LocalDate day = LocalDate.ofEpochDay(Math.floorDiv(hourStartS, 86_400L));
                Path f = dir.resolve(day + ".tsv");
                StringBuilder sb = new StringBuilder();
                if (!Files.exists(f)) sb.append(HEADER).append('\n');
                int rows = 0;
                for (Map.Entry<String, Acc> e : cur.entrySet()) {
                    Acc a = e.getValue();
                    if (a.nBuy == 0 && a.nSell == 0) continue;
                    sb.append(hourStartS).append('\t').append(e.getKey()).append('\t')
                            .append(a.nBuy).append('\t').append(f2(a.nBuy > 0 ? a.buyMin : 0)).append('\t').append(f2(a.buyMax)).append('\t').append(f2(a.buySum)).append('\t')
                            .append(a.nSell).append('\t').append(f2(a.nSell > 0 ? a.sellMin : 0)).append('\t').append(f2(a.sellMax)).append('\t').append(f2(a.sellSum)).append('\t')
                            .append(f2(a.buyVol)).append('\t').append(f2(a.sellVol)).append('\t').append(f2(a.buyWeek)).append('\t').append(f2(a.sellWeek)).append('\t')
                            .append(f2(a.buyOrders)).append('\t').append(f2(a.sellOrders)).append('\n');
                    rows++;
                }
                Files.writeString(f, sb.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                Log.LOGGER.info("Bazaar history: {} products saved for the hour starting {} UTC ({} readings)",
                        rows, java.time.Instant.ofEpochSecond(hourStartS), readings);
            }
            cur.clear();
            readings = 0;
            packOldDays(LocalDate.ofEpochDay(Math.floorDiv(now, 86_400_000L)));
            enforceLimit();
        } catch (Throwable t) {
            // keep what we hold: the rows are tried again at the next hour
            warn("Bazaar history could not be written: " + t);
        }
    }

    /** Packs the plain files of finished days to .tsv.gz (a gzip file can hold several parts, so an existing one is extended). */
    private void packOldDays(LocalDate today) throws IOException {
        List<Path> plain = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().matches("\\d{4}-\\d{2}-\\d{2}\\.tsv")).forEach(plain::add);
        }
        for (Path p : plain) {
            String name = p.getFileName().toString();
            if (name.substring(0, 10).compareTo(today.toString()) >= 0) continue;   // today's file stays plain
            Path gz = dir.resolve(name + ".gz");
            Path tmp = dir.resolve(name + ".gz.tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                if (Files.exists(gz)) Files.copy(gz, out);
                try (GZIPOutputStream z = new GZIPOutputStream(out)) { Files.copy(p, z); }
            }
            Files.move(tmp, gz, StandardCopyOption.REPLACE_EXISTING);
            Files.delete(p);
        }
    }

    /** Deletes the oldest day files while the folder is above the size limit. Today's file is never deleted. */
    private void enforceLimit() throws IOException {
        List<Path> files = new ArrayList<>();
        long total = 0;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : (Iterable<Path>) s.sorted()::iterator) {
                String n = p.getFileName().toString();
                if (!n.matches("\\d{4}-\\d{2}-\\d{2}\\.tsv(\\.gz)?")) continue;
                files.add(p);
                total += Files.size(p);
            }
        }
        for (int i = 0; i < files.size() - 1 && total > maxBytes; i++) {   // the newest file always stays
            total -= Files.size(files.get(i));
            Files.deleteIfExists(files.get(i));
            Log.LOGGER.info("Bazaar history is over its size limit: deleted {}", files.get(i).getFileName());
        }
    }

    private void writeStatus(long now, int products) {
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("status.txt"),
                    "Bazaar history recorder\nlast reading: " + java.time.Instant.ofEpochMilli(now) + " UTC\nproducts in it: " + products
                            + "\nreadings so far this hour: " + readings + "\nhour (UTC) being collected: "
                            + java.time.Instant.ofEpochSecond(curHour * 3600L) + "\n(rows are written when the hour ends)\n", StandardCharsets.UTF_8);
        } catch (Throwable ignored) { /* status is only a convenience */ }
    }

    // ------------------------------------------------------------------ helpers

    private static double num(JsonObject o, String k) {
        JsonElement e = o.get(k);
        if (e == null || !e.isJsonPrimitive()) return 0;
        try {
            double d = e.getAsDouble();
            return Double.isNaN(d) || Double.isInfinite(d) || d < 0 ? 0 : d;
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private static String f2(double d) { return String.format(Locale.ROOT, "%.2f", d); }

    /** At most one warning per 10 minutes, so a broken disk does not fill the log. */
    private void warn(String m) {
        long now = System.currentTimeMillis();
        if (now - lastWarn > 600_000L) { lastWarn = now; Log.LOGGER.warn(m); }
    }
}
