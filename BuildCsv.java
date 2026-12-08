import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

/** Builds data/players_<season>.csv with every Premier League player of one season.
 *  Usage:  java BuildCsv.java            (season 2025-26)
 *          java BuildCsv.java 2024-25    (another season) */
public class BuildCsv {
    public static void main(String[] args) throws IOException {
        String season = args.length > 0 ? args[0] : "2025-26";
        // The season must look like 2025-26 (two consecutive years).
        if (!season.matches("\\d{4}-\\d{2}")
                || (Integer.parseInt(season.substring(0, 4)) + 1) % 100 != Integer.parseInt(season.substring(5))) {
            System.out.println("Season must look like 2025-26. You typed: " + season);
            return;
        }
        int startYear = Integer.parseInt(season.substring(0, 4));
        final String from = startYear + "-08-01";            // first day counted
        final String to = (startYear + 1) + "-06-30";        // last day counted

        // 1) Add up each player's Premier League matches. "GB1" = Premier League.
        Map<String, int[]> totals = new HashMap<>();    // minutes, goals, assists
        Map<String, String[]> latest = new HashMap<>(); // date, club id of the last match
        each("appearances.csv", "GB1", r -> {
            String date = r.get("date");
            if (!r.get("competition_id").equals("GB1")
                    || date.compareTo(from) < 0 || date.compareTo(to) > 0) return;
            String id = r.get("player_id");
            int[] t = totals.computeIfAbsent(id, k -> new int[3]);
            t[0] += num(r.get("minutes_played"));
            t[1] += num(r.get("goals"));
            t[2] += num(r.get("assists"));
            if (!latest.containsKey(id) || date.compareTo(latest.get(id)[0]) > 0)
                latest.put(id, new String[]{date, r.get("player_club_id")});
        });

        // 2) Latest market value up to the end of the season.
        //    The same file also tells us the club name for each club id.
        Map<String, String[]> values = new HashMap<>(); // date, value
        Map<String, String> clubNames = new HashMap<>();
        each("player_valuations.csv", "", r -> {
            String clubName = r.get("current_club_name");
            if (!clubName.isBlank() && !clubName.equals("Unknown"))
                clubNames.put(r.get("current_club_id"), clubName);
            String id = r.get("player_id");
            String date = r.get("date");
            if (date.compareTo(to) > 0) return;
            if (!values.containsKey(id) || date.compareTo(values.get(id)[0]) > 0)
                values.put(id, new String[]{date, r.get("market_value_in_eur")});
        });

        // 3) Join with player details.
        Map<String, String> positions = Map.of("Goalkeeper", "GK", "Defender", "DF",
                "Midfield", "MF", "Attack", "FW");
        List<String> out = new ArrayList<>();
        Set<String> clubsUsed = new TreeSet<>();
        each("players.csv", "", p -> {
            String id = p.get("player_id");
            if (!latest.containsKey(id)) return;
            int[] t = totals.get(id);
            String clubId = latest.get(id)[1];
            String club = clubNames.getOrDefault(clubId, "Club " + clubId);
            clubsUsed.add(club);
            String[] v = values.getOrDefault(id, new String[]{"", ""});
            String born = p.get("date_of_birth");
            out.add(String.join(",", clean(p.get("name")), clean(club),
                    "Premier League", positions.getOrDefault(p.get("position"), ""),
                    born.length() < 10 ? "" : born.substring(0, 10),
                    "" + t[0], "" + t[1], "" + t[2], v[1], v[0], clean(p.get("url")),
                    clean(p.getOrDefault("sub_position", ""))));
        });

        if (out.isEmpty()) {
            System.out.println("No players found for " + season + ". Nothing was changed.");
            System.out.println("The data may not contain this season yet.");
            return;
        }
        Collections.sort(out);
        out.add(0, "name,club,league,position,birth_date,minutes,goals,assists,value_eur,value_date,source_url,sub_position");

        Path target = Path.of("data", "players_" + season + ".csv");
        if (Files.exists(target))   // keep a backup of the old file
            Files.copy(target, Path.of("data", "players_" + season + ".backup.csv"),
                    StandardCopyOption.REPLACE_EXISTING);
        Files.write(target, out);
        System.out.println("Wrote " + (out.size() - 1) + " players (" + season + ") to " + target);
        // The Premier League has 20 clubs. A different number means something is off.
        System.out.println("Clubs found: " + clubsUsed.size() + " (expected 20)");
        System.out.println(String.join(", ", clubsUsed));
    }

    static String clean(String s) { return s.replace(",", " "); }

    /** Text to number. Empty text counts as 0. */
    static int num(String s) { return s.isBlank() ? 0 : Integer.parseInt(s.trim()); }

    /** Reads data/raw/<file> ONE LINE AT A TIME, so big files fit in memory.
     *  Skips lines that do not contain mustContain, then hands each row
     *  (column name -> value) to the action. */
    static void each(String file, String mustContain, Consumer<Map<String, String>> action)
            throws IOException {
        try (BufferedReader in = Files.newBufferedReader(
                Path.of("data", "raw", file), StandardCharsets.UTF_8)) {
            List<String> header = split(in.readLine());
            String line;
            while ((line = in.readLine()) != null) {
                if (!line.contains(mustContain)) continue;
                List<String> cells = split(line);
                if (cells.size() != header.size()) continue;
                Map<String, String> row = new HashMap<>();
                for (int i = 0; i < header.size(); i++) row.put(header.get(i), cells.get(i));
                action.accept(row);
            }
        }
    }

    /** Splits on commas, but not on commas inside "quotes". */
    static List<String> split(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (char c : line.toCharArray()) {
            if (c == '"') quoted = !quoted;
            else if (c == ',' && !quoted) {
                cells.add(cell.toString());
                cell.setLength(0);
            } else cell.append(c);
        }
        cells.add(cell.toString());
        return cells;
    }
}
