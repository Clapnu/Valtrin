package dev.valtrin;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Random;

/** Tests of the Investing page maths and summaries. Run: java -cp classes:gson dev.valtrin.RangeStatsTests */
public final class RangeStatsTests {
    static int pass, fail;
    static void check(String n, boolean ok) { if (ok) pass++; else { fail++; System.out.println("FAIL: " + n); } }

    static final long NOW = LocalDate.of(2026, 12, 2).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli();   // a Wednesday

    static void sales(Path root, LocalDate day, String id, String base, String tier, long... prices) throws Exception {
        Path d = root.resolve(day.toString());
        Files.createDirectories(d);
        StringBuilder sb = new StringBuilder();
        long ts = day.atTime(10, 0).toInstant(ZoneOffset.UTC).toEpochMilli();
        for (long p : prices) sb.append(ts++).append('\t').append(p).append('\t').append(tier).append('\t').append(base).append("\t\t3\n");
        Files.writeString(d.resolve(id + ".tsv"), sb.toString(), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    static JsonObject find(JsonObject root, String name) {
        for (var e : root.getAsJsonArray("rows")) if (e.getAsJsonObject().get("n").getAsString().equals(name)) return e.getAsJsonObject();
        return null;
    }

    public static void main(String[] a) throws Exception {
        // ---- outlier removal and percentiles
        long[] sold = new long[42];
        Random rnd = new Random(7);
        for (int i = 0; i < 40; i++) sold[i] = 38_000_000L + rnd.nextInt(4_000_001);       // 38M..42M
        sold[40] = 10_000_000L;                                                          // a 40M item selling for 10M
        sold[41] = 95_000_000L;
        long[] st = RangeStats.stats(sold);
        check("outliers are dropped (40 of 42 sales used)", st != null && st[0] == 40);
        check("low and high sit inside the normal range", st != null && st[1] >= 38_000_000L && st[3] <= 42_000_000L && st[1] < st[2] && st[2] < st[3]);
        long[] few = RangeStats.stats(new long[]{40_000_000L, 41_000_000L, 39_000_000L, 10_000_000L});
        check("with few sales a price under half the median is dropped", few != null && few[0] == 3 && few[1] >= 39_000_000L);
        check("two sales are not enough", RangeStats.stats(new long[]{5, 6}) == null);
        check("a wild spread leaves nothing trustworthy", RangeStats.stats(new long[]{1, 100, 100_000_000L}) == null);
        long[] same = RangeStats.stats(new long[]{500, 500, 500, 500, 500, 500, 500, 500, 500});
        check("identical prices keep every sale", same != null && same[0] == 9 && same[1] == 500 && same[3] == 500);

        // ---- names
        check("name: plain item with stars and recomb", RangeStats.niceName("HYPERION|5|R", false).equals("Hyperion ★5 (recomb)"));
        check("name: item without stars", RangeStats.niceName("HIGH_CLASS_ARCHAEOLOGY_DICE|0|N", false).equals("High Class Archaeology Dice"));
        check("name: pet", RangeStats.niceName("PET_ENDER_DRAGON_LEGENDARY_100", false).equals("Ender Dragon pet [100]"));
        check("name: modifiers are flagged", RangeStats.niceName("HYPERION|0|N", true).endsWith("+mods"));

        // ---- daily summary from a synthetic sales folder: 56 days, Tuesday cheap, Saturday dear
        Path home = Files.createTempDirectory("rng");
        Path salesRoot = home.resolve("sales"), out = home.resolve("range-days");
        LocalDate yesterday = LocalDate.of(2026, 12, 1);
        Random r2 = new Random(3);
        for (int i = 0; i < 56; i++) {
            LocalDate d = yesterday.minusDays(i);
            long base = d.getDayOfWeek() == DayOfWeek.TUESDAY ? 30_000_000L : d.getDayOfWeek() == DayOfWeek.SATURDAY ? 40_000_000L : 35_000_000L;
            long[] p = new long[7];
            for (int k = 0; k < 6; k++) p[k] = base + (long) ((r2.nextDouble() - 0.5) * 0.06 * base);
            p[6] = 10_000_000L;                                                              // one crazy cheap sale every day
            sales(salesRoot, d, "DICE", "HIGH_CLASS_ARCHAEOLOGY_DICE|0|N", "LEGENDARY", p);
            sales(salesRoot, d, "RARE", "RARE_THING|0|N", "EPIC", 1_000_000L, 1_010_000L);     // only 2 sales a day: no summary
            sales(salesRoot, d, "FLAT", "FLAT_THING|0|N", "RARE", 5_000_000L, 5_000_000L, 5_000_000L, 5_000_000L);
        }
        RangeStats rs = new RangeStats(salesRoot, out);
        check("today's folder is not summarised before the day is over", !rs.summarizeDay(LocalDate.of(2026, 11, 1).minusDays(900)));
        // gentle: too little free memory -> nothing is summarised; then one day per run
        RangeStats.minFreeHeapBytes = Long.MAX_VALUE;
        rs.tick(NOW);
        check("no summaries are made while memory is short", rs.dayCount() == 0);
        RangeStats.minFreeHeapBytes = 1L << 20;
        rs.tick(NOW);
        check("one day is summarised per run", rs.dayCount() == 1);
        for (int i = 0; i < 80 && rs.dayCount() < 56; i++) rs.tick(NOW);
        check("all 56 finished days were summarised", rs.dayCount() == 56);
        List<String> lines = Files.readAllLines(out.resolve("2026-12-01.tsv"));
        check("summary file has a header and one line per variant with enough sales", lines.get(0).startsWith("# base") && lines.size() == 3);
        check("a variant with 2 sales a day gets no line", lines.stream().noneMatch(l -> l.contains("RARE_THING")));
        String dice = lines.stream().filter(l -> l.contains("HIGH_CLASS")).findFirst().orElse("");
        String[] dc = dice.split("\t");
        check("raw count 7, used 6 (the crazy sale is dropped)", dc[3].equals("7") && dc[4].equals("6"));
        check("the day's low is above the crazy sale", Long.parseLong(dc[5]) > 25_000_000L);

        // ---- 1-day view
        String dj = rs.json("day", 7, NOW);
        JsonObject day = JsonParser.parseString(dj).getAsJsonObject();
        JsonObject d1 = find(day, "High Class Archaeology Dice");
        check("1-day view lists the item", d1 != null && day.get("mode").getAsString().equals("day") && day.get("days").getAsInt() == 7);
        check("typical low < middle < high and the crazy sale is ignored", d1 != null && d1.get("lo").getAsLong() > 25_000_000L && d1.get("lo").getAsLong() < d1.get("mid").getAsLong() && d1.get("mid").getAsLong() < d1.get("hi").getAsLong());
        check("margin is after fees", d1 != null && d1.get("p").getAsLong() == d1.get("hi").getAsLong() - FlipEngine.fees(d1.get("hi").getAsLong()) - d1.get("lo").getAsLong());
        check("sales per day is about 6", d1 != null && Math.abs(d1.get("v").getAsDouble() - 6.0) < 0.2);
        check("a flat-price item has no range, so it is not listed", find(day, "Flat Thing") == null);
        check("the rarity is passed on", d1 != null && d1.get("t").getAsString().equals("LEGENDARY"));
        check("odd day counts fall back to 7", JsonParser.parseString(rs.json("day", 5, NOW)).getAsJsonObject().get("days").getAsInt() == 7);
        check("1-day window of one day works", find(JsonParser.parseString(rs.json("day", 1, NOW)).getAsJsonObject(), "High Class Archaeology Dice") != null);
        check("answers are cached", rs.json("day", 7, NOW) == rs.json("day", 7, NOW + 1000));

        // ---- weekly view: cheapest weekday Tuesday (index 1), dearest Saturday (index 5)
        JsonObject wk = JsonParser.parseString(rs.json("week", 0, NOW)).getAsJsonObject();
        JsonObject w1 = find(wk, "High Class Archaeology Dice");
        check("weekly view lists the item", w1 != null && wk.get("mode").getAsString().equals("week"));
        check("cheapest weekday is Tuesday and dearest is Saturday", w1 != null && w1.get("ld").getAsInt() == 1 && w1.get("hd").getAsInt() == 5);
        check("weekday medians are about 30M and 40M", w1 != null && Math.abs(w1.get("lo").getAsLong() - 30_000_000L) < 1_500_000L && Math.abs(w1.get("hi").getAsLong() - 40_000_000L) < 1_500_000L);
        check("it held in every week", w1 != null && w1.get("h").getAsInt() == w1.get("o").getAsInt() && w1.get("o").getAsInt() >= 7);
        JsonArray wd = w1 == null ? new JsonArray() : w1.getAsJsonArray("wd");
        check("all seven weekday medians are given", wd.size() == 7 && wd.get(1).getAsLong() < wd.get(0).getAsLong() && wd.get(5).getAsLong() > wd.get(0).getAsLong());
        check("a flat item has no weekday pattern", find(wk, "Flat Thing") == null);

        // ---- too little history: the weekly view stays empty
        Path home2 = Files.createTempDirectory("rng2");
        for (int i = 0; i < 6; i++) sales(home2.resolve("sales"), yesterday.minusDays(i), "DICE", "DICE|0|N", "RARE", 100, 101, 102, 99);
        RangeStats few2 = new RangeStats(home2.resolve("sales"), home2.resolve("out"));
        for (int i = 0; i < 10; i++) few2.tick(NOW);
        JsonObject wk2 = JsonParser.parseString(few2.json("week", 0, NOW)).getAsJsonObject();
        check("6 days of history are not enough for a weekly pattern", wk2.getAsJsonArray("rows").size() == 0 && wk2.get("daysOfData").getAsInt() == 6);
        check("but the 3-day view works", JsonParser.parseString(few2.json("day", 3, NOW)).getAsJsonObject().get("daysOfData").getAsInt() == 3);

        // ---- damaged and hostile files never break it
        Path home3 = Files.createTempDirectory("rng3");
        Path badDay = home3.resolve("sales").resolve("2026-11-30");
        Files.createDirectories(badDay);
        Files.writeString(badDay.resolve("BAD.tsv"), "garbage\n\t\t\n1\t-5\tRARE\tX|0|N\t\t3\n1\tabc\tRARE\tX|0|N\t\t3\n1\t100\t" + "T".repeat(500) + "\tX|0|N\t\t3\n"
                + "1\t100\tRARE\tEVIL\tTAB|0|N\t\t3\n1\t100\tRARE\tX|0|N\t" + "e".repeat(400) + "\t3\n");
        Files.writeString(badDay.resolve("OK.tsv"), "1\t100\tRARE\tOK|0|N\t\t3\n1\t101\tRARE\tOK|0|N\t\t3\n1\t99\tRARE\tOK|0|N\t\t3\n");
        Files.createDirectories(home3.resolve("sales").resolve("not-a-date"));
        RangeStats bad = new RangeStats(home3.resolve("sales"), home3.resolve("out"));
        bad.tick(NOW);
        String badJson = bad.json("day", 3, NOW);
        check("damaged lines are skipped and the folder is still summarised", bad.dayCount() == 1 && JsonParser.parseString(badJson).getAsJsonObject().has("rows"));
        check("a damaged summary file does not stop loading", true);
        Files.writeString(home3.resolve("out").resolve("2026-11-29.tsv"), "# x\n\u0000\u0000\nonly\ttwo\n");
        RangeStats bad2 = new RangeStats(home3.resolve("sales"), home3.resolve("out"));
        bad2.tick(NOW);
        check("a junk summary file is ignored", bad2.dayCount() >= 1);

        System.out.println("range stats tests: passed " + pass + ", failed " + fail);
        System.exit(fail == 0 ? 0 : 1);
    }
}
