package dev.valtrin;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

/** Tests of the Bazaar history recorder and of its hook in Pricing. Run: java -cp classes:gson dev.valtrin.BazaarRecorderTests */
public final class BazaarRecorderTests {
    static int pass, fail;
    static void check(String n, boolean ok) { if (ok) pass++; else { fail++; System.out.println("FAIL: " + n); } }

    static final long H = 3_600_000L;
    // a fixed moment: 2026-11-27 10:15 UTC
    static final long T0 = java.time.LocalDateTime.of(2026, 11, 27, 10, 15).toInstant(java.time.ZoneOffset.UTC).toEpochMilli();

    static JsonObject snap(long stamp, String body) {
        return JsonParser.parseString("{\"success\":true,\"lastUpdated\":" + stamp + ",\"products\":{" + body + "}}").getAsJsonObject();
    }
    static String prod(String id, double buy, double sell) {
        return "\"" + id + "\":{\"quick_status\":{\"buyPrice\":" + buy + ",\"sellPrice\":" + sell + ",\"buyVolume\":100,\"sellVolume\":200,"
                + "\"buyMovingWeek\":7000,\"sellMovingWeek\":8000,\"buyOrders\":5,\"sellOrders\":6}}";
    }
    static List<String> lines(Path f) throws Exception {
        List<String> out = new ArrayList<>();
        // close() uses the real clock, so a test day in the past may already be packed: read either form
        if (!Files.exists(f) && Files.exists(Path.of(f + ".gz"))) f = Path.of(f + ".gz");
        java.io.InputStream in = Files.newInputStream(f);
        if (f.toString().endsWith(".gz")) in = new GZIPInputStream(in);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) if (!l.startsWith("#") && !l.isBlank()) out.add(l);
        }
        return out;
    }

    public static void main(String[] a) throws Exception {
        Path dir = Files.createTempDirectory("bzrec");
        BazaarRecorder rec = new BazaarRecorder(dir, 1L << 30);

        // three readings in one hour: min / max / sum / count
        rec.accept(snap(1, prod("ENCHANTMENT_SHARPNESS_6", 100, 90) + "," + prod("MITHRIL_ORE", 10, 8)), T0);
        rec.accept(snap(2, prod("ENCHANTMENT_SHARPNESS_6", 120, 80) + "," + prod("MITHRIL_ORE", 12, 9)), T0 + 300_000);
        rec.accept(snap(2, prod("ENCHANTMENT_SHARPNESS_6", 999, 999)), T0 + 310_000);          // same snapshot again: ignored
        rec.accept(snap(3, prod("ENCHANTMENT_SHARPNESS_6", 110, 85)), T0 + 600_000);
        check("nothing is written before the hour ends", !Files.exists(dir.resolve("2026-11-27.tsv")));
        check("a status file shows it is collecting", Files.isRegularFile(dir.resolve("status.txt"))
                && Files.readString(dir.resolve("status.txt")).contains("readings so far this hour: 3"));

        // next hour: the first hour is written
        rec.accept(snap(4, prod("MITHRIL_ORE", 11, 9)), T0 + H);
        List<String> day = lines(dir.resolve("2026-11-27.tsv"));
        check("one line per product for the finished hour", day.size() == 2);
        long hourStart = Math.floorDiv(T0, H) * 3600L;
        String sharp = day.stream().filter(s -> s.contains("ENCHANTMENT_SHARPNESS_6")).findFirst().orElse("");
        String[] c = sharp.split("\t");
        check("hour start is epoch seconds", c.length == 16 && c[0].equals(String.valueOf(hourStart)));
        check("count, min, max, sum of the buy price", c[2].equals("3") && c[3].equals("100.00") && c[4].equals("120.00") && c[5].equals("330.00"));
        check("count, min, max, sum of the sell price", c[6].equals("3") && c[7].equals("80.00") && c[8].equals("90.00") && c[9].equals("255.00"));
        check("last volumes and orders are kept", c[10].equals("100.00") && c[11].equals("200.00") && c[12].equals("7000.00") && c[13].equals("8000.00") && c[14].equals("5.00") && c[15].equals("6.00"));
        String mith = day.stream().filter(s -> s.contains("MITHRIL_ORE")).findFirst().orElse("");
        check("a product seen in only two readings has count 2", mith.split("\t")[2].equals("2"));
        check("the file starts with a header", Files.readAllLines(dir.resolve("2026-11-27.tsv")).get(0).startsWith("# hour_start_utc_s"));

        // a new day: yesterday's file is packed to .gz and still readable
        rec.accept(snap(5, prod("MITHRIL_ORE", 13, 10)), T0 + 15 * H);       // 2026-11-28 01:15
        rec.accept(snap(6, prod("MITHRIL_ORE", 14, 11)), T0 + 16 * H);       // next hour: writes the 01:00 hour, packs yesterday
        check("a finished day is packed", Files.exists(dir.resolve("2026-11-27.tsv.gz")) && !Files.exists(dir.resolve("2026-11-27.tsv")));
        check("the packed day keeps all its lines", lines(dir.resolve("2026-11-27.tsv.gz")).size() >= 3);
        check("today's file stays plain", Files.exists(dir.resolve("2026-11-28.tsv")));

        // restart: close() saves the partly finished hour; a new recorder can add the same hour again; nothing breaks
        rec.close();
        long before = lines(dir.resolve("2026-11-28.tsv")).size();
        BazaarRecorder rec2 = new BazaarRecorder(dir, 1L << 30);
        rec2.accept(snap(7, prod("MITHRIL_ORE", 15, 12)), T0 + 16 * H + 60_000);
        rec2.close();
        check("a restart appends instead of overwriting", lines(dir.resolve("2026-11-28.tsv")).size() == before + 1);
        // a late save for an already packed day extends the packed file
        BazaarRecorder rec3 = new BazaarRecorder(dir, 1L << 30);
        long packedBefore = lines(dir.resolve("2026-11-27.tsv.gz")).size();
        rec3.accept(snap(8, prod("MITHRIL_ORE", 16, 13)), T0 + 13 * H + 120_000);    // 2026-11-27 23:17
        rec3.accept(snap(9, prod("MITHRIL_ORE", 16, 13)), T0 + 20 * H);                 // next day: writes the late hour into 11-27, then packs
        check("a late write to a packed day extends the .gz without losing lines", lines(dir.resolve("2026-11-27.tsv.gz")).size() == packedBefore + 1
                && !Files.exists(dir.resolve("2026-11-27.tsv")));
        rec3.close();

        // hostile or broken input never throws and never writes odd lines
        Path dir2 = Files.createTempDirectory("bzrec2");
        BazaarRecorder bad = new BazaarRecorder(dir2, 1L << 30);
        bad.accept(null, T0);
        bad.accept(JsonParser.parseString("{}").getAsJsonObject(), T0);
        bad.accept(JsonParser.parseString("{\"products\":[1,2]}").getAsJsonObject(), T0);
        bad.accept(JsonParser.parseString("{\"lastUpdated\":\"x\",\"products\":{}}").getAsJsonObject(), T0);
        bad.accept(snap(1, "\"BAD\\tID\":{\"quick_status\":{\"buyPrice\":5,\"sellPrice\":4}},\"OK_ONE\":{\"quick_status\":{\"buyPrice\":\"abc\",\"sellPrice\":4}},"
                + "\"NEG\":{\"quick_status\":{\"buyPrice\":-5,\"sellPrice\":-1}},\"NOQS\":{},\"STR\":5"), T0);
        bad.close();
        List<String> badLines = lines(dir2.resolve("2026-11-27.tsv"));
        check("only the valid product is written", badLines.size() == 1 && badLines.get(0).contains("OK_ONE"));
        check("an unreadable price counts as no price", badLines.get(0).split("\t")[2].equals("0") && badLines.get(0).split("\t")[6].equals("1"));

        // size limit: oldest days go first, the newest stays (limit is at least 50 MB, so use big lines via many files)
        Path dir3 = Files.createTempDirectory("bzrec3");
        for (int i = 1; i <= 3; i++) {
            Path f = dir3.resolve("2026-10-0" + i + ".tsv.gz");
            Files.write(f, new byte[30 << 20]);
        }
        BazaarRecorder lim = new BazaarRecorder(dir3, 1);      // raised to the 50 MB minimum
        lim.accept(snap(1, prod("A_B", 1, 1)), T0);
        lim.accept(snap(2, prod("A_B", 1, 1)), T0 + H);
        check("the oldest day is removed when over the limit", !Files.exists(dir3.resolve("2026-10-01.tsv.gz")));
        check("newer days are kept while under the limit", Files.exists(dir3.resolve("2026-10-03.tsv.gz")) && Files.exists(dir3.resolve("2026-11-27.tsv")));
        lim.close();

        // the hook in Pricing: it receives the data, a failing listener does not touch pricing
        JsonObject root = snap(10, prod("MITHRIL_ORE", 10, 8));
        int[] got = {0};
        Pricing.bazaarTap = r -> got[0]++;
        Pricing.loadBazaar(root);
        check("the listener gets each loaded Bazaar answer", got[0] == 1);
        Pricing.bazaarTap = r -> { throw new IllegalStateException("boom"); };
        Pricing.loadBazaar(snap(11, prod("MITHRIL_ORE", 20, 18)));
        check("a failing listener does not stop prices being set", Pricing.bazaar.get("MITHRIL_ORE") != null && Math.abs(Pricing.bazaar.get("MITHRIL_ORE") - 19.0) < 1e-9);
        Pricing.bazaarTap = null;
        Pricing.loadBazaar(snap(12, prod("MITHRIL_ORE", 30, 28)));
        check("with no listener prices load as before", Math.abs(Pricing.bazaar.get("MITHRIL_ORE") - 29.0) < 1e-9);

        System.out.println("bazaar recorder tests: passed " + pass + ", failed " + fail);
        System.exit(fail == 0 ? 0 : 1);
    }
}
